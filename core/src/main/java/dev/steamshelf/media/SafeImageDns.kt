package dev.steamshelf.media

import okhttp3.Dns
import java.net.InetAddress
import java.net.UnknownHostException

/**
 * DNS guard for remote artwork fetches. OkHttp connects to the exact [InetAddress] instances returned by
 * [lookup], so rejecting non-public answers here prevents both direct private-IP fetches and DNS-rebinding
 * time-of-check/time-of-use races (we never resolve a host twice: once for validation and once to connect).
 *
 * Every resolved address must be public; a single private/loopback/link-local answer poisons the lookup,
 * which defeats round-robin lists mixing one public and one private address.
 */
class SafeArtworkDns(
    private val system: Dns = Dns.SYSTEM,
    private val isAllowedAddress: (InetAddress) -> Boolean = { address -> isPublicAddress(address) },
) : Dns {
    override fun lookup(hostname: String): List<InetAddress> {
        val resolved = try {
            system.lookup(hostname)
        } catch (e: UnknownHostException) {
            throw e
        }
        if (resolved.isEmpty() || resolved.any { !isAllowedAddress(it) }) {
            throw UnknownHostException("Artwork host did not resolve exclusively to public addresses")
        }
        return resolved
    }

    companion object {
        private fun u(byte: Byte): Int = byte.toInt() and 0xff

        fun isPublicIpv4(a: Int, b: Int, c: Int, d: Int): Boolean {
            if (a !in 0..255 || b !in 0..255 || c !in 0..255 || d !in 0..255) return false
            if (a == 0 || a == 10 || a == 127 || a >= 224) return false // this-net, RFC1918, loopback, multicast/reserved/broadcast
            if (a == 100 && b in 64..127) return false // CGNAT 100.64/10
            if (a == 169 && b == 254) return false // link-local 169.254/16
            if (a == 172 && b in 16..31) return false // RFC1918 172.16/12
            if (a == 192 && b == 168) return false // RFC1918 192.168/16
            if (a == 192 && b == 0 && (c == 0 || c == 2)) return false // IETF protocol assignments + TEST-NET-1
            if (a == 192 && b == 88 && c == 99) return false // deprecated 6to4 relay anycast
            if (a == 198 && b in 18..19) return false // benchmarking 198.18/15
            if (a == 198 && b == 51 && c == 100) return false // TEST-NET-2 documentation
            if (a == 203 && b == 0 && c == 113) return false // TEST-NET-3 documentation
            return true
        }

        private fun isPublicIpv6(raw: ByteArray): Boolean {
            if (raw.size != 16) return false
            val b0 = u(raw[0])
            if ((b0 and 0xfe) == 0xfc) return false // fc00::/7 ULA (fc.. and fd..)
            if (b0 == 0xfe && (u(raw[1]) and 0xc0) == 0x80) return false // fe80::/10 link-local
            if (b0 == 0xff) return false // ff00::/8 multicast
            if (b0 == 0x20 && u(raw[1]) == 0x01 && u(raw[2]) == 0x0d && u(raw[3]) == 0xb8) return false // 2001:db8::/32 doc

            // IPv4-mapped ::ffff:a.b.c.d
            val mappedPrefix = raw.copyOfRange(0, 10).all { it.toInt() == 0 }
            if (mappedPrefix && u(raw[10]) == 0xff && u(raw[11]) == 0xff) {
                return isPublicIpv4(u(raw[12]), u(raw[13]), u(raw[14]), u(raw[15]))
            }
            // IPv4-compatible / unspecified / loopback ::a.b.c.d (includes :: and ::1, both rejected by isPublicIpv4)
            if (raw.copyOfRange(0, 12).all { it.toInt() == 0 }) {
                return isPublicIpv4(u(raw[12]), u(raw[13]), u(raw[14]), u(raw[15]))
            }
            return true
        }

        fun isPublicAddress(address: InetAddress): Boolean {
            if (address.isAnyLocalAddress || address.isLoopbackAddress ||
                address.isLinkLocalAddress || address.isSiteLocalAddress || address.isMulticastAddress) return false
            val raw = address.address ?: return false
            return when (raw.size) {
                4 -> isPublicIpv4(u(raw[0]), u(raw[1]), u(raw[2]), u(raw[3]))
                16 -> isPublicIpv6(raw)
                else -> false
            }
        }

        /**
         * Checks an IP literal host (with or without IPv6 brackets). Never performs a DNS lookup.
         * Returns false for non-literals or unparsable literals.
         */
        fun isPublicIpLiteral(rawHost: String): Boolean {
            val host = rawHost.removeSurrounding("[", "]").removeSuffix(".")
            if (':' in host) {
                val parsed = runCatching { InetAddress.getByName(host) }.getOrNull() ?: return false
                return isPublicAddress(parsed)
            }
            val parts = host.split('.')
            if (parts.size != 4) return false
            val octets = parts.map { part ->
                if (part.isEmpty() || part.length > 3 || part.any { it !in '0'..'9' }) return false
                part.toIntOrNull() ?: return false
            }
            return isPublicIpv4(octets[0], octets[1], octets[2], octets[3])
        }
    }
}

/** True when [host] is (or canonicalizes to) an IPv4/IPv6 literal rather than a DNS name. Never resolves DNS. */
internal fun looksLikeIpLiteral(host: String): Boolean {
    val clean = host.removeSurrounding("[", "]").removeSuffix(".")
    if (':' in clean) return true
    if (clean.isEmpty() || clean.all { it.isDigit() || it == '.' }) return true
    // Hex or mixed hex-octal dotted IPv4 spellings (OkHttp canonicalizes these, but stay defensive).
    if (clean.startsWith("0x") || clean.contains(".0x")) return true
    return false
}

/** Validates a literal [host] as a public IP address without triggering DNS resolution. */
internal fun isPublicLiteralHost(host: String): Boolean {
    if (!looksLikeIpLiteral(host)) return false
    return SafeArtworkDns.isPublicIpLiteral(host)
}
