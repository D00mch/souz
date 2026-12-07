package ru.souz.backend.client

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import java.time.Instant
import java.time.ZoneId
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.slf4j.MDCContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory
import ru.souz.backend.attachments.AttachmentStorage
import ru.souz.backend.attachments.AttachmentException
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.chat.model.ChatRole
import ru.souz.backend.chat.repository.ChatRepository
import ru.souz.backend.client.model.ClientRequest
import ru.souz.backend.client.repository.ClientFollowUpInput
import ru.souz.backend.client.repository.ClientHistoryInput
import ru.souz.backend.client.repository.ClientRequestKey
import ru.souz.backend.client.repository.ClientRequestRepository
import ru.souz.backend.client.repository.ClientRequestResult
import ru.souz.backend.execution.model.AgentExecution
import ru.souz.backend.execution.model.acceptsInput
import ru.souz.backend.execution.model.isActive
import ru.souz.backend.execution.repository.AgentExecutionRepository
import ru.souz.backend.execution.service.AgentExecutionService
import ru.souz.backend.settings.service.UserSettingsOverrides
import ru.souz.backend.toolcall.repository.ToolCallContext
import ru.souz.backend.http.parseModel
import kotlin.time.Duration.Companion.milliseconds
import ru.souz.llms.FileContent
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job

internal data class HandledClientFrame(
    val response: Any,
    val statusFeedback: ThreadStatusFeedback? = null,
    val onSendFailure: () -> Unit = {},
    val afterSend: suspend () -> Unit = {},
    val prepare: suspend () -> Unit = {},
)

internal data class ThreadStatusFeedback(val threadId: UUID, val requestId: String)

internal class PublicClientService(
    private val chatRepository: ChatRepository,
    private val executionRepository: AgentExecutionRepository,
    private val clientRequestRepository: ClientRequestRepository,
    private val executionService: AgentExecutionService,
    private val registry: ClientThreadRuntimeRegistry,
    private val applicationScope: CoroutineScope,
    private val namedModelNames: Set<String> = emptySet(),
    private val clientImages: ClientImages? = null,
    private val attachmentStorage: AttachmentStorage? = null,
    private val mapper: ObjectMapper = jacksonObjectMapper().registerKotlinModule(),
    private val restIntegrations: Map<String, ClientRestIntegration> = emptyMap(),
) {
    private val logger = LoggerFactory.getLogger(PublicClientService::class.java)

    suspend fun requireChat(chatId: UUID, clientType: String? = null): Chat {
        val chat = chatRepository.getById(chatId) ?: throw ClientContractException("chat_not_found", "Chat not found.")
        if (clientType != null && chat.clientType != clientType) {
            throw ClientContractException("invalid_request", "clientType does not match the chat.")
        }
        return chat
    }

    suspend fun threadStatus(chat: Chat, threadId: UUID, now: Instant = Instant.now()): PublicThreadStatusResponse {
        val execution = executionRepository.getByChat(chat.userId, chat.id, threadId)
            ?: throw ClientContractException("thread_not_found", "Thread not found.")
        return execution.toPublicThreadStatus(chat.id, now)
    }

    suspend fun handleMessage(chat: Chat, frame: MessageSubmitFrame): HandledClientFrame =
        acceptMessage(chat, frame.requestId, frame.threadId, frame.payload)

    suspend fun acceptMessage(
        chat: Chat, rawRequestId: String, rawThreadId: String?, payload: MessageSubmitPayload,
    ): HandledClientFrame {
        val now = Instant.now()
        val requestId = rawRequestId.required("requestId")
        validateDevice(chat, payload.device)
        if (chat.clientIntegrationId != null && (requestId.length > 256 || rawRequestId.any(Char::isISOControl))) {
            throw ClientContractException("invalid_request", "Invalid requestId.")
        }
        payload.content?.validatedText()
        payload.attachments.validateReferences()
        val mode = payload.deliveryMode ?: "event"
        if ((mode != "event" && mode != "tool") || (mode == "tool" && chat.clientIntegrationId == null)) {
            throw ClientContractException("invalid_request", "Unsupported delivery mode for this chat.")
        }
        if (payload.history.size > 64) {
            throw ClientContractException("invalid_request", "A turn accepts at most 64 history entries.")
        }
        val history = payload.history.map { it.toHistoryInput() }
        if (payload.content == null && payload.attachments.isEmpty()) {
            throw ClientContractException("invalid_request", "content or non-empty attachments is required.")
        }
        val requestedThreadId = rawThreadId?.uuid("threadId")
        val kind = "message.submit"
        val identity = linkedMapOf(
            "kind" to kind,
            "threadId" to requestedThreadId?.toString(),
            "device" to payload.device.copy(capabilities = payload.device.capabilities.toSortedSet()),
            "content" to payload.content,
            "meta" to payload.meta,
        )
        if (payload.attachments.isNotEmpty()) identity["attachments"] = payload.attachments
        if (payload.history.isNotEmpty()) {
            val tree = mapper.valueToTree<JsonNode>(payload.history)
            identity["historyHash"] = PublicPayloadHash.ofJson(tree)
        }
        val integrated = chat.clientIntegrationId != null
        val key = ClientRequestKey(
            chatId = chat.id,
            requestId = requestId,
            kind = kind,
            payloadHash = PublicPayloadHash.ofValue(if (mode == "tool") identity + ("deliveryMode" to mode) else identity),
            deliveryMode = payload.deliveryMode.takeIf { integrated },
            scheduleDelivery = mode == "tool" || restIntegrations[chat.clientIntegrationId]?.webhookUrl != null,
            inheritedToolPayloadHash = if (integrated && payload.deliveryMode == null) {
                PublicPayloadHash.ofValue(identity + ("deliveryMode" to "tool"))
            } else null,
        )
        val result = clientRequestRepository.resolveMessage(
            userId = chat.userId,
            key = key,
            requestedThreadId = requestedThreadId,
            restOwner = registry.runtimeOwner.takeIf { integrated },
            rejectedRequest = rejectedMessageRequest(key, now),
        )
        // Accepted retries must survive file expiry and storage outages.
        if (result !is ClientRequestResult.Continue && result != ClientRequestResult.CreateThread) {
            return handledReceipt(result, key, now)
        }
        if (mode == "tool" && restIntegrations[chat.clientIntegrationId]?.deliveryMcpUrl == null) {
            throw ClientContractException("invalid_request", "Tool delivery is not configured for this chat.")
        }
        return try {
            val files = payload.attachments.importFiles(chat.userId, attachmentStorage)
            if (result is ClientRequestResult.Continue) continueThread(chat, payload, rawRequestId, key, result.execution, now, files, history)
            else startThread(chat, payload, rawRequestId, key, now, files, history)
        } catch (error: AttachmentException) {
            throw ClientContractException("invalid_request", "Attachment rejected: ${error.code}.")
        }
    }

    suspend fun handleHistory(chat: Chat, frame: HistoryAppendFrame): HandledClientFrame =
        appendHistory(chat, frame.requestId, frame.payload)

    suspend fun appendHistory(chat: Chat, rawRequestId: String, payload: HistoryAppendPayload): HandledClientFrame {
        val now = Instant.now()
        val requestId = rawRequestId.required("requestId")
        val input = payload.toHistoryInput()
        val kind = "history.append"
        val key = ClientRequestKey(
            chatId = chat.id,
            requestId = requestId,
            kind = kind,
            payloadHash = PublicPayloadHash.ofJson(
                mapper.valueToTree<JsonNode>(
                    linkedMapOf(
                        "kind" to kind,
                        "role" to payload.role,
                        "content" to payload.content,
                    ),
                ),
            ),
        )
        val ack = HistoryAppendAck(
            chatId = chat.id.toString(),
            requestId = requestId,
            status = "accepted",
            duplicate = false,
            receivedAt = now.toString(),
        )
        val result = clientRequestRepository.commitHistory(
            userId = chat.userId,
            key = key,
            input = input,
            acceptedRequest = key.request(threadId = null, response = ack, now = now),
        )
        return handledReceipt(result, key, now)
    }

    suspend fun handleToolResult(chat: Chat, frame: ToolResultFrame, oversized: Boolean = false): HandledClientFrame {
        val now = Instant.now()
        val threadId = frame.threadId.uuid("threadId")
        val toolCallId = frame.toolCallId.required("toolCallId")
        val status = frame.status
        val validationError = when {
            status !in supportedToolResultStatuses -> "Unsupported tool result status."
            status == "succeeded" && frame.result == null -> "A succeeded result requires result."
            status == "succeeded" && frame.error != null -> "A succeeded result must not include error."
            status != "succeeded" && frame.error == null -> "A non-succeeded result requires error."
            status != "succeeded" && frame.result != null -> "A non-succeeded result must not include result."
            frame.error?.details?.isObject == false -> "error.details must be an object."
            else -> null
        }
        if (validationError != null) {
            return rejectedTool(chat.id, threadId, toolCallId, "invalid_request", validationError, now)
        }
        val context = ToolCallContext(chat.userId, chat.id.toString(), threadId.toString(), toolCallId)
        registry.acceptChannelTool(context, now)?.let { pending ->
            var normalized = if (oversized) oversizedToolResult() else ClientToolOutcome(status, frame.result, frame.error)
            fun fail() {
                pending.result.complete(ClientToolOutcome(
                    "failed", null, ClientError("client_tool_failed", "Could not finish client tool result."),
                ))
            }
            val reception = currentCoroutineContext().job.invokeOnCompletion { cause -> if (cause != null) fail() }
            pending.result.invokeOnCompletion { reception.dispose() }
            return HandledClientFrame(
                response = acceptedTool(chat.id, threadId, toolCallId, duplicate = false, now),
                prepare = {
                    coroutineScope {
                        val cancellation = pending.result.invokeOnCompletion { cause ->
                            if (cause is CancellationException) cancel(cause)
                        }
                        try {
                            normalized = normalizeImages(chat.userId, "$threadId:$toolCallId", normalized)
                        } finally {
                            cancellation.dispose()
                        }
                    }
                },
                afterSend = { pending.result.complete(normalized) },
                onSendFailure = ::fail,
            )
        }
        return rejectedTool(chat.id, threadId, toolCallId, "tool_call_not_found", "Tool call is not pending.", now)
    }

    private suspend fun normalizeImages(userId: String, key: String, outcome: ClientToolOutcome): ClientToolOutcome {
        clientImages?.let { return it.store(userId, key, outcome) }
        val content = outcome.result?.get("content")
        if (content.exceedsToolResultContentLimits()) return oversizedToolResult()
        if (content?.any(::isImageContent) == true)
            return ClientToolOutcome("failed", null, ClientError("tool_image_unavailable", "Image storage is not configured."))
        return outcome.withoutClientAttachments()
    }

    suspend fun handleCancel(chat: Chat, frame: ThreadCancelFrame): HandledClientFrame =
        cancelThread(chat, frame.requestId, frame.threadId, frame.reason)

    suspend fun cancelThread(chat: Chat, rawRequestId: String, rawThreadId: String, reason: String?): HandledClientFrame {
        val now = Instant.now()
        val requestId = rawRequestId.required("requestId")
        val threadId = rawThreadId.uuid("threadId")
        if (reason != null && reason !in supportedCancelReasons) {
            return rejectedCancel(chat.id, requestId, threadId, "invalid_request", "Unsupported cancellation reason.", now)
        }
        val kind = "thread.cancel"
        val key = ClientRequestKey(
            chatId = chat.id,
            requestId = requestId,
            kind = kind,
            payloadHash = PublicPayloadHash.ofValue(
                linkedMapOf("kind" to kind, "threadId" to threadId.toString(), "reason" to reason)
            ),
        )
        val ack = ThreadCancelAck(
            chatId = chat.id.toString(),
            requestId = requestId,
            threadId = threadId.toString(),
            status = "accepted",
            duplicate = false,
            error = null,
            receivedAt = now.toString(),
        )
        if (chat.clientIntegrationId == null || registry.contains(threadId)) {
            withTimeoutOrNull(5_000.milliseconds) { registry.awaitRuntimeAvailable(threadId) }
        }
        val result = withContext(NonCancellable) {
            registry.commitCancellation(
                threadId = threadId,
                commit = { runtimeAvailable ->
                    clientRequestRepository.cancel(
                        userId = chat.userId,
                        key = key,
                        threadId = threadId,
                        runtimeAvailable = runtimeAvailable,
                        restOwner = registry.runtimeOwner.takeIf { chat.clientIntegrationId != null },
                        acceptedRequest = key.request(threadId, ack, now),
                        rejectedRequest = rejectedCancelRequest(key, threadId, now),
                    )
                },
            ).also { if (it is ClientRequestResult.Accepted) executionService.propagateCancellation(it.execution) }
        }
        return handledReceipt(result, key, now, threadId)
    }

    private suspend fun startThread(
        chat: Chat,
        payload: MessageSubmitPayload,
        rawRequestId: String,
        key: ClientRequestKey,
        now: Instant,
        attachments: List<FileContent>,
        history: List<ClientHistoryInput>,
    ): HandledClientFrame {
        val deviceJson = mapper.writeValueAsString(payload.device)
        val metadata = inputMetadata(rawRequestId, payload)
        val prepared = executionService.prepareChatTurn(
            userId = chat.userId,
            chatId = chat.id,
            content = payload.content?.text.orEmpty(),
            clientMessageId = key.requestId,
            requestOverrides = requestOverrides(payload.meta),
            latestDeviceContextJson = deviceJson,
            userMessageMetadata = metadata,
            clientToolsEnabled = true,
            attachments = attachments,
        )
        val threadId = prepared.execution.id
        val ack = acceptedMessage(chat.id, key.requestId, threadId, created = true, now = now)
        // The application owns the complete handoff; disconnect only cancels the socket's await.
        val result = applicationScope.async(MDCContext()) {
            withContext(NonCancellable) {
                registry.register(threadId, payload.device)
                var resolution: ClientRequestResult? = null
                try {
                    resolution = clientRequestRepository.resolveMessage(
                        userId = chat.userId,
                        key = key,
                        requestedThreadId = null,
                        newExecution = prepared.execution,
                        restOwner = registry.runtimeOwner.takeIf { chat.clientIntegrationId != null },
                        initialInput = if (history.isNotEmpty() || chat.clientIntegrationId != null) {
                            ClientFollowUpInput(
                                content = prepared.runtimeRequest.prompt,
                                metadata = prepared.userMessageMetadata,
                                latestDeviceContextJson = deviceJson,
                                attachments = attachments,
                                history = history,
                            )
                        } else null,
                        acceptedRequest = key.request(threadId, ack, now),
                        rejectedRequest = rejectedMessageRequest(key, now),
                    )
                    if (resolution is ClientRequestResult.Accepted) {
                        val accepted = resolution
                        runCatching {
                            executionService.startPreparedChatTurn(prepared, accepted.initialMessage)
                        }.exceptionOrNull()?.let { failure ->
                            logger.error("Thread startup failed threadId={}", threadId, failure)
                            executionService.finalizeInterruptedExecution(prepared.execution)
                            if (failure is CancellationException) throw failure
                        }
                    }
                    resolution
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    logger.error("Thread acceptance failed threadId={}", threadId, failure)
                    throw failure
                } finally {
                    if (resolution !is ClientRequestResult.Accepted) registry.discard(threadId)
                }
            }
        }.await()
        return if (result is ClientRequestResult.Continue) {
            continueThread(chat, payload, rawRequestId, key, result.execution, now, attachments, history)
        } else {
            handledReceipt(result, key, now)
        }
    }

    private suspend fun continueThread(
        chat: Chat,
        payload: MessageSubmitPayload,
        rawRequestId: String,
        key: ClientRequestKey,
        execution: AgentExecution,
        now: Instant,
        attachments: List<FileContent>,
        history: List<ClientHistoryInput>,
    ): HandledClientFrame {
        val threadId = execution.id
        val input = ClientFollowUpInput(
            content = payload.content?.text.orEmpty(),
            metadata = inputMetadata(rawRequestId, payload),
            latestDeviceContextJson = mapper.writeValueAsString(payload.device),
            attachments = attachments,
            history = history,
        )
        suspend fun commit(afterSeq: Long, input: ClientFollowUpInput?) = clientRequestRepository.commitFollowUp(
            userId = chat.userId,
            key = key,
            threadId = threadId,
            afterSeq = afterSeq,
            input = input,
            restOwner = registry.runtimeOwner.takeIf { chat.clientIntegrationId != null },
            acceptedRequest = key.request(
                threadId,
                acceptedMessage(chat.id, key.requestId, threadId, created = false, now = now),
                now,
            ),
            rejectedRequest = rejectedMessageRequest(key, now),
        )
        val runtimeAvailable = (chat.clientIntegrationId == null || execution.runtimeOwner == registry.runtimeOwner) &&
            withTimeoutOrNull(5_000.milliseconds) { registry.awaitRuntimeAvailable(threadId) } == true
        val result = if (runtimeAvailable) {
            registry.acceptInput(
                threadId = threadId,
                device = payload.device,
                commit = { afterSeq -> commit(afterSeq, input) },
            )
        } else {
            null
        } ?: commit(afterSeq = 0L, input = null)
        return handledReceipt(result, key, now)
    }

    private fun acceptedMessage(
        chatId: UUID,
        requestId: String,
        threadId: UUID,
        created: Boolean,
        now: Instant,
    ) = MessageSubmitAck(
        chatId = chatId.toString(),
        requestId = requestId,
        status = "accepted",
        duplicate = false,
        thread = ThreadAck(threadId.toString(), created = created),
        receivedAt = now.toString(),
    )

    private fun inputMetadata(requestId: String, payload: MessageSubmitPayload): Map<String, String> = buildMap {
        payload.content?.let { put("source", it.source) }
        put("device", mapper.writeValueAsString(payload.device))
        put("requestId", requestId)
        payload.meta?.let { put("requestMeta", mapper.writeValueAsString(it)) }
    }

    private fun requestOverrides(meta: ClientRequestMeta?): UserSettingsOverrides = UserSettingsOverrides(
        defaultModel = meta?.model?.let { parseModel(it, "payload.meta.model", namedModelNames) },
        locale = meta?.locale?.let { Locale.forLanguageTag(it).takeIf { locale -> locale.language.isNotBlank() } },
        timeZone = meta?.timeZone?.let { runCatching { ZoneId.of(it) }.getOrNull() },
        streamingMessages = true,
    )

    private fun AgentExecution.toPublicThreadStatus(chatId: UUID, now: Instant): PublicThreadStatusResponse {
        val active = status.isActive()
        val leaseAlive = runtimeLeaseUntil?.isAfter(now) ?: true
        val alive = active && leaseAlive
        return PublicThreadStatusResponse(
            chatId = chatId.toString(),
            threadId = id.toString(),
            status = status.value,
            alive = alive,
            acceptsInput = status.acceptsInput() && alive,
            startedAt = startedAt.toString(),
            finishedAt = finishedAt?.toString(),
            runtimeLeaseExpiresAt = runtimeLeaseUntil?.toString(),
            error = errorCode?.let { code ->
                ClientError(code.toPublicClientErrorCode(), errorMessage ?: "Thread failed.")
            },
            observedAt = now.toString(),
        )
    }

    private fun validateDevice(chat: Chat, device: ClientDevice) {
        if (device.userId.uuid("device.userId").toString() != chat.userId) {
            throw ClientContractException("invalid_request", "device.userId does not own the chat.")
        }
        device.deviceId.required("device.deviceId")
        if (chat.clientIntegrationId != null && (device.deviceId.length > 256 || device.deviceId.any(Char::isISOControl))) {
            throw ClientContractException("invalid_request", "Invalid device.deviceId.")
        }
        if (device.deviceType !in supportedDeviceTypes) throw ClientContractException("invalid_request", "Unsupported deviceType.")
        if (!supportedDeviceCapabilities.containsAll(device.capabilities)) {
            throw ClientContractException("invalid_request", "Unsupported device capability.")
        }
    }

    private fun RecognizedTextContent.validatedText(): String {
        if (type != "text") throw ClientContractException("invalid_request", "content.type must be text.")
        if (source != "voice" && source != "text") {
            throw ClientContractException("invalid_request", "content.source must be voice or text.")
        }
        return text.required("content.text")
    }

    private fun HistoryAppendPayload.toHistoryInput(): ClientHistoryInput {
        val role = role.takeIf { it in supportedMessageRoles }
            ?: throw ClientContractException("invalid_request", "Unsupported message role.")
        return historyInput(role.toChatRole(), content)
    }

    private fun historyInput(role: ChatRole, content: HistoryAppendContent): ClientHistoryInput = when (content) {
        is RecognizedTextContent -> ClientHistoryInput(role, content.validatedText())

        is HistoryToolCallContent -> {
            if (role != ChatRole.ASSISTANT) {
                throw ClientContractException("invalid_request", "tool_call history requires assistant role.")
            }
            val name = content.name.required("content.name")
            ClientHistoryInput(
                role = role,
                content = mapper.writeValueAsString(content.result),
                toolArgumentsJson = mapper.writeValueAsString(
                    mapOf("skillId" to name, "arguments" to content.arguments),
                ),
            )
        }
    }

    private fun handledReceipt(
        result: ClientRequestResult,
        key: ClientRequestKey,
        now: Instant,
        threadId: UUID? = null,
    ): HandledClientFrame {
        if (result is ClientRequestResult.RouteTo) throw ClientThreadRoute(result.owner)
        if (result == ClientRequestResult.DeliveryModeConflict) {
            throw ClientContractException("delivery_mode_conflict", "The thread has a different delivery mode.")
        }
        if (result is ClientRequestResult.Conflict) {
            val code = "idempotency_conflict"
            val message = "requestId was used with a different payload."
            return when (key.kind) {
                "message.submit" -> rejectedMessage(key.chatId, key.requestId, code, message, now)
                "history.append" -> rejectedHistory(key.chatId, key.requestId, code, message, now)
                "thread.cancel" -> rejectedCancel(key.chatId, key.requestId, requireNotNull(threadId), code, message, now)
                else -> error("Unsupported receipt kind: ${key.kind}")
            }
        }
        val request = result.storedRequest()
        val response = (mapper.readTree(request.ackJson) as ObjectNode)
            .put("duplicate", result is ClientRequestResult.Duplicate)
        val feedback = request.threadId?.takeIf { response["status"].asText() == "accepted" }
            ?.let { ThreadStatusFeedback(it, request.requestId) }
        return HandledClientFrame(response, statusFeedback = feedback)
    }

    private fun rejectedMessageRequest(
        key: ClientRequestKey,
        now: Instant,
    ): (AgentExecution?) -> ClientRequest = { execution ->
        val (code, message) = when {
            execution == null -> "thread_not_found" to "Thread not found."
            !execution.status.isActive() -> "thread_already_terminal" to "Thread is already terminal."
            else -> "message_rejected" to "Thread no longer accepts input."
        }
        key.request(
            execution?.id,
            MessageSubmitAck.rejected(key.chatId.toString(), key.requestId, ClientError(code, message), now),
            now,
        )
    }

    private fun rejectedCancelRequest(
        key: ClientRequestKey,
        threadId: UUID,
        now: Instant,
    ): (AgentExecution?) -> ClientRequest = { execution ->
        val (code, message) = when {
            execution == null -> "thread_not_found" to "Thread not found."
            !execution.status.acceptsInput() -> "thread_already_terminal" to "Thread is already terminal."
            else -> "message_rejected" to "Live thread state is unavailable."
        }
        key.request(
            execution?.id,
            ThreadCancelAck.rejected(key.chatId.toString(), key.requestId, threadId.toString(), ClientError(code, message), now),
            now,
        )
    }

    private fun ClientRequestKey.request(threadId: UUID?, response: Any, now: Instant) = ClientRequest(
        chatId = chatId,
        requestId = requestId,
        kind = kind,
        threadId = threadId,
        payloadHash = payloadHash,
        ackJson = mapper.writeValueAsString(response),
        receivedAt = now,
    )

    private fun rejectedMessage(chatId: UUID, requestId: String, code: String, message: String, now: Instant) =
        HandledClientFrame(MessageSubmitAck.rejected(chatId.toString(), requestId, ClientError(code, message), now))

    private fun rejectedHistory(
        chatId: UUID,
        requestId: String,
        code: String,
        message: String,
        now: Instant,
    ) = HandledClientFrame(HistoryAppendAck.rejected(chatId.toString(), requestId, ClientError(code, message), now))

    private fun acceptedTool(chatId: UUID, threadId: UUID, toolCallId: String, duplicate: Boolean, now: Instant) =
        ToolResultAck(
            chatId = chatId.toString(), toolCallId = toolCallId, threadId = threadId.toString(),
            status = "accepted", duplicate = duplicate, error = null, receivedAt = now.toString(),
        )

    private fun rejectedTool(chatId: UUID, threadId: UUID, toolCallId: String, code: String, message: String, now: Instant) =
        HandledClientFrame(
            ToolResultAck.rejected(chatId.toString(), threadId.toString(), toolCallId, ClientError(code, message), now)
        )

    private fun rejectedCancel(
        chatId: UUID, requestId: String, threadId: UUID, code: String, message: String, now: Instant,
    ) = HandledClientFrame(
        ThreadCancelAck.rejected(chatId.toString(), requestId, threadId.toString(), ClientError(code, message), now)
    )
}

private fun ClientRequestResult.storedRequest(): ClientRequest = when (this) {
    is ClientRequestResult.Accepted -> request
    is ClientRequestResult.HistoryAccepted -> request
    is ClientRequestResult.Duplicate -> request
    is ClientRequestResult.Rejected -> request
    else -> error("Request has no stored transport result: $this")
}

internal open class ClientContractException(
    val code: String,
    override val message: String,
    val details: JsonNode? = null,
) : RuntimeException(message)

internal class ClientThreadRoute(val owner: String?) :
    ClientContractException("thread_unavailable", "The thread owner is temporarily unavailable.")

private fun String.required(field: String): String = trim().takeIf { it.isNotEmpty() }
    ?: throw ClientContractException("invalid_request", "$field must not be empty.")

private fun String.uuid(field: String): UUID = try {
    UUID.fromString(this)
} catch (_: IllegalArgumentException) {
    throw ClientContractException("invalid_request", "$field must be a UUID.")
}

private fun String.toChatRole(): ChatRole = when (this) {
    MESSAGE_ROLE_USER -> ChatRole.USER
    MESSAGE_ROLE_ASSISTANT -> ChatRole.ASSISTANT
    else -> error("Unsupported message role: $this")
}

private fun String.toPublicClientErrorCode(): String =
    if (this in publicClientErrorCodes) this else "internal_error"

private val publicClientErrorCodes = setOf(
    "invalid_request",
    "chat_not_found",
    "thread_not_found",
    "thread_already_terminal",
    "tool_call_not_found",
    "idempotency_conflict",
    "feature_disabled",
    "message_rejected",
    "client_tool_timed_out",
    "internal_error",
)
