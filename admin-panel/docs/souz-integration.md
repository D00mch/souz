# Souz integration

## Chat and inspector

The browser sends panel HTTP requests. The panel server creates chats over HTTP and uses the Souz WebSocket for submission, cancellation and client tool results. The submit acknowledgment returns a thread ID. The panel exposes that ID as `execution.id` to the browser. The chat ID stays the same across turns. Use the thread ID to correlate one turn's events and usage. [Public WebSocket contract](../../backend/docs/public-client-websocket.md)

The inspector combines durable events and execution usage from Souz with transient events received by the panel's WebSocket client. A server tool can be absent from the client trace. When debugging a missing client tool event, check the chat's declared tools, the WebSocket frames for that thread, and the separate persisted event list.

Web search authorization belongs to the connected panel chat and survives completion of its local turn. An opted-in chat can serve searches from other conversations of the same owner. Cross-channel tool calls use a correlation UUID in `threadId`; echo it in the result independently of the panel's local execution ID. An explicit disabled search preference blocks search and omits it from discovery.

Disconnect revokes search across the selected owner's panel channels, including idle chats, and aborts pending search requests. The server keeps this revocation until an explicit Connect; stale polling preferences and delayed submission acknowledgements cannot authorize search. The browser confirms the server update before displaying the saved choice.

## Configuration readiness

The Compose launcher waits up to 60 seconds for a new revision and 90 seconds for the last stable revision. A failed new revision triggers one fallback to the stable revision. The panel Compose override limits backend failure restarts to three.

The browser retries pending configuration checks at 15-second intervals up to 40 times. Opening **Model** or **Skills** requests a fresh check.

MCP entries are saved in the selected Souz user's settings. A protected endpoint requires an authorization profile configured on the backend. The MCP connection check runs from Souz, so both connectivity and the allowlist are evaluated there. [MCP configuration](../../backend/docs/mcp.md)

External model connections are deployment configuration. The panel treats a saved revision as applied when the backend startup script records it after a successful readiness check. When a saved model is missing from the picker, compare the desired and applied revisions, then check the selected user's bootstrap catalog. [Local connections guide](../README.md#test-users-and-runs)
