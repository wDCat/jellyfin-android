package org.jellyfin.mobile.webapp

import android.net.Uri
import android.webkit.WebView
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.jellyfin.mobile.JellyfinApplication
import org.json.JSONObject
import timber.log.Timber

/** A cache control channel for the configured server's main frame only. */
internal class PageCacheBridge(
    private val web: WebView,
    private val client: JellyfinWebViewClient,
    private val images: WebViewImageCache,
    private val scope: CoroutineScope,
    private val onArtworkUser: (String) -> Unit,
) {
    private var page: JavaScriptReplyProxy? = null
    private var serial = 0
    private val pending = mutableMapOf<Int, CompletableDeferred<Long?>>()
    private var installed = false
    val ready get() = page != null

    fun install(server: String) {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)) return
        val uri = Uri.parse(server)
        if (uri.scheme !in setOf("http", "https") || uri.host.isNullOrBlank() || uri.userInfo != null) return
        val origin = "${uri.scheme}://${uri.encodedAuthority}"
        if ('*' in origin) return
        try {
            WebViewCompat.addWebMessageListener(web, NAME, setOf(origin)) { _, message, _, main, sender ->
                if (main && message.type == WebMessageCompat.TYPE_STRING) {
                    message.data?.takeIf { it.length <= 512 }?.let { receive(it, sender) }
                }
            }
            installed = true
        } catch (error: IllegalArgumentException) {
            Timber.w(error, "Unsupported cache bridge origin")
        }
    }

    private fun receive(raw: String, sender: JavaScriptReplyProxy) {
        val data = runCatching { JSONObject(raw) }.getOrNull() ?: return
        val id = data.optInt("id")
        val type = data.optString("type")
        if (type == "hello") {
            reset()
            page = sender
            client.artworkUser = ""
            val app = web.context.applicationContext as JellyfinApplication
            sender.postMessage(JSONObject().put("id", id).put("enabled", images.enabled)
                .put("reset", app.cacheResetId).put("resetImagesOnly", app.resetImagesOnly).toString())
            return
        }
        if (sender !== page) return
        when (type) {
            "scope" -> {
                val user = data.optString("user").takeIf { USER.matches(it) }.orEmpty()
                val changed = client.artworkUser != user
                client.artworkUser = user
                if (changed && user.isNotEmpty()) onArtworkUser(user)
            }
            "result" -> pending.remove(id)?.complete(data.optLong("bytes", -1).takeIf { it >= 0 })
            "stats", "clearNative", "clearNativeAll" -> scope.launch {
                val result = withContext(Dispatchers.IO) {
                    if (type != "stats") images.clear()
                    images.stats()
                }
                if (page === sender) {
                    if (type == "clearNativeAll") web.clearCache(true)
                    sender.postMessage(result.put("id", id).toString())
                }
            }
        }
    }

    fun updatePolicy() {
        page?.postMessage(JSONObject().put("type", "policy").put("enabled", images.enabled).toString())
    }

    suspend fun request(action: String): Long? {
        val sender = page ?: return null
        val id = ++serial
        val result = CompletableDeferred<Long?>()
        pending[id] = result
        return try {
            sender.postMessage(JSONObject().put("type", action).put("id", id).toString())
            withTimeoutOrNull(10_000L) { result.await() }
        } finally {
            pending.remove(id)
        }
    }

    fun reset() {
        page = null
        client.artworkUser = null
        val requests = pending.values.toList()
        pending.clear()
        requests.forEach { it.complete(null) }
    }

    fun release() {
        reset()
        if (installed) WebViewCompat.removeWebMessageListener(web, NAME)
    }

    private companion object {
        const val NAME = "JellyfinCache"
        val USER = Regex("[a-f0-9]{32}")
    }
}
