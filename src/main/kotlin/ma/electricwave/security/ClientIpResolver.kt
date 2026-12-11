package ma.electricwave.security

import jakarta.servlet.http.HttpServletRequest
import org.springframework.beans.factory.annotation.Value
import org.springframework.stereotype.Component
import java.net.InetAddress
import java.net.UnknownHostException

@Component
class ClientIpResolver(
    @Value("\${app.trusted-proxies:}") trustedProxies: String
) {

    private val trusted: List<TrustedNetwork> = trustedProxies
        .split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .map(::parseNetwork)

    fun resolve(request: HttpServletRequest): String {
        val remoteAddress = request.remoteAddr ?: return "unknown"
        if (!isTrusted(remoteAddress)) {
            return remoteAddress
        }
        val forwarded = request.getHeader("X-Forwarded-For") ?: return remoteAddress

        // The header can be attacker-supplied up to the point where our trusted proxy
        // appended its own observed peer address. Walk from the right and skip any
        // entries that are themselves trusted proxies (chained hops); the first
        // non-trusted entry found that way is the one our trusted proxy actually
        // observed on the wire, not one the client could have injected.
        val hops = forwarded
            .split(',')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return hops.lastOrNull { !isTrusted(it) } ?: hops.lastOrNull() ?: remoteAddress
    }

    private fun isTrusted(address: String): Boolean {
        val bytes = literal(address) ?: return false
        return trusted.any { it.contains(bytes) }
    }

    private fun parseNetwork(entry: String): TrustedNetwork {
        val bytes = literal(entry.substringBefore('/'))
            ?: throw IllegalArgumentException("app.trusted-proxies: '$entry' is not an IP address or CIDR range")
        val prefix = if ('/' in entry) entry.substringAfter('/').toIntOrNull() else bytes.size * 8
        if (prefix == null || prefix !in 0..bytes.size * 8) {
            throw IllegalArgumentException("app.trusted-proxies: '$entry' has an invalid prefix length")
        }
        return TrustedNetwork(bytes, prefix)
    }

    /** The address as bytes, or null when the text is not an IP literal. Never resolves a hostname. */
    private fun literal(text: String): ByteArray? {
        if (!IPV4.matches(text) && !(text.contains(':') && IPV6.matches(text))) return null
        return try {
            InetAddress.getByName(text).address
        } catch (ex: UnknownHostException) {
            null
        }
    }

    private class TrustedNetwork(private val network: ByteArray, private val prefix: Int) {
        fun contains(address: ByteArray): Boolean {
            if (address.size != network.size) return false
            val wholeBytes = prefix / 8
            for (i in 0 until wholeBytes) {
                if (address[i] != network[i]) return false
            }
            val remainingBits = prefix % 8
            if (remainingBits == 0) return true
            val mask = (0xFF shl (8 - remainingBits)) and 0xFF
            return (address[wholeBytes].toInt() and mask) == (network[wholeBytes].toInt() and mask)
        }
    }

    private companion object {
        val IPV4 = Regex("""\d{1,3}(\.\d{1,3}){3}""")
        val IPV6 = Regex("""[0-9A-Fa-f:.]+""")
    }
}
