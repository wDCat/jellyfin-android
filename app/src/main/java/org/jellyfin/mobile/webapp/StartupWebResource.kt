package org.jellyfin.mobile.webapp

import android.webkit.WebResourceRequest
import androidx.annotation.StringRes
import org.jellyfin.mobile.R
import java.util.Locale

internal data class StartupWebResource(
    val serverId: Long,
    @StringRes val statusRes: Int,
    val name: String?,
) {
    companion object {
        fun fromRequest(serverId: Long, request: WebResourceRequest): StartupWebResource? {
            val url = request.url
            if (url.scheme != "https" && url.scheme != "http") return null

            val path = url.path.orEmpty()
            val name = url.lastPathSegment?.takeUnless { path.endsWith('/') }
            val extension = name.orEmpty().substringAfterLast('.', "").lowercase(Locale.ROOT)
            val destination = request.header("Sec-Fetch-Dest")
            val statusRes = when {
                request.isForMainFrame || destination == "document" || destination == "iframe" ->
                    R.string.startup_resource_page
                destination == "script" -> R.string.startup_resource_script
                destination == "style" -> R.string.startup_resource_style
                destination == "image" -> R.string.startup_resource_image
                extension in SCRIPT_EXTENSIONS -> R.string.startup_resource_script
                extension == "css" -> R.string.startup_resource_style
                extension == "html" || extension == "htm" -> R.string.startup_resource_page
                extension in IMAGE_EXTENSIONS || path.contains("/images/", ignoreCase = true) ||
                    path.endsWith("/branding/splashscreen", ignoreCase = true) -> R.string.startup_resource_image
                destination == "empty" || extension == "json" ||
                    request.header("Accept")?.contains("application/json", ignoreCase = true) == true ||
                    url.pathSegments.any { it.lowercase(Locale.ROOT) in JELLYFIN_API_SEGMENTS } ->
                    R.string.startup_resource_api
                else -> R.string.startup_resource_other
            }

            return StartupWebResource(
                serverId,
                statusRes,
                name?.filterNot { it.isISOControl() }?.takeIf { it.isNotBlank() },
            )
        }

        private fun WebResourceRequest.header(name: String): String? =
            requestHeaders.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value

        private val JELLYFIN_API_SEGMENTS = setOf(
            "branding", "displaypreferences", "items", "localization", "sessions", "system", "users", "userviews",
        )
        private val SCRIPT_EXTENSIONS = setOf("js", "mjs")
        private val IMAGE_EXTENSIONS = setOf("apng", "avif", "bmp", "gif", "ico", "jpeg", "jpg", "png", "svg", "webp")
    }
}
