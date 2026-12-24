package ru.souz.http

import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import java.net.InetAddress
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Dns
import okhttp3.Headers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Timeout(20)
class RestrictedHttpClientTest {
    @Test
    fun `real HTTP client blocks literal and DNS private destinations before reaching a socket`() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            restrictedHttpClient(NetworkPolicy(allowPublicHttp = true)).use { http ->
                assertFailsWith<Exception> { http.get("http://127.0.0.1:${server.port}/mcp").bodyAsText() }
            }
            val policy = NetworkPolicy(resolver = Dns { listOf(InetAddress.getByName("127.0.0.1")) }, allowPublicHttp = true)
            restrictedHttpClient(policy).use { http ->
                assertFailsWith<Exception> { http.get("http://mcp.example.test:${server.port}/mcp").bodyAsText() }
            }
            assertEquals(0, server.requestCount)
        }
    }

    @Test
    fun `an operator allowed endpoint cannot redirect requests to another origin`() = runBlocking {
        MockWebServer().use { source ->
            MockWebServer().use { target ->
                source.start(InetAddress.getByName("127.0.0.1"), 0)
                target.start(InetAddress.getByName("127.0.0.1"), 0)
                source.enqueue(MockResponse(code = 302, headers = Headers.headersOf(
                    "Location", "http://127.0.0.1:${target.port}/internal")))
                restrictedHttpClient(NetworkPolicy(setOf("http://127.0.0.1:${source.port}/mcp"))).use { http ->
                    val response = http.get("http://127.0.0.1:${source.port}/mcp")
                    assertEquals(302, response.status.value)
                    response.bodyAsText()
                    assertFailsWith<Exception> { http.get("http://127.0.0.1:${source.port}/admin").bodyAsText() }
                    assertFailsWith<Exception> { http.get("http://127.0.0.1:${target.port}/mcp").bodyAsText() }
                }
                assertEquals(1, source.requestCount)
                assertEquals(0, target.requestCount)
            }
        }
    }

    @Test
    fun `wire encoding and known or chunked response limits reject without replay`() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val oversized = "x".repeat(MAX_RESPONSE_BYTES.toInt() + 1)
            val rejected = listOf(
                MockResponse(body = "{}", headers = Headers.headersOf("Content-Type", "application/json; charset=utf-16")),
                MockResponse(body = "{}", headers = Headers.headersOf("Content-Type", "application/json", "Content-Encoding", "gzip")),
                MockResponse(body = oversized),
                MockResponse.Builder().chunkedBody(oversized, 8_192).build(),
            )
            rejected.forEach(server::enqueue)
            server.enqueue(MockResponse(body = "{}", headers = Headers.headersOf("Content-Type", "application/json; charset=UTF-8")))
            val url = "http://127.0.0.1:${server.port}/mcp"
            restrictedHttpClient(NetworkPolicy(setOf(url))).use { http ->
                repeat(rejected.size) { assertFailsWith<Exception> { http.get(url).bodyAsText() } }
                assertEquals("{}", http.get(url).bodyAsText())
            }
            assertEquals(rejected.size + 1, server.requestCount)
        }
    }
}
