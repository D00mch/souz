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

internal class UserClientTool(val definition: ClientToolDefinition) {
    val channels = sortedMapOf<UUID, ClientToolChannel>(compareBy { it.toString() })
}

internal suspend fun ChatRepository.userClientTools(
    userId: String,
    events: AgentEventService,
    excludedNames: Set<String> = emptySet(),
    toolName: String? = null,
): Map<String, UserClientTool> {
    val selected = sortedMapOf<String, UserClientTool>()
    val unavailable = excludedNames.toMutableSet()
    for ((channel, tools) in clientToolCatalogues(userId, events.liveChatIds(userId), toolName)) {
        for (definition in tools.filter { it.name != CLIENT_TOOL_DISCOVERY_NAME } + discoveryTool) {
            val name = definition.name
            if (name in unavailable || isHostSkillId(name)) continue
            val tool = selected.getOrPut(name) { UserClientTool(definition) }
            if (tool.definition == definition) {
                tool.channels[channel.id] = channel
            } else {
                // A conflicting definition invalidates the name even for explicit routing.
                selected.remove(name)
                unavailable.add(name)
            }
        }
    }
    return selected
}
