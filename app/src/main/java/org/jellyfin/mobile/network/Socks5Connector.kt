package org.jellyfin.mobile.network

import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.IDN
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap

/** RFC 1928 + RFC 1929 SOCKS5 TCP client with remote DNS and automatic local-DNS IP fallback. */
object Socks5Connector {
    private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
    private const val DEFAULT_HANDSHAKE_TIMEOUT_MS = 15_000
    private const val SOCKS_VERSION = 0x05
    private const val AUTH_VERSION = 0x01
    private const val AUTH_NONE = 0x00
    private const val AUTH_PASSWORD = 0x02
    private const val AUTH_NO_ACCEPTABLE = 0xFF
    private const val CMD_CONNECT = 0x01
    private const val ATYP_IPV4 = 0x01
    private const val ATYP_DOMAIN = 0x03
    private const val ATYP_IPV6 = 0x04
    private const val REP_SUCCESS = 0x00
    private const val REP_ADDRESS_TYPE_NOT_SUPPORTED = 0x08
    private const val IPV4_SIZE = 4
    private const val IPV6_SIZE = 16
    private const val MAX_BYTE = 0xFF
    private const val PORT_SHIFT = 8

    private val domainUnsupportedProxies = ConcurrentHashMap.newKeySet<Pair<String, Int>>()

    private class Socks5ReplyException(val replyCode: Int, message: String) : IOException(message)

    fun clearCapabilities() {
        domainUnsupportedProxies.clear()
    }

    @Suppress("LongParameterList")
    fun connect(
        proxy: Socks5ProxyConfig,
        targetHost: String,
        targetPort: Int,
        hosts: CustomHosts,
        localProxyPort: Int,
        connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
        handshakeTimeoutMs: Int = DEFAULT_HANDSHAKE_TIMEOUT_MS,
    ): Socket {
        val mappedAddress = HostsParser.findAddress(hosts.entries, targetHost)?.address
        val literalAddress = if (mappedAddress == null) Socks5ProxyParser.parseIpLiteralOrNull(targetHost) else null
        val ipBytes = mappedAddress ?: literalAddress
        if (ipBytes != null) {
            return connectTarget(
                proxy = proxy,
                targetHost = targetHost,
                targetIp = ipBytes,
                targetPort = targetPort,
                hosts = hosts,
                localProxyPort = localProxyPort,
                connectTimeoutMs = connectTimeoutMs,
                handshakeTimeoutMs = handshakeTimeoutMs,
            )
        }

        val proxyKey = proxy.host to proxy.port
        if (proxyKey !in domainUnsupportedProxies) {
            try {
                return connectTarget(
                    proxy = proxy,
                    targetHost = targetHost,
                    targetIp = null,
                    targetPort = targetPort,
                    hosts = hosts,
                    localProxyPort = localProxyPort,
                    connectTimeoutMs = connectTimeoutMs,
                    handshakeTimeoutMs = handshakeTimeoutMs,
                )
            } catch (exception: Socks5ReplyException) {
                if (exception.replyCode != REP_ADDRESS_TYPE_NOT_SUPPORTED) throw exception
                domainUnsupportedProxies.add(proxyKey)
                Timber.i(
                    "SOCKS5 proxy %s:%d rejected domain ATYP (0x08); falling back to local DNS",
                    proxy.host,
                    proxy.port,
                )
            }
        }
        return connectResolvedDomain(
            proxy = proxy,
            targetHost = targetHost,
            targetPort = targetPort,
            hosts = hosts,
            localProxyPort = localProxyPort,
            connectTimeoutMs = connectTimeoutMs,
            handshakeTimeoutMs = handshakeTimeoutMs,
            proxyKey = proxyKey,
        )
    }

    @Suppress("LongParameterList")
    private fun connectResolvedDomain(
        proxy: Socks5ProxyConfig,
        targetHost: String,
        targetPort: Int,
        hosts: CustomHosts,
        localProxyPort: Int,
        connectTimeoutMs: Int,
        handshakeTimeoutMs: Int,
        proxyKey: Pair<String, Int>,
    ): Socket {
        val addresses = try {
            hosts.lookup(targetHost).sortedBy { it.address.size }
        } catch (exception: UnknownHostException) {
            return connectTarget(
                proxy = proxy,
                targetHost = targetHost,
                targetIp = null,
                targetPort = targetPort,
                hosts = hosts,
                localProxyPort = localProxyPort,
                connectTimeoutMs = connectTimeoutMs,
                handshakeTimeoutMs = handshakeTimeoutMs,
            ).also {
                domainUnsupportedProxies.remove(proxyKey)
            }.also {
                Timber.i(
                    "SOCKS5 proxy %s:%d accepted domain ATYP after local DNS failure: %s",
                    proxy.host,
                    proxy.port,
                    exception.message,
                )
            }
        }

        var failure: IOException? = null
        for (address in addresses) {
            try {
                return connectTarget(
                    proxy = proxy,
                    targetHost = targetHost,
                    targetIp = address.address,
                    targetPort = targetPort,
                    hosts = hosts,
                    localProxyPort = localProxyPort,
                    connectTimeoutMs = connectTimeoutMs,
                    handshakeTimeoutMs = handshakeTimeoutMs,
                )
            } catch (exception: IOException) {
                failure = exception
            }
        }
        throw failure ?: IOException("No resolved address available for $targetHost")
    }

    @Suppress("LongParameterList")
    private fun connectTarget(
        proxy: Socks5ProxyConfig,
        targetHost: String,
        targetIp: ByteArray?,
        targetPort: Int,
        hosts: CustomHosts,
        localProxyPort: Int,
        connectTimeoutMs: Int,
        handshakeTimeoutMs: Int,
    ): Socket {
        val socket = openAndAuthenticate(proxy, hosts, localProxyPort, connectTimeoutMs, handshakeTimeoutMs)
        try {
            val input = DataInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())
            sendConnectRequest(output, targetHost, targetIp, targetPort)
            readConnectReply(input)
            socket.soTimeout = 0
            return socket
        } catch (exception: Exception) {
            socket.close()
            throw exception
        }
    }

    fun testHandshake(
        proxy: Socks5ProxyConfig,
        hosts: CustomHosts,
        localProxyPort: Int = -1,
    ): Long {
        val startNanos = System.nanoTime()
        openAndAuthenticate(
            proxy = proxy,
            hosts = hosts,
            localProxyPort = localProxyPort,
            connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
            handshakeTimeoutMs = DEFAULT_HANDSHAKE_TIMEOUT_MS,
        ).use {
            return ((System.nanoTime() - startNanos) / 1_000_000L).coerceAtLeast(1L)
        }
    }

    private fun openAndAuthenticate(
        proxy: Socks5ProxyConfig,
        hosts: CustomHosts,
        localProxyPort: Int,
        connectTimeoutMs: Int,
        handshakeTimeoutMs: Int,
    ): Socket {
        var failure: IOException? = null
        val addresses = hosts.lookup(proxy.host)
        for (address in addresses) {
            require(!(address.isLoopbackAddress && localProxyPort > 0 && proxy.port == localProxyPort)) {
                "SOCKS5 proxy loop"
            }
            val socket = Socket(Proxy.NO_PROXY)
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(address, proxy.port), connectTimeoutMs)
                socket.soTimeout = handshakeTimeoutMs
                val input = DataInputStream(socket.getInputStream())
                val output = BufferedOutputStream(socket.getOutputStream())
                authenticate(input, output, proxy)
                return socket
            } catch (exception: IOException) {
                socket.close()
                failure = exception
            } catch (exception: RuntimeException) {
                socket.close()
                throw exception
            }
        }
        throw failure ?: IOException("No address available for SOCKS5 proxy")
    }

    private fun authenticate(input: DataInputStream, output: BufferedOutputStream, proxy: Socks5ProxyConfig) {
        if (proxy.hasAuth) {
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), 0x02, AUTH_NONE.toByte(), AUTH_PASSWORD.toByte()))
        } else {
            output.write(byteArrayOf(SOCKS_VERSION.toByte(), 0x01, AUTH_NONE.toByte()))
        }
        output.flush()

        val reply = ByteArray(2)
        input.readFully(reply)
        val version = reply[0].toInt() and MAX_BYTE
        val method = reply[1].toInt() and MAX_BYTE
        if (version != SOCKS_VERSION) throw IOException("Invalid SOCKS5 greeting version: $version")

        when (method) {
            AUTH_NONE -> return
            AUTH_PASSWORD -> {
                if (!proxy.hasAuth) throw IOException("SOCKS5 proxy requires username/password authentication")
                val userBytes = proxy.username.orEmpty().toByteArray(Charsets.UTF_8)
                val passBytes = proxy.password.orEmpty().toByteArray(Charsets.UTF_8)
                require(userBytes.size <= MAX_BYTE && passBytes.size <= MAX_BYTE) {
                    "SOCKS5 credentials exceed 255 bytes"
                }
                output.write(AUTH_VERSION)
                output.write(userBytes.size)
                output.write(userBytes)
                output.write(passBytes.size)
                output.write(passBytes)
                output.flush()

                val authReply = ByteArray(2)
                input.readFully(authReply)
                val authStatus = authReply[1].toInt() and MAX_BYTE
                if (authReply[0].toInt() != AUTH_VERSION || authStatus != 0x00) {
                    throw IOException("SOCKS5 authentication failed (status $authStatus)")
                }
            }
            AUTH_NO_ACCEPTABLE -> throw IOException("SOCKS5 proxy rejected authentication methods")
            else -> throw IOException("Unsupported SOCKS5 authentication method: $method")
        }
    }

    private fun sendConnectRequest(
        output: BufferedOutputStream,
        targetHost: String,
        targetIp: ByteArray?,
        targetPort: Int,
    ) {
        output.write(SOCKS_VERSION)
        output.write(CMD_CONNECT)
        output.write(0x00)
        if (targetIp != null) {
            when (targetIp.size) {
                IPV4_SIZE -> {
                    output.write(ATYP_IPV4)
                    output.write(targetIp)
                }
                IPV6_SIZE -> {
                    output.write(ATYP_IPV6)
                    output.write(targetIp)
                }
                else -> throw IOException("Unsupported IP address size: ${targetIp.size}")
            }
        } else {
            val asciiHost = IDN.toASCII(targetHost.removeSuffix(".")).toByteArray(Charsets.US_ASCII)
            require(asciiHost.size in 1..MAX_BYTE) { "Target domain name too long for SOCKS5" }
            output.write(ATYP_DOMAIN)
            output.write(asciiHost.size)
            output.write(asciiHost)
        }
        output.write((targetPort ushr PORT_SHIFT) and MAX_BYTE)
        output.write(targetPort and MAX_BYTE)
        output.flush()
    }

    private fun readConnectReply(input: DataInputStream) {
        val header = ByteArray(4)
        input.readFully(header)
        val version = header[0].toInt() and MAX_BYTE
        val replyCode = header[1].toInt() and MAX_BYTE
        val addressType = header[3].toInt() and MAX_BYTE
        if (version != SOCKS_VERSION) throw IOException("Invalid SOCKS5 reply version: $version")
        if (replyCode != REP_SUCCESS) {
            throw Socks5ReplyException(replyCode, "SOCKS5 connect failed: ${describeReply(replyCode)}")
        }

        when (addressType) {
            ATYP_IPV4 -> skipBytes(input, IPV4_SIZE + 2)
            ATYP_IPV6 -> skipBytes(input, IPV6_SIZE + 2)
            ATYP_DOMAIN -> {
                val length = input.readUnsignedByte()
                skipBytes(input, length + 2)
            }
            else -> throw IOException("Invalid SOCKS5 address type: $addressType")
        }
    }

    private fun skipBytes(input: DataInputStream, count: Int) {
        val discard = ByteArray(count)
        input.readFully(discard)
    }

    @Suppress("MagicNumber")
    private fun describeReply(code: Int): String = when (code) {
        0x01 -> "general SOCKS server failure"
        0x02 -> "connection not allowed by ruleset"
        0x03 -> "network unreachable"
        0x04 -> "host unreachable"
        0x05 -> "connection refused"
        0x06 -> "TTL expired"
        0x07 -> "command not supported"
        0x08 -> "address type not supported"
        else -> "error code $code"
    }
}
