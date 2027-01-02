package org.jellyfin.mobile.player.videoproxy

import android.app.Activity
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.SurfaceView
import org.json.JSONObject
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.ui.SubtitleView
import org.jellyfin.mobile.network.webdav.WebDavPlayback
import org.jellyfin.mobile.player.GlYuvFfmpegRenderer
import org.jellyfin.mobile.player.VideoDecodingMode
import org.jellyfin.mobile.player.VideoRenderersFactory
import org.jellyfin.mobile.utils.Constants
import org.jellyfin.mobile.utils.applyDefaultAudioAttributes
import timber.log.Timber
import java.util.Locale

/**
 * Callback interface for video proxy player events.
 */
interface VideoProxyPlayerCallback {
    fun onStateChanged(videoId: String, state: VideoProxyPlayerState)
    fun onBuffering(videoId: String, isBuffering: Boolean)
    fun onLoadFailure(videoId: String, error: PlaybackException)
    fun onError(videoId: String, errorCode: Int, errorMessage: String, details: JSONObject? = null)
    fun onTracksChanged(videoId: String, audioTracks: List<ProxyTrackInfo>, subtitleTracks: List<ProxyTrackInfo>)
    fun onVideoSizeChanged(videoId: String, width: Int, height: Int, pixelWidthHeightRatio: Float)
    fun onRenderedFirstFrame(videoId: String)
}

/**
 * Represents the current state of the video proxy player.
 */
data class VideoProxyPlayerState(
    val currentTimeMs: Long = 0,
    val durationMs: Long = 0,
    val bufferedPositionMs: Long = 0,
    val paused: Boolean = true,
    val ended: Boolean = false,
    val readyState: Int = 0,
    val seekable: Boolean = false,
    /**
     * True in the exact state update that signals seek completion.
     * JS uses this to clear its _seeking guard and fire the 'seeked' event
     * without relying on a fixed timeout or readyState transitions.
     */
    val seeked: Boolean = false,
)

/**
 * Track information exposed to JavaScript for audio/subtitle track switching.
 */
data class ProxyTrackInfo(
    val index: Int,
    val language: String?,
    val label: String?,
    val codec: String?,
    val channelCount: Int,
    val isDefault: Boolean,
    val isForced: Boolean,
    val isSelected: Boolean,
)

/**
 * Debug information collected from ExoPlayer.
 */
data class VideoProxyDebugInfo(
    val videoId: String = "",
    val hasExoPlayer: Boolean = false,
    val isProxying: Boolean = false,
    val sourceUrl: String = "",
    val playbackState: String = "NO_PLAYER",
    val videoDecoderName: String = "N/A",
    val audioDecoderName: String = "N/A",
    val videoFormat: String = "N/A",
    val audioFormat: String = "N/A",
    val resolution: String = "N/A",
    val frameRate: String = "N/A",
    val videoBitrate: String = "N/A",
    val audioBitrate: String = "N/A",
    val droppedFrames: Long = 0,
    val renderedFrames: Long = 0,
    val bufferPosition: Long = 0,
    val currentPosition: Long = 0,
    val duration: Long = 0,
    val playbackSpeed: Float = 1f,
    val volume: Float = 1f,
    val isHardwareDecoding: Boolean? = null,
    val surfaceSize: String = "N/A",
    val downloadSpeed: String = "N/A",
    val subtitleTracks: List<SubtitleDebugInfo> = emptyList(),
    val textTrackEnabled: Boolean = false,
)

data class SubtitleDebugInfo(
    val index: Int,
    val language: String,
    val label: String,
    val codec: String,
    val isSelected: Boolean,
)

/**
 * A lightweight ExoPlayer wrapper for video element proxy playback.
 * This player renders video content to overlay the HTML video element.
 */
@UnstableApi
class VideoProxyPlayer(
    private val context: Context,
    private val videoId: String,
    decodingMode: VideoDecodingMode,
    private val networkBuffer: String,
    private val callback: VideoProxyPlayerCallback,
    private val mediaSourceFactory: MediaSource.Factory,
) : Player.Listener {

    companion object {
        private const val BACK_BUFFER_MS = 30_000
        private const val SLIDER_SEEK_COALESCE_MS = 120L

        /**
         * Number of updateProgress() cycles to skip after seek completion (~750ms at 250ms interval).
         * Gives ExoPlayer's internal position tracker time to stabilize before we
         * poll currentPosition, preventing transient 0-position reports.
         */
        private const val POST_SEEK_SKIP_CYCLES = 3
    }

    private val volumeProcessor = VideoProxyVolumeProcessor()
    private var player: ExoPlayer? = null
    private val performance = VideoProxyPerformance()
    private class EnhancementSample {
        @Volatile var npu: JSONObject? = null
    }
    private class EnhancementConfig(
        val plan: String,
        val useNpu: Boolean,
        val ignoreNpuBudget: Boolean,
        val status: (String, String?, Int, JSONObject?) -> Unit,
    )

    @Volatile private var enhancementSample = EnhancementSample()
    private var lastEnhancement: EnhancementConfig? = null
    private var videoGraphPrimed = false
    private var decodingMode = decodingMode
    private var fallbackToSoftware = false
    private val downloadSpeedMeter = VideoProxyDownloadSpeedMeter(DefaultBandwidthMeter.getSingletonInstance(context))
    private var surfaceView: SurfaceView? = null
    private var subtitleView: SubtitleView? = null
    private var isReleased = false

    private var _currentState = VideoProxyPlayerState()
    val currentState: VideoProxyPlayerState get() = _currentState

    // Cached track groups for selection by index
    private var audioTrackGroups: List<Tracks.Group> = emptyList()
    private var subtitleTrackGroups: List<Tracks.Group> = emptyList()

    // Seeking state: suppresses stale position updates from updateProgress()
    // between the JS bridge.seek() call and ExoPlayer completing the seek.
    private val mainHandler = Handler(Looper.getMainLooper())
    private var pendingSliderSeek: Runnable? = null
    private var isSeeking = false
    private var pendingSeekPositionMs: Long? = null

    // After seek completes, ExoPlayer.currentPosition may transiently return 0
    // (or a stale value) before the internal position tracker fully syncs.
    // Skip a few updateProgress() cycles to let it stabilize.
    private var postSeekSkipCount = 0

    // Debug info tracking
    private var reportedVideoSize = VideoSize.UNKNOWN
    private var videoDecoderName: String = "N/A"
    private var audioDecoderName: String = "N/A"
    private var droppedFrameCount: Long = 0
    private var currentSourceUrl: String = ""
    var webDav: WebDavPlayback? = null
        private set
    var hasStartedPlayback = false
        private set

    /**
     * Initialize the ExoPlayer instance.
     */
    fun initialize() {
        if (player != null || isReleased) return

        Timber.d("Initializing VideoProxyPlayer for $videoId")

        player = buildPlayer()
        surfaceView?.let { player?.setVideoSurfaceView(it) }
        updateKeepScreenOn()
    }

    @Suppress("MagicNumber")
    private fun buildLoadControl(): DefaultLoadControl {
        // Keep a 30s back-buffer for instant short backward seeks and lower startup/rebuffer
        // resume thresholds so remote seeks recover promptly without cutting total buffer headroom.
        val builder = DefaultLoadControl.Builder()
            .setBackBuffer(BACK_BUFFER_MS, true)
        return when (networkBuffer) {
            Constants.NETWORK_BUFFER_LARGE -> builder.setBufferDurationsMs(50_000, 120_000, 2_000, 4_000)
            Constants.NETWORK_BUFFER_EXTRA_LARGE -> builder.setBufferDurationsMs(80_000, 240_000, 2_500, 5_000)
            else -> builder.setBufferDurationsMs(50_000, 50_000, 1_500, 3_000)
        }.build()
    }

    private fun buildPlayer(): ExoPlayer {
        val renderersFactory = VideoRenderersFactory(
            context,
            if (fallbackToSoftware) VideoDecodingMode.FORCE_SOFTWARE else decodingMode,
            volumeProcessor,
            performance.frameProcessingTiming,
            decorateFfmpeg = { renderer, firstFrame ->
                if (OverlayTrial.available) {
                    OverlayTrial.ffmpeg(context, renderer, firstFrame)
                } else {
                    GlYuvFfmpegRenderer(renderer, firstFrame)
                }
            },
        ).apply {
            setEnableDecoderFallback(true)
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
        }

        return ExoPlayer.Builder(context, renderersFactory).apply {
            setMediaSourceFactory(mediaSourceFactory)
            setBandwidthMeter(downloadSpeedMeter)
            setLoadControl(buildLoadControl())
            setUsePlatformDiagnostics(false)
        }.build().apply {
            OverlayTrial.configure(context, videoId, this, primeEffects = videoGraphPrimed)
            addListener(this@VideoProxyPlayer)
            applyDefaultAudioAttributes(C.AUDIO_CONTENT_TYPE_MOVIE)

            // Disable text track rendering — subtitles are handled entirely
            // by the Jellyfin web client's DOM-based renderer. ExoPlayer still
            // reports available text tracks (via onTracksChanged) so the web
            // client knows which subtitle streams exist.
            trackSelectionParameters = trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()

            // Add analytics listener for debug info collection
            addAnalyticsListener(object : AnalyticsListener {
                override fun onVideoInputFormatChanged(
                    eventTime: AnalyticsListener.EventTime,
                    format: Format,
                    decoderReuseEvaluation: DecoderReuseEvaluation?,
                ) {
                    // With video effects the renderer may show frames without publishing a VideoSize.
                    // The HTML player needs intrinsic dimensions before its first timeupdate.
                    reportInputSize(format)
                }

                override fun onVideoDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    videoDecoderName = decoderName
                    performance.decoderChanged(decoderName)
                }

                override fun onAudioDecoderInitialized(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    audioDecoderName = decoderName
                }

                override fun onDroppedVideoFrames(
                    eventTime: AnalyticsListener.EventTime,
                    droppedFrames: Int,
                    elapsedMs: Long,
                ) {
                    droppedFrameCount += droppedFrames
                }

                override fun onVideoDecoderReleased(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                ) {
                    videoDecoderName = "N/A"
                    performance.decoderChanged()
                }

                override fun onAudioDecoderReleased(
                    eventTime: AnalyticsListener.EventTime,
                    decoderName: String,
                ) {
                    audioDecoderName = "N/A"
                }
            })
        }
    }

    /**
     * Set the surface view for video rendering.
     * SurfaceView is used instead of TextureView to support HDR output.
     */
    fun setSurfaceView(surface: SurfaceView?) {
        surfaceView?.keepScreenOn = false
        surfaceView = surface
        performance.resetWindow()
        player?.setVideoSurfaceView(surface)
        updateKeepScreenOn()
    }

    private fun updateKeepScreenOn() {
        val player = player
        // Keep the display awake through buffering, but allow sleep when playback stops.
        // A per-view flag also lets multiple overlays hold the screen on independently.
        surfaceView?.keepScreenOn = !isReleased && player != null && player.playWhenReady &&
            player.playbackSuppressionReason == Player.PLAYBACK_SUPPRESSION_REASON_NONE &&
            (player.playbackState == Player.STATE_BUFFERING || player.playbackState == Player.STATE_READY)
    }

    /**
     * Set the subtitle view for rendering natively-handled subtitle tracks
     * (e.g., SubRip). Only used when the JS proxy routes a track to ExoPlayer.
     */
    fun setSubtitleView(view: SubtitleView?) {
        subtitleView = view
    }

    fun beginResolution() {
        if (currentSourceUrl.isEmpty()) return
        cancelPendingSliderSeek()
        currentSourceUrl = ""
        webDav = null
        player?.stop()
        player?.clearMediaItems()
        _currentState = VideoProxyPlayerState(paused = player?.playWhenReady != true)
    }

    /**
     * Load and prepare a video source.
     */
    fun setSource(url: String, mount: WebDavPlayback? = null) {
        cancelPendingSliderSeek()
        // A software retry applies only to the source that failed.
        if (fallbackToSoftware) {
            fallbackToSoftware = false
            rebuildPlayer(resumeSource = false)
        }
        webDav = mount
        downloadSpeedMeter.reset()
        val player = player ?: return
        
        Timber.d("Setting source for $videoId")
        hasStartedPlayback = false
        currentSourceUrl = url
        reportedVideoSize = VideoSize.UNKNOWN
        performance.decoderChanged()
        isSeeking = false
        postSeekSkipCount = 0
        
        val mediaItem = MediaItem.Builder().setUri(Uri.parse(url))
        mediaItem.setTag(webDav)
        OverlayTrial.configureItem(context, mediaItem)

        val startPosition = pendingSeekPositionMs ?: 0L
        val hasPendingSeek = pendingSeekPositionMs != null
        pendingSeekPositionMs = null
        _currentState = VideoProxyPlayerState(
            currentTimeMs = startPosition,
            paused = !player.playWhenReady,
        )
        // Commands can arrive while a blob source is still being resolved.
        isSeeking = hasPendingSeek
        player.setSeekParameters(SeekParameters.EXACT)
        player.setMediaItem(mediaItem.build(), startPosition)
        player.prepare()
    }

    /**
     * Start playback.
     */
    fun play() {
        player?.playWhenReady = true
        _currentState = _currentState.copy(paused = false, ended = false)
        notifyStateChanged()
    }

    /**
     * Pause playback.
     */
    fun pause() {
        player?.playWhenReady = false
        _currentState = _currentState.copy(paused = true)
        notifyStateChanged()
    }

    /**
     * Seek to a position.
     */
    fun seekTo(positionMs: Long, fromSlider: Boolean = false) {
        val wasSeeking = isSeeking
        cancelPendingSliderSeek()
        performance.resetWindow()
        isSeeking = true
        postSeekSkipCount = 0
        // Store seek target in currentTimeMs so JS shows the target position
        // immediately. seeked=false until ExoPlayer confirms completion.
        _currentState = _currentState.copy(currentTimeMs = positionMs, seeked = false)
        notifyStateChanged()
        if (currentSourceUrl.isEmpty()) {
            pendingSeekPositionMs = positionMs
            return
        }
        val dispatch = Runnable {
            pendingSliderSeek = null
            if (isReleased) return@Runnable
            val activePlayer = player ?: return@Runnable
            val parameters = if (fromSlider) sliderSeekParameters() else SeekParameters.EXACT
            activePlayer.setSeekParameters(parameters)
            activePlayer.seekTo(positionMs)
        }
        if (fromSlider && wasSeeking) {
            // Coalesce rapid in-flight slider drags into one decoder flush and HTTP range request.
            pendingSliderSeek = dispatch
            mainHandler.postDelayed(dispatch, SLIDER_SEEK_COALESCE_MS)
        } else {
            dispatch.run()
        }
    }

    private fun cancelPendingSliderSeek() {
        pendingSliderSeek?.let { mainHandler.removeCallbacks(it) }
        pendingSliderSeek = null
    }

    private fun sliderSeekParameters(): SeekParameters {
        val isSoftware = performance.hardwareDecoding == false ||
            fallbackToSoftware ||
            decodingMode == VideoDecodingMode.FORCE_SOFTWARE
        if (!isSoftware) return SeekParameters.EXACT
        // Software decoding from a distant preceding keyframe can freeze playback for hundreds
        // of milliseconds during slider drags. Snap slider seeks to the nearest keyframe.
        return SeekParameters.CLOSEST_SYNC
    }

    /**
     * Set the independent overlay volume (0 to 200 percent).
     */
    fun setIndependentVolume(percent: Int) {
        volumeProcessor.setVolumePercent(percent)
    }

    /** Set the HTML media volume (0.0 to 1.0), including web mute. */
    fun setVolume(volume: Float) {
        if (volume.isFinite()) player?.volume = volume.coerceIn(0f, 1f)
    }

    /**
     * Set the playback rate.
     */
    fun setPlaybackRate(rate: Float) {
        player?.setPlaybackSpeed(rate.coerceIn(0.25f, 2f))
    }

    /**
     * Get the current playback position in milliseconds.
     */
    fun getCurrentPosition(): Long {
        return player?.currentPosition ?: 0L
    }

    /**
     * Get the duration in milliseconds.
     */
    fun getDuration(): Long {
        return player?.duration?.takeIf { it != C.TIME_UNSET } ?: 0L
    }

    /**
     * Select an audio track by its index among audio track groups.
     */
    fun setAudioTrack(groupIndex: Int) {
        val player = player ?: return
        val targetGroup = audioTrackGroups.getOrNull(groupIndex) ?: run {
            Timber.w("Audio track group index $groupIndex out of range (${audioTrackGroups.size} groups)")
            return
        }

        Timber.d("Selecting audio track $groupIndex for $videoId")
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .addOverride(TrackSelectionOverride(targetGroup.mediaTrackGroup, listOf(0)))
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .build()
    }

    /**
     * Select a subtitle track by its index among text track groups.
     * Called by the JS proxy when a natively-renderable track (e.g., SubRip)
     * is selected. Enables text tracks and overrides the selection.
     */
    fun setSubtitleTrack(groupIndex: Int) {
        val player = player ?: return
        val targetGroup = subtitleTrackGroups.getOrNull(groupIndex) ?: run {
            Timber.w("Subtitle track group index $groupIndex out of range (${subtitleTrackGroups.size} groups)")
            return
        }

        Timber.d("Selecting subtitle track $groupIndex for $videoId (native rendering)")
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .addOverride(TrackSelectionOverride(targetGroup.mediaTrackGroup, listOf(0)))
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .build()
    }

    /**
     * Disable all subtitle tracks in ExoPlayer.
     * Called when the user selects a non-native subtitle track (handled by
     * the web client) or disables subtitles entirely.
     */
    fun disableSubtitles() {
        val player = player ?: return

        Timber.d("Disabling ExoPlayer subtitles for $videoId")
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_TEXT)
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            .build()

        // Clear subtitle view
        subtitleView?.setCues(emptyList())
    }

    /**
     * Get current debug information from the ExoPlayer instance.
     */
    fun getDebugInfo(): VideoProxyDebugInfo {
        val player = player
        if (player == null) {
            return VideoProxyDebugInfo(
                videoId = videoId,
                hasExoPlayer = false,
                isProxying = currentSourceUrl.isNotEmpty(),
                sourceUrl = webDav?.playbackInfoUrl ?: currentSourceUrl,
                playbackState = "NO_PLAYER (null)",
            )
        }

        val videoFormat = player.videoFormat
        val audioFormat = player.audioFormat

        val playbackStateStr = when (player.playbackState) {
            Player.STATE_IDLE -> if (currentSourceUrl.isEmpty()) "IDLE (no source)" else "IDLE"
            Player.STATE_BUFFERING -> "BUFFERING"
            Player.STATE_READY -> if (player.isPlaying) "PLAYING" else "PAUSED"
            Player.STATE_ENDED -> "ENDED"
            else -> "UNKNOWN(${player.playbackState})"
        }

        val resolutionStr = videoFormat?.let { "${it.width}x${it.height}" } ?: "N/A"
        val frameRateStr = videoFormat?.frameRate?.let {
            if (it > 0) String.format(Locale.US, "%.2f fps", it) else "N/A"
        } ?: "N/A"

        val videoBitrateStr = videoFormat?.bitrate?.takeIf { it > 0 }?.let {
            formatBitrate(it.toLong())
        } ?: "N/A"
        val audioBitrateStr = audioFormat?.bitrate?.takeIf { it > 0 }?.let {
            formatBitrate(it.toLong())
        } ?: "N/A"

        val videoFormatStr = videoFormat?.let {
            buildString {
                append(it.sampleMimeType ?: "unknown")
                it.codecs?.let { codecs -> append(" ($codecs)") }
            }
        } ?: "N/A"

        val audioFormatStr = audioFormat?.let {
            buildString {
                append(it.sampleMimeType ?: "unknown")
                it.channelCount.takeIf { ch -> ch > 0 }?.let { ch -> append(" ${ch}ch") }
                it.sampleRate.takeIf { sr -> sr > 0 }?.let { sr -> append(" ${sr}Hz") }
            }
        } ?: "N/A"

        val renderedFrames = try {
            player.videoDecoderCounters?.renderedOutputBufferCount?.toLong() ?: 0L
        } catch (_: Exception) {
            0L
        }

        val surfaceSizeStr = surfaceView?.let { "${it.width}x${it.height}" } ?: "N/A"

        val isHw = performance.hardwareDecoding

        val subtitleDebug = subtitleTrackGroups.mapIndexed { index, group ->
            val fmt = group.getTrackFormat(0)
            SubtitleDebugInfo(
                index = index,
                language = fmt.language ?: "",
                label = fmt.label ?: "",
                codec = fmt.sampleMimeType ?: "unknown",
                isSelected = group.isTrackSelected(0),
            )
        }

        val textEnabled = C.TRACK_TYPE_TEXT !in
            player.trackSelectionParameters.disabledTrackTypes

        return VideoProxyDebugInfo(
            videoId = videoId,
            hasExoPlayer = true,
            isProxying = currentSourceUrl.isNotEmpty(),
            sourceUrl = webDav?.playbackInfoUrl ?: downloadSpeedMeter.getActiveUrl().ifEmpty { currentSourceUrl },
            playbackState = playbackStateStr,
            videoDecoderName = videoDecoderName,
            audioDecoderName = audioDecoderName,
            videoFormat = videoFormatStr,
            audioFormat = audioFormatStr,
            resolution = resolutionStr,
            frameRate = frameRateStr,
            videoBitrate = videoBitrateStr,
            audioBitrate = audioBitrateStr,
            droppedFrames = droppedFrameCount,
            renderedFrames = renderedFrames,
            bufferPosition = player.bufferedPosition,
            currentPosition = player.currentPosition,
            duration = player.duration.takeIf { it != C.TIME_UNSET } ?: 0L,
            playbackSpeed = player.playbackParameters.speed,
            volume = player.volume * volumeProcessor.gain,
            isHardwareDecoding = isHw,
            surfaceSize = surfaceSizeStr,
            downloadSpeed = formatBitrate(getDownloadSpeedBps()),
            subtitleTracks = subtitleDebug,
            textTrackEnabled = textEnabled,
        )
    }

    /** Actual network bytes received during the last second, expressed in bits per second. */
    fun getDownloadSpeedBps(): Long = downloadSpeedMeter.getDownloadSpeedBps()

    private fun formatBitrate(bps: Long): String {
        return when {
            bps >= 1_000_000 -> String.format(Locale.US, "%.2f Mbps", bps / 1_000_000.0)
            bps >= 1_000 -> String.format(Locale.US, "%.0f kbps", bps / 1_000.0)
            else -> "$bps bps"
        }
    }

    fun setEnhancement(
        plan: String, useNpu: Boolean, ignoreNpuBudget: Boolean, status: (String, String?, Int, JSONObject?) -> Unit,
    ) {
        lastEnhancement = if (plan.isEmpty()) null else EnhancementConfig(plan, useNpu, ignoreNpuBudget, status)
        val sample = EnhancementSample()
        enhancementSample = sample
        val needsGraph = plan.isNotEmpty() && OverlayTrial.available
        if (needsGraph != videoGraphPrimed) {
            videoGraphPrimed = needsGraph
            if (player != null) {
                rebuildPlayer(resumeSource = currentSourceUrl.isNotEmpty())
                return
            }
        }
        if (!needsGraph) return
        player?.let {
            OverlayTrial.apply(it, plan, useNpu, ignoreNpuBudget, compilationActivity = context as? Activity) {
                    state, reason, fps, diagnostics ->
                if (enhancementSample !== sample) return@apply
                sample.npu = diagnostics?.optJSONObject("npu")
                status(state, reason, fps, diagnostics)
            }
        }
    }

    fun npuPlaybackInfo(): JSONObject? = enhancementSample.npu

    fun resetPerformanceSubscription(enabled: Boolean) = performance.resetSubscription(enabled)

    fun samplePerformance() = player?.let {
        performance.sample(it.videoDecoderCounters, it.isPlaying && !isSeeking && !isReleased)
    }

    /** Release the player resources. */
    fun release() {
        if (isReleased) return
        
        Timber.d("Releasing VideoProxyPlayer for $videoId")
        
        isReleased = true
        cancelPendingSliderSeek()
        lastEnhancement = null
        performance.decoderChanged()
        updateKeepScreenOn()
        player?.run {
            removeListener(this@VideoProxyPlayer)
            release()
        }
        player = null
        surfaceView = null
        subtitleView = null
        audioTrackGroups = emptyList()
        subtitleTrackGroups = emptyList()
    }

    // Player.Listener implementation

    override fun onEvents(player: Player, events: Player.Events) {
        if (events.containsAny(
                Player.EVENT_PLAYBACK_STATE_CHANGED,
                Player.EVENT_PLAY_WHEN_READY_CHANGED,
                Player.EVENT_PLAYBACK_SUPPRESSION_REASON_CHANGED,
            )
        ) {
            updateKeepScreenOn()
        }
    }

    override fun onPlaybackStateChanged(playbackState: Int) {
        Timber.d(
            "Playback state changed for $videoId: $playbackState, buffer=$networkBuffer, " +
                "positionMs=${player?.currentPosition}, bufferedMs=${player?.totalBufferedDuration}",
        )
        
        val readyState = when (playbackState) {
            Player.STATE_IDLE -> 0
            Player.STATE_BUFFERING -> if (_currentState.readyState > 0) 2 else 0
            Player.STATE_READY -> 4
            Player.STATE_ENDED -> 4
            else -> 0
        }

        val isBuffering = playbackState == Player.STATE_BUFFERING
        callback.onBuffering(videoId, isBuffering)

        if (playbackState == Player.STATE_ENDED) {
            _currentState = _currentState.copy(
                ended = true,
                paused = true,
                readyState = readyState,
            )
        } else {
            _currentState = _currentState.copy(readyState = readyState, paused = player?.playWhenReady != true)
        }

        if (playbackState == Player.STATE_READY) {
            if (isSeeking) {
                isSeeking = false
                // Skip a few updateProgress() cycles so ExoPlayer's internal position
                // tracker has time to stabilize. player.currentPosition may transiently
                // return 0 right after STATE_READY, causing the progress bar to flash.
                postSeekSkipCount = POST_SEEK_SKIP_CYCLES
                _currentState = _currentState.copy(seeked = true, durationMs = getDuration())
            } else {
                _currentState = _currentState.copy(durationMs = getDuration())
            }
        }

        notifyStateChanged()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) {
        if (isPlaying) hasStartedPlayback = true
        performance.resetWindow()
        Timber.d("Is playing changed for $videoId: $isPlaying")
        // Buffering/suppression does not change HTMLMediaElement.paused.
        _currentState = _currentState.copy(paused = _currentState.ended || player?.playWhenReady != true)
        notifyStateChanged()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        performance.resetWindow()
        _currentState = _currentState.copy(paused = _currentState.ended || !playWhenReady)
        notifyStateChanged()
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        performance.resetWindow()
        if (reason == Player.DISCONTINUITY_REASON_SEEK && isSeeking) {
            // For in-buffer seeks the player stays in STATE_READY and
            // onPlaybackStateChanged(STATE_READY) will NOT re-fire, so isSeeking
            // would never be cleared via that path. Detect this case here: if the
            // player is already STATE_READY when the seek discontinuity fires, the
            // seek was served entirely from the buffer — clear isSeeking and signal
            // JS immediately.
            if (player?.playbackState == Player.STATE_READY) {
                isSeeking = false
                postSeekSkipCount = POST_SEEK_SKIP_CYCLES
                _currentState = _currentState.copy(
                    currentTimeMs = newPosition.positionMs,
                    seeked = true,
                )
                notifyStateChanged()
                return
            }
        }
        // For SEEK discontinuities that go through buffering, or for any other
        // discontinuity reason: only update position if we're still actively seeking
        // (the position should be the seek target). Post-seek discontinuities (e.g.,
        // INTERNAL adjustments) are silently absorbed during the grace period to
        // avoid transient zero positions reaching JS.
        if (isSeeking) {
            _currentState = _currentState.copy(
                currentTimeMs = newPosition.positionMs,
                seeked = false,
            )
            notifyStateChanged()
        } else if (postSeekSkipCount <= 0) {
            _currentState = _currentState.copy(
                currentTimeMs = newPosition.positionMs,
                seeked = false,
            )
            notifyStateChanged()
        } else {
            Timber.d("Suppressed post-seek position discontinuity: ${newPosition.positionMs} ms (grace period)")
        }
    }

    fun retryLoad() {
        webDav?.refresh()
        // prepare() on the same idle player retains the media item, position and playWhenReady.
        player?.prepare()
    }

    override fun onPlayerError(error: PlaybackException) {
        if (shouldRetryWithSoftwareDecoding(error)) {
            Timber.w(error, "Video decoder failed for $videoId, retrying with FFmpeg/software decoding")
            fallbackToSoftware = true
            rebuildPlayer()
            return
        }
        if (webDav != null) return callback.onLoadFailure(videoId, error)
        Timber.e(error, "Player error for $videoId")
        val errorCode = when (error.errorCode) {
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE,
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
            PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
            PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            PlaybackException.ERROR_CODE_TIMEOUT,
            -> return callback.onLoadFailure(videoId, error)
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
            PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED,
            -> 4 // MEDIA_ERR_SRC_NOT_SUPPORTED
            else -> 3 // MEDIA_ERR_DECODE
        }
        val effectiveMode = (if (fallbackToSoftware) VideoDecodingMode.FORCE_SOFTWARE else decodingMode).name
        val safeMessage = redactDiagnosticText(error.message).ifEmpty { error.errorCodeName }
        val details = buildVideoProxyErrorDetails(
            debug = getDebugInfo(),
            reason = "player-error",
            decodingMode = effectiveMode,
            softwareFallback = fallbackToSoftware,
            error = error,
            hardwareDecodeFailed = decodingMode == VideoDecodingMode.FORCE_HARDWARE && isRetryableDecodeError(error),
        )
        callback.onError(videoId, errorCode, safeMessage, details)
    }

    private fun shouldRetryWithSoftwareDecoding(error: PlaybackException): Boolean {
        if (decodingMode != VideoDecodingMode.PREFER_HARDWARE || fallbackToSoftware || currentSourceUrl.isEmpty()) return false
        return isRetryableDecodeError(error)
    }

    private fun isRetryableDecodeError(error: PlaybackException): Boolean {
        if (error.cause is MediaCodecDecoderException) return true
        return when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            -> true
            else -> false
        }
    }

    fun updateDecodingMode(mode: VideoDecodingMode) {
        if (mode == decodingMode) return
        decodingMode = mode
        fallbackToSoftware = false
        rebuildPlayer()
    }

    private fun rebuildPlayer(resumeSource: Boolean = true) {
        cancelPendingSliderSeek()
        val oldPlayer = player ?: return
        val mediaItem = oldPlayer.currentMediaItem.takeIf { resumeSource }
        val resumePositionMs = oldPlayer.currentPosition.takeIf { it > 0 }
            ?: _currentState.currentTimeMs.coerceAtLeast(0L)
        val playWhenReady = oldPlayer.playWhenReady
        val volume = oldPlayer.volume
        val playbackParameters = oldPlayer.playbackParameters
        val savedTrackSelectionParams = oldPlayer.trackSelectionParameters

        oldPlayer.removeListener(this)
        oldPlayer.release()
        player = null
        audioTrackGroups = emptyList()
        subtitleTrackGroups = emptyList()
        reportedVideoSize = VideoSize.UNKNOWN
        videoDecoderName = "N/A"
        audioDecoderName = "N/A"
        performance.decoderChanged()
        postSeekSkipCount = 0

        val newPlayer = buildPlayer()
        player = newPlayer
        surfaceView?.let { newPlayer.setVideoSurfaceView(it) }
        newPlayer.trackSelectionParameters = savedTrackSelectionParams
        newPlayer.volume = volume
        newPlayer.playbackParameters = playbackParameters
        lastEnhancement?.let { config ->
            setEnhancement(config.plan, config.useNpu, config.ignoreNpuBudget, config.status)
        }

        newPlayer.playWhenReady = playWhenReady
        if (mediaItem != null) {
            newPlayer.setMediaItem(mediaItem, resumePositionMs)
            newPlayer.prepare()
        }
        updateKeepScreenOn()
    }

    override fun onTracksChanged(tracks: Tracks) {
        Timber.d("Tracks changed for $videoId: ${tracks.groups.size} groups")

        // Media3 may otherwise continue with audio alone when no video decoder matches.
        if (tracks.containsType(C.TRACK_TYPE_VIDEO) && !tracks.isTypeSelected(C.TRACK_TYPE_VIDEO)) {
            val effectiveMode = if (fallbackToSoftware) VideoDecodingMode.FORCE_SOFTWARE else decodingMode
            val unselectedTracks = tracks.groups
                .filter { it.type == C.TRACK_TYPE_VIDEO }
                .flatMap { group ->
                    (0 until group.length).map { trackIndex ->
                        val fmt = group.getTrackFormat(trackIndex)
                        buildList {
                            fmt.sampleMimeType?.takeIf { it.isNotBlank() }?.let(::add)
                            fmt.codecs?.takeIf { it.isNotBlank() }?.let { add("($it)") }
                            if (fmt.width > 0 && fmt.height > 0) add("${fmt.width}x${fmt.height}")
                        }.joinToString(" ").ifEmpty { "unknown" }
                    }
                }
                .distinct()
            val details = buildVideoProxyErrorDetails(
                debug = getDebugInfo(),
                reason = "no-video-decoder",
                decodingMode = effectiveMode.name,
                softwareFallback = fallbackToSoftware,
                unselectedVideoTracks = unselectedTracks,
                hardwareDecodeFailed = effectiveMode == VideoDecodingMode.FORCE_HARDWARE,
            )
            player?.stop()
            callback.onError(videoId, 4, "No compatible video decoder for $effectiveMode", details)
            return
        }

        audioTrackGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        subtitleTrackGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }

        val audioTracks = audioTrackGroups.mapIndexed { index, group ->
            buildTrackInfo(index, group)
        }
        val subtitleTracks = subtitleTrackGroups.mapIndexed { index, group ->
            buildTrackInfo(index, group)
        }

        Timber.d("Audio tracks: ${audioTracks.size}, Subtitle tracks: ${subtitleTracks.size}")
        callback.onTracksChanged(videoId, audioTracks, subtitleTracks)
    }

    @Suppress("DEPRECATION")
    override fun onCues(cueGroup: CueGroup) {
        // Forward cues to SubtitleView for natively-rendered tracks (e.g., SubRip).
        // When ExoPlayer's text tracks are disabled (for non-native codecs),
        // this callback is not called, so no action is needed.
        subtitleView?.setCues(cueGroup.cues)
    }

    private fun reportInputSize(format: Format) {
        if (format.width <= 0 || format.height <= 0) return
        val ratio = format.pixelWidthHeightRatio.takeIf { it > 0 && it.isFinite() } ?: 1f
        val size = if (format.rotationDegrees == 90 || format.rotationDegrees == 270) {
            VideoSize(format.height, format.width, 1f / ratio)
        } else {
            VideoSize(format.width, format.height, ratio)
        }
        reportVideoSize(size)
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        if (videoSize.width > 0 && videoSize.height > 0) reportVideoSize(videoSize)
    }

    private fun reportVideoSize(videoSize: VideoSize) {
        if (videoSize == reportedVideoSize) return
        reportedVideoSize = videoSize
        Timber.d("Video size changed for $videoId: ${videoSize.width}x${videoSize.height} pixelRatio=${videoSize.pixelWidthHeightRatio}")
        // Media3 can report the enhanced output size. The Web preset resolver needs the decoded size.
        val format = player?.videoFormat
        val useInput = OverlayTrial.available && format != null && format.width > 0 && format.height > 0 &&
            (format.rotationDegrees == 0 || format.rotationDegrees == 180)
        if (useInput && format != null) callback.onVideoSizeChanged(videoId, format.width, format.height, format.pixelWidthHeightRatio)
        else callback.onVideoSizeChanged(videoId, videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio)
    }

    override fun onRenderedFirstFrame() {
        Timber.d("Rendered first frame for $videoId")
        callback.onRenderedFirstFrame(videoId)
    }

    /**
     * Build a [ProxyTrackInfo] from a [Tracks.Group].
     * Uses the first format in the group as representative.
     */
    private fun buildTrackInfo(index: Int, group: Tracks.Group): ProxyTrackInfo {
        val format: Format = group.getTrackFormat(0)
        return ProxyTrackInfo(
            index = index,
            language = format.language,
            label = format.label,
            codec = format.sampleMimeType,
            channelCount = format.channelCount,
            isDefault = format.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
            isForced = format.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
            isSelected = group.isTrackSelected(0),
        )
    }

    /**
     * Update current time and notify state changed.
     * This should be called periodically during playback.
     * Skipped while a seek is in progress to avoid sending stale positions.
     */
    fun updateProgress() {
        val player = player ?: return
        if (isSeeking) return
        if (postSeekSkipCount > 0) {
            postSeekSkipCount--
            return
        }
        if (player.playbackState == Player.STATE_READY && player.isPlaying) {
            _currentState = _currentState.copy(
                currentTimeMs = player.currentPosition,
                seeked = false,
            )
            notifyStateChanged()
        }
    }

    private fun notifyStateChanged() {
        _currentState = _currentState.copy(
            bufferedPositionMs = player?.bufferedPosition?.coerceAtLeast(0) ?: 0,
            seekable = player?.isCurrentMediaItemSeekable == true,
        )
        callback.onStateChanged(videoId, _currentState)
    }
}
