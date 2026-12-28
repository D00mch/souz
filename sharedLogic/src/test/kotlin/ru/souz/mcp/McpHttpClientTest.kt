package ru.souz.mcp

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import java.net.InetAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Dns
import okhttp3.Headers
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.Timeout
import ru.souz.llms.restJsonMapper
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Timeout(20)
class McpHttpClientTest {
    @Test
    fun `HTTP 503 with Retry-After zero cannot replay an MCP POST`() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse(code = 503, headers = Headers.headersOf("Retry-After", "0")))
            server.enqueue(MockResponse(body = "unexpected replay"))
            val url = "http://127.0.0.1:${server.port}/mcp"
            val rpc = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"create_event","arguments":{}}}"""
            createMcpHttpClient(McpNetworkPolicy(setOf(url))).use { http ->
                val response = http.post(url) { setBody(rpc) }
                assertEquals(503, response.status.value)
                response.bodyAsText()
            }
            assertEquals(1, server.requestCount)
            assertEquals(rpc, server.takeRequest().body!!.utf8())
        }
    }

    @TestFactory
    fun `real SDK propagates negotiated protocol before initialized discovery calls and termination`() =
        listOf("2025-11-25", "2025-03-26").flatMap { version ->
            listOf(false, true).map { sse ->
                dynamicTest("$version with ${if (sse) "SSE" else "JSON"} initialization") {
                    verifyNegotiatedProtocol(version, sse)
                }
            }
        }

    private fun verifyNegotiatedProtocol(version: String, sse: Boolean) = runBlocking {
        val deleted = CompletableDeferred<Unit>()
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "DELETE") {
                        if (request.headers["MCP-Protocol-Version"] != version) return MockResponse(code = 400)
                        deleted.complete(Unit)
                        return MockResponse(code = 200)
                    }
                    if (request.method != "POST") return MockResponse(code = 405)
                    val rpc = restJsonMapper.readTree(request.body!!.utf8())
                    val method = rpc.path("method").asText()
                    if (method != "initialize" && request.headers["MCP-Protocol-Version"] != version) {
                        return MockResponse(code = 400)
                    }
                    if (method.startsWith("notifications/")) return MockResponse(code = 202)
                    val result = when (method) {
                        "initialize" -> """{"protocolVersion":"$version","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}"""
                        "tools/list" -> """{"tools":[{"name":"read","inputSchema":{"type":"object"}}]}"""
                        else -> """{"content":[{"type":"text","text":"done"}],"isError":false}"""
                    }
                    val json = """{"jsonrpc":"2.0","id":${rpc["id"]},"result":$result}"""
                    val inlineSse = method == "tools/list" || (method == "initialize" && sse)
                    return MockResponse(body = if (inlineSse) "data: $json\n\n" else json,
                        headers = Headers.headersOf("Content-Type", if (inlineSse) "text/event-stream" else "application/json",
                            "Mcp-Session-Id", "fixture"))
                }
            }
            createMcpHttpClient(McpNetworkPolicy(setOf("http://127.0.0.1:${server.port}/mcp"))).use { http ->
                val url = "http://127.0.0.1:${server.port}/mcp"
                val session = McpHttpSession.connect(http, url)
                try {
                    assertEquals("read", session.listTools().single().name)
                    val result = restJsonMapper.readTree(session.callTool("read", emptyMap()))
                    assertEquals("done", result.path("content")[0].path("text").asText())
                } finally { session.close() }
                assertEquals(true, deleted.isCompleted)
                val initialize = restJsonMapper.readTree(server.takeRequest().body!!.utf8())
                assertEquals("2025-11-25", initialize.path("params").path("protocolVersion").asText())
                val followups = List(server.requestCount - 1) { server.takeRequest() }
                for (request in followups) {
                    assertEquals(listOf(version), request.headers.values("MCP-Protocol-Version"), request.method)
                    assertEquals("fixture", request.headers["Mcp-Session-Id"], request.method)
                }
                // The SDK may open a GET/SSE stream concurrently with the ordered POSTs.
                val methods = followups.filter { it.method != "GET" }.map { request ->
                    if (request.method == "DELETE") "DELETE"
                    else restJsonMapper.readTree(request.body!!.utf8()).path("method").asText()
                }
                assertEquals(listOf("notifications/initialized", "tools/list", "tools/call", "DELETE"), methods)
                assertEquals(405, http.get(url).status.value)
                assertEquals("GET", server.takeRequest().method)
                val beforeCheck = server.requestCount
                assertEquals(McpConnectionCheck.AVAILABLE, McpHttpSession.check(http, url, McpConnection()))
                val checkMethods = List(server.requestCount - beforeCheck) { server.takeRequest() }
                    .filter { it.method != "GET" }.map { request ->
                        if (request.method == "DELETE") "DELETE"
                        else restJsonMapper.readTree(request.body!!.utf8()).path("method").asText()
                    }
                // Checking uses the same negotiated protocol and closes without discovering or invoking tools.
                assertEquals(listOf("initialize", "notifications/initialized", "DELETE"), checkMethods)
            }
        }
    }

    @TestFactory
    fun `connection checks classify HTTP failures without replaying initialization`() = listOf(
        401 to McpConnectionCheck.AUTHORIZATION_REQUIRED,
        403 to McpConnectionCheck.ACCESS_DENIED,
        503 to McpConnectionCheck.UNAVAILABLE,
    ).map { (status, expected) ->
        dynamicTest("HTTP $status returns $expected") {
            runBlocking {
                MockWebServer().use { server ->
                    server.start(InetAddress.getByName("127.0.0.1"), 0)
                    server.enqueue(MockResponse(code = status))
                    val url = "http://127.0.0.1:${server.port}/mcp"
                    createMcpHttpClient(McpNetworkPolicy(setOf(url))).use { http ->
                        assertEquals(expected, McpHttpSession.check(http, url, McpConnection()))
                    }
                    assertEquals(1, server.requestCount)
                }
            }
        }
    }

    @Test
    fun `a Bearer session refuses an allowlisted HTTP endpoint before connecting`() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val url = "http://127.0.0.1:${server.port}/mcp"
            createMcpHttpClient(McpNetworkPolicy(setOf(url))).use { http ->
                assertFailsWith<IllegalArgumentException> {
                    McpHttpSession.connect(http, url, bearerToken = "fixture-only-token")
                }
                assertEquals(0, server.requestCount)
            }
        }
    }

    @Test
    fun `real HTTP client blocks literal and DNS private destinations before reaching a socket`() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            createMcpHttpClient().use { http ->
                assertFailsWith<Exception> { http.get("http://127.0.0.1:${server.port}/mcp").bodyAsText() }
            }
            val policy = McpNetworkPolicy(resolver = Dns { listOf(InetAddress.getByName("127.0.0.1")) })
            createMcpHttpClient(policy).use { http ->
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
                createMcpHttpClient(McpNetworkPolicy(setOf("http://127.0.0.1:${source.port}/mcp"))).use { http ->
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
            val oversized = "x".repeat(McpLimits.RESPONSE_BYTES.toInt() + 1)
            val rejected = listOf(
                MockResponse(body = "{}", headers = Headers.headersOf("Content-Type", "application/json; charset=utf-16")),
                MockResponse(body = "{}", headers = Headers.headersOf("Content-Type", "application/json", "Content-Encoding", "gzip")),
                MockResponse(body = oversized),
                MockResponse.Builder().chunkedBody(oversized, 8_192).build(),
            )
            rejected.forEach(server::enqueue)
            server.enqueue(MockResponse(body = "{}", headers = Headers.headersOf("Content-Type", "application/json; charset=UTF-8")))
            val url = "http://127.0.0.1:${server.port}/mcp"
            createMcpHttpClient(McpNetworkPolicy(setOf(url))).use { http ->
                repeat(rejected.size) { assertFailsWith<Exception> { http.get(url).bodyAsText() } }
                assertEquals("{}", http.get(url).bodyAsText())
            }
            assertEquals(rejected.size + 1, server.requestCount)
        }
    }
}
