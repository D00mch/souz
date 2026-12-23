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
import ru.souz.backend.chat.repository.ChatRequestConflictException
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
import ru.souz.backend.execution.repository.ClientThreadCursor
import ru.souz.backend.execution.service.AgentExecutionService
import ru.souz.backend.settings.service.UserSettingsOverrides
import ru.souz.backend.toolcall.repository.ToolCallContext
import ru.souz.backend.http.parseModel
import kotlin.time.Duration.Companion.milliseconds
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
) {
    private val logger = LoggerFactory.getLogger(PublicClientService::class.java)

    suspend fun requireChat(chatId: UUID, clientType: String): Chat {
        val chat = chatRepository.getById(chatId) ?: throw ClientContractException("chat_not_found", "Chat not found.")
        if (chat.clientType != clientType) {
            throw ClientContractException("invalid_request", "clientType does not match the chat.")
        }
        return chat
    }

    suspend fun requireSocketChat(chatId: UUID, clientType: String): Chat =
        requireChat(chatId, clientType).takeIf { it.clientIntegrationId == null }
            ?: throw ClientContractException("chat_not_found", "Chat not found.")

    suspend fun threadStatus(chat: Chat, threadId: UUID, now: Instant = Instant.now()): PublicThreadStatusResponse {
        val execution = executionRepository.getByChat(chat.userId, chat.id, threadId)
            ?: throw ClientContractException("thread_not_found", "Thread not found.")
        return execution.toPublicThreadStatus(chat.id, now)
    }

    suspend fun listRestThreads(
        userId: String,
        integrationId: String,
        active: Boolean,
        before: ClientThreadCursor?,
        limit: Int,
    ): List<PublicThreadStatusResponse> {
        val now = Instant.now()
        return executionRepository.listClientThreads(userId, integrationId, now.takeIf { active }, before, limit)
            .map { it.toPublicThreadStatus(it.chatId, now) }
    }

    suspend fun handleMessage(chat: Chat, frame: MessageSubmitFrame): HandledClientFrame {
        val now = Instant.now()
        val turn = ConversationTurn(
            frame.requestId.required("requestId"), frame.threadId?.uuid("threadId"), frame.payload.device,
            frame.payload.content, frame.payload.meta, frame.payload.attachments,
        )
        val key = turnKey(chat, turn, frame.kind)
        return handledReceipt(acceptTurn(chat, turn, key, now), key, now)
    }

    suspend fun submitRestTurn(chat: Chat, turn: ConversationTurn, scheduleWebhook: Boolean): UUID {
        val key = turnKey(chat, turn, REST_TURN).copy(scheduleWebhook = scheduleWebhook)
        val request = acceptTurn(chat, turn, key, Instant.now()).requireRestSuccess()
        return checkNotNull(request.threadId)
    }

    private suspend fun ensureRestChat(chat: Chat, allowCreate: Boolean) {
        val stored = chatRepository.getById(chat.id) ?: if (allowCreate) {
            try {
                // Internal chats are excluded from lease recovery. A client-owned UUID still identifies a public chat.
                chatRepository.getOrCreate(chat.copy(
                    requestId = "rest.chat:${chat.id}",
                    payloadHash = PublicPayloadHash.ofValue(chat.id),
                ))
            } catch (_: ChatRequestConflictException) {
                null
            }
        } else null
        if (stored == null || stored.userId != chat.userId || stored.clientIntegrationId != chat.clientIntegrationId ||
            stored.clientType != chat.clientType || stored.archived
        ) throw ClientContractException("chat_not_found", "Chat not found.")
    }

    private fun turnKey(chat: Chat, turn: ConversationTurn, kind: String): ClientRequestKey {
        validateDevice(chat, turn.device)
        turn.text?.validatedText()
        turn.attachments.validateReferences()
        if (turn.text == null && turn.attachments.isEmpty()) {
            throw ClientContractException("invalid_request", "content or non-empty attachments is required.")
        }
        val fingerprint = linkedMapOf(
            "kind" to kind,
            "threadId" to turn.threadId?.toString(),
            "device" to turn.device.copy(capabilities = turn.device.capabilities.toSortedSet()),
            "content" to turn.text,
            "meta" to turn.metadata,
        )
        if (turn.attachments.isNotEmpty()) fingerprint["attachments"] = turn.attachments
        if (turn.history.isNotEmpty()) fingerprint["history"] = turn.history
        return ClientRequestKey(chat.id, turn.id, kind, PublicPayloadHash.ofValue(fingerprint))
    }

    private suspend fun acceptTurn(
        chat: Chat, turn: ConversationTurn, key: ClientRequestKey, now: Instant,
    ): ClientRequestResult {
        val history = turn.history.map { it.historyInput() }
        if (key.kind == REST_TURN) ensureRestChat(chat, allowCreate = turn.threadId == null)
        val result = clientRequestRepository.resolveMessage(
            userId = chat.userId, key = key, requestedThreadId = turn.threadId,
            rejectedRequest = rejectedMessageRequest(key, now),
        )
        if (result !is ClientRequestResult.Continue && result != ClientRequestResult.CreateThread) return result
        return try {
            val deviceJson = mapper.writeValueAsString(turn.device)
            val input = ClientFollowUpInput(
                content = turn.text?.text.orEmpty(),
                metadata = inputMetadata(turn, deviceJson),
                latestDeviceContextJson = deviceJson,
                attachments = turn.attachments.importFiles(chat.userId, attachmentStorage),
                history = history,
            )
            // The thread may open or close while the input is being prepared. Recheck under the chat lock.
            var resolved = result
            while (resolved == ClientRequestResult.CreateThread || resolved is ClientRequestResult.Continue) {
                resolved = if (resolved is ClientRequestResult.Continue) {
                    continueThread(chat, turn, key, resolved.execution.id, now, input)
                } else startThread(chat, turn, key, now, input)
            }
            resolved
        } catch (error: AttachmentException) {
            throw ClientContractException("invalid_request", "Attachment rejected: ${error.code}.")
        }
    }

    suspend fun appendRestHistory(chat: Chat, requestId: String, history: List<HistoryAppendPayload>) {
        if (history.isEmpty() || history.size > 64) throw ClientContractException("invalid_request", "Expected 1 to 64 history entries.")
        val key = ClientRequestKey(chat.id, requestId, "rest.history", PublicPayloadHash.ofValue(history))
        val receipt = key.request(null, ConversationReceipt(), Instant.now())
        val inputs = history.map { it.historyInput() }
        ensureRestChat(chat, allowCreate = true)
        clientRequestRepository.commitHistory(chat.userId, key, inputs, receipt).requireRestSuccess()
    }

    private fun HistoryAppendPayload.historyInput(): ClientHistoryInput {
        val role = role.takeIf { it in supportedMessageRoles }
            ?: throw ClientContractException("invalid_request", "Unsupported message role.")
        return historyInput(role.toChatRole(), content)
    }

    private fun ClientRequestResult.requireRestSuccess(): ClientRequest {
        if (this == ClientRequestResult.Conflict) {
            throw ClientContractException("idempotency_conflict", "Request ID already in use.")
        }
        val request = storedRequest()
        if (this is ClientRequestResult.Rejected || this is ClientRequestResult.Duplicate) {
            mapper.readTree(request.ackJson)["error"]?.textValue()?.let { throw ClientContractException(it, "Client command failed.") }
        }
        return request
    }

    suspend fun handleHistory(chat: Chat, frame: HistoryAppendFrame): HandledClientFrame {
        val now = Instant.now()
        val requestId = frame.requestId.required("requestId")
        val input = frame.payload.historyInput()
        val key = ClientRequestKey(
            chatId = chat.id,
            requestId = requestId,
            kind = frame.kind,
            payloadHash = PublicPayloadHash.ofJson(
                mapper.valueToTree<JsonNode>(
                    linkedMapOf(
                        "kind" to frame.kind,
                        "role" to frame.payload.role,
                        "content" to frame.payload.content,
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
            inputs = listOf(input),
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
                            normalized = normalizeClientToolImages(clientImages, chat.userId, "$threadId:$toolCallId", normalized)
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

    suspend fun handleCancel(chat: Chat, frame: ThreadCancelFrame): HandledClientFrame {
        val now = Instant.now()
        val requestId = frame.requestId.required("requestId")
        val threadId = frame.threadId.uuid("threadId")
        if (frame.reason != null && frame.reason !in supportedCancelReasons) {
            return rejectedCancel(chat.id, requestId, threadId, "invalid_request", "Unsupported cancellation reason.", now)
        }
        val key = ClientRequestKey(
            chatId = chat.id,
            requestId = requestId,
            kind = frame.kind,
            payloadHash = PublicPayloadHash.ofValue(
                linkedMapOf("kind" to frame.kind, "threadId" to threadId.toString(), "reason" to frame.reason)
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
        val result = cancelRequest(chat, key, threadId, key.request(threadId, ack, now),
            rejectedCancelRequest(key, threadId, now))
        return handledReceipt(result, key, now, threadId)
    }

    suspend fun cancelRestThread(chat: Chat, threadId: UUID) {
        val execution = executionRepository.getByChat(chat.userId, chat.id, threadId)
            ?: throw ClientContractException("not_found", "Thread not found.")
        if (!execution.status.isActive()) return
        val now = Instant.now()
        val key = ClientRequestKey(chat.id, "cancel:$threadId", REST_CANCEL, threadId.toString())
        cancelRequest(chat, key, threadId, key.request(threadId, ConversationReceipt(threadId), now)) { current ->
            val code = if (current == null) "not_found" else null
            key.request(current?.id, ConversationReceipt(error = code), now)
        }.requireRestSuccess()
    }

    private suspend fun cancelRequest(
        chat: Chat, key: ClientRequestKey, threadId: UUID, accepted: ClientRequest,
        rejected: (AgentExecution?) -> ClientRequest,
    ): ClientRequestResult {
        withTimeoutOrNull(5_000.milliseconds) { registry.awaitRuntimeAvailable(threadId) }
        return withContext(NonCancellable) {
            registry.commitCancellation(
                threadId = threadId,
                commit = { runtimeAvailable ->
                    clientRequestRepository.cancel(
                        userId = chat.userId,
                        key = key,
                        threadId = threadId,
                        runtimeAvailable = runtimeAvailable,
                        acceptedRequest = accepted,
                        rejectedRequest = rejected,
                    )
                },
            ).also { if (it is ClientRequestResult.Accepted) executionService.propagateCancellation(it.execution) }
        }
    }

    private suspend fun startThread(
        chat: Chat,
        turn: ConversationTurn,
        key: ClientRequestKey,
        now: Instant,
        input: ClientFollowUpInput,
    ): ClientRequestResult {
        val prepared = executionService.prepareChatTurn(
            userId = chat.userId,
            chatId = chat.id,
            content = input.content,
            clientMessageId = key.requestId,
            requestOverrides = requestOverrides(turn.metadata),
            latestDeviceContextJson = input.latestDeviceContextJson,
            userMessageMetadata = input.metadata,
            clientToolsEnabled = true,
            attachments = input.attachments,
        )
        val threadId = prepared.execution.id
        val receipt = turnReceipt(key, threadId, created = true, now)
        val initialInput = input.takeIf { key.kind == REST_TURN }
        // The application owns the complete handoff; disconnect only cancels the socket's await.
        return applicationScope.async(MDCContext()) {
            withContext(NonCancellable) {
                registry.register(threadId, turn.device)
                var resolution: ClientRequestResult? = null
                try {
                    resolution = clientRequestRepository.resolveMessage(
                        userId = chat.userId,
                        key = key,
                        requestedThreadId = null,
                        newExecution = prepared.execution,
                        initialInput = initialInput,
                        acceptedRequest = receipt,
                        rejectedRequest = rejectedMessageRequest(key, now),
                    )
                    if (resolution is ClientRequestResult.Accepted) {
                        runCatching { executionService.startPreparedChatTurn(prepared, resolution.messageDelta.firstOrNull()) }.exceptionOrNull()?.let { failure ->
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
    }

    private suspend fun continueThread(
        chat: Chat,
        turn: ConversationTurn,
        key: ClientRequestKey,
        threadId: UUID,
        now: Instant,
        input: ClientFollowUpInput,
    ): ClientRequestResult {
        suspend fun commit(afterSeq: Long, input: ClientFollowUpInput?) = clientRequestRepository.commitFollowUp(
            userId = chat.userId,
            key = key,
            threadId = threadId,
            afterSeq = afterSeq,
            input = input,
            allowNewThread = key.kind == REST_TURN && turn.threadId == null,
            acceptedRequest = turnReceipt(key, threadId, created = false, now),
            rejectedRequest = rejectedMessageRequest(key, now),
        )
        val runtimeAvailable = withTimeoutOrNull(5_000.milliseconds) {
            registry.awaitRuntimeAvailable(threadId)
        } == true
        if (runtimeAvailable) {
            registry.acceptInput(threadId, turn.device) { afterSeq -> commit(afterSeq, input) }?.let { return it }
        }
        return commit(afterSeq = 0L, input = null)
    }

    private fun turnReceipt(key: ClientRequestKey, threadId: UUID, created: Boolean, now: Instant): ClientRequest {
        val response = if (key.kind == REST_TURN) ConversationReceipt(threadId) else MessageSubmitAck(
            chatId = key.chatId.toString(),
            requestId = key.requestId,
            status = "accepted",
            duplicate = false,
            thread = ThreadAck(threadId.toString(), created = created),
            receivedAt = now.toString(),
        )
        return key.request(threadId, response, now)
    }

    private fun inputMetadata(turn: ConversationTurn, deviceJson: String): Map<String, String> = buildMap {
        turn.text?.let { put("source", it.source) }
        put("device", deviceJson)
        put("requestId", turn.id)
        turn.metadata?.let { put("requestMeta", mapper.writeValueAsString(it)) }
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
        if (chat.clientIntegrationId == null && device.deviceType !in supportedDeviceTypes) throw ClientContractException("invalid_request", "Unsupported deviceType.")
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
            if (key.kind != REST_TURN) {
                MessageSubmitAck.rejected(key.chatId.toString(), key.requestId, ClientError(code, message), now)
            } else when (code) {
                "thread_not_found" -> ConversationReceipt(error = "not_found")
                "thread_already_terminal" -> ConversationReceipt(error = "thread_closed")
                // A temporary refusal must not consume the turn ID.
                else -> throw ClientContractException("thread_unavailable", message)
            },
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

internal class ClientThreadOwner(val owner: String) : RuntimeException()

internal class ClientContractException(
    val code: String,
    override val message: String,
    val details: JsonNode? = null,
) : RuntimeException(message)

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
