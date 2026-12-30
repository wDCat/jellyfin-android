package org.jellyfin.mobile.webapp

import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.core.net.toUri
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.jellyfin.mobile.data.entity.ServerEntity
import org.jellyfin.mobile.data.entity.UserEntity
import org.jellyfin.mobile.network.CustomHosts
import org.jellyfin.mobile.network.Socks5Proxy
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.util.AuthorizationHeaderBuilder
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class StartupApiPrefetcher(
    baseOkHttpClient: OkHttpClient,
    private val apiClient: ApiClient,
    customHosts: CustomHosts,
    socks5Proxy: Socks5Proxy,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val prefetchClient: OkHttpClient = baseOkHttpClient.newBuilder()
        .connectTimeout(PREFETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .readTimeout(PREFETCH_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .callTimeout(PREFETCH_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val lock = Any()

    @Volatile
    private var activeSession: PrefetchSession? = null
    private var pendingClearRunnable: Runnable? = null

    init {
        val clearOnNetworkChanged = { clear() }
        customHosts.addListener(clearOnNetworkChanged)
        socks5Proxy.addListener(clearOnNetworkChanged)
    }

    fun prefetch(server: ServerEntity, user: UserEntity?) {
        val serverUri = server.hostname.toUri()
        val baseUrl = server.hostname.trimEnd('/')
        val basePath = serverUri.path?.trimEnd('/').orEmpty().lowercase(Locale.ROOT)
        val validUser = user?.takeIf { it.serverId == server.id && !it.accessToken.isNullOrBlank() }
        val session = PrefetchSession(
            serverId = server.id,
            serverUri = serverUri,
            basePath = basePath,
            accessToken = validUser?.accessToken,
            expiresAtMs = SystemClock.elapsedRealtime() + SESSION_TTL_MS,
        )

        synchronized(lock) {
            cancelPendingClearLocked()
            val previous = activeSession
            activeSession = session
            previous?.cancel()
        }

        enqueuePublicEndpoints(session, baseUrl)
        if (validUser != null) {
            enqueueAuthenticatedEndpoints(session, baseUrl, validUser)
        }

        Timber.d(
            "StartupApiPrefetcher started %d requests for %s (auth=%s)",
            session.entries.size,
            server.hostname,
            validUser != null,
        )
    }

    suspend fun awaitStartupProbe(serverId: Long): Boolean {
        val session = activeSession?.takeIf { it.serverId == serverId } ?: return false
        val response = session.entries[KEY_SYSTEM_INFO_PUBLIC]?.deferred?.await()
        return response != null
    }

    fun schedulePostReadyClear(serverId: Long, delayMs: Long = POST_READY_CLEAR_DELAY_MS) {
        synchronized(lock) {
            cancelPendingClearLocked()
            val runnable = Runnable {
                synchronized(lock) {
                    if (activeSession?.serverId == serverId) {
                        clearLocked()
                    }
                    pendingClearRunnable = null
                }
            }
            pendingClearRunnable = runnable
            handler.postDelayed(runnable, delayMs)
        }
    }

    fun clear() {
        synchronized(lock) {
            clearLocked()
        }
    }

    fun intercept(request: WebResourceRequest, server: ServerEntity): WebResourceResponse? {
        val entry = findMatchingEntry(request, server) ?: return null
        val waitStartMs = SystemClock.elapsedRealtime()
        val prefetched = runBlocking {
            withTimeoutOrNull(INTERCEPT_WAIT_TIMEOUT_MS) {
                entry.second.deferred.await()
            }
        } ?: return null

        val waitMs = SystemClock.elapsedRealtime() - waitStartMs
        Timber.d("StartupApiPrefetcher HIT %s (wait=%dms, bytes=%d)", entry.first, waitMs, prefetched.body.size)
        return WebResourceResponse(
            prefetched.mimeType,
            prefetched.encoding,
            prefetched.statusCode,
            prefetched.reasonPhrase,
            prefetched.headers,
            ByteArrayInputStream(prefetched.body),
        )
    }

    private fun clearLocked() {
        cancelPendingClearLocked()
        val previous = activeSession
        activeSession = null
        previous?.cancel()
    }

    private fun cancelPendingClearLocked() {
        pendingClearRunnable?.let(handler::removeCallbacks)
        pendingClearRunnable = null
    }

    private fun enqueuePublicEndpoints(session: PrefetchSession, baseUrl: String) {
        enqueue(session, KEY_SYSTEM_INFO_PUBLIC, "$baseUrl/System/Info/Public", authHeader = null, noCache = true)
        enqueue(session, KEY_WEB_CONFIG, "$baseUrl/web/config.json", authHeader = null)
        enqueue(session, KEY_BRANDING_CONFIG, "$baseUrl/Branding/Configuration", authHeader = null)
    }

    private fun enqueueAuthenticatedEndpoints(session: PrefetchSession, baseUrl: String, user: UserEntity) {
        val userIdHex = user.userId.toString().replace("-", "").lowercase(Locale.ROOT)
        val authHeader = AuthorizationHeaderBuilder.buildHeader(
            clientName = apiClient.clientInfo.name,
            clientVersion = apiClient.clientInfo.version,
            deviceId = apiClient.deviceInfo.id,
            deviceName = apiClient.deviceInfo.name,
            accessToken = user.accessToken,
        )
        enqueue(session, KEY_SYSTEM_INFO, "$baseUrl/System/Info", authHeader)
        enqueue(session, "$PATH_USERS_PREFIX$userIdHex", "$baseUrl/Users/$userIdHex", authHeader)
        enqueue(
            session,
            "$KEY_DISPLAY_PREFS?client=emby&userid=$userIdHex",
            "$baseUrl/DisplayPreferences/usersettings?userId=$userIdHex&client=emby",
            authHeader,
        )
        enqueue(
            session,
            "$KEY_USER_VIEWS?userid=$userIdHex",
            "$baseUrl/UserViews?userId=$userIdHex",
            authHeader,
        )
        enqueue(
            session,
            "$KEY_DISPLAY_PREFS?client=dcat-recently-added&userid=$userIdHex",
            "$baseUrl/DisplayPreferences/usersettings?userId=$userIdHex&client=dcat-recently-added",
            authHeader,
        )
    }

    private fun findMatchingEntry(request: WebResourceRequest, server: ServerEntity): Pair<String, PrefetchEntry>? {
        val session = activeSession?.takeIf {
            it.serverId == server.id &&
                SystemClock.elapsedRealtime() <= it.expiresAtMs &&
                isSameOrigin(request.url, it.serverUri)
        }
        val url = request.url
        val relativePath = session?.let { stripBasePath(url.path, it.basePath) }
        var matched: Pair<String, PrefetchEntry>? = null

        if (session != null && relativePath != null) {
            if (!request.method.equals("GET", ignoreCase = true)) {
                invalidateForMutation(session, relativePath)
            } else {
                val key = canonicalKey(relativePath, url)
                val entry = key?.let { session.entries[it] }
                if (entry != null && (!entry.requiresAuth || isTokenCompatible(request, url, session.accessToken))) {
                    matched = key to entry
                }
            }
        }
        return matched
    }

    private fun invalidateForMutation(session: PrefetchSession, relativePath: String) {
        when {
            relativePath.startsWith(PATH_LOGOUT_PREFIX) -> clear()
            relativePath.startsWith(PATH_DISPLAY_PREFS_PREFIX) -> {
                session.entries.keys.removeAll { it.startsWith(KEY_DISPLAY_PREFS) }
            }
            relativePath.startsWith(PATH_USERS_PREFIX) -> {
                session.entries.keys.removeAll { it.startsWith(PATH_USERS_PREFIX) }
            }
        }
    }

    private fun enqueue(
        session: PrefetchSession,
        key: String,
        url: String,
        authHeader: String?,
        noCache: Boolean = false,
    ) {
        val deferred = CompletableDeferred<PrefetchedResponse?>()
        val entry = PrefetchEntry(deferred = deferred, requiresAuth = authHeader != null)
        session.entries[key] = entry

        val request = try {
            Request.Builder()
                .url(url)
                .get()
                .header("Accept", "application/json")
                .apply {
                    if (noCache) header("Cache-Control", "no-cache")
                    if (authHeader != null) header("Authorization", authHeader)
                }
                .build()
        } catch (exception: IllegalArgumentException) {
            Timber.w(exception, "Invalid startup prefetch URL: %s", url)
            deferred.complete(null)
            return
        }

        val call = prefetchClient.newCall(request)
        session.calls.add(call)
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                session.calls.remove(call)
                if (!call.isCanceled()) {
                    Timber.w(e, "Startup prefetch network error for %s", key)
                }
                deferred.complete(null)
            }

            override fun onResponse(call: Call, response: Response) {
                session.calls.remove(call)
                val result = response.use { res ->
                    if (!res.isSuccessful) {
                        Timber.w("Startup prefetch HTTP %d for %s", res.code, key)
                        null
                    } else {
                        toPrefetchedResponse(res)
                    }
                }
                deferred.complete(result)
            }
        })
    }

    private class PrefetchSession(
        val serverId: Long,
        val serverUri: Uri,
        val basePath: String,
        val accessToken: String?,
        val expiresAtMs: Long,
    ) {
        val entries = ConcurrentHashMap<String, PrefetchEntry>()
        val calls = CopyOnWriteArrayList<Call>()

        fun cancel() {
            calls.forEach { it.cancel() }
            calls.clear()
            entries.values.forEach { it.deferred.complete(null) }
            entries.clear()
        }
    }

    private class PrefetchEntry(
        val deferred: CompletableDeferred<PrefetchedResponse?>,
        val requiresAuth: Boolean,
    )

    private class PrefetchedResponse(
        val mimeType: String,
        val encoding: String,
        val statusCode: Int,
        val reasonPhrase: String,
        val headers: Map<String, String>,
        val body: ByteArray,
    )

    private companion object {
        const val PREFETCH_TIMEOUT_SECONDS = 5L
        const val PREFETCH_CALL_TIMEOUT_SECONDS = 8L
        const val SESSION_TTL_MS = 15_000L
        const val POST_READY_CLEAR_DELAY_MS = 2_000L
        const val INTERCEPT_WAIT_TIMEOUT_MS = 4_000L

        const val KEY_SYSTEM_INFO_PUBLIC = "/system/info/public"
        const val KEY_WEB_CONFIG = "/web/config.json"
        const val KEY_BRANDING_CONFIG = "/branding/configuration"
        const val KEY_SYSTEM_INFO = "/system/info"
        const val KEY_DISPLAY_PREFS = "/displaypreferences/usersettings"
        const val KEY_USER_VIEWS = "/userviews"

        const val PATH_USERS_PREFIX = "/users/"
        const val PATH_DISPLAY_PREFS_PREFIX = "/displaypreferences"
        const val PATH_LOGOUT_PREFIX = "/sessions/logout"

        val EXACT_NO_QUERY_KEYS = setOf(
            KEY_SYSTEM_INFO_PUBLIC,
            KEY_WEB_CONFIG,
            KEY_BRANDING_CONFIG,
            KEY_SYSTEM_INFO,
        )

        val FILTERED_RESPONSE_HEADERS = setOf(
            "content-type",
            "content-encoding",
            "content-length",
            "transfer-encoding",
        )

        val AUTH_TOKEN_REGEX = Regex("""Token\s*=\s*"?([^",\s]+)"?""", RegexOption.IGNORE_CASE)

        const val DEFAULT_HTTP_PORT = 80
        const val DEFAULT_HTTPS_PORT = 443
        const val DEFAULT_MIME_TYPE = "application/json"
        const val DEFAULT_ENCODING = "utf-8"

        private fun toPrefetchedResponse(response: Response): PrefetchedResponse? {
            val body = response.body ?: return null
            val bytes = try {
                body.bytes()
            } catch (e: IOException) {
                Timber.w(e, "Failed to read startup prefetch response body")
                return null
            }

            val contentType = body.contentType()
            val mimeType = contentType?.let { "${it.type}/${it.subtype}" }
                ?: response.header("Content-Type")?.substringBefore(';')?.trim()?.ifEmpty { null }
                ?: DEFAULT_MIME_TYPE
            val encoding = contentType?.charset()?.name() ?: DEFAULT_ENCODING
            val reasonPhrase = response.message.ifBlank { "OK" }
            val headers = LinkedHashMap<String, String>(response.headers.size + 1)
            for (index in 0 until response.headers.size) {
                val name = response.headers.name(index)
                if (name.lowercase(Locale.ROOT) !in FILTERED_RESPONSE_HEADERS) {
                    headers[name] = response.headers.value(index)
                }
            }
            headers["Content-Length"] = bytes.size.toString()

            return PrefetchedResponse(
                mimeType = mimeType,
                encoding = encoding,
                statusCode = response.code,
                reasonPhrase = reasonPhrase,
                headers = headers,
                body = bytes,
            )
        }

        private fun canonicalKey(relativePath: String, url: Uri): String? {
            val paramNames = url.queryParameterNames
            return when {
                paramNames.isEmpty() && relativePath in EXACT_NO_QUERY_KEYS -> relativePath
                paramNames.isEmpty() && relativePath.startsWith(PATH_USERS_PREFIX) -> {
                    val idSegment = relativePath.removePrefix(PATH_USERS_PREFIX)
                    if (idSegment.isNotEmpty() && '/' !in idSegment) {
                        "$PATH_USERS_PREFIX${idSegment.replace("-", "")}"
                    } else {
                        null
                    }
                }
                relativePath == KEY_DISPLAY_PREFS -> canonicalDisplayPrefsKey(url, paramNames)
                relativePath == KEY_USER_VIEWS -> canonicalUserViewsKey(url, paramNames)
                else -> null
            }
        }

        private fun canonicalDisplayPrefsKey(url: Uri, paramNames: Set<String>): String? {
            val userIdParam = paramNames.firstOrNull { it.equals("userId", ignoreCase = true) } ?: return null
            val clientParam = paramNames.firstOrNull { it.equals("client", ignoreCase = true) } ?: return null
            if (paramNames.size != 2) return null
            val userId = url.getQueryParameter(userIdParam)?.replace("-", "")?.lowercase(Locale.ROOT) ?: return null
            val client = url.getQueryParameter(clientParam)?.lowercase(Locale.ROOT) ?: return null
            return "$KEY_DISPLAY_PREFS?client=$client&userid=$userId"
        }

        private fun canonicalUserViewsKey(url: Uri, paramNames: Set<String>): String? {
            val userIdParam = paramNames.firstOrNull { it.equals("userId", ignoreCase = true) } ?: return null
            if (paramNames.size != 1) return null
            val userId = url.getQueryParameter(userIdParam)?.replace("-", "")?.lowercase(Locale.ROOT) ?: return null
            return "$KEY_USER_VIEWS?userid=$userId"
        }

        private fun isTokenCompatible(request: WebResourceRequest, url: Uri, expectedToken: String?): Boolean {
            if (expectedToken.isNullOrBlank()) return false
            val headers = request.requestHeaders ?: return true
            for ((name, value) in headers) {
                val lower = name.lowercase(Locale.ROOT)
                val requestToken = when (lower) {
                    "x-emby-token", "x-mediabrowser-token" -> value.trim()
                    "authorization" -> extractAuthToken(value)
                    else -> null
                }
                if (requestToken != null && requestToken != expectedToken) return false
            }
            val queryApiKey = url.queryParameterNames
                .firstOrNull { it.equals("api_key", ignoreCase = true) }
                ?.let(url::getQueryParameter)
            return queryApiKey == null || queryApiKey == expectedToken
        }

        private fun extractAuthToken(headerValue: String): String? =
            AUTH_TOKEN_REGEX.find(headerValue)?.groupValues?.getOrNull(1)?.trim()

        private fun stripBasePath(path: String?, basePath: String): String? {
            val lowerPath = path?.lowercase(Locale.ROOT) ?: return null
            return when {
                basePath.isEmpty() -> lowerPath
                lowerPath.startsWith(basePath) -> lowerPath.removePrefix(basePath)
                else -> null
            }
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
    }
}
