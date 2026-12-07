# Public client REST

Clients submit commands to the stable Souz service address. Progress, final events and tools use destinations configured for the client's integration. Each service looks up and fences its own runtime owner.

## Configuration

- Set `SOUZ_REST_CLIENTS` to a JSON object keyed by stable integration ID. Each entry has a unique inbound `proxyToken` and optional `webhookUrl`, `mcpUrl`, and `deliveryMcpUrl`. When any destination is set, provide `outboundToken` for the bearer authentication on callbacks and MCP. Omit the webhook URL for clients that poll the stored result.
- The legacy integration uses the global proxy token, `SOUZ_ORION_SERVICE_URL`, and `SOUZ_ORION_SERVICE_TOKEN`. Existing chat bindings and callback URLs keep working with that configuration.
- Set `SOUZ_REST_ADVERTISE_URL` to each Souz pod's reachable internal HTTP origin. The owner ID combines that origin and a process instance ID. Keep internal addresses inaccessible to untrusted clients.
- `SOUZ_ORION_TOOL_MCP_URL` and `SOUZ_ORION_DELIVERY_MCP_URL` optionally select static Streamable HTTP providers. Both default to Orion's `/v1/souz/mcp`. Credentials and routing headers are supplied by the backend. Providers are configured by the operator.
- Keep `SOUZ_FEATURE_WS_EVENTS=true` to allow Client–Souz WS replay and durable chat event reads during migration.

For a rolling upgrade, deploy Orion before Souz. Updated Orion accepts both progress event ID formats. Keep `SOUZ_REST_CLIENTS` disabled and use the original device for each legacy chat until all Souz replicas are updated. The shared database retains the legacy chat binding while both versions run.

Enabling a webhook schedules new threads. Results for threads admitted without a callback remain available through the result endpoint.

## Commands

Use `X-Souz-Proxy-Auth` and `X-User-Id` for integrated client operations. The proxy token identifies the integration and the user header identifies the chat owner. A token must also match the chat's integration when retrying a REST command over WebSocket. A named integration can create a chat with the existing request body and no device parameter. The legacy integration uses `parameters.orionDeviceId` at chat creation to select the integration. A turn's `payload.device` determines where to send its callbacks and tool calls, so the chat can accept turns from multiple devices.

| Operation | Request and result |
| --- | --- |
| `POST /v1/chats` | Chat creation keyed by integration, owner and request ID. |
| `POST /v1/chats/{chatId}/turns` | Accept a turn with ordered history and optional continuation `threadId`. Returns the saved receipt with HTTP 202. An optional `waitSeconds` (0 to 30) returns the final envelope with HTTP 200 when a newly accepted turn finishes within the wait. |
| `POST /v1/chats/{chatId}/history` | Append a history item independently of the agent. Returns HTTP 202. |
| `POST /v1/chats/{chatId}/threads/{threadId}/cancel` | Commit cancellation on the current thread owner. Returns HTTP 202. |
| `GET /v1/chats/{chatId}/threads/{threadId}?clientType=backend` | Read durable thread status from any pod. |
| `GET /v1/chats/{chatId}/threads/{threadId}/result` | Fetch the terminal envelope used for delivery. HTTP 204 while no terminal is available. |
| `GET /v1/chats/{chatId}/events?afterSeq=0` | Page durable chat events. Live progress has no replay cursor. |

Open `/docs` for request examples and `/docs/openapi.json` for the live OpenAPI document. Paste the created chat ID into the turn operation. To continue a running thread, reuse its ID in `threadId` and choose a new `requestId`. Use the same ID and body when retrying a temporarily unavailable command. With a trusted backend WS connection, the equivalent retry includes `kind: "message.submit"` and the same `chatId`. The original receipt keeps its thread ID and timestamp, with `duplicate: true`. Different payloads under the same ID conflict. Omitted history and an empty array have the same meaning. The order of history entries is significant. Newly accepted text history enters the Hindsight queue when enabled.

New work is admitted on any replica. Active continuations and cancellation are forwarded once to a known owner. The transaction verifies its lease and rechecks the receipt under the chat lock. After the lease expires, recovery durably fails the interrupted thread and releases the chat. Replaying a receipt after owner loss returns the same accepted thread ID. Check status and terminal events for the failure. Recovery also recreates a missing durable terminal replay event from the stored result after an interruption between committing the result and publishing the event.

## Delivery and tools

The final result and its pending delivery are visible together at the terminal commit. A bounded worker retries temporary webhook failures and uses a stable final identity for every attempt. `payload.deliveryMode: "tool"` selects MCP `deliver_answer` and requires a configured MCP delivery endpoint. New threads default to `event`. Continuations inherit the thread's delivery mode when omitted and reject an explicit change. Accepted continuations replace the destination turn and device. Webhook and delivery tool carry the same envelope as the result read. A successful callback confirms the client accepted the result for delivery.

Best-effort `assistant.message` events use the active request. The order starts at 1 for each request and the event ID is `<threadId>:<requestId>:<order>`. Progress can be dropped and the final can overtake queued progress. `deliver_answer` is a transport tool. The agent's ordinary tools are pinned at chat creation and continue to use the established tool schema and application catalogue. The MCP connection negotiates Streamable HTTP and receives authenticated device context in the existing headers, separate from model arguments. A bounded, device-bound `tools/list` call checks provider availability before channel selection. The ordinary tool client consumes MCP content or structured output, including Orion's status/result envelope. It honors the deadline and avoids retrying an uncertain effect.

Standard MCP results preserve both `structuredContent` and `content`, including images. Orion's `kind: "tool.result"` envelope is decoded against the pending chat, thread and tool call IDs.

The [REST conversation example](../../docs/public-souz-contract/examples/rest.md) shows the commands and final envelope.
