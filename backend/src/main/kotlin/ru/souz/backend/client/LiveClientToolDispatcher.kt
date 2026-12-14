package ru.souz.backend.client

import java.time.Duration
import java.time.Instant
import java.util.UUID
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.events.model.PublicToolCallStartedPayload
import ru.souz.backend.events.service.AgentEventService
import ru.souz.backend.metrics.BackendMetrics
import ru.souz.backend.toolcall.repository.ToolCallContext
import ru.souz.llms.restJsonMapper

/** Live commands share result correlation, deadlines and wait accounting, without durable replay. */
internal class LiveClientToolDispatcher(
    private val registry: ClientThreadRuntimeRegistry,
    private val events: AgentEventService,
    private val metrics: BackendMetrics? = null,
    private val now: () -> Instant = Instant::now,
    private val clientRest: ClientRestTransport? = null,
    private val clientImages: ClientImages? = null,
) {
    fun hasRoute(chat: Chat): Boolean = if (chat.clientIntegrationId != null) {
        clientRest?.hasToolEndpoint(chat) == true
    } else {
        events.hasLiveSubscriber(chat.userId, chat.id)
    }

    suspend fun available(channel: ClientToolChannel, name: String): Boolean = if (channel.chat.clientIntegrationId != null) {
        clientRest?.hasTool(channel, name) == true
    } else {
        events.hasLiveSubscriber(channel.chat.userId, channel.chat.id)
    }

    suspend fun withAtlasTools(channels: List<ClientToolChannel>): List<ClientToolChannel> =
        channels.map { clientRest?.withAtlasTools(it) ?: it }

    suspend fun call(
        chat: Chat,
        name: String,
        arguments: Map<String, Any?>,
        timeout: Duration,
        sourceExecution: UUID? = null,
        threadId: UUID = UUID.randomUUID(),
        deviceId: String? = null,
    ): ClientToolOutcome {
        val context = ToolCallContext(chat.userId, chat.id.toString(), threadId.toString(), UUID.randomUUID().toString())
        val deadline = now().plus(timeout)
        if (chat.clientIntegrationId != null) {
            val transport = clientRest ?: return ClientToolOutcome("failed", null,
                ClientError("client_tool_unavailable", "No REST client tool endpoint is available."))
            val outcome = sourceExecution?.let { metrics?.executions?.beginClientWait(it) }.use {
                if (name == REST_TOOL_DISCOVERY_NAME) return transport.discoverTools(chat, timeout)
                transport.callTool(chat, threadId, context.toolCallId, deadline, name, arguments)
            }
            return normalizeClientToolImages(clientImages, chat.userId, context.toolCallId, outcome)
        }
        return registry.withChannelTool(context, deadline) { pending ->
            val published = events.publishClientToolCall(chat.userId, chat.id, threadId, PublicToolCallStartedPayload(
                toolCallId = context.toolCallId,
                name = name,
                deviceId = deviceId,
                arguments = restJsonMapper.valueToTree(arguments),
                deadlineAt = deadline.toString(),
            ))
            if (!published) return@withChannelTool ClientToolOutcome("failed", null,
                ClientError("client_tool_busy", "Device command queues are full or disconnected."))
            sourceExecution?.let { metrics?.executions?.beginClientWait(it) }.use {
                pending.awaitResult(now())
            }
        }
    }
}
