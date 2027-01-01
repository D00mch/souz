package ru.souz.backend.e2e

import com.fasterxml.jackson.databind.JsonNode
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.websocket.Frame
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import ru.souz.backend.common.BackendLlmSupport
import ru.souz.backend.config.BackendConfigSource
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.llm.NAMED_LLM_CONFIG
import ru.souz.backend.llm.withNamedLlmConfig
import ru.souz.backend.storage.postgres.newPostgresSchema
import ru.souz.llms.LLMModel
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.http.providerHttpClientDefaults
import ru.souz.llms.restJsonMapper

class BackendCompositionE2eTest {
    @Test
    fun `named-only deployment supports first message overrides and persisted selections`() = withNamedLlmConfig(
        NAMED_LLM_CONFIG.replace("\"models\": {", """
          "cascades":{"mixed":["swift","tv-agent"],"native":["swift","CodexGpt61Sol"]},
          "models":{"swift":{"provider":"codex","modelId":"fast"},
        """),
    ) { source ->
        val http = HttpClient(MockEngine { request ->
            val body = restJsonMapper.readTree(request.body.toByteArray())
            assertEquals("shared-model", body["model"].asText())
            val stream = body["stream"].asBoolean()
            val reply = """{"choices":[{"index":0,"message":{"role":"assistant","content":"named answer"},"delta":{"role":"assistant","content":"named answer"},"finish_reason":"stop"}],"created":1,"usage":{"prompt_tokens":3,"completion_tokens":2,"total_tokens":5}}"""
            respond(
                if (stream) "data: $reply\n\ndata: [DONE]\n\n" else reply,
                headers = headersOf(HttpHeaders.ContentType, if (stream) "text/event-stream" else "application/json"),
            )
        }) { providerHttpClientDefaults() }
        backendE2eTest(
            "e2e_named_models", settingsSource = source, mockProvider = false,
            featureFlags = BackendFeatureFlags(wsEvents = true, streamingMessages = true),
            providerClients = ProviderHttpClients(standard = http, openAi = http, mcp = http),
        ) {
            val userId = UUID.randomUUID().toString()
            assertEquals("test-chat", client.get(BackendHttpRoutes.HEALTH).jsonBody()["model"].asText())
            val state = client.get(BackendHttpRoutes.ONBOARDING_STATE) { trusted(userId) }.jsonBody()
            assertEquals("test-chat", state["recommendedDefaultModel"].asText())
            assertTrue(state["hasUsableModelAccess"].asBoolean())
            assertFalse(state["availableUserManagedProviders"].flatMap { it["models"] }.any { it.asText() == "test-chat" })
            assertEquals(HttpStatusCode.OK, client.post(BackendHttpRoutes.ONBOARDING_COMPLETE) {
                trusted(userId); jsonBody("{}")
            }.status)
            val bootstrap = client.get(BackendHttpRoutes.BOOTSTRAP) { trusted(userId) }.jsonBody()
            val serverModels = bootstrap["capabilities"]["models"].filter { it["serverManagedKey"].asBoolean() }
            assertEquals(listOf("test-chat", "tv-agent", "mixed"), serverModels.map { it["model"].asText() })
            assertEquals("codex", serverModels.last()["provider"].asText())
            val chatId = createPublicChat(userId)
            val first = client.post(BackendHttpRoutes.chatMessages(chatId)) {
                trusted(userId); jsonBody("""{"content":"First message"}""")
            }
            assertEquals(HttpStatusCode.OK, first.status)
            assertEquals("test-chat", first.jsonBody()["execution"]["model"].asText())
            eventually("first named answer") {
                client.get(BackendHttpRoutes.chatMessages(chatId)) { trusted(userId) }.jsonBody()["items"]
                    .takeIf { it.last()["content"].asText() == "named answer" }
            }
            val socketChat = createPublicChat(userId, requestId = "ws-override")
            withPublicSocket(socketChat) { socket ->
                socket.send(Frame.Text(messageFrame(socketChat, userId, "named-ws").replace(E2E_MODEL.alias, "mixed")))
                val ack = readJson(socket)
                assertEquals("accepted", ack["status"].asText())
                assertEquals("thread.status", readJson(socket)["type"].asText())
                assertEquals("thread.completed", readJson(socket)["type"].asText())
                val execution = client.get(BackendHttpRoutes.execution(socketChat, ack["thread"]["id"].asText())) {
                    trusted(userId)
                }
                assertEquals(HttpStatusCode.OK, execution.status)
                val result = execution.jsonBody()
                assertEquals("completed", result["status"].asText())
                assertEquals("mixed", result["model"].asText())
                assertTrue(result["usage"]["totalTokens"].asInt() > 0)
            }
            for ((model, status) in listOf("missing-model" to HttpStatusCode.BadRequest, "swift" to HttpStatusCode.BadRequest, "mixed" to HttpStatusCode.OK)) {
                assertEquals(status, client.patch(BackendHttpRoutes.SETTINGS) {
                    trusted(userId); jsonBody("""{"defaultModel":"$model"}""")
                }.status)
            }
            val overrideChat = createPublicChat(userId, requestId = "http-override")
            assertEquals("test-chat", client.post(BackendHttpRoutes.chatMessages(overrideChat)) {
                trusted(userId); jsonBody("""{"content":"Override", "options":{"model":"test-chat"}}""")
            }.jsonBody()["execution"]["model"].asText())
            eventually("HTTP model override completed") {
                client.get(BackendHttpRoutes.chatMessages(overrideChat)) { trusted(userId) }.jsonBody()["items"]
                    .takeIf { it.last()["content"].asText() == "named answer" }
            }
            withPeerBackend { peer ->
                val persisted = peer.json.readTree(peer.client.get(BackendHttpRoutes.ONBOARDING_STATE) { trusted(userId) }.bodyAsText())
                assertTrue(persisted["completed"].asBoolean())
                assertFalse(persisted["required"].asBoolean())
                assertEquals("mixed", persisted["currentSettings"]["defaultModel"].asText())
                assertEquals("test-chat", peer.backend.executionRepository.listByChat(userId, UUID.fromString(chatId)).single().model)
                assertEquals("test-chat", peer.client.get(BackendHttpRoutes.HEALTH).jsonBody()["model"].asText())
            }
        }
    }

    @Test
    fun `production graph exposes health docs feature inventory and enforces trusted proxy`() =
        backendE2eTest("e2e_composition") {
            val root = client.get(BackendHttpRoutes.ROOT)
            val health = client.get(BackendHttpRoutes.HEALTH)
            val ready = client.get(BackendHttpRoutes.READY)
            val openApi = client.get(BackendHttpRoutes.OPENAPI_DOCUMENT)
            val unauthorized = client.get(BackendHttpRoutes.SETTINGS)
            val trusted = client.get(BackendHttpRoutes.SETTINGS) {
                trusted("proxy-user")
            }

            assertEquals(HttpStatusCode.OK, root.status)
            assertEquals(HttpStatusCode.OK, health.status)
            assertTrue(
                health.jsonBody()["model"].asText() in BackendLlmSupport.chatModels.map { it.alias }
            )
            assertEquals(HttpStatusCode.OK, ready.status)
            assertEquals(HttpStatusCode.OK, openApi.status)
            assertTrue(openApi.jsonBody()["paths"].has(BackendHttpRoutes.SETTINGS))
            assertEquals(HttpStatusCode.Unauthorized, unauthorized.status)
            assertEquals("untrusted_proxy", unauthorized.jsonBody()["error"]["code"].asText())
            assertEquals(HttpStatusCode.OK, trusted.status)

            val held = List(backend.dataSource.maximumPoolSize) { backend.dataSource.connection }
            val notReady = client.get(BackendHttpRoutes.READY)
            val healthWithoutDatabase = client.get(BackendHttpRoutes.HEALTH)
            held.forEach { it.close() }
            assertEquals(HttpStatusCode.ServiceUnavailable, notReady.status)
            assertEquals(HttpStatusCode.OK, healthWithoutDatabase.status)
        }

    @Test
    fun `settings and provider keys go through production services and encrypted Postgres`() =
        backendE2eTest("e2e_settings_keys") {
            val defaults = client.get(BackendHttpRoutes.SETTINGS) {
                trusted("settings-user")
            }.jsonBody()["settings"]
            assertFalse(defaults["narrateSteps"].asBoolean())
            assertTrue(defaults["intermediateMessages"].asBoolean())
            val patch = client.patch(BackendHttpRoutes.SETTINGS) {
                trusted("settings-user")
                jsonBody(
                    """
                    {
                      "defaultModel": "${E2E_MODEL.alias}",
                      "narrateSteps": true,
                      "intermediateMessages": false,
                      "locale": "iw-IL",
                      "timeZone": "Europe/Amsterdam",
                      "streamingMessages": true,
                      "enabledTools": []
                    }
                    """.trimIndent()
                )
            }
            val putKey = client.put(BackendHttpRoutes.providerKey("qwen")) {
                trusted("settings-user")
                jsonBody("""{"apiKey":"secret-qwen-key"}""")
            }
            val listed = client.get(BackendHttpRoutes.PROVIDER_KEYS) {
                trusted("settings-user")
            }

            assertEquals(HttpStatusCode.OK, patch.status)
            val settings = patch.jsonBody()["settings"]
            assertEquals(0, settings["enabledTools"].size())
            assertEquals(E2E_MODEL.alias, settings["defaultModel"].asText())
            assertEquals("he-IL", settings["locale"].asText())
            assertTrue(settings["narrateSteps"].asBoolean())
            assertFalse(settings["intermediateMessages"].asBoolean())
            val preserved = client.patch(BackendHttpRoutes.SETTINGS) {
                trusted("settings-user"); jsonBody("""{"temperature":0.4}""")
            }.jsonBody()["settings"]
            assertTrue(preserved["narrateSteps"].asBoolean())
            assertFalse(preserved["intermediateMessages"].asBoolean())
            assertTrue(client.get(BackendHttpRoutes.SETTINGS) {
                trusted("other-settings-user")
            }.jsonBody()["settings"]["intermediateMessages"].asBoolean())
            client.patch(BackendHttpRoutes.SETTINGS) {
                trusted("settings-user"); jsonBody("""{"narrateSteps":false,"intermediateMessages":true}""")
            }
            val reverted = client.get(BackendHttpRoutes.SETTINGS) {
                trusted("settings-user")
            }.jsonBody()["settings"]
            assertFalse(reverted["narrateSteps"].asBoolean())
            assertTrue(reverted["intermediateMessages"].asBoolean())
            assertEquals("Europe/Amsterdam", settings["timeZone"].asText())
            assertEquals(HttpStatusCode.OK, putKey.status)
            assertEquals("qwen", putKey.jsonBody()["providerKey"]["provider"].asText())
            assertEquals(HttpStatusCode.OK, listed.status)
            assertEquals(1, listed.jsonBody()["items"].size())
            assertFalse(listed.bodyAsText().contains("secret-qwen-key"))
            assertFalse(
                sql { connection ->
                    connection.prepareStatement(
                        "select encode(encrypted_api_key, 'escape') from user_provider_keys where user_id = ?"
                    ).use { statement ->
                        statement.setString(1, "settings-user")
                        statement.executeQuery().use { rows ->
                            rows.next()
                            rows.getString(1).contains("secret-qwen-key")
                        }
                    }
                }
            )
        }

    @Test
    fun `stored provider keys decide the default model on each request`() =
        backendE2eTest(
            "e2e_key_model",
            mockProvider = false,
            settingsSource = object : BackendConfigSource {
                override fun env(key: String): String? = null
                override fun property(key: String): String? = null
            },
        ) {
            val userId = "key-model-user"
            val qwen = """{"defaultModel":"${LLMModel.QwenMax.alias}"}"""
            val withoutKey = client.patch(BackendHttpRoutes.SETTINGS) {
                trusted(userId)
                jsonBody(qwen)
            }
            client.put(BackendHttpRoutes.providerKey("qwen")) {
                trusted(userId)
                jsonBody("""{"apiKey":"user-qwen-key"}""")
            }
            val withKey = client.patch(BackendHttpRoutes.SETTINGS) {
                trusted(userId)
                jsonBody(qwen)
            }
            client.delete(BackendHttpRoutes.providerKey("qwen")) {
                trusted(userId)
            }
            val afterDelete = client.get(BackendHttpRoutes.SETTINGS) {
                trusted(userId)
            }

            assertEquals(HttpStatusCode.BadRequest, withoutKey.status)
            assertEquals(HttpStatusCode.OK, withKey.status)
            assertEquals(LLMModel.QwenMax.alias, withKey.jsonBody()["settings"]["defaultModel"].asText())
            assertEquals(E2E_MODEL.alias, afterDelete.jsonBody()["settings"]["defaultModel"].asText())
        }

    @Test
    fun `public and proxy chat state survives application restart on the same schema`() {
        val schema = newPostgresSchema("e2e_restart")
        val userId = UUID.randomUUID().toString()
        lateinit var chatId: String
        lateinit var explicitTools: Set<String>

        backendE2eTest(schemaPrefix = "e2e_restart_first", schema = schema) {
            val created = client.post(BackendHttpRoutes.CHATS) {
                jsonBody("""{"userId":"$userId","requestId":"create-1","clientType":"backend","title":" Restart "}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            chatId = created.jsonBody()["chat"]["id"].asText()

            val sent = client.post(BackendHttpRoutes.chatMessages(chatId)) {
                trusted(userId)
                jsonBody(
                    """
                    {
                      "content": "remember me",
                      "clientMessageId": "msg-1",
                      "options": {"model": "${E2E_MODEL.alias}"}
                    }
                    """.trimIndent()
                )
            }
            assertEquals(HttpStatusCode.OK, sent.status)
            val persistedMessages = eventually("completed execution") {
                client.get(BackendHttpRoutes.chatMessages(chatId)) {
                    trusted(userId)
                }.jsonBody()["items"].takeIf { it.size() == 2 }
            }
            assertEquals(2, persistedMessages.size())
            val allTools = client.get(BackendHttpRoutes.SETTINGS) { trusted("all-tools-user") }.jsonBody()["settings"]["enabledTools"]
            explicitTools = allTools.map { it.asText() }.toSet()
            client.patch(BackendHttpRoutes.SETTINGS) { trusted("all-tools-user"); jsonBody("""{"enabledTools":$allTools}""") }
        }

        // Default settings discover new tools; a submitted allowlist stays explicit even if it contained every tool.
        backendE2eTest(schemaPrefix = "e2e_restart_second", schema = schema, skillOAuth = true) {
            val advertised = client.get(BackendHttpRoutes.BOOTSTRAP) { trusted(userId) }
                .jsonBody()["capabilities"]["tools"].map { it["name"].asText() }
            assertTrue(advertised.containsAll(listOf("ConnectOAuthProvider", "SafeApiCall")))
            for (user in listOf(userId, "all-tools-user")) {
                val enabled = client.get(BackendHttpRoutes.SETTINGS) { trusted(user) }.jsonBody()["settings"]["enabledTools"]
                assertEquals(if (user == userId) advertised.toSet() else explicitTools, enabled.map { it.asText() }.toSet(), user)
            }
            val list = client.get(BackendHttpRoutes.CHATS) {
                trusted(userId)
            }
            val persistedMessages = client.get(BackendHttpRoutes.chatMessages(chatId)) {
                trusted(userId)
            }

            assertEquals(HttpStatusCode.OK, list.status)
            assertEquals(chatId, list.jsonBody()["items"].single()["id"].asText())
            assertEquals(
                listOf("remember me", "assistant reply to remember me"),
                persistedMessages.jsonBody()["items"].map { it["content"].asText() },
            )

            val continued = client.post(BackendHttpRoutes.chatMessages(chatId)) {
                trusted(userId)
                jsonBody(
                    """{"content":"continue after restart","clientMessageId":"msg-2","options":{"model":"${E2E_MODEL.alias}"}}"""
                )
            }
            assertEquals(HttpStatusCode.OK, continued.status)
            val messages = eventually("continued execution after restart", timeout = 10.seconds) {
                client.get(BackendHttpRoutes.chatMessages(chatId)) {
                    trusted(userId)
                }.jsonBody()["items"].takeIf { it.size() == 4 }
            }
            assertEquals(listOf(1L, 2L, 3L, 4L), messages.map { it["seq"].asLong() })
            assertEquals("assistant", messages.last()["role"].asText())
        }
    }

    @Test
    fun `settings affect the next real-kernel turn`() =
        backendE2eTest("e2e_settings_turn") {
            val userId = UUID.randomUUID().toString()
            val created = client.post(BackendHttpRoutes.CHATS) {
                jsonBody("""{"userId":"$userId","requestId":"create-1","clientType":"backend"}""")
            }
            val chatId = created.jsonBody()["chat"]["id"].asText()
            val patched = client.patch(BackendHttpRoutes.SETTINGS) {
                trusted(userId)
                jsonBody("""{"defaultModel":"${LLMModel.AnthropicHaiku45.alias}"}""")
            }

            assertEquals(HttpStatusCode.BadRequest, patched.status)

            client.patch(BackendHttpRoutes.SETTINGS) {
                trusted(userId)
                jsonBody("""{"defaultModel":"${E2E_MODEL.alias}","temperature":0.2}""")
            }
            val sent = client.post(BackendHttpRoutes.chatMessages(chatId)) {
                trusted(userId)
                jsonBody("""{"content":"use current settings"}""")
            }

            assertEquals(HttpStatusCode.OK, sent.status)
            eventually("captured LLM request") { llm.requests.singleOrNull() }
            assertEquals(E2E_MODEL.alias, llm.requests.single().model)
            assertEquals(0.2f, llm.requests.single().temperature)
        }

    @Test
    fun `bootstrap and onboarding expose effective capabilities and persist completion`() =
        backendE2eTest("e2e_onboarding") {
            val userId = "onboarding-user"
            val bootstrap = client.get(BackendHttpRoutes.BOOTSTRAP) {
                trusted(userId)
            }
            val initial = client.get(BackendHttpRoutes.ONBOARDING_STATE) {
                trusted(userId)
            }

            assertEquals(HttpStatusCode.OK, bootstrap.status)
            assertEquals(userId, bootstrap.jsonBody()["user"]["id"].asText())
            val toolNames = bootstrap.jsonBody()["capabilities"]["tools"].map { it["name"].asText() }.toSet()
            assertTrue(toolNames.containsAll(setOf("ViewImage", "GenerateImage")))
            assertTrue((toolNames intersect setOf("InternetSearch", "InternetResearch", "WebPageText", "WebImageSearch")).isEmpty())
            val models = bootstrap.jsonBody()["capabilities"]["models"]
            assertTrue(models.any { model ->
                model["model"].asText() == E2E_MODEL.alias && model["serverManagedKey"].asBoolean()
            })
            assertFalse(models.any { it["provider"].asText() == "giga" })
            assertTrue(initial.jsonBody()["required"].asBoolean())
            assertFalse(initial.jsonBody()["completed"].asBoolean())
            assertEquals("preferences", initial.jsonBody()["currentStep"].asText())
            assertTrue(initial.jsonBody()["hasUsableModelAccess"].asBoolean())

            val complete = client.post(BackendHttpRoutes.ONBOARDING_COMPLETE) {
                trusted(userId)
                jsonBody(
                    """
                    {
                      "defaultModel": "${E2E_MODEL.alias}",
                      "locale": "iw-IL",
                      "timeZone": "Europe/Amsterdam",
                      "enabledTools": [],
                      "streamingMessages": true,
                      "narrateSteps": true,
                      "interfaceLanguage": "en",
                      "requestTimeoutMillis": 45000,
                      "useFewShotExamples": false
                    }
                    """.trimIndent()
                )
            }
            val completed = client.get(BackendHttpRoutes.ONBOARDING_STATE) {
                trusted(userId)
            }.jsonBody()

            assertEquals(HttpStatusCode.OK, complete.status)
            assertTrue(complete.jsonBody()["completed"].asBoolean())
            assertFalse(completed["required"].asBoolean())
            assertTrue(completed["completed"].asBoolean())
            assertEquals("done", completed["currentStep"].asText())
            assertEquals("he-IL", completed["currentSettings"]["locale"].asText())
            assertEquals("Europe/Amsterdam", completed["currentSettings"]["timeZone"].asText())
            assertEquals("en", completed["currentSettings"]["interfaceLanguage"].asText())
            assertTrue(completed["currentSettings"]["narrateSteps"].asBoolean())
            assertEquals(45_000L, completed["currentSettings"]["requestTimeoutMillis"].asLong())
            assertFalse(completed["currentSettings"]["useFewShotExamples"].asBoolean())
        }

    @Test
    fun `bootstrap advertises the same providers in both languages before keys are added`() {
        var firstCatalog: JsonNode? = null
        for (language in listOf("ru", "en")) {
            val source = object : BackendConfigSource {
                override fun env(key: String): String? = when (key) {
                    "APP_LANGUAGE" -> language
                    "CODEX_ACCESS_TOKEN" -> "incomplete-codex-credentials"
                    "OPENAI_MODEL" -> "unkeyed-custom-model"
                    else -> null
                }

                override fun property(key: String): String? = null
            }
            backendE2eTest("e2e_catalog_$language", settingsSource = source, mockProvider = false) {
                val userId = "catalog-user"
                val bootstrap = client.get(BackendHttpRoutes.BOOTSTRAP) { trusted(userId) }.jsonBody()
                val models = bootstrap["capabilities"]["models"]
                firstCatalog?.let { assertEquals(it, models) }
                firstCatalog = models
                val providers = setOf("openai", "anthropic", "ai_tunnel", "qwen")
                assertEquals(providers, models.map { it["provider"].asText() }.toSet())
                assertTrue(models.any { it["model"].asText() == LLMModel.OpenAICompatibleCustom.alias })
                assertTrue(models.none { it["serverManagedKey"].asBoolean() || it["userManagedKey"].asBoolean() })
                assertEquals(language, bootstrap["settings"]["interfaceLanguage"].asText())
                assertEquals(LLMModel.QwenMax.alias, bootstrap["settings"]["defaultModel"].asText())

                val state = client.get(BackendHttpRoutes.ONBOARDING_STATE) { trusted(userId) }.jsonBody()
                assertEquals("provider", state["currentStep"].asText())
                assertEquals(providers, state["availableUserManagedProviders"].map { it["provider"].asText() }.toSet())
                assertEquals(HttpStatusCode.BadRequest, client.post(BackendHttpRoutes.ONBOARDING_COMPLETE) {
                    trusted(userId)
                    jsonBody("""{"defaultModel":"${LLMModel.OpenAIGpt5Mini.alias}"}""")
                }.status)
            }
        }
    }

    @Test
    fun `onboarding validation rejects malformed preferences without partial completion`() =
        backendE2eTest("e2e_onboarding_validation") {
            val invalidBodies = listOf(
                "unknown model" to """{"defaultModel":"unknown-model"}""",
                "Giga model" to """{"defaultModel":"GigaChat-Max"}""",
                "unsafe tool" to """{"enabledTools":["OpenBrowser"]}""",
                "locale" to """{"locale":"not-a-locale"}""",
                "time zone" to """{"timeZone":"Mars/Phobos"}""",
                "request timeout" to """{"requestTimeoutMillis":999}""",
            )

            invalidBodies.forEachIndexed { index, (description, body) ->
                val userId = "invalid-onboarding-$index"
                val before = client.get(BackendHttpRoutes.ONBOARDING_STATE) {
                    trusted(userId)
                }.jsonBody()["currentSettings"]
                val response = client.post(BackendHttpRoutes.ONBOARDING_COMPLETE) {
                    trusted(userId)
                    jsonBody(body)
                }
                val after = client.get(BackendHttpRoutes.ONBOARDING_STATE) {
                    trusted(userId)
                }.jsonBody()

                assertEquals(HttpStatusCode.BadRequest, response.status, description)
                assertEquals("invalid_request", response.jsonBody()["error"]["code"].asText(), description)
                assertFalse(after["completed"].asBoolean(), description)
                val afterSettings = after["currentSettings"]
                assertEquals(
                    before.properties().asSequence()
                        .filter { it.key != "enabledTools" }
                        .associate { it.key to it.value },
                    afterSettings.properties().asSequence()
                        .filter { it.key != "enabledTools" }
                        .associate { it.key to it.value },
                    description,
                )
                assertEquals(
                    before["enabledTools"].map { it.asText() }.toSet(),
                    afterSettings["enabledTools"].map { it.asText() }.toSet(),
                    description,
                )
            }
        }

    @Test
    fun `OpenAPI inventory and proxy security are exact`() {
        val expected = linkedMapOf(
            "/" to setOf("get"),
            "/health" to setOf("get"),
            "/ready" to setOf("get"),
            "/metrics" to setOf("get"),
            "/hooks/{hookId}" to setOf("post"),
            "/admin/v1/plugins" to setOf("get"),
            "/admin/v1/plugins/install" to setOf("post"),
            "/admin/v1/plugins/{id}" to setOf("get"),
            "/admin/v1/plugins/{id}/selection" to setOf("put"),
            "/admin/v1/plugins/{id}/disable" to setOf("post"),
            "/admin/v1/plugins/{id}/versions/{version}/retire" to setOf("post"),
            "/admin/v1/plugins/{id}/versions/{version}/reenable" to setOf("post"),
            "/v1/hooks/reload" to setOf("post"),
            "/v1/hooks/receipts/{receiptId}" to setOf("get"),
            "/v1/bootstrap" to setOf("get"),
            "/v1/onboarding/state" to setOf("get"),
            "/v1/onboarding/complete" to setOf("post"),
            "/v1/me/settings" to setOf("get", "patch"),
            "/v1/me/settings/mcp/check" to setOf("post"),
            "/v1/me/settings/mcp/authorize" to setOf("post"),
            "/v1/me/model-connections" to setOf("get", "post"),
            "/v1/me/model-connections/check" to setOf("post"),
            "/v1/me/model-connections/{connectionId}" to setOf("put", "delete"),
            "/v1/me/model-connections/{connectionId}/check" to setOf("post"),
            "/v1/me/provider-keys" to setOf("get"),
            "/v1/me/provider-keys/{provider}" to setOf("put", "delete"),
            "/v1/chats" to setOf("get", "post"),
            "/v1/threads" to setOf("get"),
            "/v1/scheduled-tasks" to setOf("get"),
            "/v1/chats/{chatId}/threads/{threadId}" to setOf("get"),
            "/v1/chats/{chatId}/turns" to setOf("post"),
            "/v1/chats/{chatId}/result" to setOf("get"),
            "/v1/chats/{chatId}/history" to setOf("post"),
            "/v1/chats/{chatId}/threads/{threadId}/cancel" to setOf("post"),
            "/v1/chats/{chatId}/title" to setOf("patch"),
            "/v1/chats/{chatId}/archive" to setOf("post"),
            "/v1/chats/{chatId}/unarchive" to setOf("post"),
            "/v1/chats/{chatId}/messages" to setOf("get", "post"),
            "/v1/chats/{chatId}/events" to setOf("get"),
            "/v1/chats/{chatId}/cancel-active" to setOf("post"),
            "/v1/chats/{chatId}/executions/{executionId}" to setOf("get"),
            "/v1/chats/{chatId}/executions/{executionId}/cancel" to setOf("post"),
            "/v1/options/{optionId}/answer" to setOf("post"),
        )
        backendE2eTest("e2e_openapi") {
            val docs = client.get(BackendHttpRoutes.DOCS)
            val document = client.get(BackendHttpRoutes.OPENAPI_DOCUMENT).jsonBody()
            val methods = setOf("get", "post", "put", "patch", "delete")
            val actual = document["paths"].properties().associate { (path, item) ->
                path to item.fieldNames().asSequence().filter(methods::contains).toSet()
            }

            assertEquals(HttpStatusCode.OK, docs.status)
            assertTrue(docs.bodyAsText().contains("url: '/docs/openapi.json'"))
            assertEquals(expected, actual)
            assertFalse(actual.containsKey(BackendHttpRoutes.CHAT_WS_PATTERN))
            assertFalse(actual.containsKey(BackendHttpRoutes.WS))
            assertEquals(
                setOf("souzProxyAuth", "souzUserIdentity", "hookBearer", "pluginAdminBearer"),
                document["components"]["securitySchemes"].fieldNames().asSequence().toSet(),
            )
            document["paths"].properties().forEach { (path, pathItem) ->
                pathItem.properties().asSequence()
                    .filter { it.key in methods }
                    .forEach { (method, operation) ->
                        val publicOperation = path == "/" || path == "/health" || path == "/ready" || path == "/metrics"
                        val optionalProxy = (path == "/v1/chats" && method == "post") ||
                            (path == "/v1/chats/{chatId}/threads/{threadId}" && method == "get")
                        if (path == "/hooks/{hookId}") {
                            assertEquals(setOf("hookBearer"), operation["security"][0].fieldNames().asSequence().toSet())
                            assertEquals(0, operation["security"][1].size(), "Custom verification need not use a Bearer header")
                        } else if (path.startsWith("/admin/v1/plugins")) {
                            assertEquals(setOf("pluginAdminBearer"), operation["security"][0].fieldNames().asSequence().toSet())
                        } else if (publicOperation) {
                            assertFalse(operation.has("security"), "$method $path")
                        } else {
                            assertEquals(
                                setOf("souzProxyAuth", "souzUserIdentity"),
                                operation["security"][0].fieldNames().asSequence().toSet(),
                                "$method $path",
                            )
                            if (optionalProxy) assertTrue(operation["security"][1].isEmpty)
                        }
                    }
            }
        }
    }

    @Test
    fun `OpenAPI contract documents parameters errors nullable fields and write-only secrets`() =
        backendE2eTest("e2e_openapi_contract") {
            val document = client.get(BackendHttpRoutes.OPENAPI_DOCUMENT).jsonBody()
            val schemes = document["components"]["securitySchemes"]
            assertEquals("apiKey", schemes["souzProxyAuth"]["type"].asText())
            assertEquals("header", schemes["souzProxyAuth"]["in"].asText())
            assertEquals("X-Souz-Proxy-Auth", schemes["souzProxyAuth"]["name"].asText())
            assertEquals("apiKey", schemes["souzUserIdentity"]["type"].asText())
            assertEquals("header", schemes["souzUserIdentity"]["in"].asText())
            assertEquals("X-User-Id", schemes["souzUserIdentity"]["name"].asText())

            val putProviderKey = document.operation(BackendHttpRoutes.PROVIDER_KEY_PATTERN, "put")
            assertEquals("putProviderKey", putProviderKey["operationId"].asText())
            val providerParameter = putProviderKey.pathParameter("provider")
            assertEquals(
                BackendLlmSupport.userManagedKeyProviders.map { it.name.lowercase() }.toSet(),
                providerParameter["schema"]["enum"].map { it.asText() }.toSet(),
            )
            val providerKeyRequest = document.resolveSchema(putProviderKey.jsonRequestSchema())
            assertEquals(listOf("apiKey"), providerKeyRequest.requiredNames())
            val apiKey = providerKeyRequest["properties"]["apiKey"]
            assertTrue(apiKey["writeOnly"].asBoolean())
            assertEquals(1, apiKey["minLength"].asInt())
            assertEquals("\\S", apiKey["pattern"].asText())

            val addModel = document.operation(BackendHttpRoutes.MODEL_CONNECTIONS, "post")
            val draft = document.resolveSchema(addModel.jsonRequestSchema())
            assertEquals(setOf("baseUrl", "modelId", "apiKey"), draft.requiredNames().toSet())
            assertTrue(draft["properties"]["apiKey"]["writeOnly"].asBoolean())
            assertTrue(draft["properties"].has("receipt"))
            val checkModel = document.operation("${BackendHttpRoutes.MODEL_CONNECTIONS}/check", "post")
            assertTrue(document.resolveSchema(checkModel.jsonResponseSchema("200"))["properties"].has("receipt"))
            val checkSaved = document.operation("${BackendHttpRoutes.MODEL_CONNECTION}/check", "post")
            assertTrue(checkSaved["responses"].has("204"))
            assertFalse(checkSaved["responses"].has("200"))
            assertFalse(document.resolveSchema(addModel.jsonResponseSchema("200"))["properties"].has("apiKey"))

            val createMessage = document.operation(BackendHttpRoutes.CHAT_MESSAGES_PATTERN, "post")
            assertEquals("createChatMessage", createMessage["operationId"].asText())
            assertUuidPathParameter(createMessage, "chatId")
            val createMessageRequest = document.resolveSchema(createMessage.jsonRequestSchema())
            assertEquals(listOf("content"), createMessageRequest.requiredNames())
            assertEquals("\\S", createMessageRequest["properties"]["content"]["pattern"].asText())
            val createMessageResponse = document.resolveSchema(createMessage.jsonResponseSchema("200"))
            assertFalse("assistantMessage" in createMessageResponse.requiredNames())
            assertTrue(createMessageResponse["properties"]["assistantMessage"].allowsNull())

            val listMessages = document.operation(BackendHttpRoutes.CHAT_MESSAGES_PATTERN, "get")
            assertUuidPathParameter(listMessages, "chatId")
            assertEquals(1.0, listMessages.queryParameter("limit")["schema"]["minimum"].asDouble())
            val messagesResponse = document.resolveSchema(listMessages.jsonResponseSchema("200"))
            assertFalse("nextBeforeSeq" in messagesResponse.requiredNames())
            assertTrue(messagesResponse["properties"]["nextBeforeSeq"].allowsNull())

            val cancelExecution = document.operation(BackendHttpRoutes.CHAT_EXECUTION_CANCEL_PATTERN, "post")
            assertEquals("cancelExecution", cancelExecution["operationId"].asText())
            assertUuidPathParameter(cancelExecution, "chatId")
            assertUuidPathParameter(cancelExecution, "executionId")
            assertV1ErrorSchema(document, cancelExecution, "404")

            val listEvents = document.operation(BackendHttpRoutes.CHAT_EVENTS_PATTERN, "get")
            assertEquals("listChatEvents", listEvents["operationId"].asText())
            assertUuidPathParameter(listEvents, "chatId")
            assertEquals(0.0, listEvents.queryParameter("afterSeq")["schema"]["minimum"].asDouble())
            assertEquals("array", document.resolveSchema(listEvents.jsonResponseSchema("200"))["properties"]["items"]["type"].asText())

            val createChat = document.operation(BackendHttpRoutes.CHATS, "post")
            assertEquals("createClientChat", createChat["operationId"].asText())
            assertV1ErrorSchema(document, createChat, "409")
        }

    private fun JsonNode.operation(path: String, method: String): JsonNode =
        assertNotNull(this["paths"][path][method], "$method $path")

    private fun JsonNode.jsonRequestSchema(): JsonNode =
        this["requestBody"]["content"]["application/json"]["schema"]

    private fun JsonNode.jsonResponseSchema(status: String): JsonNode =
        this["responses"][status]["content"]["application/json"]["schema"]

    private fun JsonNode.pathParameter(name: String): JsonNode =
        parameter(name, "path")

    private fun JsonNode.queryParameter(name: String): JsonNode =
        parameter(name, "query")

    private fun JsonNode.parameter(name: String, location: String): JsonNode =
        assertNotNull(this["parameters"].firstOrNull { parameter ->
            parameter["name"].asText() == name && parameter["in"].asText() == location
        }, "$location parameter $name")

    private fun JsonNode.resolveSchema(schema: JsonNode): JsonNode {
        val ref = schema[$$"$ref"]?.asText() ?: return schema
        val name = ref.removePrefix("#/components/schemas/")
        return assertNotNull(this["components"]["schemas"][name], ref)
    }

    private fun JsonNode.requiredNames(): List<String> =
        this["required"]?.map { it.asText() }.orEmpty()

    private fun JsonNode.allowsNull(): Boolean =
        when {
            this["type"]?.isTextual == true && this["type"].asText() == "null" -> true
            this["type"]?.isArray == true && this["type"].any { it.asText() == "null" } -> true
            this["anyOf"]?.any { it.allowsNull() } == true -> true
            this["oneOf"]?.any { it.allowsNull() } == true -> true
            else -> false
        }

    private fun assertUuidPathParameter(operation: JsonNode, name: String) {
        val parameter = operation.pathParameter(name)
        assertTrue(parameter["required"].asBoolean(), name)
        assertEquals("string", parameter["schema"]["type"].asText(), name)
        assertEquals("uuid", parameter["schema"]["format"].asText(), name)
    }

    private fun assertV1ErrorSchema(document: JsonNode, operation: JsonNode, status: String) {
        val schema = operation.jsonResponseSchema(status)
        val errorEnvelope = schema["anyOf"]?.map { document.resolveSchema(it) }
            ?.first { it["properties"]["error"].has($$"$ref") }
            ?: document.resolveSchema(schema)
        val error = document.resolveSchema(errorEnvelope["properties"]["error"])
        assertEquals(setOf("code", "message"), error["properties"].fieldNames().asSequence().toSet())
    }
}
