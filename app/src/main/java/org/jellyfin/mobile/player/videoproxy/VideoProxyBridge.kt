package org.jellyfin.mobile.player.videoproxy

import android.content.res.Resources
import android.os.SystemClock
import android.webkit.JavascriptInterface
import kotlinx.coroutines.channels.Channel
import org.jellyfin.mobile.R
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.network.webdav.WebDavMountResolver
import org.jellyfin.mobile.player.VideoDecodingMode
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * JavaScript bridge interface for video element proxy.
 * This class provides methods that can be called from JavaScript to control
 * the native ExoPlayer instance that renders video content.
 */
@Suppress("unused")
class VideoProxyBridge(
    private val appPreferences: AppPreferences,
    private val videoProxyEventChannel: Channel<VideoProxyEvent>,
    private val webDav: WebDavMountResolver,
    private val resources: Resources,
) {
    private companion object {
        const val MAX_COPY_TEXT_LENGTH = 16384
    }
    /**
     * Check if video proxy mode is enabled.
     */
    @JavascriptInterface
    fun isEnabled(): Boolean = appPreferences.videoProxyEnabled

    @JavascriptInterface
    fun isWebDavAlias(url: String): Boolean = webDav.match(url) != null

    @JavascriptInterface
    fun supportsGpuMenu(): Boolean = OverlayTrial.available

    @JavascriptInterface
    fun setGpuEnhancement(videoId: String, revision: Int, plan: String) {
        if (!OverlayTrial.available || videoId.length > 256 || plan.length > 65536) return
        videoProxyEventChannel.trySend(VideoProxyEvent.SetEnhancement(videoId, revision, plan))
    }

    @JavascriptInterface
    fun getOverlaySettings(): String = JSONObject().apply {
        put("mode", appPreferences.videoProxyDecodingMode.name)
        put("modes", JSONArray(VideoDecodingMode.entries.map { mode ->
            JSONObject().apply {
                put("id", mode.name)
                put("title", resources.getString(mode.titleRes))
                put("summary", resources.getString(mode.summaryRes))
            }
        }))
        put("volume", appPreferences.videoProxyVolume)
        put("maxVolume", AppPreferences.MAX_VIDEO_PROXY_VOLUME)
        put("volumeHelp", resources.getString(R.string.pref_video_proxy_volume_summary))
        put("muted", resources.getString(R.string.pref_video_proxy_volume_muted))
        put("reduced", resources.getString(R.string.pref_video_proxy_volume_reduced))
        put("normal", resources.getString(R.string.pref_video_proxy_volume_normal))
        put("boosted", resources.getString(R.string.pref_video_proxy_volume_boost))
    }.toString()

    @JavascriptInterface
    fun setDecodingMode(videoId: String, value: String) {
        val mode = VideoDecodingMode.entries.firstOrNull { it.name == value } ?: return
        videoProxyEventChannel.trySend(VideoProxyEvent.SetDecodingMode(videoId, mode))
    }

    @JavascriptInterface
    fun isForceHardwareWebFallbackEnabled(): Boolean = appPreferences.videoProxyForceHwWebFallback

    @JavascriptInterface
    fun setVolumeBoost(videoId: String, percent: Int) {
        if (percent !in 0..AppPreferences.MAX_VIDEO_PROXY_VOLUME) return
        videoProxyEventChannel.trySend(VideoProxyEvent.SetVolumeBoost(videoId, percent))
    }

    @JavascriptInterface
    fun showDecodingMode() {
        videoProxyEventChannel.trySend(VideoProxyEvent.ShowDecodingMode)
    }

    @JavascriptInterface
    fun showVolumeControl() {
        videoProxyEventChannel.trySend(VideoProxyEvent.ShowVolumeControl)
    }

    @JavascriptInterface
    fun copyText(text: String) {
        if (text.isNotEmpty() && text.length <= MAX_COPY_TEXT_LENGTH) {
            videoProxyEventChannel.trySend(VideoProxyEvent.CopyText(text))
        }
    }

    /**
     * Check if hardware decoding is preferred.
     */
    @JavascriptInterface
    fun isHardwareDecodingEnabled(): Boolean = appPreferences.videoProxyDecodingMode != VideoDecodingMode.FORCE_SOFTWARE

    /**
     * Called when a video element is created and needs to be proxied.
     * @param videoId Unique identifier for the video element
     */
    @JavascriptInterface
    fun onVideoElementCreated(videoId: String) {
        Timber.d("Video element created: $videoId")
        videoProxyEventChannel.trySend(VideoProxyEvent.VideoCreated(videoId))
    }

    /**
     * Called when a video element is destroyed.
     * @param videoId Unique identifier for the video element
     */
    @JavascriptInterface
    fun onVideoElementDestroyed(videoId: String) {
        Timber.d("Video element destroyed: $videoId")
        videoProxyEventChannel.trySend(VideoProxyEvent.VideoDestroyed(videoId))
    }

    /**
     * Called when the video source is set.
     * @param videoId Unique identifier for the video element
     * @param src The video source URL
     */
    @JavascriptInterface
    fun setSource(videoId: String, src: String) {
        Timber.d("Set source for $videoId")
        videoProxyEventChannel.trySend(VideoProxyEvent.SetSource(videoId, src))
    }

    /**
     * Called when play() is invoked on the video element.
     * @param videoId Unique identifier for the video element
     */
    @JavascriptInterface
    fun play(videoId: String) {
        Timber.d("Play video: $videoId")
        videoProxyEventChannel.trySend(VideoProxyEvent.Play(videoId))
    }

    /**
     * Called when pause() is invoked on the video element.
     * @param videoId Unique identifier for the video element
     */
    @JavascriptInterface
    fun pause(videoId: String) {
        Timber.d("Pause video: $videoId")
        videoProxyEventChannel.trySend(VideoProxyEvent.Pause(videoId))
    }

    /**
     * Called when currentTime is set on the video element.
     * @param videoId Unique identifier for the video element
     * @param timeMs The seek position in milliseconds
     */
    @JavascriptInterface
    fun seek(videoId: String, timeMs: Long) {
        Timber.d("Seek video $videoId to $timeMs ms")
        videoProxyEventChannel.trySend(VideoProxyEvent.Seek(videoId, timeMs))
    }

    @JavascriptInterface
    fun seekFromSlider(videoId: String, timeMs: Long) {
        videoProxyEventChannel.trySend(VideoProxyEvent.Seek(videoId, timeMs, fromSlider = true))
    }

    /**
     * Called when volume is set on the video element.
     * @param videoId Unique identifier for the video element
     * @param volume The volume level (0.0 to 1.0)
     */
    @JavascriptInterface
    fun setVolume(videoId: String, volume: Float) {
        Timber.d("Set volume for $videoId: $volume")
        videoProxyEventChannel.trySend(VideoProxyEvent.SetVolume(videoId, volume))
    }

    /**
     * Called when playbackRate is set on the video element.
     * @param videoId Unique identifier for the video element
     * @param rate The playback rate (1.0 = normal speed)
     */
    @JavascriptInterface
    fun setPlaybackRate(videoId: String, rate: Float) {
        Timber.d("Set playback rate for $videoId: $rate")
        videoProxyEventChannel.trySend(VideoProxyEvent.SetPlaybackRate(videoId, rate))
    }

    /**
     * Called to update the video element position and size.
     * @param videoId Unique identifier for the video element
     * @param boundsJson JSON object containing x, y, width, height
     */
    @JavascriptInterface
    fun updateBounds(videoId: String, boundsJson: String) {
        try {
            val json = JSONObject(boundsJson)
            val bounds = VideoBounds(
                x = json.getDouble("x").toFloat(),
                y = json.getDouble("y").toFloat(),
                width = json.getDouble("width").toFloat(),
                height = json.getDouble("height").toFloat(),
                viewportWidth = json.optDouble("viewportWidth", 0.0).toFloat(),
                objectFit = json.optString("objectFit", "contain"),
            )
            videoProxyEventChannel.trySend(VideoProxyEvent.UpdateBounds(videoId, bounds))
        } catch (e: Exception) {
            Timber.e(e, "Failed to parse bounds JSON")
        }
    }

    /**
     * Called when the video element visibility changes.
     * @param videoId Unique identifier for the video element
     * @param visible Whether the video element is visible
     */
    @JavascriptInterface
    fun setVisibility(videoId: String, visible: Boolean) {
        Timber.d("Set visibility for $videoId: $visible")
        videoProxyEventChannel.trySend(VideoProxyEvent.SetVisibility(videoId, visible))
    }

    /**
     * Called when fullscreen mode is requested.
     * @param videoId Unique identifier for the video element
     * @param fullscreen Whether fullscreen mode is enabled
     */
    @JavascriptInterface
    fun setFullscreen(videoId: String, fullscreen: Boolean) {
        Timber.d("Set fullscreen for $videoId: $fullscreen")
        videoProxyEventChannel.trySend(VideoProxyEvent.SetFullscreen(videoId, fullscreen))
    }

    /**
     * Called when the user selects a different audio track via the web OSD.
     * @param videoId Unique identifier for the video element
     * @param trackIndex The index of the audio track group to select
     */
    @JavascriptInterface
    fun setAudioTrack(videoId: String, trackIndex: Int) {
        Timber.d("Set audio track for $videoId: $trackIndex")
        videoProxyEventChannel.trySend(VideoProxyEvent.SetAudioTrack(videoId, trackIndex))
    }

    /**
     * Called when the user selects a different subtitle track via the web OSD.
     * @param videoId Unique identifier for the video element
     * @param trackIndex The index of the subtitle track group to select
     */
    @JavascriptInterface
    fun setSubtitleTrack(videoId: String, trackIndex: Int) {
        Timber.d("Set subtitle track for $videoId: $trackIndex")
        videoProxyEventChannel.trySend(VideoProxyEvent.SetSubtitleTrack(videoId, trackIndex))
    }

    /**
     * Called when the user disables all subtitle tracks via the web OSD.
     * @param videoId Unique identifier for the video element
     */
    @JavascriptInterface
    fun disableSubtitleTrack(videoId: String) {
        Timber.d("Disable subtitle track for $videoId")
        videoProxyEventChannel.trySend(VideoProxyEvent.DisableSubtitleTrack(videoId))
    }

    /** Clock handshake; elapsed time includes sleep and never uses the device wall clock. */
    @JavascriptInterface
    fun getPerformanceClockMs(): Long = SystemClock.elapsedRealtime()

    /**
     * Subscribe to native statistics while Jellyfin's playback info panel is visible.
     */
    @JavascriptInterface
    fun setPlaybackInfoVisible(
        visible: Boolean,
        generation: String,
        videoId: String,
        scopeJson: String,
        collectPerformance: Boolean,
    ) {
        val scope = if (scopeJson.isEmpty()) {
            null
        } else {
            runCatching { JSONObject(scopeJson) }.getOrNull() ?: return
        }
        videoProxyEventChannel.trySend(
            VideoProxyEvent.SetPlaybackInfoVisible(visible, generation, videoId, scope, collectPerformance),
        )
    }

    /**
     * Called when a blob: URL is detected and we need to resolve the real
     * direct-play URL via the Jellyfin API (similar to ExternalPlayer).
     * @param videoId Unique identifier for the video element
     * @param itemId The Jellyfin item ID (UUID string)
     * @param mediaSourceId The media source ID (may be empty)
     */
    @JavascriptInterface
    fun resolveAndSetSource(videoId: String, itemId: String, mediaSourceId: String) {
        Timber.d("Resolve and set source for $videoId: itemId=$itemId, mediaSourceId=$mediaSourceId")
        videoProxyEventChannel.trySend(
            VideoProxyEvent.ResolveAndSetSource(videoId, itemId, mediaSourceId),
        )
    }

    /**
     * Check if a URL should be handled by the proxy (Direct Play only).
     * @param url The video URL to check
     * @return true if the URL should be proxied, false otherwise
     */
    @JavascriptInterface
    fun shouldProxyUrl(url: String): Boolean {
        // Reject non-HTTP(S) URLs that ExoPlayer cannot handle.
        // blob: URLs are created by the browser via URL.createObjectURL(MediaSource)
        // for hls.js MSE playback — these are browser-internal references.
        // data: URLs are also browser-only constructs.
        if (url.startsWith("blob:") || url.startsWith("data:")) {
            Timber.d("Should proxy URL: false (unsupported scheme) - ${url.take(80)}")
            return false
        }

        // Only proxy direct play URLs, not transcoding/HLS streams.
        // HLS streams are handled by hls.js in the WebView via MSE (blob: URLs,
        // filtered above). Even if somehow a raw .m3u8 URL reaches here, we
        // skip it because intercepting hls.js's MSE pipeline breaks playback.
        val isTranscoding = url.contains("/videos/") && (
            url.contains("/master.m3u8") ||
            url.contains("/main.m3u8") ||
            url.contains("/stream.m3u8") ||
            url.contains("TranscodingContainer=")
        )
        val shouldProxy = !isTranscoding && appPreferences.videoProxyEnabled
        Timber.d("Should proxy URL: $shouldProxy (isTranscoding=$isTranscoding)")
        return shouldProxy
    }
}

/**
 * Represents the bounds of a video element.
 */
data class VideoBounds(
    val x: Float,
    val y: Float,
    val width: Float,
    val height: Float,
    val viewportWidth: Float = 0f,
    val objectFit: String = "contain",
)

/**
 * Sealed class representing events from JavaScript to native.
 */
sealed class VideoProxyEvent {
    data class SetDecodingMode(val videoId: String, val mode: VideoDecodingMode) : VideoProxyEvent()
    data class SetVolumeBoost(val videoId: String, val percent: Int) : VideoProxyEvent()
    data object ShowDecodingMode : VideoProxyEvent()
    data object ShowVolumeControl : VideoProxyEvent()
    data class CopyText(val text: String) : VideoProxyEvent()
    data class SetEnhancement(val videoId: String, val revision: Int, val plan: String) : VideoProxyEvent()
    data class VideoCreated(val videoId: String) : VideoProxyEvent()
    data class VideoDestroyed(val videoId: String) : VideoProxyEvent()
    data class SetSource(val videoId: String, val src: String) : VideoProxyEvent()
    data class Play(val videoId: String) : VideoProxyEvent()
    data class Pause(val videoId: String) : VideoProxyEvent()
    data class Seek(val videoId: String, val timeMs: Long, val fromSlider: Boolean = false) : VideoProxyEvent()
    data class SetVolume(val videoId: String, val volume: Float) : VideoProxyEvent()
    data class SetPlaybackRate(val videoId: String, val rate: Float) : VideoProxyEvent()
    data class UpdateBounds(val videoId: String, val bounds: VideoBounds) : VideoProxyEvent()
    data class SetVisibility(val videoId: String, val visible: Boolean) : VideoProxyEvent()
    data class SetFullscreen(val videoId: String, val fullscreen: Boolean) : VideoProxyEvent()
    data class SetAudioTrack(val videoId: String, val trackIndex: Int) : VideoProxyEvent()
    data class SetSubtitleTrack(val videoId: String, val trackIndex: Int) : VideoProxyEvent()
    data class DisableSubtitleTrack(val videoId: String) : VideoProxyEvent()
    data class ResolveAndSetSource(val videoId: String, val itemId: String, val mediaSourceId: String) : VideoProxyEvent()
    data class SetPlaybackInfoVisible(
        val visible: Boolean,
        val generation: String,
        val videoId: String,
        val scope: JSONObject?,
        val collectPerformance: Boolean,
    ) : VideoProxyEvent()
}
