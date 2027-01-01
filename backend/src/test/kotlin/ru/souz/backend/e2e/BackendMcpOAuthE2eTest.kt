package ru.souz.backend.e2e

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.get
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.Url
import io.ktor.http.parseQueryString
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ru.souz.agent.spi.TaskClassification
import ru.souz.agent.spi.TaskComplexityClassifier
import ru.souz.backend.app.SkillOAuthProviderCredentials
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.restJsonMapper
import ru.souz.mcp.McpToolCatalog
import ru.souz.skilloauth.impl.AuthorizationCodeOAuthClient
import ru.souz.skilloauth.impl.AuthorizationCodeOAuthConfig
import ru.souz.skilloauth.impl.OAuthProviderCatalog

class BackendMcpOAuthE2eTest {
    private val owner = MCP_TEST_OWNER
    private val endpoint = "https://mcp.vkusvill.ru/mcp"
    private val server = mapOf("description" to "Groceries", "url" to endpoint, "oauthProvider" to "vkusvill")
    private val credentials = SkillOAuthProviderCredentials("test-client", "private-secret", "https://test.example/oauth/callback")
    private val clock = ShiftedClock()

    @Test
    fun `one sign-in authorizes the checked connection and refreshes the cached session`() {
        val mcp = McpE2eServer(
            listResult = """{"tools":[{"name":"history","inputSchema":{"type":"object","properties":{"page":{"type":"integer"}}}}]}""",
            callResult = """{"content":[{"type":"text","text":"read completed"}],"isError":false}""",
        )
        val grants = CopyOnWriteArrayList<String>()
        provider(grants).use { provider ->
            backendE2eTest(
                "e2e_mcp_oauth", skillOAuth = true, oauthProvider = provider, clock = clock,
                configureApp = { it.copy(skillOAuthProviderCredentials = mapOf(provider.name to credentials)) },
                llm = historyModel(), providerClients = mcp.providerClients,
                complexityClassifier = TaskComplexityClassifier { _, _ -> TaskClassification(complex = true) },
            ) {
                suspend fun check(draft: Map<String, Any> = server, user: String = owner, id: String = "store") =
                    mcpCandidate(BackendHttpRoutes.MCP_CHECK, id, draft, user)
                suspend fun authorize(draft: Map<String, Any> = server) = mcpCandidate(BackendHttpRoutes.MCP_AUTHORIZE, "store", draft)
                suspend fun status(user: String = owner, id: String = "store") =
                    check(user = user, id = id).jsonBody(HttpStatusCode.OK).path("status").asText()
                val disabled = server + ("enabled" to false)
                assertEquals(HttpStatusCode.BadRequest, authorize(disabled).status)
                assertEquals("UNAVAILABLE", check(disabled).jsonBody().path("status").asText())
                for (invalid in listOf(
                    "url" to "$endpoint/other", "url" to "$endpoint?other", "url" to endpoint.replace("https:", "http:"),
                    "oauthProvider" to "unknown", "authProfile" to "static",
                )) {
                    val draft = server + invalid
                    assertEquals(HttpStatusCode.BadRequest, check(draft).status)
                    assertEquals(HttpStatusCode.BadRequest, authorize(draft).status)
                    assertEquals(HttpStatusCode.BadRequest, saveMcp(mapOf("store" to draft)).status)
                }
                assertEquals("AUTHORIZATION_REQUIRED", status())
                val start = authorize()
                assertEquals("no-store", start.headers[HttpHeaders.CacheControl])
                val link = start.jsonBody(HttpStatusCode.OK).path("authorizationUrl").asText()
                val state = Url(link).parameters["state"]!!
                val callback = "${BackendHttpRoutes.OAUTH_CALLBACK}?state=$state&code=private-code"
                assertEquals(HttpStatusCode.OK, client.get(callback).status)
                assertEquals(HttpStatusCode.BadRequest, client.get(callback).status)
                assertEquals("AUTHORIZATION_REQUIRED", status(user = "other-user"))
                assertEquals("AUTHORIZATION_REQUIRED", status(id = "other-store"))
                assertTrue(mcp.requests.isEmpty())
                assertEquals("AVAILABLE", status())
                assertTrue(client.get(BackendHttpRoutes.SETTINGS) { trusted(owner) }.jsonBody().at("/settings/mcp").isEmpty)
                assertTrue(mcp.requests.none { it.method.startsWith("tools/") })
                assertTrue(mcp.requests.all { it.authorization == "Bearer private-access-1" })

                val saved = saveMcp(mapOf("store" to server)).jsonBody(HttpStatusCode.OK)
                assertEquals("vkusvill", saved.at("/settings/mcp/store/oauthProvider").asText())
                assertFalse(saved.toString().contains("private-"))
                assertEquals("Done", runMcpTurn(owner, "Read history"))
                val operations = mcp.requests.filter { it.method.startsWith("tools/") }
                assertEquals(listOf("tools/list", "tools/call", "tools/call"), operations.map { it.method })
                assertEquals(listOf(1, 1, 2).map { "Bearer private-access-$it" }, operations.map { it.authorization })
                assertEquals(2, grants.size)
                assertEquals("Bearer private-access-2", mcp.requests.last { it.method == "DELETE" }.authorization)
                clock.shift += Duration.ofMinutes(3)
                assertEquals("AVAILABLE", status())
                assertEquals("Bearer private-access-3", mcp.requests.last().authorization)
                assertEquals(listOf("private-code", "private-refresh-1", "private-refresh-2"), grants.toList())

                val bootstrap = client.get(BackendHttpRoutes.BOOTSTRAP) { trusted(owner) }.jsonBody(HttpStatusCode.OK)
                val tools = bootstrap["capabilities"]["tools"].map { it["name"].asText() }
                assertEquals(emptySet(), tools.intersect(setOf("ConnectOAuthProvider", "SafeApiCall")))
            }
        }
    }

    private fun historyModel() = E2eLlmApi { request ->
        assertFalse(restJsonMapper.writeValueAsString(request.messages).contains("private-"))
        if (request.functions.isEmpty()) return@E2eLlmApi reply(request, "Speculative response")
        val results = request.messages.filter { it.role == LLMMessageRole.function }
        val id = McpToolCatalog.toolId("store", "history")
        if (results.size >= 3) {
            assertEquals("read completed", restJsonMapper.readTree(results.last().content).at("/content/0/text").asText())
        }
        if (results.size == 4) clock.shift += Duration.ofSeconds(70) // Enter the refresh margin just before cleanup.
        when (results.size) {
            0 -> toolCallReply(request, "LoadMcpTools", mapOf("serverId" to "store"))
            1 -> toolCallReply(request, "GetSkillByName", mapOf("skillId" to id))
            2, 3 -> {
                if (results.size == 3) clock.shift += Duration.ofMinutes(3)
                toolCallReply(request, "RunSkillCommand", mapOf("skillId" to id, "arguments" to mapOf("page" to results.size - 1)))
            }
            else -> reply(request, "Done")
        }
    }

    private fun provider(grants: MutableList<String>): AuthorizationCodeOAuthClient {
        val entry = OAuthProviderCatalog.entries.single { it.name == "vkusvill" }
        val http = HttpClient(MockEngine { request ->
            assertEquals(entry.tokenEndpoint, request.url.toString())
            val form = parseQueryString(request.body.toByteArray().decodeToString())
            grants += form["code"] ?: form["refresh_token"]!!
            val n = grants.size
            respond("""{"access_token":"private-access-$n","refresh_token":"private-refresh-$n","expires_in":120}""")
        })
        return AuthorizationCodeOAuthClient(AuthorizationCodeOAuthConfig(
            entry.name, entry.authorizeEndpoint, entry.tokenEndpoint, credentials.clientId, credentials.clientSecret,
            credentials.redirectUri, entry.allowedApiHosts, entry.extraAuthorizeParams, entry.authorizationScheme, entry.mcp,
        ), http)
    }
}
