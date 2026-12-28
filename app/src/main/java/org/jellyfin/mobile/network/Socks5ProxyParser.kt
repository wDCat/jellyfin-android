package org.jellyfin.mobile.network

import java.net.IDN
import java.net.InetAddress
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64
import java.util.Locale

data class Socks5ProxyConfig(
    val host: String,
    val port: Int,
    val username: String? = null,
    val password: String? = null,
    val ipRules: List<IpCidrRule> = emptyList(),
) {
    val hasAuth: Boolean
        get() = !username.isNullOrEmpty() || !password.isNullOrEmpty()

    fun matchesIp(ipBytes: ByteArray): Boolean = ipRules.isEmpty() || ipRules.any { it.matches(ipBytes) }

    fun toUri(includeCredentials: Boolean = true): String {
        val formattedHost = if (':' in host && !host.startsWith('[')) "[$host]" else host
        val auth = if (includeCredentials && hasAuth) {
            val encodedUser = encodeSegment(username.orEmpty())
            val encodedPass = encodeSegment(password.orEmpty())
            if (encodedPass.isNotEmpty()) "$encodedUser:$encodedPass@" else "$encodedUser@"
        } else {
            ""
        }
        return "socks5://$auth$formattedHost:$port"
    }

    fun toDisplaySummary(): String {
        val formattedHost = if (':' in host && !host.startsWith('[')) "[$host]" else host
        return when {
            !username.isNullOrEmpty() -> "socks5://$username@$formattedHost:$port"
            !password.isNullOrEmpty() -> "socks5://***@$formattedHost:$port"
            else -> "socks5://$formattedHost:$port"
        }
    }

    private fun encodeSegment(value: String): String =
        URLEncoder.encode(value, Charsets.UTF_8.name()).replace("+", "%20")
}

object Socks5ProxyParser {
    const val MIN_PORT = 1
    const val MAX_PORT = 65_535
    const val MAX_AUTH_BYTES = 255
    private const val MAX_HOST_LENGTH = 253
    private const val IPV4_BYTES = 4
    private const val MAX_BYTE = 255
    private const val BASE64_MASK = 3
    private val ipv6Characters = Regex("[0-9a-fA-F:.]+")
    private val hostnameLabel = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
    private val supportedSchemes = setOf("socks5", "socks5h", "socks")

    fun parse(raw: String): Socks5ProxyConfig {
        val cleaned = stripQuotes(raw.trim())
        require(cleaned.isNotEmpty()) { "Empty SOCKS5 link" }

        val lower = cleaned.lowercase(Locale.ROOT)
        return when {
            lower.startsWith("tg://socks") ||
                lower.startsWith("https://t.me/socks") ||
                lower.startsWith("http://t.me/socks") -> parseTelegram(cleaned)
            "://" in cleaned -> parseSchemeUri(cleaned)
            else -> parseAuthority(cleaned)
        }
    }

    fun parseFields(
        host: String,
        port: String,
        username: String,
        password: String,
        ipRules: List<IpCidrRule> = emptyList(),
    ): Socks5ProxyConfig {
        val normalizedHost = validateHost(host.trim())
        val parsedPort = parsePort(port.trim())
        val user = username.takeIf { it.isNotEmpty() }
        val pass = password.takeIf { it.isNotEmpty() }
        validateAuth(user, pass)
        return Socks5ProxyConfig(normalizedHost, parsedPort, user, pass, ipRules)
    }

    fun parseIpLiteralOrNull(value: String): ByteArray? {
        val trimmed = value.removePrefix("[").removeSuffix("]")
        if (':' in trimmed) {
            if (!trimmed.matches(ipv6Characters)) return null
            return try {
                InetAddress.getByName(trimmed).address
            } catch (_: java.net.UnknownHostException) {
                null
            }
        }
        val parts = trimmed.split('.')
        if (parts.size != IPV4_BYTES) return null
        val bytes = ByteArray(IPV4_BYTES)
        for (index in parts.indices) {
            val part = parts[index]
            if (part.isEmpty() || !part.all(Char::isDigit)) return null
            val number = part.toIntOrNull() ?: return null
            if (number !in 0..MAX_BYTE) return null
            bytes[index] = number.toByte()
        }
        return bytes
    }

    private fun parseTelegram(input: String): Socks5ProxyConfig {
        val withoutFragment = input.substringBefore('#')
        val queryIndex = withoutFragment.indexOf('?')
        require(queryIndex >= 0) { "Missing Telegram SOCKS5 query parameters" }
        val params = parseQuery(withoutFragment.substring(queryIndex + 1))
        val host = params["server"] ?: throw IllegalArgumentException("Missing server parameter")
        val port = params["port"] ?: throw IllegalArgumentException("Missing port parameter")
        val username = params["user"].orEmpty()
        val password = params["pass"].orEmpty()
        return parseFields(host, port, username, password)
    }

    private fun parseSchemeUri(input: String): Socks5ProxyConfig {
        val schemeEnd = input.indexOf("://")
        val scheme = input.substring(0, schemeEnd).lowercase(Locale.ROOT)
        require(scheme in supportedSchemes) { "Unsupported scheme: $scheme" }
        val withoutFragment = input.substring(schemeEnd + 3).substringBefore('#')
        val slashIndex = withoutFragment.indexOf('/')
        val authority = if (slashIndex >= 0) {
            val path = withoutFragment.substring(slashIndex)
            require(path == "/") { "Unexpected path in SOCKS5 URI" }
            withoutFragment.substring(0, slashIndex)
        } else {
            withoutFragment
        }
        require(authority.isNotEmpty()) { "Empty SOCKS5 authority" }

        if (':' !in authority && '@' !in authority && '[' !in authority) {
            val decoded = decodeBase64Utf8(authority)
            if (decoded != null && (':' in decoded || '@' in decoded)) {
                return parseAuthority(decoded)
            }
        }
        return parseAuthority(authority)
    }

    private fun parseAuthority(authority: String): Socks5ProxyConfig {
        val trimmed = authority.trim()
        require(trimmed.isNotEmpty()) { "Empty SOCKS5 address" }
        val atIndex = trimmed.lastIndexOf('@')
        val userInfo = if (atIndex >= 0) trimmed.substring(0, atIndex) else null
        val hostPort = if (atIndex >= 0) trimmed.substring(atIndex + 1) else trimmed

        val (host, port) = parseHostPort(hostPort)
        val (username, password) = parseUserInfo(userInfo)
        validateAuth(username, password)
        return Socks5ProxyConfig(host, port, username, password)
    }

    private fun parseUserInfo(userInfo: String?): Pair<String?, String?> {
        if (userInfo.isNullOrEmpty()) return null to null
        val colonIndex = userInfo.indexOf(':')
        if (colonIndex >= 0) {
            val user = percentDecode(userInfo.substring(0, colonIndex)).takeIf { it.isNotEmpty() }
            val pass = percentDecode(userInfo.substring(colonIndex + 1)).takeIf { it.isNotEmpty() }
            return user to pass
        }
        val decoded = decodeBase64Utf8(userInfo)
        if (decoded != null && ':' in decoded) {
            val sep = decoded.indexOf(':')
            val user = decoded.substring(0, sep).takeIf { it.isNotEmpty() }
            val pass = decoded.substring(sep + 1).takeIf { it.isNotEmpty() }
            return user to pass
        }
        return percentDecode(userInfo).takeIf { it.isNotEmpty() } to null
    }

    private fun parseHostPort(hostPort: String): Pair<String, Int> {
        require(hostPort.isNotEmpty()) { "Missing host and port" }
        val rawHost: String
        val rawPort: String
        if (hostPort.startsWith('[')) {
            val closeBracket = hostPort.indexOf(']')
            require(closeBracket > 1) { "Invalid IPv6 address" }
            require(closeBracket + 1 < hostPort.length && hostPort[closeBracket + 1] == ':') { "Missing port" }
            rawHost = hostPort.substring(1, closeBracket)
            rawPort = hostPort.substring(closeBracket + 2)
        } else {
            val colonIndex = hostPort.lastIndexOf(':')
            require(colonIndex > 0) { "Missing port" }
            rawHost = hostPort.substring(0, colonIndex)
            rawPort = hostPort.substring(colonIndex + 1)
        }
        return validateHost(rawHost) to parsePort(rawPort)
    }

    private fun validateHost(rawHost: String): String {
        val trimmed = rawHost.trim().removePrefix("[").removeSuffix("]")
        require(trimmed.isNotEmpty()) { "Host must not be empty" }
        require(trimmed.none { it.isWhitespace() || it.isISOControl() }) { "Host contains invalid characters" }

        if (':' in trimmed) {
            require(parseIpLiteralOrNull(trimmed) != null) { "Invalid IPv6 host" }
            return trimmed
        }
        if (trimmed.all { it.isDigit() || it == '.' }) {
            require(parseIpLiteralOrNull(trimmed) != null) { "Invalid IPv4 host" }
            return trimmed
        }
        val ascii = try {
            IDN.toASCII(trimmed.removeSuffix("."))
        } catch (exception: IllegalArgumentException) {
            throw IllegalArgumentException("Invalid hostname", exception)
        }
        require(ascii.isNotEmpty() && ascii.length <= MAX_HOST_LENGTH) { "Invalid hostname length" }
        require(ascii.split('.').all { it.matches(hostnameLabel) }) { "Invalid hostname format" }
        return ascii.lowercase(Locale.ROOT)
    }

    private fun parsePort(rawPort: String): Int {
        require(rawPort.isNotEmpty() && rawPort.all(Char::isDigit)) { "Invalid port" }
        val port = rawPort.toIntOrNull() ?: throw IllegalArgumentException("Invalid port")
        require(port in MIN_PORT..MAX_PORT) { "Port out of range" }
        return port
    }

    private fun validateAuth(username: String?, password: String?) {
        val userLen = username?.toByteArray(Charsets.UTF_8)?.size ?: 0
        val passLen = password?.toByteArray(Charsets.UTF_8)?.size ?: 0
        require(userLen <= MAX_AUTH_BYTES) { "Username exceeds 255 UTF-8 bytes" }
        require(passLen <= MAX_AUTH_BYTES) { "Password exceeds 255 UTF-8 bytes" }
    }

    private fun parseQuery(query: String): Map<String, String> = buildMap {
        query.split('&').forEach { pair ->
            if (pair.isNotEmpty()) {
                val eq = pair.indexOf('=')
                if (eq >= 0) {
                    val key = urlDecode(pair.substring(0, eq)).lowercase(Locale.ROOT)
                    val value = urlDecode(pair.substring(eq + 1))
                    put(key, value)
                }
            }
        }
    }

    private fun stripQuotes(value: String): String =
        if (value.length >= 2 && ((value.startsWith('"') && value.endsWith('"')) || (value.startsWith('\'') && value.endsWith('\'')))) {
            value.substring(1, value.length - 1).trim()
        } else {
            value
        }

    private fun urlDecode(value: String): String = try {
        URLDecoder.decode(value, Charsets.UTF_8.name())
    } catch (exception: IllegalArgumentException) {
        throw IllegalArgumentException("Invalid URL encoding", exception)
    }

    private fun percentDecode(value: String): String = urlDecode(value.replace("+", "%2B"))

    private fun decodeBase64Utf8(value: String): String? {
        if (value.isEmpty() || value.length % 4 == 1) return null
        val padded = when (value.length and BASE64_MASK) {
            2 -> "$value=="
            3 -> "$value="
            else -> value
        }
        val bytes = try {
            Base64.getUrlDecoder().decode(padded)
        } catch (_: IllegalArgumentException) {
            try {
                Base64.getDecoder().decode(padded)
            } catch (_: IllegalArgumentException) {
                return null
            }
        }
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }
}
