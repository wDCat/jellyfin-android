package org.jellyfin.mobile.network.webdav

import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import okhttp3.HttpUrl
import okhttp3.Request
import okhttp3.Response
import org.jellyfin.mobile.R
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy

/** One listener per media GET. Never retain paths, query parameters or request headers. */
internal class WebDavTrace(target: HttpUrl, private val offset: Long) : EventListener() {
    private val hops = mutableListOf(target.endpoint())
    private var stage = R.string.playback_connect

    override fun dnsStart(call: Call, domainName: String) {
        stage = R.string.playback_dns
    }

    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        stage = R.string.playback_connect
    }

    override fun secureConnectStart(call: Call) {
        stage = R.string.playback_tls
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        stage = R.string.playback_send
    }

    override fun requestHeadersEnd(call: Call, request: Request) {
        stage = R.string.playback_wait
    }

    override fun responseHeadersEnd(call: Call, response: Response) {
        hops[hops.lastIndex] = "${response.request.url.endpoint()} · HTTP ${response.code}"
        val next = response.header("Location")?.let { response.request.url.resolve(it) }
        if (response.isRedirect && next != null) {
            hops.add(next.endpoint())
            stage = R.string.playback_redirect
        } else {
            stage = if (response.isSuccessful) R.string.playback_read else R.string.playback_response
        }
    }

    // Preserve the original exception type for Media3 retry and error classification.
    inline fun <T> capture(block: () -> T): T = try {
        block()
    } catch (error: IOException) {
        error.addSuppressed(Snapshot(stage, hops.joinToString("\n→ "), offset))
        throw error
    }

    class Snapshot(val stage: Int, val route: String, val offset: Long) : Exception()

    private fun HttpUrl.endpoint() = "$scheme://${if (':' in host) "[$host]" else host}:$port"
}
