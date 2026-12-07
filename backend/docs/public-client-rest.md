# Public client REST

## Invariant

A REST client authenticates with its integration credential in `X-Souz-Proxy-Auth` and passes the trusted user UUID in `X-User-Id`. Chat creation binds the chat to the authenticated integration. Every turn, history append, cancellation, and result lookup checks both the integration and the user. Background work resolves the integration from the chat when sending a webhook or calling MCP.

The REST and [WebSocket](public-client-websocket.md) clients use the same conversation and execution services.

## Configure a client

`SOUZ_REST_CLIENTS` is a JSON object keyed by stable integration IDs. Use a distinct `proxyToken` for each integration. Keep integration tokens separate from `SOUZ_BACKEND_PROXY_TOKEN`. Keep the ID the same when rotating credentials or changing addresses. Both `webhookUrl` and `mcpUrl` are optional. If either is configured, set `outboundToken` as the Bearer credential. The endpoints are full URLs managed by the server operator. For direct use from Swagger or an admin UI, a client with only a `proxyToken` can read its results by polling.

```json
{
  "device-gateway": {
    "proxyToken": "<inbound service secret>",
    "webhookUrl": "https://client.example/v1/events",
    "mcpUrl": "https://client.example/v1/mcp",
    "outboundToken": "<outbound service secret>"
  },
  "admin": { "proxyToken": "<separate inbound service secret>" }
}
```

In a multi-instance deployment, use the same client configuration on every instance. The external router sends turns and cancellations for an active chat to the instance running its thread. Chat creation, history appends, and result reads can use any instance. A live command received without an available local runtime returns `503 thread_unavailable` and can be retried on the correct instance.

## Submit and deliver a turn

| Operation | Request and response |
| --- | --- |
| Create a chat | `POST /v1/chats` with a UUID in `Idempotency-Key`. The optional body sets the initial tools and assistant parameters. Returns `201 {"chatId":"…"}` or `200` for an identical retry. |
| Submit or continue | `POST /v1/chats/{chatId}/turns` with the body below. Returns `202 {"threadId":"…"}`. An optional active `threadId` selects the thread. |
| Append context | `POST /v1/chats/{chatId}/history` with an ordered JSON array and its own UUID in `Idempotency-Key`. Returns `204` without starting an execution. |
| Check status | `GET /v1/chats/{chatId}/threads/{threadId}?clientType=backend` with the same identity headers. |
| Cancel | `POST /v1/chats/{chatId}/threads/{threadId}/cancel` with an empty body. Returns `204`. |
| Read a final | `GET /v1/chats/{chatId}/turns/{turnId}/result` returns `204` while pending, `200` with text, attachments or an error when settled, and `404` for an unknown turn. |

Generate a fresh `turnId` across chats and integrations for each turn. The server commits ordered history, the message, the receipt and the final delivery record in one transaction. An identical retry receives the original `threadId`. Changed input or a different chat with the same ID returns `409 idempotency_conflict`. A follow-up in an active thread becomes the destination for its final. The earlier turn reads as `turn_superseded`. Each turn can use a different device.

After `503 thread_unavailable`, retry the same turn with its original ID. For both inline and appended history, reordering fields in a JSON object preserves request identity. Changing the order of history entries changes the input.

Polling and webhook delivery read the same committed execution outcome and assistant message. A completed answer is readable before event publication. Souz schedules a final webhook only if the integration has one configured when the turn is accepted. Webhook timeouts, connection failures and HTTP 408, 429 or 5xx trigger retries. The retry interval starts at 5 seconds and doubles up to 80 seconds.

### Example turn

```json
{
  "turnId": "22222222-2222-4222-8222-222222222222",
  "deviceId": "living-room",
  "text": "And after that?",
  "source": "voice",
  "history": [
    { "role": "user", "text": "Which day comes after Monday?" },
    { "role": "assistant", "text": "Tuesday." }
  ]
}
```

The final webhook body is `{"turnId":"22222222-2222-4222-8222-222222222222","isFinal":true,"text":"Wednesday."}`. Live progress uses `isFinal: false` and an `order` number starting at 1 for each `turnId`, including follow-ups in the same thread. Progress deliveries are best effort and missing deliveries can leave gaps. Clients acknowledge accepted events with `204` and deduplicate the final by `turnId`.

If the runtime owner dies, lease recovery makes `thread_failed` available through polling and the configured webhook.

## Request limits

- REST request bodies can be at most 1 MiB.
- A new turn requires non-blank text, at least one attachment, or both. Turn text can be at most 32,000 characters, counted as UTF-16 code units.
- Inline history can contain up to 64 entries. A separate history append requires 1 to 64 entries.
- A turn can reference up to 10 distinct attachments with a combined size of at most 100,000,000 bytes. Attachment storage must be configured.

## Client tools

The server calls the configured MCP endpoint using Streamable HTTP. `X-Turn-Id` selects an active turn. `X-Chat-Id` targets a chat outside an active turn. Use exactly one route and send `X-Tool-Call-Id` and `X-Tool-Deadline-At` for `tools/call`. Clients deduplicate a repeated delivery by its call ID. Souz issues a single MCP invocation per tool call. JSON-RPC IDs correlate individual MCP exchanges.

A `tools/call` response carries the outcome in `structuredContent`. Set `status` to `succeeded`, `failed`, `timed_out`, or `cancelled`. A successful call includes a JSON object in `result`. An error can include an `error` object with `code` and `message`. For example, a successful tool can return `"structuredContent": {"status":"succeeded","result":{"online":true}}`.

The agent can discover a REST client's capabilities through the `client.tools.list` skill. The server sends MCP `tools/list` and stores the returned catalogue for the chat. A client can also declare its initial tools when creating the chat.

The installed Swagger UI at `/docs` lists the REST operations alongside the public API.
