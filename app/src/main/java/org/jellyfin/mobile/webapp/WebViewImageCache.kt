package org.jellyfin.mobile.webapp

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.webkit.CookieManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.core.net.toUri
import okhttp3.Cache
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jellyfin.mobile.app.AppPreferences
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.imagesync.ImageStores
import timber.log.Timber
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

internal fun webViewImageCacheDirectory(context: Context) = File(context.cacheDir, "webview_image_cache")

class WebViewImageCache(
    context: Context,
    private val baseOkHttpClient: OkHttpClient,
    private val appPreferences: AppPreferences,
    private val synced: ImageStores,
) {
    private val cacheDir = webViewImageCacheDirectory(context)
    private val lock = Any()
    private val cookieCache = ConcurrentHashMap<String, CachedCookie>()
    private var configuredMaxSizeMb = AppPreferences.WEBVIEW_IMAGE_CACHE_DISABLED_MB
    private var diskCache: Cache? = null
    private var httpClient: OkHttpClient? = null

    val enabled get() = appPreferences.webViewImageCacheMaxSizeMb > 0
    private val hits = AtomicLong()
    private val fallbacks = AtomicLong()
    private val network = AtomicLong()
    private val revalidated = AtomicLong()
    private val failures = AtomicLong()

    fun stats() = org.json.JSONObject()
        .put("enabled", appPreferences.webViewImageCacheMaxSizeMb > 0)
        .put("bytes", getCacheSizeBytes())
        .put("hits", hits.get())
        .put("fallbacks", fallbacks.get())
        .put("network", network.get())
        .put("revalidated", revalidated.get())
        .put("failures", failures.get())

    fun warmUp() {
        val cache = getClient()?.cache ?: return
        runCatching { cache.initialize() }
            .onFailure { Timber.w(it, "Failed to warm up WebView image cache") }
    }

    fun intercept(request: WebResourceRequest, server: ServerEntity, user: String? = null): WebResourceResponse? {
        if (!shouldCache(request, server)) return null
        synced.intercept(server, user, request.url)?.let {
            hits.incrementAndGet()
            if (it.fallback) fallbacks.incrementAndGet()
            return it.response
        }
        val client = getClient() ?: return null

        // OkHttp includes the fragment in its disk key but sends only path and query.
        // Older Web clients and Bookshelf use the local account row as their namespace.
        val account = user ?: "local-${appPreferences.currentUserId}"
        if (account.isEmpty()) return null
        val okRequest = buildRequest(request, "${server.id}-$account")
        return try {
            val response = client.newCall(okRequest).execute()
            if (response.networkResponse != null) {
                network.incrementAndGet()
                if (response.networkResponse?.code == 304) revalidated.incrementAndGet()
            } else if (response.cacheResponse != null) {
                hits.incrementAndGet()
            }
            buildWebResourceResponse(response)
        } catch (e: IOException) {
            failures.incrementAndGet()
            Timber.w(e, "WebView image cache request failed")
            null
        }
    }

    fun getCacheSizeBytes(): Long = synchronized(lock) {
        diskCache?.let { cache -> runCatching { cache.size() }.getOrNull() } ?: directorySize(cacheDir)
    }

    fun clear() = synchronized(lock) {
        cookieCache.clear()
        hits.set(0)
        fallbacks.set(0)
        network.set(0)
        revalidated.set(0)
        failures.set(0)
        val cache = diskCache
        if (cache != null) {
            runCatching { cache.evictAll() }
                .onFailure { Timber.w(it, "Failed to evict WebView image cache") }
        } else {
            cacheDir.listFiles()?.forEach { it.deleteRecursively() }
        }
    }

    private fun getClient(): OkHttpClient? {
        val maxSizeMb = appPreferences.webViewImageCacheMaxSizeMb
        return synchronized(lock) {
            when {
                maxSizeMb <= AppPreferences.WEBVIEW_IMAGE_CACHE_DISABLED_MB -> {
                    closeCacheLocked()
                    configuredMaxSizeMb = AppPreferences.WEBVIEW_IMAGE_CACHE_DISABLED_MB
                    null
                }
                httpClient != null && configuredMaxSizeMb == maxSizeMb -> httpClient
                else -> {
                    closeCacheLocked()
                    cacheDir.mkdirs()
                    val newCache = Cache(cacheDir, maxSizeMb.toLong() * BYTES_PER_MB)
                    val newClient = baseOkHttpClient.newBuilder()
                        .cache(newCache)
                        .build()
                    diskCache = newCache
                    httpClient = newClient
                    configuredMaxSizeMb = maxSizeMb
                    newClient
                }
            }
        }
    }

    private fun closeCacheLocked() {
        try {
            diskCache?.close()
        } catch (e: IOException) {
            Timber.w(e, "Failed to close WebView image cache")
        }
        diskCache = null
        httpClient = null
    }

    private fun shouldCache(request: WebResourceRequest, server: ServerEntity): Boolean {
        if (!request.method.equals("GET", ignoreCase = true)) return false
        val url = request.url
        val scheme = url.scheme?.lowercase(Locale.ROOT)
        if (scheme != "http" && scheme != "https") return false
        if (!isSameOrigin(url, server.hostname.toUri())) return false
        val path = url.path?.lowercase(Locale.ROOT).orEmpty()
        return path.contains(IMAGES_PATH_SEGMENT) || path.endsWith(SPLASHSCREEN_PATH_SUFFIX)
    }

    private fun isSameOrigin(url: Uri, serverUri: Uri): Boolean {
        val urlScheme = url.scheme?.lowercase(Locale.ROOT) ?: return false
        val serverScheme = serverUri.scheme?.lowercase(Locale.ROOT) ?: return false
        val urlHost = url.host?.lowercase(Locale.ROOT) ?: return false
        val serverHost = serverUri.host?.lowercase(Locale.ROOT) ?: return false
        return urlScheme == serverScheme &&
            urlHost == serverHost &&
            effectivePort(url, urlScheme) == effectivePort(serverUri, serverScheme)
    }

    private fun effectivePort(uri: Uri, scheme: String): Int =
        uri.port.takeIf { it != -1 } ?: if (scheme == "https") DEFAULT_HTTPS_PORT else DEFAULT_HTTP_PORT

    private fun buildRequest(request: WebResourceRequest, scope: String): Request {
        val urlString = request.url.toString()
        val builder = Request.Builder().url(urlString.substringBefore('#') + "#" + scope)
        var acceptHeader: String? = null
        var hasCookie = false

        request.requestHeaders?.forEach { (name, value) ->
            val lowerName = name.lowercase(Locale.ROOT)
            if (lowerName !in SKIPPED_REQUEST_HEADERS) {
                when (lowerName) {
                    "accept" -> acceptHeader = value
                    "cookie" -> {
                        hasCookie = true
                        builder.header(name, value)
                    }
                    else -> builder.header(name, value)
                }
            }
        }

        val resolvedAccept = acceptHeader
            ?.takeIf { it.isNotBlank() && it.contains(IMAGE_MIME_PREFIX, ignoreCase = true) }
            ?: DEFAULT_ACCEPT_HEADER
        builder.header("Accept", resolvedAccept)
        if (!hasCookie) {
            getCookies(urlString, scope)?.takeIf { it.isNotBlank() }?.let { cookie ->
                builder.header("Cookie", cookie)
            }
        }

        return builder.build()
    }

    @Suppress("TooGenericExceptionCaught")
    private fun getCookies(url: String, scope: String): String? {
        val uri = url.toUri()
        val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val originKey = "$scope:$scheme://$host:${effectivePort(uri, scheme)}"
        val nowMs = SystemClock.elapsedRealtime()
        cookieCache[originKey]?.takeIf { nowMs < it.expiresAtMs }?.let { return it.cookie }

        val cookie = try {
            CookieManager.getInstance().getCookie(url)
        } catch (e: Exception) {
            Timber.w(e, "Failed to read WebView cookies for image request")
            null
        }
        cookieCache[originKey] = CachedCookie(cookie, nowMs + COOKIE_CACHE_TTL_MS)
        return cookie
    }

    private fun buildWebResourceResponse(response: Response): WebResourceResponse? {
        val body = response.body
        if (body == null) {
            response.close()
            return null
        }
        val contentType = body.contentType()
        val mimeType = contentType?.let { "${it.type}/${it.subtype}" }
            ?: response.header("Content-Type")?.substringBefore(';')?.trim()?.ifEmpty { null }
        val encoding = contentType?.charset()?.name()
        val reasonPhrase = response.message.ifBlank { if (response.isSuccessful) "OK" else "Error" }
        val responseHeaders = LinkedHashMap<String, String>(response.headers.size)
        for (index in 0 until response.headers.size) {
            val name = response.headers.name(index)
            // Content-Type is already passed via mimeType/encoding to avoid duplicate headers in WebView.
            if (!name.equals(HEADER_CONTENT_TYPE, ignoreCase = true)) {
                responseHeaders[name] = response.headers.value(index)
            }
        }
        val stream = ResponseClosingInputStream(response, body.byteStream())
        return WebResourceResponse(mimeType, encoding, response.code, reasonPhrase, responseHeaders, stream)
    }

    private fun directorySize(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown()
            .filter { it.isFile && !it.name.startsWith(JOURNAL_FILE_PREFIX) }
            .sumOf { it.length() }
    }

    private class ResponseClosingInputStream(
        private val response: Response,
        stream: InputStream,
    ) : FilterInputStream(stream) {
        override fun close() {
            try {
                super.close()
            } finally {
                response.close()
            }
        }
    }

    private class CachedCookie(
        val cookie: String?,
        val expiresAtMs: Long,
    )

    private companion object {
        const val BYTES_PER_MB = 1024L * 1024L
        const val COOKIE_CACHE_TTL_MS = 5_000L
        const val DEFAULT_HTTP_PORT = 80
        const val DEFAULT_HTTPS_PORT = 443
        const val IMAGES_PATH_SEGMENT = "/images/"
        const val SPLASHSCREEN_PATH_SUFFIX = "/branding/splashscreen"
        const val IMAGE_MIME_PREFIX = "image/"
        const val HEADER_CONTENT_TYPE = "content-type"
        const val JOURNAL_FILE_PREFIX = "journal"
        const val DEFAULT_ACCEPT_HEADER = "image/avif,image/webp,image/apng,image/svg+xml,image/*,*/*;q=0.8"
        val SKIPPED_REQUEST_HEADERS = setOf(
            "host",
            "connection",
            "accept-encoding",
            "if-none-match",
            "if-modified-since",
        )
    }
}
