package ru.souz.llms.codex

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.readValue
import io.ktor.client.HttpClient
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.CancellationException
import ru.souz.db.SettingsProvider
import ru.souz.llms.LLMChatAPI
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMRequest
import ru.souz.llms.LLMResponse
import ru.souz.llms.restJsonMapper
import java.io.File

class CodexChatAPI(
    private val settingsProvider: SettingsProvider,
    private val oauthService: CodexOAuthService,
    private val client: HttpClient,
    private val endpoints: CodexEndpoints = oauthService.endpoints,
    private val serviceTier: String? = null,
    private val timeoutMillis: Long? = null,
) : LLMChatAPI {
    // The Responses endpoint streams both modes. Only a completed response commits buffered tool calls.
    override suspend fun messageStream(body: LLMRequest.Chat): Flow<LLMResponse.Chat> = flow { emit(message(body)) }

    override suspend fun message(body: LLMRequest.Chat): LLMResponse.Chat = try {
        val login = oauthService.credentialsFor(endpoints)
        client.preparePost(endpoints.responsesUrl) {
            timeout { requestTimeoutMillis = timeoutMillis ?: settingsProvider.requestTimeoutMillis }
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Authorization, "Bearer ${login.accessToken}")
            header("Chatgpt-Account-Id", login.accountId)
            header("originator", ORIGINATOR)
            header("OpenAI-Beta", OPENAI_BETA)
            serviceTier?.let { header("x-codex-routing-hint", "model=${body.model};tier=$it") }
            setBody(buildResponsesRequest(body))
        }.execute { response ->
            if (response.status.isSuccess()) readResponse(response.bodyAsChannel(), body.model)
            else LLMResponse.Chat.Error(response.status.value, response.bodyAsText())
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        LLMResponse.Chat.Error(-1, "Codex request failed: ${error.message}")
    }

    private suspend fun readResponse(channel: ByteReadChannel, model: String): LLMResponse.Chat {
        val items = mutableListOf<JsonNode>()
        val data = StringBuilder()
        var event: String? = null
        while (true) {
            val line = channel.readUTF8Line(MAX_FRAME_CHARS)
            if (!line.isNullOrEmpty()) {
                when {
                    line.startsWith("event:") -> event = line.substringAfter(':').trim()
                    line.startsWith("data:") -> {
                        if (data.isNotEmpty()) data.append('\n')
                        data.append(line.substringAfter(':').removePrefix(" "))
                        check(data.length <= MAX_FRAME_CHARS) { "Codex event too large" }
                    }
                }
                continue
            }
            if (data.isNotEmpty()) {
                if (data.toString() == "[DONE]") break
                val node = restJsonMapper.readTree(data.toString())
                when (val type = event ?: node.path("type").asText()) {
                    "response.output_item.done" -> items.add(node["item"] ?: node)
                    "error", "response.failed", "response.incomplete" -> return streamFailure(node, type)
                    "response.completed" -> {
                        val response = node["response"] ?: node
                        if (response.path("status").asText("completed") != "completed") return streamFailure(node, type)
                        val output = response["output"]?.toList().orEmpty().ifEmpty { items }
                        return buildChatOkFromItems(output, response["usage"], model, System.currentTimeMillis() / 1000)
                    }
                }
                data.clear()
            }
            if (line == null) break
            event = null
        }
        return LLMResponse.Chat.Error(502, "Codex response did not complete.")
    }

    private fun streamFailure(node: JsonNode, eventType: String): LLMResponse.Chat.Error {
        val response = node["response"]
        val error = response?.get("error")?.takeUnless { it.isNull } ?: node["error"] ?: node
        val code = error["code"]?.textValue()
        val message = error["message"]?.textValue() ?: error.textValue() ?: code
            ?: response?.get("incomplete_details")?.get("reason")?.textValue() ?: "Stream error: $eventType"
        return LLMResponse.Chat.Error(if (code == "server_is_overloaded") 503 else -1, message)
    }

    override suspend fun embeddings(body: LLMRequest.Embeddings): LLMResponse.Embeddings =
        LLMResponse.Embeddings.Error(-1, "Codex provider does not support embeddings")

    override suspend fun uploadFile(file: File): LLMResponse.UploadFile =
        throw UnsupportedOperationException("Codex provider does not support file uploads")

    override suspend fun downloadFile(fileId: String): String? = null

    override suspend fun balance(): LLMResponse.Balance =
        LLMResponse.Balance.Error(-1, "Balance not available for Codex")

    // --- Request building ---

    private fun buildResponsesRequest(body: LLMRequest.Chat): Map<String, Any> = buildMap {
        put("model", body.model)
        put("store", false)
        put("stream", true)
        put("instructions", body.messages.filter { it.role == LLMMessageRole.system }.joinToString("\n\n") { it.content })
        put("input", body.messages.mapNotNull(::mapMessageToInputItem))
        serviceTier?.let { put("service_tier", it) }
        body.reasoningEffort?.let { put("reasoning", mapOf("effort" to it)) }
        body.responseFormat?.let { format ->
            val schema = format["json_schema"] as? Map<*, *>
            val textFormat = if (format["type"] == "json_schema") requireNotNull(schema) + ("type" to "json_schema") else format
            put("text", mapOf("format" to textFormat))
        }
        if (body.functions.isNotEmpty()) put("tools", body.functions.map { fn ->
            mapOf(
                "type" to "function", "name" to fn.name, "description" to fn.description,
                "parameters" to buildMap<String, Any> {
                    put("type", fn.parameters.type)
                    put("properties", fn.parameters.properties.mapValues { it.value.schema() })
                    put("required", fn.parameters.required)
                    fn.parameters.additionalProperties?.let { put("additionalProperties", it) }
                },
            )
        })
    }

    private fun LLMRequest.Property.schema(): Map<String, Any> = buildMap {
        put("type", type)
        description?.let { put("description", it) }
        enum?.let { put("enum", it) }
        if (type == "array") put("items", items?.schema().orEmpty())
        properties?.let { put("properties", it.mapValues { entry -> entry.value.schema() }) }
        required?.let { put("required", it) }
        additionalProperties?.let { put("additionalProperties", it) }
    }

    private fun mapMessageToInputItem(msg: LLMRequest.Message): Map<String, Any?>? {
        return when (msg.role) {
            LLMMessageRole.user -> mapOf("type" to "message", "role" to "user", "content" to if (msg.attachments.isNullOrEmpty()) msg.content else buildList {
                add(mapOf("type" to "input_text", "text" to msg.content))
                msg.attachments.orEmpty().forEach { add(mapOf("type" to "input_image", "image_url" to it)) }
            })
            LLMMessageRole.assistant, LLMMessageRole.function_in_progress -> {
                if (msg.functionsStateId != null) {
                    // assistant tool call
                    val functionCall = msg.functionCall ?: runCatching {
                        val parsed = restJsonMapper.readValue<Map<String, Any>>(msg.content)
                        val name = parsed["name"] as? String
                        val arguments = parsed["arguments"]?.let { args ->
                            if (args is String) args else restJsonMapper.writeValueAsString(args)
                        }
                        if (name != null && arguments != null) LLMRequest.FunctionCall(name, arguments) else null
                    }.getOrNull()
                    if (functionCall != null) {
                        mapOf(
                            "type" to "function_call",
                            "call_id" to msg.functionsStateId,
                            "name" to functionCall.name,
                            "arguments" to functionCall.arguments,
                        )
                    } else {
                        mapOf("type" to "message", "role" to "assistant", "content" to msg.content)
                    }
                } else {
                    mapOf("type" to "message", "role" to "assistant", "content" to msg.content)
                }
            }
            LLMMessageRole.function -> mapOf(
                "type" to "function_call_output",
                "call_id" to (msg.functionsStateId ?: msg.name ?: "unknown"),
                "output" to msg.content,
            )
            LLMMessageRole.system -> null // extracted to instructions
        }
    }

    // --- Response parsing ---

    private fun buildChatOkFromItems(
        items: List<JsonNode>,
        usageNode: JsonNode?,
        model: String,
        created: Long,
    ): LLMResponse.Chat.Ok {
        val choices = mutableListOf<LLMResponse.Choice>()

        items.forEach { item ->
            val type = item["type"]?.asText()
            when (type) {
                "message" -> {
                    val contentNode = item["content"]
                    val text = when {
                        contentNode == null -> item["text"]?.asText() ?: ""
                        contentNode.isArray -> contentNode.mapNotNull { c ->
                            // Responses API uses "output_text", Chat Completions uses "text"
                            val cType = c["type"]?.asText()
                            if (cType == "text" || cType == "output_text") c["text"]?.asText() else null
                        }.joinToString("")
                        contentNode.isTextual -> contentNode.asText()
                        else -> ""
                    }
                    if (text.isNotBlank()) {
                        choices.add(
                            LLMResponse.Choice(
                                message = LLMResponse.Message(
                                    content = text,
                                    role = LLMMessageRole.assistant,
                                    functionsStateId = null,
                                ),
                                index = choices.size,
                                finishReason = LLMResponse.FinishReason.stop,
                            )
                        )
                    }
                }
                "function_call" -> {
                    val name = item["name"]?.asText() ?: return@forEach
                    val argsRaw = item["arguments"]?.asText() ?: "{}"
                    val callId = item["call_id"]?.asText() ?: item["id"]?.asText()
                    val args = runCatching {
                        @Suppress("UNCHECKED_CAST")
                        restJsonMapper.readValue<Map<String, Any>>(argsRaw)
                    }.getOrDefault(emptyMap())
                    choices.add(
                        LLMResponse.Choice(
                            message = LLMResponse.Message(
                                content = "",
                                role = LLMMessageRole.assistant,
                                functionCall = LLMResponse.FunctionCall(name = name, arguments = args),
                                functionsStateId = callId,
                            ),
                            index = choices.size,
                            finishReason = LLMResponse.FinishReason.function_call,
                        )
                    )
                }
            }
        }

        val usage = LLMResponse.Usage(
            promptTokens = usageNode?.get("input_tokens")?.asInt() ?: 0,
            completionTokens = usageNode?.get("output_tokens")?.asInt() ?: 0,
            totalTokens = usageNode?.get("total_tokens")?.asInt() ?: 0,
            precachedTokens = usageNode?.path("input_tokens_details")?.path("cached_tokens")?.asInt() ?: 0,
        )

        return LLMResponse.Chat.Ok(choices = choices, created = created, model = model, usage = usage)
    }

    companion object {
        private const val MAX_FRAME_CHARS = 8 * 1024 * 1024
        private const val ORIGINATOR = "codex_cli_rs"
        private const val OPENAI_BETA = "responses=experimental"
    }
}
