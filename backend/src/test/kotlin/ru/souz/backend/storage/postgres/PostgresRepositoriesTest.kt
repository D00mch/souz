package ru.souz.backend.storage.postgres

import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.ResultSet
import java.sql.SQLException
import java.sql.PreparedStatement
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CyclicBarrier
import javax.sql.DataSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import ru.souz.backend.agent.model.AgentConversationKey
import ru.souz.backend.agent.session.AgentConversationSession
import ru.souz.backend.agent.session.AgentConversationState
import ru.souz.backend.agent.session.AgentStateConflictException
import ru.souz.backend.agent.session.toConversationSession
import ru.souz.backend.agent.session.toState
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.chat.model.ChatRole
import ru.souz.backend.chat.model.CLIENT_HISTORY_MESSAGE_METADATA_KEY
import ru.souz.backend.client.CLIENT_REPLY_ATTACHMENTS_METADATA_KEY
import ru.souz.backend.client.ClientToolDefinition
import ru.souz.backend.client.DiscoveredClientTools
import ru.souz.backend.client.clientReplyAttachments
import ru.souz.backend.client.model.ClientRequest
import ru.souz.backend.client.repository.ClientFollowUpInput
import ru.souz.backend.client.repository.ClientHistoryInput
import ru.souz.backend.client.repository.ClientRequestKey
import ru.souz.backend.client.repository.ClientRequestResult
import ru.souz.backend.options.model.Option
import ru.souz.backend.options.model.OptionAnswer
import ru.souz.backend.options.model.OptionKind
import ru.souz.backend.options.model.OptionItem
import ru.souz.backend.options.model.OptionStatus
import ru.souz.backend.options.repository.OptionAnswerUpdateResult
import ru.souz.backend.events.model.AgentEventType
import ru.souz.backend.events.model.ExecutionCancelledPayload
import ru.souz.backend.events.model.ExecutionFinishedPayload
import ru.souz.backend.events.model.ThreadCompletedPayload
import ru.souz.backend.events.model.ToolCallStartedPayload
import ru.souz.backend.events.bus.AgentEventBus
import ru.souz.backend.events.service.AgentEventService
import ru.souz.backend.execution.model.AgentExecution
import ru.souz.backend.execution.model.AgentExecutionStatus
import ru.souz.backend.execution.model.AgentExecutionUsage
import ru.souz.backend.execution.repository.ActiveAgentExecutionConflictException
import ru.souz.backend.keys.model.UserProviderKey
import ru.souz.backend.personality.PERSONALITY_SYNC_COMMAND
import ru.souz.backend.settings.model.ToolPermission
import ru.souz.backend.settings.model.ToolPermissionMode
import ru.souz.backend.settings.model.UserMcpServer
import ru.souz.backend.settings.model.UserSettings
import ru.souz.backend.toolcall.model.ToolCallStatus
import ru.souz.backend.toolcall.repository.ToolCallContext
import ru.souz.backend.testutil.rawEventPayload
import ru.souz.llms.LLMMessageRole
import ru.souz.llms.LLMModel
import ru.souz.llms.LLMRequest
import ru.souz.llms.LlmProvider
import ru.souz.llms.restJsonMapper

class PostgresRepositoriesTest {
    
    @Test
    fun `user settings repository tolerates legacy partial settings json`() = runTest {
        val schema = newPostgresSchema("postgres_legacy_settings_json")
        val dataSource = PostgresDataSourceFactory.create(postgresAppConfig(schema).postgres)
        val userRepository = PostgresUserRepository(dataSource)
        val settingsRepository = PostgresUserSettingsRepository(dataSource)

        dataSource.use {
            userRepository.ensureUser("legacy-user")
            dataSource.write { connection ->
                connection.prepareStatement(
                    """
                    insert into user_settings(user_id, settings_json, created_at, updated_at)
                    values (?, ?, ?, ?)
                    """.trimIndent()
                ).use { statement ->
                    statement.setString(1, "legacy-user")
                    statement.setJson(
                        2,
                        """
                        {
                          "defaultModel": "${LLMModel.Max.alias}",
                          "contextSize": 12000,
                          "temperature": 0.2,
                          "locale": "en-US",
                          "timeZone": "Europe/Amsterdam"
                        }
                        """.trimIndent(),
                    )
                    statement.setInstant(3, Instant.parse("2026-05-01T09:00:00Z"))
                    statement.setInstant(4, Instant.parse("2026-05-01T09:00:00Z"))
                    statement.executeUpdate()
                }
            }

            val stored = settingsRepository.get("legacy-user")

            assertNotNull(stored)
            assertEquals("legacy-user", stored.userId)
            assertEquals(LLMModel.Max.alias, stored.defaultModel)
            assertEquals(0.2f, stored.temperature)
            assertEquals(Locale.forLanguageTag("en-US"), stored.locale)
            assertEquals(ZoneId.of("Europe/Amsterdam"), stored.timeZone)
            assertNull(stored.systemPrompt)
            assertNull(stored.enabledTools)
            assertNull(stored.showToolEvents)
            assertNull(stored.streamingMessages)
            assertNull(stored.narrateSteps)
            assertNull(stored.interfaceLanguage)
            assertNull(stored.requestTimeoutMillis)
            assertNull(stored.useFewShotExamples)
            assertTrue(stored.toolPermissions.isEmpty())
            assertTrue(stored.mcp.isEmpty())
        }
    }

    @Test
    fun `user settings repository saves and restores explicit created and updated timestamps`() = runTest {
        val schema = newPostgresSchema("postgres_user_settings_timestamps")
        val dataSource = PostgresDataSourceFactory.create(postgresAppConfig(schema).postgres)
        val userRepository = PostgresUserRepository(dataSource)
        val settingsRepository = PostgresUserSettingsRepository(dataSource)
        val settings = UserSettings(
            userId = "user-a",
            defaultModel = LLMModel.Max.alias,
            reasoningEffort = "low",
            narrateSteps = true,
            temperature = 0.7f,
            locale = Locale.forLanguageTag("en-US"),
            timeZone = ZoneId.of("UTC"),
            systemPrompt = "system-user-a",
            enabledTools = setOf("ListFiles"),
            showToolEvents = true,
            streamingMessages = true,
            interfaceLanguage = "en",
            requestTimeoutMillis = 45_000L,
            useFewShotExamples = false,
            toolPermissions = mapOf("ListFiles" to ToolPermission(ToolPermissionMode.ALLOW)),
            mcp = mapOf("repo" to UserMcpServer(enabled = true)),
            createdAt = Instant.parse("2026-05-01T09:00:00Z"),
            updatedAt = Instant.parse("2026-05-01T09:05:00Z"),
        )

        dataSource.use {
            userRepository.ensureUser(settings.userId)

            val saved = settingsRepository.save(settings)
            val stored = settingsRepository.get(settings.userId)

            assertEquals(settings, saved)
            assertEquals(settings, stored)
            assertEquals(settings.createdAt, stored?.createdAt)
            assertEquals(settings.updatedAt, stored?.updatedAt)
        }
    }

    @Test
    fun `setInstant binds non null instants as utc timestamptz`() {
        val calls = mutableListOf<Pair<String, List<Any?>>>()
        val statement = Proxy.newProxyInstance(
            PreparedStatement::class.java.classLoader,
            arrayOf(PreparedStatement::class.java),
        ) { _, method, args ->
            when (method.name) {
                "setObject", "setNull" -> calls += method.name to args.orEmpty().toList()
            }
            null
        } as PreparedStatement
        val instant = Instant.parse("2026-05-01T09:00:00Z")

        statement.setInstant(1, instant)

        assertEquals(
            listOf(
                "setObject" to listOf<Any?>(
                    1,
                    OffsetDateTime.ofInstant(instant, ZoneOffset.UTC),
                    Types.TIMESTAMP_WITH_TIMEZONE,
                )
            ),
            calls,
        )
    }

    @Test
    fun `provider key repository ignores invalid provider rows`() = runTest {
        val schema = newPostgresSchema("postgres_invalid_provider_rows")
        val dataSource = PostgresDataSourceFactory.create(postgresAppConfig(schema).postgres)
        val userRepository = PostgresUserRepository(dataSource)
        val repository = PostgresUserProviderKeyRepository(dataSource)

        dataSource.use {
            userRepository.ensureUser("user-a")
            dataSource.write { connection ->
                connection.prepareStatement(
                    """
                    insert into user_provider_keys(
                        user_id,
                        provider,
                        encrypted_api_key,
                        key_hint,
                        created_at,
                        updated_at
                    )
                    values (?, ?, ?, ?, ?, ?)
                    """.trimIndent()
                ).use { statement ->
                    statement.setString(1, "user-a")
                    statement.setString(2, "OPENAI")
                    statement.setBytes(3, "enc-openai".toByteArray())
                    statement.setString(4, "...1234")
                    statement.setInstant(5, Instant.parse("2026-05-01T09:00:00Z"))
                    statement.setInstant(6, Instant.parse("2026-05-01T09:00:00Z"))
                    statement.executeUpdate()

                    statement.setString(1, "user-a")
                    statement.setString(2, "BROKEN_PROVIDER")
                    statement.setBytes(3, "enc-broken".toByteArray())
                    statement.setString(4, "...9999")
                    statement.setInstant(5, Instant.parse("2026-05-01T09:01:00Z"))
                    statement.setInstant(6, Instant.parse("2026-05-01T09:01:00Z"))
                    statement.executeUpdate()
                }
            }

            val keys = repository.list("user-a")

            assertEquals(1, keys.size)
            assertEquals(LlmProvider.OPENAI, keys.single().provider)
            assertEquals("...1234", keys.single().keyHint)
        }
    }

    @Test
    fun `user repository upserts single user row and throttles last seen updates`() = runTest {
        val schema = newPostgresSchema("postgres_users")
        val dataSource = PostgresDataSourceFactory.create(postgresAppConfig(schema).postgres)
        val repository = PostgresUserRepository(dataSource)

        dataSource.use {
            val first = repository.ensureUser("user-a")
            val second = repository.ensureUser("user-a")

            assertEquals("user-a", first.id)
            assertEquals(first.createdAt, second.createdAt)
            assertEquals(first.lastSeenAt, second.lastSeenAt)
            assertEquals(1, userCount(it))
        }
    }

    @Test
    fun `tool call repository round trips lifecycle rows`() = runTest {
        val schema = newPostgresSchema("postgres_tool_calls")

        postgresRepositories(schema).use { repositories ->
            val chat = chat(userId = "user-tools", updatedAt = Instant.parse("2026-05-01T10:00:00Z"))
            repositories.userRepository.ensureUser(chat.userId)
            repositories.chatRepository.create(chat)
            val execution = execution(
                userId = chat.userId,
                chatId = chat.id,
                assistantMessageId = null,
                status = AgentExecutionStatus.RUNNING,
                startedAt = Instant.parse("2026-05-01T10:01:00Z"),
            )
            repositories.executionRepository.create(execution)

            repositories.toolCallRepository.started(
                userId = chat.userId,
                chatId = chat.id,
                executionId = execution.id,
                start = ToolCallStartedPayload("tool-1", "OpenBrowser", listOf("url"),
                    restJsonMapper.createObjectNode().put("url", "https://example.com")),
                includeEvent = false,
                startedAt = Instant.parse("2026-05-01T10:01:01Z"),
            )
            repositories.toolCallRepository.failed(
                context = ToolCallContext(
                    userId = chat.userId,
                    chatId = chat.id.toString(),
                    executionId = execution.id.toString(),
                    toolCallId = "tool-1",
                ),
                name = "OpenBrowser",
                error = "IllegalStateException: [REDACTED]",
                finishedAt = Instant.parse("2026-05-01T10:01:02Z"),
                durationMs = 1_000,
            )

            val stored = repositories.toolCallRepository.get(
                ToolCallContext(
                    userId = chat.userId,
                    chatId = chat.id.toString(),
                    executionId = execution.id.toString(),
                    toolCallId = "tool-1",
                )
            )

            assertNotNull(stored)
            assertEquals(ToolCallStatus.FAILED, stored.status)
            assertEquals("OpenBrowser", stored.name)
            assertEquals(1_000L, stored.durationMs)
        }
    }

    @Test
    fun `public channel metadata does not depend on stored catalogue decoding`() = runTest {
        postgresRepositories(newPostgresSchema("channel_metadata")).use { repositories ->
            val owner = UUID.randomUUID().toString()
            repositories.userRepository.ensureUser(owner)
            val channel = repositories.chatRepository.create(chat(owner, Instant.now()))
            // A legacy/malformed catalogue must not break metadata-only reads.
            repositories.dataSource.connection.use { connection ->
                connection.prepareStatement("update chats set client_tools = '{}'::jsonb, discovered_client_tools = '[]'::jsonb where id = ?").use {
                    it.setObject(1, channel.id)
                    it.executeUpdate()
                }
            }
            assertEquals(listOf(channel), repositories.chatRepository.listClientChannels(owner))
            assertTrue(repositories.chatRepository.listClientChannels("foreign").isEmpty())
        }
    }

    @Test
    fun `receiver SQL returns only requested supporting public chats and no catalogue columns`() = runTest {
        postgresRepositories(newPostgresSchema("receiver_scope")).use { repositories ->
            val owner = "owner"
            val repository = repositories.chatRepository
            repositories.userRepository.ensureUser(owner)
            repositories.userRepository.ensureUser("foreign")
            val tools = listOf(ClientToolDefinition(PERSONALITY_SYNC_COMMAND, "sync", LLMRequest.Parameters("object")))
            fun channel() = chat(owner, Instant.now())
            val declared = repository.create(channel(), tools)
            repository.replaceDiscoveredClientTools(owner, declared.id, DiscoveredClientTools(declared.id, emptyList()))
            val discovered = repository.create(channel().copy(clientType = "mobile_app"))
            repository.replaceDiscoveredClientTools(owner, discovered.id, DiscoveredClientTools(discovered.id, tools))
            val unsupported = repository.create(channel())
            val archived = repository.create(channel().copy(archived = true), tools)
            val internal = repository.create(channel().copy(clientType = "hook"), tools)
            val foreign = repository.create(channel().copy(userId = "foreign"), tools)
            repository.create(channel(), tools) // Disconnected, but otherwise eligible.
            repositories.dataSource.write { connection ->
                // Legacy discovery cached on a different channel must not confer support.
                connection.prepareStatement("update chats set discovered_client_tools = (select discovered_client_tools from chats where id = ?) where id = ?").use {
                    it.setObject(1, discovered.id)
                    it.setObject(2, unsupported.id)
                    it.executeUpdate()
                }
            }
            val expected = setOf(declared.id, discovered.id)
            var queries = 0
            // Inspect the actual PostgreSQL result before the repository can filter or decode it.
            val observed = PostgresChatRepository(object : DataSource by repositories.dataSource {
                override fun getConnection(): Connection {
                    val db = repositories.dataSource.connection
                    return object : Connection by db {
                        override fun prepareStatement(sql: String): PreparedStatement {
                            val query = db.prepareStatement(sql, ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY)
                            return object : PreparedStatement by query {
                                override fun executeQuery(): ResultSet = query.executeQuery().also { rows ->
                                    queries++
                                    val columns = rows.metaData
                                    assertTrue((1..columns.columnCount).none { columns.getColumnTypeName(it) == "jsonb" })
                                    assertEquals(expected, buildSet { while (rows.next()) add(rows.getObject("id", UUID::class.java)) })
                                    rows.beforeFirst()
                                }
                            }
                        }
                    }
                }
            })
            assertTrue(observed.clientToolReceivers(owner, emptyList(), PERSONALITY_SYNC_COMMAND).isEmpty())
            val ids = listOf(declared, discovered, unsupported, archived, internal, foreign).map { it.id }
            assertEquals(expected, observed.clientToolReceivers(owner, ids, PERSONALITY_SYNC_COMMAND).map { it.id }.toSet())
            assertEquals(1, queries)
        }
    }

    @Test
    fun `identical catalogues share one group and named reads retain conflicts outside the target`() = runTest {
        postgresRepositories(newPostgresSchema("tool_groups")).use { repositories ->
            val owner = "owner"
            repositories.userRepository.ensureUser(owner)
            val repository = repositories.chatRepository
            val original = ClientToolDefinition("device.read", "original", LLMRequest.Parameters("object"))
            val override = original.copy(description = "replacement")
            val other = original.copy(name = "device.other")
            val target = repository.create(chat(owner, Instant.now()), listOf(original, other))
            repositories.dataSource.write { connection ->
                connection.prepareStatement(
                    """
                    insert into chats (id, user_id, client_type, request_id, payload_hash, client_tools, discovered_client_tools)
                    select channel, user_id, client_type, channel::text, payload_hash, client_tools,
                           jsonb_build_object('channelId', channel, 'tools', ?::jsonb)
                    from chats cross join (select gen_random_uuid() as channel from generate_series(1, 5000)) providers
                    where id = ?
                    """.trimIndent()
                ).use {
                    it.setString(1, restJsonMapper.writeValueAsString(listOf(override)))
                    it.setObject(2, target.id)
                    assertEquals(5000, it.executeUpdate())
                }
            }
            val groups = mutableListOf<Int>()
            repository.forEachClientToolCatalogue(owner) { definitions, channels ->
                groups += channels.size
                val complete = channels.size > 1
                assertTrue(channels.all { it.discoveryComplete == complete })
                assertEquals(listOf(if (complete) override else original, other), definitions)
            }
            assertEquals(listOf(1, 5000), groups.sorted())
            val named = mutableMapOf<ClientToolDefinition, List<UUID>>()
            repository.forEachClientToolCatalogue(owner, original.name, listOf(target.id)) { definitions, channels ->
                named[definitions.single()] = channels.map { it.id }
            }
            assertEquals(mapOf(original to listOf(target.id), override to emptyList()), named)
        }
    }

    @Test
    fun `public client state round trips through canonical tables`() = runTest {
        val schema = newPostgresSchema("postgres_public_client")

        postgresRepositories(schema).use { repositories ->
            val userId = UUID.randomUUID().toString()
            val chat = chat(userId, Instant.parse("2026-05-01T10:00:00Z")).copy(
                clientType = "mobile_app",
                requestId = "create-1",
                payloadHash = "create-hash",
            )
            repositories.userRepository.ensureUser(userId)
            repositories.chatRepository.create(chat)
            assertEquals(chat, repositories.chatRepository.findByRequestId(userId, "create-1"))

            val execution = execution(
                userId = userId,
                chatId = chat.id,
                assistantMessageId = null,
                status = AgentExecutionStatus.RUNNING,
                startedAt = Instant.parse("2026-05-01T10:01:00Z"),
            ).copy(
                latestDeviceContextJson = """{"deviceId":"phone-1"}""",
            )
            repositories.executionRepository.create(execution)
            val storedExecution = repositories.executionRepository.getByChat(userId, chat.id, execution.id)
            assertEquals("phone-1", storedExecution?.latestDeviceContextJson?.let { restJsonMapper.readTree(it) }?.path("deviceId")?.asText())

            val historyRequest = ClientRequest(
                chatId = chat.id,
                requestId = "history-1",
                kind = "history.append",
                threadId = null,
                payloadHash = "history-hash",
                ackJson = "{}",
                receivedAt = Instant.parse("2026-05-01T10:01:01Z"),
            )
            assertIs<ClientRequestResult.HistoryAccepted>(
                repositories.clientRequestRepository.commitHistory(
                    userId = userId,
                    key = historyRequest.key(),
                    input = ClientHistoryInput(ChatRole.ASSISTANT, "client context"),
                    acceptedRequest = historyRequest,
                )
            )
            assertEquals(historyRequest, repositories.clientRequestRepository.get(chat.id, historyRequest.requestId))
            val storedHistory = repositories.messageRepository.list(userId, chat.id).single()
            assertEquals(ChatRole.ASSISTANT, storedHistory.role)
            assertEquals("client context", storedHistory.content)
            assertEquals(mapOf(CLIENT_HISTORY_MESSAGE_METADATA_KEY to "true"), storedHistory.metadata)
            assertEquals(storedExecution, repositories.executionRepository.getByChat(userId, chat.id, execution.id))

            val eventService = AgentEventService(chatRepository = repositories.chatRepository, eventRepository = repositories.eventRepository, eventBus = AgentEventBus())
            val firstTerminal = eventService.appendDurable(
                userId = userId,
                chatId = chat.id,
                executionId = execution.id,
                type = AgentEventType.THREAD_COMPLETED,
                payload = ThreadCompletedPayload("done"),
            )
            val repeatedTerminal = eventService.appendDurable(
                userId = userId,
                chatId = chat.id,
                executionId = execution.id,
                type = AgentEventType.THREAD_CANCELLED,
                payload = ru.souz.backend.events.model.ThreadCancelledPayload("user_requested"),
            )
            assertEquals(firstTerminal.id, repeatedTerminal.id)

            val firstExecutionTerminal = eventService.appendDurable(
                userId = userId,
                chatId = chat.id,
                executionId = execution.id,
                type = AgentEventType.EXECUTION_FINISHED,
                payload = ExecutionFinishedPayload(execution.id, status = "succeeded"),
            )
            val repeatedExecutionTerminal = eventService.appendDurable(
                userId = userId,
                chatId = chat.id,
                executionId = execution.id,
                type = AgentEventType.EXECUTION_CANCELLED,
                payload = ExecutionCancelledPayload(execution.id),
            )
            assertEquals(firstExecutionTerminal.id, repeatedExecutionTerminal.id)
        }
    }

    @Test
    fun `initial client receipt failure rolls back its execution`() = runTest {
        val schema = newPostgresSchema("postgres_initial_client_receipt")

        postgresRepositories(schema).use { repositories ->
            val chat = chat(UUID.randomUUID().toString(), Instant.parse("2026-05-01T10:00:00Z"))
            repositories.userRepository.ensureUser(chat.userId)
            repositories.chatRepository.create(chat)
            val rolledBackExecution = execution(
                userId = chat.userId,
                chatId = chat.id,
                assistantMessageId = null,
                status = AgentExecutionStatus.QUEUED,
                startedAt = Instant.parse("2026-05-01T10:01:00Z"),
            ).copy(userMessageId = null)
            val rolledBackRequest = ClientRequest(
                chatId = chat.id,
                requestId = "message-bad-json",
                kind = "message.submit",
                threadId = rolledBackExecution.id,
                payloadHash = "payload-bad-json",
                ackJson = "not-json",
                receivedAt = Instant.parse("2026-05-01T10:01:00Z"),
            )

            assertFailsWith<Exception> {
                repositories.clientRequestRepository.resolveMessage(
                    userId = chat.userId,
                    key = rolledBackRequest.key(),
                    requestedThreadId = null,
                    newExecution = rolledBackExecution,
                    acceptedRequest = rolledBackRequest,
                    rejectedRequest = { error("Expected a new execution") },
                )
            }

            assertNull(repositories.executionRepository.get(chat.userId, rolledBackExecution.id))
            assertNull(repositories.clientRequestRepository.get(chat.id, rolledBackRequest.requestId))
        }
    }

    @Test
    fun `follow-up and cancellation effects commit atomically`() = runTest {
        val schema = newPostgresSchema("postgres_followup_input_rollback")

        postgresRepositories(schema).use { repositories ->
            val userId = UUID.randomUUID().toString()
            val chat = chat(userId, Instant.parse("2026-05-01T10:00:00Z"))
            repositories.userRepository.ensureUser(userId)
            repositories.chatRepository.create(chat)
            val execution = execution(
                userId = userId,
                chatId = chat.id,
                assistantMessageId = null,
                status = AgentExecutionStatus.RUNNING,
                startedAt = Instant.parse("2026-05-01T10:01:00Z"),
            )
            repositories.executionRepository.create(execution)
            val request = ClientRequest(
                chatId = chat.id,
                requestId = "message-2",
                kind = "message.submit",
                threadId = execution.id,
                payloadHash = "payload-2",
                ackJson = "{}",
                receivedAt = Instant.parse("2026-05-01T10:01:02Z"),
            )
            val messageId = UUID.randomUUID()
            val historyMessageId = UUID.randomUUID()
            val historyRequest = request.copy(
                requestId = "history-1",
                kind = "history.append",
                threadId = null,
                payloadHash = "history-payload",
                receivedAt = Instant.parse("2026-05-01T10:01:01Z"),
            )
            assertIs<ClientRequestResult.HistoryAccepted>(
                repositories.clientRequestRepository.commitHistory(
                    userId = userId,
                    key = historyRequest.key(),
                    input = ClientHistoryInput(
                        role = ChatRole.ASSISTANT,
                        content = "client history",
                        messageId = historyMessageId,
                        createdAt = historyRequest.receivedAt,
                    ),
                    acceptedRequest = historyRequest,
                )
            )
            val first = assertIs<ClientRequestResult.Accepted>(
                repositories.clientRequestRepository.commitFollowUp(
                    userId = userId,
                    key = request.key(),
                    threadId = execution.id,
                    afterSeq = 0L,
                    input = ClientFollowUpInput(
                        content = "first follow-up",
                        metadata = emptyMap(),
                        latestDeviceContextJson = """{"deviceId":"device-2"}""",
                        messageId = messageId,
                        createdAt = Instant.parse("2026-05-01T10:01:02Z"),
                    ),
                    acceptedRequest = request,
                    rejectedRequest = { error("Expected accepted input") },
                )
            )
            assertEquals(listOf(historyMessageId, messageId), first.messageDelta.map { it.id })
            assertEquals(listOf(ChatRole.ASSISTANT, ChatRole.USER), first.messageDelta.map { it.role })
            assertEquals(request, repositories.clientRequestRepository.get(chat.id, request.requestId))

            val duplicate = repositories.clientRequestRepository.commitFollowUp(
                userId = userId,
                key = request.key(),
                threadId = execution.id,
                afterSeq = 0L,
                input = ClientFollowUpInput("duplicate", emptyMap(), "{}"),
                acceptedRequest = request,
                rejectedRequest = { error("Duplicate must replay") },
            )
            assertEquals(request, assertIs<ClientRequestResult.Duplicate>(duplicate).request)

            val conflict = repositories.clientRequestRepository.commitFollowUp(
                userId = userId,
                key = request.copy(payloadHash = "other-payload").key(),
                threadId = execution.id,
                afterSeq = 0L,
                input = ClientFollowUpInput("conflict", emptyMap(), "{}"),
                acceptedRequest = request,
                rejectedRequest = { error("Conflict must not append") },
            )
            assertIs<ClientRequestResult.Conflict>(conflict)

            val failedRequest = request.copy(
                requestId = "message-3",
                payloadHash = "payload-3",
                receivedAt = Instant.parse("2026-05-01T10:01:03Z"),
            )
            assertFailsWith<Exception> {
                repositories.clientRequestRepository.commitFollowUp(
                    userId = userId,
                    key = failedRequest.key(),
                    threadId = execution.id,
                    afterSeq = 0L,
                    input = ClientFollowUpInput(
                        content = "duplicate-message follow-up",
                        metadata = emptyMap(),
                        latestDeviceContextJson = """{"deviceId":"device-3"}""",
                        messageId = messageId,
                        createdAt = Instant.parse("2026-05-01T10:01:03Z"),
                    ),
                    acceptedRequest = failedRequest,
                    rejectedRequest = { error("Expected accepted input") },
                )
            }
            assertNull(repositories.clientRequestRepository.get(chat.id, failedRequest.requestId))

            val storedExecution = repositories.executionRepository.getByChat(userId, chat.id, execution.id)
            val storedMessages = repositories.messageRepository.list(userId, chat.id)
            assertEquals(
                "device-2",
                storedExecution?.latestDeviceContextJson?.let { restJsonMapper.readTree(it) }?.path("deviceId")?.asText(),
            )
            assertEquals(listOf("client history", "first follow-up"), storedMessages.map { it.content })

            val failedCancel = request.copy(
                requestId = "cancel-bad-json",
                kind = "thread.cancel",
                payloadHash = "cancel-bad-json",
                ackJson = "not-json",
            )
            assertFailsWith<Exception> {
                repositories.clientRequestRepository.cancel(
                    userId = userId,
                    key = failedCancel.key(),
                    threadId = execution.id,
                    runtimeAvailable = true,
                    acceptedRequest = failedCancel,
                    rejectedRequest = { error("Expected accepted cancellation") },
                )
            }
            assertNull(repositories.clientRequestRepository.get(chat.id, failedCancel.requestId))
            assertEquals(AgentExecutionStatus.RUNNING, repositories.executionRepository.get(userId, execution.id)?.status)

            val unavailableCancel = failedCancel.copy(
                requestId = "cancel-unavailable",
                payloadHash = "cancel-unavailable",
                ackJson = "{}",
            )
            assertIs<ClientRequestResult.Rejected>(
                repositories.clientRequestRepository.cancel(
                    userId, unavailableCancel.key(), execution.id, runtimeAvailable = false,
                    acceptedRequest = unavailableCancel,
                    rejectedRequest = { current -> unavailableCancel.copy(threadId = current?.id) },
                )
            )
            assertEquals(unavailableCancel, repositories.clientRequestRepository.get(chat.id, unavailableCancel.requestId))
            assertEquals(AgentExecutionStatus.RUNNING, repositories.executionRepository.get(userId, execution.id)?.status)

            val cancelRequest = failedCancel.copy(
                requestId = "cancel-1",
                payloadHash = "cancel-payload",
                ackJson = "{}",
            )
            val cancellation = assertIs<ClientRequestResult.Accepted>(
                repositories.clientRequestRepository.cancel(
                    userId = userId,
                    key = cancelRequest.key(),
                    threadId = execution.id,
                    runtimeAvailable = true,
                    acceptedRequest = cancelRequest,
                    rejectedRequest = { error("Expected accepted cancellation") },
                )
            )
            val cancelling = cancellation.execution
            assertEquals(AgentExecutionStatus.CANCELLING, cancelling.status)
            assertEquals(cancelRequest, repositories.clientRequestRepository.get(chat.id, cancelRequest.requestId))
        }
    }

    @Test
    fun `chat repository updates title and archived fields`() = runTest {
        val schema = newPostgresSchema("postgres_chat_updates")
        val userId = "opaque/user:42@example.com"
        val chat = chat(
            userId = userId,
            updatedAt = Instant.parse("2026-05-01T09:00:00Z"),
        ).copy(
            title = "Original",
            archived = false,
        )
        val renamedAt = Instant.parse("2026-05-01T09:05:00Z")
        val archivedAt = Instant.parse("2026-05-01T09:10:00Z")
        val touchedAt = Instant.parse("2026-05-01T09:20:00Z")

        postgresRepositories(schema).use { repositories ->
            repositories.userRepository.ensureUser(userId)
            repositories.chatRepository.create(chat)

            val renamed = repositories.chatRepository.updateTitle(
                userId = userId,
                chatId = chat.id,
                title = "Renamed",
                updatedAt = renamedAt,
            )
            assertEquals("Renamed", renamed?.title)
            assertEquals(renamedAt, renamed?.updatedAt)

            val archived = repositories.chatRepository.updateArchived(
                userId = userId,
                chatId = chat.id,
                archived = true,
                updatedAt = archivedAt,
            )
            assertEquals(true, archived?.archived)
            assertEquals(archivedAt, archived?.updatedAt)
            assertEquals(archived, repositories.chatRepository.get(userId, chat.id))
            assertNull(repositories.chatRepository.updateTitle("user-b", chat.id, "Foreign"))
            assertNull(repositories.chatRepository.updateArchived("user-b", chat.id, archived = false))

            repositories.chatRepository.touchUpdatedAt(userId, chat.id, touchedAt)
            repositories.chatRepository.touchUpdatedAt(userId, chat.id, archivedAt)
            val touched = repositories.chatRepository.get(userId, chat.id)
            assertEquals("Renamed", touched?.title)
            assertEquals(true, touched?.archived)
            assertEquals(touchedAt, touched?.updatedAt)
        }
    }

    @Test
    fun `chat repository getOrCreate returns one chat to concurrent creators`() = runTest {
        val schema = newPostgresSchema("postgres_chat_get_or_create_race")
        val userId = "opaque/user:race@example.com"

        postgresRepositories(schema).use { repositories ->
            repositories.userRepository.ensureUser(userId)
            // Simultaneous inserts usually collide on the request-identity constraint before the primary key.
            repeat(20) {
                val chat = chat(userId = userId, updatedAt = Instant.parse("2026-05-01T09:00:00Z"))
                val barrier = CyclicBarrier(2)
                val created = withContext(Dispatchers.IO) {
                    List(2) { async { barrier.await(); repositories.chatRepository.getOrCreate(chat) } }.awaitAll()
                }
                assertEquals(listOf(chat, chat), created)
            }
        }
    }

    @Test
    fun `repositories restore product and runtime state after restart and continue sequences`() = runTest {
        val schema = newPostgresSchema("postgres_repositories_roundtrip")
        val userId = "opaque/user:42@example.com"
        val chat = chat(userId = userId, updatedAt = Instant.parse("2026-05-01T09:00:00Z"))

        postgresRepositories(schema).use { repositories ->
            repositories.userRepository.ensureUser(userId)
            repositories.chatRepository.create(chat)
            val firstMessage = repositories.messageRepository.append(
                userId = userId,
                chatId = chat.id,
                role = ChatRole.USER,
                content = "hello",
            )
            val assistantPlaceholder = repositories.messageRepository.append(
                userId = userId,
                chatId = chat.id,
                role = ChatRole.ASSISTANT,
                content = "",
                metadata = mapOf("kind" to "placeholder"),
            )
            val settings = userSettings(userId = userId)
            repositories.settingsRepository.save(settings)
            val providerKey = UserProviderKey(
                userId = userId,
                provider = LlmProvider.OPENAI,
                encryptedApiKey = "enc-openai-user-a",
                keyHint = "...6789",
            )
            repositories.providerKeyRepository.save(providerKey)
            val state = agentState(
                userId = userId,
                chatId = chat.id,
                basedOnMessageSeq = assistantPlaceholder.seq,
                history = listOf(
                    LLMRequest.Message(
                        role = LLMMessageRole.system,
                        content = "system-state",
                    ),
                    LLMRequest.Message(
                        role = LLMMessageRole.user,
                        content = "hello",
                        attachments = listOf("draft.md"),
                        name = "operator",
                    ),
                ),
            )
            repositories.stateRepository.save(state)
            val execution = execution(
                userId = userId,
                chatId = chat.id,
                assistantMessageId = assistantPlaceholder.id,
                status = AgentExecutionStatus.WAITING_OPTION,
                startedAt = Instant.parse("2026-05-01T09:10:00Z"),
            )
            repositories.executionRepository.create(execution)
            val option = option(userId = userId, chatId = chat.id, executionId = execution.id)
            repositories.optionRepository.save(option)
            val firstEvent = repositories.eventRepository.append(
                userId = userId,
                chatId = chat.id,
                executionId = execution.id,
                type = AgentEventType.EXECUTION_STARTED,
                payload = rawEventPayload("requestId" to "req-1"),
            )
            val secondEvent = repositories.eventRepository.append(
                userId = userId,
                chatId = chat.id,
                executionId = execution.id,
                type = AgentEventType.OPTION_REQUESTED,
                payload = rawEventPayload("optionId" to option.id.toString()),
            )

            assertEquals(chat, repositories.chatRepository.get(userId, chat.id))
            assertEquals(listOf(chat), repositories.chatRepository.list(userId))
            assertEquals(settings, repositories.settingsRepository.get(userId))
            assertEquals(listOf(providerKey), repositories.providerKeyRepository.list(userId))
            assertEquals(state, repositories.stateRepository.get(userId, chat.id))
            assertEquals(listOf(firstMessage, assistantPlaceholder), repositories.messageRepository.list(userId, chat.id))
            assertEquals(assistantPlaceholder, repositories.messageRepository.getById(userId, chat.id, assistantPlaceholder.id))
            assertEquals(execution, repositories.executionRepository.get(userId, execution.id))
            assertEquals(execution, repositories.executionRepository.findActive(userId, chat.id))
            assertEquals(listOf(option), repositories.optionRepository.listByExecution(userId, chat.id, execution.id))
            assertEquals(listOf(firstEvent, secondEvent), repositories.eventRepository.listByChat(userId, chat.id))
        }

        postgresRepositories(schema).use { repositories ->
            val assistantPlaceholder = repositories.messageRepository.list(userId, chat.id).single { it.role == ChatRole.ASSISTANT }
            val execution = repositories.executionRepository.findActive(userId, chat.id)
            val option = repositories.optionRepository.listByExecution(userId, chat.id, execution!!.id).single()

            val updatedAssistant = repositories.messageRepository.updateContent(
                userId = userId,
                chatId = chat.id,
                messageId = assistantPlaceholder.id,
                content = "assistant reply",
            )
            val nextUserMessage = repositories.messageRepository.append(
                userId = userId,
                chatId = chat.id,
                role = ChatRole.USER,
                content = "follow up",
            )
            val answerResult = repositories.optionRepository.answerPending(
                userId = userId,
                optionId = option.id,
                answer = OptionAnswer(
                    selectedOptionIds = setOf("a"),
                    freeText = "because alpha",
                    metadata = mapOf("source" to "web-ui"),
                ),
                answeredAt = Instant.parse("2026-05-01T09:15:00Z"),
            )
            assertNotNull(repositories.executionRepository.transitionIfCurrent(
                execution, AgentExecutionStatus.COMPLETED,
                usage = AgentExecutionUsage(10, 5, 15, 1),
            ))
            val thirdEvent = repositories.eventRepository.append(
                userId = userId,
                chatId = chat.id,
                executionId = execution.id,
                type = AgentEventType.EXECUTION_FINISHED,
                payload = rawEventPayload("status" to "completed"),
            )

            assertEquals(assistantPlaceholder.copy(content = "assistant reply"), updatedAssistant)
            assertEquals(3L, nextUserMessage.seq)
            assertIs<OptionAnswerUpdateResult.Updated>(answerResult)
            assertEquals(3L, thirdEvent.seq)
        }

        postgresRepositories(schema).use { repositories ->
            val storedState = repositories.stateRepository.get(userId, chat.id)
            val execution = repositories.executionRepository.listByChat(userId, chat.id).single()
            val option = repositories.optionRepository.listByExecution(userId, chat.id, execution.id).single()

            assertNotNull(storedState)
            assertEquals(
                listOf("hello", "assistant reply", "follow up"),
                repositories.messageRepository.list(userId, chat.id).map { it.content },
            )
            assertEquals("assistant reply", repositories.messageRepository.get(userId, chat.id, 2L)?.content)
            assertEquals(AgentExecutionStatus.COMPLETED, execution.status)
            assertNull(repositories.executionRepository.findActive(userId, chat.id))
            assertEquals(OptionStatus.ANSWERED, option.status)
            assertEquals(
                listOf("execution.started", "option.requested", "execution.finished"),
                repositories.eventRepository.listByChat(userId, chat.id).map { it.type.value },
            )
        }
    }

    @Test
    fun `transitionIfCurrent preserves fields updated after the expected snapshot`() = runTest {
        postgresRepositories(newPostgresSchema("postgres_transition_fields")).use { r ->
            val chat = chat("user-transition", Instant.parse("2026-05-01T10:00:00Z"))
            r.userRepository.ensureUser(chat.userId)
            r.chatRepository.create(chat)
            val stale = r.executionRepository.create(execution(
                chat.userId, chat.id, null, AgentExecutionStatus.RUNNING, chat.updatedAt,
            ).copy(runtimeOwner = "owner", runtimeLeaseUntil = Instant.now().plusSeconds(60),
                usage = AgentExecutionUsage(10, 5, 15, 1)))
            val message = r.messageRepository.append(chat.userId, chat.id, ChatRole.ASSISTANT, "peer response")
            r.dataSource.write { connection ->
                connection.prepareStatement("""
                    update agent_executions set assistant_message_id = ?, runtime_lease_until = ?,
                        latest_device_context = '{"device":"peer"}'::jsonb, metadata = '{"source":"peer"}'::jsonb
                    where id = ?
                """.trimIndent()).use {
                    it.setObject(1, message.id); it.setInstant(2, Instant.now().plusSeconds(600))
                    it.setObject(3, stale.id); assertEquals(1, it.executeUpdate())
                }
            }
            val fresh = assertNotNull(r.executionRepository.get(chat.userId, stale.id))
            val expected = fresh.copy(status = AgentExecutionStatus.CANCELLING, cancelRequested = true)
            assertEquals(expected, r.executionRepository.transitionIfCurrent(stale, AgentExecutionStatus.CANCELLING))
            assertEquals(expected, r.executionRepository.get(chat.userId, stale.id))
            assertNull(r.executionRepository.transitionIfCurrent(stale, AgentExecutionStatus.COMPLETED))
        }
    }

    @Test
    fun `commitTurn replaces stale reply descriptors while preserving other message metadata`() = runTest {
        postgresRepositories(newPostgresSchema("postgres_reply_metadata")).use { r ->
            val chat = chat("user-reply-metadata", Instant.parse("2026-05-01T10:00:00Z"))
            r.userRepository.ensureUser(chat.userId)
            r.chatRepository.create(chat)
            val placeholder = r.messageRepository.append(chat.userId, chat.id, ChatRole.ASSISTANT, "pending",
                metadata = mapOf("source" to "preserved", CLIENT_REPLY_ATTACHMENTS_METADATA_KEY to
                    """[{"objectKey":"expired-key","name":"old.txt","presentation":"document"}]"""))
            val execution = r.executionRepository.create(execution(
                chat.userId, chat.id, placeholder.id, AgentExecutionStatus.RUNNING, chat.updatedAt,
            ))
            assertNotNull(r.executionRepository.commitTurn(execution,
                agentState(chat.userId, chat.id, placeholder.seq, emptyList()), AgentExecutionUsage(10, 5, 15, 1),
                output = "reply", assistantMessageId = placeholder.id))
            val saved = assertNotNull(r.messageRepository.get(chat.userId, chat.id, placeholder.seq))
            assertEquals("reply", saved.content)
            assertEquals(mapOf("source" to "preserved", CLIENT_REPLY_ATTACHMENTS_METADATA_KEY to "[]"), saved.metadata)
            assertTrue(saved.clientReplyAttachments().isEmpty())
        }
    }

    @Test
    fun `commitTurn rolls back all turn writes when state or lifecycle persistence fails`() = runTest {
        for ((table, constraint) in listOf(
            "agent_conversation_state" to "based_on_message_seq < 0",
            "agent_executions" to "status <> 'completed'",
        )) postgresRepositories(newPostgresSchema("postgres_turn_rollback")).use { r ->
            val chat = chat("user-rollback", Instant.parse("2026-05-01T10:00:00Z"))
            r.userRepository.ensureUser(chat.userId)
            r.chatRepository.create(chat)
            val execution = r.executionRepository.create(execution(
                chat.userId, chat.id, null, AgentExecutionStatus.RUNNING, chat.updatedAt,
            ))
            r.dataSource.write { connection -> connection.createStatement().use {
                it.execute("alter table $table add constraint reject_turn check ($constraint)")
            } }
            assertFailsWith<SQLException> {
                r.executionRepository.commitTurn(execution,
                    agentState(chat.userId, chat.id, 0, emptyList()), AgentExecutionUsage(10, 5, 15, 1),
                    output = "reply", assistantMessageId = UUID.randomUUID())
            }
            assertTrue(r.messageRepository.list(chat.userId, chat.id).isEmpty())
            assertNull(r.stateRepository.get(chat.userId, chat.id))
            assertEquals(chat, r.chatRepository.get(chat.userId, chat.id))
            assertEquals(execution, r.executionRepository.get(chat.userId, execution.id))
        }
    }

    @Test
    fun `unique active execution index blocks second active execution`() = runTest {
        val schema = newPostgresSchema("postgres_active_execution")

        postgresRepositories(schema).use { repositories ->
            val chat = chat(userId = "user-active", updatedAt = Instant.parse("2026-05-01T10:00:00Z"))
            repositories.userRepository.ensureUser(chat.userId)
            repositories.chatRepository.create(chat)
            repositories.executionRepository.create(
                execution(
                    userId = chat.userId,
                    chatId = chat.id,
                    assistantMessageId = null,
                    status = AgentExecutionStatus.RUNNING,
                    startedAt = Instant.parse("2026-05-01T10:01:00Z"),
                )
            )

            assertFailsWith<ActiveAgentExecutionConflictException> {
                repositories.executionRepository.create(
                    execution(
                        userId = chat.userId,
                        chatId = chat.id,
                        assistantMessageId = null,
                        status = AgentExecutionStatus.QUEUED,
                        startedAt = Instant.parse("2026-05-01T10:02:00Z"),
                    )
                )
            }
        }
    }

    @Test
    fun `optimistic locking on agent state does not allow stale overwrite`() = runTest {
        val schema = newPostgresSchema("postgres_state_lock")

        postgresRepositories(schema).use { repositories ->
            val chat = chat(userId = "user-lock", updatedAt = Instant.parse("2026-05-01T11:00:00Z"))
            repositories.userRepository.ensureUser(chat.userId)
            repositories.chatRepository.create(chat)

            val inserted = repositories.stateRepository.save(
                agentState(
                    userId = chat.userId,
                    chatId = chat.id,
                    basedOnMessageSeq = 1L,
                    history = listOf(
                        LLMRequest.Message(
                            role = LLMMessageRole.user,
                            content = "state-v1",
                        )
                    ),
                ).copy(rowVersion = 0L)
            )
            val fresh = repositories.stateRepository.save(
                inserted.copy(
                    history = listOf(
                        LLMRequest.Message(
                            role = LLMMessageRole.assistant,
                            content = "state-v2",
                        )
                    ),
                    updatedAt = Instant.parse("2026-05-01T11:05:00Z"),
                )
            )

            val error = assertFailsWith<AgentStateConflictException> {
                repositories.stateRepository.save(
                    inserted.copy(
                        history = listOf(
                            LLMRequest.Message(
                                role = LLMMessageRole.system,
                                content = "stale-overwrite",
                            )
                        ),
                        updatedAt = Instant.parse("2026-05-01T11:10:00Z"),
                    )
                )
            }

            assertEquals(chat.userId, error.userId)
            assertEquals(chat.id, error.chatId)
            assertEquals(fresh, repositories.stateRepository.get(chat.userId, chat.id))
            assertEquals("state-v2", repositories.stateRepository.get(chat.userId, chat.id)?.history?.single()?.content)
        }
    }

    @Test
    fun `durable event replay from db survives restart`() = runTest {
        val schema = newPostgresSchema("postgres_durable_events")
        val userId = "user-events"
        val chat = chat(userId = userId, updatedAt = Instant.parse("2026-05-01T12:00:00Z"))
        val executionId = UUID.randomUUID()

        postgresRepositories(schema).use { repositories ->
            repositories.userRepository.ensureUser(userId)
            repositories.chatRepository.create(chat)
            repositories.eventRepository.append(
                userId = userId,
                chatId = chat.id,
                executionId = executionId,
                type = AgentEventType.EXECUTION_STARTED,
                payload = rawEventPayload("step" to "start"),
            )
            repositories.eventRepository.append(
                userId = userId,
                chatId = chat.id,
                executionId = executionId,
                type = AgentEventType.MESSAGE_COMPLETED,
                payload = rawEventPayload("step" to "done"),
            )
        }

        postgresRepositories(schema).use { repositories ->
            val service = AgentEventService(
                chatRepository = repositories.chatRepository,
                eventRepository = repositories.eventRepository,
                eventBus = AgentEventBus(),
            )

            val stream = service.openPublicStream(userId = userId, chatId = chat.id, afterSeq = 1L)
            try {
                assertEquals(
                    listOf("message.completed"),
                    stream.replay.map { it.type.value },
                )
                assertEquals(2L, stream.replay.single().seq)
            } finally {
                stream.close()
            }
        }
    }

    @Test
    fun `conversation session round trips through postgres agent state`() = runTest {
        val schema = newPostgresSchema("postgres_legacy_session")

        postgresRepositories(schema).use { repositories ->
            val chatId = UUID.randomUUID()
            repositories.userRepository.ensureUser("opaque/user:session")
            repositories.chatRepository.create(
                chat(
                    userId = "opaque/user:session",
                    updatedAt = Instant.parse("2026-05-01T13:00:00Z"),
                ).copy(id = chatId)
            )
            val key = AgentConversationKey.fromChat(
                userId = "opaque/user:session",
                chatId = chatId,
            )
            val session = AgentConversationSession(
                history = listOf(
                    LLMRequest.Message(
                        role = LLMMessageRole.user,
                        content = "hello",
                    ),
                    LLMRequest.Message(
                        role = LLMMessageRole.assistant,
                        content = "world",
                    ),
                ),
                temperature = 0.25f,
                locale = "en-US",
                timeZone = "Europe/Amsterdam",
                basedOnMessageSeq = 2L,
                rowVersion = 0L,
            )

            repositories.stateRepository.save(session.toState(key))

            val storedState = assertNotNull(repositories.stateRepository.get(key.userId, chatId))
            assertEquals(session, storedState.toConversationSession())
            assertEquals(session.history, storedState.history)
            assertEquals(Locale.forLanguageTag("en-US"), storedState.locale)
            assertEquals(ZoneId.of("Europe/Amsterdam"), storedState.timeZone)
            assertEquals(2L, storedState.basedOnMessageSeq)
        }
    }

    private fun postgresRepositories(schema: String): PostgresRepositoryBundle {
        val dataSource = PostgresDataSourceFactory.create(postgresAppConfig(schema).postgres)
        return PostgresRepositoryBundle(
            dataSource = dataSource,
            userRepository = PostgresUserRepository(dataSource),
            chatRepository = PostgresChatRepository(dataSource),
            clientRequestRepository = PostgresClientRequestRepository(dataSource),
            messageRepository = PostgresMessageRepository(dataSource),
            stateRepository = PostgresAgentStateRepository(dataSource),
            executionRepository = PostgresAgentExecutionRepository(dataSource),
            optionRepository = PostgresOptionRepository(dataSource),
            eventRepository = PostgresAgentEventRepository(dataSource),
            toolCallRepository = PostgresToolCallRepository(dataSource),
            settingsRepository = PostgresUserSettingsRepository(dataSource),
            providerKeyRepository = PostgresUserProviderKeyRepository(dataSource),
        )
    }

    private fun userSettings(
        userId: String,
        defaultModel: LLMModel = LLMModel.Max,
    ): UserSettings =
        UserSettings(
            userId = userId,
            defaultModel = defaultModel.alias,
            temperature = 0.7f,
            locale = Locale.forLanguageTag("ru-RU"),
            timeZone = ZoneId.of("Europe/Moscow"),
            systemPrompt = "system-$userId",
            enabledTools = setOf("ListFiles"),
            showToolEvents = true,
            streamingMessages = true,
            interfaceLanguage = "ru",
            requestTimeoutMillis = 40_000L,
            useFewShotExamples = true,
            toolPermissions = mapOf("ListFiles" to ToolPermission(ToolPermissionMode.ALLOW)),
            mcp = mapOf("repo" to UserMcpServer(enabled = true)),
            createdAt = Instant.parse("2026-05-01T08:00:00Z"),
            updatedAt = Instant.parse("2026-05-01T08:05:00Z"),
        )

    private fun chat(
        userId: String,
        updatedAt: Instant,
    ): Chat =
        Chat(
            id = UUID.randomUUID(),
            userId = userId,
            title = "chat-$userId",
            archived = false,
            createdAt = Instant.parse("2026-05-01T07:00:00Z"),
            updatedAt = updatedAt,
        )

    private fun agentState(
        userId: String,
        chatId: UUID,
        basedOnMessageSeq: Long,
        history: List<LLMRequest.Message>,
    ): AgentConversationState =
        AgentConversationState(
            userId = userId,
            chatId = chatId,
            schemaVersion = 1,
            history = history,
            temperature = 0.3f,
            locale = Locale.forLanguageTag("ru-RU"),
            timeZone = ZoneId.of("Europe/Moscow"),
            basedOnMessageSeq = basedOnMessageSeq,
            updatedAt = Instant.parse("2026-05-01T08:15:00Z"),
            rowVersion = 7L,
        )

    private fun userCount(dataSource: DataSource): Int =
        dataSource.connection.use { connection ->
            connection.prepareStatement("select count(*) from users").use { statement ->
                statement.executeQuery().use { resultSet ->
                    resultSet.next()
                    resultSet.getInt(1)
                }
            }
        }

    private fun execution(
        userId: String,
        chatId: UUID,
        assistantMessageId: UUID?,
        status: AgentExecutionStatus,
        startedAt: Instant,
    ): AgentExecution =
        AgentExecution(
            id = UUID.randomUUID(),
            userId = userId,
            chatId = chatId,
            userMessageId = UUID.randomUUID(),
            assistantMessageId = assistantMessageId,
            status = status,
            requestId = "req-$userId",
            clientMessageId = "client-$userId",
            model = LLMModel.Max.alias,
            provider = LLMModel.Max.provider,
            startedAt = startedAt,
            finishedAt = null,
            cancelRequested = false,
            errorCode = null,
            errorMessage = null,
            usage = null,
            metadata = mapOf(
                "source" to "test",
                "assistantMessageId" to assistantMessageId.toString(),
            ),
        )

    private fun option(
        userId: String,
        chatId: UUID,
        executionId: UUID,
    ): Option =
        Option(
            id = UUID.randomUUID(),
            userId = userId,
            chatId = chatId,
            executionId = executionId,
            kind = OptionKind.GENERIC_SELECTION,
            title = "Pick one",
            selectionMode = "single",
            options = listOf(OptionItem(id = "a", label = "A", content = "alpha")),
            payload = mapOf("origin" to "test"),
            status = OptionStatus.PENDING,
            answer = null,
            createdAt = Instant.parse("2026-05-01T08:30:00Z"),
            expiresAt = null,
            answeredAt = null,
        )
}

private data class PostgresRepositoryBundle(
    val dataSource: com.zaxxer.hikari.HikariDataSource,
    val userRepository: PostgresUserRepository,
    val chatRepository: PostgresChatRepository,
    val clientRequestRepository: PostgresClientRequestRepository,
    val messageRepository: PostgresMessageRepository,
    val stateRepository: PostgresAgentStateRepository,
    val executionRepository: PostgresAgentExecutionRepository,
    val optionRepository: PostgresOptionRepository,
    val eventRepository: PostgresAgentEventRepository,
    val toolCallRepository: PostgresToolCallRepository,
    val settingsRepository: PostgresUserSettingsRepository,
    val providerKeyRepository: PostgresUserProviderKeyRepository,
) : AutoCloseable {
    override fun close() {
        dataSource.close()
    }
}

private fun ClientRequest.key() = ClientRequestKey(chatId, requestId, kind, payloadHash)
