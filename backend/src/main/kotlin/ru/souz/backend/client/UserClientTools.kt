package ru.souz.backend.client

import java.util.UUID
import ru.souz.agent.skills.isHostSkillId
import ru.souz.backend.chat.repository.ChatRepository
import ru.souz.backend.events.service.AgentEventService
import ru.souz.llms.LLMRequest

private val discoveryTool = ClientToolDefinition(
    CLIENT_TOOL_DISCOVERY_NAME,
    "Discover the tools supplied by this WebSocket channel and their input schemas.",
    LLMRequest.Parameters(type = "object", additionalProperties = false),
)

/** A channel supplies capabilities; it does not limit the capabilities of its conversation. */
data class ClientToolChannel(
    val id: UUID,
    val label: String,
    /** A successful catalogue for this channel is known, including an empty one. */
    val discoveryComplete: Boolean,
)

data class ClientToolCatalogue(val channel: ClientToolChannel, val tools: List<ClientToolDefinition>)

internal class UserClientTool(val definition: ClientToolDefinition, val channels: Map<UUID, ClientToolChannel>)

internal suspend fun ChatRepository.userClientTools(
    userId: String,
    events: AgentEventService,
    excludedNames: Set<String> = emptySet(),
): Map<String, UserClientTool> =
    clientToolCatalogues(userId, events.liveChatIds(userId)).sortedBy { it.channel.id.toString() }
        .flatMap { (channel, tools) ->
            (tools.filterNot { it.name == CLIENT_TOOL_DISCOVERY_NAME } + discoveryTool)
                .filter { it.name !in excludedNames && !isHostSkillId(it.name) }
                .map { it to channel }
        }.groupBy { it.first.name }
        .mapNotNull { (name, providers) ->
            val definition = providers.first().first
            // A conflict hides the name even for explicit routing.
            if (providers.any { it.first != definition }) null
            else name to UserClientTool(definition, providers.associate { (_, channel) -> channel.id to channel })
        }.toMap(sortedMapOf())
