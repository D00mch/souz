package ru.souz.backend.client

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.coroutines.future.await
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import ru.souz.backend.chat.model.Chat
import ru.souz.llms.LLMResponse
import ru.souz.llms.ToolInvocationMeta
import ru.souz.llms.restJsonMapper

class AtlasToolCatalogTest {
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    private val origin = "http://127.0.0.1:${server.address.port}"
    private val http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private var now = Instant.EPOCH
    private val catalog = AtlasToolCatalog(AtlasToolCatalogConfig(origin, "ift", "token"), http) { now }
    private val chat = Chat(UUID.randomUUID(), "user", null, false, now, now)
    private val registry = ClientThreadRuntimeRegistry()

    @AfterTest
    fun close() {
        server.stop(0)
        http.close()
    }

    private suspend fun skills() = catalog.skills("speaker", chat, "B2C", registry)

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `oversized refresh keeps the last valid catalogue and retries after two seconds`(chunked: Boolean) = runBlocking {
        val requests = AtomicInteger()
        server.createContext("/v1/") { exchange ->
            when (requests.incrementAndGet()) {
                1 -> exchange.reply(atlasSnapshot(origin), 4 * 1024 * 1024, chunked)
                2 -> exchange.reply("""{"stopped":true}""", 4 * 1024 * 1024 + 1, chunked)
                else -> exchange.reply("""{"stopped":true}""")
            }
        }
        server.start()

        assertEquals("get_time", skills().single().fn.name)
        now = now.plusSeconds(30)
        assertEquals("get_time", skills().single().fn.name)
        assertEquals(2, requests.get())
        now = now.plusSeconds(2)
        assertTrue(skills().isEmpty())
    }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `access and skill responses accept the exact byte limit and reject one byte more`(chunked: Boolean) = runBlocking {
        val checks = AtomicInteger()
        val calls = AtomicInteger()
        server.createContext("/v1/") { exchange ->
            if (exchange.requestURI.query == null) {
                exchange.reply(atlasSnapshot(origin))
            } else {
                val access = """{"generation":1,"record":{"registry":{"id":"speaker","revision":"1"}}}"""
                val extra = if (checks.incrementAndGet() == 2) 1 else 0
                exchange.reply(access, 64 * 1024 + extra, chunked)
            }
        }
        server.createContext("/time") { exchange ->
            val result = atlasSkillResult(restJsonMapper.readTree(exchange.requestBody))
            exchange.reply(result, 4 * 1024 * 1024 + calls.getAndIncrement(), chunked)
        }
        server.start()
        val thread = UUID.randomUUID()
        registry.register(thread, ClientDevice(chat.userId, "device", "speaker", emptySet()))
        val skill = skills().single()
        val meta = ToolInvocationMeta(chat.userId, chat.id.toString(), thread.toString())
        suspend fun invoke() = skill.invoke(LLMResponse.FunctionCall("get_time", emptyMap()), meta).content

        assertEquals("15:30", invoke())
        assertEquals("""{"error":"client_tool_failed"}""", invoke())
        assertEquals(1, calls.get(), "An oversized access response must prevent dispatch")
        assertEquals("""{"error":"client_tool_failed"}""", invoke())
        assertEquals(2, calls.get())
    }

    @ParameterizedTest
    @ValueSource(ints = [200, 403])
    fun `chunked overflow and error status finish before the server closes the body`(status: Int) = runBlocking {
        val finish = CountDownLatch(1)
        server.createContext("/") { exchange ->
            exchange.sendResponseHeaders(status, 0)
            exchange.responseBody.use { out ->
                if (status == 200) {
                    out.write(ByteArray(64 * 1024))
                    out.flush()
                    out.write(1)
                    out.flush()
                }
                finish.await()
            }
        }
        server.start()
        try {
            val request = HttpRequest.newBuilder(URI.create(origin)).build()
            val reply = http.sendAsync(request) { AtlasResponseBody(it, 64 * 1024) }
            withTimeout(5_000) {
                if (status == 200) {
                    val failure = assertFailsWith<IOException> { reply.await() }
                    assertEquals("Atlas response exceeds 65536 bytes", failure.message)
                } else {
                    assertEquals(status, reply.await().statusCode())
                }
            }
        } finally {
            finish.countDown()
        }
    }

    private fun HttpExchange.reply(json: String, size: Int? = null, chunked: Boolean = false) {
        val data = json.encodeToByteArray()
        val bytes = if (size == null) data else data + ByteArray(size - data.size) { ' '.code.toByte() }
        sendResponseHeaders(200, if (chunked) 0 else bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
