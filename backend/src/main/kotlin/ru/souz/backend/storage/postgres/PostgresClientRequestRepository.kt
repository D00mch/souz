package ru.souz.backend.storage.postgres

import java.sql.Connection
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import ru.souz.backend.chat.model.CLIENT_HISTORY_MESSAGE_METADATA_KEY
import ru.souz.backend.chat.model.ChatMessage
import ru.souz.backend.chat.model.ChatRole
import ru.souz.backend.client.model.ClientRequest
import ru.souz.backend.client.repository.ClientFollowUpInput
import ru.souz.backend.client.repository.ClientHistoryInput
import ru.souz.backend.client.repository.ClientRequestKey
import ru.souz.backend.client.repository.ClientRequestRepository
import ru.souz.backend.client.repository.ClientRequestResult
import ru.souz.backend.execution.model.AgentExecution
import ru.souz.backend.execution.model.AgentExecutionStatus
import ru.souz.backend.execution.model.acceptsInput
import ru.souz.backend.metrics.BackendMetrics

class PostgresClientRequestRepository(
    private val dataSource: DataSource,
    private val captureHistoryMemory: Boolean = false,
    clock: Clock = Clock.systemUTC(),
    private val metrics: BackendMetrics? = null,
    attachmentRuntimeId: UUID? = null,
) : ClientRequestRepository {
    private val executionWriter = PostgresAgentExecutionRepository(dataSource, attachmentRuntimeId = attachmentRuntimeId)
    private val messageWriter = PostgresMessageRepository(dataSource)
    private val historyMemory = PostgresHistoryMemoryRepository(dataSource, clock)

    internal suspend fun get(chatId: UUID, requestId: String): ClientRequest? = dataSource.read { connection ->
        connection.findClientRequest(chatId, requestId)
    }

    override suspend fun resolveMessage(
        userId: String,
        key: ClientRequestKey,
        requestedThreadId: UUID?,
        newExecution: AgentExecution?,
        initialInput: ClientFollowUpInput?,
        restOwner: String?,
        acceptedRequest: ClientRequest?,
        rejectedRequest: (AgentExecution?) -> ClientRequest,
    ): ClientRequestResult = serialize(userId, key) {
        val execution = if (requestedThreadId != null) {
            findExecution(userId, key.chatId, requestedThreadId)
        } else {
            findActiveExecution(userId, key.chatId)
        }
        when {
            execution != null && execution.status.acceptsInput() ->
                routeToOwner(execution, restOwner) ?: ClientRequestResult.Continue(execution)
            execution != null -> reject(key, execution, rejectedRequest)
            requestedThreadId != null -> reject(key, null, rejectedRequest)
            newExecution == null -> ClientRequestResult.CreateThread
            else -> {
                val request = requireNotNull(acceptedRequest) { "Accepted request is required for a new execution." }
                require(newExecution.userId == userId && newExecution.chatId == key.chatId)
                require(request.threadId == newExecution.id)
                request.requireKey(key)
                val message = initialInput?.let {
                    validateAttachments(userId, it.attachments)
                    it.history.forEach { entry -> appendHistory(userId, key.chatId, entry) }
                    appendSubmittedInput(userId, key.chatId, it)
                }
                val accepted = newExecution.copy(userMessageId = message?.id ?: newExecution.userMessageId)
                executionWriter.insert(this, accepted)
                insertClientRequest(this, request)
                if (restOwner != null) {
                    saveOrionTurn(accepted, key.requestId, key.deliveryMode ?: "event", key.scheduleDelivery)
                }
                ClientRequestResult.Accepted(request, accepted, initialMessage = message)
            }
        }
    }

    override suspend fun commitFollowUp(
        userId: String,
        key: ClientRequestKey,
        threadId: UUID,
        afterSeq: Long,
        input: ClientFollowUpInput?,
        restOwner: String?,
        acceptedRequest: ClientRequest,
        rejectedRequest: (AgentExecution?) -> ClientRequest,
    ): ClientRequestResult = serialize(userId, key) {
        val execution = findExecution(userId, key.chatId, threadId)
        routeToOwner(execution, restOwner, input != null)?.let { return@serialize it }
        val mode = if (restOwner != null && execution != null) orionDeliveryMode(threadId) else null
        if (execution == null || !execution.status.acceptsInput() || input == null) {
            reject(key, execution, rejectedRequest)
        } else if (restOwner != null && (mode == null || (key.deliveryMode != null && mode != key.deliveryMode))) {
            ClientRequestResult.DeliveryModeConflict
        } else {
            acceptedRequest.requireKey(key)
            require(acceptedRequest.threadId == threadId)
            validateAttachments(userId, input.attachments)
            val updatedExecution = executionWriter.updateDeviceContext(this, execution, input.latestDeviceContextJson)
            input.history.forEach { entry -> appendHistory(userId, key.chatId, entry) }
            val message = appendSubmittedInput(userId, key.chatId, input)
            val messageDelta = listMessages(
                userId = userId,
                chatId = key.chatId,
                afterSeq = afterSeq,
                throughSeq = message.seq,
            )
            val receipt = if (mode == "tool" && key.inheritedToolPayloadHash != null) {
                acceptedRequest.copy(payloadHash = key.inheritedToolPayloadHash)
            } else acceptedRequest
            insertClientRequest(this, receipt)
            mode?.let { saveOrionTurn(updatedExecution, key.requestId, it) }
            ClientRequestResult.Accepted(receipt, updatedExecution, messageDelta)
        }
    }

    override suspend fun commitHistory(
        userId: String,
        key: ClientRequestKey,
        input: ClientHistoryInput,
        acceptedRequest: ClientRequest,
    ): ClientRequestResult = serialize(userId, key) {
        acceptedRequest.requireKey(key)
        require(acceptedRequest.threadId == null)
        appendHistory(userId, key.chatId, input)
        insertClientRequest(this, acceptedRequest)
        ClientRequestResult.HistoryAccepted(acceptedRequest)
    }

    private fun Connection.appendHistory(userId: String, chatId: UUID, input: ClientHistoryInput) {
        val message = messageWriter.append(
            connection = this,
            userId = userId,
            chatId = chatId,
            role = input.role,
            content = input.content,
            metadata = mapOf(CLIENT_HISTORY_MESSAGE_METADATA_KEY to (input.toolArgumentsJson ?: "true")),
            id = input.messageId,
            createdAt = input.createdAt,
        )
        if (captureHistoryMemory && input.toolArgumentsJson == null && when (input.role) { ChatRole.USER, ChatRole.ASSISTANT -> true; else -> false }) {
            historyMemory.enqueue(this, message)
        }
    }

    private fun Connection.appendSubmittedInput(userId: String, chatId: UUID, input: ClientFollowUpInput): ChatMessage =
        messageWriter.append(
            connection = this,
            userId = userId,
            chatId = chatId,
            role = ChatRole.USER,
            content = input.content,
            attachments = input.attachments,
            metadata = input.metadata,
            id = input.messageId,
            createdAt = input.createdAt,
        )

    override suspend fun cancel(
        userId: String,
        key: ClientRequestKey,
        threadId: UUID,
        runtimeAvailable: Boolean,
        restOwner: String?,
        acceptedRequest: ClientRequest,
        rejectedRequest: (AgentExecution?) -> ClientRequest,
    ): ClientRequestResult = serialize(userId, key) {
        val execution = findExecution(userId, key.chatId, threadId)
        routeToOwner(execution, restOwner, runtimeAvailable)?.let { return@serialize it }
        if (execution == null || !execution.status.acceptsInput() || !runtimeAvailable) {
            reject(key, execution, rejectedRequest)
        } else {
            acceptedRequest.requireKey(key)
            require(acceptedRequest.threadId == threadId)
            val cancelling = checkNotNull(executionWriter.transition(this, execution, AgentExecutionStatus.CANCELLING))
            insertClientRequest(this, acceptedRequest)
            ClientRequestResult.Accepted(acceptedRequest, cancelling)
        }
    }

    private suspend fun serialize(
        userId: String,
        key: ClientRequestKey,
        mutation: Connection.() -> ClientRequestResult,
    ): ClientRequestResult = dataSource.write(afterCommit = { result ->
        if (result is ClientRequestResult.Accepted) metrics?.executions?.committed(result.execution)
    }) { connection ->
        connection.lockChat(userId, key.chatId)
        connection.findClientRequest(key.chatId, key.requestId)?.replay(key) ?: connection.mutation()
    }
}

private fun Connection.routeToOwner(
    execution: AgentExecution?, localOwner: String?, runtimeAvailable: Boolean = true,
): ClientRequestResult.RouteTo? {
    if (localOwner == null || execution == null || !execution.status.acceptsInput()) return null
    val owner = execution.runtimeOwner
    val leaseIsLive = hasLiveLease(execution.id)
    if (leaseIsLive && owner == localOwner && runtimeAvailable) return null
    return ClientRequestResult.RouteTo(owner.takeIf { leaseIsLive && owner != localOwner })
}

internal fun Connection.hasLiveLease(threadId: UUID): Boolean =
    prepareStatement("select runtime_lease_until > clock_timestamp() from agent_executions where id = ?").use { statement ->
        statement.setObject(1, threadId)
        statement.executeQuery().use { rows -> rows.next() && rows.getBoolean(1) }
    }

private fun Connection.orionDeliveryMode(threadId: UUID): String? =
    prepareStatement("select mode from orion_turn_deliveries where thread_id = ?").use { statement ->
        statement.setObject(1, threadId)
        statement.executeQuery().use { rows -> if (rows.next()) rows.getString(1) else null }
    }

private fun Connection.saveOrionTurn(execution: AgentExecution, requestId: String, mode: String, scheduleDelivery: Boolean = true) {
    prepareStatement(
        """
        insert into orion_turn_deliveries(thread_id, request_id, mode, destination_set_at, finished_at)
        values (?, ?, ?, ?, case when ? then null else clock_timestamp() end)
        on conflict (thread_id) do update set request_id = excluded.request_id, destination_set_at = excluded.destination_set_at
        """.trimIndent(),
    ).use { statement ->
        statement.setObject(1, execution.id)
        statement.setString(2, requestId)
        statement.setString(3, mode)
        // Progress and its destination are stamped by the same runtime owner.
        statement.setInstant(4, Instant.now())
        statement.setBoolean(5, scheduleDelivery)
        statement.executeUpdate()
    }
    prepareStatement(
        "update chats set last_client_device_id = ?::jsonb->>'deviceId' where id = ?",
    ).use { statement ->
        statement.setString(1, execution.latestDeviceContextJson)
        statement.setObject(2, execution.chatId)
        statement.executeUpdate()
    }
}

private fun Connection.listMessages(
    userId: String,
    chatId: UUID,
    afterSeq: Long,
    throughSeq: Long,
): List<ChatMessage> = prepareStatement(
    """
    select * from messages
    where user_id = ? and chat_id = ? and seq > ? and seq <= ?
    order by seq asc
    """.trimIndent()
).use { statement ->
    statement.setString(1, userId)
    statement.setObject(2, chatId)
    statement.setLong(3, afterSeq)
    statement.setLong(4, throughSeq)
    statement.executeQuery().use { resultSet ->
        buildList {
            while (resultSet.next()) {
                add(resultSet.toMessage())
            }
        }
    }
}

private fun Connection.findClientRequest(chatId: UUID, requestId: String): ClientRequest? =
    prepareStatement("select * from client_requests where chat_id = ? and request_id = ?").use { statement ->
        statement.setObject(1, chatId)
        statement.setString(2, requestId)
        statement.executeQuery().use { resultSet ->
            if (resultSet.next()) resultSet.toClientRequest() else null
        }
    }

internal fun Connection.findExecution(userId: String, chatId: UUID, threadId: UUID, lock: Boolean = true): AgentExecution? =
    prepareStatement(
        "select * from agent_executions where user_id = ? and chat_id = ? and id = ?" + if (lock) " for update" else ""
    ).use { statement ->
        statement.setString(1, userId)
        statement.setObject(2, chatId)
        statement.setObject(3, threadId)
        statement.executeQuery().use { resultSet ->
            if (resultSet.next()) resultSet.toExecution() else null
        }
    }

internal fun Connection.findActiveExecution(userId: String, chatId: UUID, lock: Boolean = true): AgentExecution? =
    prepareStatement(
        """
        select * from agent_executions
        where user_id = ? and chat_id = ?
          and status in ('queued', 'running', 'waiting_option', 'cancelling')
        order by started_at desc
        limit 1
        """.trimIndent() + if (lock) " for update" else ""
    ).use { statement ->
        statement.setString(1, userId)
        statement.setObject(2, chatId)
        statement.executeQuery().use { resultSet ->
            if (resultSet.next()) resultSet.toExecution() else null
        }
    }

private fun Connection.reject(
    key: ClientRequestKey,
    execution: AgentExecution?,
    requestFactory: (AgentExecution?) -> ClientRequest,
): ClientRequestResult.Rejected {
    val request = requestFactory(execution).also { it.requireKey(key) }
    insertClientRequest(this, request)
    return ClientRequestResult.Rejected(request)
}

private fun ClientRequest.replay(key: ClientRequestKey): ClientRequestResult =
    if (kind == key.kind && (payloadHash == key.payloadHash || payloadHash == key.inheritedToolPayloadHash)) {
        ClientRequestResult.Duplicate(this)
    } else {
        ClientRequestResult.Conflict
    }

private fun ClientRequest.requireKey(key: ClientRequestKey) {
    require(chatId == key.chatId && requestId == key.requestId && kind == key.kind && payloadHash == key.payloadHash)
}

private fun ResultSet.toClientRequest(): ClientRequest = ClientRequest(
    chatId = getObject("chat_id", UUID::class.java),
    requestId = getString("request_id"),
    kind = getString("kind"),
    threadId = getObject("thread_id", UUID::class.java),
    payloadHash = getString("payload_hash"),
    ackJson = getString("ack_json"),
    receivedAt = instant("received_at"),
)

private fun insertClientRequest(connection: Connection, request: ClientRequest) {
    connection.prepareStatement(
        """
        insert into client_requests(
          chat_id, request_id, kind, thread_id, payload_hash, ack_json, received_at
        ) values (?, ?, ?, ?, ?, ?, ?)
        """.trimIndent()
    ).use { statement ->
        statement.setObject(1, request.chatId)
        statement.setString(2, request.requestId)
        statement.setString(3, request.kind)
        statement.setObject(4, request.threadId)
        statement.setString(5, request.payloadHash)
        statement.setJson(6, request.ackJson)
        statement.setInstant(7, request.receivedAt)
        statement.executeUpdate()
    }
}
