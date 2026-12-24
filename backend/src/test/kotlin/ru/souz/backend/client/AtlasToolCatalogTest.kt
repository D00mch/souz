package ru.souz.backend.client

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.net.http.HttpClient
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import org.junit.jupiter.params.provider.ValueSource
import ru.souz.backend.chat.model.Chat
import ru.souz.llms.LLMResponse
import ru.souz.llms.LLMToolSetup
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
    private val thread = UUID.randomUUID()
    private val finish = CountDownLatch(1)

    @AfterTest
    fun close() {
        finish.countDown()
        server.stop(0)
        http.close()
    }

    private suspend fun skills() = catalog.skills("speaker", chat, "B2C", registry)

    private suspend fun serveSkill(access: (HttpExchange) -> Unit): LLMToolSetup {
        registry.register(thread, ClientDevice(chat.userId, "device", "speaker", emptySet()))
        server.createContext("/v1/") { exchange ->
            if (exchange.requestURI.query == null) exchange.replyAtlas(atlasSnapshot(origin)) else access(exchange)
        }
        server.start()
        return skills().single()
    }

    private suspend fun LLMToolSetup.call() = invoke(
        LLMResponse.FunctionCall("get_time", emptyMap()),
        ToolInvocationMeta(chat.userId, chat.id.toString(), thread.toString()),
    ).content

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `oversized refresh keeps the last valid catalogue and retries after two seconds`(chunked: Boolean) = runBlocking {
        val requests = AtomicInteger()
        server.createContext("/v1/") { exchange ->
            when (requests.incrementAndGet()) {
                1 -> exchange.replyAtlas(atlasSnapshot(origin), 4 * 1024 * 1024, chunked)
                2 -> exchange.replyAtlas("""{"stopped":true}""", 4 * 1024 * 1024 + 1, chunked)
                else -> exchange.replyAtlas("""{"stopped":true}""")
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
        server.createContext("/time") { exchange ->
            val result = atlasSkillResult(restJsonMapper.readTree(exchange.requestBody))
            exchange.replyAtlas(result, 4 * 1024 * 1024 + calls.getAndIncrement(), chunked)
        }
        val skill = serveSkill { exchange ->
            val access = """{"generation":1,"record":{"registry":{"id":"speaker","revision":"1"}}}"""
            val extra = if (checks.incrementAndGet() == 2) 1 else 0
            exchange.replyAtlas(access, 64 * 1024 + extra, chunked)
        }

        assertEquals("15:30", skill.call())
        assertEquals("""{"error":"client_tool_failed"}""", skill.call())
        assertEquals(1, calls.get(), "An oversized access response must prevent dispatch")
        assertEquals("""{"error":"client_tool_failed"}""", skill.call())
        assertEquals(2, calls.get())
    }

    @ParameterizedTest
    @CsvSource(
        "403, 0, 0, tool_unavailable",
        "200, 65537, 0, client_tool_failed",
        "200, 0, 65537, client_tool_failed",
    )
    fun `denied and oversized access checks finish before the server closes the body`(
        status: Int, declared: Long, sent: Int, error: String,
    ) = runBlocking {
        val skill = serveSkill { exchange ->
            exchange.sendResponseHeaders(status, declared)
            exchange.responseBody.use { out ->
                out.write(ByteArray(sent) { ' '.code.toByte() })
                out.flush()
                finish.await()
            }
        }
        // Finish before the access check's own two-second deadline.
        assertEquals("""{"error":"$error"}""", withTimeout(1_500) { skill.call() })
    }

    @Test
    fun `a stalled access body times out after headers`() = runBlocking {
        val skill = serveSkill { exchange ->
            exchange.sendResponseHeaders(200, 0)
            exchange.responseBody.use { finish.await() }
        }
        assertEquals("""{"error":"client_tool_failed"}""", withTimeout(5_000) { skill.call() })
    }
}
