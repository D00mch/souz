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
import ru.souz.llms.http.readProviderSse
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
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
) : LLMChatAPI {

    private val l = LoggerFactory.getLogger(CodexChatAPI::class.java)

    // Codex API requires stream=true; accumulate all chunks into one response.
    override suspend fun message(body: LLMRequest.Chat): LLMResponse.Chat = try {
        messageStream(body).let { flow ->
            var last: LLMResponse.Chat = LLMResponse.Chat.Error(-1, "No response from Codex")
            flow.collect { chunk -> last = chunk }
            last
        }.also { result ->
            if (result is LLMResponse.Chat.Ok) l.info("Codex model: ${body.model}. Response received")
        }
    } catch (cancellation: CancellationException) {
        throw cancellation
    } catch (t: Throwable) {
        l.error("Codex model: ${body.model}. Error in chat", t)
        LLMResponse.Chat.Error(-1, "Codex error: ${t.message}")
    }

    override suspend fun messageStream(body: LLMRequest.Chat): Flow<LLMResponse.Chat> = channelFlow {
        try {
            val credentials = oauthService.credentialsFor(endpoints)
            val requestBody = buildResponsesRequest(body, stream = true)

            client.preparePost(endpoints.responsesUrl) {
                timeout { requestTimeoutMillis = settingsProvider.requestTimeoutMillis }
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Authorization, "Bearer ${credentials.accessToken}")
                header("Chatgpt-Account-Id", credentials.accountId)
                serviceTier?.let { header("x-codex-routing-hint", "model=${body.model};tier=$it") }
                header("originator", ORIGINATOR)
                header("OpenAI-Beta", OPENAI_BETA)
                setBody(requestBody)
            }.execute { response ->
                if (!response.status.isSuccess()) {
                    send(LLMResponse.Chat.Error(response.status.value, response.bodyAsText()))
                    return@execute
                }

                val items = mutableListOf<JsonNode>()
                val created = System.currentTimeMillis() / 1000
                var result: LLMResponse.Chat? = null
                readProviderSse(response.bodyAsChannel()) { event, data ->
                    if (data == "[DONE]") return@readProviderSse false
                    val node = restJsonMapper.readTree(data)
                    when (val type = event ?: node.path("type").asText()) {
                        "response.output_item.done" -> items.add(node["item"] ?: node)
                        "response.completed" -> {
                            val completed = node["response"] ?: node
                            result = if (completed.path("status").asText("completed") == "completed") {
                                buildChatOkFromItems(completed["output"]?.toList()?.ifEmpty { items } ?: items, completed["usage"], body.model, created)
                            } else streamFailure(node, type)
                        }
                        "error", "response.failed", "response.incomplete" -> result = streamFailure(node, type)
                    }
                    result == null
                }
                send(result ?: LLMResponse.Chat.Error(502, "Codex response did not complete."))
            }
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (t: Throwable) {
            l.error("Codex stream error", t)
            send(LLMResponse.Chat.Error(-1, "Codex stream error: ${t.message}"))
        }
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

    private fun buildResponsesRequest(body: LLMRequest.Chat, stream: Boolean): Map<String, Any?> {
        val instructions = body.messages.filter { it.role == LLMMessageRole.system }.joinToString("\n\n") { it.content }
        val inputItems = body.messages
            .filter { it.role != LLMMessageRole.system }
            .mapNotNull { msg -> mapMessageToInputItem(msg) }

        val tools: List<Map<String, Any>>? = body.functions.takeIf { it.isNotEmpty() }?.map { fn ->
            mapOf(
                "type" to "function",
                "name" to fn.name,
                "description" to fn.description,
                "parameters" to buildMap {
                    put("type", fn.parameters.type)
                    put("properties", fn.parameters.properties.mapValues { it.value.schema() })
                    put("required", fn.parameters.required)
                    fn.parameters.additionalProperties?.let { put("additionalProperties", it) }
                },
            )
        }

        return buildMap {
            put("model", body.model)
            body.reasoningEffort?.let { put("reasoning", mapOf("effort" to it)) }
            body.responseFormat?.let { format ->
                val textFormat = if (format["type"] == "json_schema") {
                    val schema = format["json_schema"] as? Map<*, *> ?: error("Missing Codex response schema.")
                    schema + ("type" to "json_schema")
                } else format
                put("text", mapOf("format" to textFormat))
            }
            put("input", inputItems)
            put("instructions", instructions)
            serviceTier?.let { put("service_tier", it) }
            put("store", false)
            put("stream", stream)
            if (!tools.isNullOrEmpty()) put("tools", tools)
        }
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

        l.info("Codex: parsing ${items.size} output items: ${items.map { it["type"]?.asText() }}")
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
        private const val ORIGINATOR = "codex_cli_rs"
        private const val OPENAI_BETA = "responses=experimental"
    }
}
