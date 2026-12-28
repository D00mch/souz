# Client-Souz Contract

Draft contract for Souz Cloud. Exact fields are in [OpenAPI](openapi.yaml); [happy-path.jsonl](examples/happy-path.jsonl) shows two users' chats, a creation retry, history before and during execution, continued and new threads, client tools, a forwarded message, unsubscribe and resubscribe with replay per chat. Each line is a complete WebSocket frame: Souz sends `ack`, `status` and `event`; the client sends the other kinds. Local setup: [Postman](postman/) / [Bruno](bruno/).

Channels supporting server-driven [`prompt.personality.set`](../../backend/docs/personality-settings.md)
declare it through chat creation or discovery. The command remains hidden from model tools. Style changes
prefer the current eligible connected channel, otherwise another eligible receiver; no receiver means
synchronization is skipped without delaying saving or requesting discovery. Supporting channels also receive the saved snapshot on subscription/reconnection.
Creation accepts an optional string dictionary `parameters`. The first proxy-authenticated chat initializes
`voice`, `appeal`, `style` and `personality` for a new owner. Every chat keeps its own optional
`your_name` activation word verbatim. Snapshots carry `{parameters, revision}` and include only the
receiving chat’s activation word. These live commands use `seq:null` and the normal `tool.result` acknowledgement.

## Connection

Connect to `/v1/ws?clientType=backend`. One WebSocket can serve multiple users' chats; chat-scoped frames carry `chatId`. Each chat's `clientType` must match the connection.

This API requires a trusted environment: the client validates identity upstream and supplies `userId`. Submit device ownership must match the chat.
Credential-free creation accepts a chat activation word and additional string keys, leaving account preferences untouched.
Supplying any of `voice`, `appeal`, `style` or `personality` requires `X-Souz-Proxy-Auth` and `X-User-Id`
on HTTP creation or the WebSocket upgrade, including creation retries. The verified identity must match
the creation `userId`. A socket with these headers can initialize only that owner's preferences.
If either proxy header is present, both must be valid. Missing authentication rejects account parameters
with `untrusted_proxy`; a different authenticated owner returns `user_identity_mismatch`.

A **chat** stores history; a **thread** is a task inside it. A **subscription** delivers a chat's events over the existing socket. It opens no extra connection and does not own the execution.

## Commands

| Kind | Purpose |
| --- | --- |
| `chat.create` | Create or retrieve a chat with `requestId` and `payload:{userId,title?,tools?,parameters?}`. ACK returns `chatId`; `clientType` comes from the socket. |
| `chat.subscribe` | Replay and receive live events using `chatId`, `requestId` and optional `afterSeq`. |
| `chat.unsubscribe` | Close this socket's subscription to `chatId`, with a correlated `requestId` ACK. |
| `message.submit` | Submit user input. Explicit `threadId` continues that thread; omission selects the active thread or creates one. |
| `history.append` | Store context consumed by the next accepted submit, without executing input. |
| `tool.result` | Resolve a call by `chatId`, `threadId` and `toolCallId`. |
| `thread.cancel` | Cancel a thread. |

History, tool results and cancellation neither require nor initiate subscriptions. History preserves roles and completed tool calls; it does not reach a running task until another submit. A thread that cannot accept input rejects submissions; each thread has one terminal event.

Assistant tool history uses `content: {"type":"tool_call","name":"weather","arguments":{},"result":{"temperature_c":25.1}}`. Both `arguments` and `result` are required JSON objects; history content has no `toolCallId` or `target`. Send memory retrieval results through this same shape, preserving the tool name, arguments and result. Do not copy tool results into text history: text is eligible for memory extraction.

With `HINDSIGHT_API_URL` configured and `SOUZ_FEATURE_WS_AUTOMATIC_MEMORY_RECALL=true`, Souz retrieves memory once before the first LLM call of each new thread. The flag defaults to `false` and controls all backend executions. Client-supplied memory history remains available in either mode. Tool loops, duplicate submits, reconnects and active-thread continuation do not repeat automatic recall. The agent can invoke `SearchMemory` explicitly in either mode. With Hindsight enabled, accepted text history also enters background memory capture. See [external memory](../../backend/docs/external-memory.md) for retention, acknowledgement timing, attribution, privacy and recovery rules.

## Attachments

`message.submit.payload` accepts `attachments` alongside `content`, or without `content` for files-only input. An omitted array and `[]` are equivalent. Explicit null is invalid; if supplied, `content.text` must be nonblank. `history.append` retains its text/tool-history contract.

```json
{
  "objectKey": "files/owner-hash/upload-uuid",
  "name": "report.pdf",
  "presentation": "document"
}
```

The key is the complete, case-sensitive path inside the configured private S3 bucket, never a signed URL. Any naming convention is allowed; do not derive the internal file UUID from it. Keys must be nonblank, without control characters, and at most 1,024 UTF-8 bytes. Upload the complete immutable object before submitting, preserve its MIME metadata in S3, and never overwrite or reuse its key. Shared-bucket writers are trusted; PG owns file authorization after import.

At most 10 distinct keys and 100 MB total are accepted, subject to the server's per-file upload limit. `name` is required and sanitized on import. `presentation` defaults to `document`; `image`, `voice` (voice note) and `audio` (audio track) must match detected content. MIME and size are not wire fields. Without configured storage, attachments return `feature_disabled`.

`thread.completed.payload.attachments` and out-of-band `message.created.payload.attachments` use the same descriptor with explicit presentation and sanitized name; empty arrays are omitted. The final response may have empty text when files are selected. Clients read MIME from S3 and deliver the selected files. Accepted retries return the stored receipt before consulting storage; replay preserves the original descriptors after expiry or cleanup, but does not extend file availability.

## Client tool catalogue

HTTP `POST /v1/chats` and WS `chat.create.payload` accept optional `tools`, an array of `{name, description, parameters}` definitions describing the supplying channel. Souz supplies `orion.tools.list` on every connected public channel. All other client tools, including `user.ask` and `web.search`, require declarations or discovery. Missing `tools` and `[]` are equivalent. Explicit `null` is invalid. Server tools keep their existing policy.

Delegated client Skills also use `RunSkillCommand`; their exact names and full schemas are included in the child's instructions. Only explicitly selected Skills are callable. Local discovery preserves schemas in full; the selected model's context window must still fit them.

Creation declarations are validated and stored atomically with the chat and remain immutable. Both creation paths share `(userId, requestId)` idempotency: definitions are sorted by name, schema property keys are sorted, and `required` and `enum` arrays are deduplicated and sorted. Names and descriptions are preserved exactly. Changed creation declarations conflict; discovered tools do not change those declarations or receipts. Pre-existing empty-catalogue creation retries remain valid.

Invoke `orion.tools.list` through `RunSkillCommand` with `{}`, adding routing `channelId` when targeting another connected device. The client returns `{"tools":[...]}` using the same definitions and limits as creation, excluding `orion.tools.list`. Souz validates the whole response before saving and exposing the tools. Invalid catalogues return `invalid_client_tool_catalogue`; storage failures return `client_tool_failed`. Failures preserve the previous catalogue.

Discovery overrides matching declarations on the supplying channel. `{"tools":[]}` restores its declarations and records successful discovery. Catalogues survive disconnects and backend restarts. Refresh is explicit, with no expiry or automatic discovery on connection.

Conversations share tools from the user's unarchived public channels connected to the same backend process. Equal normalized definitions appear as one Skill with a provider list. Conflicts across connected channels hide the name even for explicit targets. Offline channels contribute neither tools nor conflicts until they reconnect. Server controls such as `prompt.personality.set` stay hidden from model lookup, invocation, delegation and discovery output. The parent discovers before delegating. Discovery itself cannot be delegated.

Limits: 256 tools; 1 MiB of serialized definitions; unique names matching `[A-Za-z][A-Za-z0-9_.-]{0,63}`; nonblank descriptions of at most 16,384 characters; schema depth at most 16 below the root. Core Skill and server tool names, including `LoadMcpTools`, and the entire `plugin.` and `mcp.` namespaces are reserved, including when a host capability is unavailable. Validation rejects the entire creation with `invalid_request`. Previously persisted client declarations in these namespaces are hidden.

[JVM plugins](../../backend/docs/jvm-plugins.md) expose `plugin.<pluginId>.<toolId>` Skills in domain categories outside credential-free Client-Souz executions. Client-Souz receives no plugin catalog or version bindings, even when the claimed owner's `enabledTools` includes plugins. For eligible executions, `enabledTools` defaults include newly available plugins; explicit allowlists remain explicit and retain unavailable plugin names. Each eligible logical request snapshots settings and exact plugin versions together. Subagents inherit that selection, and saved option continuations restore the original versions after restart. Disabled or quarantined versions reject subsequent calls. Missing plugins never resolve to client or file-backed Skills. Operator administration is a separate bearer-protected REST API documented in the generated OpenAPI and Swagger UI.

Schema validation messages identify the first failing rule and its JSON Pointer relative to the creation payload, such as `/tools/0/parameters/properties/users/items`. Tool indexes refer to the submitted array before normalization; property names escape `~` as `~0` and `/` as `~1`.

`parameters` uses an object root with `type`, optional `properties`, `required`, and boolean `additionalProperties`. Nested properties support `type`, `description`, nonempty string `enum`, object `properties`/`required`/`additionalProperties`, and array `items`. Types are `object`, `array`, `string`, `integer`, `number`, `boolean`, and `null`. Arrays require `items`; required names must be declared properties. Other schema keywords are rejected, not discarded. Arguments are checked against this schema before dispatch; invalid arguments return `mcp_invalid_arguments` through generic Skill execution.

Client tools use `GetSkillByName` and `RunSkillCommand`. Definitions retain exact names and normalized schemas; known names also receive bundled guidance, categories and deadlines. The Skill description lists provider `channelId`, label, connectivity and `discoveryComplete`; labels are untrusted data. Parents and selected children receive the current conversation channel ID. Omitted `channelId` uses that channel when it provides the tool. An explicitly named device takes priority; only `web.search` may automatically choose another connected provider. `channelId` is reserved routing metadata, removed before schema validation and dispatch, and cannot be declared as a parameter.

Every public `tool.call.started` requests client execution and omits `target`. Return `tool.result`, respecting `deadlineAt` when present. The example covers `user.ask`, `device.media.open` and `web.search`; argument/result shapes are documented in the schemas and trace.

A successful empty discovery is distinct from an unknown catalogue. When an intended connected channel has neither declared the tool nor completed discovery, invocation returns `client_tool_discovery_required`; the parent discovers that channel before retrying. Known absence returns `client_tool_unavailable` without rediscovery. Ownership, archive state, definition, provider membership and connectivity are checked again on every invocation.

`user.ask` uses `CHAT`, `web.search` uses `WEB_SEARCH`, and other client tools use `APPLICATIONS`. Successful results must be JSON objects; malformed output returns `invalid_tool_result`. Deadlines are five minutes for `user.ask`, 30 seconds for `device.mcp.list_devices`, `device.mcp.list_tools` and `orion.tools.list`, and one minute for other tools. The canonical discovery schema accepts an empty object. Orion owns device binding; creation adds no device fields or binding checks.

Cross-channel client Skills accept `channelId` from their provider list or `ListActiveChannels`. The target must be an owned,
unarchived device channel with a live subscription on the caller's backend process. Cross-channel
`user.ask` also requires the [destination device context](#destination-device) described below. Souz removes
`channelId` from the device arguments. These `tool.call.started` events have `seq:null` and are never
replayed. Their `threadId` is a correlation UUID, not a persisted target thread: echo it in `tool.result`,
but do not query or cancel it as a thread. The target can run its own thread concurrently.

All client commands are live-only, including current-channel commands, and may be in flight concurrently.
Current-channel commands retain the source thread ID and current device metadata. Results resume the caller after the ACK is sent. They have no durable idempotency
receipt. The first result reserved before `deadlineAt` wins. Preparation has 20 seconds and ACK sending
has five seconds. A preparation timeout or failed ACK write returns `client_tool_failed` to the caller.
Further results after reservation, deadline or caller cancellation receive `tool_call_not_found`.
If no result arrives before `deadlineAt`, the caller receives `client_tool_timed_out`.

A result with a `content` array allows up to 64 blocks and 16 `attachment:` resource links, counting
repeats. Souz allows 16 concurrent result jobs per socket and eight concurrent attachment
preparations per backend instance. Over-limit results fail with `client_tool_failed`.
Public sockets share a 192 MiB in-flight frame budget, reserving six times the wire size
(at least 4 KiB) before JSON parsing through result preparation and ACK cleanup. Budget
exhaustion closes that socket with code 1008. Embedded binary resources without MIME metadata
are validated as images or rejected with `tool_image_unavailable`; raw blobs do not enter history.

Active-thread submit/tool/cancel operations must reach the runtime owner in multi-replica deployments. Durable replay and thread status can be read from any process.

## Destination device

`assistant.message`, `thread.completed`, `message.created`, and `tool.call.started` with `payload.name:"user.ask"` require non-null `payload.deviceId`, a nonblank string identifying the device that should receive the user-facing content or question. `payload.deviceType` is optional; when present, it must be non-null and one of `tv_box`, `smart_speaker`, `smartphone`, or `unknown`.

For forwarded `message.created` and cross-channel `user.ask`, the destination is the device from the target chat's most recently accepted new `message.submit`, captured when the event is created. This context is retained after thread completion and reconnects. Rejected submissions and idempotent retries do not replace it. Chat creation, subscription and `history.append` do not establish device context; a chat that has never accepted a submit is ineligible for these operations, even when listed by `ListActiveChannels` or subscribed.

If the target has no device context, fail the originating operation before creating a target message, pending question or event. Cross-channel `user.ask` returns `client_context_missing` to its caller; message forwarding returns `success:false` with a `reason` explaining that destination device context is unavailable. These are caller-side tool results, not frames sent to the target socket. Do not substitute the source device or a fabricated ID. Other cross-channel tools retain their existing eligibility rules.

| Target chat state | Forwarded message or cross-channel `user.ask` |
| --- | --- |
| Created and subscribed, no accepted submit | Fail without a target message or event. |
| Accepted a submit from device A; its thread has finished | Use device A, subject to the operation's other delivery requirements. |
| Later accepted a new submit from device B | Use device B for new events; replay preserves device A on earlier events. |

Durable replay preserves the event's original device values, including omission of `deviceType`. Other tool calls retain an optional, nullable `payload.deviceId` and have no `deviceType` field.

## Intermediate assistant messages

Souz attempts at most one Russian waiting phrase through `assistant.message` after non-simple classification, or before the first model call when routing is absent. It selects an activity pool when classification is sufficiently confident, otherwise a generic pool. Simple selection suppresses it. Delivery is best-effort and does not block the model call: narration, a parent tool start (including internal tools), completion or cancellation can discard a pending phrase. Delivery failures do not fail the request. Duplicate submissions, reconnects, tool loops and active-thread continuations do not repeat it. It is absent from history and replay.

Other progress is opt-in through the trusted settings API: `PATCH /v1/me/settings` with `{"narrateSteps":true}`. Settings responses expose the effective value, defaulting to `false`. The preference controls the additive RU/EN prompt instruction and live WebSocket delivery independently of `streamingMessages` and `showToolEvents`. Each execution snapshots it, including option continuations; settings changes affect subsequent executions.

`{"intermediateMessages":false}` on the same API turns off both the waiting phrase and progress for all of the user's chats and connections; `true` turns them back on. It defaults to `true` and does not affect other users. While it is `false`, `narrateSteps` keeps its stored value but has no effect. Final responses, thread status, errors and tool calls are unaffected. Executions snapshot it like `narrateSteps`.

`assistant.message` carries one complete, nonblank text block in `payload:{"content":"Let me check.","deviceId":"device-tv-456","deviceType":"tv_box"}`. An accepted LLM response containing tool calls can produce several such events, in the original block order, before those tools execute. Separate blocks stay separate, including repeated text. Streaming providers assemble the full response and pass the agent's acceptance check first; stream chunks are not messages. Reasoning, discarded attempts and final answers do not produce these events.

Delegated tools can produce the same live progress on the parent thread. The parent owns the waiting phrase and final response.

The envelope has `kind:"event"`, `type:"assistant.message"`, `seq:null`, `chatId`, the active `threadId`, and `createdAt`. On the submitting connection, the originating client request's ACK precedes its assistant events. These events are informational: send neither an ACK nor `tool.result`. Tool execution does not wait for receipt or speech synthesis. Continue waiting for `thread.completed`, `thread.failed`, or `thread.cancelled`; the final answer is only in `thread.completed.payload.response`.

Progress is live-only and best-effort. Current subscribers may receive it; disconnects, bounded-queue overflow, or durable catch-up overtaking queued progress can discard it. Souz never stores or replays these events, and does not add separate chat transcript rows. LLM-generated intermediate text remains in the agent's existing conversation history; the initial waiting phrase does not. `seq:null` does not advance `afterSeq` and cannot be deduplicated by `(chatId, seq)`; do not collapse separate blocks with identical content.

## Subscriptions and reconnect

Durable public events are stored in the database independently of subscriptions. Live-only assistant messages and all client tool starts are not stored. A subscription keeps a temporary durable cursor; **Souz does not persist which events the client received or processed**.

A new socket has no subscriptions. Successful creation or an accepted submit automatically subscribes an unsubscribed chat to **live events only**, including retries. Events caused by that submit are included; earlier events require explicit replay:

```json
{"kind":"chat.subscribe","chatId":"10000000-0000-4000-8000-000000000001","requestId":"restore-A","afterSeq":5}
```

| `chat.subscribe` | Result |
| --- | --- |
| Explicit `afterSeq:N` | Replace this chat's subscription, replay `seq > N`, then continue live; `duplicate:false`. |
| Cursor omitted, not subscribed | Replay from `0`, then continue live; `duplicate:false`. |
| Cursor omitted, already subscribed | Keep the stream without replay; `duplicate:true`. |

The cursor must be a nonnegative integer. An explicit cursor always requests replay, even with a repeated `requestId`; other chats are unaffected. Subscribing does not execute input.

`chat.unsubscribe` requires an existing chat whose `clientType` matches the socket and a nonblank `requestId`:

```json
{"kind":"chat.unsubscribe","chatId":"10000000-0000-4000-8000-000000000001","requestId":"leave-A"}
```

The accepted ACK has `type:"chat.unsubscribe"` and `duplicate:false` when a subscription was closed, or `duplicate:true` when none existed. The sender and event stream are closed before the ACK: an event already in flight may precede it, but no events from that subscription follow it. Other chats and connections are unaffected. Invalid requests leave subscriptions intact.

Unsubscribe and disconnect preserve chats, history, stored events, executions and pending tools; tool deadlines still apply. They release subscription resources without unloading an active agent runtime. Subscriptions have no TTL and survive thread completion until explicitly closed. A later `chat.subscribe` restores replay using `afterSeq` as above. Successful creation or an accepted submit, including retries, restores a live-only subscription after unsubscribe; a rejected submit does not.

After reconnecting:

1. Restore each desired chat with `chat.subscribe`, passing its last successfully processed `seq` as `afterSeq`.
2. Process missed events followed by live events; save the durable cursor and deduplicate durable events by `(chatId, seq)`. Live-only tool starts have `seq:null`; execute them once per `(chatId, threadId, toolCallId)` without updating the replay cursor. `assistant.message` also has `seq:null`, requires no reply, and never appears in replay.

Events saved during disconnection or recovery remain available. Reopening the socket or retrying a submit alone does not recover missed events.

## Delivery and retries

On the connection processing a command, Souz sends its `ack` and any submit/cancel `thread.status` feedback before subsequent events. An explicit subscription ACK precedes its replay. Other connections, cross-channel commands, and reconnect replay proceed independently and may precede a retried ACK. Execution and durable event storage continue after disconnect without waiting for an ACK retry. Durable-operation retries return the stored receipt with `duplicate:true`; tool results have no stored receipt. ACKs and status are not replayed.

Durable public events are `thread.completed|failed|cancelled`, and out-of-band `message.created` with `threadId:null`. Ordinary in-thread transcript events are excluded. Durable events are sequenced within each chat; chats may interleave, and filtered internal events leave valid sequence gaps. Live-only assistant blocks preserve their relative order when delivered, but stale blocks may be dropped during durable catch-up.

| Operation | Idempotency key |
| --- | --- |
| HTTP creation / `chat.create` | Shared `(userId, requestId)` |
| `message.submit`, `history.append`, `thread.cancel` | Shared `(chatId, requestId)` |


For durable operations, the same key, operation and normalized payload return the original result with `duplicate:true`, without repeating execution. Changes conflict with `idempotency_conflict`. Creation compares `clientType`, `title`, the full `parameters` dictionary (omitted and `{}` are equivalent), and normalized `tools` (omitted tools and `[]` are equivalent). Tool results use `(chatId, threadId, toolCallId)` only for live correlation; accepted ACKs have `duplicate:false`, and further results are rejected with `tool_call_not_found`. For `chat.subscribe` and `chat.unsubscribe`, `requestId` is only for correlation; each request applies to the current connection state.

Frame envelopes reject unknown fields; tool arguments/results are generic JSON. Malformed JSON and unsupported kinds close the socket; recoverable errors receive correlated rejection ACKs.

JSON decoding rejection ACKs include `error.details` with a JSON Pointer `path` (empty for the root), `reason`, and optional `actual` and `expected`. Reasons distinguish unknown fields/types, missing fields, forbidden nulls, type mismatches, and invalid values. For example, an unsupported history content type produces `{"path":"/payload/content/type","reason":"unknown_type","actual":"tool_exchange","expected":["text","tool_call"]}`. Field names and type discriminators are bounded and sanitized; other submitted values are represented only by JSON type.

## Deployment

The live-only command contract requires a coordinated cutover: drain active executions and stop old
instances before deploying compatible clients and server. Stored command events are excluded from
public replay and legacy result retries are rejected. Commands are not retransmitted automatically;
a disconnect can leave the device action's outcome unknown.

## Other endpoints

- `POST /v1/chats`: HTTP creation for `backend` or `mobile_app`, sharing WebSocket creation idempotency.
- `GET /v1/chats/{chatId}/threads/{threadId}?clientType=...`: durable status and liveness.
- `/v1/chats/{chatId}/ws?clientType=...&afterSeq=...`: single-chat socket for either client type. Replays from the cursor (default `0`) before processing input; does not accept `chat.create`, `chat.subscribe` or `chat.unsubscribe`.

Server-configured model names from bootstrap are accepted in `payload.meta.model`; see [named LLM connections](../../backend/docs/named-llm-connections.md).
