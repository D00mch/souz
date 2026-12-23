package ru.souz.backend.client.repository

import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import ru.souz.llms.FileContent
import ru.souz.backend.chat.model.ChatMessage
import ru.souz.backend.chat.model.ChatRole
import ru.souz.backend.client.model.ClientRequest
import ru.souz.backend.execution.model.AgentExecution

data class ClientRequestKey(
    val chatId: UUID,
    val requestId: String,
    val kind: String,
    val payloadHash: String,
)

class ClientTurnRequest(
    val key: ClientRequestKey,
    val requestedThreadId: UUID?,
    val accepted: (threadId: UUID, created: Boolean) -> ClientRequest,
    val rejected: (AgentExecution?) -> ClientRequest,
    val rest: RestTurn? = null,
)

class RestTurn(
    val history: List<ClientHistoryInput>,
    val scheduleWebhook: Boolean,
)

data class ClientFollowUpInput(
    val content: String,
    val metadata: Map<String, String>,
    val latestDeviceContextJson: String,
    val attachments: List<FileContent> = emptyList(),
    val messageId: UUID = UUID.randomUUID(),
    val createdAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS),
)

data class ClientHistoryInput(
    val role: ChatRole,
    val content: String,
    val toolArgumentsJson: String? = null,
    val messageId: UUID = UUID.randomUUID(),
    val createdAt: Instant = Instant.now().truncatedTo(ChronoUnit.MICROS),
)

sealed interface ClientRequestResult {
    data class Accepted(
        val request: ClientRequest,
        val execution: AgentExecution,
        val messageDelta: List<ChatMessage> = emptyList(),
    ) : ClientRequestResult

    data class HistoryAccepted(val request: ClientRequest) : ClientRequestResult

    data class Duplicate(val request: ClientRequest) : ClientRequestResult
    data class Rejected(val request: ClientRequest) : ClientRequestResult
    data object Conflict : ClientRequestResult
    data class Continue(val execution: AgentExecution) : ClientRequestResult
    data object CreateThread : ClientRequestResult
}

interface ClientRequestRepository {
    suspend fun resolveMessage(
        userId: String,
        turn: ClientTurnRequest,
        newExecution: AgentExecution? = null,
        initialInput: ClientFollowUpInput? = null,
    ): ClientRequestResult

    suspend fun commitFollowUp(
        userId: String,
        turn: ClientTurnRequest,
        threadId: UUID,
        afterSeq: Long,
        input: ClientFollowUpInput?,
    ): ClientRequestResult

    suspend fun commitHistory(
        userId: String,
        key: ClientRequestKey,
        inputs: List<ClientHistoryInput>,
        acceptedRequest: ClientRequest,
    ): ClientRequestResult

    suspend fun cancel(
        userId: String,
        key: ClientRequestKey,
        threadId: UUID,
        runtimeAvailable: Boolean,
        acceptedRequest: ClientRequest,
        rejectedRequest: (AgentExecution?) -> ClientRequest,
    ): ClientRequestResult
}
