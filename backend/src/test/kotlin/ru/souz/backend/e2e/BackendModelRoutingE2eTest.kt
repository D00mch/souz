package ru.souz.backend.e2e

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import io.ktor.websocket.Frame
import kotlin.test.assertTrue
import ru.souz.backend.agent.runtime.WaitingPhrases
import ru.souz.backend.config.BackendFeatureFlags
import kotlin.test.Test
import kotlin.test.assertEquals
import ru.souz.agent.spi.TaskClassification
import ru.souz.agent.spi.TaskComplexityClassifier
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.llm.withNamedLlmConfig
import ru.souz.llms.LLMModel
import ru.souz.llms.LlmProvider
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.http.providerHttpClientDefaults
import ru.souz.llms.restJsonMapper

class BackendModelRoutingE2eTest {
    @Test
    fun `saved models replace the complex target and explicit models bypass routing`() = withNamedLlmConfig(
        ROUTING_CONFIG, environment = mapOf("OPENAI_MODEL" to "legacy-user-model"),
    ) { source ->
        val children = CopyOnWriteArrayList<String>()
        val http = HttpClient(MockEngine { request ->
            val body = restJsonMapper.readTree(request.body.toByteArray())
            val model = body["model"].asText()
            val last = body["messages"].last()["content"].asText()
            if (model == "lite-model") assertTrue(body.path("tools").isMissingNode, "Simple provider request must omit tools")
            if (model == "user-model" || model == "legacy-user-model") assertTrue(body.path("tools").any())
            if (last == "Fail over" && model == "strong-model") return@MockEngine respond("overloaded", HttpStatusCode.ServiceUnavailable)
            if (last == "child task") children += model
            // A parent asked to delegate spawns a child without choosing its model.
            val delegate = last.startsWith("Delegate") && body.path("tools").any { it["function"]["name"].asText() == "SpawnSubagent" }
            val subagentId = runCatching { restJsonMapper.readTree(last)?.get("subagentId")?.asText() }.getOrNull()
            val waitForChild = subagentId != null && !last.contains("\"status\"")
            val message = if (delegate) {
                """{"role":"assistant","tool_calls":[{"index":0,"id":"spawn","type":"function",""" +
                    """"function":{"name":"SpawnSubagent","arguments":"{\"task\":\"child task\"}"}}]}"""
            } else if (waitForChild) {
                restJsonMapper.writeValueAsString(mapOf("role" to "assistant", "tool_calls" to listOf(mapOf(
                    "index" to 0, "id" to "wait", "type" to "function", "function" to mapOf("name" to "WaitSubagent",
                        "arguments" to restJsonMapper.writeValueAsString(mapOf("subagentId" to subagentId, "timeoutMs" to 30000))),
                ))))
            } else {
                """{"role":"assistant","content":"$model answer"}"""
            }
            respond(
                """{"choices":[{"index":0,"message":$message,"finish_reason":"${if (delegate || waitForChild) "tool_calls" else "stop"}"}],"created":1}""",
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }) { providerHttpClientDefaults() }
        val classified = AtomicInteger()
        var verdict: () -> Boolean = { false }
        backendE2eTest(
            "e2e_model_routing", settingsSource = source, mockProvider = false,
            providerClients = ProviderHttpClients(standard = http, openAi = http, mcp = http),
            complexityClassifier = TaskComplexityClassifier { _, _ -> classified.incrementAndGet(); TaskClassification(verdict()) },
        ) {
            val userId = UUID.randomUUID().toString()
            client.post(BackendHttpRoutes.ONBOARDING_COMPLETE) { trusted(userId); jsonBody("{}") }

            suspend fun turn(
                content: String, initial: String = "default-chat", explicit: String? = null, user: String = userId,
            ): Pair<String, String?> {
                val before = classified.get()
                val chatId = createPublicChat(user, requestId = content)
                val options = explicit?.let { ""","options":{"model":"$it"}""" }.orEmpty()
                client.post(BackendHttpRoutes.chatMessages(chatId)) { trusted(user); jsonBody("""{"content":"$content"$options}""") }
                val answer = eventually("$content answered") {
                    client.get(BackendHttpRoutes.chatMessages(chatId)) { trusted(user) }.jsonBody()["items"]
                        .last()["content"].asText().takeIf { it.endsWith(" answer") }
                }
                val events = client.get(BackendHttpRoutes.chatEvents(chatId)) { trusted(user) }.jsonBody()["items"]
                val started = events.single { it["type"].asText() == "execution.started" }["payload"]
                assertEquals(explicit ?: initial, started["model"].asText(), content)
                assertEquals(LlmProvider.OPENAI.name, started["provider"].asText(), content)
                assertEquals(if (explicit == null) 1 else 0, classified.get() - before, content)
                val execution = backend.executionRepository.listByChat(user, UUID.fromString(chatId)).single()
                assertEquals(LlmProvider.OPENAI, execution.provider, content)
                return answer to execution.model
            }

            suspend fun selectAndCheckRoutes(model: String, complex: Pair<String, String>, user: String = userId) {
                assertEquals(HttpStatusCode.OK, client.patch(BackendHttpRoutes.SETTINGS) {
                    trusted(user); jsonBody("""{"defaultModel":"$model"}""")
                }.status)
                verdict = { false }
                assertEquals("lite-model answer" to "route-lite", turn("$model simple", model, user = user))
                verdict = { true }
                assertEquals(complex, turn("$model complex", model, user = user))
            }

            assertEquals("lite-model answer" to "route-lite", turn("Delegate a simple task"))
            verdict = { true }
            assertEquals("strong-model answer" to "route-strong", turn("Delegate a complex task"))
            // The first configured model is the only accessible entry of the default-model order.
            assertEquals("default-model answer" to "route-strong", turn("Fail over"))
            verdict = { error("Jev unavailable") }
            assertEquals("default-model answer" to "default-chat", turn("Anything"))
            assertEquals(listOf("strong-model"), children)

            assertEquals("default-model answer" to "default-chat", turn("Explicit", explicit = "default-chat"))
            selectAndCheckRoutes("route-user", "user-model answer" to "route-user")
            verdict = { error("Jev unavailable") }
            assertEquals("user-model answer" to "route-user", turn("Saved fallback", "route-user"))
            assertEquals("default-model answer" to "default-chat", turn("Explicit over saved", explicit = "default-chat"))
            selectAndCheckRoutes("default-chat", "strong-model answer" to "route-strong")

            val keyOwner = UUID.randomUUID().toString()
            assertEquals(HttpStatusCode.OK, client.put(BackendHttpRoutes.providerKey("openai")) {
                trusted(keyOwner); jsonBody("""{"apiKey":"user-openai-key"}""")
            }.status)
            client.post(BackendHttpRoutes.ONBOARDING_COMPLETE) { trusted(keyOwner); jsonBody("{}") }
            val custom = LLMModel.OpenAICompatibleCustom.alias
            assertEquals("strong-model answer" to "route-strong", turn("Inherited complex", custom, user = keyOwner))
            selectAndCheckRoutes(custom, "legacy-user-model answer" to custom, keyOwner)
            verdict = { error("Jev unavailable") }
            assertEquals("legacy-user-model answer" to custom, turn("Legacy fallback", custom, user = keyOwner))
        }
    }

    @Test
    fun `initial wait uses the classified category and is live only and independent of narration`() = withNamedLlmConfig("""{
        "routing":{"simple":{"model":"${E2E_MODEL.alias}"},"complex":{"model":"${E2E_MODEL.alias}"}}
    }""") { source ->
        var decision: Boolean? = null
        val phrases = WaitingPhrases.load()
        backendE2eTest("e2e_initial_wait", settingsSource = source, featureFlags = BackendFeatureFlags(wsEvents = true),
            complexityClassifier = TaskComplexityClassifier { _, _ ->
                TaskClassification(decision ?: error("Jev unavailable"), waitCategory = "travel_planning")
            }) {
            val user = UUID.randomUUID().toString()
            val decisions = listOf(false to true, true to true, null to true, true to false)
            for ((index, scenario) in decisions.withIndex()) {
                val (next, enabled) = scenario
                decision = next
                client.patch(BackendHttpRoutes.SETTINGS) {
                    trusted(user); jsonBody("""{"intermediateMessages":$enabled}""")
                }
                val prompt = "turn-$index"
                val chat = createPublicChat(user, requestId = prompt)
                llm.pausePromptUntilReleased(prompt)
                try {
                    withPublicSocket(chat) { socket ->
                        val frame = messageFrame(chat, user, prompt, text = prompt).replace("\"model\": \"${E2E_MODEL.alias}\",", "")
                        socket.send(Frame.Text(frame))
                        assertEquals("accepted", readJson(socket, includeProgress = true)["status"].asText())
                        assertEquals("thread.status", readJson(socket, includeProgress = true)["type"].asText())
                        if (next != false && enabled) {
                            val wait = readJson(socket, includeProgress = true)
                            assertEquals("assistant.message", wait["type"].asText())
                            assertTrue(wait["seq"].isNull)
                            val pool = if (next == true) phrases.categories.getValue("travel_planning").phrases else phrases.generic
                            assertTrue(wait["payload"]["content"].asText() in pool)
                        }
                        llm.awaitPrompt(prompt)
                        socket.send(Frame.Text(frame))
                        assertEquals("accepted", readJson(socket, includeProgress = true)["status"].asText())
                        assertEquals("thread.status", readJson(socket, includeProgress = true)["type"].asText())
                        llm.releasePrompt(prompt)
                        assertEquals("thread.completed", readJson(socket, includeProgress = true)["type"].asText())
                    }
                    withPublicSocket(chat) { replay ->
                        assertEquals("thread.completed", readJson(replay, includeProgress = true)["type"].asText())
                    }
                    val messages = client.get(BackendHttpRoutes.chatMessages(chat)) { trusted(user) }.jsonBody()["items"]
                    assertEquals(listOf(prompt, "assistant reply to $prompt"), messages.map { it["content"].asText() })
                } finally {
                    llm.releasePrompt(prompt)
                }
            }
        }
    }

    private companion object {
        val ROUTING_CONFIG = """{
          "openaiConnections": {"router": {"baseUrl":"https://router.test/v1", "apiKeyEnv":"ROUTER_KEY"}},
          "models": {
            "default-chat": {"connection":"router", "modelId":"default-model"},
            "route-lite": {"connection":"router", "modelId":"lite-model"},
            "route-strong": {"connection":"router", "modelId":"strong-model"},
            "route-user": {"connection":"router", "modelId":"user-model"}
          },
          "routing": {"simple": {"model":"route-lite"}, "complex": {"model":"route-strong"}}
        }"""
    }
}
