package ru.souz.backend.storage.postgres

import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Clock
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import ru.souz.backend.chat.model.CLIENT_HISTORY_MESSAGE_METADATA_KEY
import ru.souz.backend.chat.model.ChatMessage
import ru.souz.backend.chat.model.ChatRole
import ru.souz.backend.client.ClientContractException
import ru.souz.backend.client.ClientThreadOwner
import ru.souz.backend.client.REST_CANCEL
import ru.souz.backend.client.model.ClientRequest
import ru.souz.backend.client.repository.ClientFollowUpInput
import ru.souz.backend.client.repository.ClientHistoryInput
import ru.souz.backend.client.repository.ClientRequestKey
import ru.souz.backend.client.repository.ClientRequestRepository
import ru.souz.backend.client.repository.ClientRequestResult
import ru.souz.backend.client.repository.ClientTurnRequest
import ru.souz.backend.execution.model.AgentExecution
import ru.souz.backend.execution.model.AgentExecutionStatus
import ru.souz.backend.execution.model.acceptsInput
import ru.souz.backend.execution.model.isActive
import ru.souz.backend.metrics.BackendMetrics

class PostgresClientRequestRepository(
    private val dataSource: DataSource,
    private val localRuntimeOwner: String,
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
        turn: ClientTurnRequest,
        newExecution: AgentExecution?,
        initialInput: ClientFollowUpInput?,
    ): ClientRequestResult = serialize(userId, turn.key) {
        val key = turn.key
        val execution = if (turn.requestedThreadId != null) {
            findExecution(userId, key.chatId, turn.requestedThreadId)
        } else {
            findActiveExecution(userId, key.chatId)
        }
        when {
            execution != null && execution.status.acceptsInput() -> {
                if (turn.rest != null) execution.requireRestOwner()
                ClientRequestResult.Continue(execution)
            }
            execution != null || turn.requestedThreadId != null -> reject(key, execution, turn.rejected)
            newExecution == null -> ClientRequestResult.CreateThread
            else -> {
                require(newExecution.userId == userId && newExecution.chatId == key.chatId)
                // REST commits the first message here. A socket writes it at agent startup.
                val message = turn.rest?.let { appendTurnInput(userId, turn, requireNotNull(initialInput)) }
                executionWriter.insert(this, newExecution)
                acceptTurn(turn, newExecution, created = true, listOfNotNull(message))
            }
        }
    }

    override suspend fun commitFollowUp(
        userId: String,
        turn: ClientTurnRequest,
        threadId: UUID,
        afterSeq: Long,
        input: ClientFollowUpInput?,
    ): ClientRequestResult = serialize(userId, turn.key) {
        val key = turn.key
        val execution = findExecution(userId, key.chatId, threadId)
        if (turn.rest != null && execution != null) {
            // An implicit follow-up can race with completion while its attachments are imported.
            if (turn.requestedThreadId == null && !execution.status.isActive()) return@serialize ClientRequestResult.CreateThread
            if (execution.status.acceptsInput()) execution.requireRestRuntime(input != null)
        }
        if (execution == null || !execution.status.acceptsInput() || input == null) {
            return@serialize reject(key, execution, turn.rejected)
        }
        val updated = executionWriter.updateDeviceContext(this, execution, input.latestDeviceContextJson)
        val message = appendTurnInput(userId, turn, input)
        val delta = listMessages(userId, key.chatId, afterSeq, throughSeq = message.seq)
        acceptTurn(turn, updated, created = false, delta)
    }

    private fun Connection.acceptTurn(
        turn: ClientTurnRequest, execution: AgentExecution, created: Boolean, messages: List<ChatMessage>,
    ): ClientRequestResult.Accepted {
        val request = turn.accepted(execution.id, created)
        request.requireKey(turn.key)
        require(request.threadId == execution.id)
        turn.rest?.let { bindDelivery(request, it.scheduleWebhook) }
        insertClientRequest(this, request)
        return ClientRequestResult.Accepted(request, execution, messages)
    }

    override suspend fun commitHistory(
        userId: String,
        key: ClientRequestKey,
        inputs: List<ClientHistoryInput>,
        acceptedRequest: ClientRequest,
    ): ClientRequestResult = serialize(userId, key) {
        acceptedRequest.requireKey(key)
        require(acceptedRequest.threadId == null)
        inputs.forEach { appendHistory(userId, key.chatId, it) }
        insertClientRequest(this, acceptedRequest)
        ClientRequestResult.HistoryAccepted(acceptedRequest)
    }

    private fun Connection.appendTurnInput(
        userId: String, turn: ClientTurnRequest, input: ClientFollowUpInput,
    ): ChatMessage {
        val chatId = turn.key.chatId
        validateAttachments(userId, input.attachments)
        turn.rest?.history?.forEach { appendHistory(userId, chatId, it) }
        return messageWriter.append(this, userId, chatId, ChatRole.USER, input.content,
            metadata = input.metadata, id = input.messageId, createdAt = input.createdAt, attachments = input.attachments)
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

    override suspend fun cancel(
        userId: String,
        key: ClientRequestKey,
        threadId: UUID,
        runtimeAvailable: Boolean,
        acceptedRequest: ClientRequest,
        rejectedRequest: (AgentExecution?) -> ClientRequest,
    ): ClientRequestResult = serialize(userId, key) {
        val execution = findExecution(userId, key.chatId, threadId)
        if (key.kind == REST_CANCEL && execution?.status?.acceptsInput() == true) {
            execution.requireRestRuntime(runtimeAvailable)
        }
        val waitingForOption = key.kind == REST_CANCEL && execution?.status == AgentExecutionStatus.WAITING_OPTION
        if (execution == null || (!waitingForOption && (!execution.status.acceptsInput() || !runtimeAvailable))) {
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
    ): ClientRequestResult = try {
        dataSource.write(afterCommit = { result ->
            if (result is ClientRequestResult.Accepted) metrics?.executions?.committed(result.execution)
        }) { connection ->
            connection.lockChat(userId, key.chatId)
            connection.findClientRequest(key.chatId, key.requestId)?.replay(key) ?: connection.mutation()
        }
    } catch (error: SQLException) {
        if (!error.isConstraintViolation("client_requests_rest_turn_unique")) throw error
        ClientRequestResult.Conflict
    }

    private fun AgentExecution.requireRestOwner() {
        val owner = runtimeOwner
        if (owner == null || runtimeLeaseUntil?.isAfter(Instant.now()) != true) {
            throw ClientContractException("thread_unavailable", "The active thread lease is unavailable.")
        }
        if (owner != localRuntimeOwner) throw ClientThreadOwner(owner)
    }

    private fun AgentExecution.requireRestRuntime(available: Boolean) {
        requireRestOwner()
        if (!available) {
            throw ClientContractException("thread_unavailable", "The active thread is unavailable on this instance.")
        }
    }
}

private fun Connection.bindDelivery(request: ClientRequest, scheduleWebhook: Boolean) {
    // Admission holds the chat lock. A claimed final must survive retries, even after a later turn.
    prepareStatement("""
        update client_rest_deliveries set pending = false
        where chat_id = ? and thread_id <> ? and pending and attempts = 0
    """.trimIndent()).use { statement ->
        statement.setObject(1, request.chatId)
        statement.setObject(2, request.threadId)
        statement.executeUpdate()
    }
    prepareStatement("""
        insert into client_rest_deliveries(thread_id, chat_id, request_key, pending)
        values (?, ?, ?, ?)
        on conflict (thread_id) do update set request_key = excluded.request_key, bound_at = excluded.bound_at
    """.trimIndent()).use { statement ->
        statement.setObject(1, request.threadId)
        statement.setObject(2, request.chatId)
        statement.setObject(3, UUID.fromString(request.requestId))
        statement.setBoolean(4, scheduleWebhook)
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
    if (kind == key.kind && payloadHash == key.payloadHash) {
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
