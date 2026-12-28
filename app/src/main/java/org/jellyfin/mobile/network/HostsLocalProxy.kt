package org.jellyfin.mobile.network

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore

/** Loopback HTTP proxy. HTTPS/WSS use opaque CONNECT tunnels; plain HTTP forces Connection: close. */
class HostsLocalProxy(
    private val hosts: CustomHosts,
    private val socks5Proxy: Socks5Proxy,
) {
    private val server = ServerSocket().apply { bind(InetSocketAddress("127.0.0.1", 0)) }
    private val executor = Executors.newCachedThreadPool()
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val routedViaSocks5 = ConcurrentHashMap<String, Boolean>()
    private val slots = Semaphore(MAX_CONNECTIONS)
    val port: Int = server.localPort

    init {
        hosts.addListener { routedViaSocks5.clear() }
        socks5Proxy.addListener { routedViaSocks5.clear() }
        executor.execute {
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: IOException) {
                    if (server.isClosed) break else continue
                }
                if (slots.tryAcquire()) {
                    connections.add(client)
                    executor.execute {
                        try {
                            forward(client)
                        } finally {
                            connections.remove(client)
                            client.close()
                            slots.release()
                        }
                    }
                } else {
                    client.close()
                }
            }
        }
    }

    fun closeConnections() {
        routedViaSocks5.clear()
        val snapshot = connections.toList()
        if (snapshot.isEmpty()) return
        executor.execute {
            snapshot.forEach { socket ->
                try {
                    socket.close()
                } catch (_: IOException) {
                    // A connection may have been closed concurrently.
                }
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private fun forward(client: Socket) {
        var responseStarted = false
        try {
            client.tcpNoDelay = true
            client.soTimeout = HEADER_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val request = readRequest(input)
            connect(request.url).use { upstream ->
                upstream.tcpNoDelay = true
                connections.add(upstream)
                try {
                    responseStarted = true
                    exchange(client, input, upstream, request)
                } finally {
                    connections.remove(upstream)
                }
            }
        } catch (exception: Exception) {
            Timber.w(exception, "Local proxy forwarding failed")
            if (!responseStarted && !client.isClosed) {
                try {
                    client.getOutputStream().write(
                        "HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                            .toByteArray(Charsets.ISO_8859_1),
                    )
                } catch (_: IOException) {
                    // The client may already have cancelled this request.
                }
            }
        }
    }

    private fun exchange(client: Socket, input: InputStream, upstream: Socket, request: Request) {
        val output = client.getOutputStream()
        if (request.tunnel) {
            output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
            output.flush()
        } else {
            val upstreamOut = upstream.getOutputStream()
            upstreamOut.write(request.headers.toByteArray(Charsets.ISO_8859_1))
            upstreamOut.flush()
        }
        client.soTimeout = 0
        // A separate copy allows POST bodies, 100-continue, and WebSocket traffic in both directions.
        val upload = executor.submit {
            try {
                input.copyTo(upstream.getOutputStream(), COPY_BUFFER_SIZE)
                upstream.shutdownOutput()
            } catch (_: IOException) {
                // Closing either end cancels the other copy.
            }
        }
        try {
            val upstreamIn = upstream.getInputStream()
            if (request.tunnel || request.upgrade) {
                upstreamIn.copyTo(output, COPY_BUFFER_SIZE)
            } else {
                forwardHttpResponse(BufferedInputStream(upstreamIn), output)
            }
        } finally {
            client.close()
            upload.cancel(true)
        }
    }

    private fun forwardHttpResponse(upstreamIn: BufferedInputStream, clientOut: OutputStream) {
        while (true) {
            val headerBlock = readHeaderBlock(upstreamIn) ?: return
            val raw = headerBlock.toString(Charsets.ISO_8859_1)
            val lines = raw.split("\r\n").filter(String::isNotEmpty)
            if (lines.isEmpty()) return
            val statusCode = lines.first().split(' ').getOrNull(1)?.toIntOrNull() ?: 0
            if (statusCode in INTERIM_STATUS_MIN..INTERIM_STATUS_MAX) {
                clientOut.write(headerBlock)
                clientOut.flush()
                continue
            }
            val rewritten = buildString {
                append(lines.first()).append("\r\n")
                lines.drop(1)
                    .filterNot { line ->
                        val name = line.substringBefore(':').lowercase()
                        name == "connection" || name == "keep-alive"
                    }
                    .forEach { append(it).append("\r\n") }
                append("Connection: close\r\n\r\n")
            }
            clientOut.write(rewritten.toByteArray(Charsets.ISO_8859_1))
            clientOut.flush()
            upstreamIn.copyTo(clientOut, COPY_BUFFER_SIZE)
            return
        }
    }

    fun wasHostRoutedViaSocks5(host: String): Boolean? = routedViaSocks5[host.lowercase(Locale.ROOT)]

    private fun recordRoute(host: String, expectedConfig: Socks5ProxyConfig, viaSocks5: Boolean) {
        if (socks5Proxy.config == expectedConfig) {
            routedViaSocks5[host.lowercase(Locale.ROOT)] = viaSocks5
        }
    }

    private fun connect(url: HttpUrl): Socket {
        val socks5 = socks5Proxy.config ?: return connectDirect(hosts.lookup(url.host), url.port)
        if (socks5.ipRules.isEmpty()) {
            return connectViaSocks5(socks5, url).also { recordRoute(url.host, socks5, true) }
        }
        val mappedOrLiteral = HostsParser.findAddress(hosts.entries, url.host)?.address
            ?: Socks5ProxyParser.parseIpLiteralOrNull(url.host)
        if (mappedOrLiteral != null) {
            val addr = InetAddress.getByAddress(mappedOrLiteral)
            return if (socks5.matchesIp(mappedOrLiteral)) {
                require(!(addr.isLoopbackAddress && url.port == port)) { "Proxy loop" }
                connectViaSocks5(socks5, url).also { recordRoute(url.host, socks5, true) }
            } else {
                connectDirect(listOf(addr), url.port).also { recordRoute(url.host, socks5, false) }
            }
        }
        val resolved = hosts.lookup(url.host)
        return if (resolved.any { socks5.matchesIp(it.address) }) {
            connectViaSocks5(socks5, url).also { recordRoute(url.host, socks5, true) }
        } else {
            connectDirect(resolved, url.port).also { recordRoute(url.host, socks5, false) }
        }
    }

    private fun connectViaSocks5(socks5: Socks5ProxyConfig, url: HttpUrl): Socket =
        Socks5Connector.connect(
            proxy = socks5,
            targetHost = url.host,
            targetPort = url.port,
            hosts = hosts,
            localProxyPort = port,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
        )

    private fun connectDirect(addresses: List<InetAddress>, targetPort: Int): Socket {
        var failure: IOException? = null
        for (address in addresses) {
            require(!(address.isLoopbackAddress && targetPort == port)) { "Proxy loop" }
            val socket = Socket(Proxy.NO_PROXY)
            try {
                socket.connect(InetSocketAddress(address, targetPort), CONNECT_TIMEOUT_MS)
                return socket
            } catch (exception: IOException) {
                socket.close()
                failure = exception
            }
        }
        throw failure ?: IOException("No address available")
    }

    private data class Request(val url: HttpUrl, val tunnel: Boolean, val upgrade: Boolean, val headers: String)

    private fun readHeaderBlock(input: InputStream): ByteArray? {
        val bytes = ByteArrayOutputStream()
        var ending = 0
        while (ending != HEADER_END) {
            val value = input.read()
            if (value < 0) return null
            require(bytes.size() < MAX_HEADER_BYTES) { "Oversized HTTP headers" }
            bytes.write(value)
            ending = (ending shl BYTE_BITS) or value
        }
        return bytes.toByteArray()
    }

    private fun readRequest(input: InputStream): Request {
        val rawBytes = readHeaderBlock(input) ?: throw IllegalArgumentException("Incomplete proxy headers")
        val lines = rawBytes.toString(Charsets.ISO_8859_1).split("\r\n").filter(String::isNotEmpty)
        val requestLine = lines.first().split(' ')
        require(requestLine.size == REQUEST_PARTS && requestLine[2] in listOf("HTTP/1.0", "HTTP/1.1"))
        val method = requestLine[0]
        require(method.matches(Regex("[A-Z]+")))
        val tunnel = method == "CONNECT"
        val url = requireNotNull(
            (if (tunnel) "https://${requestLine[1]}/" else requestLine[1]).toHttpUrlOrNull(),
        )
        require(url.username.isEmpty() && url.password.isEmpty())
        require(tunnel || url.scheme == "http")
        val headers = lines.drop(1)
        require(headers.all { ':' in it })
        val upgrade = headers.any { it.substringBefore(':').equals("Upgrade", ignoreCase = true) }
        val forwarded = headers.filterNot {
            it.substringBefore(':').lowercase() in listOf(
                "proxy-connection", "proxy-authorization", "connection", "host",
            )
        }
        val host = if (':' in url.host) "[${url.host}]" else url.host
        val hostHeader = if (url.port == HttpUrl.defaultPort(url.scheme)) host else "$host:${url.port}"
        val path = url.encodedPath + (url.encodedQuery?.let { "?$it" } ?: "")
        val head = buildString {
            append("$method $path HTTP/1.1\r\nHost: $hostHeader\r\n")
            forwarded.forEach { append(it).append("\r\n") }
            append(if (upgrade) "Connection: Upgrade\r\n" else "Connection: close\r\n")
            append("\r\n")
        }
        return Request(url, tunnel, upgrade, head)
    }

    companion object {
        private const val MAX_CONNECTIONS = 128
        private const val COPY_BUFFER_SIZE = 64 * 1024
        private const val HEADER_TIMEOUT_MS = 15_000
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val MAX_HEADER_BYTES = 64 * 1024
        private const val REQUEST_PARTS = 3
        private const val BYTE_BITS = 8
        private const val HEADER_END = 0x0d0a0d0a
        private const val INTERIM_STATUS_MIN = 100
        private const val INTERIM_STATUS_MAX = 199
    }
}
