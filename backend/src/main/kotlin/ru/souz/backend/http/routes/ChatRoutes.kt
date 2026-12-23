package ru.souz.backend.http.routes

import io.ktor.http.HttpStatusCode
import io.ktor.openapi.JsonSchema
import io.ktor.openapi.JsonType
import io.ktor.openapi.GenericElement
import io.ktor.openapi.ReferenceOr
import io.ktor.openapi.jsonSchema
import io.ktor.openapi.reflect.ReflectionJsonSchemaInference
import io.ktor.server.request.header
import io.ktor.server.application.call
import io.ktor.server.response.respond
import io.ktor.server.request.receiveText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import ru.souz.backend.http.BackendHttpDependencies
import ru.souz.backend.http.BackendHttpRoutes
import ru.souz.backend.http.BackendOpenApiSchemas
import ru.souz.backend.http.BackendOpenApiSecurity
import ru.souz.backend.http.BackendOpenApiTags
import ru.souz.backend.http.BackendV1CancelExecutionResponse
import ru.souz.backend.http.BackendV1ChatDto
import ru.souz.backend.http.BackendV1ErrorEnvelope
import ru.souz.backend.http.BackendV1ChatsResponse
import ru.souz.backend.http.BackendV1Exception
import ru.souz.backend.http.BackendV1UpdateChatTitleRequest
import ru.souz.backend.http.DEFAULT_CHAT_LIMIT
import ru.souz.backend.http.MAX_CHAT_LIMIT
import ru.souz.backend.http.clientTypeQueryParameter
import ru.souz.backend.http.describeV1
import ru.souz.backend.http.invalidV1Request
import ru.souz.backend.http.jsonBody
import ru.souz.backend.http.jsonResponse
import ru.souz.backend.http.positiveIntQueryParameter
import ru.souz.backend.http.queryBoolean
import ru.souz.backend.http.queryPositiveInt
import ru.souz.backend.http.receiveOrV1BadRequest
import ru.souz.backend.http.requireChatId
import ru.souz.backend.http.requireExecutionId
import ru.souz.backend.http.requireJsonContentV1
import ru.souz.backend.http.requireThreadId
import ru.souz.backend.http.requireUserIdFromTrustedProxy
import ru.souz.backend.http.toDto
import ru.souz.backend.http.toResponse
import ru.souz.backend.http.strictBooleanQueryParameter
import ru.souz.backend.http.uuidPathParameter
import ru.souz.backend.http.v1ErrorResponses
import ru.souz.backend.client.ClientChatDto
import ru.souz.backend.client.ClientContractException
import ru.souz.backend.client.CreateClientChatRequest
import ru.souz.backend.client.CreateClientChatResponse
import ru.souz.backend.client.PublicThreadStatusResponse
import ru.souz.backend.client.supportedClientTypes
import ru.souz.backend.http.describePublic
import ru.souz.backend.http.clientFrameMapper
import java.util.UUID
import ru.souz.backend.chat.service.CreateClientChatResult

internal fun Route.chatRoutes(deps: BackendHttpDependencies) {
    get(BackendHttpRoutes.CHATS) {
        val limit = call.queryPositiveInt("limit", DEFAULT_CHAT_LIMIT, MAX_CHAT_LIMIT)
        val includeArchived = call.queryBoolean("includeArchived", defaultValue = false)
        call.respond(
            deps.chatService.list(
                userId = call.requireUserIdFromTrustedProxy(),
                limit = limit,
                includeArchived = includeArchived,
            ).let { page ->
                BackendV1ChatsResponse(
                    items = page.items.map { it.toDto() },
                    nextCursor = page.nextCursor,
                )
            }
        )
    }.describeV1(
        operationId = "listChats",
        tag = BackendOpenApiTags.CHATS,
        summary = "List chats",
        description = "Lists chats owned by the trusted user.",
    ) {
        parameters {
            positiveIntQueryParameter(
                name = "limit",
                defaultValue = DEFAULT_CHAT_LIMIT,
                description = "Requested page size. Values above $MAX_CHAT_LIMIT are accepted and clamped to $MAX_CHAT_LIMIT.",
            )
            strictBooleanQueryParameter(
                name = "includeArchived",
                defaultValue = false,
                description = "Whether archived chats are included; only the literal values true and false are accepted.",
            )
        }
        responses {
            jsonResponse<BackendV1ChatsResponse>(HttpStatusCode.OK, "Owned chats.")
            v1ErrorResponses(HttpStatusCode.BadRequest)
        }
    }

    post(BackendHttpRoutes.CHATS) {
        if (call.request.header(IDEMPOTENCY_KEY) != null) {
            call.createRestChat(deps)
            return@post
        }
        call.requireJsonContentV1()
        val request = try {
            clientFrameMapper.readValue(call.receiveText(), CreateClientChatRequest::class.java)
        } catch (_: Exception) {
            throw invalidV1Request("Request body does not match CreateChatRequest.")
        }
        val result = deps.createClientChat(request)
        call.respond(
            if (result.duplicate) HttpStatusCode.OK else HttpStatusCode.Created,
            CreateClientChatResponse(
                requestId = result.chat.requestId,
                duplicate = result.duplicate,
                chat = ClientChatDto(
                    id = result.chat.id.toString(),
                    title = result.chat.title,
                ),
            ),
        )
    }.describePublic(
        operationId = "createClientChat",
        tag = BackendOpenApiTags.CHATS,
        summary = "Create a chat",
        description = "Set Idempotency-Key and the trusted identity headers for a REST client chat. The body is optional.",
    ) {
        security { requirement(clientRestSecurity); requirement(emptyMap()) }
        parameters { header(IDEMPOTENCY_KEY) { schema = JsonSchema(type = JsonType.STRING, format = "uuid") } }
        requestBody {
            jsonBody<ClientRestCreate> {
                JsonSchema(anyOf = listOf(ReferenceOr.Value(it.copy(required = emptyList())),
                    ReferenceOr.Value(ReflectionJsonSchemaInference.Default.jsonSchema<CreateClientChatRequest>())),
                    example = GenericElement(mapOf("parameters" to GenericElement(mapOf("voice" to GenericElement("sber"))))))
            }
            required = false
        }
        responses {
            listOf(HttpStatusCode.OK, HttpStatusCode.Created).forEach { status ->
                jsonResponse<ClientRestChatId>(status, "The chat or its saved receipt.") {
                    JsonSchema(anyOf = listOf(ReferenceOr.Value(it),
                        ReferenceOr.Value(ReflectionJsonSchemaInference.Default.jsonSchema<CreateClientChatResponse>())))
                }
            }
            listOf(HttpStatusCode.BadRequest, HttpStatusCode.Unauthorized, HttpStatusCode.Conflict,
                HttpStatusCode.InternalServerError).forEach { status ->
                jsonResponse<ClientRestError>(status, status.description) {
                    JsonSchema(anyOf = listOf(ReferenceOr.Value(it),
                        ReferenceOr.Value(ReflectionJsonSchemaInference.Default.jsonSchema<BackendV1ErrorEnvelope>())))
                }
            }
        }
    }

    get(BackendHttpRoutes.CHAT_THREAD_PATTERN) {
        val chatId = call.requireChatId()
        val threadId = call.requireThreadId()
        val clientType = call.request.queryParameters["clientType"]?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw invalidV1Request("clientType is required.")
        if (clientType !in supportedClientTypes) {
            throw invalidV1Request("clientType must be backend or mobile_app.")
        }
        val response = try {
            val chat = deps.publicClientService.requireChat(chatId, clientType)
            if (chat.clientIntegrationId != null) call.requireRestChatAccess(deps, chat)
            deps.publicClientService.threadStatus(chat, threadId)
        } catch (error: ClientContractException) {
            throw error.toPublicV1Exception()
        }
        call.respond(response)
    }.describePublic(
        operationId = "getClientThreadStatus",
        tag = BackendOpenApiTags.CHATS,
        summary = "Get public thread status",
        description = "Returns the current thread status. REST client chats require trusted identity headers.",
    ) {
        security { requirement(clientRestSecurity); requirement(emptyMap()) }
        parameters {
            uuidPathParameter("chatId", "Public chat UUID.")
            uuidPathParameter("threadId", "Thread UUID returned in a message acknowledgement.")
            clientTypeQueryParameter()
        }
        responses {
            jsonResponse<PublicThreadStatusResponse>(HttpStatusCode.OK, "Current thread status.")
            jsonResponse<BackendV1ErrorEnvelope>(HttpStatusCode.BadRequest, "Invalid request.")
            jsonResponse<BackendV1ErrorEnvelope>(HttpStatusCode.NotFound, "Chat or thread not found.")
            jsonResponse<BackendV1ErrorEnvelope>(HttpStatusCode.InternalServerError, "Internal server error.")
        }
    }

    patch(BackendHttpRoutes.CHAT_TITLE_PATTERN) {
        call.requireJsonContentV1()
        val request = call.receiveOrV1BadRequest<BackendV1UpdateChatTitleRequest>()
        call.respond(
            deps.chatService.updateTitle(
                userId = call.requireUserIdFromTrustedProxy(),
                chatId = call.requireChatId(),
                title = request.title,
            ).toDto(),
        )
    }.describeV1(
        operationId = "updateChatTitle",
        tag = BackendOpenApiTags.CHATS,
        summary = "Update a chat title",
        description = "Replaces the title of a chat owned by the trusted user.",
    ) {
        parameters { uuidPathParameter("chatId", "Owned chat UUID.") }
        requestBody {
            jsonBody<BackendV1UpdateChatTitleRequest>(
                description = "New non-blank title.",
                schemaTransform = BackendOpenApiSchemas::updateChatTitle,
            )
        }
        responses {
            jsonResponse<BackendV1ChatDto>(HttpStatusCode.OK, "The updated chat.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }

    post(BackendHttpRoutes.CHAT_ARCHIVE_PATTERN) {
        call.respond(
            deps.chatService.setArchived(
                userId = call.requireUserIdFromTrustedProxy(),
                chatId = call.requireChatId(),
                archived = true,
            ).toDto(),
        )
    }.describeV1(
        operationId = "archiveChat",
        tag = BackendOpenApiTags.CHATS,
        summary = "Archive a chat",
        description = "Marks an owned chat as archived.",
    ) {
        parameters { uuidPathParameter("chatId", "Owned chat UUID.") }
        responses {
            jsonResponse<BackendV1ChatDto>(HttpStatusCode.OK, "The archived chat.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }

    post(BackendHttpRoutes.CHAT_UNARCHIVE_PATTERN) {
        call.respond(
            deps.chatService.setArchived(
                userId = call.requireUserIdFromTrustedProxy(),
                chatId = call.requireChatId(),
                archived = false,
            ).toDto(),
        )
    }.describeV1(
        operationId = "unarchiveChat",
        tag = BackendOpenApiTags.CHATS,
        summary = "Unarchive a chat",
        description = "Marks an owned chat as active again.",
    ) {
        parameters { uuidPathParameter("chatId", "Owned chat UUID.") }
        responses {
            jsonResponse<BackendV1ChatDto>(HttpStatusCode.OK, "The unarchived chat.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }

    post(BackendHttpRoutes.CHAT_CANCEL_ACTIVE_PATTERN) {
        call.respond(
            deps.executionService.cancelActive(
                userId = call.requireUserIdFromTrustedProxy(),
                chatId = call.requireChatId(),
            ).toResponse()
        )
    }.describeV1(
        operationId = "cancelActiveExecution",
        tag = BackendOpenApiTags.EXECUTIONS,
        summary = "Cancel the active execution",
        description = "Requests cancellation of the currently active execution for an owned chat.",
    ) {
        parameters { uuidPathParameter("chatId", "Owned chat UUID.") }
        responses {
            jsonResponse<BackendV1CancelExecutionResponse>(
                HttpStatusCode.OK,
                "The cancelling or cancelled execution.",
            )
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }

    get(BackendHttpRoutes.CHAT_EXECUTION_PATTERN) {
        call.respond(
            deps.executionService.getExecution(
                userId = call.requireUserIdFromTrustedProxy(),
                chatId = call.requireChatId(),
                executionId = call.requireExecutionId(),
            ).toDto()
        )
    }.describeV1(
        operationId = "getExecution",
        tag = BackendOpenApiTags.EXECUTIONS,
        summary = "Read an execution",
        description = "Returns the current state, model and recorded usage for an execution in an owned chat.",
    ) {
        parameters {
            uuidPathParameter("chatId", "Owned chat UUID.")
            uuidPathParameter("executionId", "Execution UUID belonging to the chat.")
        }
        responses {
            jsonResponse<ru.souz.backend.http.BackendV1ExecutionDto>(HttpStatusCode.OK, "The owned execution.")
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }

    post(BackendHttpRoutes.CHAT_EXECUTION_CANCEL_PATTERN) {
        call.respond(
            deps.executionService.cancelExecution(
                userId = call.requireUserIdFromTrustedProxy(),
                chatId = call.requireChatId(),
                executionId = call.requireExecutionId(),
            ).toResponse()
        )
    }.describeV1(
        operationId = "cancelExecution",
        tag = BackendOpenApiTags.EXECUTIONS,
        summary = "Cancel an execution",
        description = "Requests cancellation of a specific active execution in an owned chat.",
    ) {
        parameters {
            uuidPathParameter("chatId", "Owned chat UUID.")
            uuidPathParameter("executionId", "Execution UUID belonging to the chat.")
        }
        responses {
            jsonResponse<BackendV1CancelExecutionResponse>(
                HttpStatusCode.OK,
                "The cancelling or cancelled execution.",
            )
            v1ErrorResponses(HttpStatusCode.BadRequest, HttpStatusCode.NotFound)
        }
    }
}

internal suspend fun BackendHttpDependencies.createClientChat(
    request: CreateClientChatRequest,
): CreateClientChatResult {
    val userId = request.userId.requireUuid("userId")
    val requestId = request.requestId.trim().takeIf { it.isNotEmpty() }
        ?: throw invalidV1Request("requestId must not be empty.")
    if (request.clientType !in supportedClientTypes) {
        throw invalidV1Request("clientType must be backend or mobile_app.")
    }
    ensureTrustedUser(userId)
    return chatService.createClient(
        userId = userId,
        requestId = requestId,
        clientType = request.clientType,
        title = request.title,
        tools = request.tools,
        parameters = request.parameters,
    )
}

private fun String.requireUuid(field: String): String = try {
    UUID.fromString(this).toString()
} catch (_: IllegalArgumentException) {
    throw invalidV1Request("$field must be a UUID.")
}

private fun ClientContractException.toPublicV1Exception(): BackendV1Exception =
    BackendV1Exception(
        status = when (code) {
            "chat_not_found", "thread_not_found" -> HttpStatusCode.NotFound
            "idempotency_conflict" -> HttpStatusCode.Conflict
            else -> HttpStatusCode.BadRequest
        },
        code = code,
        message = message,
    )

private val clientRestSecurity = mapOf(
    BackendOpenApiSecurity.PROXY_AUTH_SCHEME to emptyList<String>(),
    BackendOpenApiSecurity.USER_IDENTITY_SCHEME to emptyList(),
)
