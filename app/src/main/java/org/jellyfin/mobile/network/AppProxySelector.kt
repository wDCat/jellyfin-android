package org.jellyfin.mobile.network

import java.io.IOException
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.SocketAddress
import java.net.URI

/** Routes HTTP/HTTPS/WS/WSS traffic through the local SOCKS5 bridge when SOCKS5 is enabled. */
class AppProxySelector(
    private val hosts: CustomHosts,
    private val socks5Proxy: Socks5Proxy,
    private val localProxy: AppLocalProxy,
    private val fallback: ProxySelector?,
) : ProxySelector() {
    override fun select(uri: URI?): List<Proxy> {
        val socks5 = socks5Proxy.config ?: return fallbackSelect(uri)
        val scheme = uri?.scheme?.lowercase() ?: return fallbackSelect(uri)
        if (scheme !in PROXIED_SCHEMES) return fallbackSelect(uri)

        val host = uri.host?.lowercase()
        val localPort = localProxy.portOrNull()
        if (host != null && localPort != null && uri.port == localPort && host in LOOPBACK_HOSTS) {
            return NO_PROXY_LIST
        }
        if (socks5.ipRules.isNotEmpty() && host != null) {
            val ipBytes = HostsParser.findAddress(hosts.entries, host)?.address
                ?: Socks5ProxyParser.parseIpLiteralOrNull(host)
            if (ipBytes != null && !socks5.matchesIp(ipBytes)) {
                return fallbackSelect(uri)
            }
        }
        return listOf(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", localProxy.ensurePort())))
    }

    override fun connectFailed(uri: URI?, sa: SocketAddress?, ioe: IOException?) {
        if (socks5Proxy.config == null) {
            fallback?.connectFailed(uri, sa, ioe)
        }
    }

    private fun fallbackSelect(uri: URI?): List<Proxy> =
        fallback?.select(uri) ?: NO_PROXY_LIST

    companion object {
        private val PROXIED_SCHEMES = setOf("http", "https", "ws", "wss")
        private val LOOPBACK_HOSTS = setOf("127.0.0.1", "::1", "[::1]", "localhost")
        private val NO_PROXY_LIST = listOf(Proxy.NO_PROXY)
    }
}
