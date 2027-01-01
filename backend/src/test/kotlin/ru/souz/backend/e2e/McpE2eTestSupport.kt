package ru.souz.backend.e2e

import com.fasterxml.jackson.databind.JsonNode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.http.providerHttpClientDefaults
import ru.souz.llms.restJsonMapper
import ru.souz.mcp.McpOAuthPlugin

internal const val MCP_TEST_OWNER = "dce56be5-d2fb-4dcf-b4f3-a96b265ae9e3"

internal suspend fun BackendE2eScope.mcpCandidate(
    path: String, id: String, server: Map<String, Any>, owner: String = MCP_TEST_OWNER,
) = client.post(path) {
    trusted(owner)
    jsonBody(json.writeValueAsString(mapOf("serverId" to id, "server" to server)))
}

internal suspend fun BackendE2eScope.saveMcp(
    servers: Map<String, Map<String, String>>, owner: String = MCP_TEST_OWNER,
) = client.patch(BackendHttpRoutes.SETTINGS) {
    trusted(owner)
    jsonBody(json.writeValueAsString(mapOf("mcp" to servers)))
}

internal class McpE2eServer(
    listResult: String,
    callResult: String,
    initializeFailures: Map<String, HttpStatusCode> = emptyMap(),
) {
    data class Request(val path: String, val authorization: String?, val method: String, val params: JsonNode?)

    private val received = CopyOnWriteArrayList<Request>()
    val requests: List<Request> get() = received.toList()

    private val mcpHttp = HttpClient(MockEngine { request ->
        val rpc = if (request.method == HttpMethod.Post) restJsonMapper.readTree(request.body.toByteArray()) else null
        val method = rpc?.path("method")?.asText() ?: request.method.value
        val path = request.url.encodedPath
        received += Request(path, request.headers[HttpHeaders.Authorization], method, rpc?.path("params"))
        if (method == "initialize") initializeFailures[path]?.let { return@MockEngine respond("", it) }
        val result = when (method) {
            "DELETE" -> return@MockEngine respond("", HttpStatusCode.OK)
            "notifications/initialized", "notifications/cancelled" ->
                return@MockEngine respond("", HttpStatusCode.Accepted)
            "initialize" -> """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"fixture","version":"1"}}"""
            "tools/list" -> listResult
            "tools/call" -> callResult
            else -> error("Unexpected MCP method: $method")
        }
        respond(
            """{"jsonrpc":"2.0","id":${rpc?.get("id")},"result":$result}""",
            headers = headersOf("Content-Type" to listOf("application/json"), "Mcp-Session-Id" to listOf(path)),
        )
    }) {
        providerHttpClientDefaults()
        install(McpOAuthPlugin)
    }

    private val otherHttp = HttpClient(MockEngine { error("MCP requests must use their dedicated transport") })
    val providerClients = ProviderHttpClients(otherHttp, otherHttp, mcp = mcpHttp)
}

internal suspend fun BackendE2eScope.runMcpTurn(owner: String, prompt: String): String {
    val chat = createPublicChat(owner)
    val sent = client.post(BackendHttpRoutes.chatMessages(chat)) {
        trusted(owner)
        jsonBody(json.writeValueAsString(mapOf("content" to prompt)))
    }
    assertEquals(HttpStatusCode.OK, sent.status)
    backend.awaitExecution(UUID.fromString(sent.jsonBody().at("/execution/id").asText()))
    val messages = client.get(BackendHttpRoutes.chatMessages(chat)) { trusted(owner) }.jsonBody().path("items")
    return messages.last().path("content").asText()
}
