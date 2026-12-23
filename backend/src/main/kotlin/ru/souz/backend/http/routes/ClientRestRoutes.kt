package ru.souz.backend.http.routes

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.core.type.TypeReference
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.HttpMethod
import io.ktor.openapi.GenericElement
import io.ktor.openapi.JsonSchema
import io.ktor.openapi.JsonType
import io.ktor.openapi.Operation
import io.ktor.openapi.Parameters
import io.ktor.openapi.Responses
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readRemaining
import java.io.IOException
import java.time.Instant
import kotlinx.io.readByteArray
import java.util.UUID
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.client.ClientAttachment
import ru.souz.backend.client.ClientContractException
import ru.souz.backend.client.ClientDevice
import ru.souz.backend.client.ClientRequestMeta
import ru.souz.backend.client.ClientToolDefinition
import ru.souz.backend.client.ConversationTurn
import ru.souz.backend.client.HistoryAppendPayload
import ru.souz.backend.client.HistoryToolCallContent
import ru.souz.backend.client.PublicThreadStatusResponse
import ru.souz.backend.client.ClientRestResult
import ru.souz.backend.client.ClientThreadOwner
import ru.souz.backend.client.RecognizedTextContent
import ru.souz.backend.client.REST_FORWARDED
import ru.souz.backend.execution.repository.ClientThreadCursor
import ru.souz.backend.http.BackendHttpDependencies
import ru.souz.backend.http.BackendOpenApiTags
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.http.clientFrameMapper
import ru.souz.backend.http.describeV1
import ru.souz.backend.http.emptyResponse
import ru.souz.backend.http.jsonBody
import ru.souz.backend.http.jsonResponse
import ru.souz.backend.http.positiveIntQueryParameter
import ru.souz.backend.http.queryPositiveInt
import ru.souz.backend.http.requireChatId
import ru.souz.backend.http.requireJsonContentV1
import ru.souz.backend.http.requireThreadId
import ru.souz.backend.http.uuidPathParameter
import ru.souz.backend.security.resolveRequestIdentity
import ru.souz.backend.security.trustedProxyCredential
import ru.souz.jobs.JobInfo
import ru.souz.jobs.JobSchedule
import ru.souz.jobs.JobStatus

internal const val IDEMPOTENCY_KEY = "Idempotency-Key"
private val clientRestPaths = Regex("/v1/chats/[^/]+/(turns|result|history|threads/[^/]+/cancel)")

internal fun ApplicationCall.isClientRestRequest(): Boolean = when (val path = request.path()) {
    "/v1/chats" -> request.httpMethod == HttpMethod.Post && request.header(IDEMPOTENCY_KEY) != null
    "/v1/threads", "/v1/scheduled-tasks" -> request.httpMethod == HttpMethod.Get
    else -> clientRestPaths.matches(path)
}

internal data class ClientRestCreate(val tools: List<ClientToolDefinition> = emptyList(), val parameters: Map<String, String> = emptyMap())
internal data class ClientRestChatId(val chatId: String)
internal data class ClientRestThreadId(val threadId: String)
internal data class ClientRestError(val error: String)
internal data class ClientRestThreadPage(val items: List<PublicThreadStatusResponse>, val nextCursor: String? = null)
internal data class ScheduledTaskPage(val items: List<ScheduledTaskSummary>, val nextCursor: String?)
internal data class ScheduledTaskSummary(
    val taskId: String,
    val title: String,
    val status: String,
    val scheduledAt: String,
    val cron: String?,
    val timeZone: String?,
    val lastRunAt: String?,
)

private fun JobInfo.summary(): ScheduledTaskSummary {
    val recurring = schedule as? JobSchedule.Cron
    return ScheduledTaskSummary(id.toString(), title, status.name.lowercase(), scheduledAt.toString(),
        recurring?.expression, recurring?.timeZone, lastFinishedAt?.toString())
}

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
    val deviceId: String,
    val threadId: String? = null,
    val text: String? = null,
    val source: String? = null,
    val deviceType: String,
    val capabilities: List<String> = emptyList(),
    val locale: String? = null,
    val timeZone: String? = null,
    val history: List<ClientRestHistory> = emptyList(),
    val attachments: List<ClientAttachment> = emptyList(),
) {
    fun toInput(userId: String, key: UUID): ConversationTurn {
        val deviceCapabilities = capabilities.toSet()
        if (deviceId.length > 128 || deviceId.any(Char::isISOControl) || deviceType.isBlank() ||
            deviceType.any(Char::isISOControl) || deviceCapabilities.size != capabilities.size ||
            (text == null && source != null) || (text != null && text.length > 32_000) || history.size > 64
        ) throw ClientContractException("invalid_request", "Invalid turn.")
        return ConversationTurn(
            key.toString(), threadId?.let(::uuid),
            ClientDevice(userId, deviceId, deviceType, deviceCapabilities),
            text?.let { RecognizedTextContent("text", source ?: "text", it) },
            ClientRequestMeta(locale, timeZone).takeIf { locale != null || timeZone != null },
            attachments, history.map(ClientRestHistory::toInput),
        )
    }
}

internal suspend fun ApplicationCall.createRestChat(deps: BackendHttpDependencies) {
    val identity = restClientIdentity(deps)
    val key = uuid(request.header(IDEMPOTENCY_KEY))
    val bytes = clientRestBody()
    val input = if (bytes.isEmpty()) ClientRestCreate() else decodeClientRest<ClientRestCreate>(bytes)
    val created = deps.chatService.createClient(identity.userId, "rest:${identity.integrationId}:$key",
        "backend", null, input.tools, input.parameters, clientIntegrationId = identity.integrationId)
    respond(if (created.duplicate) HttpStatusCode.OK else HttpStatusCode.Created, ClientRestChatId(created.chat.id.toString()))
}

private fun ApplicationCall.activeOnly(): Boolean = when (request.queryParameters["scope"]) {
    null, "all" -> false
    "active" -> true
    else -> throw ClientContractException("invalid_request", "Expected scope=all or scope=active.")
}

private inline fun <reified T : Any> Operation.Builder.listPage() {
    parameters {
        query("scope") {
            description = "all (default) or active."
            schema = JsonSchema(type = JsonType.STRING, enum = listOf(GenericElement("all"), GenericElement("active")),
                default = GenericElement("all"))
        }
        positiveIntQueryParameter("limit", "Page size, capped at 100.", 25)
        query("cursor") { description = "The nextCursor returned by the previous page."; schema = JsonSchema(type = JsonType.STRING) }
    }
    responses {
        jsonResponse<T>(HttpStatusCode.OK, "One page, newest first.")
        jsonResponse<ClientRestError>(HttpStatusCode.BadRequest, "Invalid scope, limit or cursor.")
        jsonResponse<ClientRestError>(HttpStatusCode.Unauthorized, "Trusted proxy authentication is required.")
    }
}

internal fun Route.clientRestRoutes(deps: BackendHttpDependencies) {
    val chatPath = "/v1/chats/{chatId}"
    get("/v1/threads") {
        val identity = call.restClientIdentity(deps)
        val cursor = call.request.queryParameters["cursor"]?.let(::parseThreadCursor)
        val limit = call.queryPositiveInt("limit", 25, 100)
        val threads = deps.publicClientService.listRestThreads(identity.userId, identity.integrationId, call.activeOnly(), cursor, limit + 1)
        val items = threads.take(limit)
        val nextCursor = items.lastOrNull()?.takeIf { threads.size > limit }?.let { "${it.startedAt}/${it.threadId}" }
        call.respond(ClientRestThreadPage(items, nextCursor))
    }.describeV1("listRestThreads", BackendOpenApiTags.CHATS, "List the user's client threads",
        "Returns chat threads for the authenticated user and integration, newest first. Scheduled tasks are excluded.",
    ) { listPage<ClientRestThreadPage>() }

    get("/v1/scheduled-tasks") {
        val owner = call.restClientIdentity(deps).userId
        val page = deps.jobService.listJobs(
            owner, call.queryPositiveInt("limit", 25, 100), call.request.queryParameters["cursor"]?.let(::uuid),
            includeInactive = !call.activeOnly(),
        )
        call.respond(ScheduledTaskPage(page.items.map { it.summary() }, page.nextCursor?.toString()))
    }.describeV1("listScheduledTasks", BackendOpenApiTags.EXECUTIONS, "List the user's scheduled tasks",
        "User-wide one-off and recurring tasks. Active includes pending and running. " +
            "Dispatch statuses are ${JobStatus.entries.joinToString { it.name.lowercase() }}. " +
            "scheduledAt is the scheduled time of the current or last occurrence. Recurring tasks include cron and timeZone.",
    ) { listPage<ScheduledTaskPage>() }

    post("$chatPath/turns") {
        call.clientRestCommand(deps) { chat, bytes ->
            val turn = call.decodeClientRest<ClientRestTurn>(bytes).toInput(chat.userId, uuid(call.request.header(IDEMPOTENCY_KEY)))
            val threadId = deps.publicClientService.submitRestTurn(chat, turn, deps.clientRestTransport.hasWebhook(chat))
            call.respond(HttpStatusCode.Accepted, ClientRestThreadId(threadId.toString()))
        }
    }.describeV1(
        operationId = "submitRestTurn",
        tag = BackendOpenApiTags.CHATS,
        summary = "Submit a client turn",
        description = "Creates the chat if missing. Use a fresh Idempotency-Key per turn and reuse it only for identical retries. " +
            "Optional history contains up to 64 ordered entries. The final result is delivered asynchronously.",
    ) {
        parameters { clientWriteParameters() }
        requestBody {
            jsonBody<ClientRestTurn> { it.copy(required = listOf("deviceId", "deviceType"), example = turnExample) }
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
            deps.publicClientService.appendRestHistory(chat, "history:$key", entries.map(ClientRestHistory::toInput))
            call.respond(HttpStatusCode.NoContent)
        }
    }.describeV1("appendRestHistory", BackendOpenApiTags.CHATS, "Append history without starting the agent",
        "Creates the chat if missing. Append 1 to 64 ordered entries. Use a fresh Idempotency-Key per batch.",
    ) {
        parameters { clientWriteParameters() }
        requestBody { jsonBody<List<ClientRestHistory>> { it.copy(minItems = 1, maxItems = 64, example = historyExample) } }
        responses { emptyResponse(HttpStatusCode.NoContent, "History stored."); clientRestErrors() }
    }

    post("$chatPath/threads/{threadId}/cancel") {
        call.clientRestCommand(deps, existing = true) { chat, bytes ->
            if (bytes.isNotEmpty()) throw ClientContractException("invalid_request", "Cancellation requires an empty body.")
            deps.publicClientService.cancelRestThread(chat, call.requireThreadId())
            call.respond(HttpStatusCode.NoContent)
        }
    }.describeV1("cancelRestThread", BackendOpenApiTags.CHATS, "Cancel a client thread") {
        parameters {
            uuidPathParameter("chatId", "Client chat ID.")
            uuidPathParameter("threadId", "ID returned when submitting the turn.")
        }
        responses { emptyResponse(HttpStatusCode.NoContent, "Cancellation accepted or thread already terminal."); clientRestErrors() }
    }

    get("$chatPath/result") {
        val chat = call.requireRestChatAccess(deps)
        val result = deps.clientDelivery.result(chat.userId, chat.id)
        if (result == null) call.respond(HttpStatusCode.NoContent) else call.respond(result)
    }.describeV1("getClientRestResult", BackendOpenApiTags.CHATS, "Read the result of the latest accepted turn") {
        parameters {
            uuidPathParameter("chatId", "Client chat ID.")
        }
        responses {
            jsonResponse<ClientRestResult>(HttpStatusCode.OK, "Saved final text, attachments or error.")
            emptyResponse(HttpStatusCode.NoContent, "No turn yet or the latest turn is pending.")
            clientRestErrors()
        }
    }
}

private fun Parameters.Builder.clientWriteParameters() {
    uuidPathParameter("chatId", "Client-assigned chat ID, stable across turns.")
    header(IDEMPOTENCY_KEY) { required = true; schema = JsonSchema(type = JsonType.STRING, format = "uuid") }
}

private suspend inline fun ApplicationCall.clientRestCommand(
    deps: BackendHttpDependencies,
    existing: Boolean = false,
    command: (Chat, ByteArray) -> Unit,
) {
    val chat = if (existing) requireRestChatAccess(deps) else {
        val identity = restClientIdentity(deps)
        val now = Instant.now()
        Chat(requireChatId(), identity.userId, null, false, now, now, clientIntegrationId = identity.integrationId)
    }
    val body = clientRestBody()
    try {
        command(chat, body)
    } catch (route: ClientThreadOwner) {
        val forwarded = if (request.header(REST_FORWARDED) == null) {
            deps.clientRestTransport.forward(
                route.owner, request.path(), chat.userId, checkNotNull(trustedProxyCredential()), body, request.header(IDEMPOTENCY_KEY),
            )
        } else null
        if (forwarded == null) throw ClientContractException("thread_unavailable", "The thread owner is unavailable.")
        val status = HttpStatusCode.fromValue(forwarded.statusCode())
        if (status == HttpStatusCode.NoContent) respond(status)
        else respondBytes(forwarded.body(), ContentType.Application.Json, status)
    }
}

private class RestClientIdentity(val integrationId: String, val userId: String)

private suspend fun ApplicationCall.restClientIdentity(deps: BackendHttpDependencies): RestClientIdentity {
    val proxyToken = trustedProxyCredential()
    val integrationId = deps.clientRestTransport.integrationId(proxyToken)
        ?: throw BackendV1Exception(HttpStatusCode.Unauthorized, "untrusted_proxy", "Trusted client authentication is required.")
    val user = resolveRequestIdentity(this, proxyToken, deps.ensureTrustedUser)
    return RestClientIdentity(integrationId, uuid(user.userId).toString())
}

internal suspend fun ApplicationCall.requireRestChatAccess(deps: BackendHttpDependencies, loaded: Chat? = null): Chat {
    val identity = restClientIdentity(deps)
    val chat = loaded ?: deps.publicClientService.requireChat(requireChatId(), "backend")
    if (chat.clientIntegrationId != identity.integrationId || chat.userId != identity.userId) {
        throw ClientContractException("chat_not_found", "Chat not found.")
    }
    return chat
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

private fun parseThreadCursor(value: String): ClientThreadCursor {
    val parts = value.split('/', limit = 2)
    val startedAt = runCatching { Instant.parse(parts[0]) }.getOrNull()
        ?.takeIf { it.epochSecond in -62_167_219_200L..253_402_300_799L }
    if (startedAt == null || parts.size != 2) throw ClientContractException("invalid_request", "Invalid thread cursor.")
    return ClientThreadCursor(startedAt, uuid(parts[1]))
}

private fun Responses.Builder.clientRestErrors() {
    jsonResponse<ClientRestError>(HttpStatusCode.BadRequest, "Invalid request.")
    jsonResponse<ClientRestError>(HttpStatusCode.Unauthorized, "Trusted proxy authentication is required.")
    jsonResponse<ClientRestError>(HttpStatusCode.NotFound, "Chat or thread not found.")
    jsonResponse<ClientRestError>(HttpStatusCode.Conflict, "The request conflicts with existing data.")
    jsonResponse<ClientRestError>(HttpStatusCode.ServiceUnavailable, "The active thread owner is unavailable.")
}

private val historyExample = GenericElement(listOf(
    GenericElement(mapOf("role" to GenericElement("user"), "text" to GenericElement("Which day comes after Monday?"))),
    GenericElement(mapOf("role" to GenericElement("assistant"), "text" to GenericElement("Tuesday."))),
))

private val turnExample = GenericElement(mapOf(
    "deviceType" to GenericElement("SBERBOOM_AURA"),
    "deviceId" to GenericElement("living-room"),
    "text" to GenericElement("And after that?"),
    "history" to historyExample,
))
