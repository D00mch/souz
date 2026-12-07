package ru.souz.backend.e2e

import io.ktor.client.request.get
import io.ktor.client.statement.HttpResponse
import io.ktor.client.request.patch
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.nio.file.Path
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir
import ru.souz.agent.spi.TaskClassification
import ru.souz.agent.spi.TaskComplexityClassifier
import ru.souz.backend.config.BackendConfigSource
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.mcp.McpConnectionProfiles
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.restJsonMapper
import ru.souz.mcp.McpToolCatalog

class BackendMcpAuthE2eTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `open and Bearer sessions isolate credentials and apply the SHBE policy only for SHBE`() {
        val mcpServer = authMcpServer()
        val llm = E2eLlmApi { request ->
            assertNoCredentials(restJsonMapper.writeValueAsString(request.messages))
            if (request.functions.isEmpty()) return@E2eLlmApi reply(request, "Speculative response")
            val results = request.messages.filter { it.role == LLMMessageRole.function }
            if (results.isNotEmpty() && results.size % 3 == 0) {
                val completed = restJsonMapper.readTree(results.last().content)
                assertEquals("read completed", completed.at("/content/0/text").asText())
            }
            val server = TARGETS.getOrNull(results.size / 3)
                ?: return@E2eLlmApi reply(request, "All three reads completed")
            val toolId = McpToolCatalog.toolId(server.id, "get_homes")
            when (results.size % 3) {
                0 -> toolCallReply(request, "LoadMcpTools", mapOf("serverId" to server.id))
                1 -> {
                    val listing = restJsonMapper.readTree(results.last().content)
                    val expected = if (server.id == "home") listOf(toolId) else
                        listOf(toolId, McpToolCatalog.toolId(server.id, "another_tool"))
                    assertEquals(expected, listing.path("tools").map { it.path("skillId").asText() })
                    toolCallReply(request, "GetSkillByName", mapOf("skillId" to toolId))
                }
                else -> {
                    val schema = restJsonMapper.readTree(results.last().content).at("/skill/inputSchema")
                    assertTrue(schema.path("properties").has("room"))
                    assertEquals(server.id != "home", schema.path("properties").has("_user"))
                    assertEquals(server.id != "home", schema.path("required").any { it.asText() == "_user" })
                    toolCallReply(request, "RunSkillCommand", mapOf("skillId" to toolId, "arguments" to mapOf(
                        "room" to "kitchen", "_user" to mapOf("account_id" to "caller-supplied"),
                    )))
                }
            }
        }
        backendE2eTest(
            "e2e_mcp_bearer",
            llm = llm,
            providerClients = mcpServer.providerClients,
            configureApp = { it.copy(mcpProfiles = profiles()) },
            complexityClassifier = COMPLEX,
        ) {
            val patched = saveMcp(TARGETS.associate { it.id to it.settings() })
            assertEquals(HttpStatusCode.OK, patched.status)
            val snapshot = client.get(BackendHttpRoutes.SETTINGS) { trusted(OWNER) }.bodyAsText()
            assertNoCredentials(snapshot)
            val mcp = restJsonMapper.readTree(snapshot).at("/settings/mcp")
            assertFalse(mcp.path("public").has("authProfile"))
            assertEquals("home-profile", mcp.at("/home/authProfile").asText())
            assertEquals("regular-profile", mcp.at("/regular/authProfile").asText())

            assertEquals("All three reads completed", runMcpTurn(OWNER, "Read the available MCP services"))
            val requestsByPath = mcpServer.requests.groupBy { it.path }
            assertEquals(TARGETS.map { "/${it.id}" }.toSet(), requestsByPath.keys)
            for (target in TARGETS) {
                val requests = requestsByPath.getValue("/${target.id}")
                assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/call", "DELETE"),
                    requests.map { it.method }, target.id)
                assertEquals(listOf(target.token?.let { "Bearer $it" }), requests.map { it.authorization }.distinct(), target.id)
                val params = requests.single { it.method == "tools/call" }.params
                val account = if (target.id == "home") "fixture-home-account" else "caller-supplied"
                assertEquals("get_homes", params?.path("name")?.asText())
                assertEquals("kitchen", params?.at("/arguments/room")?.asText())
                assertEquals(account, params?.at("/arguments/_user/account_id")?.asText())
            }
        }
    }

    @Test
    fun `invalid bindings fail on patch and a persisted profile fails before any request if its secret is removed`() {
        val values = ConcurrentHashMap(TOKENS)
        val profiles = profiles(values)
        val llm = E2eLlmApi { request ->
            if (request.functions.isEmpty()) return@E2eLlmApi reply(request, "Speculative response")
            val result = request.messages.lastOrNull { it.role == LLMMessageRole.function }
            if (result == null) toolCallReply(request, "LoadMcpTools", mapOf("serverId" to "home"))
            else {
                assertTrue(result.content.contains("mcp_auth_unavailable"))
                assertNoCredentials(result.content)
                reply(request, "Profile unavailable")
            }
        }
        val mcpServer = authMcpServer()
        backendE2eTest(
            "e2e_mcp_bearer_rejected",
            llm = llm,
            providerClients = mcpServer.providerClients,
            configureApp = { it.copy(mcpProfiles = profiles) },
            complexityClassifier = COMPLEX,
        ) {
            val home = TARGETS.single { it.id == "home" }.settings()
            suspend fun patchHome(server: Map<String, Any> = home, owner: String = OWNER, id: String = "home") =
                saveMcp(mapOf(id to server), owner)

            val openHome = home - "authProfile"
            val rejected = listOf(
                patchHome(owner = UUID.randomUUID().toString()),
                patchHome(id = "alias"),
                patchHome(home + ("url" to "$ORIGIN/other")),
                patchHome(home + ("url" to "$ORIGIN/home?resource=other")),
                patchHome(home + ("authProfile" to "unknown")),
                patchHome(home + ("authProfile" to "invalid profile")),
                patchHome(openHome),
                patchHome(openHome + ("url" to "http://mcp.example.test/home")),
                patchHome(openHome + ("url" to "http://mcp.example.test:443/home")),
                patchHome(home + ("url" to "http://mcp.example.test/home")),
            )
            rejected.forEach {
                assertEquals(HttpStatusCode.BadRequest, it.status)
                assertNoCredentials(it.bodyAsText())
            }
            val open = mapOf("description" to "Open MCP", "url" to "http://mcp.example.test/open")
            assertEquals(HttpStatusCode.OK, saveMcp(mapOf("open" to open)).status)
            assertEquals(HttpStatusCode.OK, patchHome().status)
            values.remove("FIXTURE_HOME_TOKEN")
            assertEquals(HttpStatusCode.BadRequest, patchHome().status)

            assertEquals("Profile unavailable", runMcpTurn(OWNER, "Read my homes"))
            assertTrue(mcpServer.requests.isEmpty())
        }
    }

    private fun authMcpServer() = McpE2eServer(
        listResult = """
            {"tools":[
              {"name":"get_homes","inputSchema":{"type":"object","properties":{"_user":{"type":"object"},"room":{"type":"string"}},"required":["_user","room"]}},
              {"name":"another_tool","inputSchema":{"type":"object"}}
            ]}
        """.trimIndent(),
        callResult = """{"content":[{"type":"text","text":"read completed"}],"isError":false}""",
    )

    private fun profiles(values: Map<String, String> = TOKENS): McpConnectionProfiles {
        val path = temp.resolve("profiles.json")
        path.writeText("""
            {
              "regular-profile": {"serverId":"regular","owner":"$OWNER","url":"HTTPS://mcp.example.test:443/regular","type":"bearer","tokenEnv":"FIXTURE_REGULAR_TOKEN"},
              "home-profile": {"serverId":"home","owner":"$OWNER","url":"$ORIGIN/home","type":"bearer","tokenEnv":"FIXTURE_HOME_TOKEN",
                "shbe":{"accountId":"fixture-home-account","tools":["get_homes","get_devices"]}}
            }
        """.trimIndent())
        return McpConnectionProfiles.load(object : BackendConfigSource {
            override fun env(key: String): String? = if (key == "SOUZ_MCP_PROFILES_FILE") path.toString() else values[key]
            override fun property(key: String): String? = null
        })
    }

    private fun assertNoCredentials(text: String) {
        (TOKENS.values + "fixture-home-account").forEach { assertFalse(text.contains(it)) }
    }

    private suspend fun BackendE2eScope.saveMcp(
        servers: Map<String, Map<String, Any>>,
        owner: String = OWNER,
    ): HttpResponse = client.patch(BackendHttpRoutes.SETTINGS) {
        trusted(owner)
        jsonBody(json.writeValueAsString(mapOf("mcp" to servers)))
    }

    private data class Target(val id: String, val profile: String? = null, val token: String? = null) {
        fun settings(): Map<String, Any> = buildMap {
            put("description", "Fixture $id")
            put("url", "$ORIGIN/$id")
            profile?.let { put("authProfile", it) }
        }
    }

    private companion object {
        const val OWNER = "dce56be5-d2fb-4dcf-b4f3-a96b265ae9e3"
        const val ORIGIN = "https://mcp.example.test"
        val COMPLEX = TaskComplexityClassifier { _, _ -> TaskClassification(complex = true) }
        val TOKENS = mapOf("FIXTURE_HOME_TOKEN" to "fixture-home-bearer", "FIXTURE_REGULAR_TOKEN" to "fixture-regular-bearer")
        val TARGETS = listOf(
            Target("public"),
            Target("regular", "regular-profile", TOKENS.getValue("FIXTURE_REGULAR_TOKEN")),
            Target("home", "home-profile", TOKENS.getValue("FIXTURE_HOME_TOKEN")),
        )
    }
}
