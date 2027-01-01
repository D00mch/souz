package ru.souz.mcp

import ru.souz.http.NetworkPolicy

/** Host-authorized configuration scoped to one server in an execution. */
class McpConnection(
    internal val bearerToken: String? = null,
    internal val toolPolicy: McpToolPolicy? = null,
    internal val oauth: McpOAuth? = null,
) {
    init {
        require(bearerToken == null || oauth == null) { "MCP authorization modes are mutually exclusive." }
    }
}

/** The host binds the resolver to one owner and server. A missing grant must never fall back to anonymous access. */
class McpOAuth(endpoint: String, internal val token: suspend (allowRefresh: Boolean) -> String?) {
    internal val endpoint = NetworkPolicy.normalizedEndpoint(endpoint)
}

class McpConnectionRejected(override val message: String) : IllegalArgumentException(message)

interface McpToolPolicy {
    fun visibleTool(tool: McpToolDefinition): McpToolDefinition?
    fun callArguments(arguments: Map<String, Any?>): Map<String, Any?>
}
