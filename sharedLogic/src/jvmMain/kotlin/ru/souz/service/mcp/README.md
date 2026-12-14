# MCP integration

We should probably rewrite this with [kotlin-sdk](https://github.com/modelcontextprotocol/kotlin-sdk).

 ---

Souz can load external tools from MCP servers over:
- `stdio`
- `http` (streamable HTTP / JSON-RPC)

Configuration sources:
- `MCP_SERVERS_JSON` - JSON string with server definitions.
- `MCP_SERVERS_FILE` - path to a JSON file with server definitions.

Supported JSON format:
```json
{
  "mcpServers": {
    "filesystem": {
      "command": "npx",
      "args": ["-y", "@modelcontextprotocol/server-filesystem", "/path/to/work"],
      "env": {},
      "cwd": "/path/to/work",
      "timeoutMillis": 30000
    },
    "notion": {
      "transport": "http",
      "url": "https://mcp.notion.com/mcp",
      "timeoutMillis": 30000
    }
  }
}
```

On Windows, desktop stdio resolves executable paths and `.cmd` / `.bat` wrappers on the configured PATH. Native executables receive the original argument list. Batch wrappers use the Windows command interpreter. Use a native executable if an argument contains a double quote or newline. Refreshing the server list or closing Souz stops the Windows process tree.

Desktop stdio discards a failed session without replaying the tool call. A lost response can mean the server already performed the action. The next explicit call starts a new session.

For HTTP servers protected by OAuth (including Notion MCP), souz:
- discovers OAuth endpoints automatically (Protected Resource Metadata -> Authorization Server Metadata),
- opens browser login automatically,
- stores/refreshes OAuth tokens for next runs.

Loaded MCP tools are provided unconditionally by the graph runtime (not category-classified).

## Usage example

An example on how to setup the mcpNode betwen nodes A and B.

```kotlin
val nodesMCP: NodesMCP by di.instance()

val nodeA = someOtherNodeA()
val nodeB = someOtherNodeB()
val nodeAddMcpTools: Node<String, String> = nodesMCP.nodeProvideMcpTools("mcp-tools")

nodeA.edgeTo(nodeAddMcpTools)
nodeAddMcpTools.edgeTo(nodeB)
```
