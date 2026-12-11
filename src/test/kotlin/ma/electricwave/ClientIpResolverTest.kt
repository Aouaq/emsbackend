package ma.electricwave

import ma.electricwave.security.ClientIpResolver
import org.junit.jupiter.api.Test
import org.springframework.mock.web.MockHttpServletRequest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ClientIpResolverTest {

    private fun request(remote: String, forwardedFor: String? = null) = MockHttpServletRequest().apply {
        remoteAddr = remote
        forwardedFor?.let { addHeader("X-Forwarded-For", it) }
    }

    @Test
    fun `an exact trusted proxy hands over the client from X-Forwarded-For`() {
        val resolver = ClientIpResolver("127.0.0.1")

        assertEquals("203.0.113.9", resolver.resolve(request("127.0.0.1", "203.0.113.9")))
    }

    @Test
    fun `a CIDR range trusts every address inside it`() {
        val resolver = ClientIpResolver("172.16.0.0/12")

        assertEquals("198.51.100.7", resolver.resolve(request("172.18.0.1", "198.51.100.7, 172.18.0.1")))
        assertEquals("198.51.100.7", resolver.resolve(request("172.31.255.254", "198.51.100.7")))
    }

    @Test
    fun `addresses outside a CIDR range are not trusted`() {
        val resolver = ClientIpResolver("172.16.0.0/12")

        assertEquals("172.32.0.1", resolver.resolve(request("172.32.0.1", "198.51.100.7")))
        assertEquals("8.8.8.8", resolver.resolve(request("8.8.8.8", "198.51.100.7")))
    }

    @Test
    fun `an IPv6 range trusts its addresses`() {
        val resolver = ClientIpResolver("fd00::/8")

        assertEquals("203.0.113.5", resolver.resolve(request("fd12:3456::1", "203.0.113.5")))
        assertEquals("fe80::1", resolver.resolve(request("fe80::1", "203.0.113.5")))
    }

    @Test
    fun `an IPv4 proxy seen as an IPv4-mapped IPv6 address is still trusted`() {
        val resolver = ClientIpResolver("172.16.0.0/12")

        assertEquals("198.51.100.7", resolver.resolve(request("::ffff:172.18.0.1", "198.51.100.7")))
    }

    @Test
    fun `an entry that is not an IP range is refused at startup`() {
        assertFailsWith<IllegalArgumentException> { ClientIpResolver("proxy.internal") }
        assertFailsWith<IllegalArgumentException> { ClientIpResolver("172.16.0.0/33") }
    }
}
