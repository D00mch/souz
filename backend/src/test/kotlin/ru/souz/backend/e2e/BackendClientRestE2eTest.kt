package ru.souz.backend.e2e

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import ru.souz.backend.attachments.AttachmentClock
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
    private val webhook = ClientRestIntegration(REST_TEST_PROXY_TOKEN, "http://127.0.0.1:49102/events")

    private suspend fun BackendE2eScope.restGet(path: String, userId: String = user, token: String = REST_TEST_PROXY_TOKEN) =
        client.get(path) { trusted(userId, token) }

    private suspend fun BackendE2eScope.write(
        path: String, body: String? = null, key: UUID? = UUID.randomUUID(), token: String = REST_TEST_PROXY_TOKEN,
    ) = client.post(path) {
        trusted(user, token)
        if (key != null) header("Idempotency-Key", key.toString())
        if (body != null) jsonBody(body)
    }

    private suspend fun BackendE2eScope.createChat(
        key: UUID = UUID.randomUUID(), token: String = REST_TEST_PROXY_TOKEN, expected: HttpStatusCode = HttpStatusCode.Created,
    ): UUID = UUID.fromString(write("/v1/chats", key = key, token = token).jsonBody(expected)["chatId"].asText())

    private fun turnBody(text: String) = """{"deviceId":"device","deviceType":"SBERBOOM_AURA","text":"$text"}"""

    private suspend fun BackendE2eScope.submit(chat: UUID, text: String, key: UUID = UUID.randomUUID()): UUID {
        val receipt = write("/v1/chats/$chat/turns", turnBody(text), key).jsonBody(HttpStatusCode.Accepted)
        return UUID.fromString(receipt["threadId"].asText())
    }

    private suspend fun BackendE2eScope.withRunningTurn(chat: UUID, text: String, block: suspend (UUID) -> Unit): UUID {
        llm.pausePromptUntilReleased(text)
        try {
            val thread = submit(chat, text)
            llm.awaitPrompt(text)
            block(thread)
            return thread
        } finally {
            llm.releasePrompt(text)
        }
    }

    @Test
    fun `a REST turn ignores thousands of unrelated catalogues and malformed legacy tools`() =
        backendE2eTest("rest_catalogue_history", configureApp = { it.copy(clientRest = clients) }) {
            val empty = createChat()
            val tools = clientToolsJson("device.status", "device.volume").replace("Invoke ", "a".repeat(14_000))
            val seed = write("/v1/chats", """{"tools":$tools}""")
            seedDisconnectedCatalogues(seed.jsonBody(HttpStatusCode.Created)["chatId"].asText())

            // Only named live channels can contribute stored tools, even within the same integration.
            val selected = backend.chatRepository.clientToolCatalogues(user, listOf(empty))
            assertEquals(empty, selected.single().channel.id)
            assertTrue(selected.single().tools.isEmpty())
            backend.awaitExecution(submit(empty, "hello"))
            val result = restGet("/v1/chats/$empty/result").jsonBody(HttpStatusCode.OK)
            assertTrue(result["text"].asText().isNotBlank())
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
            withRunningTurn(chat, "unfinished") { thread ->
                backend.sql { connection ->
                    connection.prepareStatement("update agent_executions set runtime_lease_until = now() - interval '1 minute' where id = ?").use {
                        it.setObject(1, thread)
                        assertEquals(1, it.executeUpdate())
                    }
                }
                backend.recoverClientThreads()
                assertEquals("thread_failed", restGet("/v1/chats/$chat/result").jsonBody()["error"].asText())
            }
        }

    @Test
    fun `only unclaimed finals can be replaced and a retry blocks later deliveries for the same chat`() {
        val config = ClientRestTransportConfig(mapOf("test" to webhook))
        backendE2eTest("rest_outbox", configureApp = { it.copy(clientRest = config) }) {
            val chat = UUID.randomUUID()
            // The harness leaves the webhook worker stopped so we can claim deliveries deterministically.
            val queue = backend.dependencies.clientDelivery
            suspend fun claimNext() = queue.claim(config.integrations.keys)

            backend.awaitExecution(submit(chat, "first"))
            val second = submit(chat, "second")
            backend.awaitExecution(second)
            val claim = checkNotNull(claimNext())
            assertEquals(second, claim.threadId)
            assertEquals(chat, claim.event.chatId)

            val third = withRunningTurn(chat, "third") {
                assertEquals(HttpStatusCode.NoContent, restGet("/v1/chats/$chat/result").status)
            }
            backend.awaitExecution(third)
            assertNull(claimNext())
            queue.settle(claim, 0)
            val retry = checkNotNull(claimNext())
            assertEquals(claim.copy(attempt = 2), retry)
            queue.settle(retry, null)
            val last = checkNotNull(claimNext())
            assertEquals(third, last.threadId)
            assertTrue(claim.deliveryKey != last.deliveryKey)
            assertEquals(restGet("/v1/chats/$chat/result").jsonBody(HttpStatusCode.OK)["text"].asText(), last.event.text)
        }
    }

    @Test
    fun `a REST skill enforces Atlas response limits and rechecks access before dispatch`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val origin = "http://127.0.0.1:${server.address.port}"
        val version = UUID.randomUUID()
        val calls = CopyOnWriteArrayList<String>()
        val clock = AttachmentClock(Instant.now())
        val releaseBody = CountDownLatch(1)
        val limit = 4 * 1024 * 1024
        val snapshot = """
            {"generation":1,"record":{"registry":{"id":"speaker","format":"app-catalog.project","revision":"1"},
             "content":{"applications":[{"appVersions":[{"app_version_id":"$version","backend":{"executor_type":"orion_http",
              "config":{"app_info":{},"adapters":{"clock":{"http":{"endpoint":"$origin/time","timeout":"30s"}}}}}}]}],
             "speaker":{"functions":[{"registry":{"format":"gigachat.signature","speaker":{"route":{"skill":"clock"}}},
              "app_version_id":"$version","content":{"name":"get_time","description":"Clock","parameters":{"type":"object"}}}]}}}}
        """.trimIndent()
        val stopped = """{"generation":2,"stopped":true}"""
        val catalogues = listOf(snapshot.padEnd(limit), stopped.padEnd(limit + 1), snapshot).iterator()
        val grants = listOf(snapshot.padEnd(64 * 1024), stopped, snapshot.padEnd(64 * 1024 + 1), snapshot).iterator()
        server.createContext("/v1/environments/ift/apps/speaker") { exchange ->
            val access = exchange.requestURI.query == "access_only=true"
            check(exchange.requestHeaders.getFirst("Authorization") == "Bearer test-atlas")
            calls.add(if (access) "access" else "snapshot")
            val data = if (access) grants.next() else catalogues.next()
            exchange.sendResponseHeaders(200, data.length.toLong())
            exchange.responseBody.use { it.write(data.encodeToByteArray()) }
        }
        server.createContext("/time") { exchange ->
            check(exchange.requestHeaders.getFirst("Authorization") == null)
            val request = restJsonMapper.readTree(exchange.requestBody)
            check(request["messageName"].asText() == "MESSAGE_TO_SKILL")
            check(request.at("/payload/function_call/name").asText() == "get_time")
            check(request.at("/payload/device/deviceId").asText() == "device")
            val overflow = "call" in calls
            calls.add("call")
            val body = """{"messageName":"DATA_FOR_GIGACHAT","messageId":${request["messageId"]},
                "sessionId":${request["sessionId"]},"uuid":${request["uuid"]},
                "payload":{"function_result":{"name":"get_time","content":"15:30"}}}""".padEnd(limit).encodeToByteArray()
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { out ->
                out.write(body)
                if (overflow) {
                    out.write(' '.code)
                    out.flush()
                    releaseBody.await()
                }
            }
        }
        server.start()
        try {
            val config = ClientRestTransportConfig(mapOf("test" to ClientRestIntegration(REST_TEST_PROXY_TOKEN, atlasProject = "speaker")),
                atlas = AtlasToolCatalogConfig(origin, "ift", "test-atlas"))
            backendE2eTest("rest_atlas", clock = clock, configureApp = { it.copy(clientRest = config) }) {
                llm.requestSkill("get_time", emptyMap())
                suspend fun turn(expected: String, vararg requests: String) {
                    val start = calls.size
                    backend.awaitExecution(submit(UUID.randomUUID(), "time"))
                    assertEquals(requests.toList(), calls.drop(start))
                    assertContains(llm.requests.last().messages.last { it.name == "RunSkillCommand" }.content, expected)
                }

                turn("15:30", "snapshot", "access", "call")
                turn("tool_unavailable", "access")
                clock.now = clock.now.plusSeconds(30)
                turn("client_tool_failed", "snapshot", "access") // Stale route survives, oversized access blocks dispatch.
                clock.now = clock.now.plusSeconds(2)
                // The chunked overflow must fail before EOF and the skill's 30-second timeout.
                withTimeout(10.seconds) { turn("client_tool_failed", "snapshot", "access", "call") }
            }
        } finally {
            releaseBody.countDown()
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
            val path = "/v1/chats/$chat/turns"
            val key = UUID.randomUUID()
            fun followUp(id: UUID) = """{"threadId":"$id","deviceId":"device","deviceType":"speaker","text":"second"}"""
            val thread = withRunningTurn(chat, "first") { id ->
                // With no advertised origin the peer cannot forward or consume the key.
                withPeerBackend { peer ->
                    assertEquals(HttpStatusCode.ServiceUnavailable, peer.write(path, followUp(id), key).status)
                }
                val accepted = write(path, followUp(id), key).jsonBody(HttpStatusCode.Accepted)
                assertEquals(id.toString(), accepted["threadId"].asText())
            }
            backend.awaitExecution(thread)
            val replay = write(path, followUp(thread), key).jsonBody(HttpStatusCode.Accepted)
            assertEquals(thread.toString(), replay["threadId"].asText())
            val closed = write(path, followUp(thread)).jsonBody(HttpStatusCode.Conflict)
            assertEquals("thread_closed", closed["error"].asText())
        }

    @Test
    fun `REST cancellation finishes a thread waiting for an option`() {
        backendE2eTest(
            "rest_cancel_option",
            featureFlags = BackendFeatureFlags(options = true),
            turnRunnerOverride = ScriptedOptionTurnRunner(),
            configureApp = { it.copy(clientRest = clients) },
        ) {
            val chat = createChat()
            val path = "/v1/chats/$chat"
            val text = "Pick an option"
            val thread = submit(chat, text)
            backend.awaitExecution(thread)
            assertEquals("waiting_option", backend.executionRepository.get(user, thread)?.status?.value)
            val active = restGet("/v1/threads?scope=active").jsonBody(HttpStatusCode.OK)
            assertEquals(listOf(thread.toString()), active["items"].map { it["threadId"].asText() })

            val retryId = UUID.randomUUID()
            val unavailable = write("$path/turns", turnBody(text), retryId).jsonBody(HttpStatusCode.ServiceUnavailable)
            assertEquals("thread_unavailable", unavailable["error"].asText())
            assertEquals(HttpStatusCode.NoContent, write("$path/threads/$thread/cancel", key = null).status)
            val result = restGet("$path/result").jsonBody(HttpStatusCode.OK)
            assertEquals("thread_cancelled", result["error"].asText())

            val latest = submit(chat, text, retryId)
            val page = restGet("/v1/threads?limit=1").jsonBody(HttpStatusCode.OK)
            assertEquals(listOf(latest.toString()), page["items"].map { it["threadId"].asText() })
            val second = restGet("/v1/threads?limit=1&cursor=${page["nextCursor"].asText()}").jsonBody(HttpStatusCode.OK)
            assertEquals(listOf(thread.toString()), second["items"].map { it["threadId"].asText() })
            val invalid = restGet("/v1/threads?scope=invalid").jsonBody(HttpStatusCode.BadRequest)
            assertEquals("invalid_request", invalid["error"].asText())
            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/threads").status)
        }
    }

    @Test
    fun `REST replay preserves the thread and the ordered admitted history`() {
        val secondToken = "second-test-proxy"
        val integrations = clients.integrations + ("second-client" to webhook.copy(proxyToken = secondToken))
        val config = ClientRestTransportConfig(integrations)
        backendE2eTest("client_rest_e2e", configureApp = { it.copy(clientRest = config) }) {
            val key = UUID.randomUUID()
            val chatId = createChat(key)
            assertEquals(chatId, createChat(key, expected = HttpStatusCode.OK))
            assertTrue(chatId != createChat(key, secondToken))

            val path = "/v1/chats/${UUID.randomUUID()}"
            val turns = "$path/turns"
            val turnKey = UUID.randomUUID()
            llm.pauseUntilReleased()
            try {
                val body = """
                    {"deviceId":"living-room","text":"Continue the story",
                     "deviceType":"smart_speaker","capabilities":["speech"],"source":"voice",
                     "history":[{"role":"user","text":"Once upon a time"},{"role":"assistant","text":"There was a castle."}]}
                """.trimIndent()
                val (receipt, duplicate) = coroutineScope {
                    List(2) { async { write(turns, body, turnKey).jsonBody(HttpStatusCode.Accepted) } }.awaitAll()
                }
                assertEquals(receipt, duplicate)
                assertEquals(listOf("threadId"), receipt.fieldNames().asSequence().toList())
                val threadId = receipt["threadId"].asText()
                assertEquals(HttpStatusCode.OK, restGet("$path/threads/$threadId?clientType=backend").status)

                val otherUser = UUID.randomUUID().toString()
                val resultPath = "$path/result"
                for ((userId, token) in listOf(otherUser to REST_TEST_PROXY_TOKEN, user to secondToken)) {
                    val threads = restGet("/v1/threads?scope=all", userId, token).jsonBody(HttpStatusCode.OK)
                    assertTrue(threads["items"].isEmpty)
                    val hidden = restGet(resultPath, userId, token).jsonBody(HttpStatusCode.NotFound)
                    assertEquals("not_found", hidden["error"].asText())
                }
                assertEquals(HttpStatusCode.Unauthorized, client.get(resultPath).status)
                assertEquals(HttpStatusCode.NotFound, write(turns, body, turnKey, secondToken).status)
                assertEquals(HttpStatusCode.NoContent, restGet(resultPath).status)
                val conflict = write(turns, body.replace("castle", "lake"), turnKey).jsonBody(HttpStatusCode.Conflict)
                assertEquals("idempotency_conflict", conflict["error"].asText())

                llm.awaitPrompt("Continue the story")
                val expected = listOf("Once upon a time", "There was a castle.", "Continue the story")
                assertEquals(expected, llm.requests.single().messages.map { it.content }.filter { it in expected })
                withTableLocked("agent_events", "share") {
                    llm.release()
                    awaitLockWait("agent_events")
                    val result = restGet(resultPath).jsonBody(HttpStatusCode.OK)
                    assertTrue(result["text"].asText().isNotBlank())
                }
                // Polling-only results stay out of the queue even after the integration enables a webhook.
                assertNull(backend.dependencies.clientDelivery.claim(integrations.keys))
            } finally {
                llm.release()
            }
        }
    }
}

private const val REST_TEST_PROXY_TOKEN = "test-rest-client-token"
