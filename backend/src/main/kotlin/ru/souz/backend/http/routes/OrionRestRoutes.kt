package ru.souz.backend.http.routes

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
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.client.ClientContractException
import ru.souz.backend.client.ClientThreadRoute
import ru.souz.backend.client.HandledClientFrame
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
import ru.souz.backend.http.requireChatId
import ru.souz.backend.http.requireJsonContentV1
import ru.souz.backend.http.requireThreadId
import ru.souz.backend.http.requireUserIdFromTrustedProxy
import ru.souz.backend.http.uuidPathParameter
import ru.souz.backend.http.v1ErrorResponses
import ru.souz.backend.security.canonicalClientUserId

private const val CHAT = "${BackendHttpRoutes.CHATS}/{chatId}"
private const val THREAD = "$CHAT/threads/{threadId}"
private const val MAX_COMMAND_BYTES = 1_048_576L
internal const val ORION_DEVICE_PARAM = "orionDeviceId"

internal fun Route.orionRestRoutes(deps: BackendHttpDependencies) {
    post("$CHAT/turns") {
        call.orionCommand<OrionTurnRequest>(deps) { chat, request ->
            deps.publicClientService.acceptMessage(chat, request.requestId, request.threadId, request.payload)
        }
    }.describeV1("submitOrionTurn", BackendOpenApiTags.CHATS, "Submit a client turn",
        "Commits ordered history and accepts work asynchronously. Reuse the same request ID and payload across REST and WS.") {
        parameters { uuidPathParameter("chatId", "Client chat UUID.") }
        requestBody {
            jsonBody<OrionTurnRequest>("Use a new request ID and the existing threadId to continue a turn.") {
                it.copy(example = OrionRestExamples.turn)
            }
        }
        responses {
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
        val result = deps.orionDelivery?.result(chat.userId, chat.id, threadId)
        if (result != null) {
            call.respond(result)
        } else {
            try {
                deps.publicClientService.threadStatus(chat, threadId)
            } catch (error: ClientContractException) {
                throw error.toPublicV1Exception()
            }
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
    command: (Chat, T) -> HandledClientFrame,
) {
    val chat = requireOrionChat(deps)
    requireJsonContentV1()
    val body = receiveChannel().readRemaining(MAX_COMMAND_BYTES + 1).use { it.readByteArray() }
    if (body.size > MAX_COMMAND_BYTES) {
        throw invalidV1Request("Client commands are limited to 1 MiB.")
    }
    val request = try {
        clientFrameMapper.readValue(body, T::class.java)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        throw invalidV1Request("Invalid client command body.")
    }
    val result = try {
        command(chat, request)
    } catch (route: ClientThreadRoute) {
        val forwarded = if (route.owner != null && requestHeader("X-Souz-Forwarded") == null) {
            deps.orionTransport?.forward(
                route.owner, this.request.path(), body, chat.userId,
                checkNotNull(this.request.header(BackendOpenApiSecurity.PROXY_AUTH_HEADER)).trim(),
            )
        } else null
        if (forwarded == null) throw route.toPublicV1Exception()
        respondText(forwarded.second, ContentType.Application.Json, HttpStatusCode.fromValue(forwarded.first))
        return
    } catch (error: ClientContractException) {
        throw error.toPublicV1Exception()
    }

    val receipt = clientFrameMapper.valueToTree<JsonNode>(result.response)
    if (receipt.path("status").asText() != "accepted") {
        val error = receipt.path("error")
        throw ClientContractException(error.path("code").asText(), error.path("message").asText()).toPublicV1Exception()
    }
    respond(HttpStatusCode.Accepted, result.response)
}

private suspend fun ApplicationCall.requireOrionChat(deps: BackendHttpDependencies): Chat {
    val userId = canonicalClientUserId(requireUserIdFromTrustedProxy())
    val chat = try {
        deps.publicClientService.requireChat(requireChatId(), "backend")
    } catch (error: ClientContractException) {
        throw error.toPublicV1Exception()
    }
    if (chat.userId != userId || chat.clientIntegrationId == null) {
        throw ClientContractException("chat_not_found", "Chat not found.").toPublicV1Exception()
    }
    try {
        requireClientChatIdentity(deps, chat)
    } catch (error: ClientContractException) {
        throw error.toPublicV1Exception()
    }
    return chat
}

internal fun ApplicationCall.clientIntegrationId(deps: BackendHttpDependencies): String? {
    val token = requestHeader(BackendOpenApiSecurity.PROXY_AUTH_HEADER)?.trim() ?: return null
    val configured = deps.trustedProxyToken()?.trim()?.takeIf(String::isNotEmpty)
    if (configured != null && MessageDigest.isEqual(configured.encodeToByteArray(), token.encodeToByteArray())) {
        return LEGACY_CLIENT_INTEGRATION
    }
    return deps.orionTransport?.integrationId(token)
}

internal fun ApplicationCall.clientIdentityUser(): String? =
    requestHeader(BackendOpenApiSecurity.USER_IDENTITY_HEADER)?.let(::canonicalClientUserId)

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

private fun ApplicationCall.requestHeader(name: String): String? = request.header(name)
