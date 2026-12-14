package ru.souz.backend.client

import java.util.UUID
import ru.souz.agent.skills.isHostSkillId
import ru.souz.backend.chat.repository.ChatRepository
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

internal class UserClientTool(val definition: ClientToolDefinition) {
    val channels = mutableListOf<ClientToolChannel>()
}

internal suspend fun ChatRepository.userClientTools(
    userId: String,
    excludedNames: Set<String> = emptySet(),
    toolName: String? = null,
    channelIds: List<UUID>? = null,
): Map<String, UserClientTool> {
    val selected = sortedMapOf<String, UserClientTool>()
    val unavailable = excludedNames.toMutableSet()
    forEachClientToolCatalogue(userId, toolName, channelIds) { tools, channels ->
        for (definition in tools.filter { it.name != CLIENT_TOOL_DISCOVERY_NAME } + discoveryTool) {
            val name = definition.name
            if (name in unavailable || isHostSkillId(name)) continue
            val tool = selected.getOrPut(name) { UserClientTool(definition) }
            if (tool.definition == definition) {
                tool.channels.addAll(channels)
            } else {
                // A conflicting definition invalidates the name even for explicit routing.
                selected.remove(name)
                unavailable.add(name)
            }
        }
    }
    selected.values.forEach { it.channels.sortBy { channel -> channel.id.toString() } }
    return selected
}
