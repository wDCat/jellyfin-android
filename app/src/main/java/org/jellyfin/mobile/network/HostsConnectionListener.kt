package org.jellyfin.mobile.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import okhttp3.Call
import okhttp3.Connection
import okhttp3.EventListener
import java.io.IOException
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/** Stops active HTTP/2 connections from carrying requests to an old mapping or proxy after a settings change. */
class HostsConnectionListener(
    hosts: CustomHosts,
    socks5Proxy: Socks5Proxy,
) : EventListener() {
    private val connections = ConcurrentHashMap<Call, Socket>()

    init {
        val closeAll = {
            val sockets = connections.values.toSet()
            if (sockets.isNotEmpty()) {
                Dispatchers.IO.asExecutor().execute {
                    sockets.forEach { socket ->
                        try {
                            socket.close()
                        } catch (_: IOException) {
                            // A request may have closed the socket concurrently.
                        }
                    }
                }
            }
        }
        hosts.addListener(closeAll)
        socks5Proxy.addListener(closeAll)
    }

    override fun connectionAcquired(call: Call, connection: Connection) {
        connections[call] = connection.socket()
    }

    override fun connectionReleased(call: Call, connection: Connection) {
        connections.remove(call)
    }

    override fun callFailed(call: Call, ioe: IOException) {
        connections.remove(call)
    }

    override fun callEnd(call: Call) {
        connections.remove(call)
    }
}
