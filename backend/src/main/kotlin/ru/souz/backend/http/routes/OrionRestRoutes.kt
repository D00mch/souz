package ru.souz.backend.http.routes

import com.fasterxml.jackson.core.JsonProcessingException
import com.fasterxml.jackson.databind.JsonNode
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readRemaining
import java.security.MessageDigest
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.client.ClientContractException
import ru.souz.backend.client.ClientThreadRoute
import ru.souz.backend.client.HistoryAppendAck
import ru.souz.backend.client.LEGACY_CLIENT_INTEGRATION
import ru.souz.backend.client.MessageSubmitAck
import ru.souz.backend.client.OrionCancelRequest
import ru.souz.backend.client.OrionDeliveryEvent
import ru.souz.backend.client.OrionHistoryRequest
import ru.souz.backend.client.OrionTurnRequest
import ru.souz.backend.client.ThreadCancelAck
import ru.souz.backend.http.BackendHttpDependencies
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.http.BackendOpenApiSecurity
import ru.souz.backend.http.BackendOpenApiTags
import ru.souz.backend.http.clientFrameMapper
import ru.souz.backend.http.describeV1
import ru.souz.backend.http.invalidV1Request
import ru.souz.backend.http.jsonBody
import ru.souz.backend.http.jsonResponse
import ru.souz.backend.http.nonNegativeLongQueryParameter
import ru.souz.backend.http.queryNonNegativeLong
import ru.souz.backend.http.requireChatId
import ru.souz.backend.http.requireJsonContentV1
import ru.souz.backend.http.requireThreadId
import ru.souz.backend.http.uuidPathParameter
import ru.souz.backend.http.v1ErrorResponses
import ru.souz.backend.security.canonicalClientUserId

private const val CHAT = "${BackendHttpRoutes.CHATS}/{chatId}"
private const val THREAD = "$CHAT/threads/{threadId}"
private const val MAX_COMMAND_BYTES = 1_048_576L
internal const val ORION_DEVICE_PARAM = "orionDeviceId"

internal fun Route.orionRestRoutes(deps: BackendHttpDependencies) {
    post("$CHAT/turns") {
        val waitSeconds = call.queryNonNegativeLong("waitSeconds")?.coerceAtMost(30) ?: 0
        call.orionCommand<OrionTurnRequest>(deps, waitSeconds) { chat, request ->
            deps.publicClientService.acceptMessage(chat, request.requestId, request.threadId, request.payload)
        }
    }.describeV1("submitOrionTurn", BackendOpenApiTags.CHATS, "Submit a client turn",
        "Commits ordered history and accepts work asynchronously. Reuse the same request ID and payload across REST and WS.") {
        parameters {
            uuidPathParameter("chatId", "Client chat UUID.")
            nonNegativeLongQueryParameter("waitSeconds", "Wait up to 30 seconds for the final answer. Default 0.")
        }
        requestBody {
            jsonBody<OrionTurnRequest>("Use a new request ID and the existing threadId to continue a turn.") {
                it.copy(example = OrionRestExamples.turn)
            }
        }
        responses {
            jsonResponse<OrionDeliveryEvent>(HttpStatusCode.OK, "Final answer for the submitted turn.")
            jsonResponse<MessageSubmitAck>(HttpStatusCode.Accepted, "Original receipt. Retries set duplicate to true.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.Forbidden, HttpStatusCode.NotFound,
                HttpStatusCode.Conflict, HttpStatusCode.ServiceUnavailable)
        }
    }

    post("$CHAT/history") {
        call.orionCommand<OrionHistoryRequest>(deps) { chat, request ->
            deps.publicClientService.appendHistory(chat, request.requestId, request.payload)
        }
    }.describeV1("appendOrionHistory", BackendOpenApiTags.CHATS, "Append history without running the agent") {
        parameters { uuidPathParameter("chatId", "Client chat UUID.") }
        requestBody { jsonBody<OrionHistoryRequest> { it.copy(example = OrionRestExamples.history) } }
        responses {
            jsonResponse<HistoryAppendAck>(HttpStatusCode.Accepted, "Original history receipt.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound, HttpStatusCode.Conflict)
        }
    }

    post("$THREAD/cancel") {
        call.orionCommand<OrionCancelRequest>(deps) { chat, request ->
            deps.publicClientService.cancelThread(chat, request.requestId, call.requireThreadId().toString(), request.reason)
        }
    }.describeV1("cancelOrionThread", BackendOpenApiTags.CHATS, "Cancel an active client thread") {
        parameters {
            uuidPathParameter("chatId", "Client chat UUID.")
            uuidPathParameter("threadId", "Thread UUID from the receipt.")
        }
        requestBody { jsonBody<OrionCancelRequest> { it.copy(example = OrionRestExamples.cancel) } }
        responses {
            jsonResponse<ThreadCancelAck>(HttpStatusCode.Accepted, "Cancellation receipt.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound, HttpStatusCode.Conflict, HttpStatusCode.ServiceUnavailable)
        }
    }

    get("$THREAD/result") {
        val chat = call.requireOrionChat(deps)
        val threadId = call.requireThreadId()
        val result = deps.orionDelivery.result(chat.userId, chat.id, threadId)
        if (result != null) {
            call.respond(result)
        } else {
            deps.publicClientService.threadStatus(chat, threadId)
            call.respond(HttpStatusCode.NoContent)
        }
    }.describeV1("getOrionThreadResult", BackendOpenApiTags.CHATS, "Read the stored terminal result",
        "Usable on any pod. The event identity matches the webhook and the delivery tool.") {
        parameters {
            uuidPathParameter("chatId", "Client chat UUID.")
            uuidPathParameter("threadId", "Thread UUID from the receipt.")
        }
        responses {
            jsonResponse<OrionDeliveryEvent>(HttpStatusCode.OK, "Stored terminal result.")
            response(HttpStatusCode.NoContent.value) { description = "The thread has no terminal result yet." }
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }
}

private suspend inline fun <reified T : Any> ApplicationCall.orionCommand(
    deps: BackendHttpDependencies,
    waitSeconds: Long = 0,
    command: (Chat, T) -> JsonNode,
) {
    val chat = requireOrionChat(deps)
    requireJsonContentV1()
    val body = receiveChannel().readRemaining(MAX_COMMAND_BYTES + 1).use { it.readByteArray() }
    if (body.size > MAX_COMMAND_BYTES) {
        throw invalidV1Request("Client commands are limited to 1 MiB.")
    }
    val dto = try {
        clientFrameMapper.readValue(body, T::class.java) ?: throw invalidV1Request("Client commands require a JSON object.")
    } catch (_: JsonProcessingException) {
        throw invalidV1Request("Invalid client command body.")
    }
    val receipt = try {
        command(chat, dto)
    } catch (route: ClientThreadRoute) {
        val owner = route.owner ?: throw route
        if (request.header("X-Souz-Forwarded") != null) throw route
        // The owner handles admission. The ingress applies waitSeconds to the shared result below.
        val (status, reply) = deps.orionTransport.forward(
            owner, request.path(), body, chat.userId, checkNotNull(request.header(BackendOpenApiSecurity.PROXY_AUTH_HEADER)).trim(),
        ) ?: throw route
        if (status != HttpStatusCode.Accepted.value) {
            respondText(reply, ContentType.Application.Json, HttpStatusCode.fromValue(status))
            return
        }
        clientFrameMapper.readTree(reply)
    }
    receipt["error"]?.takeUnless(JsonNode::isNull)?.let {
        throw ClientContractException(it.path("code").asText(), it.path("message").asText())
    }
    if (waitSeconds > 0 && !receipt.path("duplicate").asBoolean()) {
        val threadId = UUID.fromString(receipt.path("thread").path("id").asText())
        val result = awaitOrionResult(waitSeconds) { deps.orionDelivery.result(chat.userId, chat.id, threadId) }
        if (result != null && result.requestId == receipt.path("requestId").asText()) {
            respond(HttpStatusCode.OK, result)
            return
        }
    }
    respond(HttpStatusCode.Accepted, receipt)
}

internal suspend fun awaitOrionResult(waitSeconds: Long, read: suspend () -> OrionDeliveryEvent?): OrionDeliveryEvent? =
    withTimeoutOrNull(waitSeconds.seconds) {
        var terminal = read()
        while (terminal == null) {
            delay(250.milliseconds)
            terminal = read()
        }
        terminal
    } ?: read() // Include results committed during the last polling interval.

private suspend fun ApplicationCall.requireOrionChat(deps: BackendHttpDependencies): Chat {
    val chat = deps.publicClientService.requireChat(requireChatId(), "backend")
    if (chat.clientIntegrationId == null) throw ClientContractException("chat_not_found", "Chat not found.")
    requireClientChatIdentity(deps, chat)
    return chat
}

internal fun ApplicationCall.clientIntegrationId(deps: BackendHttpDependencies): String? {
    val token = request.header(BackendOpenApiSecurity.PROXY_AUTH_HEADER)?.trim() ?: return null
    val configured = deps.trustedProxyToken()?.trim()?.takeIf(String::isNotEmpty)
    if (configured != null && MessageDigest.isEqual(configured.encodeToByteArray(), token.encodeToByteArray())) {
        return LEGACY_CLIENT_INTEGRATION
    }
    return deps.orionTransport.integrationId(token)
}

internal fun ApplicationCall.clientIdentityUser(): String? =
    request.header(BackendOpenApiSecurity.USER_IDENTITY_HEADER)?.let(::canonicalClientUserId)

internal fun ApplicationCall.requireClientChatIdentity(deps: BackendHttpDependencies, chat: Chat) {
    val integration = clientIntegrationId(deps)
    val allowed = if (chat.clientIntegrationId == null) {
        integration == null || integration == LEGACY_CLIENT_INTEGRATION
    } else {
        chat.clientIntegrationId == integration && clientIdentityUser() == chat.userId
    }
    if (!allowed) {
        throw ClientContractException("chat_not_found", "Chat not found.")
    }
}
