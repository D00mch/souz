package ru.souz.backend.e2e

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import java.net.InetSocketAddress
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ru.souz.backend.client.AtlasToolCatalogConfig
import ru.souz.backend.client.ClientRestIntegration
import ru.souz.backend.client.ClientRestTransportConfig
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.jobs.CreateJobRequest
import ru.souz.jobs.JobSchedule
import ru.souz.llms.restJsonMapper

class BackendClientRestE2eTest {
    private val user = UUID.randomUUID().toString()
    private val clients = ClientRestTransportConfig(mapOf("test" to ClientRestIntegration(REST_TEST_PROXY_TOKEN)))

    private suspend fun BackendE2eScope.restGet(path: String, userId: String = user, token: String = REST_TEST_PROXY_TOKEN) =
        client.get(path) { trusted(userId, token) }

    private suspend fun BackendE2eScope.createChat(key: UUID = UUID.randomUUID(), token: String = REST_TEST_PROXY_TOKEN) =
        client.post("/v1/chats") {
            trusted(user, token)
            header("Idempotency-Key", key.toString())
        }

    private suspend fun BackendE2eScope.write(path: String, body: String, key: UUID? = UUID.randomUUID()) =
        client.post(path) {
            trusted(user, REST_TEST_PROXY_TOKEN)
            if (key != null) header("Idempotency-Key", key.toString())
            jsonBody(body)
        }

    private suspend fun BackendE2eScope.submit(chat: UUID, text: String): UUID {
        val response = write("/v1/chats/$chat/turns", """{"deviceId":"device","deviceType":"SBERBOOM_AURA","text":"$text"}""")
        assertEquals(HttpStatusCode.Accepted, response.status)
        return UUID.fromString(response.jsonBody()["threadId"].asText())
    }

    @Test
    fun `a REST turn ignores thousands of unrelated catalogues and malformed legacy tools`() =
        backendE2eTest("rest_catalogue_history", configureApp = { it.copy(clientRest = clients) }) {
            val empty = UUID.fromString(createChat().jsonBody()["chatId"].asText())
            val tools = clientToolsJson("device.status", "device.volume").replace("Invoke ", "a".repeat(14_000))
            val seed = write("/v1/chats", """{"tools":$tools}""")
            assertEquals(HttpStatusCode.Created, seed.status)
            seedDisconnectedCatalogues(seed.jsonBody()["chatId"].asText())

            // Only named live channels can contribute stored tools, even within the same integration.
            val selected = backend.chatRepository.clientToolCatalogues(user, listOf(empty))
            assertEquals(empty, selected.single().channel.id)
            assertTrue(selected.single().tools.isEmpty())
            backend.awaitExecution(submit(empty, "hello"))
            val result = restGet("/v1/chats/$empty/result")
            assertEquals(HttpStatusCode.OK, result.status)
            assertTrue(result.jsonBody()["text"].asText().isNotBlank())
        }

    @Test
    fun `history creates the chat once and appends only valid batches`() =
        backendE2eTest("rest_append", configureApp = { it.copy(clientRest = clients) }) {
            val chat = UUID.randomUUID()
            val path = "/v1/chats/$chat"
            fun batch(n: Int) = restJsonMapper.writeValueAsString(List(n) { mapOf("role" to "user", "text" to "line $it") })
            val key = UUID.randomUUID()
            for (count in listOf(0, 65)) assertEquals(400, write("$path/history", batch(count), key).status.value)
            val one = """{"deviceId":"device","deviceType":"product","text":"next"}"""
            assertEquals(400, write("$path/turns", one, null).status.value)
            assertEquals(400, write("$path/turns", one.replace("product", " "), key).status.value)
            assertEquals(400, write("$path/turns", one.dropLast(1) + ""","history":${batch(65)}}""", key).status.value)
            assertEquals(404, restGet("$path/result").status.value)
            repeat(2) { assertEquals(204, write("$path/history", batch(64), key).status.value) }
            assertEquals(409, write("$path/history", batch(63), key).status.value)
            assertEquals(204, restGet("$path/result").status.value)
            assertTrue(restGet("/v1/threads").jsonBody()["items"].isEmpty)
            assertEquals(204, write("$path/history", batch(1)).status.value)
            backend.awaitExecution(submit(chat, "next"))
            val expected = List(64) { "line $it" } + "line 0" + "next"
            assertEquals(expected, llm.requests.single().messages.map { it.content }.filter { it in expected })
        }

    @Test
    fun `lease recovery fails a thread in an implicitly created chat and retains its final result`() =
        backendE2eTest("rest_expired", configureApp = { it.copy(clientRest = clients) }) {
            val chat = UUID.randomUUID()
            llm.pausePromptUntilReleased("unfinished")
            try {
                val thread = submit(chat, "unfinished")
                llm.awaitPrompt("unfinished")
                backend.sql { connection ->
                    connection.prepareStatement("update agent_executions set runtime_lease_until = now() - interval '1 minute' where id = ?").use {
                        it.setObject(1, thread)
                        assertEquals(1, it.executeUpdate())
                    }
                }
                backend.recoverClientThreads()
                assertEquals("thread_failed", restGet("/v1/chats/$chat/result").jsonBody()["error"].asText())
            } finally {
                llm.releasePrompt("unfinished")
            }
        }

    @Test
    fun `only unclaimed finals can be replaced and a retry blocks later deliveries for the same chat`() =
        backendE2eTest("rest_outbox", configureApp = { it.copy(clientRest = clients) }) {
            val chat = UUID.randomUUID()
            val queue = backend.dependencies.clientDelivery
            // Drive the real queue without a background consumer racing the assertions.
            suspend fun complete(text: String): UUID {
                val thread = submit(chat, text)
                backend.awaitExecution(thread)
                backend.sql { connection ->
                    connection.prepareStatement("update client_rest_deliveries set pending = true where thread_id = ?").use {
                        it.setObject(1, thread)
                        assertEquals(1, it.executeUpdate())
                    }
                }
                return thread
            }
            complete("first")
            val second = complete("second")
            val claim = checkNotNull(queue.claim(clients.integrations.keys))
            assertEquals(second, claim.threadId)
            assertEquals(chat, claim.event.chatId)
            llm.pausePromptUntilReleased("third")
            val third = try {
                val thread = submit(chat, "third")
                assertEquals(204, restGet("/v1/chats/$chat/result").status.value)
                thread
            } finally {
                llm.releasePrompt("third")
            }
            backend.awaitExecution(third)
            backend.sql { it.createStatement().use { sql -> sql.executeUpdate("update client_rest_deliveries set pending = true where thread_id = '$third'") } }
            assertNull(queue.claim(clients.integrations.keys))
            queue.settle(claim, 0)
            val retry = checkNotNull(queue.claim(clients.integrations.keys))
            assertEquals(claim.copy(attempt = 2), retry)
            queue.settle(retry, null)
            val last = checkNotNull(queue.claim(clients.integrations.keys))
            assertEquals(third, last.threadId)
            assertTrue(claim.deliveryKey != last.deliveryKey)
            assertEquals(restGet("/v1/chats/$chat/result").jsonBody()["text"].asText(), last.event.text)
        }

    @Test
    fun `a REST skill uses the pinned Atlas adapter and rechecks access before dispatch`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = "http://127.0.0.1:${server.address.port}"
        val version = UUID.randomUUID()
        val calls = CopyOnWriteArrayList<String>()
        val snapshot = """
            {"generation":1,"record":{"registry":{"id":"speaker","format":"app-catalog.project","revision":"1"},
             "content":{"applications":[{"appVersions":[{"app_version_id":"$version","backend":{"executor_type":"orion_http",
              "config":{"app_info":{},"adapters":{"clock":{"http":{"endpoint":"$origin/time","timeout":"2s"}}}}}}]}],
             "speaker":{"functions":[{"registry":{"format":"gigachat.signature","speaker":{"route":{"skill":"clock"}}},
              "app_version_id":"$version","content":{"name":"get_time","description":"Clock","parameters":{"type":"object"}}}]}}}}
        """.trimIndent()
        server.createContext("/v1/environments/ift/apps/speaker") { exchange ->
            val access = exchange.requestURI.query == "access_only=true"
            check(exchange.requestHeaders.getFirst("Authorization") == "Bearer test-atlas")
            calls.add(if (access) "access" else "snapshot")
            val data = if (access && "call" in calls) """{"generation":2,"stopped":true}""" else snapshot
            exchange.sendResponseHeaders(200, data.length.toLong())
            exchange.responseBody.use { it.write(data.encodeToByteArray()) }
        }
        server.createContext("/time") { exchange ->
            check(exchange.requestHeaders.getFirst("Authorization") == null)
            val request = restJsonMapper.readTree(exchange.requestBody)
            check(request["messageName"].asText() == "MESSAGE_TO_SKILL")
            check(request.at("/payload/function_call/name").asText() == "get_time")
            check(request.at("/payload/device/deviceId").asText() == "device")
            calls.add("call")
            val body = """{"messageName":"DATA_FOR_GIGACHAT","messageId":${request["messageId"]},
                "sessionId":${request["sessionId"]},"uuid":${request["uuid"]},
                "payload":{"function_result":{"name":"get_time","content":"15:30"}}}""".encodeToByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val config = ClientRestTransportConfig(mapOf("test" to ClientRestIntegration(REST_TEST_PROXY_TOKEN, atlasProject = "speaker")),
                atlas = AtlasToolCatalogConfig(origin, "ift", "test-atlas"))
            backendE2eTest("rest_atlas", configureApp = { it.copy(clientRest = config) }) {
                llm.requestSkill("get_time", emptyMap())
                repeat(2) { backend.awaitExecution(submit(UUID.randomUUID(), "time")) }
                assertEquals(listOf("snapshot", "access", "call", "access"), calls)
                val results = llm.requests.flatMap { it.messages }.filter { it.name == "RunSkillCommand" }
                assertTrue(results.any { "15:30" in it.content })
                assertTrue(results.any { "tool_unavailable" in it.content })
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `scheduled tasks are owner scoped and filtered before paging`() {
        backendE2eTest("rest_schedules", configureApp = { it.copy(clientRest = clients) }) {
            val tasks = backend.jobService
            val once = CreateJobRequest("Reminder", restJsonMapper.createObjectNode().put("prompt", "Private instruction"),
                JobSchedule.Once(Instant.now().plusSeconds(3600)))
            val reminder = tasks.createJob(user, once)
            val weekly = tasks.createJob(user, once.copy(schedule = JobSchedule.Cron("0 9 * * 1", "Europe/Moscow")))
            val cancelled = tasks.createJob(user, once)
            tasks.cancelJob(user, cancelled.id)
            tasks.createJob(UUID.randomUUID().toString(), once)

            val path = "/v1/scheduled-tasks"
            suspend fun list(query: String = "") = restGet(path + query)
            val all = list().jsonBody()["items"]
            assertEquals(listOf("cancelled", "pending", "pending"), all.map { it["status"].asText() })
            assertTrue(all.none { it.has("payload") || it.has("prompt") })
            val first = list("?scope=active&limit=1").jsonBody()
            val item = first["items"].single()
            assertEquals(weekly.id.toString(), item["taskId"].asText())
            assertEquals("0 9 * * 1", item["cron"].asText())
            assertEquals("Europe/Moscow", item["timeZone"].asText())
            val next = list("?scope=active&limit=1&cursor=${first["nextCursor"].asText()}").jsonBody()
            assertEquals(reminder.id.toString(), next["items"].single()["taskId"].asText())
            assertTrue(next.path("nextCursor").isNull)
            assertEquals(HttpStatusCode.Unauthorized, client.get(path).status)
            for (query in listOf("?scope=invalid", "?limit=0", "?cursor=bad")) {
                assertEquals(HttpStatusCode.BadRequest, list(query).status)
            }
        }
    }

    @Test
    fun `a REST follow-up can retry on its owner and replay after the thread closes`() =
        backendE2eTest("rest_follow_up", configureApp = { it.copy(clientRest = clients) }) {
            val chat = UUID.randomUUID()
            llm.pausePromptUntilReleased("first")
            val thread = submit(chat, "first")
            val path = "/v1/chats/$chat/turns"
            val body = """{"threadId":"$thread","deviceId":"device","deviceType":"speaker","text":"second"}"""
            val key = UUID.randomUUID()
            try {
                llm.awaitPrompt("first")
                // With no advertised origin the peer cannot forward or consume the key.
                withPeerBackend { peer ->
                    assertEquals(HttpStatusCode.ServiceUnavailable, peer.write(path, body, key).status)
                }
                assertEquals(thread.toString(), write(path, body, key).jsonBody()["threadId"].asText())
            } finally {
                llm.releasePrompt("first")
            }
            backend.awaitExecution(thread)
            assertEquals(thread.toString(), write(path, body, key).jsonBody()["threadId"].asText())
            val closed = write(path, body)
            assertEquals(HttpStatusCode.Conflict, closed.status)
            assertEquals("thread_closed", closed.jsonBody()["error"].asText())
        }

    @Test
    fun `REST cancellation finishes a thread waiting for an option`() {
        backendE2eTest(
            "rest_cancel_option",
            featureFlags = BackendFeatureFlags(options = true),
            turnRunnerOverride = ScriptedOptionTurnRunner(),
            configureApp = { it.copy(clientRest = clients) },
        ) {
            val created = createChat()
            assertEquals(HttpStatusCode.Created, created.status)
            val chat = created.jsonBody()["chatId"].asText()
            val turn = UUID.randomUUID()
            suspend fun submit(id: UUID) = client.post("/v1/chats/$chat/turns") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
                header("Idempotency-Key", id.toString())
                jsonBody("""{"deviceType":"SBERBOOM_AURA","deviceId":"device","text":"Pick an option"}""")
            }
            val submitted = submit(turn)
            assertEquals(HttpStatusCode.Accepted, submitted.status)
            val thread = UUID.fromString(submitted.jsonBody()["threadId"].asText())
            backend.awaitExecution(thread)
            assertEquals("waiting_option", backend.executionRepository.get(user, thread)?.status?.value)
            val activeOnly = restGet("/v1/threads?scope=active")
            assertEquals(HttpStatusCode.OK, activeOnly.status)
            assertEquals(listOf(thread.toString()), activeOnly.jsonBody()["items"].map { it["threadId"].asText() })

            val retryId = UUID.randomUUID()
            val unavailable = submit(retryId)
            assertEquals(HttpStatusCode.ServiceUnavailable, unavailable.status)
            assertEquals("thread_unavailable", unavailable.jsonBody()["error"].asText())
            val cancel = client.post("/v1/chats/$chat/threads/$thread/cancel") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
            }
            assertEquals(HttpStatusCode.NoContent, cancel.status)
            val result = restGet("/v1/chats/$chat/result")
            assertEquals(HttpStatusCode.OK, result.status)
            assertEquals("thread_cancelled", result.jsonBody()["error"].asText())

            val followUp = submit(retryId)
            assertEquals(HttpStatusCode.Accepted, followUp.status)
            val latest = followUp.jsonBody()["threadId"].asText()
            val first = restGet("/v1/threads?limit=1")
            assertEquals(HttpStatusCode.OK, first.status)
            val page = first.jsonBody()
            assertEquals(listOf(latest), page["items"].map { it["threadId"].asText() })
            val second = restGet("/v1/threads?limit=1&cursor=${page["nextCursor"].asText()}")
            assertEquals(HttpStatusCode.OK, second.status)
            assertEquals(listOf(thread.toString()), second.jsonBody()["items"].map { it["threadId"].asText() })
            val invalid = restGet("/v1/threads?scope=invalid")
            assertEquals(HttpStatusCode.BadRequest, invalid.status)
            assertEquals("invalid_request", invalid.jsonBody()["error"].asText())
            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/threads").status)
        }
    }

    @Test
    fun `REST replay preserves the thread and the ordered admitted history`() {
        val model = E2eLlmApi().apply { pauseUntilReleased() }
        val secondToken = "second-test-proxy"
        val integrations = clients.integrations +
            ("second-client" to ClientRestIntegration(secondToken, "http://127.0.0.1:49102/events"))
        backendE2eTest("client_rest_e2e", llm = model,
            configureApp = { it.copy(clientRest = ClientRestTransportConfig(integrations)) },
        ) {
            try {
                val key = UUID.randomUUID()
                val created = createChat(key)
                assertEquals(HttpStatusCode.Created, created.status)
                val chatId = created.jsonBody()["chatId"].asText()
                val repeated = createChat(key)
                assertEquals(HttpStatusCode.OK, repeated.status)
                assertEquals(chatId, repeated.jsonBody()["chatId"].asText())
                val otherChat = createChat(key, secondToken)
                assertEquals(HttpStatusCode.Created, otherChat.status)
                assertTrue(chatId != otherChat.jsonBody()["chatId"].asText())
                val turnKey = UUID.randomUUID().toString()
                val body = """
                    {"deviceId":"living-room","text":"Continue the story",
                     "deviceType":"smart_speaker","capabilities":["speech"],"source":"voice",
                     "history":[{"role":"user","text":"Once upon a time"},{"role":"assistant","text":"There was a castle."}]}
                """.trimIndent()
                val lazyChat = UUID.randomUUID()
                val turns = "/v1/chats/$lazyChat/turns"
                suspend fun submit(input: String, token: String = REST_TEST_PROXY_TOKEN) = client.post(turns) {
                    trusted(user, token)
                    header("Idempotency-Key", turnKey)
                    jsonBody(input)
                }
                val threadId = coroutineScope {
                    val replies = List(2) { async { submit(body) } }.map { it.await() }
                    replies.forEach { assertEquals(HttpStatusCode.Accepted, it.status) }
                    val receipts = replies.map { it.jsonBody() }
                    assertEquals(receipts.first(), receipts.last())
                    assertEquals(listOf("threadId"), receipts.first().fieldNames().asSequence().toList())
                    receipts.first()["threadId"].asText()
                }
                val status = restGet("/v1/chats/$lazyChat/threads/$threadId?clientType=backend")
                assertEquals(HttpStatusCode.OK, status.status)
                val otherUser = UUID.randomUUID().toString()
                val resultPath = "/v1/chats/$lazyChat/result"
                for ((userId, token) in listOf(otherUser to REST_TEST_PROXY_TOKEN, user to secondToken)) {
                    val threads = restGet("/v1/threads?scope=all", userId, token)
                    assertEquals(HttpStatusCode.OK, threads.status)
                    assertTrue(threads.jsonBody()["items"].isEmpty)
                    val hidden = restGet(resultPath, userId, token)
                    assertEquals(HttpStatusCode.NotFound, hidden.status)
                    assertEquals("not_found", hidden.jsonBody()["error"].asText())
                }
                assertEquals(HttpStatusCode.Unauthorized, client.get(resultPath).status)
                assertEquals(HttpStatusCode.NotFound, submit(body, secondToken).status)
                assertEquals(HttpStatusCode.NoContent, restGet(resultPath).status)
                val conflict = submit(body.replace("castle", "lake"))
                assertEquals(HttpStatusCode.Conflict, conflict.status)
                assertEquals("idempotency_conflict", conflict.jsonBody()["error"].asText())
                model.awaitPrompt("Continue the story")
                val expected = listOf("Once upon a time", "There was a castle.", "Continue the story")
                assertEquals(expected, model.requests.single().messages.map { it.content }.filter { it in expected })
                withTableLocked("agent_events", "share") {
                    model.release()
                    awaitLockWait("agent_events")
                    val result = restGet(resultPath)
                    assertEquals(HttpStatusCode.OK, result.status)
                    assertTrue(result.jsonBody()["text"].asText().isNotBlank())
                }
                // Polling-only results stay out of the queue even after the integration enables a webhook.
                assertNull(backend.dependencies.clientDelivery.claim(integrations.keys))
            } finally {
                model.release()
            }
        }
    }
}

private const val REST_TEST_PROXY_TOKEN = "test-rest-client-token"
