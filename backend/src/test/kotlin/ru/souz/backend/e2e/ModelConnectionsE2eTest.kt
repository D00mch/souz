package ru.souz.backend.e2e

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.Frame
import java.net.InetSocketAddress
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import ru.souz.backend.attachments.AttachmentClock
import ru.souz.backend.config.BackendFeatureFlags
import ru.souz.backend.execution.service.METADATA_EXTERNAL_MODEL
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.http.BackendOpenApiSecurity
import ru.souz.backend.llm.withNamedLlmConfig
import ru.souz.db.AesGcmSecretCodec
import ru.souz.llms.http.ProviderHttpClients
import ru.souz.llms.http.createExternalModelClient
import ru.souz.llms.http.providerHttpClientDefaults
import ru.souz.llms.restJsonMapper

class ModelConnectionsE2eTest {
    @Test
    fun `draft checks require trusted identity and reject disallowed destinations without echoing credentials`() =
        backendE2eTest("model_egress") {
            val path = "${BackendHttpRoutes.MODEL_CONNECTIONS}/check"
            val owner = UUID.randomUUID().toString()
            fun draft(url: String) = """{"baseUrl":"$url","modelId":"demo","apiKey":"private-secret"}"""
            assertEquals(HttpStatusCode.Unauthorized, client.post(path) { jsonBody(draft("https://example.test")) }.status)
            val anonymous = client.post(path) {
                header(BackendOpenApiSecurity.PROXY_AUTH_HEADER, E2E_PROXY_TOKEN)
                jsonBody(draft("https://example.test"))
            }
            assertEquals("missing_user_identity", anonymous.jsonBody(HttpStatusCode.Unauthorized)["error"]["code"].asText())
            val urls = listOf("https://example.test?token=x", "http://example.test", "https://localhost",
                "https://127.0.0.1", "https://x@y.test", "https://example.test/v1/chat/completions",
                "https://example.test/v1/%2e%2e")
            for (url in urls) {
                val response = client.post(path) { trusted(owner); jsonBody(draft(url)) }
                assertEquals(HttpStatusCode.BadRequest, response.status, url)
                assertFalse("private-secret" in response.bodyAsText())
            }
            val malformed = client.post(path) {
                trusted(owner); jsonBody("""{"apiKey":"private-secret","modelId":null}""")
            }
            assertEquals(HttpStatusCode.BadRequest, malformed.status)
            assertFalse("private-secret" in malformed.bodyAsText())
        }

    private fun mockClients(): ProviderHttpClients {
        val http = HttpClient(MockEngine { request ->
            assertEquals("Bearer waiting-secret", request.headers["Authorization"])
            respond("""{"choices":[{"index":0,"message":{"role":"assistant","content":"answer"},"finish_reason":"stop"}]}""")
        }) { providerHttpClientDefaults() }
        return ProviderHttpClients(http, http, mcp = http, externalModels = http)
    }

    private val mockDraft = """{"baseUrl":"https://example.test","modelId":"waiting","apiKey":"waiting-secret"}"""

    @Test
    fun `checking a draft does not save it and another replica can save it without a second probe`() {
        val clock = AttachmentClock()
        val first = mockClients()
        val second = mockClients()
        backendE2eTest("model_receipt", clock = clock, mockProvider = false, providerClients = first) {
            val owner = UUID.randomUUID().toString()
            val path = BackendHttpRoutes.MODEL_CONNECTIONS
            val result = client.post("$path/check") { trusted(owner); jsonBody(mockDraft) }.jsonBody(HttpStatusCode.OK)
            assertFalse("waiting-secret" in result.toString())
            assertTrue(client.get(path) { trusted(owner) }.jsonBody()["items"].isEmpty)
            val checked = mockDraft.dropLast(1) + ""","receipt":"${result["receipt"].asText()}"}"""
            withPeerBackend(providerClients = second) { peer ->
                suspend fun reject(user: String, payload: String) {
                    val response = peer.client.post(path) { trusted(user); jsonBody(payload) }
                    assertEquals("connection_check_required", response.jsonBody(HttpStatusCode.BadRequest)["error"]["code"].asText())
                }
                reject(UUID.randomUUID().toString(), checked)
                reject(owner, checked.replace("waiting-secret", "different"))
                reject(owner, checked.replace("example.test", "other.test"))
                val item = peer.client.post(path) { trusted(owner); jsonBody(checked) }.jsonBody(HttpStatusCode.OK)
                assertFalse(item.has("receipt"))
                clock.now = clock.now.plusSeconds(301)
                reject(owner, checked)
                assertEquals(1, (first.externalModels.engine as MockEngine).requestHistory.size)
                assertTrue((second.externalModels.engine as MockEngine).requestHistory.isEmpty())
            }
        }
    }

    @Test
    fun `only the owner can manage a connection and copied ciphertext cannot be used by another owner`() =
        backendE2eTest("model_owner", mockProvider = false, providerClients = mockClients()) {
            val owner = UUID.randomUUID().toString()
            val other = UUID.randomUUID().toString()
            val path = BackendHttpRoutes.MODEL_CONNECTIONS
            val model = client.post(path) { trusted(owner); jsonBody(mockDraft) }.jsonBody(HttpStatusCode.OK)
            val item = "$path/${model["id"].asText()}"
            assertTrue(client.get(path) { trusted(other) }.jsonBody()["items"].isEmpty)
            sql { db ->
                db.createStatement().use { statement ->
                    statement.executeQuery("select encrypted_connection from user_model_connections").use { rows ->
                        assertTrue(rows.next() && AesGcmSecretCodec.isEncrypted(rows.getString(1)))
                    }
                }
            }
            assertEquals(HttpStatusCode.NotFound, client.delete(item) { trusted(other) }.status)
            assertEquals(HttpStatusCode.NotFound, client.put(item) { trusted(other); jsonBody(mockDraft) }.status)
            assertEquals(HttpStatusCode.NotFound, client.post("$item/check") { trusted(other) }.status)
            sql { db ->
                db.prepareStatement("update user_model_connections set user_id = ? where user_id = ?").use {
                    it.setString(1, other)
                    it.setString(2, owner)
                    assertEquals(1, it.executeUpdate())
                }
            }
            assertEquals(HttpStatusCode.NotFound, client.post("$item/check") { trusted(other) }.status)
        }

    @Test
    fun `HTTP retry after deletion returns the completed execution without another provider call`() {
        val clients = mockClients()
        backendE2eTest("model_retry", mockProvider = false, providerClients = clients) {
            val owner = UUID.randomUUID().toString()
            val path = BackendHttpRoutes.MODEL_CONNECTIONS
            val model = client.post(path) { trusted(owner); jsonBody(mockDraft) }.jsonBody(HttpStatusCode.OK)
            val messages = BackendHttpRoutes.chatMessages(createPublicChat(owner))
            suspend fun send() = client.post(messages) {
                trusted(owner)
                jsonBody("""{"content":"hello","clientMessageId":" retry ","options":{"model":"${model["alias"].asText()}"}}""")
            }.jsonBody(HttpStatusCode.OK)["execution"]

            val first = send()
            assertEquals("retry", first["clientMessageId"].asText())
            backend.awaitExecution(UUID.fromString(first["id"].asText()))
            val provider = clients.externalModels.engine as MockEngine
            assertEquals(2, provider.requestHistory.size) // Connection check and first turn.
            assertEquals(HttpStatusCode.NoContent, client.delete("$path/${model["id"].asText()}") { trusted(owner) }.status)
            assertEquals(first["id"], send()["id"])
            assertEquals(2, provider.requestHistory.size)
        }
    }

    @Test
    fun `a waiting execution resumes on another replica after deletion and drops its encrypted snapshot`() {
        backendE2eTest("waiting_model", featureFlags = BackendFeatureFlags(wsEvents = true, options = true),
            mockProvider = false, providerClients = mockClients(), turnRunnerOverride = ScriptedOptionTurnRunner()) {
            val owner = UUID.randomUUID().toString()
            val path = BackendHttpRoutes.MODEL_CONNECTIONS
            val model = client.post(path) {
                trusted(owner)
                jsonBody(mockDraft)
            }.jsonBody(HttpStatusCode.OK)
            val chat = createPublicChat(owner)
            val turn = client.post(BackendHttpRoutes.chatMessages(chat)) {
                trusted(owner)
                jsonBody("""{"content":"wait","options":{"model":"${model["alias"].asText()}"}}""")
            }.jsonBody(HttpStatusCode.OK)
            val execution = UUID.fromString(turn["execution"]["id"].asText())
            backend.awaitExecution(execution)
            val waiting = checkNotNull(backend.executionRepository.get(owner, execution))
            assertTrue(AesGcmSecretCodec.isEncrypted(waiting.metadata.getValue(METADATA_EXTERNAL_MODEL)))
            val option = client.get(BackendHttpRoutes.chatEvents(chat)) { trusted(owner) }.jsonBody()["items"]
                .single { it["type"].asText() == "option.requested" }["payload"]["optionId"].asText()
            assertEquals(HttpStatusCode.NoContent, client.delete("$path/${model["id"].asText()}") { trusted(owner) }.status)
            withPeerBackend(providerClients = mockClients()) { peer ->
                val answer = peer.client.post(BackendHttpRoutes.optionAnswer(option)) {
                    trusted(owner)
                    jsonBody("""{"selectedOptionIds":["a"]}""")
                }
                assertEquals(HttpStatusCode.OK, answer.status)
                peer.backend.awaitExecution(execution)
                val completed = checkNotNull(peer.backend.executionRepository.get(owner, execution))
                assertEquals("completed", completed.status.value)
                assertFalse(METADATA_EXTERNAL_MODEL in completed.metadata)
            }
        }
    }

    @Test
    fun `replicas use the owners last checked connection and keep running turns alive`() = withNamedLlmConfig(
        environment = mapOf("OPENAI_API_KEY" to "builtin"),
    ) { source ->
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base = "http://127.0.0.1:${server.address.port}/v1"
        val calls = ConcurrentLinkedQueue<String>()
        val finish = CountDownLatch(1)
        server.createContext("/") { exchange ->
            val request = restJsonMapper.readTree(exchange.requestBody)
            val key = exchange.requestHeaders.getFirst("Authorization")
            val probe = request["messages"].first()["content"].asText() == "Reply with OK."
            val valid = exchange.requestURI.path == "/v1/chat/completions" &&
                (request["model"].asText() == "shared-model" || request["model"].asText() == "updated-model") &&
                request.path("thinking").path("type").asText() == "disabled"
            if (!probe) {
                calls.add(key)
                if (key == "Bearer rotated-secret") finish.await(20, TimeUnit.SECONDS)
            }
            val status = if (valid && key != "Bearer rejected-secret") 200 else 401
            val data = when {
                status != 200 -> """{"error":{"message":"$key"}}"""
                key == "Bearer invalid-response" -> """{"choices":[{}]}"""
                probe && key == "Bearer rotated-secret" ->
                    """{"choices":[{"message":{"role":"assistant","content":null},"finish_reason":"length"}]}"""
                else -> """{"choices":[{"index":0,"message":{"role":"assistant","content":"external answer"},"finish_reason":"stop"}],"created":1}"""
            }
            exchange.responseHeaders.add("Content-Type", "application/json")
            exchange.sendResponseHeaders(status, data.length.toLong())
            exchange.responseBody.use { it.write(data.toByteArray()) }
        }
        server.start()
        fun clients(): ProviderHttpClients {
            val http = createExternalModelClient(listOf(base))
            return ProviderHttpClients(http, http, mcp = http, externalModels = http)
        }
        val owner = UUID.randomUUID().toString()
        val other = UUID.randomUUID().toString()
        val path = BackendHttpRoutes.MODEL_CONNECTIONS
        fun draft(key: String, url: String = base) =
            """{"modelId":"shared-model","baseUrl":"$url","apiKey":"$key","disableThinking":true}"""
        try {
            backendE2eTest("model_connections", settingsSource = source, mockProvider = false, providerClients = clients()) {
                withPeerBackend(providerClients = clients()) { peer ->
                    suspend fun catalog(user: String) = peer.client.get(BackendHttpRoutes.BOOTSTRAP) {
                        trusted(user)
                    }.jsonBody(HttpStatusCode.OK)["capabilities"]["models"]
                    assertTrue(catalog(owner).any { it["model"].asText() == "test-chat" })
                    assertEquals(HttpStatusCode.BadRequest, client.post("$path/check") {
                        trusted(owner); jsonBody(draft("private-secret", "$base/other"))
                    }.status)
                    val entry = client.post(path) { trusted(owner); jsonBody(draft("first-secret")) }.jsonBody(HttpStatusCode.OK)
                    assertFalse("first-secret" in entry.toString())
                    val item = "$path/${entry["id"].asText()}"
                    val alias = entry["alias"].asText()
                    val selection = """{"defaultModel":"$alias","temperature":0.6}"""
                    assertTrue(catalog(owner).any { it["model"].asText() == alias && it["userManagedKey"].asBoolean() })
                    assertFalse(catalog(other).any { it["model"].asText() == alias })
                    val list = peer.client.get(path) { trusted(owner) }.jsonBody()["items"]
                    assertEquals(entry, list.single())
                    assertFalse(list.single().has("apiKey"))
                    assertEquals(HttpStatusCode.NoContent, peer.client.post("$item/check") { trusted(owner) }.status)
                    assertEquals(HttpStatusCode.BadRequest, client.patch(BackendHttpRoutes.SETTINGS) { trusted(other); jsonBody(selection) }.status)
                    val failed = client.put(item) { trusted(owner); jsonBody(draft("rejected-secret")) }
                    assertEquals(HttpStatusCode.BadRequest, failed.status)
                    assertFalse("rejected-secret" in failed.bodyAsText())
                    val invalid = client.put(item) { trusted(owner); jsonBody(draft("invalid-response")) }
                    assertEquals("provider_invalid_response", invalid.jsonBody(HttpStatusCode.BadRequest)["error"]["code"].asText())
                    val chat = peer.createPublicChat(owner)
                    peer.withPublicSocket(chat) { socket ->
                        socket.send(Frame.Text(messageFrame(chat, owner, "external").replace(E2E_MODEL.alias, alias)))
                        assertEquals("accepted", peer.readJson(socket)["status"].asText())
                        assertEquals("thread.status", peer.readJson(socket)["type"].asText())
                        assertEquals("thread.completed", peer.readJson(socket)["type"].asText())
                    }
                    assertEquals("Bearer first-secret", calls.single())
                    assertEquals(entry, client.put(item) { trusted(owner); jsonBody(draft("rotated-secret")) }.jsonBody(HttpStatusCode.OK))
                    assertEquals(HttpStatusCode.OK, peer.client.patch(BackendHttpRoutes.SETTINGS) { trusted(owner); jsonBody(selection) }.status)
                    val edited = client.put(item) {
                        trusted(owner); jsonBody(draft("rotated-secret").replace("shared-model", "updated-model"))
                    }.jsonBody(HttpStatusCode.OK)
                    assertEquals("updated-model", edited["modelId"].asText())
                    assertEquals(alias, edited["alias"].asText())
                    val messages = BackendHttpRoutes.chatMessages(peer.createPublicChat(owner, "rotation"))
                    suspend fun send() = peer.client.post(messages) {
                        trusted(owner); jsonBody("""{"content":"Second","clientMessageId":"rotated"}""")
                    }.jsonBody(HttpStatusCode.OK)["execution"]
                    val turn = send()
                    assertEquals(alias, turn["model"].asText())
                    eventually("request with rotated key") { calls.lastOrNull()?.takeIf { it == "Bearer rotated-secret" } }
                    assertEquals(HttpStatusCode.NoContent, client.delete(item) { trusted(owner) }.status)
                    assertEquals(turn["id"], send()["id"])
                    finish.countDown()
                    eventually("in-flight answer after removal") {
                        peer.client.get(messages) { trusted(owner) }.jsonBody()["items"].last()["content"].asText().takeIf { it == "external answer" }
                    }
                    assertEquals(2, calls.size)
                    val missing = peer.client.get(BackendHttpRoutes.BOOTSTRAP) { trusted(owner) }.jsonBody(HttpStatusCode.BadRequest)
                    assertEquals("saved_model_unavailable", missing["error"]["code"].asText())
                    val rejected = peer.client.patch(BackendHttpRoutes.SETTINGS) { trusted(owner); jsonBody("""{"temperature":0.2}""") }
                    assertEquals("saved_model_unavailable", rejected.jsonBody(HttpStatusCode.BadRequest)["error"]["code"].asText())
                    val replacement = peer.client.patch(BackendHttpRoutes.SETTINGS) {
                        trusted(owner); jsonBody("""{"defaultModel":"test-chat"}""")
                    }
                    assertEquals(0.6, replacement.jsonBody(HttpStatusCode.OK)["settings"]["temperature"].asDouble())
                    assertFalse(catalog(owner).any { it["model"].asText() == alias })
                }
            }
        } finally {
            finish.countDown()
            server.stop(0)
        }
    }
}
