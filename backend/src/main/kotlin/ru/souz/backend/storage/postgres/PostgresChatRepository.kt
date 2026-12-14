package ru.souz.backend.storage.postgres

import com.fasterxml.jackson.module.kotlin.readValue
import java.time.Instant
import java.util.UUID
import javax.sql.DataSource
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.chat.repository.ChatRequestConflictException
import ru.souz.backend.chat.repository.ChatRepository
import ru.souz.backend.client.CLIENT_TOOL_DISCOVERY_NAME
import ru.souz.backend.client.ClientToolChannel
import ru.souz.backend.client.ClientToolDefinition
import ru.souz.backend.client.DiscoveredClientTools
import ru.souz.backend.client.supportedClientTypes
import ru.souz.backend.settings.model.PersonalityParameters
import ru.souz.llms.restJsonMapper

class PostgresChatRepository(
    private val dataSource: DataSource,
) : ChatRepository {
    override suspend fun create(chat: Chat, tools: List<ClientToolDefinition>, initialPersonality: PersonalityParameters?): Chat =
        checkNotNull(insert(chat, tools, ignoreDuplicate = false, initialPersonality = initialPersonality))

    override suspend fun getOrCreate(chat: Chat): Chat =
        insert(chat, emptyList(), ignoreDuplicate = true) ?: get(chat.userId, chat.id)
            ?: throw ChatRequestConflictException(chat.userId, chat.requestId)

    override suspend fun deleteEmptyScheduledChat(userId: String, chatId: UUID): Boolean = dataSource.write { connection ->
        // Admission holds this lock until it commits; the next statement then sees its execution.
        connection.lockChat(userId, chatId)
        connection.prepareStatement(
            """
            delete from chats c
            where c.user_id = ? and c.id = ? and c.client_type = 'scheduled_task'
              and not exists (select 1 from agent_executions where chat_id = c.id)
              and not exists (select 1 from messages where chat_id = c.id)
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, userId)
            statement.setObject(2, chatId)
            statement.executeUpdate() == 1
        }
    }

    private suspend fun insert(
        chat: Chat,
        tools: List<ClientToolDefinition>,
        ignoreDuplicate: Boolean,
        initialPersonality: PersonalityParameters? = null,
    ): Chat? = dataSource.write { connection ->
        try {
            if (initialPersonality != null) {
                connection.prepareStatement(
                    "insert into user_personalities(user_id, parameters) values (?, ?) on conflict (user_id) do nothing"
                ).use { statement ->
                    statement.setString(1, chat.userId)
                    statement.setJson(2, postgresStorageMapper.writeValueAsString(initialPersonality))
                    statement.executeUpdate()
                }
            }
            connection.prepareStatement(
                """
                insert into chats(
                  id, user_id, client_type, request_id, payload_hash,
                  title, archived, created_at, updated_at, client_tools, your_name
                )
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                ${if (ignoreDuplicate) "on conflict do nothing" else ""}
                returning $CHAT_COLUMNS
                """.trimIndent()
            ).use { statement ->
                statement.setObject(1, chat.id)
                statement.setString(2, chat.userId)
                statement.setString(3, chat.clientType)
                statement.setString(4, chat.requestId)
                statement.setString(5, chat.payloadHash)
                statement.setString(6, chat.title)
                statement.setBoolean(7, chat.archived)
                statement.setInstant(8, chat.createdAt)
                statement.setInstant(9, chat.updatedAt)
                statement.setString(10, restJsonMapper.writeValueAsString(tools))
                statement.setString(11, chat.yourName)
                statement.executeQuery().use { resultSet ->
                    if (resultSet.next()) resultSet.toChat() else null
                }
            }
        } catch (error: java.sql.SQLException) {
            if (error.isConstraintViolation(CHAT_REQUEST_CONSTRAINT)) {
                throw ChatRequestConflictException(chat.userId, chat.requestId)
            }
            throw error
        }
    }

    override suspend fun listClientChannels(userId: String): List<Chat> = dataSource.read { connection ->
        connection.prepareStatement(
            "select $CHAT_COLUMNS from chats where $PUBLIC_CHANNELS"
        ).use { statement ->
            statement.setString(1, userId)
            statement.setArray(2, connection.createArrayOf("text", supportedClientTypes.toTypedArray()))
            statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toChat()) } }
        }
    }

    override suspend fun clientToolReceivers(userId: String, chatIds: List<UUID>, toolName: String): List<Chat> {
        if (chatIds.isEmpty()) return emptyList()
        val name = restJsonMapper.writeValueAsString(listOf(mapOf("name" to toolName)))
        return dataSource.read { connection ->
            connection.prepareStatement(
                """
                select $CHAT_COLUMNS from chats where $PUBLIC_CHANNELS and id = any(?)
                  and (client_tools @> ?::jsonb or ($DISCOVERED_TOOLS) @> ?::jsonb)
                """.trimIndent()
            ).use { statement ->
                statement.setString(1, userId)
                statement.setArray(2, connection.createArrayOf("text", supportedClientTypes.toTypedArray()))
                statement.setArray(3, connection.createArrayOf("uuid", chatIds.toTypedArray()))
                statement.setString(4, name)
                statement.setString(5, name)
                statement.executeQuery().use { rows -> buildList { while (rows.next()) add(rows.toChat()) } }
            }
        }
    }

    override suspend fun forEachClientToolCatalogue(
        userId: String,
        toolName: String?,
        channelIds: List<UUID>?,
        visit: (List<ClientToolDefinition>, List<ClientToolChannel>) -> Unit,
    ) {
        val context = currentCoroutineContext()
        val tools = when (toolName) {
            null -> EFFECTIVE_TOOLS
            CLIENT_TOOL_DISCOVERY_NAME -> "null::jsonb" // Supplied by the server on every public channel.
            else -> "jsonb_path_query_first($EFFECTIVE_TOOLS, '$[*] ? (@.name == \$name)', jsonb_build_object('name', ?::text))"
        }
        // Restrict only the aggregate. Even a disconnected channel can invalidate a named tool.
        val filter = if (channelIds == null) "" else "filter (where id = any(?))"
        // PostgreSQL JDBC requires a transaction and a positive fetch size for cursor reads.
        dataSource.write { connection ->
            connection.prepareStatement(
                """
                with channels as (
                    select id, coalesce(title, client_type) as label, client_tools, $DISCOVERED_TOOLS as discovered
                    from chats where $PUBLIC_CHANNELS
                )
                select $tools as tools, jsonb_agg(jsonb_build_object(
                    'id', id, 'label', label, 'discoveryComplete', discovered is not null
                )) $filter as providers
                from channels group by 1
                """.trimIndent()
            ).use { statement ->
                statement.fetchSize = 8
                statement.setString(1, userId)
                statement.setArray(2, connection.createArrayOf("text", supportedClientTypes.toTypedArray()))
                var index = 3
                if (toolName != null && toolName != CLIENT_TOOL_DISCOVERY_NAME) statement.setString(index++, toolName)
                if (channelIds != null) statement.setArray(index, connection.createArrayOf("uuid", channelIds.toTypedArray()))
                statement.executeQuery().use { rows ->
                    while (rows.next()) {
                        context.ensureActive()
                        val raw = rows.getString("tools")
                        val definitions = if (toolName == null) {
                            restJsonMapper.readValue<List<ClientToolDefinition>>(raw).distinctBy { it.name }
                        } else listOfNotNull(raw?.let { restJsonMapper.readValue<ClientToolDefinition>(it) })
                        val providers = rows.getString("providers")?.let { restJsonMapper.readValue<List<ClientToolChannel>>(it) }
                        visit(definitions, providers.orEmpty())
                    }
                }
            }
        }
    }

    override suspend fun replaceDiscoveredClientTools(userId: String, chatId: UUID, tools: DiscoveredClientTools) {
        require(tools.channelId == chatId) { "Discovery must belong to its supplying channel." }
        dataSource.write { connection ->
            connection.prepareStatement("update chats set discovered_client_tools = ?::jsonb where user_id = ? and id = ? and not archived").use { statement ->
                statement.setString(1, restJsonMapper.writeValueAsString(tools))
                statement.setString(2, userId)
                statement.setObject(3, chatId)
                check(statement.executeUpdate() == 1) { "Discovery conversation is unavailable." }
            }
        }
    }

    override suspend fun get(userId: String, chatId: UUID): Chat? = dataSource.read { connection ->
        connection.prepareStatement(
            "select $CHAT_COLUMNS from chats where user_id = ? and id = ?"
        ).use { statement ->
            statement.setString(1, userId)
            statement.setObject(2, chatId)
            statement.executeQuery().use { resultSet ->
                if (resultSet.next()) resultSet.toChat() else null
            }
        }
    }

    override suspend fun getById(chatId: UUID): Chat? = dataSource.read { connection ->
        connection.prepareStatement("select $CHAT_COLUMNS from chats where id = ?").use { statement ->
            statement.setObject(1, chatId)
            statement.executeQuery().use { resultSet ->
                if (resultSet.next()) resultSet.toChat() else null
            }
        }
    }

    override suspend fun findByRequestId(userId: String, requestId: String): Chat? = dataSource.read { connection ->
        connection.prepareStatement(
            "select $CHAT_COLUMNS from chats where user_id = ? and request_id = ?"
        ).use { statement ->
            statement.setString(1, userId)
            statement.setString(2, requestId)
            statement.executeQuery().use { resultSet ->
                if (resultSet.next()) resultSet.toChat() else null
            }
        }
    }

    override suspend fun list(
        userId: String,
        limit: Int,
        includeArchived: Boolean,
    ): List<Chat> = dataSource.read { connection ->
        connection.prepareStatement(
            """
            select $CHAT_COLUMNS from chats
            where user_id = ?
              and client_type not in ('hook', 'scheduled_task')
              and (? or archived = false)
            order by updated_at desc
            limit ?
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, userId)
            statement.setBoolean(2, includeArchived)
            statement.setInt(3, limit)
            statement.executeQuery().use { resultSet ->
                buildList {
                    while (resultSet.next()) {
                        add(resultSet.toChat())
                    }
                }
            }
        }
    }

    override suspend fun touchUpdatedAt(userId: String, chatId: UUID, updatedAt: Instant) {
        dataSource.write { connection ->
            touchUpdatedAt(connection, userId, chatId, updatedAt)
        }
    }

    internal fun touchUpdatedAt(connection: java.sql.Connection, userId: String, chatId: UUID, updatedAt: Instant) {
        connection.prepareStatement(
            """
            update chats
            set updated_at = greatest(updated_at, ?)
            where user_id = ? and id = ?
            """.trimIndent()
        ).use { statement ->
            statement.setInstant(1, updatedAt)
            statement.setString(2, userId)
            statement.setObject(3, chatId)
            statement.executeUpdate()
        }
    }

    override suspend fun updateTitle(
        userId: String,
        chatId: UUID,
        title: String,
        updatedAt: Instant,
    ): Chat? = dataSource.write { connection ->
        connection.prepareStatement(
            """
            update chats
            set title = ?, updated_at = ?
            where id = ? and user_id = ?
            returning $CHAT_COLUMNS
            """.trimIndent()
        ).use { statement ->
            statement.setString(1, title)
            statement.setInstant(2, updatedAt)
            statement.setObject(3, chatId)
            statement.setString(4, userId)
            statement.executeQuery().use { resultSet ->
                if (resultSet.next()) resultSet.toChat() else null
            }
        }
    }

    override suspend fun updateArchived(
        userId: String,
        chatId: UUID,
        archived: Boolean,
        updatedAt: Instant,
    ): Chat? = dataSource.write { connection ->
        connection.prepareStatement(
            """
            update chats
            set archived = ?, updated_at = ?
            where id = ? and user_id = ?
            returning $CHAT_COLUMNS
            """.trimIndent()
        ).use { statement ->
            statement.setBoolean(1, archived)
            statement.setInstant(2, updatedAt)
            statement.setObject(3, chatId)
            statement.setString(4, userId)
            statement.executeQuery().use { resultSet ->
                if (resultSet.next()) resultSet.toChat() else null
            }
        }
    }
}

private const val CHAT_COLUMNS = "id, user_id, client_type, request_id, payload_hash, title, archived, created_at, updated_at, your_name"
private const val PUBLIC_CHANNELS = "user_id = ? and not archived and client_type = any(?)"
private const val DISCOVERED_TOOLS =
    "case when lower(discovered_client_tools->>'channelId') = id::text then discovered_client_tools->'tools' end"
// First definition wins, so discovery overrides declarations and an empty discovery restores them.
private const val EFFECTIVE_TOOLS = "case when discovered is null then client_tools else discovered || client_tools end"
