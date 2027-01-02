package org.jellyfin.mobile.player.videoproxy

import android.os.SystemClock
import android.webkit.WebView
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.mediacodec.MediaCodecDecoderException
import androidx.media3.exoplayer.mediacodec.MediaCodecRenderer
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

private const val MAX_CAUSE_DEPTH = 8
private const val MAX_REPORTED_CAUSES = 6
private val DIAGNOSTIC_URL_REGEX = Regex("https?://[^\\s\"'<>]+", RegexOption.IGNORE_CASE)
private val DIAGNOSTIC_SECRET_PARAM_REGEX = Regex(
    "((?:api_key|apikey|access_token|token|password|pw|sign|signature|auth_key)=)[^&\\s\"']+",
    RegexOption.IGNORE_CASE,
)

// The panel also uses this string for long-press copy. Signed URLs can use arbitrary parameter names.
internal fun playbackInfoUrl(source: String): String {
    if (source.startsWith("webdav://")) return source
    val url = source.toHttpUrlOrNull() ?: return if (source.startsWith("http", ignoreCase = true)) {
        "***"
    } else {
        source.substringBefore('?').substringBefore('#')
    }
    val maskedQuery = url.encodedQuery?.split('&')?.joinToString("&") { parameter ->
        if ('=' in parameter) parameter.substringBefore('=') + "=***" else "***"
    }
    return url.newBuilder().username("").password("").encodedQuery(maskedQuery).fragment(null).build().toString()
}

internal fun redactDiagnosticText(text: String?): String {
    if (text.isNullOrBlank()) return ""
    val urlsMasked = DIAGNOSTIC_URL_REGEX.replace(text) { match ->
        val raw = match.value
        val trimmed = raw.trimEnd(')', ',', ';')
        val suffix = raw.substring(trimmed.length)
        playbackInfoUrl(trimmed) + suffix
    }
    return DIAGNOSTIC_SECRET_PARAM_REGEX.replace(urlsMasked, "$1***")
}

private fun formatCauseChain(error: Throwable): JSONArray {
    val items = mutableListOf<String>()
    generateSequence<Throwable>(error) { it.cause }
        .take(MAX_REPORTED_CAUSES)
        .forEach { cause ->
            val msg = redactDiagnosticText(cause.message)
            val entry = if (msg.isNotEmpty()) "${cause.javaClass.simpleName}: $msg" else cause.javaClass.simpleName
            if (items.lastOrNull() != entry) items.add(entry)
        }
    return JSONArray(items)
}

@UnstableApi
internal fun buildVideoProxyErrorDetails(
    debug: VideoProxyDebugInfo,
    reason: String,
    decodingMode: String,
    softwareFallback: Boolean,
    error: PlaybackException? = null,
    unselectedVideoTracks: List<String> = emptyList(),
    hardwareDecodeFailed: Boolean = false,
): JSONObject = JSONObject().apply {
    put("backend", "android-exoplayer-proxy")
    put("reason", reason)
    put("decodingMode", decodingMode)
    put("softwareFallback", softwareFallback)
    if (hardwareDecodeFailed) put("hardwareDecodeFailed", true)
    put("playbackState", debug.playbackState)
    if (debug.sourceUrl.isNotEmpty()) put("sourceUrl", playbackInfoUrl(debug.sourceUrl))
    listOf(
        "videoDecoderName" to debug.videoDecoderName,
        "audioDecoderName" to debug.audioDecoderName,
        "videoFormat" to debug.videoFormat,
        "audioFormat" to debug.audioFormat,
        "resolution" to debug.resolution,
    ).forEach { (key, value) ->
        if (value.isNotEmpty() && value != "N/A") put(key, value)
    }
    debug.isHardwareDecoding?.let { put("isHardwareDecoding", it) }
    put("currentPositionMs", debug.currentPosition)
    put("bufferedPositionMs", debug.bufferPosition)
    if (unselectedVideoTracks.isNotEmpty()) put("unselectedVideoTracks", JSONArray(unselectedVideoTracks))
    if (error != null) {
        put("exoErrorCode", error.errorCode)
        put("exoErrorCodeName", error.errorCodeName)
        val causes = generateSequence<Throwable>(error) { it.cause }.take(MAX_CAUSE_DEPTH).toList()
        causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode?.let {
            put("httpStatus", it)
        }
        causes.filterIsInstance<MediaCodecDecoderException>().firstOrNull()?.let { codecError ->
            codecError.codecInfo?.name?.takeIf { it.isNotBlank() }?.let { put("codecName", it) }
            codecError.diagnosticInfo?.takeIf { it.isNotBlank() }?.let { put("codecDiagnosticInfo", redactDiagnosticText(it)) }
        }
        causes.filterIsInstance<MediaCodecRenderer.DecoderInitializationException>().firstOrNull()?.let { initError ->
            initError.codecInfo?.name?.takeIf { it.isNotBlank() }?.let { putIfAbsent("codecName", it) }
            initError.diagnosticInfo?.takeIf { it.isNotBlank() }?.let { putIfAbsent("codecDiagnosticInfo", redactDiagnosticText(it)) }
            initError.mimeType?.takeIf { it.isNotBlank() }?.let { put("codecMimeType", it) }
            put("secureDecoderRequired", initError.secureDecoderRequired)
        }
        val formattedCauses = formatCauseChain(error)
        if (formattedCauses.length() > 0) put("causes", formattedCauses)
    }
}

private fun JSONObject.putIfAbsent(key: String, value: Any) {
    if (!has(key)) put(key, value)
}

internal fun buildResolveErrorDetails(
    phase: String,
    itemId: String,
    mediaSourceId: String,
    error: Throwable? = null,
): JSONObject = JSONObject().apply {
    put("backend", "android-exoplayer-proxy")
    put("reason", phase)
    put("itemId", itemId)
    if (mediaSourceId.isNotEmpty()) put("mediaSourceId", mediaSourceId)
    if (error != null) {
        val formattedCauses = formatCauseChain(error)
        if (formattedCauses.length() > 0) put("causes", formattedCauses)
    }
}

/** Statistics exposed to the web playback info panel, including the active source URL. */
fun VideoProxyDebugInfo.toPlaybackInfoJson(): JSONObject = JSONObject().apply {
    put("videoId", videoId)
    put("isProxying", isProxying)
    put("sourceUrl", playbackInfoUrl(sourceUrl))
    put("playbackState", playbackState)
    put("videoDecoderName", videoDecoderName)
    put("audioDecoderName", audioDecoderName)
    put("videoFormat", videoFormat)
    put("audioFormat", audioFormat)
    put("resolution", resolution)
    put("frameRate", frameRate)
    put("videoBitrate", videoBitrate)
    put("audioBitrate", audioBitrate)
    put("droppedFrames", droppedFrames)
    put("renderedFrames", renderedFrames)
    put("bufferPosition", bufferPosition)
    put("currentPosition", currentPosition)
    put("duration", duration)
    put("playbackSpeed", playbackSpeed)
    put("volume", volume)
    put("isHardwareDecoding", isHardwareDecoding ?: JSONObject.NULL)
    put("surfaceSize", surfaceSize)
    put("downloadSpeed", downloadSpeed)
    put("textTrackEnabled", textTrackEnabled)
    val tracks = subtitleTracks.map { track ->
        JSONObject().apply {
            put("index", track.index)
            put("language", track.language)
            put("label", track.label)
            put("codec", track.codec)
            put("isSelected", track.isSelected)
        }
    }
    put("subtitleTracks", JSONArray(tracks))
}

/** Owns the optional statistics subscription, never the player's playback lifecycle. */
@UnstableApi
class VideoProxyPlaybackInfoReporter(
    private val players: Map<String, VideoProxyPlayer>,
    private val publish: (JSONObject) -> Unit,
) {
    private companion object {
        const val WARNING_INTERVAL_MS = 30000L
    }

    private var subscription: VideoProxyEvent.SetPlaybackInfoVisible? = null
    private var foreground = true
    private var lastWarningAt = -WARNING_INTERVAL_MS

    fun subscribe(event: VideoProxyEvent.SetPlaybackInfoVisible, view: WebView?) {
        subscription = event.takeIf { it.visible }
        resetSampling()
        update(view)
    }

    fun setForeground(value: Boolean) {
        foreground = value
        resetSampling()
    }

    fun release() {
        subscription = null
        foreground = false
        resetSampling()
    }

    private fun resetSampling() {
        val batch = subscription
        players.forEach { (videoId, player) ->
            val enabled = foreground && batch?.collectPerformance == true && batch.videoId == videoId
            player.resetPerformanceSubscription(enabled)
        }
    }

    fun update(view: WebView?) {
        val batch = subscription ?: return
        if (!foreground || view == null) return
        // Statistics failures must never propagate into playback or event handling.
        runCatching { publish(payload(batch, view)) }.onFailure {
            val now = SystemClock.elapsedRealtime()
            if (now - lastWarningAt >= WARNING_INTERVAL_MS) {
                lastWarningAt = now
                Timber.w("Unable to sample video proxy playback information")
            }
        }
    }

    private fun payload(batch: VideoProxyEvent.SetPlaybackInfoVisible, view: WebView): JSONObject {
        val sampledPlayers = if (batch.videoId.isEmpty()) players.values else listOfNotNull(players[batch.videoId])
        val samples = sampledPlayers.map { player ->
            player.getDebugInfo().toPlaybackInfoJson().apply {
                player.npuPlaybackInfo()?.let { put("npu", it) }
                // Legacy diagnostics do not need performance samples.
                if (batch.collectPerformance && batch.videoId.isNotEmpty()) {
                    player.samplePerformance()?.let { put("performance", it) }
                }
            }
        }
        val cutoutType = WindowInsetsCompat.Type.displayCutout()
        val insets = ViewCompat.getRootWindowInsets(view)?.getInsets(cutoutType) ?: Insets.NONE
        return JSONObject().apply {
            put("generation", batch.generation)
            put("scope", batch.scope ?: JSONObject.NULL)
            put("players", JSONArray(samples))
            put("viewportWidth", view.width)
            put(
                "safeArea",
                JSONObject().apply {
                    put("left", insets.left)
                    put("right", insets.right)
                },
            )
        }
    }
}
