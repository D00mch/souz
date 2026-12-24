# Public client REST

## Invariant

A REST client authenticates with its integration credential in `X-Souz-Proxy-Auth` and passes the trusted user UUID in `X-User-Id`. Chat creation binds the chat to the authenticated integration. Turns, history, cancellations, results and thread lists check both the integration and the user. Background work resolves the integration from the chat when sending a webhook or calling a tool.

The REST and [WebSocket](public-client-websocket.md) clients use the same conversation and execution services.

## Configure a client

`SOUZ_REST_CLIENTS` is a JSON object keyed by stable integration IDs. Use a distinct `proxyToken` for each integration. Keep integration tokens separate from `SOUZ_BACKEND_PROXY_TOKEN`. Keep the ID stable when changing credentials or addresses. Clients that only read results need just a `proxyToken`. Each webhook URL is configured here and must be reachable from every instance.

```json
{
  "gateway": {
    "proxyToken": "<inbound service secret>",
    "webhookUrl": "https://client.example/v1/events",
    "atlasProject": "orion",
    "userChannel": "B2C"
  },
  "admin": { "proxyToken": "<separate inbound service secret>" }
}
```

Set `SOUZ_REST_ADVERTISE_URL` to the internal HTTP(S) origin of each instance, for example `http://backend-a:8080`. Use the same integration configuration on every instance. Reserve `X-Souz-Forwarded` for internal requests between instances. Clients must omit it, and the public ingress should strip it to keep the one-hop limit effective. Set the trusted headers through **Authorize** in Swagger. The service sends no outbound credential to the webhook. Restrict its ingress to trusted callers.

## Submit and deliver a turn

The client chooses a stable UUID for `chatId`. Either write below can create a missing chat. A chat belongs to one user and integration and can receive input from different devices. A write targeting a specific thread requires an existing chat.

| Operation | Request | Successful response |
| --- | --- | --- |
| `POST /v1/chats/{chatId}/turns` | JSON object and `Idempotency-Key` | `202 Accepted` with `{"threadId":"…"}` |
| `POST /v1/chats/{chatId}/history` | JSON array and `Idempotency-Key` | `204 No Content` |
| `GET /v1/scheduled-tasks` | Optional `scope`, `limit` and `cursor` | `200 OK` with a page of schedules |
| `POST /v1/events` on the client | Progress or final result | `204 No Content` |

Use a fresh UUID in `Idempotency-Key` for each new turn across chats. Each history batch has its own UUID. After a lost HTTP response the client can resend the same key and payload. The saved receipt is returned without appending history or running the agent again. A changed payload for the same key returns `409 idempotency_conflict`.

### Example turn

```http
POST /v1/chats/11111111-1111-4111-8111-111111111111/turns
Content-Type: application/json
X-Souz-Proxy-Auth: <integration credential>
X-User-Id: 55555555-5555-4555-8555-555555555555
Idempotency-Key: 22222222-2222-4222-8222-222222222222

{
  "deviceId": "living-room",
  "deviceType": "SBERBOOM_AURA",
  "text": "And after that?",
  "source": "voice",
  "history": [
    {"role": "user", "text": "Which day comes after Monday?"},
    {"role": "assistant", "text": "Tuesday."}
  ]
}
```

`deviceId` is a non-blank string up to 128 characters. `deviceType` is a required product identifier. Neither may contain control characters. `source` is `text` (default) or `voice`. Optional metadata includes `capabilities`, `locale` and `timeZone`.

Without `threadId`, the turn continues the input-accepting thread or starts a new one when none is active. Supplying a closed `threadId` returns `409 thread_closed`. An instance that receives input or cancellation for a remote active thread forwards the command once to the owner recorded in the execution lease. An unreachable owner may yield `503 thread_unavailable`. After lease expiry, recovery persists `thread.failed` and the final webhook carries `thread_failed`.

### History

History is optional. Inline history, the current user message, receipt and delivery binding commit together. The separate history operation appends the same array in order, preserves existing records and starts no execution. Each entry has a string `role` (`user` or `assistant`) and either `text` or, for an assistant tool exchange, `toolCall` containing `name`, `arguments` and `result`.

### Webhook delivery

```json
{"chatId":"11111111-1111-4111-8111-111111111111","isFinal":false,"order":1,"text":"Checking."}
```

```http
POST /v1/events
Content-Type: application/json
Idempotency-Key: 88888888-8888-4888-8888-888888888888

{"chatId":"11111111-1111-4111-8111-111111111111","isFinal":true,"text":"Wednesday."}
```

Progress is best effort. `order` starts at one per turn. A final contains text, attachments or an error such as `thread_cancelled` or `thread_failed`. The server assigns a separate UUID to each final and retains it across retries. The client can suppress repeats using that key. The server retries until HTTP 2xx with capped exponential backoff.

Admission and the delivery worker lock the same chat. A new accepted turn supersedes a final the worker has yet to claim. The first claim commits the decision to send. Once claimed, an earlier result must be acknowledged before another final for that chat can be sent. Only submissions admitted with a webhook configured schedule delivery.

## Additional operations

- `POST /v1/chats` remains available for explicit creation. With `Idempotency-Key`, an optional body configures the chat. The first request returns `201` and an identical retry returns `200` with the same `chatId`. The pre-existing request format without this header remains available.
- `GET /v1/chats/{chatId}/result` reads the latest accepted turn's saved result for diagnostics. A pending turn or an empty chat gives `204`, a finished turn gives `200`, and an unknown chat gives `404`. Reading the result leaves webhook delivery unchanged.
- `GET /v1/chats/{chatId}/threads/{threadId}?clientType=backend` reads thread state. `POST /v1/chats/{chatId}/threads/{threadId}/cancel` accepts an empty body and returns `204`.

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

For an integration with `atlasProject`, set `SOUZ_ATLAS_HUB_URL`, `SOUZ_ATLAS_HUB_TOKEN` and optionally `SOUZ_ATLAS_HUB_ENVIRONMENT` (default `ift`). Set `userChannel` to the channel expected by the skill service. The default is `B2C`.

The backend reads `GET /v1/environments/{environment}/apps/{project}` with the Atlas Bearer token. Signatures come from `record.content.{project}.functions`. The function's `app_version_id` selects a backend in `record.content.applications[].appVersions[]`. The skill route selects that backend's HTTP adapter.

The catalogue is cached per project for 30 seconds. A transient refresh failure retains the previous snapshot and allows another refresh after two seconds. Each invocation checks `?access_only=true` and the pinned revocation floor before sending `MESSAGE_TO_SKILL` to the configured endpoint. The adapter verifies the identifiers in `DATA_FOR_GIGACHAT` and reads `payload.function_result.content`. Only Atlas requests carry the Atlas token.

The backend accepts up to 4 MiB per catalogue or skill response and 64 KiB per access check. It stops reading oversized responses before parsing JSON and skips HTTP error bodies. An oversized catalogue counts as a transient refresh failure. A failed access check prevents dispatch.

The direct adapter supports `orion_http` routes with a configured HTTP endpoint and no additional credential. Local handlers and gateway-specific routes require their own executors. The REST client exposes no tool proxy. WebSocket discovery and separately configured MCP servers keep their existing paths.
