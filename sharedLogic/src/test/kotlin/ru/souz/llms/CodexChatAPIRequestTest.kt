package ru.souz.llms

import com.fasterxml.jackson.module.kotlin.readValue
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.mock.toByteArray
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.headersOf
import io.mockk.every
import io.mockk.mockk
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import ru.souz.db.CodexCredentials
import ru.souz.db.SettingsProvider
import ru.souz.llms.codex.CodexEndpoints
import ru.souz.llms.codex.CodexChatAPI
import ru.souz.llms.codex.CodexOAuthService
import ru.souz.llms.http.providerHttpClientDefaults
import com.fasterxml.jackson.databind.JsonNode

class CodexChatAPIRequestTest {
    @Test fun `image input is forwarded next to text`() = runTest {
        val body = chatRequest().copy(messages = listOf(LLMRequest.Message(LLMMessageRole.user,
            "look", attachments = listOf("data:image/png;base64,AAAA"))))
        val request = restJsonMapper.valueToTree<JsonNode>(captureRequest(body))
        assertEquals("input_text", request["input"][0]["content"][0]["type"].asText())
        assertEquals("data:image/png;base64,AAAA", request["input"][0]["content"][1]["image_url"].asText())
    }

    @Test
    fun `reasoning effort is nested for Responses and omitted when unset`() = runTest {
        val configured = captureRequest(chatRequest().copy(reasoningEffort = "low"))
        assertEquals(mapOf("effort" to "low"), configured["reasoning"])
        assertTrue("reasoning_effort" !in configured)
        val schema = mapOf("name" to "summary", "schema" to mapOf("type" to "object"))
        val plain = captureRequest(chatRequest().copy(responseFormat = mapOf("type" to "json_schema", "json_schema" to schema)))
        assertTrue("reasoning" !in plain && "max_output_tokens" !in plain)
        assertEquals(mapOf("format" to (schema + ("type" to "json_schema"))), plain["text"])
    }

    @Test
    fun `terminal errors discard buffered items and preserve the Codex overload status`() = runTest {
        val overload = """{"code":"server_is_overloaded","message":"busy"}"""
        val busy = LLMResponse.Chat.Error(503, "busy")
        for ((terminal, expected) in listOf(
            """{"type":"error","code":"server_is_overloaded","message":"busy"}""" to busy,
            """{"type":"response.failed","response":{"error":$overload}}""" to busy,
            """{"type":"response.failed","response":{"error":"terminal failure"}}""" to LLMResponse.Chat.Error(-1, "terminal failure"),
            """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"limit"}}}""" to LLMResponse.Chat.Error(-1, "limit"),
        )) {
            val stream = "$PARTIAL_ITEM\n\ndata: $terminal\n\n$CODEX_COMPLETED_STREAM"
            HttpClient(responseEngine(stream)) { providerHttpClientDefaults() }.use { client ->
                val api = createApi(client)
                assertEquals(listOf(expected), api.messageStream(chatRequest()).toList())
                assertEquals(expected, api.message(chatRequest()))
            }
        }
    }

    @Test
    fun `a partial stream fails and a completed multiline event supplies output and cached usage`() = runTest {
        val complete = """event:response.completed
            |data:{"response":{"output":[{"type":"message","content":"final"}],
            |data:"usage":{"input_tokens_details":{"cached_tokens":7}}}}
            |
        """.trimMargin()
        for (end in listOf("data: [DONE]", complete)) {
            HttpClient(responseEngine("$PARTIAL_ITEM\n\n$end\n\n")) { providerHttpClientDefaults() }.use {
                val response = createApi(it).message(chatRequest())
                if (end == complete) {
                    assertEquals("final", assertIs<LLMResponse.Chat.Ok>(response).choices.single().message.content)
                    assertEquals(7, response.usage.precachedTokens)
                } else assertEquals(502, assertIs<LLMResponse.Chat.Error>(response).status)
            }
        }
    }

    @Test
    fun `tool schemas retain nested constraints and supply omitted array items`() = runTest {
        val fields = mapOf(
            "ids" to LLMRequest.Property("array"),
            "entries" to LLMRequest.Property("array", items = LLMRequest.Property("object",
                properties = mapOf("id" to LLMRequest.Property("string")), additionalProperties = false)),
        )
        val tool = LLMRequest.Function("Lookup", "Lookup", LLMRequest.Parameters("object", fields))
        val request = captureRequest(chatRequest().copy(functions = listOf(tool)))
        val properties = restJsonMapper.valueToTree<JsonNode>(request).at("/tools/0/parameters/properties")
        assertTrue(properties.at("/ids/items").isObject)
        assertEquals("string", properties.at("/entries/items/properties/id/type").textValue())
        assertEquals(false, properties.at("/entries/items/additionalProperties").asBoolean(true))
    }

    @Test
    fun `function call output is typed without exposing its history payload as text`() = runTest {
        val engine = responseEngine(CODEX_TOOL_STREAM)
        HttpClient(engine) { providerHttpClientDefaults() }.use { client ->
            val api = createApi(client)
            val response = assertIs<LLMResponse.Chat.Ok>(api.message(chatRequest()))

            val (text, choice) = response.choices
            assertEquals("<|DSML|calls>", text.message.content)
            assertTrue(choice.message.content.isEmpty())
            assertEquals("call_123", choice.message.functionsStateId)
            val args = mapOf("skillId" to "InternetSearch", "arguments" to mapOf("query" to "Kotlin coroutines"))
            assertEquals(LLMResponse.FunctionCall("RunSkillCommand", args), choice.message.functionCall)

            val historyMessage = assertNotNull(choice.toMessage())
            assertEquals("call_123", historyMessage.functionsStateId)
            assertTrue(historyMessage.content.isEmpty())
            assertEquals("RunSkillCommand", historyMessage.functionCall?.name)
            val expected = restJsonMapper.valueToTree<JsonNode>(args)
            assertEquals(expected, restJsonMapper.readTree(historyMessage.functionCall?.arguments))

            assertIs<LLMResponse.Chat.Ok>(api.message(chatRequest().copy(messages = listOf(historyMessage))))
            val item = restJsonMapper.readTree(engine.requestHistory.last().body.toByteArray())["input"].single()
            assertEquals("function_call", item["type"].asText())
            assertEquals("call_123", item["call_id"].asText())
            assertEquals("RunSkillCommand", item["name"].asText())
            assertEquals(expected, restJsonMapper.readTree(item["arguments"].asText()))
        }
    }

    private fun createApi(client: HttpClient): CodexChatAPI {
        val settingsProvider = mockk<SettingsProvider>(relaxed = true)
        every { settingsProvider.requestTimeoutMillis } returns 1_000L
        every { settingsProvider.codexCredentials } returns CodexCredentials("key", "refresh", "account", Long.MAX_VALUE)
        every { settingsProvider.codexEndpoints } returns CodexEndpoints()
        return CodexChatAPI(settingsProvider, CodexOAuthService(settingsProvider, client), client)
    }

    private fun responseEngine(streamBody: String) = MockEngine {
        respond(
            content = streamBody,
            headers = headersOf(HttpHeaders.ContentType, ContentType.Text.EventStream.toString()),
        )
    }

    private suspend fun captureRequest(body: LLMRequest.Chat): Map<String, Any?> {
        val engine = responseEngine(CODEX_COMPLETED_STREAM)
        HttpClient(engine) { providerHttpClientDefaults() }.use { client ->
            assertIs<LLMResponse.Chat.Ok>(createApi(client).message(body))
        }
        return restJsonMapper.readValue(engine.requestHistory.single().body.toByteArray())
    }

    private fun chatRequest() = LLMRequest.Chat(
        model = LLMModel.CodexGpt54.alias,
        messages = listOf(LLMRequest.Message(LLMMessageRole.user, "hello")),
    )

    private companion object {
        const val CODEX_COMPLETED_STREAM =
            "event: response.completed\ndata: {\"type\":\"response.completed\",\"response\":{}}\n\ndata: [DONE]\n\n"
        val CODEX_TOOL_STREAM =
            """
            event: response.output_item.done
            data: {"type":"response.output_item.done","item":{"type":"message","content":[{"type":"output_text","text":"<|DS"},{"type":"output_text","text":"ML|calls>"}]}}

            event: response.output_item.done
            data: {"type":"response.output_item.done","item":{"type":"function_call","call_id":"call_123","name":"RunSkillCommand","arguments":"{\"skillId\":\"InternetSearch\",\"arguments\":{\"query\":\"Kotlin coroutines\"}}"}}

            event: response.completed
            data: {"type":"response.completed","response":{}}

            data: [DONE]

            """.trimIndent() + "\n\n"
        const val PARTIAL_ITEM =
            """data: {"type":"response.output_item.done","item":{"type":"message","content":[{"type":"output_text","text":"partial"}]}}"""
    }
}
