package ru.souz.backend.toolcall.repository

import java.time.Instant
import java.util.UUID
import ru.souz.backend.events.model.AgentEvent
import ru.souz.backend.events.model.ToolCallStartedPayload
import ru.souz.backend.toolcall.model.ToolCall

data class ToolCallContext(
    val userId: String,
    val chatId: String,
    val executionId: String,
    val toolCallId: String,
)

interface ToolCallRepository {
    /** Commits the audit row and, when enabled, the event to publish together. */
    suspend fun started(
        userId: String,
        chatId: UUID,
        executionId: UUID,
        start: ToolCallStartedPayload,
        includeEvent: Boolean,
        startedAt: Instant = Instant.now(),
    ): AgentEvent?

    suspend fun finished(
        context: ToolCallContext,
        name: String,
        resultPreview: String?,
        finishedAt: Instant = Instant.now(),
        durationMs: Long,
    ): ToolCall

    suspend fun failed(
        context: ToolCallContext,
        name: String,
        error: String,
        finishedAt: Instant = Instant.now(),
        durationMs: Long,
    ): ToolCall

    suspend fun get(context: ToolCallContext): ToolCall?

    suspend fun listByExecution(
        context: ToolCallContext,
        limit: Int = DEFAULT_LIMIT,
    ): List<ToolCall>

    companion object {
        const val DEFAULT_LIMIT: Int = 100
    }
}
