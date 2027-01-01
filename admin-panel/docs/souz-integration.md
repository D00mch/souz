# Souz integration

## Chat and inspector

The browser sends panel HTTP requests. The panel server creates chats over HTTP and uses the Souz WebSocket for submission, cancellation and client tool results. The submit acknowledgment returns a thread ID. The panel exposes that ID as `execution.id` to the browser. The chat ID stays the same across turns. Use the thread ID to correlate one turn's events and usage. [Public WebSocket contract](../../backend/docs/public-client-websocket.md)

The inspector combines durable events and execution usage from Souz with transient events received by the panel's WebSocket client. A server tool can be absent from the client trace. When debugging a missing client tool event, check the chat's declared tools, the WebSocket frames for that thread, and the separate persisted event list.

## Configuration

The panel forwards model changes to the [owner-scoped connection API](../../backend/docs/named-llm-connections.md#personal-connections). It refreshes bootstrap after each change and when opening **Model**. If the saved selection disappears, the panel uses the connection list for [model recovery](../README.md#test-users-and-runs).

The panel owns [Polza search settings](../server/search-settings.ts). For an enabled thread, it handles `web.search` using the chat owner's search credentials and the query supplied by the agent. Only source excerpts or a safe error go back through the socket.

MCP entries are saved in the selected Souz user's settings. The panel supports operator-managed Bearer profiles and preserves existing OAuth bindings when replacing the server map. Start OAuth sign-in through the [backend API](../../backend/docs/mcp.md#delegated-oauth). Souz runs the connection check and evaluates the allowlist.
