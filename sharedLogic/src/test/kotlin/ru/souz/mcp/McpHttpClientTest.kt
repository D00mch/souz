package ru.souz.mcp

import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.request.get
import java.net.InetAddress
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.Headers
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import ru.souz.http.NetworkPolicy
import ru.souz.llms.restJsonMapper
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

@Timeout(20)
class McpHttpClientTest {
    @Test
    fun `OAuth requires an exact HTTPS resource before resolving credentials and rejects missing grants`() = runBlocking {
        val server = McpTestServer { error("Unexpected MCP request") }
        server.client.use { http ->
            val oauth = McpOAuth("$MCP_TEST_URL?owner=1") { error("Unexpected credential resolution") }
            val connection = McpConnection(oauth = oauth)
            assertFailsWith<IllegalArgumentException> { McpConnection(bearerToken = "static", oauth = oauth) }
            for (url in listOf("$MCP_TEST_URL?owner=2", "$MCP_TEST_URL/other?owner=1", "http://mcp.example.test/mcp?owner=1")) {
                assertFailsWith<IllegalArgumentException> { McpHttpSession.connect(http, url, connection = connection) }
            }
            for (token in listOf(null, "", "invalid\nvalue")) {
                val missing = McpConnection(oauth = McpOAuth(MCP_TEST_URL) { token })
                assertEquals(McpConnectionCheck.AUTHORIZATION_REQUIRED, McpHttpSession.check(http, MCP_TEST_URL, missing))
            }
            assertEquals(0, (http.engine as MockEngine).requestHistory.size)
        }
    }

    @Test
    fun `real SDK uses bounded HTTP for inline SSE discovery JSON calls and session termination`() = runBlocking {
        val deleted = CompletableDeferred<Unit>()
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method == "DELETE") {
                        deleted.complete(Unit)
                        return MockResponse(code = 200)
                    }
                    if (request.method != "POST") return MockResponse(code = 405)
                    val rpc = restJsonMapper.readTree(request.body!!.utf8())
                    val method = rpc.path("method").asText()
                    val negotiated = "2025-06-18"
                    val version = if (method == "initialize") rpc.at("/params/protocolVersion").asText() else negotiated
                    if (request.headers["MCP-Protocol-Version"] != version) return MockResponse(code = 400)
                    if (method.startsWith("notifications/")) return MockResponse(code = 202)
                    val result = when (method) {
                        "initialize" -> """{"protocolVersion":"$negotiated","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}"""
                        "tools/list" -> """{"tools":[{"name":"read","inputSchema":{"type":"object"}}]}"""
                        else -> """{"content":[{"type":"text","text":"done"}],"isError":false}"""
                    }
                    val json = """{"jsonrpc":"2.0","id":${rpc["id"]},"result":$result}"""
                    return MockResponse(body = if (method == "tools/list") "data: $json\n\n" else json,
                        headers = Headers.headersOf("Content-Type", if (method == "tools/list") "text/event-stream" else "application/json",
                            "Mcp-Session-Id", "fixture"))
                }
            }
            createMcpHttpClient(NetworkPolicy(setOf("http://127.0.0.1:${server.port}/mcp"))).use { http ->
                val url = "http://127.0.0.1:${server.port}/mcp"
                val session = McpHttpSession.connect(http, url)
                try {
                    assertEquals("read", session.listTools().single().name)
                    val result = restJsonMapper.readTree(session.callTool("read", emptyMap()))
                    assertEquals("done", result.path("content")[0].path("text").asText())
                } finally { session.close() }
                assertEquals(true, deleted.isCompleted)
                assertEquals(405, http.get(url).status.value)
            }
        }
    }

    @Test
    fun `a Bearer session refuses an allowlisted HTTP endpoint before connecting`() = runBlocking {
        MockWebServer().use { server ->
            server.start(InetAddress.getByName("127.0.0.1"), 0)
            val url = "http://127.0.0.1:${server.port}/mcp"
            createMcpHttpClient(NetworkPolicy(setOf(url))).use { http ->
                assertFailsWith<IllegalArgumentException> {
                    McpHttpSession.connect(http, url, connection = McpConnection(bearerToken = "fixture-only-token"))
                }
                assertEquals(0, server.requestCount)
            }
        }
    }
}
