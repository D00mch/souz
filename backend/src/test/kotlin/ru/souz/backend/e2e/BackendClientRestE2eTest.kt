package ru.souz.backend.e2e

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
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

class BackendClientRestE2eTest {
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
