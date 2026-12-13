package ru.souz.mcp

/** Host-authorized configuration scoped to one server in an execution. */
class McpConnection(
    internal val bearerToken: String? = null,
    internal val toolPolicy: McpToolPolicy? = null,
)

class McpConnectionRejected(override val message: String) : IllegalArgumentException(message)

interface McpToolPolicy {
    fun visibleTool(tool: McpToolDefinition): McpToolDefinition?
    fun callArguments(arguments: Map<String, Any?>): Map<String, Any?>
}
