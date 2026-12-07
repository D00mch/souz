package ru.souz.backend.e2e

import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import java.util.UUID
import ru.souz.agent.skills.SkillClassifier
import ru.souz.agent.skills.SkillId
import ru.souz.agent.spi.TaskClassification
import ru.souz.agent.spi.TaskComplexityClassifier
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.restJsonMapper
import ru.souz.mcp.McpToolCatalog
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BackendMcpE2eTest {
    @Test
    fun `MCP tools execute in the real graph after classifier preloading`() = mcpScenario(preload = true)

    @Test
    fun `MCP tools execute in the same run after negative classification and explicit discovery`() = mcpScenario(preload = false)

    private fun mcpScenario(preload: Boolean) {
        val mcp = McpE2eServer(
            listResult = """{"tools":[{"name":"create_event","description":"Create a calendar event","inputSchema":{"type":"object","properties":{"slot_marker":{"anyOf":[{"type":"string"},{"type":"null"}]}},"required":["slot_marker"]}}]}""",
            callResult = """{"content":[{"type":"text","text":"Created"}],"structuredContent":{"outcome":"created"},"isError":false}""",
        )
        val skillId = McpToolCatalog.toolId("calendar", "create_event")
        var firstCall = true
        val llm = E2eLlmApi { request ->
            if (request.functions.isEmpty()) return@E2eLlmApi reply(request, "Speculative text response")
            val system = request.messages.first { it.role == LLMMessageRole.system }.content
            assertTrue(system.contains("serverId: \"calendar\""))
            assertTrue(system.contains("serverId: \"music\""))
            assertFalse(system.contains(URL))
            assertTrue(request.functions.any { it.name == McpToolCatalog.LOAD_TOOL_NAME })
            assertFalse(request.functions.any { it.name == skillId })
            if (firstCall) {
                assertFalse(system.contains("slot_marker"))
                assertEquals(if (preload) 1 else 0, mcp.requests.count { it.method == "tools/list" })
                firstCall = false
            }
            val results = request.messages.filter { it.role == LLMMessageRole.function }
            when {
                !preload && results.none { it.name == McpToolCatalog.LOAD_TOOL_NAME } ->
                    toolCallReply(request, McpToolCatalog.LOAD_TOOL_NAME, mapOf("serverId" to "calendar"))
                results.none { it.name == "GetSkillByName" } ->
                    toolCallReply(request, "GetSkillByName", mapOf("skillId" to skillId))
                results.none { it.name == "RunSkillCommand" } -> {
                    val detail = restJsonMapper.readTree(results.last { it.name == "GetSkillByName" }.content)
                    assertEquals(2, detail.path("skill").path("inputSchema").path("properties").path("slot_marker").path("anyOf").size())
                    toolCallReply(request, "RunSkillCommand", mapOf("skillId" to skillId,
                        "arguments" to mapOf("slot_marker" to "tomorrow at 15:00")))
                }
                else -> {
                    val result = restJsonMapper.readTree(results.last { it.name == "RunSkillCommand" }.content)
                    assertEquals("created", result.path("structuredContent").path("outcome").asText())
                    reply(request, "Meeting created")
                }
            }
        }
        backendE2eTest("e2e_mcp_$preload", llm = llm, providerClients = mcp.providerClients,
            skillClassifier = SkillClassifier { _, descriptions ->
                assertEquals(setOf(SkillId("calendar"), SkillId("music")), descriptions.keys)
                if (preload) setOf(SkillId("calendar")) else emptySet()
            }, complexityClassifier = TaskComplexityClassifier { _, capabilities ->
                assertTrue("tool-server:calendar" in capabilities)
                TaskClassification(complex = true)
            }) {
            val user = UUID.randomUUID().toString()
            assertEquals(HttpStatusCode.OK, client.patch(BackendHttpRoutes.SETTINGS) {
                trusted(user); jsonBody(configuredServers())
            }.status)
            assertEquals("Meeting created", runMcpTurn(user, "Create a meeting tomorrow at 15:00"))
            val requests = mcp.requests
            assertEquals(listOf("initialize", "notifications/initialized", "tools/list", "tools/call", "DELETE"),
                requests.map { it.method })
            val call = requests.single { it.method == "tools/call" }
            assertEquals("create_event", call.params?.path("name")?.asText())
        }
    }

    @Test
    fun `MCP settings persist per user validate replacements and survive backend restart`() =
        backendE2eTest("e2e_mcp_settings") {
            val user = UUID.randomUUID().toString()
            val saved = client.patch(BackendHttpRoutes.SETTINGS) { trusted(user); jsonBody(configuredServers()) }
            assertEquals(HttpStatusCode.OK, saved.status)
            val expected = saved.jsonBody().path("settings").path("mcp")
            assertEquals("Calendar events", expected.path("calendar").path("description").asText())
            assertEquals(0, client.get(BackendHttpRoutes.SETTINGS) { trusted("other-owner") }.jsonBody().path("settings").path("mcp").size())
            val invalid = listOf(
                mapOf("calendar" to mapOf("url" to "http://127.0.0.1:8765/mcp", "description" to "Internal")),
                mapOf("calendar" to mapOf("url" to "http://[::1]/mcp", "description" to "Internal")),
                mapOf("calendar" to mapOf("url" to "http://169.254.169.254/latest/meta-data/", "description" to "Internal")),
                mapOf("calendar" to mapOf("url" to "http://10.0.0.1/admin", "description" to "Internal")),
                mapOf("bad.id" to mapOf("url" to URL, "description" to "Bad ID")),
                mapOf("calendar" to mapOf("url" to "file:///tmp/mcp", "description" to "Calendar")),
                mapOf("calendar" to mapOf("url" to "https://user:secret@example.test/mcp", "description" to "Calendar")),
                mapOf("calendar" to mapOf("url" to "$URL#fragment", "description" to "Calendar")),
                mapOf("calendar" to mapOf("url" to URL, "description" to "")),
                mapOf("calendar" to mapOf("url" to URL, "description" to "x".repeat(241))),
            )
            for (servers in invalid) {
                assertEquals(HttpStatusCode.BadRequest, client.patch(BackendHttpRoutes.SETTINGS) {
                    trusted(user); jsonBody(json.writeValueAsString(mapOf("mcp" to servers)))
                }.status)
            }
            assertEquals(expected, client.get(BackendHttpRoutes.SETTINGS) { trusted(user) }.jsonBody().path("settings").path("mcp"))
            withPeerBackend { peer ->
                assertEquals(expected, peer.json.readTree(peer.client.get(BackendHttpRoutes.SETTINGS) {
                    trusted(user)
                }.bodyAsText()).path("settings").path("mcp"))
            }
            val normalizedUrl = "HTTPS://bücher.example:443/unused/../mcp tools"
            val accepted = client.patch(BackendHttpRoutes.SETTINGS) {
                trusted(user)
                jsonBody(json.writeValueAsString(mapOf("mcp" to mapOf("normalized" to mapOf(
                    "url" to "  $normalizedUrl  ", "description" to "Normalized URL",
                )))))
            }
            assertEquals(HttpStatusCode.OK, accepted.status)
            assertEquals(normalizedUrl, accepted.jsonBody().path("settings").path("mcp").path("normalized").path("url").asText())
            client.patch(BackendHttpRoutes.SETTINGS) { trusted(user); jsonBody("""{"mcp":{}}""") }
            assertEquals(0, client.get(BackendHttpRoutes.SETTINGS) { trusted(user) }.jsonBody().path("settings").path("mcp").size())
        }

    private fun configuredServers(): String = """{"mcp":{"calendar":{"enabled":true,"description":"Calendar events","url":"$URL"},"music":{"enabled":true,"description":"Music playback","url":"https://music.example.test/mcp"}}}"""

    companion object {
        private const val URL = "https://calendar.example.test/mcp"
    }
}
