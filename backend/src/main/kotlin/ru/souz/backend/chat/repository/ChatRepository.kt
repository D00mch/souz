package ru.souz.backend.chat.repository

import java.time.Instant
import java.util.UUID
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.client.ClientToolChannel
import ru.souz.backend.client.ClientToolDefinition
import ru.souz.backend.client.DiscoveredClientTools
import ru.souz.backend.settings.model.PersonalityParameters

class ChatRequestConflictException(
    val userId: String,
    val requestId: String,
) : RuntimeException("Chat request $requestId for user $userId already exists.")

interface ChatRepository {
    suspend fun create(
        chat: Chat,
        tools: List<ClientToolDefinition> = emptyList(),
        initialPersonality: PersonalityParameters? = null,
    ): Chat
    /** Inserts by primary key, or returns the existing chat without changing it. */
    suspend fun getOrCreate(chat: Chat): Chat
    /** Deletes a scheduled-task chat with no execution or message, after a concurrent admission commits. */
    suspend fun deleteEmptyScheduledChat(userId: String, chatId: UUID): Boolean
    /** All owned, unarchived public channels; excludes tool catalogue columns. */
    suspend fun listClientChannels(userId: String): List<Chat>
    /** Only matching owned public channels in the supplied set, without loading catalogues. */
    suspend fun clientToolReceivers(userId: String, chatIds: List<UUID>, toolName: String): List<Chat>
    /** Channel IDs restrict provider metadata only. Conflicts include every unarchived public channel. */
    suspend fun forEachClientToolCatalogue(
        userId: String,
        toolName: String? = null,
        channelIds: List<UUID>? = null,
        visit: (List<ClientToolDefinition>, List<ClientToolChannel>) -> Unit,
    )
    suspend fun replaceDiscoveredClientTools(userId: String, chatId: UUID, tools: DiscoveredClientTools)
    suspend fun get(userId: String, chatId: UUID): Chat?
    suspend fun getById(chatId: UUID): Chat?
    suspend fun findByRequestId(userId: String, requestId: String): Chat?
    suspend fun list(
        userId: String,
        limit: Int = DEFAULT_LIMIT,
        includeArchived: Boolean = false,
    ): List<Chat>
    suspend fun touchUpdatedAt(userId: String, chatId: UUID, updatedAt: Instant)
    suspend fun updateTitle(
        userId: String,
        chatId: UUID,
        title: String,
        updatedAt: Instant = Instant.now(),
    ): Chat?
    suspend fun updateArchived(
        userId: String,
        chatId: UUID,
        archived: Boolean,
        updatedAt: Instant = Instant.now(),
    ): Chat?

    companion object {
        const val DEFAULT_LIMIT: Int = 50
        const val MAX_LIMIT: Int = 100
    }
}
