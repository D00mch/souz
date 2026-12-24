# Named models and provider cascades

Set `SOUZ_LLM_CONFIG_FILE` to a JSON file readable by the backend, and supply the referenced API keys through server environment variables. Configuration is loaded once at startup; restart after edits.

```json
{
  "openaiConnections": {
    "router": {"baseUrl": "https://openrouter.ai/api/v1", "apiKeyEnv": "ROUTER_API_KEY"},
    "test": {"baseUrl": "https://llm.example.com/v1", "apiKeyEnv": "TEST_API_KEY"}
  },
  "models": {
    "test-chat": {"connection": "test", "modelId": "custom-model", "parameters": {"thinking": {"type": "disabled"}}},
    "tv-agent": {"connection": "router", "modelId": "provider/model", "timeoutMs": 30000},
    "swift": {"provider": "codex", "modelId": "gpt-6.1-sol", "serviceTier": "fast", "timeoutMs": 15000}
  },
  "cascades": {"assistant": ["swift", "tv-agent"]},
  "reasoningEfforts": {"gpt-5-mini": "low", "swift": "medium"},
  "subagentModels": ["tv-agent"],
  "summarization": {"model": "tv-agent"},
  "routing": {
    "simple": {"model": "test-chat"},
    "complex": {"model": "assistant"}
  }
}
```

`/v1/bootstrap` advertises accessible model and cascade names. A Codex-only selection requires a complete server login. A mixed cascade remains available through its named OpenAI-compatible stages. Assign a name with trusted `PATCH /v1/me/settings`, for example `{"defaultModel":"test-chat"}`. HTTP `options.model` and WebSocket `payload.meta.model` accept the same names. Settings and execution records persist the name. Unknown or removed names fail explicitly. When no built-in model is accessible, the first accessible model in this file is the default for new users and the fallback for unavailable built-in selections.

`GET /health` reports the server default using the same selection policy, without user settings or user-managed keys.

Bootstrap lists built-in models across providers regardless of locale and reports access through `serverManagedKey` and `userManagedKey`. Codex requires complete server OAuth to appear. The custom OpenAI selector requires `OPENAI_MODEL`. Automatic selection uses the first accessible model in this order: custom OpenAI, Codex, OpenAI, Anthropic, AI Tunnel, Qwen.

`subagentModels` and `summarization` are optional. A child without an explicit model inherits the parent's named selection. Dedicated summarization selects a single named OpenAI-compatible model, uses its connection and timeout, and shallow-merges `OPENAI_SUMMARIZATION_PARAMETERS` with the selected model's `parameters`, with model values winning. Existing `OPENAI_*`, summarization model/connection/parameter settings and `SUBAGENT_MODELS_JSON` remain usable when no named override is configured.

Use unique, case-sensitive names distinct from built-in selectors, legacy subagent IDs and `OPENAI_MODEL`. Keep secrets in the environment. Different connections can serve identical upstream IDs with separate server keys. A user's legacy OpenAI key cannot override a named connection. Embeddings keep their own provider configuration. [Request routing](../src/main/kotlin/ru/souz/backend/llm/BackendExecutionLlmChatApi.kt)

Named model `parameters` are optional OpenAI-compatible body defaults scoped to the connection and model, including DeepSeek `thinking`. Supply a JSON object and leave agent-controlled fields to the runtime. See the [config parser](../src/main/kotlin/ru/souz/backend/config/NamedLlmConfig.kt) for reserved fields and startup validation.

A `codex` profile shares the [server OAuth login](distributed-backend-boundary.md#invariant). Set `CODEX_BASE_URL` and `CODEX_AUTH_BASE_URL` to override the default hosts `https://chatgpt.com` and `https://auth.openai.com`. Per-profile `baseUrl` and `authBaseUrl` override those defaults. Use trusted servers only. They receive the account's access and refresh tokens respectively. `serviceTier` accepts `default`, `priority`, `fast` (an alias for `priority`) or `ultrafast`. The Responses body and routing hint use the same tier.

Both profile types accept `timeoutMs` from 1 to 300000 milliseconds per model request. The execution timeout applies when omitted. `reasoningEfforts` supplies defaults for named Codex profiles and built-in OpenAI or Codex selectors. Explicit request effort takes precedence.

## Personal connections

Trusted requests under `/v1/me/model-connections` manage one owner's OpenAI-compatible connections. See [routes](../src/main/kotlin/ru/souz/backend/http/routes/ModelConnectionRoutes.kt) and Swagger at `/docs`. Each connection has a base URL, upstream model ID, optional `disableThinking` and a write-only API key. A draft check (`POST /v1/me/model-connections/check`) runs a short chat probe without saving. Include the returned `receipt` with the same draft on create or replace to avoid another probe. Receipts are valid for five minutes across replicas and bound to the owner and normalized fields. Invalid receipts return `connection_check_required`. Omitting the receipt runs a probe before the database write. Editing a connection preserves its alias, including on key rotation and upstream model changes. Credentials are encrypted with the backend master key, which must be shared across replicas.

Bootstrap combines read-only deployment selections with the owner's current models. Personal aliases use `external-<model slug>-<UUID>`. The format is reserved to prevent shadowing. Different connections may use the same upstream ID. A turn keeps its selected credentials in memory. An execution waiting for an option retains an encrypted connection snapshot until resume or cancellation. Deleting a saved default requires choosing another model. The personal connection list remains available for recovery.

Only public HTTPS destinations are allowed by default. At startup, set `SOUZ_MODEL_ENDPOINT_ALLOWLIST` on all replicas to a comma-separated list of exact trusted base URLs, for example `http://model:8000/v1`. A listed host accepts only the configured paths and ports. HTTP transmits credentials and chat content in cleartext. Probes and agent requests use the same [restricted transport](../../sharedLogic/src/main/kotlin/ru/souz/http/RestrictedHttpClient.kt) with a separate allowlist and connection pool. Redirects are disabled and DNS answers are checked at connection time. Changing the allowlist requires restarting replicas. Editing connections within that policy takes effect immediately.

## Cascades

List distinct named models or built-in Codex selectors in dispatch order. For example, `CodexGpt61Sol` and `gpt-6.1-sol` identify the same stage. Routing and subagents can select a cascade. Execution records retain its public name and primary provider.

Only an explicit cascade can switch providers. Each stage uses its own [retry budget](execution-openapi-and-events.md#safe-change-guidance). After retries, connection errors, HTTP 5xx, 401–403, 408, 429 and explicit `model_not_found` errors can advance to the next stage. Cancellation and the first published stream result prevent any switch. Pixels can advance only within the cascade selected by `SOUZ_ATTACHMENTS_VISION_MODEL`. Text cascades reuse its observations across retries and fallbacks. [Image routing](images.md#model-input)

## Context and output limits

`CONTEXT_SIZE` is the single server context window for conversation, subagents and summaries (default `125000`). Startup rejects values that are not integers of at least `24000` tokens. All configured models must support that window; no model-specific effective window is calculated. Users and HTTP request options cannot override it, and continuations use the running server value.

Set `SUMMARIZATION_MAX_OUTPUT_TOKENS` to limit summary output for both parent and child agents. The backend reads the environment variable or JVM property at startup (environment first), defaults to `2048`, and requires a positive integer. This cap takes precedence over `OPENAI_SUMMARIZATION_PARAMETERS`. Conversation output keeps its 4,096-token limit. Both use the same [input budget](../../agent/docs/skills-oriented-graph.md#context-budget-and-compaction).

Native Codex requests omit the output cap. For Codex conversations that require a hard limit on summaries, set `summarization.model` to a named OpenAI-compatible model that enforces the requested output limit.

## Routing and verification

`routing` enables complexity-aware execution routing and requires `JEV_TOKEN` at startup. Each target names a cascade, a named model or a built-in model other than `openai-compatible-custom`. Both targets must support `CONTEXT_SIZE`. For a 32k/128k pair, set a common value such as `32000`. Jev classifies turns when both effective targets are selectable. New users inherit the configured pair, including users with a personal API key. A saved `defaultModel` replaces only the complex target. Selecting the server default restores the configured pair. An explicit HTTP `options.model` or WebSocket `payload.meta.model` bypasses classification and runs the turn on that model. See [model routing](../../agent/docs/execution-lifecycle.md#model-routing).

`execution.started` reports the turn's initial model and provider. At commit, the execution records the selected route's public model name and provider. Option continuations resume on that route.

Run `./gradlew :backend:test` with Docker. See [request routing tests](../src/test/kotlin/ru/souz/backend/llm/BackendExecutionLlmChatApiTest.kt) and the [default-model routing workflow](../src/test/kotlin/ru/souz/backend/e2e/BackendModelRoutingE2eTest.kt).
