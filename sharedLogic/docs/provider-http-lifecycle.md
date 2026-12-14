# Provider HTTP lifecycle

## Invariants

- Remote provider adapters receive host-owned `HttpClient` instances. They do not create, derive, or close clients.
- MCP uses an explicitly supplied, dedicated transport in `jvmMain` with [destination and response limits](../../backend/docs/mcp.md#transport-and-limits); execution-owned SDK sessions borrow it. `ProviderHttpClients` owns the JVM host transports; shared client profiles remain in `commonJvmMain`.
- AiTunnel chat, embeddings and transcription use up to three attempts, with 250/500 ms delays. Streams retry only before their first successful chunk; cancellation propagates. Backend owns retries around each budgeted, measured attempt and uses single-attempt adapters. Terminal chat errors carry non-serialized `retryable = false` through graph and memory handling to prevent replay. Other providers retain their existing policies.
- Credentials, selected models, endpoints, sessions, and timeouts are request state and are applied explicitly to each request.
- Desktop may support Giga through its application-scoped transport and token state. Backend composition excludes Giga entirely.
- The host that creates a provider transport closes it exactly once after in-flight application work is stopped.
- OpenAI base URLs are normalized by `OpenAIEndpoint`. Only the semantically official HTTPS endpoint sends `stream_options.include_usage`; compatible custom endpoints omit that request option but still parse usage chunks they return.

- Codex OAuth reads and rotates one credential snapshot. Backend persists one plaintext JSONB login in PostgreSQL; desktop reads legacy individual preferences until rotation and stores one encrypted `CODEX_OAUTH` value. Disconnect suppresses deployment credentials.
- Codex Responses requests map `LLMRequest.Chat.reasoningEffort` to `reasoning.effort`; omit the object when unset. Backend user settings persist the optional effort and pass it into each turn's agent settings.

## Why this is fragile

Each Ktor client owns an engine, connection pool, plugins, and coroutine lifecycle. Constructing one in a provider adapter makes a cheap execution object retain expensive resources with no visible owner. Putting credentials or timeouts in shared client defaults also allows concurrent users and requests to affect each other. Giga token state is credential-specific and must never be stored in process-global system properties.

## Safe changes

- Add transport behavior to the smallest existing shared client profile that satisfies its TLS requirements; keep OpenAI and Giga trust profiles distinct.
- Set authorization and request timeout in the request builder, not in `defaultRequest` from mutable settings.
- Keep provider parsing and lightweight per-execution metadata in adapters; keep engines, TLS configuration, and plugins in host-owned resources.
- Use coroutine synchronization for token refresh and credential caches. Propagate cancellation and avoid JVM thread-local or monitor state.
- Keep token accounting at the `LLMChatAPI` boundary, where normalized usage is available, rather than in HTTP middleware or provider adapters.
- Keep custom OpenAI-compatible behavior explicit. Do not retry a rejected request with a different payload.
- Resolve internal model selections with `executionModelId` when constructing requests and include their explicit provider. The desktop router and remote adapters forward exact IDs in streaming and ordinary calls; they do not guess models from prefixes or replace them with settings defaults. Classifiers pass typed requests to preserve routing metadata.
- Qwen3.8 27B uses `qwen3.8-27b` through the existing Qwen credentials and international endpoint. Both request modes set `enable_thinking=false`: request history carries visible text and tool calls without reasoning traces, and open Qwen thinking has non-streaming restrictions. See the provider's [model capabilities](https://docs.modelstudio.console.alibabacloud.com/en/model-studio/qwen3-8-27b) and [thinking API](https://www.alibabacloud.com/help/en/model-studio/deep-thinking).
- Jev uses a dedicated, host-owned OkHttp HTTP/1.1 transport with 60-second idle retention and connection-failure retries disabled. Reuse its pool across users and graph executions; close it with provider resources after application work stops. Credentials and model are fixed at adapter construction and applied per request. Resolve the adapter only when needed; the default LLM classifier requires no Jev configuration. Its probabilities are independent of conversational model routing and aggregate confidence. Validate every requested probability before applying category thresholds.

## Verification

Run `./gradlew :sharedLogic:jvmTest`. Cover concurrent credential and timeout isolation, shared-client reuse, Giga token invalidation, and exactly-once host shutdown.

Jev live verification is opt-in with `SOUZ_TEST_JEV=1` and `JEV_TOKEN`; see [setup and usage](../README.md#jev-classification).
