package org.jellyfin.mobile.player.videoproxy

import android.view.ContextThemeWrapper
import android.view.View
import androidx.core.content.ContextCompat
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import com.google.android.material.snackbar.Snackbar
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.jellyfin.mobile.network.webdav.WebDavFailure
import org.jellyfin.mobile.network.webdav.webDavMessage
import org.jellyfin.mobile.R

/** One recovery budget per overlay and source. A brief READY transition may still be a broken stream. */
@UnstableApi
internal class VideoLoadRecovery(
    private val host: View,
    private val scope: CoroutineScope,
    private val onStopped: () -> Unit,
) {
    private companion object {
        val retryDelaysMs = longArrayOf(1_000, 2_000, 4_000, 8_000, 12_000, 12_000)
    }

    private var attempts = 0
    private var failedAt = 0L
    private var pending: Job? = null
    private var snackbar: Snackbar? = null
    private var manualRetry: (() -> Unit)? = null

    fun progress(positionMs: Long) {
        if (positionMs - failedAt >= 10_000) attempts = 0
    }

    fun cancel() {
        pending?.cancel()
        dismissSnackbar()
        manualRetry = null
    }

    private fun dismissSnackbar() {
        val current = snackbar
        snackbar = null
        current?.dismiss()
    }

    fun retryIfStopped() {
        val retry = manualRetry ?: return
        manualRetry = null
        dismissSnackbar()
        attempts = 0
        retry()
    }

    fun failed(player: VideoProxyPlayer, error: Throwable, retry: () -> Unit) {
        val causes = generateSequence(error) { it.cause }.take(12).toList()
        val status = causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
        val playback = error as? PlaybackException
        val transient = when {
            causes.any { it is WebDavFailure } -> false
            status != null -> status in listOf(408, 429) || status in 500..599
            playback == null -> true
            else -> playback.errorCode in listOf(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                PlaybackException.ERROR_CODE_TIMEOUT,
            )
        }
        failedAt = player.getCurrentPosition()
        pending?.cancel()
        // A previously working stream may temporarily return an HTTP error on a range request.
        val interrupted = playback != null && player.hasStartedPlayback
        val limit = when {
            interrupted && transient -> retryDelaysMs.size
            transient -> 3
            player.webDav != null -> 0
            interrupted && playback.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> 2
            else -> 0
        }
        if (attempts < limit) {
            onStopped()
            val waitMs = retryDelaysMs[attempts++]
            pending = scope.launch {
                delay(waitMs)
                // A user or lifecycle pause during backoff defers recovery to the next play command.
                if (interrupted && player.currentState.paused) {
                    manualRetry = retry
                } else {
                    retry()
                }
            }
            return
        }

        val title = player.webDav?.let { error.webDavMessage(host.context, it.name) }
            ?: host.context.getString(R.string.video_load_failed)
        stopped(player, title, diagnostics(causes, status, playback), retry)
    }

    private fun diagnostics(causes: List<Throwable>, status: Int?, playback: PlaybackException?): String =
        buildList {
            if (status != null) add("HTTP $status")
            if (playback != null) add("${playback.errorCodeName} (${playback.errorCode})")
            // Display diagnostic identifiers only. Exception messages may contain signed URLs.
            val netError = causes.firstNotNullOfOrNull { Regex("net::ERR_[A-Z_0-9]+").find(it.message.orEmpty())?.value }
            add(netError ?: causes.last().javaClass.simpleName)
        }.joinToString("\n").replace("_", "_\u200B")

    fun resolutionFailed(player: VideoProxyPlayer, title: String, error: Throwable, retry: () -> Unit) {
        failedAt = player.getCurrentPosition()
        stopped(player, title, diagnostics(listOf(error), (error as? OpenListResolver.Failure)?.status, null), retry)
    }

    private fun stopped(player: VideoProxyPlayer, contextTitle: String, detail: String, retry: () -> Unit) {
        manualRetry = retry
        onStopped()
        dismissSnackbar()
        val context = ContextThemeWrapper(host.context, R.style.AppTheme_Settings)
        val message = contextTitle + "\n" +
            context.getString(R.string.video_load_details, failedAt / 1000, attempts, detail)
        snackbar = Snackbar.make(context, host, message, Snackbar.LENGTH_INDEFINITE)
            .setBackgroundTint(ContextCompat.getColor(context, R.color.settings_surface_container_highest))
            .setTextColor(ContextCompat.getColor(context, R.color.settings_on_surface))
            .setActionTextColor(ContextCompat.getColor(context, R.color.settings_primary))
            .setTextMaxLines(Int.MAX_VALUE)
            .setAction(R.string.startup_probe_retry) { retryIfStopped() }
            .addCallback(object : Snackbar.Callback() {
                override fun onDismissed(bar: Snackbar, event: Int) {
                    // Dismissal is asynchronous. Ignore callbacks after a retry or source change.
                    if (snackbar !== bar) return
                    snackbar = null
                    player.pause()
                }
            })
        snackbar?.show()
    }
}
