package ru.souz.backend.e2e

import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.Frame
import io.ktor.websocket.send
import java.nio.file.Path
import java.util.concurrent.ConcurrentHashMap
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir
import ru.souz.agent.skills.SkillClassifier
import ru.souz.agent.skills.SkillId
import ru.souz.agent.spi.TaskClassification
import ru.souz.agent.spi.TaskComplexityClassifier
import ru.souz.backend.config.BackendConfigSource
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.mcp.McpConnectionProfiles
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.restJsonMapper
import ru.souz.mcp.McpToolCatalog

class BackendMcpE2eTest {
    @TempDir
    lateinit var temp: Path

    @Test
    fun `credential-free client turns cannot discover or invoke the claimed owner's MCP tools`() {
        val mcp = mcpServer()
        val skillId = HOME.skillId
        val llm = E2eLlmApi { request ->
            if (request.functions.isEmpty()) return@E2eLlmApi reply(request, "Speculative text response")
            assertNoCredentials(restJsonMapper.writeValueAsString(request.messages))
            val system = request.messages.first { it.role == LLMMessageRole.system }.content
            TARGETS.forEach { assertFalse(system.contains("serverId: \"${it.id}\"")) }
            assertFalse(request.functions.any { it.name == McpToolCatalog.LOAD_TOOL_NAME })
            val results = request.messages.filter { it.role == LLMMessageRole.function }
            when {
                results.none { it.name == "GetSkillByName" } ->
                    toolCallReply(request, "GetSkillByName", mapOf("skillId" to skillId))
                results.none { it.name == "RunSkillCommand" } -> {
                    assertEquals("skill_unavailable", restJsonMapper.readTree(results.last().content).path("error").path("code").asText())
                    toolCallReply(request, "RunSkillCommand", mapOf("skillId" to skillId, "arguments" to emptyMap<String, Any>()))
                }
                else -> {
                    assertEquals("skill_unavailable", restJsonMapper.readTree(results.last().content).path("error").path("code").asText())
                    reply(request, "Owner MCP tools unavailable")
                }
            }
        }
        backendE2eTest("e2e_mcp_public", llm = llm,
            providerClients = mcp.providerClients,
            configureApp = { it.copy(mcpProfiles = profiles()) },
            skillClassifier = SkillClassifier { _, descriptions ->
                TARGETS.forEach { assertFalse(SkillId(it.id) in descriptions) }
                emptySet()
            }, complexityClassifier = TaskComplexityClassifier { _, capabilities ->
                TARGETS.forEach { assertFalse("tool-server:${it.id}" in capabilities) }
                TaskClassification(complex = true)
            }) {
            val owner = OWNER
            assertEquals(HttpStatusCode.OK, saveMcp(TARGETS.associate { it.id to it.settings }).status)
            val chat = createPublicChat(owner)
            withPublicSocket(chat) { socket ->
                socket.send(Frame.Text(messageFrame(chat, owner, "public-mcp", text = "Create an owner calendar event")))
                assertEquals("accepted", readJson(socket).path("status").asText())
                assertEquals("thread.status", readJson(socket).path("type").asText())
                assertEquals("thread.completed", readJson(socket).path("type").asText())
            }
            val messages = client.get(BackendHttpRoutes.chatMessages(chat)) { trusted(owner) }.jsonBody().path("items")
            assertEquals("Owner MCP tools unavailable", messages.last().path("content").asText())
            assertTrue(mcp.requests.isEmpty(), "Credential-free turns must not contact any owner MCP server")
        }
    }

    @Test
    fun `MCP tools execute in the real graph after classifier preloading`() = mcpScenario(preload = true)

    @Test
    fun `MCP tools execute in the same run after negative classification and explicit discovery`() = mcpScenario(preload = false)

    @Test
    fun `MCP connection check reports auth and closes successful sessions without changing settings`() {
        val mcp = McpE2eServer("{}", "{}", initializeFailures = mapOf(
            "/protected" to HttpStatusCode.Unauthorized,
            "/forbidden" to HttpStatusCode.Forbidden,
            "/down" to HttpStatusCode.ServiceUnavailable,
        ))
        backendE2eTest("e2e_mcp_check", providerClients = mcp.providerClients, configureApp = { it.copy(mcpProfiles = profiles()) }) {
            val saved = TARGETS.first()
            assertEquals(HttpStatusCode.OK, saveMcp(mapOf(saved.id to saved.settings)).status)
            suspend fun check(target: Target, owner: String = OWNER): HttpResponse = client.post(BackendHttpRoutes.MCP_CHECK) {
                trusted(owner)
                jsonBody(json.writeValueAsString(mapOf("serverId" to target.id, "server" to target.settings)))
            }
            val results = linkedMapOf(
                saved to "AVAILABLE",
                Target("protected") to "AUTHORIZATION_REQUIRED",
                Target("forbidden") to "ACCESS_DENIED",
                Target("down") to "UNAVAILABLE",
                HOME.copy(profile = null) to "AUTHORIZATION_REQUIRED",
                HOME to "AVAILABLE",
            )
            for ((target, status) in results) {
                val response = check(target)
                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals(status, response.jsonBody().path("status").asText())
                assertNoCredentials(response.bodyAsText())
            }
            val unauthorized = check(HOME, "different-mcp-owner")
            assertEquals("AUTHORIZATION_REQUIRED", unauthorized.jsonBody().path("status").asText())
            val oversized = client.post(BackendHttpRoutes.MCP_CHECK) {
                trusted(OWNER)
                jsonBody(json.writeValueAsString(mapOf("serverId" to saved.id,
                    "server" to saved.settings + ("description" to "x".repeat(65_536)))))
            }
            assertEquals(HttpStatusCode.PayloadTooLarge, oversized.status)
            val settings = client.get(BackendHttpRoutes.SETTINGS) { trusted(OWNER) }.jsonBody()
            assertEquals(setOf(saved.id), settings.at("/settings/mcp").fieldNames().asSequence().toSet())
            assertEquals(listOf("initialize", "notifications/initialized", "DELETE"),
                mcp.requests.filter { it.path == "/home" }.map { it.method })
            assertTrue(mcp.requests.filter { it.path == "/home" }.all { it.authorization == "Bearer ${HOME.token}" })
            assertTrue(mcp.requests.none { it.method.startsWith("tools/") })
        }
    }

    private fun mcpScenario(preload: Boolean) {
        val mcp = mcpServer()
        val open = TARGETS.first()
        val llm = E2eLlmApi { request ->
            assertNoCredentials(restJsonMapper.writeValueAsString(request.messages))
            if (request.functions.isEmpty()) return@E2eLlmApi reply(request, "Speculative response")
            val system = request.messages.first { it.role == LLMMessageRole.system }.content
            TARGETS.forEach { assertTrue(system.contains("serverId: \"${it.id}\"")) }
            assertFalse(system.contains(ORIGIN))
            assertTrue(request.functions.any { it.name == McpToolCatalog.LOAD_TOOL_NAME })
            assertTrue(TARGETS.none { target -> request.functions.any { it.name == target.skillId } })

            val results = request.messages.filter { it.role == LLMMessageRole.function }
            if (results.isEmpty()) {
                assertFalse(system.contains("\"room\""))
                assertEquals(if (preload) listOf("/${open.id}") else emptyList(),
                    mcp.requests.filter { it.method == "tools/list" }.map { it.path })
            }
            // Preload supplies the first listing, so the model can look up that tool directly.
            val step = results.size + if (preload) 1 else 0
            val phase = step % 3
            if (phase == 0 && results.isNotEmpty()) {
                val completed = restJsonMapper.readTree(results.last().content)
                assertEquals("read completed", completed.at("/content/0/text").asText())
                assertEquals("read", completed.at("/structuredContent/outcome").asText())
            }
            val target = TARGETS.getOrNull(step / 3)
                ?: return@E2eLlmApi reply(request, "All three reads completed")
            when (phase) {
                0 -> toolCallReply(request, McpToolCatalog.LOAD_TOOL_NAME, mapOf("serverId" to target.id))
                1 -> {
                    results.lastOrNull()?.let {
                        val listing = restJsonMapper.readTree(it.content).path("tools")
                        val expected = if (target == HOME) listOf(target.skillId) else
                            listOf(target.skillId, McpToolCatalog.toolId(target.id, "another_tool"))
                        assertEquals(expected, listing.map { tool -> tool.path("skillId").asText() })
                    }
                    toolCallReply(request, "GetSkillByName", mapOf("skillId" to target.skillId))
                }
                else -> {
                    val schema = restJsonMapper.readTree(results.last().content).at("/skill/inputSchema")
                    assertEquals(2, schema.at("/properties/room/anyOf").size())
                    assertEquals(target != HOME, schema.path("properties").has("_user"))
                    assertEquals(target != HOME, schema.path("required").any { it.asText() == "_user" })
                    toolCallReply(request, "RunSkillCommand", mapOf("skillId" to target.skillId, "arguments" to mapOf(
                        "room" to "kitchen", "_user" to mapOf("account_id" to "caller-supplied"),
                    )))
                }
            }
        }
        backendE2eTest(
            "e2e_mcp_$preload",
            llm = llm,
            providerClients = mcp.providerClients,
            configureApp = { it.copy(mcpProfiles = profiles()) },
            skillClassifier = SkillClassifier { _, descriptions ->
                assertEquals(TARGETS.map { SkillId(it.id) }.toSet(), descriptions.keys)
                if (preload) setOf(SkillId(open.id)) else emptySet()
            },
            complexityClassifier = TaskComplexityClassifier { _, capabilities ->
                assertTrue(TARGETS.all { "tool-server:${it.id}" in capabilities })
                TaskClassification(complex = true)
            },
        ) {
            assertEquals(HttpStatusCode.OK, saveMcp(TARGETS.associate { it.id to it.settings }).status)
            assertEquals("All three reads completed", runMcpTurn(OWNER, "Read the available MCP services"))
            val requestsByPath = mcp.requests.groupBy { it.path }
            assertEquals(TARGETS.map { "/${it.id}" }.toSet(), requestsByPath.keys)
            for (target in TARGETS) {
                val requests = requestsByPath.getValue("/${target.id}")
                assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/call", "DELETE"),
                    requests.map { it.method }, target.id)
                assertEquals(listOf(target.token?.let { "Bearer $it" }), requests.map { it.authorization }.distinct(), target.id)
                val params = requests.single { it.method == "tools/call" }.params
                val account = if (target == HOME) HOME_ACCOUNT else "caller-supplied"
                assertEquals("get_homes", params?.path("name")?.asText())
                assertEquals("kitchen", params?.at("/arguments/room")?.asText())
                assertEquals(account, params?.at("/arguments/_user/account_id")?.asText())
            }
        }
    }

    @Test
    fun `MCP settings validate bindings and replacements and persist per user across backend instances`() =
        backendE2eTest("e2e_mcp_settings", configureApp = { it.copy(mcpProfiles = profiles()) }) {
            val saved = saveMcp(TARGETS.associate { it.id to it.settings })
            assertEquals(HttpStatusCode.OK, saved.status)
            val snapshot = client.get(BackendHttpRoutes.SETTINGS) { trusted(OWNER) }.bodyAsText()
            assertNoCredentials(snapshot)
            val expected = restJsonMapper.readTree(snapshot).at("/settings/mcp")
            val otherOwner = "other-owner"
            assertEquals(0, client.get(BackendHttpRoutes.SETTINGS) { trusted(otherOwner) }.jsonBody().at("/settings/mcp").size())
            assertEquals("Fixture public", expected.at("/public/description").asText())
            assertFalse(expected.path("public").has("authProfile"))
            assertEquals("home-profile", expected.at("/home/authProfile").asText())
            assertEquals("regular-profile", expected.at("/regular/authProfile").asText())

            val open = TARGETS.first().settings
            val home = HOME.settings
            val openHome = home - "authProfile"
            val invalidUrls = listOf(
                "http://127.0.0.1:8765/mcp", "http://[::1]/mcp", "http://169.254.169.254/latest/meta-data/",
                "http://10.0.0.1/admin", "file:///tmp/mcp", "https://user:secret@example.test/mcp", "$ORIGIN/public#fragment",
            )
            val invalid = invalidUrls.map { mapOf("public" to open + ("url" to it)) } + listOf(
                mapOf("bad.id" to open),
                mapOf("public" to open + ("description" to "")),
                mapOf("public" to open + ("description" to "x".repeat(241))),
                mapOf("alias" to home),
                mapOf("home" to home + ("url" to "$ORIGIN/other")),
                mapOf("home" to home + ("url" to "$ORIGIN/home?resource=other")),
                mapOf("home" to home + ("authProfile" to "unknown")),
                mapOf("home" to home + ("authProfile" to "invalid profile")),
                mapOf("home" to openHome),
                mapOf("home" to openHome + ("url" to "http://mcp.example.test/home")),
                mapOf("home" to openHome + ("url" to "http://mcp.example.test:443/home")),
                mapOf("home" to home + ("url" to "http://mcp.example.test/home")),
            )
            for ((owner, servers) in invalid.map { OWNER to it } + (otherOwner to mapOf("home" to home))) {
                val rejected = saveMcp(servers, owner)
                assertEquals(HttpStatusCode.BadRequest, rejected.status, "$owner: $servers")
                assertNoCredentials(rejected.bodyAsText())
            }
            assertEquals(expected, client.get(BackendHttpRoutes.SETTINGS) { trusted(OWNER) }.jsonBody().at("/settings/mcp"))
            withPeerBackend { peer ->
                val fromPeer = peer.client.get(BackendHttpRoutes.SETTINGS) { trusted(OWNER) }.bodyAsText()
                assertEquals(expected, restJsonMapper.readTree(fromPeer).at("/settings/mcp"))
            }
            assertEquals(HttpStatusCode.OK, saveMcp(mapOf("home" to openHome + ("enabled" to false))).status)
            for (url in invalidUrls) {
                assertEquals(HttpStatusCode.BadRequest,
                    saveMcp(mapOf("home" to openHome + mapOf("enabled" to false, "url" to url))).status)
            }
            val normalizedUrl = "HTTPS://bücher.example:443/unused/../mcp tools"
            val accepted = saveMcp(mapOf(
                "normalized" to open + ("url" to "  $normalizedUrl  "),
                "open" to open + ("url" to "http://mcp.example.test/open"),
            ))
            assertEquals(HttpStatusCode.OK, accepted.status)
            assertEquals(normalizedUrl, accepted.jsonBody().at("/settings/mcp/normalized/url").asText())
            assertEquals(HttpStatusCode.OK, saveMcp(emptyMap()).status)
            assertEquals(0, client.get(BackendHttpRoutes.SETTINGS) { trusted(OWNER) }.jsonBody().at("/settings/mcp").size())
        }

    @Test
    fun `a persisted MCP profile fails before any request if its secret is removed`() {
        val values = ConcurrentHashMap(TOKENS)
        val mcp = mcpServer()
        val llm = E2eLlmApi { request ->
            if (request.functions.isEmpty()) return@E2eLlmApi reply(request, "Speculative response")
            val result = request.messages.lastOrNull { it.role == LLMMessageRole.function }
            if (result == null) toolCallReply(request, McpToolCatalog.LOAD_TOOL_NAME, mapOf("serverId" to HOME.id))
            else {
                assertTrue(result.content.contains("mcp_auth_unavailable"))
                assertNoCredentials(result.content)
                reply(request, "Profile unavailable")
            }
        }
        backendE2eTest("e2e_mcp_missing_secret", llm = llm, providerClients = mcp.providerClients,
            configureApp = { it.copy(mcpProfiles = profiles(values)) },
            complexityClassifier = TaskComplexityClassifier { _, _ -> TaskClassification(complex = true) },
        ) {
            val settings = mapOf(HOME.id to HOME.settings)
            assertEquals(HttpStatusCode.OK, saveMcp(settings).status)
            values.remove(HOME_TOKEN_ENV)

            assertEquals("Profile unavailable", runMcpTurn(OWNER, "Read my homes"))
            assertTrue(mcp.requests.isEmpty())
            val rejected = saveMcp(settings)
            assertEquals(HttpStatusCode.BadRequest, rejected.status)
            assertNoCredentials(rejected.bodyAsText())
        }
    }

    private fun mcpServer() = McpE2eServer(
        listResult = """
            {"tools":[
              {"name":"get_homes","inputSchema":{"type":"object","properties":{
                "_user":{"type":"object"},"room":{"anyOf":[{"type":"string"},{"type":"null"}]}},"required":["_user","room"]}},
              {"name":"another_tool","inputSchema":{"type":"object"}}
            ]}
        """.trimIndent(),
        callResult = """{"content":[{"type":"text","text":"read completed"}],"structuredContent":{"outcome":"read"},"isError":false}""",
    )

    private fun profiles(values: Map<String, String> = TOKENS): McpConnectionProfiles {
        val path = temp.resolve("profiles.json")
        path.writeText("""
            {
              "regular-profile": {"serverId":"regular","owner":"$OWNER","url":"HTTPS://mcp.example.test:443/regular","type":"bearer","tokenEnv":"FIXTURE_REGULAR_TOKEN"},
              "home-profile": {"serverId":"home","owner":"$OWNER","url":"$ORIGIN/home","type":"bearer","tokenEnv":"$HOME_TOKEN_ENV",
                "shbe":{"accountId":"$HOME_ACCOUNT","tools":["get_homes","get_devices"]}}
            }
        """.trimIndent())
        return McpConnectionProfiles.load(object : BackendConfigSource {
            override fun env(key: String): String? = if (key == "SOUZ_MCP_PROFILES_FILE") path.toString() else values[key]
            override fun property(key: String): String? = null
        })
    }

    private fun assertNoCredentials(text: String) {
        (TOKENS.values + HOME_ACCOUNT).forEach { assertFalse(text.contains(it)) }
    }

    private suspend fun BackendE2eScope.saveMcp(
        servers: Map<String, Map<String, Any>>,
        owner: String = OWNER,
    ): HttpResponse = client.patch(BackendHttpRoutes.SETTINGS) {
        trusted(owner)
        jsonBody(json.writeValueAsString(mapOf("mcp" to servers)))
    }

    private data class Target(val id: String, val profile: String? = null, val token: String? = null) {
        val skillId = McpToolCatalog.toolId(id, "get_homes")
        val settings = buildMap {
            put("description", "Fixture $id")
            put("url", "$ORIGIN/$id")
            profile?.let { put("authProfile", it) }
        }
    }

    private companion object {
        const val OWNER = "dce56be5-d2fb-4dcf-b4f3-a96b265ae9e3"
        const val ORIGIN = "https://mcp.example.test"
        const val HOME_ACCOUNT = "fixture-home-account"
        const val HOME_TOKEN_ENV = "FIXTURE_HOME_TOKEN"
        val TOKENS = mapOf(HOME_TOKEN_ENV to "fixture-home-bearer", "FIXTURE_REGULAR_TOKEN" to "fixture-regular-bearer")
        val HOME = Target("home", "home-profile", TOKENS.getValue(HOME_TOKEN_ENV))
        val TARGETS = listOf(Target("public"), Target("regular", "regular-profile", TOKENS.getValue("FIXTURE_REGULAR_TOKEN")), HOME)
    }
}
