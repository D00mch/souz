package ru.souz.http

import java.net.InetAddress
import java.net.UnknownHostException
import okhttp3.Dns
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class NetworkPolicyTest {
    @Test
    fun `model destinations require public HTTPS or an exact operator exception`() {
        val privateUrl = "http://model:8000/v1/chat/completions"
        val models = NetworkPolicy(setOf(privateUrl), allowPublicHttp = false)
        models.validateUrl(privateUrl)
        models.validateUrl("https://public.example/v1/chat/completions")
        assertFailsWith<IllegalArgumentException> { models.validateUrl("http://public.example/v1/chat/completions") }
        assertFailsWith<IllegalArgumentException> { models.validateUrl("http://model:8000/other/chat/completions") }
        assertFailsWith<IllegalArgumentException> { models.validateUrl("https://127.0.0.1/v1/chat/completions") }
    }

    @Test
    fun `HTTP parser accepts normalized endpoints while preserving destination restrictions`() {
        val policy = NetworkPolicy(setOf("https://xn--bcher-kva.example/mcp%20tools?x=1"), allowPublicHttp = true)
        policy.validateUrl("HTTPS://bücher.example:443/unused/../mcp tools?x=1")
        policy.validateUrl("https://public.example/mcp tools")
        val invalid = listOf(
            "", "not a URL", "https://", "file:///tmp/mcp", "ftp://public.example/mcp",
            "https://user:secret@public.example/mcp", "https://public.example/mcp#fragment",
            "https://public.example/mcp#", "https://public.example/" + "x".repeat(2_048),
            "https://bücher.example/mcp tools?x=2", "https://bücher.example/admin?x=1",
            "HTTP://127.0.0.1:80/unused/../mcp tools",
        )
        invalid.forEach { assertFailsWith<IllegalArgumentException>(it) { policy.validateUrl(it) } }
    }

    @Test
    fun `literal destinations reject reserved IPv4 IPv6 and alternative numeric forms`() {
        val policy = NetworkPolicy(allowPublicHttp = true)
        val blocked = listOf("0.0.0.0", "10.0.0.1", "100.64.1.1", "127.0.0.1", "127.1", "2130706433",
            "169.254.169.254", "172.16.0.1", "192.168.0.1", "198.18.0.1", "224.0.0.1",
            "[::]", "[::1]", "[::ffff:127.0.0.1]", "[fc00::1]", "[fe80::1]", "[2002:7f00:1::]",
            "[64:ff9b::7f00:1]", "[2001:db8::1]", "localhost", "x.localhost")
        blocked.forEach { host -> assertFailsWith<IllegalArgumentException>(host) { policy.validateUrl("http://$host/mcp") } }
        listOf("1.1.1.1", "[2606:4700:4700::1111]", "mcp.example.test").forEach {
            policy.validateUrl("https://$it/mcp")
        }
    }

    @Test
    fun `DNS checks every answer on each lookup and private exceptions bind exact endpoints`() {
        var answers = listOf(InetAddress.getByName("1.1.1.1"))
        val dns = Dns { answers }
        val policy = NetworkPolicy(resolver = dns)
        assertEquals(answers, policy.lookup("server.example"))
        answers = answers + InetAddress.getByName("127.0.0.1")
        assertFailsWith<UnknownHostException> { policy.lookup("server.example") }
        val allowed = NetworkPolicy(setOf("https://server.example/mcp"), dns)
        assertEquals(answers, allowed.lookup("server.example"))
        assertFailsWith<UnknownHostException> { allowed.lookup("other.server.example") }
        allowed.validateUrl("https://server.example/mcp")
        listOf("https://server.example/admin", "https://server.example:8443/mcp",
            "http://server.example/mcp", "https://server.example/mcp?other=1").forEach {
            assertFailsWith<IllegalArgumentException> { allowed.validateUrl(it) }
        }
        assertTrue(NetworkPolicy(setOf("http://127.0.0.1/mcp")).let {
            it.validateUrl("http://127.0.0.1/mcp")
            true
        })
    }
}
