package ru.souz.backend.client

import java.util.UUID
import ru.souz.agent.skills.isHostSkillId
import ru.souz.backend.chat.model.Chat
import ru.souz.backend.chat.repository.ChatRepository
import ru.souz.backend.events.service.AgentEventService
import ru.souz.llms.LLMRequest

private val discoveryTool = ClientToolDefinition(
    WS_TOOL_DISCOVERY_NAME,
    "Discover the tools supplied by this WebSocket channel and their input schemas.",
    LLMRequest.Parameters(type = "object", additionalProperties = false),
)
private val restDiscoveryTool = discoveryTool.copy(
    name = REST_TOOL_DISCOVERY_NAME,
    description = "Discover the tools supplied by this client's MCP endpoint and their input schemas.",
)

/** A channel supplies capabilities; it does not limit the capabilities of its conversation. */
data class ClientToolChannel(
    val id: UUID,
    val label: String,
    /** A successful catalogue for this channel is known, including an empty one. */
    val discoveryComplete: Boolean,
    val discoverable: Boolean = true,
    val restChat: Chat? = null,
)

data class ClientToolCatalogue(val channel: ClientToolChannel, val tools: List<ClientToolDefinition>)

internal class UserClientTool(val definition: ClientToolDefinition, val channels: Map<UUID, ClientToolChannel>)

internal suspend fun ChatRepository.userClientTools(
    userId: String,
    events: AgentEventService,
    liveTools: LiveClientToolDispatcher,
    source: UUID?,
    excludedNames: Set<String> = emptySet(),
): Map<String, UserClientTool> {
    val rest = liveTools.restChat(this, userId, source)
    val ids = events.liveChatIds(userId) + listOfNotNull(rest?.id)
    return clientToolCatalogues(userId, ids.distinct()).sortedBy { it.channel.id.toString() }
        .map {
            if (rest == null || rest.id != it.channel.id) it
            else liveTools.enrich(it.copy(channel = it.channel.copy(restChat = rest)))
        }
        .flatMap { (channel, tools) ->
            val discovery = when {
                !channel.discoverable -> emptyList()
                channel.restChat != null -> listOf(restDiscoveryTool)
                else -> listOf(discoveryTool)
            }
            (tools.filterNot { it.name in clientToolDiscoveryNames } + discovery)
                .filter { it.name !in excludedNames && !isHostSkillId(it.name) }
                .map { it to channel }
        }.groupBy { it.first.name }
        .mapNotNull { (name, providers) ->
            val definition = providers.first().first
            // A conflict hides the name even for explicit routing.
            if (providers.any { it.first != definition }) null
            else name to UserClientTool(definition, providers.associate { (_, channel) -> channel.id to channel })
        }.toMap(sortedMapOf())
}
