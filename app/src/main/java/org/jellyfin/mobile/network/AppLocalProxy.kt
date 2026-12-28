package org.jellyfin.mobile.network

import java.net.UnknownHostException
import java.util.Locale

/** Lazily starts a shared loopback HTTP proxy only when custom hosts or SOCKS5 is active. */
class AppLocalProxy(
    private val hosts: CustomHosts,
    private val socks5Proxy: Socks5Proxy,
) {
    @Volatile
    private var proxy: HostsLocalProxy? = null

    fun portOrNull(): Int? = proxy?.port

    fun ensurePort(): Int = synchronized(this) {
        (proxy ?: HostsLocalProxy(hosts, socks5Proxy).also { proxy = it }).port
    }

    fun closeConnections() {
        proxy?.closeConnections()
    }

    fun isHostUsingSocks5(host: String): Boolean {
        val socks5 = socks5Proxy.config ?: return false
        if (socks5.ipRules.isEmpty()) return true
        val normalizedHost = host.trim().removePrefix("[").removeSuffix("]").lowercase(Locale.ROOT)
        if (normalizedHost.isEmpty()) return false
        val recordedRoute = proxy?.wasHostRoutedViaSocks5(normalizedHost)
        if (recordedRoute != null) return recordedRoute
        val mappedOrLiteral = HostsParser.findAddress(hosts.entries, normalizedHost)?.address
            ?: Socks5ProxyParser.parseIpLiteralOrNull(normalizedHost)
        return if (mappedOrLiteral != null) {
            socks5.matchesIp(mappedOrLiteral)
        } else {
            try {
                hosts.lookup(normalizedHost).any { socks5.matchesIp(it.address) }
            } catch (_: UnknownHostException) {
                false
            }
        }
    }
}
