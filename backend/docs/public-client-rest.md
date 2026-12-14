# Public client REST

## Invariant

A REST client authenticates with its integration credential in `X-Souz-Proxy-Auth` and passes the trusted user UUID in `X-User-Id`. Chat creation binds the chat to the authenticated integration. Turns, history, cancellations, results and thread lists check both the integration and the user. Background work resolves the integration from the chat when sending a webhook or calling a tool.

The REST and [WebSocket](public-client-websocket.md) clients use the same conversation and execution services.

## Configure a client

`SOUZ_REST_CLIENTS` is a JSON object keyed by stable integration IDs. Use a distinct `proxyToken` for each integration. Keep integration tokens separate from `SOUZ_BACKEND_PROXY_TOKEN`. Keep the ID the same when rotating credentials or changing addresses. Set `outboundToken` as the Bearer credential for configured webhook and tool endpoints. The endpoints are full URLs managed by the server operator. A client with only a `proxyToken` can create chats, run the agent and fetch saved results.

```json
{
  "device-gateway": {
    "proxyToken": "<inbound service secret>",
    "webhookUrl": "https://client.example/v1/events",
    "atlasProject": "device-functions",
    "toolCallUrl": "https://client.example/v1/tool/call",
    "atlasExcludedTools": ["delegate_to_agent"],
    "outboundToken": "<outbound service secret>"
  },
  "admin": { "proxyToken": "<separate inbound service secret>" }
}
```

In a multi-instance deployment, use the same client configuration on every instance and set `SOUZ_REST_ADVERTISE_URL` to each instance's own internal HTTP(S) origin, such as `http://souz-a:8080`. Any instance can receive a turn or cancellation. If a running thread belongs to another instance, Souz forwards the command once to the owner recorded in the thread lease. A temporarily unavailable owner or a thread awaiting an option can return `503 thread_unavailable`. Retry the same turn ID and body once the condition clears. Chat creation, history appends, and result reads work on any instance.

## Submit and deliver a turn

1. Send `POST /v1/chats` with a fresh UUID in `Idempotency-Key`. The optional body configures the initial tool catalogue and assistant parameters. A new chat returns `201` with `{"chatId":"…"}`. An identical retry returns the saved chat as `200`.
2. Send `POST /v1/chats/{chatId}/turns` with a client-assigned UUID in `turnId` and the current `deviceId`. Use a fresh `turnId` for each new turn across all chats and integrations. The same user can submit turns from different devices in one chat. The server commits ordered history, the message, the receipt and the delivery job in one transaction. An identical retry returns `202` with the same `threadId`. Changed input or a different chat with the same ID returns `409 idempotency_conflict`. A follow-up may provide an active `threadId` and take over the pending final destination. The superseded turn reads as `turn_superseded`.
3. If a webhook is configured when the turn is admitted, the server sends the saved final there. The delivery job stays pending until the client acknowledges it with a successful HTTP response. Retries use capped exponential backoff.

Admin and diagnostic tools can read the saved text, attachments or error at `GET /v1/chats/{chatId}/turns/{turnId}/result`. A pending result returns `204` and an unknown turn returns `404`. Result reads and final webhooks use the committed execution outcome and saved assistant message. A completed execution becomes readable as soon as its answer commits, independently of event publication.

Enabling a webhook schedules new turns. Results for turns admitted without a webhook remain available through the result endpoint.

### Example turn

Configure the two trusted headers in Swagger **Authorize**. Create a chat with `POST /v1/chats`, a new UUID in `Idempotency-Key` and `{}` as the body. Reuse the returned `chatId` for later turns. Submit this body to `POST /v1/chats/{chatId}/turns` with `Content-Type: application/json`.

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

Use the `threadId` from the `202` response with `GET /v1/chats/{chatId}/threads/{threadId}?clientType=backend` to check status. A new request needs a new `turnId`. For an identical retry reuse the original ID and body.

The final webhook body is `{"turnId":"22222222-2222-4222-8222-222222222222","isFinal":true,"text":"Wednesday."}`. Live progress uses `isFinal: false` and an `order` number starting at 1 for each `turnId`, including follow-ups in the same thread. Progress deliveries are best effort and missing deliveries can leave gaps. Clients acknowledge accepted events with `204` and deduplicate the final by `turnId`. The client does not need to poll for results. REST retries use the original HTTP operation. Chat event replay belongs to the WebSocket contract.

`POST /v1/chats/{chatId}/history` appends an ordered batch with its own `Idempotency-Key`. `POST /v1/chats/{chatId}/threads/{threadId}/cancel` returns `204` with an empty body. Runtime recovery keeps the existing expired-lease failure behavior.

## List threads

`GET /v1/threads?scope=all&limit=25` lists the authenticated user's chat threads for this integration, newest first. Use `scope=active` for live queued, running, waiting or cancelling threads. Each item has the same fields as the per-thread status response, including `chatId`, `threadId`, `status`, and `startedAt`. Send `nextCursor` as the `cursor` query parameter to read the next page. Scheduled tasks and threads owned by another integration are excluded.

## List scheduled tasks

`GET /v1/scheduled-tasks?scope=all&limit=25` lists the authenticated user's one-off and recurring schedules across channels. The scheduler owns tasks by user, independently of chats and integrations. Only trusted integrations should be allowed to represent a user. The response omits prompts, internal payloads and failure details.

Use `scope=active` for `pending` and `running`. The default `all` includes `succeeded`, `failed` and `cancelled`. Success records dispatch and does not guarantee delivery. A recurring schedule can return to `pending` after a run. `scheduledAt` identifies the current or last scheduled occurrence. `lastRunAt` records the latest finished dispatch. Timestamps use UTC.

```json
{
  "items": [{
    "taskId": "33333333-3333-4333-8333-333333333333",
    "title": "Weekly forecast",
    "status": "pending",
    "scheduledAt": "2027-01-04T06:00:00Z",
    "cron": "0 9 * * 1",
    "timeZone": "Europe/Moscow",
    "lastRunAt": null
  }],
  "nextCursor": null
}
```

Both lists accept a positive `limit` (default 25, capped at 100). Follow `nextCursor` on the same endpoint with the same scope until there is no next page.

## Request limits

- REST request bodies can be at most 1 MiB.
- A new turn requires non-blank text, at least one attachment, or both. Turn text can be at most 32,000 characters, counted as UTF-16 code units.
- Inline history can contain up to 64 entries. A separate history append requires 1 to 64 entries.
- A turn can reference up to 10 distinct attachments with a combined size of at most 100,000,000 bytes. Attachment storage must be configured.

## Client tools

### Atlas Hub and direct tool calls

Set `SOUZ_ATLAS_HUB_URL`, `SOUZ_ATLAS_HUB_ENVIRONMENT` (defaults to `ift`) and `SOUZ_ATLAS_HUB_TOKEN` to configure the shared registry. For each participating integration, set `atlasProject` and `toolCallUrl`. The project is selected from server configuration. The client cannot change it in a request.

Souz reads `GET /v1/environments/{environment}/apps/{atlasProject}` with the Atlas credential. It uses the signatures in `record.content.{atlasProject}.functions` and caches valid snapshots for 30 seconds. Set `atlasExcludedTools` to exclude project functions that should not be exposed to the agent, such as a function that delegates back to the agent. Tools outside the registry can still be declared at chat creation. The client checks tool availability and device permissions when it executes the call.

Souz sends `{"name":"get_device_state","arguments":{}}` as a JSON POST to `toolCallUrl`. Use `X-Turn-Id` for an active turn or `X-Chat-Id` outside a turn, together with `X-Tool-Call-Id` and `X-Tool-Deadline-At`. A tool outcome returns HTTP `200` with `status` and either a JSON object `result` on success or an optional `error` object on failure. For example, `{"status":"succeeded","result":{"online":true}}`. The call ID stays the same on an internal forward to the device session owner.

### MCP integrations

An integration that supplies tools over MCP can configure `mcpUrl` instead of `atlasProject` and `toolCallUrl`.

The server calls the configured MCP endpoint using Streamable HTTP. `X-Turn-Id` selects an active turn. `X-Chat-Id` targets a chat outside an active turn. Use exactly one route and send `X-Tool-Call-Id` and `X-Tool-Deadline-At` for `tools/call`. A retry uses the same call ID and deadline. JSON-RPC IDs correlate individual MCP exchanges.

A `tools/call` response carries the outcome in `structuredContent`. Set `status` to `succeeded`, `failed`, `timed_out`, or `cancelled`. A successful call includes a JSON object in `result`. An error can include an `error` object with `code` and `message`. For example, a successful tool can return `"structuredContent": {"status":"succeeded","result":{"online":true}}`.

The agent can discover a REST client's capabilities through the `client.tools.list` skill. The server sends MCP `tools/list` and stores the returned catalogue for the chat. A client can also declare its initial tools when creating the chat.

The installed Swagger UI at `/docs` lists the REST operations alongside the public API.
