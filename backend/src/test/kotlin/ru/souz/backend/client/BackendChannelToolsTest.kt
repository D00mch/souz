package ru.souz.backend.client

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.time.Instant
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.chat.repository.ChatRepository
import ru.souz.backend.events.bus.AgentEventBus
import ru.souz.backend.events.bus.AgentEventLimits
import ru.souz.backend.events.service.AgentEventService
import ru.souz.backend.events.model.PublicToolCallStartedPayload
import ru.souz.backend.metrics.BackendMetrics
import ru.souz.backend.personality.PERSONALITY_SYNC_COMMAND
import ru.souz.backend.personality.PersonalitySync
import ru.souz.backend.settings.model.PersonalityParameters
import ru.souz.backend.settings.model.PersonalitySnapshot
import ru.souz.backend.toolcall.repository.ToolCallContext
import ru.souz.llms.LLMResponse
import ru.souz.llms.ToolInvocationMeta
import ru.souz.llms.restJsonMapper

@OptIn(ExperimentalCoroutinesApi::class)
class BackendChannelToolsTest {
    @Test
    fun `personality skips offline reads and checks only the subscribing chat before delivery`() = runTest {
        with(Fixture(backgroundScope)) {
            val sync = PersonalitySync(mockk(), chats, events, LiveClientToolDispatcher(registry, events))
            val other = bus.subscribe("other", target.id)
            assertEquals("skipped", sync.deliver(target.userId, PersonalitySnapshot(), target.id))
            coVerify(exactly = 0) { chats.clientToolReceivers(any(), any(), any()) }
            val subscriber = bus.subscribe(target.userId, target.id)
            val peer = bus.subscribe(target.userId, UUID.randomUUID())
            try {
                coEvery { chats.clientToolReceivers(target.userId, any(), PERSONALITY_SYNC_COMMAND) } returns emptyList()
                sync.connected(target)
                coVerify(exactly = 1) { chats.clientToolReceivers(target.userId, listOf(target.id), PERSONALITY_SYNC_COMMAND) }
                coVerify(exactly = 1) { chats.clientToolReceivers(any(), any(), any()) }
                coVerify(exactly = 0) { chats.forEachClientToolCatalogue(any(), any(), any(), any()) }
            } finally {
                peer.close()
                subscriber.close()
                other.close()
            }
        }
    }

    @Test
    fun `channel publication is independent of source delivery and personality sync recovers from full queues`() = runTest {
        with(Fixture(backgroundScope)) {
            val subscription = bus.subscribe(target.userId, target.id)
            registry.register(source, ClientDevice(target.userId, "device", "tv_box", emptySet()))
            try {
                val skill = skill()
                val pending = async(start = CoroutineStart.UNDISPATCHED) { skill.invoke(call, meta) }
                assertFalse(pending.isCompleted)
                subscription.commands.receive()
                pending.cancelAndJoin()
                registry.discard(source)

                val http = async(start = CoroutineStart.UNDISPATCHED) { skill.invoke(call, meta) }
                val command = subscription.commands.receive()
                http.cancelAndJoin()
                repeat(AgentEventLimits.LIVE_BUFFER_SIZE) { assertTrue(bus.publishCommand(command)) }
                assertTrue(skill.invoke(call, meta).content.contains("client_tool_busy"))
                assertTrue(registry.isEmpty())

                val sync = PersonalitySync(mockk(), chats, events,
                    LiveClientToolDispatcher(registry, events))
                for (hasFallback in listOf(true, false)) {
                    val receivingChat = if (hasFallback) target.copy(id = UUID.randomUUID(), clientType = "mobile_app", yourName = "  Луна ") else target
                    // The fallback connects after the first publish failed. The retry must refresh live IDs.
                    var receiver = subscription
                    coEvery { chats.clientToolReceivers(target.userId, any(), PERSONALITY_SYNC_COMMAND) } answers {
                        listOf(target, receivingChat).distinct().filter { it.id in secondArg<List<UUID>>() }
                    }
                    try {
                        val started = testScheduler.currentTime
                        val syncing = async(start = CoroutineStart.UNDISPATCHED) {
                            sync.deliver(target.userId, PersonalitySnapshot(PersonalityParameters(personality = "brief"), 2), target.id, source)
                        }
                        if (hasFallback) receiver = bus.subscribe(target.userId, receivingChat.id)
                        // A lone channel can accept the retry after its stalled queue drains.
                        if (!hasFallback) repeat(AgentEventLimits.LIVE_BUFFER_SIZE) { subscription.commands.receive() }
                        val snapshot = assertIs<PublicToolCallStartedPayload>(receiver.commands.receive().payload)
                        assertTrue(testScheduler.currentTime > started, "The full source queue must trigger a retry.")
                        assertEquals(PERSONALITY_SYNC_COMMAND, snapshot.name)
                        assertEquals(receivingChat.yourName, snapshot.arguments["parameters"]["your_name"]?.textValue())
                        assertEquals("brief", snapshot.arguments["parameters"]["personality"].asText())
                        assertEquals(2L, snapshot.arguments["revision"].asLong())
                        service.handleToolResult(receivingChat, ToolResultFrame("tool.result", receivingChat.id.toString(),
                            source.toString(), snapshot.toolCallId, "succeeded",
                            restJsonMapper.readTree("""{"outcome":"applied","revision":2}"""))).afterSend()
                        assertEquals("synced", syncing.await())
                        assertTrue(registry.isEmpty())
                    } finally {
                        if (hasFallback) receiver.close()
                    }
                }
            } finally {
                subscription.close()
            }
        }
    }

    @Test
    fun `receipt wins timeout before ACK and callers are released on ACK failure cancellation or expiry`() = runTest {
        for (finish in listOf("ack", "write failure", "cancellation", "timeout")) {
            BackendMetrics().use { metrics ->
                with(Fixture(backgroundScope, metrics)) {
                    val subscription = bus.subscribe(target.userId, target.id)
                    try {
                        val skill = skill()
                        val pending = async(start = CoroutineStart.UNDISPATCHED) { skill.invoke(call, meta) }
                        assertEquals(1.0, metrics.registry.get("souz.pending.tool.calls").gauge().value())
                        val command = subscription.commands.receive()
                        val payload = assertIs<PublicToolCallStartedPayload>(command.payload)
                        val frame = ToolResultFrame("tool.result", target.id.toString(), command.executionId.toString(),
                            payload.toolCallId, "succeeded", restJsonMapper.readTree("{\"reply\":\"done\"}"))
                        // Queue the timeout but receive the result before its cancellation is processed.
                        advanceTimeBy(60_000)
                        if (finish == "timeout") {
                            val context = ToolCallContext(target.userId, frame.chatId, frame.threadId, frame.toolCallId)
                            assertNull(registry.acceptChannelTool(context, Instant.parse(payload.deadlineAt)))
                            runCurrent()
                            assertTrue(pending.await().content.contains("client_tool_timed_out"))
                        } else {
                            val handled = service.handleToolResult(target, frame)
                            assertEquals("accepted", assertIs<ToolResultAck>(handled.response).status)
                            advanceTimeBy(60_000)
                            runCurrent()
                            assertFalse(pending.isCompleted, finish)
                            assertEquals("rejected", assertIs<ToolResultAck>(service.handleToolResult(target, frame).response).status)
                            when (finish) {
                                "ack" -> {
                                    handled.afterSend()
                                    assertEquals(frame.result.toString(), pending.await().content)
                                }
                                "write failure" -> {
                                    handled.onSendFailure()
                                    assertTrue(pending.await().content.contains("client_tool_failed"))
                                }
                                else -> {
                                    pending.cancelAndJoin()
                                    handled.afterSend()
                                }
                            }
                        }
                        assertTrue(registry.isEmpty())
                        val outcome = when (finish) {
                            "ack" -> "success"
                            "timeout" -> "timeout"
                            "cancellation" -> "cancelled"
                            else -> "error"
                        }
                        assertEquals(0.0, metrics.registry.get("souz.pending.tool.calls").gauge().value())
                        assertEquals(1.0, metrics.registry.get("souz.tool.calls").tag("outcome", outcome).counter().count())
                        assertEquals(1L, metrics.registry.get("souz.execution.wait.duration").tag("reason", "client_tool").timer().count())
                        assertEquals("rejected", assertIs<ToolResultAck>(service.handleToolResult(target, frame).response).status)
                    } finally {
                        subscription.close()
                    }
                }
            }
        }
    }

    @Test
    fun `local concurrent calls retain device context and resolve independently out of order`() = runTest {
        with(Fixture(backgroundScope)) {
            val device = ClientDevice(target.userId, "speaker", "smart_speaker", emptySet())
            registry.register(source, device)
            val subscription = bus.subscribe(target.userId, target.id)
            try {
                val skill = skill()
                val local = meta.copy(conversationId = target.id.toString())
                val first = async(start = CoroutineStart.UNDISPATCHED) { skill.invoke(call, local) }
                val second = async(start = CoroutineStart.UNDISPATCHED) { skill.invoke(call, local) }
                val commands = List(2) { subscription.commands.receive() }
                val payloads = commands.map { assertIs<PublicToolCallStartedPayload>(it.payload) }
                assertEquals(2, payloads.map { it.toolCallId }.distinct().size)
                assertTrue(commands.all { it.executionId == source && it.seq == null })
                assertTrue(payloads.all { it.deviceId == "speaker" })
                for (index in listOf(1, 0)) {
                    val result = restJsonMapper.readTree("""{"index":$index}""")
                    service.handleToolResult(target, ToolResultFrame("tool.result", target.id.toString(), source.toString(),
                        payloads[index].toolCallId, "succeeded", result)).afterSend()
                    assertEquals(result.toString(), (if (index == 0) first else second).await().content)
                    if (index == 1) assertFalse(first.isCompleted)
                }
            } finally {
                subscription.close()
                registry.discard(source)
            }
            assertTrue(registry.isEmpty())
        }
    }

    private class Fixture(scope: CoroutineScope, private val metrics: BackendMetrics? = null) {
        val source = UUID.randomUUID()
        val target = Chat(UUID.randomUUID(), "user", null, false, Instant.EPOCH, Instant.EPOCH)
        val chats = mockk<ChatRepository> {
            coEvery { get(target.userId, target.id) } returns target
            coEvery { forEachClientToolCatalogue(target.userId, listOf(target.id), any(), any()) } answers {
                arg<(List<ClientToolDefinition>, List<ClientToolChannel>) -> Unit>(3)(
                    listOf(ClientToolDefinition("orion.call", "Control device", ru.souz.llms.LLMRequest.Parameters("object"))),
                    listOf(ClientToolChannel(target.id, target.clientType, false)))
            }
        }
        val bus = AgentEventBus()
        val events = AgentEventService(chats, mockk(), bus)
        val registry = ClientThreadRuntimeRegistry()
        val startedAt = Instant.now()
        suspend fun skill() = BackendClientSkills(registry, events, chats,
            now = { startedAt }, metrics = metrics)
            .catalog(target.userId, emptySet()) {}
            .toolsByCategory.values.firstNotNullOf { it["orion.call"] }
        val service = PublicClientService(chats, mockk(), mockk(), mockk(), registry, scope)
        val call = LLMResponse.FunctionCall("orion.call", mapOf("channelId" to target.id.toString(), "utterance" to "play"))
        val meta = ToolInvocationMeta(target.userId, requestId = source.toString())
    }
}
