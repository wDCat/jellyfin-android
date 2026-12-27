package org.jellyfin.mobile.network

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
}
