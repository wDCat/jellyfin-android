package org.jellyfin.mobile.network.webdav

import android.net.Uri
import androidx.annotation.StringRes
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jellyfin.mobile.R
import org.jellyfin.mobile.network.HostsParser
import java.io.IOException

class WebDavFailure(@StringRes val reason: Int, val status: Int? = null) : IOException()

/** Local lookup only. The alias is a placeholder, even when its path is malformed. */
class WebDavMountResolver(private val store: WebDavMountStore) {
    fun match(source: String?): WebDavPlayback? {
        if (source == null || !source.startsWith("http", ignoreCase = true)) return null
        val url = source.toHttpUrlOrNull() ?: return null
        val alias = runCatching { HostsParser.normalizeHost(url.host) }.getOrNull() ?: return null
        return store.active(alias)?.let { WebDavPlayback(source, it, store) }
    }
}

/** One snapshot per media item. Only an explicit playback retry re-reads settings. */
class WebDavPlayback(
    private val source: String,
    private val initial: WebDavMount,
    private val store: WebDavMountStore,
) {
    @Volatile
    private var current: WebDavMount? = initial
    val name get() = current?.name ?: initial.name
    val displayUrl get() = "webdav://${initial.alias}"

    val playbackInfoUrl by lazy {
        val relative = Uri.parse(source).encodedPath.orEmpty().substringAfter("/_/", "")
        "$displayUrl/$relative"
    }

    fun refresh() {
        current = store.active(initial.alias)?.takeIf { it.id == initial.id }
    }

    fun target(): Pair<HttpUrl, WebDavMount> {
        val mount = current ?: throw WebDavFailure(R.string.webdav_disabled)
        // Extract before HttpUrl normalizes dot segments. Only literal separators count.
        val path = Uri.parse(source).encodedPath.orEmpty()
        if ("/_/" !in path) throw WebDavFailure(R.string.webdav_separator)
        val relative = path.substringAfter("/_/")
        if (relative.isEmpty() || relative.endsWith('/')) throw WebDavFailure(R.string.webdav_empty_path)
        val builder = mount.root.newBuilder()
        for (segment in relative.split('/')) {
            val decoded = Uri.decode(segment)
            if (decoded.isEmpty() || decoded == "." || decoded == ".." ||
                decoded.any { it == '/' || it == '\\' || it.isISOControl() } ||
                INVALID_ESCAPE.containsMatchIn(segment)
            ) throw WebDavFailure(R.string.webdav_invalid_path)
            builder.addEncodedPathSegment(segment)
        }
        return builder.build() to mount
    }

    private companion object {
        val INVALID_ESCAPE = Regex("%(?![a-fA-F0-9]{2})")
    }
}
