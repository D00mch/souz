# Named OpenAI-compatible connections

Set `SOUZ_LLM_CONFIG_FILE` to a JSON file readable by the backend, and supply the referenced API keys through server environment variables. Configuration is loaded once at startup; restart after edits.

```json
{
  "openaiConnections": {
    "router": {"baseUrl": "https://openrouter.ai/api/v1", "apiKeyEnv": "ROUTER_API_KEY"},
    "test": {"baseUrl": "https://llm.example.com/v1", "apiKeyEnv": "TEST_API_KEY"}
  },
  "models": {
    "test-chat": {"connection": "test", "modelId": "custom-model", "parameters": {"thinking": {"type": "disabled"}}},
    "tv-agent": {"connection": "router", "modelId": "provider/model"}
  },
  "reasoningEfforts": {"gpt-5-mini": "low"},
  "subagentModels": ["tv-agent"],
  "summarization": {"model": "tv-agent"},
  "routing": {
    "simple": {"model": "test-chat"},
    "complex": {"model": "tv-agent"}
  }
}
```

All configured model names are advertised in `/v1/bootstrap`; no per-user allowlist is required. Assign a name with trusted `PATCH /v1/me/settings`, for example `{"defaultModel":"test-chat"}`. HTTP `options.model` and WebSocket `payload.meta.model` accept the same names. Settings and execution records persist the name. Unknown or removed names fail explicitly. When no built-in model is accessible, the first model in this file is the default for new users and the fallback for unavailable built-in selections.

`GET /health` reports the server default using the same selection policy, without user settings or user-managed keys.

Bootstrap lists built-in models across providers regardless of locale and reports access through `serverManagedKey` and `userManagedKey`. Codex requires complete server OAuth to appear. The custom OpenAI selector requires `OPENAI_MODEL`. Automatic selection uses the first accessible model in this order: custom OpenAI, Codex, OpenAI, Anthropic, AI Tunnel, Qwen.

`subagentModels` and `summarization` are optional. A child without an explicit model inherits the parent's named selection. Dedicated summarization uses its own connection and shallow-merges `OPENAI_SUMMARIZATION_PARAMETERS` with the selected model's `parameters`, with model values winning. Existing `OPENAI_*`, summarization model/connection/parameter settings and `SUBAGENT_MODELS_JSON` remain usable when no named override is configured.

Named model `parameters` are optional OpenAI-compatible body defaults scoped to the connection and model, including DeepSeek `thinking`. Supply a JSON object and leave agent-controlled fields to the runtime. See the [config parser](../src/main/kotlin/ru/souz/backend/config/NamedLlmConfig.kt) for reserved fields and startup validation.

The optional `reasoningEfforts` map supplies nonblank effort strings for built-in OpenAI and Codex models. Keys accept built-in selectors, normalize to aliases, and reject duplicates after normalization; custom selectors and other providers are rejected. `models` contains only named connections. Explicit request effort overrides configured effort; omitted defaults stay unset. Both streaming and ordinary calls use these defaults, including child calls. Providers validate supported effort values.

`CONTEXT_SIZE` is the single server context window for conversation, subagents and summaries (default `125000`). Startup rejects values that are not integers of at least `24000` tokens. All configured models must support that window; no model-specific effective window is calculated. Users and HTTP request options cannot override it, and continuations use the running server value.

See [input limits and compaction](../../agent/docs/skills-oriented-graph.md#context-budget-and-compaction). The runtime's summary output cap takes precedence over `OPENAI_SUMMARIZATION_PARAMETERS`.

Use unique, case-sensitive names distinct from built-in selectors, legacy subagent IDs and `OPENAI_MODEL`. Keep secrets in the environment. Different connections can serve identical upstream IDs with separate server keys. A user's legacy OpenAI key cannot override a named connection. Embeddings keep their own provider configuration. [Request routing](../src/main/kotlin/ru/souz/backend/llm/BackendExecutionLlmChatApi.kt)

`routing` enables [complexity-aware routing](../../agent/docs/execution-lifecycle.md#model-routing) and requires `JEV_TOKEN`. Configured targets may use named or built-in models except `openai-compatible-custom`. Both effective targets must be selectable and support `CONTEXT_SIZE`. Users inherit the server pair until they save a model for complex turns. Selecting the server default restores the pair. An explicit HTTP `options.model` or WebSocket `payload.meta.model` bypasses classification.

`execution.started` reports the initial model and provider. At commit, the execution records the selected route's public model and provider for option continuations.

Run `./gradlew :backend:test` with Docker. See [request routing tests](../src/test/kotlin/ru/souz/backend/llm/BackendExecutionLlmChatApiTest.kt) and the [default-model routing workflow](../src/test/kotlin/ru/souz/backend/e2e/BackendModelRoutingE2eTest.kt).
