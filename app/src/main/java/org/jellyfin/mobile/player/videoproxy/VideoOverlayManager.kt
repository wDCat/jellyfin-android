package org.jellyfin.mobile.player.videoproxy

import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.Toast
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.jellyfin.mobile.R
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.player.PlayerException
import org.jellyfin.mobile.player.VideoDecodingMode
import org.jellyfin.mobile.player.deviceprofile.DeviceProfileBuilder
import org.jellyfin.mobile.player.source.MediaSourceResolver
import org.jellyfin.mobile.settings.withSettingsTheme
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.webapp.WebappFunctionChannel
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.videosApi
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.serializer.toUUIDOrNull
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Manages video overlay views and their corresponding ExoPlayer instances.
 * This class handles the creation, positioning, and lifecycle of video overlays
 * that render underneath the WebView.
 */
@UnstableApi
@Suppress("LongParameterList")
class VideoOverlayManager(
    private val context: Context,
    private val appPreferences: AppPreferences,
    private val webappFunctionChannel: WebappFunctionChannel,
    private val coroutineScope: CoroutineScope,
    private val mediaSourceResolver: MediaSourceResolver,
    private val apiClient: ApiClient,
    private val deviceProfileBuilder: DeviceProfileBuilder,
    private val mediaSourceFactory: MediaSource.Factory,
    httpClient: OkHttpClient,
    private val playbackAnimationEnd: () -> Long = { 0L },
    private val onOverlayVisibilityChanged: (Boolean) -> Unit,
) : VideoProxyPlayerCallback {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingDestroy: Runnable? = null
    private val recoveries = mutableMapOf<String, VideoLoadRecovery>()
    private val openList = OpenListResolver(httpClient, Util.getUserAgent(context, Constants.APP_INFO_NAME))
    private data class LoadStatus(val text: String, val since: Long? = null)
    private val loadStatuses = mutableMapOf<String, LoadStatus>()
    private val resolutionJobs = mutableMapOf<String, Job>()
    private val enhancementRequests = mutableMapOf<String, VideoProxyEvent.SetEnhancement>()
    private val fullscreenVideos = mutableSetOf<String>()
    private var eventJob: Job? = null
    private var released = false
    private var overlayDialog: Dialog? = null
    private val preferenceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (!released) when (key) {
            Constants.PREF_VIDEO_PROXY_DECODING_MODE -> {
                val mode = appPreferences.videoProxyDecodingMode
                callJavaScript("onDecodingModeChanged")
                players.values.forEach { it.updateDecodingMode(mode) }
            }
            Constants.PREF_VIDEO_PROXY_FORCE_HW_WEB_FALLBACK -> {
                callJavaScript("onDecodingModeChanged")
            }
            Constants.PREF_VIDEO_PROXY_VOLUME -> {
                val volume = appPreferences.videoProxyVolume
                players.values.forEach { it.setIndependentVolume(volume) }
            }
            Constants.PREF_NPU_ENHANCEMENT, Constants.PREF_NPU_IGNORE_FRAME_BUDGET ->
                enhancementRequests.values.forEach(::applyEnhancement)
            else -> Unit
        }
    }
    private var overlayContainer: FrameLayout? = null
    private var subtitleContainer: FrameLayout? = null
    private var webView: WebView? = null
    private val videoContainers = ConcurrentHashMap<String, FrameLayout>()
    private var hasVisibleVideoOverlay = false
    private val layoutChangeListener = View.OnLayoutChangeListener {
        _, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom ->
        val sizeChanged = right - left != oldRight - oldLeft || bottom - top != oldBottom - oldTop
        val positionChanged = left != oldLeft || top != oldTop
        if (sizeChanged || positionChanged) surfaceViews.keys.forEach { reapplyAspectRatio(it) }
    }

    // Video ID -> Player instance
    private val players = ConcurrentHashMap<String, VideoProxyPlayer>()
    
    // Video ID -> Surface View
    private val surfaceViews = ConcurrentHashMap<String, SurfaceView>()

    // Video ID -> Subtitle View (for natively-rendered tracks like SubRip)
    private val subtitleViews = ConcurrentHashMap<String, SubtitleView>()

    // Video ID -> Current bounds
    private val videoBounds = ConcurrentHashMap<String, VideoBounds>()
    
    // Video ID -> Visibility state
    private val videoVisibility = ConcurrentHashMap<String, Boolean>()

    // Video ID -> Native video size (for aspect ratio correction)
    private data class VideoNativeSize(val width: Int, val height: Int, val pixelWidthHeightRatio: Float)
    private val videoNativeSizes = ConcurrentHashMap<String, VideoNativeSize>()

    // Progress update job
    private var progressUpdateJob: Job? = null
    private val progressUpdateIntervalMs = 250L

    // Native statistics are sent only while Jellyfin's playback info panel is open.
    private val playbackInfo = VideoProxyPlaybackInfoReporter(players) { callJavaScript("onPlaybackInfo", it) }
    private var statsUpdateCounter = 0

    // Bitrate indicator (top-right corner, shown during buffering)
    private val bufferingVideos = mutableSetOf<String>()

    /**
     * Event channel for receiving events from JavaScript bridge.
     */
    val eventChannel = Channel<VideoProxyEvent>(Channel.UNLIMITED)

    /**
     * Initialize the manager with the overlay container, subtitle container, and WebView.
     * @param container FrameLayout below the WebView for SurfaceViews (hole-punching)
     * @param subtitleContainer FrameLayout below the WebView and above the video for SubtitleViews
     * @param webView The WebView instance
     */
    fun initialize(container: FrameLayout, subtitleContainer: FrameLayout, webView: WebView) {
        this.overlayContainer = container
        this.subtitleContainer = subtitleContainer
        this.webView = webView
        appPreferences.registerListener(preferenceListener)
        container.addOnLayoutChangeListener(layoutChangeListener)
        webView.addOnLayoutChangeListener(layoutChangeListener)
        
        Timber.d("VideoOverlayManager initialized")
        
        // Start listening for events
        eventJob = coroutineScope.launch {
            for (event in eventChannel) {
                handleEvent(event)
            }
        }

        // Start progress updates
        startProgressUpdates()
    }

    /**
     * Handle events from JavaScript bridge.
     */
    private fun handleEvent(event: VideoProxyEvent) {
        if (released) return
        when (event) {
            is VideoProxyEvent.SetDecodingMode -> {
                if (players.containsKey(event.videoId)) appPreferences.videoProxyDecodingMode = event.mode
            }
            is VideoProxyEvent.SetVolumeBoost -> {
                if (players.containsKey(event.videoId)) appPreferences.videoProxyVolume = event.percent
            }
            VideoProxyEvent.ShowDecodingMode -> showDecodingMode()
            VideoProxyEvent.ShowVolumeControl -> showVolumeControl()
            is VideoProxyEvent.CopyText -> copyToClipboard(event.text)
            is VideoProxyEvent.SetEnhancement -> {
                if (event.plan.isEmpty()) enhancementRequests.remove(event.videoId)
                else if (event.videoId in players.keys) enhancementRequests[event.videoId] = event
                applyEnhancement(event)
            }
            is VideoProxyEvent.VideoCreated -> createVideoOverlay(event.videoId)
            is VideoProxyEvent.VideoDestroyed -> destroyVideoOverlay(event.videoId)
            is VideoProxyEvent.SetSource -> setVideoSource(event.videoId, event.src)
            is VideoProxyEvent.Play -> playVideo(event.videoId)
            is VideoProxyEvent.Pause -> pauseVideo(event.videoId)
            is VideoProxyEvent.Seek -> seekVideo(event)
            is VideoProxyEvent.SetVolume -> setVideoVolume(event.videoId, event.volume)
            is VideoProxyEvent.SetPlaybackRate -> setVideoPlaybackRate(event.videoId, event.rate)
            is VideoProxyEvent.UpdateBounds -> updateVideoBounds(event.videoId, event.bounds)
            is VideoProxyEvent.SetVisibility -> setVideoVisibility(event.videoId, event.visible)
            is VideoProxyEvent.SetFullscreen -> setVideoFullscreen(event.videoId, event.fullscreen)
            is VideoProxyEvent.SetAudioTrack -> setAudioTrack(event.videoId, event.trackIndex)
            is VideoProxyEvent.SetSubtitleTrack -> setSubtitleTrack(event.videoId, event.trackIndex)
            is VideoProxyEvent.DisableSubtitleTrack -> disableSubtitleTrack(event.videoId)
            is VideoProxyEvent.ResolveAndSetSource -> resolveAndSetVideoSource(event.videoId, event.itemId, event.mediaSourceId)
            is VideoProxyEvent.SetPlaybackInfoVisible -> playbackInfo.subscribe(event, webView)
        }
    }

    /**
     * Create a new video overlay for the given video ID.
     * This method runs on the main thread (called from lifecycleScope event handler),
     * so we can safely create views directly without mainHandler.post.
     */
    private fun applyEnhancement(event: VideoProxyEvent.SetEnhancement) {
        val player = players[event.videoId] ?: return
        player.setEnhancement(event.plan, appPreferences.npuEnhancementEnabled, appPreferences.npuIgnoreFrameBudget) {
                state, reason, fps, diagnostics ->
            mainHandler.post {
                if (!released && players[event.videoId] === player && enhancementRequests[event.videoId] === event) {
                    callJavaScript("onEnhancement", event.videoId, event.revision, state, reason, fps, diagnostics)
                }
            }
        }
    }

    private fun createVideoOverlay(videoId: String) {
        pendingDestroy?.run()
        Timber.d("Creating video overlay for $videoId (existing players: ${players.size})")

        // If a player already exists for this video ID, clean it up first
        players.remove(videoId)?.let { oldPlayer ->
            Timber.d("Releasing existing player for $videoId before re-creating")
            oldPlayer.release()
        }
        surfaceViews.remove(videoId)
        videoContainers.remove(videoId)?.let { oldContainer ->
            (oldContainer.parent as? ViewGroup)?.removeView(oldContainer)
        }
        subtitleViews.remove(videoId)?.let { oldSubtitle ->
            (oldSubtitle.parent as? ViewGroup)?.removeView(oldSubtitle)
        }

        // Create player
        val player = VideoProxyPlayer(
            context = context,
            videoId = videoId,
            decodingMode = appPreferences.videoProxyDecodingMode,
            networkBuffer = appPreferences.exoPlayerNetworkBuffer,
            callback = this,
            mediaSourceFactory = mediaSourceFactory,
        )
        player.setIndependentVolume(appPreferences.videoProxyVolume)
        player.initialize()
        players[videoId] = player

        // Create SurfaceView (supports HDR output via hardware overlay).
        // SurfaceView uses hole-punching: it renders behind the Window by default,
        // and the WebView's transparent area lets the video show through.
        val container = overlayContainer ?: return
        
        val surfaceView = SurfaceView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        
        // Crop cover/zoom to this video's box, including for inline videos.
        val videoContainer = createVideoContainer(surfaceView)
        container.addView(videoContainer)
        videoContainers[videoId] = videoContainer
        surfaceViews[videoId] = surfaceView
        player.setSurfaceView(surfaceView)

        // Create subtitle view in a separate container BELOW the WebView.
        // SubtitleView is visible through the transparent video area of the WebView
        // (makeTransparent() in VideoElementProxy.js clears all ancestor backgrounds).
        // Placing it below the WebView ensures the OSD controls naturally appear on top.
        val subContainer = subtitleContainer ?: container
        val subtitleView = SubtitleView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            }
            visibility = View.GONE
            // A transparent background drawable is needed so this View is excluded
            // from SurfaceView's transparent region. Without it the compositor
            // skips alpha blending here, making semi-transparent backgrounds opaque.
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }
        applyDefaultSubtitleStyle(subtitleView)
        subContainer.addView(subtitleView)
        subtitleViews[videoId] = subtitleView
        player.setSubtitleView(subtitleView)

        // Apply any pending bounds that arrived before the views were created
        videoBounds[videoId]?.let { bounds ->
            applyBoundsToSurfaceView(surfaceView, bounds)
            applyBoundsToSubtitleView(subtitleView, bounds)
        }

        updateOverlayCompositing()
        Timber.d("SurfaceView and SubtitleView created for $videoId")
    }

    /**
     * Destroy a video overlay.
     */
    private fun destroyVideoOverlay(videoId: String) {
        val player = players[videoId] ?: return
        recoveries.remove(videoId)?.cancel()
        clearLoadStatus(videoId)
        val end = playbackAnimationEnd()
        if (players.size == 1 && end > SystemClock.uptimeMillis()) {
            // Stop sound and work now. Keep codec shutdown and window format
            // changes off the moving part of the return, on the player thread.
            if (pendingDestroy != null) return
            resolutionJobs.remove(videoId)?.cancel()
            enhancementRequests.remove(videoId)
            player.pause()
            val pending = Runnable {
                pendingDestroy?.let { mainHandler.removeCallbacks(it) }
                pendingDestroy = null
                if (!released && players[videoId] === player) removeVideoOverlay(videoId)
            }
            pendingDestroy = pending
            mainHandler.postAtTime(pending, end)
            return
        }
        removeVideoOverlay(videoId)
    }

    private fun removeVideoOverlay(videoId: String) {
        enhancementRequests.remove(videoId)
        Timber.d("Destroying video overlay for $videoId")

        resolutionJobs.remove(videoId)?.cancel()
        fullscreenVideos.remove(videoId)
        players.remove(videoId)?.release()
        if (bufferingVideos.remove(videoId)) refreshLoadingIndicators()
        if (players.isEmpty()) {
            overlayDialog?.dismiss()
            overlayDialog = null
        }
        videoBounds.remove(videoId)
        videoVisibility.remove(videoId)
        videoNativeSizes.remove(videoId)

        surfaceViews.remove(videoId)
        videoContainers.remove(videoId)?.let { videoContainer ->
            (videoContainer.parent as? ViewGroup)?.removeView(videoContainer)
        }
        subtitleViews.remove(videoId)?.let { subtitleView ->
            (subtitleView.parent as? ViewGroup)?.removeView(subtitleView)
        }

        updateOverlayCompositing()
        playbackInfo.update(webView)
    }

    /**
     * Set the video source URL.
     */
    private fun setVideoSource(videoId: String, src: String) {
        val player = players[videoId] ?: return
        resolutionJobs.remove(videoId)?.cancel()
        recoveries.remove(videoId)?.cancel()
        prepareSource(videoId, player, src)
    }

    private fun prepareSource(videoId: String, player: VideoProxyPlayer, src: String) {
        val webDav = mediaSourceResolver.webDav.match(src)
        if (webDav != null) {
            clearLoadStatus(videoId)
            player.setSource(webDav.displayUrl, webDav)
            return
        }
        val url = openList.downloadUrl(src)
        if (url == null) {
            clearLoadStatus(videoId)
            player.setSource(src)
            return
        }
        player.beginResolution()
        val start = SystemClock.elapsedRealtime()
        loadStatuses[videoId] = LoadStatus(context.getString(R.string.video_resolving, url.host), start)
        refreshLoadingIndicators()
        resolutionJobs[videoId] = coroutineScope.launch {
            val target = try {
                openList.resolve(url)
            } catch (error: IOException) {
                if (!isActive || released || players[videoId] !== player) return@launch
                val title = context.getString(R.string.video_resolution_failed, url.host, SystemClock.elapsedRealtime() - start)
                recovery(videoId).resolutionFailed(player, title, error) { prepareSource(videoId, player, src) }
                return@launch
            }
            if (!isActive || released || players[videoId] !== player) return@launch
            Timber.d("Resolved OpenList host %s in %d ms", url.host, SystemClock.elapsedRealtime() - start)
            clearLoadStatus(videoId)
            player.setSource(target)
        }
    }

    private fun clearLoadStatus(videoId: String) {
        if (loadStatuses.remove(videoId) != null) {
            callJavaScript("onLoadStatus", videoId, null)
            refreshLoadingIndicators()
        }
    }

    /**
     * Resolve a blob: URL to a real direct-play URL via the Jellyfin API,
     * similar to how [org.jellyfin.mobile.bridge.ExternalPlayer] works.
     *
     * When the web client chooses HLS transcoding (blob: URLs from hls.js/MSE),
     * we bypass that and ask the server for a static direct-play stream instead,
     * letting ExoPlayer handle the decoding natively.
     */
    private fun resolveAndSetVideoSource(videoId: String, itemId: String, mediaSourceId: String) {
        resolutionJobs.remove(videoId)?.cancel()
        val player = players[videoId] ?: return
        recoveries.remove(videoId)?.cancel()
        resolveSource(videoId, player, itemId, mediaSourceId)
    }

    private fun resolveSource(videoId: String, player: VideoProxyPlayer, itemId: String, mediaSourceId: String) {
        val itemUuid = itemId.toUUIDOrNull() ?: run {
            callJavaScript(
                "onError",
                videoId,
                MEDIA_ERR_SRC_NOT_SUPPORTED,
                "Invalid item ID",
                buildResolveErrorDetails("parse-item-id", itemId, mediaSourceId),
            )
            return
        }
        player.beginResolution()
        loadStatuses[videoId] = LoadStatus(context.getString(R.string.video_resolving, "Jellyfin"), SystemClock.elapsedRealtime())
        refreshLoadingIndicators()
        val profile = deviceProfileBuilder.getExternalPlayerProfile()
        resolutionJobs[videoId] = coroutineScope.launch {
            val result = withContext(Dispatchers.IO) {
                mediaSourceResolver.resolveMediaSource(
                    itemId = itemUuid,
                    mediaSourceId = mediaSourceId.ifEmpty { null },
                    deviceProfile = profile,
                    maxStreamingBitrate = Int.MAX_VALUE,
                    autoOpenLiveStream = false,
                    allowWebDav = true,
                )
            }
            // A newer source, destroyed element or released view invalidates this result.
            if (!isActive || released || players[videoId] !== player) return@launch
            result.onSuccess { source ->
                source.webDav?.let {
                    clearLoadStatus(videoId)
                    player.setSource(it.displayUrl, it)
                    return@onSuccess
                }
                val directHttpPath = source.sourceInfo.path?.takeIf { path ->
                    source.sourceInfo.protocol == MediaProtocol.HTTP &&
                        source.sourceInfo.supportsDirectPlay &&
                        path.isNotBlank() &&
                        source.sourceInfo.requiredHttpHeaders.isNullOrEmpty()
                }
                val url = directHttpPath ?: apiClient.videosApi.getVideoStreamUrl(
                    itemId = source.itemId,
                    static = true,
                    mediaSourceId = source.id,
                    playSessionId = source.playSessionId,
                )
                recoveries.remove(videoId)?.cancel()
                prepareSource(videoId, player, url)
            }.onFailure { error ->
                Timber.e(error, "Failed to resolve media source for $videoId")
                if (error is PlayerException.NetworkFailure) {
                    recovery(videoId).failed(player, error) { resolveSource(videoId, player, itemId, mediaSourceId) }
                    return@launch
                }
                clearLoadStatus(videoId)
                val safeMessage = redactDiagnosticText(error.message).ifEmpty { error.javaClass.simpleName }
                callJavaScript(
                    "onError",
                    videoId,
                    MEDIA_ERR_SRC_NOT_SUPPORTED,
                    "Failed to resolve: $safeMessage",
                    buildResolveErrorDetails("resolve-media-source", itemId, mediaSourceId, error),
                )
            }
        }
    }

    /**
     * Start playback.
     */
    private fun playVideo(videoId: String) {
        Timber.d("Playing video $videoId")
        setOverlayVisibility(videoId, View.VISIBLE)
        recoveries[videoId]?.retryIfStopped()
        players[videoId]?.play()
    }

    /**
     * Pause playback.
     */
    private fun pauseVideo(videoId: String) {
        Timber.d("Pausing video $videoId")
        players[videoId]?.pause()
    }

    /**
     * Seek to position.
     */
    private fun seekVideo(event: VideoProxyEvent.Seek) {
        Timber.d("Seeking video ${event.videoId} to ${event.timeMs} ms, slider=${event.fromSlider}")
        players[event.videoId]?.seekTo(event.timeMs, event.fromSlider)
    }

    private fun showDecodingMode() {
        if (players.isEmpty() || overlayDialog?.isShowing == true) return
        val modes = VideoDecodingMode.entries
        val labels = modes.map { context.getText(it.titleRes) }.toTypedArray()
        overlayDialog = MaterialAlertDialogBuilder(context.withSettingsTheme(null))
            .setTitle(R.string.pref_video_proxy_decoding_mode)
            .setSingleChoiceItems(labels, modes.indexOf(appPreferences.videoProxyDecodingMode)) { dialog, index ->
                dialog.dismiss()
                appPreferences.videoProxyDecodingMode = modes[index]
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    /** Show the overlay volume control without changing the system media volume. */
    private fun showVolumeControl() {
        if (players.isEmpty() || overlayDialog?.isShowing == true) return
        overlayDialog = showVideoProxyVolumeDialog(context, appPreferences) { volume ->
            players.values.forEach { it.setIndependentVolume(volume) }
        }
    }

    private fun copyToClipboard(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("ExoPlayer URL", text))
        Toast.makeText(context, R.string.playback_info_url_copied, Toast.LENGTH_SHORT).show()
    }

    private fun setVideoVolume(videoId: String, volume: Float) {
        Timber.d("Setting volume for $videoId: $volume")
        players[videoId]?.setVolume(volume)
    }

    /**
     * Set video playback rate.
     */
    private fun setVideoPlaybackRate(videoId: String, rate: Float) {
        Timber.d("Setting playback rate for $videoId: $rate")
        players[videoId]?.setPlaybackRate(rate)
    }

    /**
     * Update video bounds (position and size).
     */
    private fun updateVideoBounds(videoId: String, bounds: VideoBounds) {
        videoBounds[videoId] = bounds
        reapplyAspectRatio(videoId)
    }

    /**
     * Convert CSS pixels using the actual WebView viewport, rather than assuming
     * its page scale always matches the device density.
     */
    private fun applyBoundsToView(view: View, bounds: VideoBounds, container: FrameLayout) {
        val webView = webView ?: return
        val webViewLocation = IntArray(2)
        webView.getLocationOnScreen(webViewLocation)
        val containerLocation = IntArray(2)
        container.getLocationOnScreen(containerLocation)
        val scale = if (bounds.viewportWidth > 0 && webView.width > 0) {
            webView.width / bounds.viewportWidth
        } else {
            context.resources.displayMetrics.density
        }
        val params = view.layoutParams as? FrameLayout.LayoutParams ?: return
        params.width = (bounds.width * scale).roundToInt()
        params.height = (bounds.height * scale).roundToInt()
        params.leftMargin = (bounds.x * scale).roundToInt() + webViewLocation[0] - containerLocation[0]
        params.topMargin = (bounds.y * scale).roundToInt() + webViewLocation[1] - containerLocation[1]
        view.layoutParams = params
    }

    private fun createVideoContainer(surfaceView: SurfaceView): FrameLayout = object : FrameLayout(context) {
        override fun requestTransparentRegion(child: View?) {
            // The Activity supplies alpha while this video is visible. Forwarding the
            // SurfaceView's hint would keep the window translucent after it is removed.
            if (child !== surfaceView) super.requestTransparentRegion(child)
        }
    }.apply {
        layoutParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT,
            FrameLayout.LayoutParams.MATCH_PARENT,
        )
        clipChildren = true
        clipToPadding = true
        visibility = View.GONE
        addView(surfaceView)
    }

    private fun applyBoundsToSurfaceView(surfaceView: SurfaceView, bounds: VideoBounds) {
        val videoContainer = surfaceView.parent as? FrameLayout ?: return
        val container = overlayContainer ?: return
        applyBoundsToView(videoContainer, bounds, container)
    }

    private fun applyBoundsToSubtitleView(subtitleView: SubtitleView, bounds: VideoBounds) {
        val container = subtitleContainer ?: overlayContainer ?: return
        applyBoundsToView(subtitleView, bounds, container)
    }

    /**
     * Set video visibility.
     */
    private fun setVideoVisibility(videoId: String, visible: Boolean) {
        Timber.d("Setting visibility for $videoId: $visible")
        videoVisibility[videoId] = visible
        setOverlayVisibility(videoId, if (visible) View.VISIBLE else View.GONE)
    }

    private fun setOverlayVisibility(videoId: String, visibility: Int) {
        videoContainers[videoId]?.visibility = visibility
        surfaceViews[videoId]?.visibility = visibility
        subtitleViews[videoId]?.visibility = visibility
        updateOverlayCompositing()
    }

    private fun updateOverlayCompositing() {
        val visible = videoContainers.values.any { it.visibility == View.VISIBLE }
        if (visible == hasVisibleVideoOverlay) return
        hasVisibleVideoOverlay = visible
        onOverlayVisibilityChanged(visible)
    }

    /** True while a SurfaceView is showing and the window must stay translucent. */
    fun isOverlayCompositingActive(): Boolean = hasVisibleVideoOverlay

    internal fun visiblePlaybackSurface(): SurfaceView? =
        surfaceViews.values.singleOrNull { it.isShown && it.holder.surface.isValid }

    /**
     * Set fullscreen mode.
     */
    private fun setVideoFullscreen(videoId: String, fullscreen: Boolean) {
        if (fullscreen) fullscreenVideos.add(videoId) else fullscreenVideos.remove(videoId)
        reapplyAspectRatio(videoId)
    }

    /**
     * Set audio track for a video.
     */
    private fun setAudioTrack(videoId: String, trackIndex: Int) {
        Timber.d("Setting audio track $trackIndex for $videoId")
        players[videoId]?.setAudioTrack(trackIndex)
    }

    /**
     * Set subtitle track for a video.
     */
    private fun setSubtitleTrack(videoId: String, trackIndex: Int) {
        Timber.d("Setting subtitle track $trackIndex for $videoId")
        players[videoId]?.setSubtitleTrack(trackIndex)
    }

    /**
     * Disable all subtitle tracks for a video.
     */
    private fun disableSubtitleTrack(videoId: String) {
        Timber.d("Disabling subtitle track for $videoId")
        players[videoId]?.disableSubtitles()
    }

    // VideoProxyPlayerCallback implementation

    override fun onVideoSizeChanged(videoId: String, width: Int, height: Int, pixelWidthHeightRatio: Float) {
        Timber.d("Video size changed for $videoId: ${width}x${height} pixelRatio=$pixelWidthHeightRatio")
        val size = VideoNativeSize(width, height, pixelWidthHeightRatio)
        videoNativeSizes[videoId] = size

        reapplyAspectRatio(videoId)
        callJavaScript("onVideoSizeChanged", videoId, width, height, pixelWidthHeightRatio)
    }

    override fun onRenderedFirstFrame(videoId: String) {
        Timber.d("First frame rendered for $videoId")
        // Notify JavaScript so it can make the web content transparent now that
        // the native ExoPlayer has actual video content to show through.
        callJavaScript("onFirstFrameRendered", videoId)
    }

    private fun resolveContainerDimension(dimension: Int, parentDimension: Int) =
        if (dimension == FrameLayout.LayoutParams.MATCH_PARENT) parentDimension else dimension

    /**
     * Match the web player's fit mode. Cover keeps the aspect ratio and crops
     * inside the video container; fill stretches only when requested by the web UI.
     */
    private fun applyAspectRatio(surfaceView: SurfaceView, size: VideoNativeSize, objectFit: String) {
        val parent = surfaceView.parent as? FrameLayout ?: return
        val parentParams = parent.layoutParams as? FrameLayout.LayoutParams ?: return
        val container = overlayContainer ?: return
        val containerWidth = resolveContainerDimension(parentParams.width, container.width)
        val containerHeight = resolveContainerDimension(parentParams.height, container.height)
        if (containerWidth <= 0 || containerHeight <= 0) return
        if (size.width <= 0 || size.height <= 0) return

        val videoWidth = size.width * size.pixelWidthHeightRatio
        if (videoWidth <= 0 || !videoWidth.isFinite()) return
        val widthScale = containerWidth / videoWidth
        val heightScale = containerHeight.toFloat() / size.height
        val scale = when (objectFit) {
            "cover" -> max(widthScale, heightScale)
            else -> min(widthScale, heightScale)
        }
        val params = if (objectFit == "fill") {
            FrameLayout.LayoutParams(containerWidth, containerHeight)
        } else {
            FrameLayout.LayoutParams((videoWidth * scale).roundToInt(), (size.height * scale).roundToInt())
        }
        surfaceView.layoutParams = params.apply {
            leftMargin = (containerWidth - width) / 2
            topMargin = (containerHeight - height) / 2
        }
    }

    /**
     * Refit against the original video box after bounds, fit mode or window size changes.
     */
    private fun reapplyAspectRatio(videoId: String) {
        val surfaceView = surfaceViews[videoId] ?: return
        surfaceView.post {
            if (released || surfaceViews[videoId] !== surfaceView) return@post
            val videoContainer = videoContainers[videoId] ?: return@post
            val subtitleView = subtitleViews[videoId]
            val bounds = videoBounds[videoId]
            if (videoId in fullscreenVideos) {
                val params = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
                videoContainer.layoutParams = params
                subtitleView?.layoutParams = FrameLayout.LayoutParams(params)
            } else {
                bounds ?: return@post
                applyBoundsToSurfaceView(surfaceView, bounds)
                subtitleView?.let { applyBoundsToSubtitleView(it, bounds) }
            }
            val size = videoNativeSizes[videoId] ?: return@post
            applyAspectRatio(surfaceView, size, bounds?.objectFit ?: "contain")
        }
    }

    /**
     * Apply subtitle style from app preferences: font, text size, background, offset.
     */
    private fun applyDefaultSubtitleStyle(subtitleView: SubtitleView) {
        subtitleView.setApplyEmbeddedStyles(false)
        subtitleView.setApplyEmbeddedFontSizes(false)

        val typeface = when (appPreferences.subtitleFont) {
            "sans_serif" -> android.graphics.Typeface.SANS_SERIF
            "serif" -> android.graphics.Typeface.SERIF
            "monospace" -> android.graphics.Typeface.MONOSPACE
            else -> null
        }

        val bgColor = when (appPreferences.subtitleBackground) {
            "semi" -> android.graphics.Color.argb(128, 0, 0, 0)
            "opaque" -> android.graphics.Color.BLACK
            else -> android.graphics.Color.TRANSPARENT
        }

        val style = CaptionStyleCompat(
            android.graphics.Color.WHITE,
            bgColor,
            android.graphics.Color.TRANSPARENT,
            CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
            android.graphics.Color.BLACK,
            typeface,
        )
        subtitleView.setStyle(style)
        subtitleView.setFixedTextSize(TypedValue.COMPLEX_UNIT_SP, appPreferences.subtitleTextSize.toFloat())

        val bottomPadding = (appPreferences.subtitleOffset * context.resources.displayMetrics.density).toInt()
        subtitleView.setPadding(0, 0, 0, bottomPadding)
    }

    override fun onStateChanged(videoId: String, state: VideoProxyPlayerState) {
        if (state.readyState == 4 && !state.paused) recoveries[videoId]?.progress(state.currentTimeMs)
        val json = JSONObject().apply {
            put("currentTime", state.currentTimeMs)
            put("duration", state.durationMs)
            put("buffered", state.bufferedPositionMs)
            put("paused", state.paused)
            put("ended", state.ended)
            put("readyState", state.readyState)
            put("seekable", state.seekable)
            put("seeked", state.seeked)
        }
        callJavaScript("onStateChange", videoId, json)
    }

    override fun onBuffering(videoId: String, isBuffering: Boolean) {
        callJavaScript("onBuffering", videoId, isBuffering)
        updateBitrateIndicator(videoId, isBuffering)
    }

    private fun recovery(videoId: String) =
        recoveries.getOrPut(videoId) {
            VideoLoadRecovery(checkNotNull(overlayContainer), coroutineScope) {
                val status = loadStatuses[videoId]
                val message = if (status?.since != null) R.string.video_resolve_error else R.string.video_load_failed
                loadStatuses[videoId] = LoadStatus(context.getString(message))
                refreshLoadingIndicators()
            }
        }

    override fun onLoadFailure(videoId: String, error: PlaybackException) {
        val player = players[videoId] ?: return
        if (released || pendingDestroy != null && players.size == 1) return
        recovery(videoId).failed(player, error) {
            clearLoadStatus(videoId)
            player.retryLoad()
        }
    }

    override fun onError(videoId: String, errorCode: Int, errorMessage: String, details: JSONObject?) {
        callJavaScript("onError", videoId, errorCode, errorMessage, details)
        updateBitrateIndicator(videoId, false)
    }

    override fun onTracksChanged(videoId: String, audioTracks: List<ProxyTrackInfo>, subtitleTracks: List<ProxyTrackInfo>) {
        val tracksJson = JSONObject().apply {
            put("audioTracks", JSONArray().apply {
                audioTracks.forEach { track ->
                    put(JSONObject().apply {
                        put("index", track.index)
                        put("language", track.language ?: "")
                        put("label", track.label ?: "")
                        put("codec", track.codec ?: "")
                        put("channelCount", track.channelCount)
                        put("isDefault", track.isDefault)
                        put("isForced", track.isForced)
                        put("isSelected", track.isSelected)
                    })
                }
            })
            put("subtitleTracks", JSONArray().apply {
                subtitleTracks.forEach { track ->
                    put(JSONObject().apply {
                        put("index", track.index)
                        put("language", track.language ?: "")
                        put("label", track.label ?: "")
                        put("codec", track.codec ?: "")
                        put("channelCount", track.channelCount)
                        put("isDefault", track.isDefault)
                        put("isForced", track.isForced)
                        put("isSelected", track.isSelected)
                    })
                }
            })
        }

        callJavaScript("onTracksChanged", videoId, tracksJson)
    }

    private fun callJavaScript(method: String, vararg arguments: Any?) {
        if (released) return
        val jsonArguments = JSONArray(arguments.toList())
        webappFunctionChannel.call("window.VideoProxyCallback?.$method(...$jsonArguments)")
    }

    /** Update the web-rendered indicator so it inherits the web client's theme. */
    private fun updateBitrateIndicator(videoId: String, isBuffering: Boolean) {
        if (isBuffering) bufferingVideos.add(videoId) else bufferingVideos.remove(videoId)
        refreshLoadingIndicators()
    }

    private fun showLoadStatus(id: String, status: LoadStatus) {
        val elapsed = status.since?.let { (SystemClock.elapsedRealtime() - it) / 1000.0 }
        val text = if (elapsed == null) status.text else String.format(java.util.Locale.US, "%s · %.1f s", status.text, elapsed)
        callJavaScript("onLoadStatus", id, text, elapsed == null)
    }

    private fun refreshLoadingIndicators() {
        loadStatuses.forEach { (id, status) -> showLoadStatus(id, status) }
        val videoId = bufferingVideos.firstOrNull { it in players.keys && it !in loadStatuses }
        val player = videoId?.let { players[it] }
        if (player == null) {
            callJavaScript("onBitrateIndicator", null, null)
            return
        }
        val text = formatBitrateDisplay(player.getDownloadSpeedBps())
        callJavaScript("onBitrateIndicator", videoId, text)
    }

    /**
     * Format bitrate for display (bps -> human readable).
     */
    private fun formatBitrateDisplay(bps: Long): String {
        return when {
            bps >= 1_000_000 -> String.format(java.util.Locale.US, "%.1f Mbps", bps / 1_000_000.0)
            bps >= 1_000 -> String.format(java.util.Locale.US, "%.0f kbps", bps / 1_000.0)
            else -> "$bps bps"
        }
    }

    /**
     * Start periodic progress updates.
     * Also handles playback info updates when visible (every ~500ms via counter).
     */
    private fun startProgressUpdates() {
        progressUpdateJob?.cancel()
        progressUpdateJob = coroutineScope.launch(Dispatchers.Main) {
            while (true) {
                players.values.forEach { player ->
                    player.updateProgress()
                }
                // Update playback info and bitrate indicator every ~500ms (every 2nd progress tick at 250ms interval)
                statsUpdateCounter++
                if (statsUpdateCounter >= 2) {
                    statsUpdateCounter = 0
                    playbackInfo.update(webView)
                    // Refresh bitrate indicator while buffering to show recent download speed
                    if (bufferingVideos.isNotEmpty() || loadStatuses.values.any { it.since != null }) {
                        try {
                            refreshLoadingIndicators()
                        } catch (e: Exception) {
                            Timber.e(e, "Error refreshing bitrate indicator")
                        }
                    }
                }
                kotlinx.coroutines.delay(progressUpdateIntervalMs)
            }
        }
    }

    /**
     * Clean up all resources.
     */
    fun release() {
        callJavaScript("onBitrateIndicator", null, null)
        loadStatuses.keys.forEach { callJavaScript("onLoadStatus", it, null) }
        released = true
        pendingDestroy?.let { mainHandler.removeCallbacks(it) }
        pendingDestroy = null
        appPreferences.unregisterListener(preferenceListener)
        enhancementRequests.clear()
        overlayDialog?.dismiss()
        overlayDialog = null
        eventJob?.cancel()
        recoveries.values.forEach { it.cancel() }
        recoveries.clear()
        resolutionJobs.values.forEach { it.cancel() }
        resolutionJobs.clear()
        fullscreenVideos.clear()
        overlayContainer?.removeOnLayoutChangeListener(layoutChangeListener)
        webView?.removeOnLayoutChangeListener(layoutChangeListener)
        Timber.d("Releasing VideoOverlayManager")
        
        progressUpdateJob?.cancel()
        eventChannel.close()
        
        // Release all players
        players.values.forEach { it.release() }
        players.clear()
        
        // Remove all overlay views
        mainHandler.post {
            videoContainers.values.forEach { videoContainer ->
                (videoContainer.parent as? ViewGroup)?.removeView(videoContainer)
            }
            videoContainers.clear()
            surfaceViews.clear()
            subtitleViews.values.forEach { subtitleView ->
                (subtitleView.parent as? ViewGroup)?.removeView(subtitleView)
            }
            subtitleViews.clear()
        }

        videoBounds.clear()
        videoVisibility.clear()
        videoNativeSizes.clear()
        overlayContainer = null
        subtitleContainer = null
        webView = null
        playbackInfo.release()
        loadStatuses.clear()
        bufferingVideos.clear()
    }

    /**
     * Pause all active players (for Activity lifecycle).
     */
    fun pauseAll() {
        playbackInfo.setForeground(false)
        players.values.forEach { it.pause() }
    }

    fun resumePlaybackInfo() {
        playbackInfo.setForeground(true)
    }

    /**
     * Resume all previously playing players (for Activity lifecycle).
     */
    fun resumeAll() {
        // Players will be resumed by JavaScript when appropriate
    }

    private companion object {
        const val MEDIA_ERR_SRC_NOT_SUPPORTED = 4
    }
}
