package org.jellyfin.mobile.network

import java.net.InetAddress
import java.net.UnknownHostException

/** Normalized IPv4 or IPv6 CIDR rule for matching resolved target addresses. */
class IpCidrRule(
    val networkBytes: ByteArray,
    val prefixLength: Int,
) {
    fun matches(addressBytes: ByteArray): Boolean {
        val candidate = normalizeAddressBytes(addressBytes)
        if (candidate.size != networkBytes.size) return false
        val fullBytes = prefixLength / BITS_PER_BYTE
        for (index in 0 until fullBytes) {
            if (candidate[index] != networkBytes[index]) return false
        }
        val remainingBits = prefixLength % BITS_PER_BYTE
        if (remainingBits > 0) {
            val mask = (FULL_BYTE_MASK shl (BITS_PER_BYTE - remainingBits)) and FULL_BYTE_MASK
            if ((candidate[fullBytes].toInt() and mask) != (networkBytes[fullBytes].toInt() and mask)) {
                return false
            }
        }
        return true
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is IpCidrRule) return false
        return prefixLength == other.prefixLength && networkBytes.contentEquals(other.networkBytes)
    }

    override fun hashCode(): Int = HASH_PRIME * networkBytes.contentHashCode() + prefixLength

    companion object {
        private const val BITS_PER_BYTE = 8
        private const val FULL_BYTE_MASK = 0xFF
        private const val HASH_PRIME = 31
        private const val IPV4_SIZE = 4
        private const val IPV6_SIZE = 16
        private const val IPV4_MAPPED_PREFIX_BYTES = 10
        private const val IPV4_MAPPED_MARKER_INDEX_1 = 10
        private const val IPV4_MAPPED_MARKER_INDEX_2 = 11
        private const val IPV4_MAPPED_BYTE_START = 12

        internal fun normalizeAddressBytes(bytes: ByteArray): ByteArray {
            if (bytes.size == IPV6_SIZE && isIpv4Mapped(bytes)) {
                return bytes.copyOfRange(IPV4_MAPPED_BYTE_START, IPV6_SIZE)
            }
            return bytes
        }

        internal fun toIpv4MappedIpv6(ipv4Bytes: ByteArray): ByteArray {
            val mapped = ByteArray(IPV6_SIZE)
            mapped[IPV4_MAPPED_MARKER_INDEX_1] = FULL_BYTE_MASK.toByte()
            mapped[IPV4_MAPPED_MARKER_INDEX_2] = FULL_BYTE_MASK.toByte()
            ipv4Bytes.copyInto(mapped, destinationOffset = IPV4_MAPPED_BYTE_START)
            return mapped
        }

        internal fun isIpv4Mapped(bytes: ByteArray): Boolean {
            if (bytes.size != IPV6_SIZE) return false
            for (index in 0 until IPV4_MAPPED_PREFIX_BYTES) {
                if (bytes[index] != 0.toByte()) return false
            }
            return (bytes[IPV4_MAPPED_MARKER_INDEX_1].toInt() and FULL_BYTE_MASK) == FULL_BYTE_MASK &&
                (bytes[IPV4_MAPPED_MARKER_INDEX_2].toInt() and FULL_BYTE_MASK) == FULL_BYTE_MASK
        }

        internal fun isIpv4Size(size: Int): Boolean = size == IPV4_SIZE
    }
}

/** Parses newline-, whitespace-, or comma-separated IP/CIDR rules without performing DNS lookups. */
object Socks5IpRuleParser {
    private const val BITS_PER_BYTE = 8
    private const val FULL_BYTE_MASK = 0xFF
    private const val IPV4_SIZE = 4
    private const val MAX_BYTE = 255
    private const val MAX_SPLIT_PARTS = 2
    private val separatorRegex = Regex("[\\s,]+")
    private val ipv6Characters = Regex("[0-9a-fA-F:.]+")

    fun parse(text: String): List<IpCidrRule> = buildList {
        text.lineSequence().forEachIndexed { index, line ->
            val content = line.substringBefore('#').trim()
            if (content.isEmpty()) return@forEachIndexed
            try {
                content.split(separatorRegex).forEach { token ->
                    if (token.isNotEmpty()) {
                        add(parseRule(token))
                    }
                }
            } catch (exception: IllegalArgumentException) {
                throw IllegalArgumentException((index + 1).toString(), exception)
            }
        }
    }.distinct()

    private fun parseRule(token: String): IpCidrRule {
        val parts = token.split('/')
        require(parts.size in 1..MAX_SPLIT_PARTS) { "Invalid CIDR format: $token" }
        val ipBytes = parseIpLiteral(parts[0])
        val maxPrefix = ipBytes.size * BITS_PER_BYTE
        val prefixLength = if (parts.size == MAX_SPLIT_PARTS) {
            parsePrefix(parts[1], maxPrefix)
        } else {
            maxPrefix
        }
        return IpCidrRule(maskHostBits(ipBytes, prefixLength), prefixLength)
    }

    private fun parseIpLiteral(raw: String): ByteArray {
        val trimmed = raw.removePrefix("[").removeSuffix("]")
        require(trimmed.isNotEmpty()) { "Empty IP address" }
        if (':' in trimmed) {
            require(trimmed.matches(ipv6Characters)) { "Invalid IPv6 address: $raw" }
            val parsed = try {
                InetAddress.getByName(trimmed).address
            } catch (exception: UnknownHostException) {
                throw IllegalArgumentException("Invalid IPv6 address: $raw", exception)
            }
            return if (IpCidrRule.isIpv4Size(parsed.size)) {
                IpCidrRule.toIpv4MappedIpv6(parsed)
            } else {
                parsed
            }
        }
        val octets = trimmed.split('.')
        require(octets.size == IPV4_SIZE) { "Invalid IPv4 address: $raw" }
        return ByteArray(IPV4_SIZE) { index ->
            val part = octets[index]
            require(part.isNotEmpty() && part.all(Char::isDigit)) { "Invalid IPv4 octet: $raw" }
            val number = part.toIntOrNull() ?: throw IllegalArgumentException("Invalid IPv4 octet: $raw")
            require(number in 0..MAX_BYTE) { "IPv4 octet out of range: $raw" }
            number.toByte()
        }
    }

    private fun parsePrefix(rawPrefix: String, maxPrefix: Int): Int {
        require(rawPrefix.isNotEmpty() && rawPrefix.all(Char::isDigit)) { "Invalid CIDR prefix: $rawPrefix" }
        val prefix = rawPrefix.toIntOrNull() ?: throw IllegalArgumentException("Invalid CIDR prefix: $rawPrefix")
        require(prefix in 0..maxPrefix) { "CIDR prefix out of range: $prefix" }
        return prefix
    }

    private fun maskHostBits(addressBytes: ByteArray, prefixLength: Int): ByteArray {
        val masked = addressBytes.copyOf()
        val fullBytes = prefixLength / BITS_PER_BYTE
        val remainingBits = prefixLength % BITS_PER_BYTE
        if (fullBytes < masked.size) {
            if (remainingBits > 0) {
                val mask = (FULL_BYTE_MASK shl (BITS_PER_BYTE - remainingBits)) and FULL_BYTE_MASK
                masked[fullBytes] = (masked[fullBytes].toInt() and mask).toByte()
                for (index in (fullBytes + 1) until masked.size) {
                    masked[index] = 0
                }
            } else {
                for (index in fullBytes until masked.size) {
                    masked[index] = 0
                }
            }
        }
        return masked
    }
}
