# Provider HTTP lifecycle

## Invariants

- Remote provider adapters receive host-owned `HttpClient` instances. They do not create, derive, or close clients.
- [MCP](../../backend/docs/mcp.md#transport-and-limits) and [personal models](../../backend/docs/named-llm-connections.md#personal-connections) use separate instances of the [restricted HTTP client](../src/main/kotlin/ru/souz/http/RestrictedHttpClient.kt). Each has its own connection pool and destination policy. Execution-owned MCP sessions borrow the MCP client.
- Credentials, selected models, endpoints, sessions, and timeouts are request state and are applied explicitly to each request.
- Backend composition excludes Giga entirely and rejects its selectors explicitly.
- The host that creates a provider transport closes it exactly once after in-flight application work is stopped.
- OpenAI base URLs are normalized by `OpenAIEndpoint`. Only the semantically official HTTPS endpoint sends `stream_options.include_usage`; compatible custom endpoints omit that request option but still parse usage chunks they return.

- Codex Responses requests map `LLMRequest.Chat.reasoningEffort` to `reasoning.effort`; omit the object when unset. Backend user settings persist the optional effort and pass it into each turn's agent settings.

## Why this is fragile

Each Ktor client owns an engine, connection pool, plugins, and coroutine lifecycle. Constructing one in a provider adapter makes a cheap execution object retain expensive resources with no visible owner. Putting credentials or timeouts in shared client defaults also allows concurrent users and requests to affect each other.

## Safe changes

- Add transport behavior to the smallest existing shared client profile that satisfies its TLS requirements.
- Set authorization and request timeout in the request builder, not in `defaultRequest` from mutable settings.
- Keep provider parsing and lightweight per-execution metadata in adapters; keep engines, TLS configuration, and plugins in host-owned resources.
- Use coroutine synchronization for token refresh and credential caches. Propagate cancellation and avoid JVM thread-local or monitor state.
- Keep token accounting at the `LLMChatAPI` boundary, where normalized usage is available, rather than in HTTP middleware or provider adapters.
- Keep custom OpenAI-compatible behavior explicit. Do not retry a rejected request with a different payload.
- Resolve internal model selections with `executionModelId` when constructing requests and include their explicit provider. Remote adapters forward exact IDs in streaming and ordinary calls; they do not guess models from prefixes or replace them with settings defaults. Classifiers pass typed requests to preserve routing metadata.
- Jev uses a dedicated, host-owned OkHttp HTTP/1.1 transport with 60-second idle retention and connection-failure retries disabled. Reuse its pool across users and graph executions; close it with provider resources after application work stops. Credentials and model are fixed at adapter construction and applied per request. Resolve the adapter only when needed. Validate every requested probability before applying Skill-selection thresholds.

## Verification

Run `./gradlew :sharedLogic:test`. Cover concurrent credential and timeout isolation, shared-client reuse, provider response handling, and exactly-once host shutdown.

Jev live verification is opt-in with `SOUZ_TEST_JEV=1` and `JEV_TOKEN`; see [setup and usage](../README.md#jev-classification).
