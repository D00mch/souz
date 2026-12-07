package ru.souz.backend.e2e

import com.fasterxml.jackson.databind.node.ObjectNode
import com.sun.net.httpserver.HttpServer
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import java.net.InetSocketAddress
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout
import ru.souz.backend.client.ClientRestIntegration
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.personality.PERSONALITY_SYNC_COMMAND
import ru.souz.llms.restJsonMapper

class BackendOrionRestE2eTest {
    @Test
    fun `a continuation inherits tool delivery and rejects a different mode`() =
        backendE2eTest(
            "e2e_rest_pinned_delivery",
            llm = E2eLlmApi().apply { pauseUntilReleased() },
            configureApp = { config ->
                config.copy(orionRest = config.orionRest.copy(
                    integrations = mapOf("client" to ClientRestIntegration(
                        proxyToken = "integration-proxy",
                        outboundToken = "callback-token",
                        deliveryMcpUrl = "http://127.0.0.1:49102/mcp",
                    )),
                ))
            },
        ) {
            val user = UUID.randomUUID().toString()
            val created = client.post(BackendHttpRoutes.CHATS) {
                trusted(user, "integration-proxy")
                jsonBody("""{"userId":"$user","requestId":"create","clientType":"backend"}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val chat = created.jsonBody()["chat"]["id"].asText()
            suspend fun submit(id: String, thread: String? = null, mode: String? = null) =
                client.post("/v1/chats/$chat/turns") {
                    trusted(user, "integration-proxy")
                    val body = json.readTree(messageFrame(chat, user, id, thread, id, "device")) as ObjectNode
                    body.remove(listOf("kind", "chatId"))
                    if (mode != null) (body["payload"] as ObjectNode).put("deliveryMode", mode)
                    jsonBody(body.toString())
                }

            try {
                val first = submit("first", mode = "tool")
                assertEquals(HttpStatusCode.Accepted, first.status)
                val thread = first.jsonBody()["thread"]["id"].asText()
                val changed = submit("second", thread, "event")
                assertEquals(HttpStatusCode.Conflict, changed.status)
                val continuation = submit("second", thread)
                assertEquals(HttpStatusCode.Accepted, continuation.status)
                assertEquals(thread, continuation.jsonBody()["thread"]["id"].asText())
                val threadId = UUID.fromString(thread)
                sql { db ->
                    db.prepareStatement("update orion_turn_deliveries set destination_set_at = now() + interval '1 minute' where thread_id = ?").use {
                        it.setObject(1, threadId)
                        assertEquals(1, it.executeUpdate())
                    }
                }
                val delivery = checkNotNull(backend.dependencies.orionDelivery)
                assertNull(delivery.binding(threadId, Instant.now()))
                val binding = checkNotNull(delivery.toolBinding(UUID.fromString(chat), threadId))
                assertEquals(true, binding.active)
                assertEquals("second", binding.requestId)
                val replay = submit("second", thread, "tool")
                assertEquals(HttpStatusCode.Accepted, replay.status)
                assertEquals(true, replay.jsonBody()["duplicate"].asBoolean())
                assertEquals(HttpStatusCode.Conflict, submit("second", thread, "event").status)
            } finally {
                llm.release()
            }
        }

    @Test
    fun `REST integrations isolate access and replay the final for the submitted device`() =
        backendE2eTest(
            "e2e_client_rest_integrations",
            configureApp = { config ->
                config.copy(orionRest = config.orionRest.copy(integrations = mapOf(
                    "first-client" to ClientRestIntegration(proxyToken = "first-proxy"),
                    "second-client" to ClientRestIntegration(proxyToken = "second-proxy"),
                )))
            },
        ) {
            val userId = UUID.randomUUID().toString()
            val headerUserId = userId.uppercase()
            val create = """{"userId":"$userId","requestId":"create-1","clientType":"backend","parameters":{"orionDeviceId":"original-device"}}"""
            suspend fun createChat(token: String): Pair<HttpStatusCode, String> {
                val response = client.post(BackendHttpRoutes.CHATS) {
                    trusted(headerUserId, token)
                    jsonBody(create)
                }
                return response.status to response.jsonBody().path("chat").path("id").asText()
            }
            val receipts = coroutineScope { List(2) { async { createChat("first-proxy") } }.awaitAll() }
            assertEquals(setOf(HttpStatusCode.Created, HttpStatusCode.OK), receipts.map { it.first }.toSet())
            val chatId = receipts.map { it.second }.distinct().single()
            val (secondStatus, secondChatId) = createChat("second-proxy")
            assertEquals(HttpStatusCode.Created, secondStatus)
            assertNotEquals(chatId, secondChatId)
            val command = json.readTree(messageFrame(chatId, userId, "turn-1", text = "Continue the story")) as ObjectNode
            val payload = command.path("payload") as ObjectNode
            (payload.path("device") as ObjectNode).put("deviceId", "next-device")
            command.remove(listOf("kind", "chatId"))
            payload.put("deliveryMode", "tool")
            val unsupported = client.post("/v1/chats/$chatId/turns") {
                trusted(headerUserId, "first-proxy")
                jsonBody(command.toString())
            }
            assertEquals(HttpStatusCode.BadRequest, unsupported.status)
            assertEquals("invalid_request", unsupported.jsonBody().path("error").path("code").asText())
            payload.remove("deliveryMode")
            val invalidUser = "not-a-client-uuid"
            val invalidIdentity = client.post("/v1/chats/$chatId/turns") {
                trusted(invalidUser, "first-proxy")
                jsonBody(command.toString())
            }
            assertEquals(HttpStatusCode.Unauthorized, invalidIdentity.status)
            sql { connection ->
                connection.prepareStatement("select count(*) from users where id = ?").use {
                    it.setString(1, invalidUser)
                    it.executeQuery().use { rows -> rows.next(); assertEquals(0, rows.getInt(1)) }
                }
            }
            (payload.path("device") as ObjectNode).put("deviceId", "next\ndevice")
            val invalidDevice = client.post("/v1/chats/$chatId/turns") {
                trusted(headerUserId, "first-proxy")
                jsonBody(command.toString())
            }
            assertEquals(HttpStatusCode.BadRequest, invalidDevice.status)
            (payload.path("device") as ObjectNode).put("deviceId", "next-device")
            command.put("requestId", "turn\n1")
            val invalidRequest = client.post("/v1/chats/$chatId/turns") {
                trusted(headerUserId, "first-proxy")
                jsonBody(command.toString())
            }
            assertEquals(HttpStatusCode.BadRequest, invalidRequest.status)
            command.put("requestId", "turn-1")
            val accepted = client.post("/v1/chats/$chatId/turns") {
                trusted(headerUserId, "first-proxy")
                jsonBody(command.toString())
            }
            assertEquals(HttpStatusCode.Accepted, accepted.status)
            val threadId = accepted.jsonBody().path("thread").path("id").asText()
            val resultPath = "/v1/chats/$chatId/threads/$threadId/result"
            val eventsPath = "/v1/chats/$chatId/events?afterSeq=0"
            val status = client.get("/v1/chats/$chatId/threads/$threadId?clientType=backend") {
                trusted(headerUserId, "first-proxy")
            }
            assertEquals(HttpStatusCode.OK, status.status)
            withPeerBackend { peer ->
                val result = eventually("terminal result read by peer") {
                    val response = peer.client.get(resultPath) { trusted(headerUserId, "first-proxy") }
                    if (response.status == HttpStatusCode.OK) response.jsonBody() else null
                }
                assertEquals("next-device", result.path("deviceId").asText())
                // A worker configured with a webhook later cannot claim this polling-only result.
                assertNull(checkNotNull(peer.backend.dependencies.orionDelivery).claim(setOf("first-client")))
                assertEquals(HttpStatusCode.NotFound, peer.client.get(resultPath) { trusted(headerUserId, "second-proxy") }.status)
                assertEquals(HttpStatusCode.NotFound, peer.client.get(eventsPath) { trusted(headerUserId, "second-proxy") }.status)
                val terminal = eventually("initial replay event") {
                    val events = peer.client.get(eventsPath) { trusted(headerUserId, "first-proxy") }.jsonBody().path("items")
                    events.singleOrNull { it.path("type").asText() == "thread.completed" }
                }
                sql { connection ->
                    connection.prepareStatement("delete from agent_events where execution_id = ? and type = 'thread.completed'").use {
                        it.setObject(1, UUID.fromString(threadId))
                        assertEquals(1, it.executeUpdate())
                    }
                }
                peer.backend.recoverClientThreads()
                peer.backend.recoverClientThreads()
                val replay = peer.client.get(eventsPath) { trusted(headerUserId, "first-proxy") }.jsonBody().path("items")
                    .single { it.path("type").asText() == "thread.completed" }
                assertEquals(terminal.path("payload"), replay.path("payload"))
            }
        }

    @Test
    fun `REST client receives personality on subscribe before any turn exists`() {
        val called = CompletableDeferred<Triple<String, String?, String?>>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/mcp") { exchange ->
            exchange.use {
                if (it.requestMethod != "POST") {
                    it.sendResponseHeaders(405, -1)
                    return@use
                }
                val request = restJsonMapper.readTree(it.requestBody)
                val result: Any = when (request.path("method").asText()) {
                    "initialize" -> mapOf(
                        "protocolVersion" to request.path("params").path("protocolVersion").asText(),
                        "capabilities" to mapOf("tools" to emptyMap<String, Any>()),
                        "serverInfo" to mapOf("name" to "test-client", "version" to "1"),
                    )
                    "tools/list" -> mapOf("tools" to emptyList<Any>())
                    "tools/call" -> {
                        val params = request.path("params")
                        called.complete(Triple(params.path("name").asText(), it.requestHeaders.getFirst("X-Orion-Device-Id"),
                            it.requestHeaders.getFirst("X-Orion-Request-Id")))
                        mapOf("content" to emptyList<Any>(), "structuredContent" to mapOf(
                            "status" to "succeeded",
                            "result" to mapOf("revision" to params.path("arguments").path("revision").asLong(), "outcome" to "applied"),
                        ))
                    }
                    else -> {
                        it.sendResponseHeaders(202, -1)
                        return@use
                    }
                }
                val reply = restJsonMapper.writeValueAsBytes(mapOf("jsonrpc" to "2.0", "id" to request["id"], "result" to result))
                it.responseHeaders.set("Content-Type", "application/json")
                it.sendResponseHeaders(200, reply.size.toLong())
                it.responseBody.write(reply)
            }
        }
        server.start()
        try {
            backendE2eTest(
                "e2e_client_rest_personality",
                configureApp = { config ->
                    config.copy(orionRest = config.orionRest.copy(
                        serviceToken = "test-outbound",
                        toolMcpUrl = "http://127.0.0.1:${server.address.port}/mcp",
                    ))
                },
            ) {
                val userId = UUID.randomUUID().toString()
                val created = client.post(BackendHttpRoutes.CHATS) {
                    trusted(userId)
                    jsonBody("""{"userId":"$userId","requestId":"create-1","clientType":"backend",
                        "parameters":{"orionDeviceId":"living-room"},"tools":${clientToolsJson(PERSONALITY_SYNC_COMMAND)}}""")
                }
                assertEquals(HttpStatusCode.Created, created.status)
                val chatId = created.jsonBody().path("chat").path("id").asText()
                webSocketClient().use { socket ->
                    val session = socket.webSocketSession("/v1/chats/$chatId/ws?clientType=backend") { trusted(userId) }
                    try {
                        val (name, device, requestId) = withTimeout(10_000) { called.await() }
                        assertEquals(PERSONALITY_SYNC_COMMAND, name)
                        assertEquals("living-room", device)
                        assertNull(requestId)
                        assertEquals(0, llm.requests.size)
                    } finally {
                        session.close()
                    }
                }
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `REST history and submission share a receipt with WebSocket replay`() =
        backendE2eTest("e2e_orion_rest_receipt") {
            val userId = UUID.randomUUID().toString()
            val deviceId = "history-device"
            val created = client.post(BackendHttpRoutes.CHATS) {
                trusted(userId)
                jsonBody("""{"userId":"$userId","requestId":"create-1","clientType":"backend","parameters":{"orionDeviceId":"$deviceId"}}""")
            }
            assertEquals(HttpStatusCode.Created, created.status)
            val chatId = created.jsonBody().path("chat").path("id").asText()
            val legacyId = UUID.randomUUID()
            sql { connection ->
                // Previous replicas still read and insert using the original column.
                connection.prepareStatement("""
                    insert into chats (id, user_id, client_type, request_id, payload_hash, archived, created_at, updated_at, orion_device_id)
                    select ?, user_id, client_type, 'old-replica', payload_hash, archived, created_at, updated_at, orion_device_id
                    from chats where id = ?
                    returning orion_device_id
                """.trimIndent()).use { statement ->
                    statement.setObject(1, legacyId)
                    statement.setObject(2, UUID.fromString(chatId))
                    statement.executeQuery().use { rows ->
                        check(rows.next())
                        assertEquals(deviceId, rows.getString(1))
                    }
                }
            }
            val legacyChat = checkNotNull(backend.chatRepository.getById(legacyId))
            assertEquals("legacy", legacyChat.clientIntegrationId)
            assertEquals(deviceId, legacyChat.lastClientDeviceId)
            val command = json.readTree(messageFrame(chatId, userId, "turn-1", text = "Continue the story")) as ObjectNode
            val history = (command.path("payload") as ObjectNode).putArray("history")
            history.add(json.readTree(historyFrame(chatId, "history-1", "user", "Once upon a time")).path("payload"))
            history.add(json.readTree(historyFrame(chatId, "history-2", "assistant", "There was a castle")).path("payload"))
            val rest = command.deepCopy().apply { remove(listOf("kind", "chatId")) }
            val accepted = client.post("/v1/chats/$chatId/turns") {
                trusted(userId)
                jsonBody(rest.toString())
            }
            assertEquals(HttpStatusCode.Accepted, accepted.status)
            val receipt = accepted.jsonBody() as ObjectNode
            val threadId = receipt.path("thread").path("id").asText()

            webSocketClient().use { socket ->
                val session = socket.webSocketSession("${BackendHttpRoutes.WS}?clientType=backend") { trusted(userId) }
                try {
                    session.send(Frame.Text(command.toString()))
                    val duplicate = readJson(session)
                    assertEquals(receipt.deepCopy().put("duplicate", true), duplicate)
                    (history[1].path("content") as ObjectNode).put("text", "There was a lake")
                    session.send(Frame.Text(command.toString()))
                    var conflict = readJson(session)
                    while (conflict.path("kind").asText() != "ack") conflict = readJson(session)
                    assertEquals("idempotency_conflict", conflict.path("error").path("code").asText())
                } finally {
                    session.close()
                }
            }

            val result = eventually("published terminal result") {
                val response = client.get("/v1/chats/$chatId/threads/$threadId/result") { trusted(userId) }
                if (response.status == HttpStatusCode.OK) response.jsonBody() else null
            }
            assertEquals("thread.completed", result.path("type").asText())
            assertEquals("$threadId:final", result.path("eventId").asText())
            val expectedInput = listOf("Once upon a time", "There was a castle", "Continue the story")
            val messages = llm.requests.single().messages.map { it.content }.filter { it in expectedInput }
            assertEquals(expectedInput, messages)
            assertEquals(HttpStatusCode.NotFound, client.get("/v1/chats/$chatId/threads/$threadId/result") {
                trusted(UUID.randomUUID().toString())
            }.status)
        }
}
