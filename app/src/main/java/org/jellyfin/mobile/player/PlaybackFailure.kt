package org.jellyfin.mobile.player

import android.content.Context
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.doOnDetach
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.HttpDataSource
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import org.jellyfin.mobile.R
import org.jellyfin.mobile.databinding.PlaybackFailureBinding
import org.jellyfin.mobile.network.webdav.WebDavFailure
import org.jellyfin.mobile.network.webdav.WebDavTrace

data class PlaybackFailure(val message: String, val details: String)

internal fun Throwable.playbackDetails(context: Context, status: Int? = null): String {
    val causes = generateSequence(this) { it.cause }.take(12).toList()
    val trace = causes.flatMap { it.suppressed.toList() }.filterIsInstance<WebDavTrace.Snapshot>().firstOrNull()
    val failure = causes.filterIsInstance<WebDavFailure>().firstOrNull()
    val http = causes.filterIsInstance<HttpDataSource.HttpDataSourceException>().firstOrNull()
    val stage = when {
        failure?.reason == R.string.webdav_password_error -> R.string.playback_password
        failure?.reason == R.string.webdav_tls -> R.string.webdav_tls
        failure != null -> R.string.playback_mount
        trace != null -> trace.stage
        http?.type == HttpDataSource.HttpDataSourceException.TYPE_READ -> R.string.playback_read
        this !is PlaybackException -> R.string.playback_resolve
        else -> null
    }
    return buildList {
        stage?.let { add(context.getString(R.string.playback_stage, context.getString(it))) }
        if (trace != null) {
            add(context.getString(R.string.playback_offset, trace.offset))
            add(trace.route)
        } else {
            (status ?: (http as? HttpDataSource.InvalidResponseCodeException)?.responseCode)?.let { add("HTTP $it") }
        }
        (this@playbackDetails as? PlaybackException)?.let { add("${it.errorCodeName} (${it.errorCode})") }
        // Raw exception messages can include credentials and signed URLs.
        causes.firstNotNullOfOrNull { Regex("net::ERR_[A-Z_0-9]+").find(it.message.orEmpty())?.value }?.let { add(it) }
        add(causes.joinToString(" → ") { it.javaClass.simpleName })
    }.joinToString("\n")
}

internal fun PlaybackFailure.snackbar(host: View, retry: () -> Unit): Snackbar {
    val context = ContextThemeWrapper(host.context, R.style.AppTheme_Settings)
    val bar = Snackbar.make(context, host, message, Snackbar.LENGTH_INDEFINITE)
        .setBackgroundTint(ContextCompat.getColor(context, R.color.settings_surface_container_highest))
    // Snackbar exposes only one action. Keep its host and swipe behavior with a two-button layout.
    val container = bar.view as ViewGroup
    container.removeAllViews()
    val content = PlaybackFailureBinding.inflate(LayoutInflater.from(context), container, true)
    content.failureMessage.text = message
    content.failureRetry.setOnClickListener {
        bar.dismiss()
        retry()
    }
    val dialog = MaterialAlertDialogBuilder(context)
        .setTitle(R.string.playback_debug)
        .setMessage("$message\n\n$details")
        .setPositiveButton(android.R.string.ok, null)
        .create()
    container.doOnDetach { dialog.dismiss() }
    content.failureDebug.setOnClickListener {
        dialog.show()
        dialog.findViewById<TextView>(android.R.id.message)?.setTextIsSelectable(true)
    }
    return bar
}
