package ru.souz.backend.e2e

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.backend.client.ClientRestIntegration
import ru.souz.backend.client.ClientRestTransportConfig
import ru.souz.jobs.CreateJobRequest
import ru.souz.jobs.JobSchedule
import ru.souz.llms.restJsonMapper

class BackendClientRestE2eTest {
    @Test
    fun `scheduled tasks are owner scoped and filtered before paging`() {
        val clients = mapOf("test" to ClientRestIntegration(REST_TEST_PROXY_TOKEN))
        backendE2eTest("rest_schedules", configureApp = { it.copy(clientRest = ClientRestTransportConfig(clients)) }) {
            val owner = UUID.randomUUID().toString()
            val tasks = backend.jobService
            val once = CreateJobRequest("Reminder", restJsonMapper.createObjectNode().put("prompt", "Private instruction"),
                JobSchedule.Once(Instant.now().plusSeconds(3600)))
            val reminder = tasks.createJob(owner, once)
            val weekly = tasks.createJob(owner, once.copy(schedule = JobSchedule.Cron("0 9 * * 1", "Europe/Moscow")))
            val cancelled = tasks.createJob(owner, once)
            tasks.cancelJob(owner, cancelled.id)
            tasks.createJob(UUID.randomUUID().toString(), once)

            val path = "/v1/scheduled-tasks"
            suspend fun list(query: String = "") = client.get(path + query) { trusted(owner, token = REST_TEST_PROXY_TOKEN) }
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
    fun `REST cancellation finishes a thread waiting for an option`() {
        val integrations = mapOf("test" to ClientRestIntegration(REST_TEST_PROXY_TOKEN))
        backendE2eTest(
            "rest_cancel_option",
            featureFlags = BackendFeatureFlags(options = true),
            turnRunnerOverride = ScriptedOptionTurnRunner(),
            configureApp = { it.copy(clientRest = ClientRestTransportConfig(integrations)) },
        ) {
            val user = UUID.randomUUID().toString()
            val created = client.post("/v1/chats") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
                header("Idempotency-Key", UUID.randomUUID().toString())
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val chat = created.jsonBody()["chatId"].asText()
            val turn = UUID.randomUUID()
            suspend fun submit(id: UUID) = client.post("/v1/chats/$chat/turns") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
                jsonBody("""{"turnId":"$id","deviceId":"device","text":"Pick an option"}""")
            }
            val submitted = submit(turn)
            assertEquals(HttpStatusCode.Accepted, submitted.status)
            val thread = UUID.fromString(submitted.jsonBody()["threadId"].asText())
            backend.awaitExecution(thread)
            assertEquals("waiting_option", backend.executionRepository.get(user, thread)?.status?.value)
            val activeOnly = client.get("/v1/threads?scope=active") { trusted(user, token = REST_TEST_PROXY_TOKEN) }
            assertEquals(HttpStatusCode.OK, activeOnly.status)
            assertEquals(listOf(thread.toString()), activeOnly.jsonBody()["items"].map { it["threadId"].asText() })

            val retryId = UUID.randomUUID()
            assertEquals(HttpStatusCode.ServiceUnavailable, submit(retryId).status)
            val cancel = client.post("/v1/chats/$chat/threads/$thread/cancel") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
            }
            assertEquals(HttpStatusCode.NoContent, cancel.status)
            val result = client.get("/v1/chats/$chat/turns/$turn/result") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
            }
            assertEquals(HttpStatusCode.OK, result.status)
            assertEquals("thread_cancelled", result.jsonBody()["error"].asText())

            val followUp = submit(retryId)
            assertEquals(HttpStatusCode.Accepted, followUp.status)
            val latest = followUp.jsonBody()["threadId"].asText()
            val first = client.get("/v1/threads?limit=1") { trusted(user, token = REST_TEST_PROXY_TOKEN) }
            assertEquals(HttpStatusCode.OK, first.status)
            val page = first.jsonBody()
            assertEquals(listOf(latest), page["items"].map { it["threadId"].asText() })
            val second = client.get("/v1/threads?limit=1") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
                parameter("cursor", page["nextCursor"].asText())
            }
            assertEquals(HttpStatusCode.OK, second.status)
            assertEquals(listOf(thread.toString()), second.jsonBody()["items"].map { it["threadId"].asText() })
            assertEquals(HttpStatusCode.BadRequest, client.get("/v1/threads?scope=invalid") {
                trusted(user, token = REST_TEST_PROXY_TOKEN)
            }.status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/threads").status)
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
            configureApp = { it.copy(clientRest = ClientRestTransportConfig(integrations)) },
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
                assertTrue(chatId != otherChat.jsonBody()["chatId"].asText())
                val turnId = UUID.randomUUID().toString()
                val body = """
                    {"turnId":"$turnId","deviceId":"living-room","text":"Continue the story",
                     "deviceType":"smart_speaker","capabilities":["speech"],"source":"voice",
                     "history":[{"role":"user","text":"Once upon a time"},{"role":"assistant","text":"There was a castle."}]}
                """.trimIndent()
                suspend fun submit(input: String) = client.post(turnPath(chatId)) { trusted(user, token = REST_TEST_PROXY_TOKEN); jsonBody(input) }
                val threadId = coroutineScope {
                    val replies = List(2) { async { submit(body) } }.map { it.await() }
                    replies.forEach { assertEquals(HttpStatusCode.Accepted, it.status) }
                    val receipts = replies.map { it.jsonBody() }
                    assertEquals(receipts.first(), receipts.last())
                    assertEquals(listOf("threadId"), receipts.first().fieldNames().asSequence().toList())
                    receipts.first()["threadId"].asText()
                }
                val status = client.get("/v1/chats/$chatId/threads/$threadId?clientType=backend") { trusted(user, token = REST_TEST_PROXY_TOKEN) }
                assertEquals(HttpStatusCode.OK, status.status)
                val otherIntegration = client.get("/v1/threads?scope=all") { trusted(user, token = secondToken) }
                assertEquals(HttpStatusCode.OK, otherIntegration.status)
                assertTrue(otherIntegration.jsonBody()["items"].isEmpty)
                val otherUser = client.get("/v1/threads?scope=all") {
                    trusted(UUID.randomUUID().toString(), token = REST_TEST_PROXY_TOKEN)
                }
                assertEquals(HttpStatusCode.OK, otherUser.status)
                assertTrue(otherUser.jsonBody()["items"].isEmpty)
                val resultPath = "${turnPath(chatId)}/$turnId/result"
                assertEquals(HttpStatusCode.Unauthorized, client.get(resultPath).status)
                assertEquals(HttpStatusCode.NotFound, client.get(resultPath) { trusted(UUID.randomUUID().toString(), token = REST_TEST_PROXY_TOKEN) }.status)
                assertEquals(HttpStatusCode.NotFound, client.get(resultPath) { trusted(user, token = secondToken) }.status)
                assertEquals(HttpStatusCode.NotFound, client.post(turnPath(chatId)) {
                    trusted(user, token = secondToken)
                    jsonBody(body)
                }.status)
                assertEquals(HttpStatusCode.NoContent, client.get(resultPath) { trusted(user, token = REST_TEST_PROXY_TOKEN) }.status)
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
                // Polling-only results stay out of the queue even after the integration enables a webhook.
                assertNull(backend.dependencies.clientDelivery.claim(integrations.keys))
            } finally {
                model.release()
            }
        }
    }
}

private const val REST_TEST_PROXY_TOKEN = "test-rest-client-token"
