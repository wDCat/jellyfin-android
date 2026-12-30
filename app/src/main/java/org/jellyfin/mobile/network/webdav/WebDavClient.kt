package org.jellyfin.mobile.network.webdav

import android.content.Context
import android.util.Xml
import androidx.media3.datasource.HttpDataSource
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.jellyfin.mobile.R
import org.jellyfin.mobile.network.CustomHosts
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import java.io.IOException
import java.net.Proxy
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resumeWithException

class WebDavClient(hosts: CustomHosts, private val store: WebDavMountStore) {
    // The application installs a process-wide SOCKS5 selector. Explicitly skip it, including redirects.
    val http = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .dns(hosts)
        .readTimeout(30, TimeUnit.SECONDS)
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            if (chain.call().request().url.isHttps && !request.url.isHttps) throw WebDavFailure(R.string.webdav_tls)
            chain.proceed(request)
        }
        .build()

    init {
        hosts.addListener { http.dispatcher.executorService.execute { http.connectionPool.evictAll() } }
    }

    fun authorization(mount: WebDavMount): String? {
        if (mount.username.isEmpty()) return null
        val password = runCatching { store.password(mount) }.getOrElse { throw WebDavFailure(R.string.webdav_password_error) }
        return Credentials.basic(mount.username, password, Charsets.UTF_8)
    }

    suspend fun test(mount: WebDavMount, password: String) = suspendCancellableCoroutine { continuation ->
        val body = """<propfind xmlns="DAV:"><prop><resourcetype/></prop></propfind>"""
        val request = Request.Builder().url(mount.root)
            .method("PROPFIND", body.toRequestBody("application/xml; charset=utf-8".toMediaType()))
            .header("Depth", "0")
            .apply {
                if (mount.username.isNotEmpty()) header("Authorization", Credentials.basic(mount.username, password, Charsets.UTF_8))
            }.build()
        val call = http.newCall(request)
        call.timeout().timeout(20, TimeUnit.SECONDS)
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                continuation.resumeWith(runCatching {
                    response.use {
                        if (it.code != 207) throw WebDavFailure(R.string.webdav_not_dav, it.code)
                        if (!isCollection(it)) throw WebDavFailure(R.string.webdav_not_directory)
                    }
                })
            }
        })
    }

    private fun isCollection(response: Response): Boolean {
        val parser = Xml.newPullParser()
        parser.setInput(response.body?.byteStream() ?: return false, null)
        var collection = false
        var success = false
        while (parser.next() != XmlPullParser.END_DOCUMENT) {
            if (parser.namespace != "DAV:") continue
            if (parser.eventType == XmlPullParser.START_TAG) {
                when (parser.name) {
                    "propstat" -> {
                        collection = false
                        success = false
                    }
                    "collection" -> collection = true
                    "status" -> success = parser.nextText().contains(" 200")
                }
            } else if (parser.eventType == XmlPullParser.END_TAG && parser.name == "propstat" && collection && success) {
                return true
            }
        }
        return false
    }
}

fun Throwable.webDavMessage(context: Context, name: String): String {
    val causes = generateSequence(this) { it.cause }.take(12).toList()
    val failure = causes.filterIsInstance<WebDavFailure>().firstOrNull()
    val status = failure?.status ?: causes.filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
    val message = when {
        status == 401 -> R.string.webdav_unauthorized
        status == 403 -> R.string.webdav_forbidden
        status == 404 -> R.string.webdav_not_found
        status == 405 || causes.any { it is XmlPullParserException } -> R.string.webdav_not_dav
        status != null && status >= 400 -> R.string.webdav_request_error
        failure != null -> failure.reason
        causes.any { it is UnknownHostException } -> R.string.webdav_dns
        causes.any { it is SSLException } -> R.string.webdav_tls
        causes.any { it is SocketTimeoutException || it is java.io.InterruptedIOException } -> R.string.webdav_timeout
        else -> R.string.webdav_request_error
    }
    val detail = (status?.let { "HTTP $it · " } ?: "") + context.getString(message)
    return context.getString(R.string.webdav_failed, name, detail)
}
