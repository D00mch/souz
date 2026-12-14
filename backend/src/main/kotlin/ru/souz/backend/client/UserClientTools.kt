package ru.souz.backend.client

import ru.souz.backend.chat.model.Chat
import ru.souz.agent.skills.isHostSkillId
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
    val chat: Chat,
    val tools: List<ClientToolDefinition>,
    /** A successful catalogue for this channel is known, including an empty one. */
    val discoveryComplete: Boolean,
    val discoverable: Boolean = true,
)

internal data class UserClientTool(
    val definition: ClientToolDefinition,
    val channels: List<ClientToolChannel>,
)

internal fun List<ClientToolChannel>.userClientTools(excludedNames: Set<String>): List<UserClientTool> =
    flatMap { channel ->
        val discovery = if (!channel.discoverable) emptyList() else
            listOf(if (channel.chat.clientIntegrationId == null) discoveryTool else restDiscoveryTool)
        (channel.tools.filter { it.name !in clientToolDiscoveryNames } + discovery)
            .filter { it.name !in excludedNames && !isHostSkillId(it.name) }
            .map { it to channel }
    }.groupBy { it.first.name }.toSortedMap().values.mapNotNull { providers ->
        // TODO: support different definitions of one tool on different channels. Until then,
        // no provider (including an explicitly selected one) may bypass a conflicting name.
        if (providers.map { it.first }.distinct().size != 1) null
        else UserClientTool(providers.first().first, providers.map { it.second }.sortedBy { it.chat.id.toString() })
    }
