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
    fun `saved models replace the complex target and explicit request models bypass classification`() = withNamedLlmConfig(
        ROUTING_CONFIG, environment = mapOf("OPENAI_MODEL" to "legacy-user-model"),
    ) { source ->
        val children = CopyOnWriteArrayList<String>()
        val http = HttpClient(MockEngine { request ->
            val body = restJsonMapper.readTree(request.body.toByteArray())
            val model = body["model"].asText()
            val last = body["messages"].last()["content"].asText()
            if (model == "lite-model") assertTrue(body.path("tools").isMissingNode, "Simple provider request must omit tools")
            if (last == "Fail over" && model == "strong-model") return@MockEngine respond("overloaded", HttpStatusCode.ServiceUnavailable)
            if (last == "child task") children += model
            if (model == "user-model" || model == "legacy-user-model") {
                assertTrue(body.path("tools").any(), "The selected complex model must receive tools")
            }
            if (model == "legacy-user-model") assertEquals("Bearer user-openai-key", request.headers[HttpHeaders.Authorization])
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
            val user = UUID.randomUUID().toString()
            client.post(BackendHttpRoutes.ONBOARDING_COMPLETE) { trusted(user); jsonBody("{}") }

            suspend fun turn(
                content: String,
                initialModel: String = "default-chat",
                requestModel: String? = null,
                userId: String = user,
            ): Pair<String, String?> {
                val before = classified.get()
                val chatId = createPublicChat(userId, requestId = content)
                val options = requestModel?.let { ""","options":{"model":"$it"}""" }.orEmpty()
                client.post(BackendHttpRoutes.chatMessages(chatId)) { trusted(userId); jsonBody("""{"content":"$content"$options}""") }
                val answer = eventually("$content answered") {
                    client.get(BackendHttpRoutes.chatMessages(chatId)) { trusted(userId) }.jsonBody()["items"]
                        .last()["content"].asText().takeIf { it.endsWith(" answer") }
                }
                val events = client.get(BackendHttpRoutes.chatEvents(chatId)) { trusted(userId) }.jsonBody()["items"]
                val started = events.single { it["type"].asText() == "execution.started" }["payload"]
                assertEquals(requestModel ?: initialModel, started["model"].asText(), content)
                assertEquals(LlmProvider.OPENAI.name, started["provider"].asText(), content)
                assertEquals(if (requestModel == null) 1 else 0, classified.get() - before, content)
                val execution = backend.executionRepository.listByChat(userId, UUID.fromString(chatId)).single()
                assertEquals(LlmProvider.OPENAI, execution.provider)
                return answer to execution.model
            }

            suspend fun saveModel(model: String, userId: String = user) {
                val response = client.patch(BackendHttpRoutes.SETTINGS) { trusted(userId); jsonBody("""{"defaultModel":"$model"}""") }
                assertEquals(HttpStatusCode.OK, response.status)
            }

            suspend fun routedTurns(
                label: String, complexRoute: Pair<String, String>, initialModel: String = "default-chat", userId: String = user,
            ) {
                verdict = { false }
                assertEquals("lite-model answer" to "route-lite", turn("$label simple", initialModel, userId = userId))
                verdict = { true }
                assertEquals(complexRoute, turn("$label complex", initialModel, userId = userId))
            }

            val serverComplex = "strong-model answer" to "route-strong"
            routedTurns("Delegate", serverComplex)
            verdict = { error("Jev unavailable") }
            assertEquals("default-model answer" to "default-chat", turn("Anything"))
            assertEquals(listOf("strong-model"), children)
            assertEquals("default-model answer" to "default-chat", turn("Explicit", requestModel = "default-chat"))

            saveModel("route-user")
            val savedComplex = "user-model answer" to "route-user"
            routedTurns("Saved", savedComplex, "route-user")
            verdict = { error("Jev unavailable") }
            assertEquals(savedComplex, turn("Saved fallback", "route-user"))
            assertEquals("default-model answer" to "default-chat", turn("Explicit over saved", "route-user", "default-chat"))

            saveModel("default-chat")
            routedTurns("Reset", serverComplex)

            val keyOwner = UUID.randomUUID().toString()
            val key = client.put(BackendHttpRoutes.providerKey("openai")) { trusted(keyOwner); jsonBody("""{"apiKey":"user-openai-key"}""") }
            assertEquals(HttpStatusCode.OK, key.status)
            client.post(BackendHttpRoutes.ONBOARDING_COMPLETE) { trusted(keyOwner); jsonBody("{}") }
            val custom = LLMModel.OpenAICompatibleCustom.alias
            routedTurns("Inherited", serverComplex, custom, keyOwner)
            saveModel(custom, keyOwner)
            val customComplex = "legacy-user-model answer" to custom
            routedTurns("Legacy", customComplex, custom, keyOwner)
            verdict = { error("Jev unavailable") }
            assertEquals(customComplex, turn("Legacy classifier failure", custom, userId = keyOwner))

            // A provider failure keeps the selected route in the execution record.
            verdict = { true }
            assertEquals("default-model answer" to "route-strong", turn("Fail over"))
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
