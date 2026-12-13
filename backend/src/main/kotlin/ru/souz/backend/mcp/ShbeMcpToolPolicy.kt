package ru.souz.backend.mcp

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import ru.souz.mcp.McpToolDefinition
import ru.souz.mcp.McpToolPolicy

internal class ShbeMcpToolPolicy(
    private val accountId: String,
    private val tools: Set<String>,
) : McpToolPolicy {
    override fun visibleTool(tool: McpToolDefinition): McpToolDefinition? {
        if (tool.name !in tools) return null
        val schema = tool.inputSchema.deepCopy<ObjectNode>()
        (schema["properties"] as? ObjectNode)?.remove("_user")
        (schema["required"] as? ArrayNode)?.let { required ->
            schema.putArray("required").addAll(required.filterNot { it.asText() == "_user" })
        }
        return tool.copy(inputSchema = schema)
    }

    override fun callArguments(arguments: Map<String, Any?>): Map<String, Any?> =
        arguments + ("_user" to mapOf("account_id" to accountId))
}
