# Named models and cascades

Set `SOUZ_LLM_CONFIG_FILE` to a JSON file readable by the backend, and supply the referenced API keys through server environment variables. Configuration is loaded once at startup; restart after edits.

```json
{
  "openaiConnections": {
    "router": {"baseUrl": "https://openrouter.ai/api/v1", "apiKeyEnv": "ROUTER_API_KEY"},
    "test": {"baseUrl": "https://llm.example.com/v1", "apiKeyEnv": "TEST_API_KEY"}
  },
  "models": {
    "test-chat": {"connection": "test", "modelId": "custom-model", "parameters": {"thinking": {"type": "disabled"}}},
    "tv-agent": {"connection": "router", "modelId": "provider/model"},
    "codex-fast": {"provider": "codex", "modelId": "gpt-6.1-sol", "serviceTier": "priority", "timeoutMs": 30000}
  },
  "cascades": {"assistant": ["codex-fast", "test-chat"]},
  "reasoningEfforts": {"gpt-5-mini": "low"},
  "subagentModels": ["tv-agent"],
  "summarization": {"model": "tv-agent"},
  "routing": {
    "simple": {"model": "test-chat"},
    "complex": {"model": "tv-agent"}
  }
}
```

Accessible model and cascade names are advertised in `/v1/bootstrap`; no per-user allowlist is required. Assign a name with trusted `PATCH /v1/me/settings`, for example `{"defaultModel":"test-chat"}`. HTTP `options.model` and WebSocket `payload.meta.model` accept the same names. Settings and execution records persist the name. Unknown or removed names fail explicitly. When no built-in model is accessible, the first model in this file is the default for new users and the fallback for unavailable built-in selections.

`GET /health` reports the server default using the same selection policy, without user settings or user-managed keys.

Bootstrap lists built-in models across providers regardless of locale and reports access through `serverManagedKey` and `userManagedKey`. Codex requires complete server OAuth to appear. The custom OpenAI selector requires `OPENAI_MODEL`. Automatic selection uses the first accessible model in this order: custom OpenAI, Codex, OpenAI, Anthropic, AI Tunnel, Qwen.

`subagentModels` and `summarization` are optional. A child without an explicit model inherits the parent's named selection. Dedicated summarization uses its own connection and shallow-merges `OPENAI_SUMMARIZATION_PARAMETERS` with the selected model's `parameters`, with model values winning. Existing `OPENAI_*`, summarization model/connection/parameter settings and `SUBAGENT_MODELS_JSON` remain usable when no named override is configured.

Named model `parameters` are optional OpenAI-compatible body defaults scoped to the connection and model, including DeepSeek `thinking`. Supply a JSON object and leave agent-controlled fields to the runtime. See the [config parser](../src/main/kotlin/ru/souz/backend/config/NamedLlmConfig.kt) for reserved fields and startup validation.

Codex profiles share the server OAuth account. A profile accepts a provider `modelId`, optional `baseUrl` and `authBaseUrl` (trusted base URLs for that account), and optional `serviceTier` (`default`, `priority`, `fast` as an alias for `priority`, or `ultrafast`). Deployment defaults use `CODEX_BASE_URL` and `CODEX_AUTH_BASE_URL`. The provider receives the same tier in `service_tier` and the routing hint. Both types of named model accept `timeoutMs` from 1 to 300000 milliseconds per provider request.

A cascade lists distinct named models or built-in Codex selectors in order. Each stage uses its own connection, retries and model parameters. Provider failures (network errors, 5xx, 401–403, 408, 429 and explicit model-not-found errors) can advance a cascade until the first published result. Cancellation ends the call. A standalone model runs on its own. Dedicated summarization selects one named OpenAI-compatible connection.

`reasoningEfforts` supplies defaults for built-in OpenAI and Codex selectors and named Codex profiles. An explicit request effort takes precedence.

`CONTEXT_SIZE` is the single server context window for conversation, subagents and summaries (default `125000`). Startup rejects values that are not integers of at least `24000` tokens. All configured models must support that window; no model-specific effective window is calculated. Users and HTTP request options cannot override it, and continuations use the running server value.

Set `SUMMARIZATION_MAX_OUTPUT_TOKENS` to limit summary output for both parent and child agents. The backend reads the environment variable or JVM property at startup (environment first), defaults to `2048`, and requires a positive integer. This cap takes precedence over `OPENAI_SUMMARIZATION_PARAMETERS`. Conversation output keeps its 4,096-token limit. Both use the same [input budget](../../agent/docs/skills-oriented-graph.md#context-budget-and-compaction).

Native Codex requests omit the output cap. For Codex conversations that require a hard limit on summaries, set `summarization.model` to a named OpenAI-compatible model that enforces the requested output limit.

Use unique, case-sensitive names distinct from built-in selectors, legacy subagent IDs and `OPENAI_MODEL`. Keep secrets in the environment. Different connections can serve identical upstream IDs with separate server keys. A user's legacy OpenAI key cannot override a named connection. Embeddings keep their own provider configuration. [Request routing](../src/main/kotlin/ru/souz/backend/llm/BackendExecutionLlmChatApi.kt)

`routing` is optional and enables complexity-aware execution routing; it requires `JEV_TOKEN`, otherwise startup fails. Each target names a configured or built-in model other than `openai-compatible-custom`. Both targets must support `CONTEXT_SIZE`: a 32k/128k pair needs a common value such as `32000`. Jev classifies turns when both effective targets are selectable. New users inherit the configured pair, including users with a personal API key. A saved `defaultModel` replaces only the complex target. Selecting the server default restores the configured pair. An explicit HTTP `options.model` or WebSocket `payload.meta.model` bypasses classification and runs the turn on that model. See [model routing](../../agent/docs/execution-lifecycle.md#model-routing).

`execution.started` reports the turn's initial model and provider. At commit, the execution records the selected route's public model name and provider. Option continuations resume on that route.

Run `./gradlew :backend:test` with Docker. See [request routing tests](../src/test/kotlin/ru/souz/backend/llm/BackendExecutionLlmChatApiTest.kt) and the [default-model routing workflow](../src/test/kotlin/ru/souz/backend/e2e/BackendModelRoutingE2eTest.kt).
