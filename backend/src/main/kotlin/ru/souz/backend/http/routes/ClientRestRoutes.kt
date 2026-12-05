package ru.souz.backend.http.routes

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.core.type.TypeReference
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpMethod
import io.ktor.openapi.GenericElement
import io.ktor.openapi.JsonSchema
import io.ktor.openapi.JsonType
import io.ktor.openapi.Responses
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readRemaining
import java.io.IOException
import kotlinx.io.readByteArray
import java.util.UUID
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.client.ClientAttachment
import ru.souz.backend.client.ClientContractException
import ru.souz.backend.client.ClientDevice
import ru.souz.backend.client.ClientRequestMeta
import ru.souz.backend.client.ClientToolDefinition
import ru.souz.backend.client.ConversationReceipt
import ru.souz.backend.client.ConversationTurn
import ru.souz.backend.client.HistoryAppendPayload
import ru.souz.backend.client.HistoryToolCallContent
import ru.souz.backend.client.ClientRestResult
import ru.souz.backend.client.RecognizedTextContent
import ru.souz.backend.http.BackendHttpDependencies
import ru.souz.backend.http.BackendOpenApiTags
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.http.clientFrameMapper
import ru.souz.backend.http.describeV1
import ru.souz.backend.http.emptyResponse
import ru.souz.backend.http.jsonBody
import ru.souz.backend.http.jsonResponse
import ru.souz.backend.http.requireChatId
import ru.souz.backend.http.requireJsonContentV1
import ru.souz.backend.http.requireThreadId
import ru.souz.backend.http.uuidPathParameter
import ru.souz.backend.security.resolveRequestIdentity
import ru.souz.backend.security.trustedProxyCredential

internal const val IDEMPOTENCY_KEY = "Idempotency-Key"
private val clientRestPaths = Regex("/v1/chats/[^/]+/(turns(/[^/]+/result)?|history|threads/[^/]+/cancel)")

internal fun ApplicationCall.isClientRestRequest(): Boolean =
    clientRestPaths.matches(request.path()) ||
        (request.httpMethod == HttpMethod.Post && request.path() == "/v1/chats" && request.header(IDEMPOTENCY_KEY) != null)
internal data class ClientRestCreate(val tools: List<ClientToolDefinition> = emptyList(), val parameters: Map<String, String> = emptyMap())
internal data class ClientRestChatId(val chatId: String)
internal data class ClientRestThreadId(val threadId: String)
internal data class ClientRestError(val error: String)
internal data class ClientRestToolHistory(val name: String, val arguments: Map<String, JsonNode>, val result: Map<String, JsonNode>)
internal data class ClientRestHistory(val role: String, val text: String? = null, val toolCall: ClientRestToolHistory? = null) {
    fun toInput(): HistoryAppendPayload {
        val content = when {
            text != null && toolCall == null -> RecognizedTextContent("text", "text", text)
            text == null && toolCall != null -> HistoryToolCallContent("tool_call", toolCall.name, toolCall.arguments, toolCall.result)
            else -> throw ClientContractException("invalid_request", "Expected either history text or a tool call.")
        }
        return HistoryAppendPayload(role, content)
    }
}

internal data class ClientRestTurn(
    val turnId: String,
    val deviceId: String,
    val threadId: String? = null,
    val text: String? = null,
    val source: String? = null,
    val deviceType: String? = null,
    val capabilities: List<String> = emptyList(),
    val locale: String? = null,
    val timeZone: String? = null,
    val model: String? = null,
    val history: List<ClientRestHistory> = emptyList(),
    val attachments: List<ClientAttachment> = emptyList(),
) {
    fun toInput(userId: String): ConversationTurn {
        val deviceCapabilities = capabilities.toSet()
        if (deviceId.length > 128 || deviceId.any(Char::isISOControl) || deviceCapabilities.size != capabilities.size ||
            (text == null && source != null) || (text != null && text.length > 32_000) || history.size > 64
        ) throw ClientContractException("invalid_request", "Invalid turn.")
        return ConversationTurn(
            uuid(turnId).toString(), threadId?.let(::uuid),
            ClientDevice(userId, deviceId, deviceType ?: "unknown", deviceCapabilities),
            text?.let { RecognizedTextContent("text", source ?: "text", it) },
            ClientRequestMeta(locale, timeZone, model).takeIf { locale != null || timeZone != null || model != null },
            attachments, history.map(ClientRestHistory::toInput),
        )
    }
}

internal suspend fun ApplicationCall.createRestChat(deps: BackendHttpDependencies) = clientRestErrors {
    val identity = restClientIdentity(deps)
    val key = uuid(request.header(IDEMPOTENCY_KEY))
    val bytes = clientRestBody()
    val input = if (bytes.isEmpty()) ClientRestCreate() else decodeClientRest<ClientRestCreate>(bytes)
    val created = deps.chatService.createClient(identity.userId, "rest:${identity.integrationId}:$key",
        "backend", null, input.tools, input.parameters, clientIntegrationId = identity.integrationId)
    respond(if (created.duplicate) HttpStatusCode.OK else HttpStatusCode.Created, ClientRestChatId(created.chat.id.toString()))
}

internal fun Route.clientRestRoutes(deps: BackendHttpDependencies) {
    val chatPath = "/v1/chats/{chatId}"
    post("$chatPath/turns") {
        call.clientRestCommand(deps) { chat, bytes ->
            val turn = call.decodeClientRest<ClientRestTurn>(bytes).toInput(chat.userId)
            val receipt = deps.publicClientService.submitRestTurn(chat, turn, deps.clientRestTransport.hasWebhook(chat))
            receipt.requireAccepted()
            call.respond(HttpStatusCode.Accepted, ClientRestThreadId(checkNotNull(receipt.threadId).toString()))
        }
    }.describeV1(
        operationId = "submitRestTurn",
        tag = BackendOpenApiTags.CHATS,
        summary = "Submit a client turn",
        description = "Use a globally unique UUID for turnId across all chats. Reuse it only to retry the same turn.",
    ) {
        parameters { uuidPathParameter("chatId", "Client chat ID.") }
        requestBody {
            jsonBody<ClientRestTurn> { it.copy(required = listOf("turnId", "deviceId"), example = turnExample) }
        }
        responses {
            jsonResponse<ClientRestThreadId>(HttpStatusCode.Accepted, "Accepted, or the saved receipt on an identical retry.")
            clientRestErrors()
        }
    }

    post("$chatPath/history") {
        call.clientRestCommand(deps) { chat, bytes ->
            val key = uuid(call.request.header(IDEMPOTENCY_KEY))
            val entries = call.decodeClientRest<List<ClientRestHistory>>(bytes)
            deps.publicClientService.appendRestHistory(chat, "history:$key", entries.map(ClientRestHistory::toInput)).requireAccepted()
            call.respond(HttpStatusCode.NoContent)
        }
    }.describeV1("appendRestHistory", BackendOpenApiTags.CHATS, "Append history without starting the agent") {
        parameters {
            uuidPathParameter("chatId", "Client chat ID.")
            header(IDEMPOTENCY_KEY) { required = true; schema = JsonSchema(type = JsonType.STRING, format = "uuid") }
        }
        requestBody { jsonBody<List<ClientRestHistory>>() }
        responses { emptyResponse(HttpStatusCode.NoContent, "History stored."); clientRestErrors() }
    }

    post("$chatPath/threads/{threadId}/cancel") {
        call.clientRestCommand(deps) { chat, bytes ->
            if (bytes.isNotEmpty()) throw ClientContractException("invalid_request", "Cancellation requires an empty body.")
            deps.publicClientService.cancelRestThread(chat, call.requireThreadId()).requireAccepted()
            call.respond(HttpStatusCode.NoContent)
        }
    }.describeV1("cancelRestThread", BackendOpenApiTags.CHATS, "Cancel a client thread") {
        parameters {
            uuidPathParameter("chatId", "Client chat ID.")
            uuidPathParameter("threadId", "ID returned when submitting the turn.")
        }
        responses { emptyResponse(HttpStatusCode.NoContent, "Cancellation accepted or thread already terminal."); clientRestErrors() }
    }

    get("$chatPath/turns/{turnId}/result") {
        call.clientRestErrors {
            val chat = requireRestChat(deps, restClientIdentity(deps))
            val saved = deps.clientDelivery.result(chat.userId, chat.id, uuid(parameters["turnId"]))
                ?: throw ClientContractException("not_found", "Turn not found.")
            val result = saved.result
            if (result == null) respond(HttpStatusCode.NoContent) else respond(result)
        }
    }.describeV1("getClientRestResult", BackendOpenApiTags.CHATS, "Read the saved final for a client turn") {
        parameters {
            uuidPathParameter("chatId", "Client chat ID.")
            uuidPathParameter("turnId", "Client-assigned turn ID.")
        }
        responses {
            jsonResponse<ClientRestResult>(HttpStatusCode.OK, "Saved final text, attachments or error.")
            emptyResponse(HttpStatusCode.NoContent, "The turn is still pending.")
            clientRestErrors()
        }
    }
}

private suspend inline fun ApplicationCall.clientRestCommand(deps: BackendHttpDependencies, command: (Chat, ByteArray) -> Unit) =
    clientRestErrors {
        val chat = requireRestChat(deps, restClientIdentity(deps))
        command(chat, clientRestBody())
    }

private class RestClientIdentity(val integrationId: String, val userId: String) {
    fun requireChat(chat: Chat): Chat {
        if (chat.clientIntegrationId != integrationId || chat.userId != userId) {
            throw ClientContractException("chat_not_found", "Chat not found.")
        }
        return chat
    }
}

private suspend fun ApplicationCall.restClientIdentity(deps: BackendHttpDependencies): RestClientIdentity {
    val proxyToken = trustedProxyCredential()
    val integrationId = deps.clientRestTransport.integrationId(proxyToken)
        ?: throw BackendV1Exception(HttpStatusCode.Unauthorized, "untrusted_proxy", "Trusted client authentication is required.")
    val user = resolveRequestIdentity(this, proxyToken, deps.ensureTrustedUser)
    return RestClientIdentity(integrationId, uuid(user.userId).toString())
}

private suspend fun ApplicationCall.requireRestChat(
    deps: BackendHttpDependencies,
    identity: RestClientIdentity,
): Chat = identity.requireChat(deps.publicClientService.requireChat(requireChatId(), "backend"))

internal suspend fun ApplicationCall.requireRestChatAccess(deps: BackendHttpDependencies, chat: Chat) {
    restClientIdentity(deps).requireChat(chat)
}

private suspend inline fun ApplicationCall.clientRestErrors(action: ApplicationCall.() -> Unit) {
    try {
        action()
    } catch (error: ClientContractException) {
        val code = if (error.code == "chat_not_found") "not_found" else error.code
        val status = when (code) {
            "not_found" -> HttpStatusCode.NotFound
            "thread_unavailable" -> HttpStatusCode.ServiceUnavailable
            "thread_closed", "idempotency_conflict" -> HttpStatusCode.Conflict
            else -> HttpStatusCode.BadRequest
        }
        respond(status, ClientRestError(code))
    } catch (error: BackendV1Exception) {
        val code = if (error.status == HttpStatusCode.Unauthorized) "unauthorized" else error.code
        respond(error.status, ClientRestError(code))
    }
}

private fun ConversationReceipt.requireAccepted() {
    error?.let { throw ClientContractException(it, "Client command failed.") }
}

private suspend fun ApplicationCall.clientRestBody(): ByteArray =
    receiveChannel().readRemaining(1_048_577).use { it.readByteArray() }.also {
        if (it.size > 1_048_576) throw ClientContractException("invalid_request", "Request body is too large.")
    }

private inline fun <reified T : Any> ApplicationCall.decodeClientRest(bytes: ByteArray): T {
    requireJsonContentV1()
    return try {
        clientFrameMapper.readerFor(object : TypeReference<T>() {}).readValue<T>(bytes)
            ?: throw ClientContractException("invalid_request", "A JSON payload is required.")
    } catch (error: IOException) {
        throw ClientContractException("invalid_request", "Malformed client request.")
    }
}

private fun uuid(raw: String?): UUID = raw?.let { runCatching { UUID.fromString(it) }.getOrNull()?.takeIf { id -> id.toString() == it } }
    ?: throw ClientContractException("invalid_request", "Expected a UUID.")

private fun Responses.Builder.clientRestErrors() {
    jsonResponse<ClientRestError>(HttpStatusCode.BadRequest, "Invalid request.")
    jsonResponse<ClientRestError>(HttpStatusCode.Unauthorized, "Trusted proxy authentication is required.")
    jsonResponse<ClientRestError>(HttpStatusCode.NotFound, "Chat, thread or turn not found.")
    jsonResponse<ClientRestError>(HttpStatusCode.Conflict, "The request conflicts with existing data.")
    jsonResponse<ClientRestError>(HttpStatusCode.ServiceUnavailable, "The active thread is unavailable on this instance.")
}

private val turnExample = GenericElement(mapOf(
    "turnId" to GenericElement("22222222-2222-4222-8222-222222222222"),
    "deviceId" to GenericElement("living-room"),
    "text" to GenericElement("And after that?"),
    "history" to GenericElement(listOf(
        GenericElement(mapOf("role" to GenericElement("user"), "text" to GenericElement("Which day comes after Monday?"))),
        GenericElement(mapOf("role" to GenericElement("assistant"), "text" to GenericElement("Tuesday."))),
    )),
))
