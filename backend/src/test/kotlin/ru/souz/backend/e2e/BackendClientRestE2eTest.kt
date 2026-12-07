package ru.souz.backend.e2e

import com.fasterxml.jackson.databind.JsonNode
import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ru.souz.agent.spi.TaskClassification
import ru.souz.agent.spi.TaskComplexityClassifier
import ru.souz.backend.client.ClientRestIntegration
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.llms.restJsonMapper

class BackendClientRestE2eTest {
    @Test
    fun `REST cancellation finishes a thread waiting for an option`() {
        val integrations = mapOf("test" to ClientRestIntegration(REST_TEST_PROXY_TOKEN))
        backendE2eTest(
            "rest_cancel_option",
            featureFlags = BackendFeatureFlags(options = true),
            turnRunnerOverride = ScriptedOptionTurnRunner(),
            configureApp = { it.copy(restClients = integrations) },
        ) {
            val user = UUID.randomUUID().toString()
            val created = client.post("/v1/chats") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
                header("Idempotency-Key", UUID.randomUUID().toString())
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val chat = created.jsonBody()["chatId"].asText()
            val turn = UUID.randomUUID()
            val submitted = client.post("/v1/chats/$chat/turns") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
                jsonBody("""{"turnId":"$turn","deviceId":"device","text":"Pick an option"}""")
            }
            assertEquals(HttpStatusCode.Accepted, submitted.status)
            val thread = UUID.fromString(submitted.jsonBody()["threadId"].asText())
            backend.awaitExecution(thread)
            assertEquals("waiting_option", backend.executionRepository.get(user, thread)?.status?.value)

            val cancel = client.post("/v1/chats/$chat/threads/$thread/cancel") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
            }
            assertEquals(HttpStatusCode.NoContent, cancel.status)
            val result = client.get("/v1/chats/$chat/turns/$turn/result") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
            }
            assertEquals(HttpStatusCode.OK, result.status)
            assertEquals("thread_cancelled", result.jsonBody()["error"].asText())
        }
    }

    @Test
    fun `REST replay preserves the thread and the ordered admitted history`() {
        val model = E2eLlmApi().apply { pauseUntilReleased() }
        val secondToken = "second-test-proxy"
        val integrations = mapOf(
            "first-client" to ClientRestIntegration(REST_TEST_PROXY_TOKEN),
            "second-client" to ClientRestIntegration(secondToken, "http://127.0.0.1:49102/events", "second-callback"),
        )
        backendE2eTest("client_rest_e2e", llm = model,
            configureApp = { it.copy(restClients = integrations) },
        ) {
            try {
                val user = UUID.randomUUID().toString()
                val key = UUID.randomUUID().toString()
                fun turnPath(chatId: String) = "/v1/chats/$chatId/turns"
                suspend fun create() = client.post("/v1/chats") { trusted(user, token = REST_TEST_PROXY_TOKEN); header("Idempotency-Key", key) }
                val created = create()
                assertEquals(HttpStatusCode.Created, created.status)
                val chatId = created.jsonBody()["chatId"].asText()
                assertEquals(HttpStatusCode.OK, create().status)
                val otherChat = client.post("/v1/chats") {
                    trusted(user, token = secondToken)
                    header("Idempotency-Key", key)
                }
                assertEquals(HttpStatusCode.Created, otherChat.status)
                val otherChatId = otherChat.jsonBody()["chatId"].asText()
                assertTrue(chatId != otherChatId)
                val turnId = UUID.randomUUID().toString()
                val body = """
                    {"turnId":"$turnId","deviceId":"living-room","text":"Continue the story",
                     "deviceType":"smart_speaker","capabilities":["speech"],"source":"voice",
                     "history":[{"role":"user","text":"Once upon a time"},$toolHistory,{"role":"assistant","text":"There was a castle."}]}
                """.trimIndent()
                suspend fun submit(input: String) = client.post(turnPath(chatId)) { trusted(user, token = REST_TEST_PROXY_TOKEN); jsonBody(input) }
                val threadId = coroutineScope {
                    val replies = listOf(body, reorderToolFields(body)).map { async { submit(it) } }.map { it.await() }
                    replies.forEach { assertEquals(HttpStatusCode.Accepted, it.status) }
                    val receipts = replies.map { it.jsonBody() }
                    assertEquals(receipts.first(), receipts.last())
                    assertEquals(listOf("threadId"), receipts.first().fieldNames().asSequence().toList())
                    receipts.first()["threadId"].asText()
                }
                val status = client.get("/v1/chats/$chatId/threads/$threadId?clientType=backend") { trusted(user, token = REST_TEST_PROXY_TOKEN) }
                assertEquals(HttpStatusCode.OK, status.status)
                val resultPath = "${turnPath(chatId)}/$turnId/result"
                assertEquals(HttpStatusCode.Unauthorized, client.get(resultPath).status)
                assertEquals(HttpStatusCode.NotFound, client.get(resultPath) { trusted(UUID.randomUUID().toString(), token = REST_TEST_PROXY_TOKEN) }.status)
                assertEquals(HttpStatusCode.NotFound, client.get(resultPath) { trusted(user, token = secondToken) }.status)
                assertEquals(HttpStatusCode.NotFound, client.post(turnPath(chatId)) {
                    trusted(user, token = secondToken)
                    jsonBody(body)
                }.status)
                assertEquals(HttpStatusCode.NoContent, client.get(resultPath) { trusted(user, token = REST_TEST_PROXY_TOKEN) }.status)
                val crossChat = client.post(turnPath(otherChatId)) { trusted(user, token = secondToken); jsonBody(body) }
                assertEquals(HttpStatusCode.Conflict, crossChat.status)
                assertEquals("idempotency_conflict", crossChat.jsonBody()["error"].asText())
                val conflict = submit(body.replace("castle", "lake"))
                assertEquals(HttpStatusCode.Conflict, conflict.status)
                assertEquals("idempotency_conflict", conflict.jsonBody()["error"].asText())
                model.awaitPrompt("Continue the story")
                val expected = listOf("Once upon a time", "There was a castle.", "Continue the story")
                assertEquals(expected, model.requests.single().messages.map { it.content }.filter { it in expected })
                withTableLocked("agent_events", "share") {
                    model.release()
                    awaitLockWait("agent_events")
                    val result = client.get(resultPath) { trusted(user, token = REST_TEST_PROXY_TOKEN) }
                    assertEquals(HttpStatusCode.OK, result.status)
                    assertTrue(result.jsonBody()["text"].asText().isNotBlank())
                }
                assertNull(backend.dependencies.clientDelivery.claim(integrations.keys))
            } finally {
                model.release()
            }
        }
    }

    @Test
    fun `history and live commands can be retried on the runtime owner`() {
        val model = E2eLlmApi().apply { pauseUntilReleased() }
        val config = mapOf("test" to ClientRestIntegration(REST_TEST_PROXY_TOKEN))
        backendE2eTest("rest_live", llm = model, configureApp = { it.copy(restClients = config) }) {
            val user = UUID.randomUUID().toString()
            val chat = createRestChat(user)
            val turns = "/v1/chats/$chat/turns"
            val historyKey = UUID.randomUUID().toString()
            val first = UUID.randomUUID()
            val next = UUID.randomUUID()
            try {
                suspend fun append(input: String) = client.post("/v1/chats/$chat/history") {
                    trusted(user, token = REST_TEST_PROXY_TOKEN)
                    header("Idempotency-Key", historyKey)
                    jsonBody(input)
                }
                val malformed = append("""[{"role":"user","text":"Discard me."},null]""")
                assertEquals(HttpStatusCode.BadRequest, malformed.status)
                assertEquals("invalid_request", malformed.jsonBody().path("error").asText())
                val history = """[{"role":"user","text":"Earlier context."},$toolHistory]"""
                assertEquals(HttpStatusCode.NoContent, append(history).status)
                assertEquals(HttpStatusCode.NoContent, append(reorderToolFields(history)).status)
                assertEquals(HttpStatusCode.Conflict, append(history.replace("11", "99")).status)
                assertTrue(model.requests.isEmpty())
                val initial = client.post(turns) {
                    trusted(user, token = REST_TEST_PROXY_TOKEN)
                    jsonBody("""{"turnId":"$first","deviceId":"phone","text":"Begin."}""")
                }
                assertEquals(HttpStatusCode.Accepted, initial.status)
                val thread = initial.jsonBody().path("threadId").asText()
                model.awaitPrompt("Begin.")
                assertEquals(1, model.requests.first().messages.count { it.content == "Earlier context." })
                val followUp = """{"turnId":"$next","threadId":"$thread","deviceId":"phone","text":"One more thing."}"""
                val cancel = "/v1/chats/$chat/threads/$thread/cancel"
                withPeerBackend { peer ->
                    assertEquals(HttpStatusCode.ServiceUnavailable, peer.client.post(turns) { trusted(user, token = REST_TEST_PROXY_TOKEN); jsonBody(followUp) }.status)
                    assertEquals(HttpStatusCode.ServiceUnavailable, peer.client.post(cancel) { trusted(user, token = REST_TEST_PROXY_TOKEN) }.status)
                    repeat(2) {
                        val accepted = client.post(turns) { trusted(user, token = REST_TEST_PROXY_TOKEN); jsonBody(followUp) }
                        assertEquals(HttpStatusCode.Accepted, accepted.status)
                        assertEquals(thread, accepted.jsonBody().path("threadId").asText())
                    }
                    assertEquals("turn_superseded", client.get("$turns/$first/result") { trusted(user, token = REST_TEST_PROXY_TOKEN) }.jsonBody()["error"].asText())
                    repeat(2) { assertEquals(HttpStatusCode.NoContent, client.post(cancel) { trusted(user, token = REST_TEST_PROXY_TOKEN) }.status) }
                    backend.awaitExecution(UUID.fromString(thread))
                    val result = peer.client.get("$turns/$next/result") { trusted(user, token = REST_TEST_PROXY_TOKEN) }
                    assertEquals(HttpStatusCode.OK, result.status)
                    val saved = result.jsonBody()
                    assertEquals("thread_cancelled", saved.path("error").asText())
                    assertEquals(saved, client.get("$turns/$next/result") { trusted(user, token = REST_TEST_PROXY_TOKEN) }.jsonBody())
                }
            } finally {
                model.release()
            }
        }
    }

    @Test
    fun `a REST turn can retry the same ID after the previous thread finishes cancelling`() {
        val model = E2eLlmApi().apply { hangUntilCancellationReleased() }
        val config = mapOf("test" to ClientRestIntegration(REST_TEST_PROXY_TOKEN))
        backendE2eTest("rest_cancelling", llm = model, configureApp = { it.copy(restClients = config) }) {
            val user = UUID.randomUUID().toString()
            val chat = createRestChat(user)
            suspend fun submit(id: UUID, text: String) = client.post("/v1/chats/$chat/turns") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
                jsonBody("""{"turnId":"$id","deviceId":"phone","text":"$text"}""")
            }
            val first = submit(UUID.randomUUID(), "Start.")
            val thread = first.jsonBody()["threadId"].asText()
            val next = UUID.randomUUID()
            try {
                model.awaitPrompt("Start.")
                assertEquals(HttpStatusCode.NoContent, client.post("/v1/chats/$chat/threads/$thread/cancel") { trusted(user, token = REST_TEST_PROXY_TOKEN) }.status)
                val retry = submit(next, "Next.")
                assertEquals(HttpStatusCode.ServiceUnavailable, retry.status)
                assertEquals("thread_unavailable", retry.jsonBody()["error"].asText())
            } finally {
                model.releaseCancellation()
            }
            backend.awaitExecution(UUID.fromString(thread))
            val accepted = submit(next, "Next.")
            assertEquals(HttpStatusCode.Accepted, accepted.status)
            val second = accepted.jsonBody()["threadId"].asText()
            assertTrue(second != thread)
            assertEquals(second, submit(next, "Next.").jsonBody()["threadId"].asText())
            assertEquals(HttpStatusCode.NoContent, client.post("/v1/chats/$chat/threads/$second/cancel") { trusted(user, token = REST_TEST_PROXY_TOKEN) }.status)
        }
    }

    @Test
    fun `a peer recovers an expired REST thread when WebSockets are disabled`() {
        val model = E2eLlmApi().apply { pauseUntilReleased() }
        val config = mapOf("test" to ClientRestIntegration(REST_TEST_PROXY_TOKEN))
        backendE2eTest("rest_recovery", llm = model, featureFlags = BackendFeatureFlags(wsEvents = false),
            configureApp = { it.copy(restClients = config) },
        ) {
            val user = UUID.randomUUID().toString()
            val chat = createRestChat(user)
            val turn = UUID.randomUUID()
            try {
                val turns = "/v1/chats/$chat/turns"
                val accepted = client.post(turns) {
                    trusted(user, token = REST_TEST_PROXY_TOKEN)
                    jsonBody("""{"turnId":"$turn","deviceId":"phone","text":"Start work."}""")
                }
                val thread = UUID.fromString(accepted.jsonBody()["threadId"].asText())
                model.awaitPrompt("Start work.")
                sql { db ->
                    db.prepareStatement("update agent_executions set runtime_lease_until = now() - interval '1 minute' where id = ?").use {
                        it.setObject(1, thread)
                        assertEquals(1, it.executeUpdate())
                    }
                }
                withPeerBackend { peer ->
                    peer.backend.recoverClientThreads()
                    val final = peer.client.get("$turns/$turn/result") { trusted(user, token = REST_TEST_PROXY_TOKEN) }
                    assertEquals(HttpStatusCode.OK, final.status)
                    assertEquals("thread_failed", final.jsonBody().path("error").asText())
                }
            } finally {
                model.release()
            }
        }
    }

    @Test
    fun `MCP result reaches the model and webhook retries deliver the same saved final`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}"
        val listings = CopyOnWriteArrayList<Map<String, List<String>>>()
        val calls = CopyOnWriteArrayList<Map<String, List<String>>>()
        val finals = CopyOnWriteArrayList<JsonNode>()
        val turn = UUID.randomUUID()
        server.createContext("/mcp") { exchange ->
            exchange.use {
                if (it.requestMethod != "POST") {
                    it.sendResponseHeaders(405, -1)
                    return@use
                }
                val rpc = restJsonMapper.readTree(it.requestBody)
                val result = when (rpc["method"].asText()) {
                    "initialize" -> """{"protocolVersion":"2025-11-25","capabilities":{"tools":{}},"serverInfo":{"name":"receiver","version":"1"}}"""
                    "tools/list" -> {
                        listings.add(it.requestHeaders)
                        """{"tools":[{"name":"lookup","description":"Look up a value","inputSchema":{"type":"object","properties":{}}}]}"""
                    }
                    "tools/call" -> {
                        calls.add(it.requestHeaders)
                        """{"content":[],"structuredContent":{"status":"succeeded","result":{"answer":"receiver value"}}}"""
                    }
                    else -> { it.sendResponseHeaders(202, -1); return@use }
                }
                val response = """{"jsonrpc":"2.0","id":${rpc["id"]},"result":$result}""".toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, response.size.toLong())
                it.responseBody.write(response)
            }
        }
        server.createContext("/events") { exchange ->
            exchange.use {
                val event = restJsonMapper.readTree(it.requestBody)
                if (event["isFinal"].asBoolean()) finals.add(event)
                val status = if (event["isFinal"].asBoolean() && finals.size == 1) 503 else 204
                it.sendResponseHeaders(status, -1)
            }
        }
        server.start()
        try {
            val integration = ClientRestIntegration(REST_TEST_PROXY_TOKEN, "$base/events", "callback-token", "$base/mcp")
            val config = mapOf("receiver" to integration)
            val skills = listOf(SkillScript("client.tools.list", emptyMap()), SkillScript("lookup", emptyMap()))
            val model = E2eLlmApi { request ->
                val result = request.messages.lastOrNull { it.name == "RunSkillCommand" }
                val answer = result?.let { restJsonMapper.readTree(it.content)["answer"] }
                if (answer == null) scriptedSkillReply(request, skills) else reply(request, answer.asText())
            }
            backendE2eTest("rest_mcp", llm = model, startBackgroundServices = true,
                featureFlags = BackendFeatureFlags(wsEvents = false),
                complexityClassifier = TaskComplexityClassifier { _, _ -> TaskClassification(complex = true) },
                configureApp = { it.copy(restClients = config) },
            ) {
                val user = UUID.randomUUID().toString()
                val chat = createRestChat(user)
                val turns = "/v1/chats/$chat/turns"
                val body = """{"turnId":"$turn","deviceId":"phone","text":"Look it up."}"""
                val accepted = client.post(turns) { trusted(user, token = REST_TEST_PROXY_TOKEN); jsonBody(body) }
                assertEquals(HttpStatusCode.Accepted, accepted.status)
                backend.awaitExecution(UUID.fromString(accepted.jsonBody()["threadId"].asText()))
                val saved = client.get("$turns/$turn/result") { trusted(user, token = REST_TEST_PROXY_TOKEN) }.jsonBody()
                assertEquals("receiver value", saved.path("text").asText())
                assertEquals(HttpStatusCode.Accepted, client.post(turns) { trusted(user, token = REST_TEST_PROXY_TOKEN); jsonBody(body) }.status)
                val discovery = listings.single().mapKeys { it.key.lowercase() }
                assertEquals(listOf(chat), discovery["x-chat-id"])
                assertNull(discovery["x-turn-id"])
                val headers = calls.single().mapKeys { it.key.lowercase() }
                assertEquals(listOf("Bearer callback-token"), headers["authorization"])
                assertEquals(listOf(turn.toString()), headers["x-turn-id"])
                assertNull(headers["x-chat-id"])
                UUID.fromString(headers.getValue("x-tool-call-id").single())
                Instant.parse(headers.getValue("x-tool-deadline-at").single())
                eventually("retried final webhook", 15.seconds) { finals.getOrNull(1) }
                assertEquals(finals.first(), finals[1])
                assertEquals(turn.toString(), finals[1]["turnId"].asText())
                assertEquals(saved["text"], finals[1]["text"])
            }
        } finally {
            server.stop(0)
        }
    }

    private suspend fun BackendE2eScope.createRestChat(user: String): String {
        val response = client.post("/v1/chats") {
            trusted(user, token = REST_TEST_PROXY_TOKEN)
            header("Idempotency-Key", UUID.randomUUID().toString())
        }
        assertEquals(HttpStatusCode.Created, response.status)
        return response.jsonBody()["chatId"].asText()
    }

    private val toolHistory = """{"role":"assistant","toolCall":{"name":"lookup","arguments":{"q":{"b":11,"a":2}},"result":{"v":{"b":11,"a":2}}}}"""

    private fun reorderToolFields(json: String) = json.replace(""""b":11,"a":2""", """"a":2,"b":11""")
}

private const val REST_TEST_PROXY_TOKEN = "test-rest-client-token"
