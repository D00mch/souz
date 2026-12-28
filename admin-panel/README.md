# Souz admin panel

The panel server runs on Node.js 24 and serves the browser UI and `/api` from the same origin.

- [`server/`](server/) contains the HTTP proxy, Souz WebSocket client and panel-supplied tools.
- [`public/`](public/) contains the Vite entry point, [browser TypeScript modules](public/src/), styles and static images.
- [`shared/`](shared/) contains panel contracts and runtime validation. Souz wire formats live in [`server/protocol.ts`](server/protocol.ts).
- [`compose.yaml`](compose.yaml) and [`backend-connections.sh`](backend-connections.sh) start the panel alongside local Souz and apply saved model connections at backend startup.

<details>
<summary>Preview the chat and scenario inspector</summary>

These screenshots use sample conversations and simulated usage data.

![Chat with per-turn execution times and token usage](docs/screenshots/chat.png)

![A completed train scenario with client tool events](docs/screenshots/scenario.png)

</details>

## Local setup

Add the panel Compose override to the repository's existing `souz` project. From the repository root, supply the shared backend proxy token and the UUID of a dedicated test user through the environment or a private Compose environment file. On a fresh stand, generate a token, assign a test UUID, and reuse both on subsequent launches.

```bash
docker compose --env-file /path/to/private.env -p souz -f compose.yaml -f admin-panel/compose.yaml up -d --build
```

The environment file contains `SOUZ_BACKEND_PROXY_TOKEN` and `SOUZ_PANEL_DEFAULT_TESTER_ID`. Keep it outside Git. For an existing deployment, retain its database connection settings and master key when recreating the containers.

Open [the local admin panel](http://127.0.0.1:18116/). Compose builds the TypeScript server and Vite assets inside the panel image. No host npm install is required. The panel uses the existing Souz database and backend state volumes. The panel, backend and PostgreSQL publish ports on loopback. The panel assumes a trusted local operator with access to the configured tester identities.

Local HTTP works without certificates at `http://localhost:18116` and `http://127.0.0.1:18116`. For an internal HTTPS reverse proxy, set `PANEL_PUBLIC_ORIGIN=https://panel.example.test` to the exact browser origin, preserve the original Host and Origin headers, and restrict access at the proxy. The panel has no user login. Anyone with access can use the configured tester identities and manage shared model connections.

**External model URLs** use HTTPS by default. The panel accepts HTTP for `localhost`, `127.0.0.1` and `[::1]`. In Compose these refer to the container itself. To use a trusted development service, set `PANEL_HTTP_MODEL_URLS=http://model:8000/v1,http://host.docker.internal:9000/v1` to the exact base URLs you need. Both the panel and backend must be able to reach them. HTTP sends the key and request content in cleartext. This rule covers checks and new or edited entries in the panel. Review previously saved connections and external backend configuration separately.

To reuse a user on the stand, set `SOUZ_PANEL_DEFAULT_TESTER_ID` to their Souz user ID and `SOUZ_PANEL_DEFAULT_TESTER_NAME` to the display name. Keep the ID across restarts. The browser uses it to scope run history.

For provider configuration, see the [backend model and key setup](../README.md#local-backend-model-and-key-setup). To reuse a local backend image, set `SOUZ_ADMIN_BACKEND_IMAGE` to its tag. Set `SOUZ_PANEL_SOURCE` to the checkout root containing `admin-panel/` to build the panel and mount the backend launcher from a different checkout. Run the same Compose command with `build panel` followed by `up -d --no-build`. Rebuild the panel image after changing its sources. For a separate stand, use a unique Compose project, `SOUZ_DOCKER_SUBNET`, `SOUZ_PANEL_HOST_PORT`, `SOUZ_BACKEND_HOST_PORT` and `SOUZ_POSTGRES_HOST_PORT`.

## Development and verification

Run these commands from the repository root with Node.js 24. The test runner imports TypeScript directly. Type checking is a separate step for browser modules, Node.js modules and tests.

```bash
npm ci --prefix admin-panel
npm run typecheck --prefix admin-panel
npm test --prefix admin-panel
npm run build --prefix admin-panel
```

For a standalone panel, start Souz separately and export `SOUZ_BACKEND_PROXY_TOKEN` and `PANEL_DEFAULT_TESTER_ID` in the server shell. The latter corresponds to `SOUZ_PANEL_DEFAULT_TESTER_ID` in Compose. Set `SOUZ_BACKEND_URL` if Souz is outside `http://127.0.0.1:8080`. Use `PANEL_PORT` to change the local listener. The default tester registry is `admin-panel/.testers.json`.

```bash
npm start --prefix admin-panel
```

For development, run `npm run dev --prefix admin-panel` to watch and rebuild the UI. After the first build, run `npm run dev:server --prefix admin-panel` in a second terminal to watch the server sources. Open the Node.js URL above and reload after browser changes. Both workflows serve only `dist/public/` as browser assets. The production server uses compiled ESM in `dist/server/`.

## Test users and runs

**Settings → User** displays the configured user's name and ID. To offer several existing users, supply a read-only JSON file with entries such as `[{"id":"souz-user-id","label":"Tester"}]` at `PANEL_STATE` (Compose uses `/state/testers.json`). The panel offers only configured identities. Souz uses the selected ID for preferences, chats and executions. The proxy credential stays on the panel server. [Trusted proxy](../backend/docs/trusted-proxy.md)

| Settings section | Storage | Effect |
| --- | --- | --- |
| General | Souz user settings and local browser | Interface language for the selected user and theme for the browser |
| User | Deployment configuration and Souz owner record | Identity used for scenario runs |
| Model | Souz user settings and encrypted provider keys | Default model, temperature, model request timeout and provider access |
| Agent | Souz user settings | Locale, time zone and optional system prompt |
| Tools | Souz user settings | Enabled built-in and plugin tools and their few-shot examples |
| Skills | Panel configuration | Lists the Polza web search supplied by the panel |
| MCP | Souz user settings | Remote MCP server configuration |
| Messages | Souz user settings | Tool events, streaming, narration and intermediate messages |

**Settings → MCP** checks a candidate server with Souz before enabling it. **Connect** saves the server after a successful MCP initialization. **Disconnect** keeps the saved configuration and disables the server. These row actions apply immediately. For a Bearer-protected server, enter the operator-managed authorization profile ID. The profile binds the Souz user, server ID and HTTPS endpoint. The token stays in the backend deployment secret. [MCP configuration](../backend/docs/mcp.md)

The shared settings footer saves edits across tabs in one user settings request and persists the chosen theme in the browser. Discard changes restores the last saved settings and theme. Provider key management has dedicated actions.

If a removed or renamed model prevents Souz from loading settings, open **Settings → Model**. Choose an applied connection, select a model from the last successful catalog for this user in this tab, or enter a Souz model alias manually. The tab keeps only the alias list for recovery. **Save** sends only `defaultModel`. Souz validates the selection before the panel reloads the full settings and catalog.

The panel sends the selected model, locale and time zone with each new run. Souz reads other settings, including temperature and custom system prompt, from the selected user's saved preferences. The deployed settings API treats a blank prompt as an omitted value. The panel reports this when a user tries to clear a saved prompt. The scenario supplies the dialogue and predefined replies.

The model list comes from bootstrap for the selected owner. The primary model picker shows the catalog with unavailable models disabled. Use **Model → Provider keys** to add, replace or remove a key for OpenAI, Anthropic, Qwen or AI Tunnel. Souz stores one encrypted key per provider per owner and prefers it for built-in models of that provider. The model picker refreshes after a key change. Availability indicates credential configuration. A provider checks validity and model access during a request. Named models use their own connection credentials, and Codex uses server OAuth. [Named model connections](../backend/docs/named-llm-connections.md)

**Model → External connections** adds models from OpenAI-compatible endpoints. Each entry has one base URL, upstream model ID and API key. **Check connection** sends a small Chat Completions request. **Connect** accepts a successful check for the current inputs for up to five minutes and saves the next configuration for `SOUZ_LLM_CONFIG_FILE`. Edits and deletions also take effect on the next backend startup. The connection list shows changes awaiting a restart until the launcher confirms readiness with the saved revision. The panel then refreshes the model catalog. The local Compose launcher falls back to the previous working configuration if the new one fails to start. The saved changes remain available for editing. Panel management is disabled when `SOUZ_LLM_CONFIG_FILE` is supplied externally. Persistent connections and their encryption secret live in separate Compose volumes.

Launch a scenario from Scenarios. The panel creates the chat over HTTP, then uses the same WebSocket contract as Bruno for turn submission, cancellation and client tool replies. The two test scenarios use the panel's fixture train tool to exercise a successful result and a tool failure. Enable scripted replies to run all turns, or reply manually between turns. The run inspector shows the model's final reply and reads stored execution usage through the trusted HTTP API. The browser stores the run index for each tester. Souz persists the conversation and execution records in PostgreSQL. [Bruno flow](../docs/public-souz-contract/bruno/README.md)

On the first visit, select **Enter demo profile** to enter as the configured tester. The browser remembers this step. The entry defaults to Russian and saves the chosen interface language to the tester's Souz settings. Choose a theme at entry or in Settings. It defaults to light and is saved in the browser. The entry screen is part of the local demo and does not authenticate users. The panel opens on **Chat**, where you can send arbitrary text to the selected tester's agent and follow up in the same Souz conversation. **New chat** starts a fresh conversation and unlocks model selection. Refreshing the same tab restores the conversation, model selection and any unsent text. In **Chat** and **Scenarios**, the inspector below the transcript shows the trace and reported usage.

The guided tour opens after first entry and shows the side menu, chat, run inspector, scenarios, history, statistics and settings. It highlights the active section alongside the control being explained. The settings steps show external model connections, the system prompt and MCP servers. Finishing or skipping the tour stores a browser cookie. Clear the cookie to see the tour on entry again, or use **?** in the header to replay it at any time.

**History** lists chats started in this browser alongside scenario runs. The browser keeps chat references, captured live events, the latest settings snapshot and up to 500 execution summaries per chat. Opening a chat loads its messages and events from Souz and fetches at most one missing execution summary. In **LLM calls**, use **Load more usage** for up to 20 older summaries at a time. The total stays blank while summaries are missing.

The panel retries transient failures when reading execution details after 500 ms and then 1 second. It never resends a message to recover usage. If any turn lacks usage, the inspector shows **—** for the total and keeps the available per-turn numbers. **Statistics** excludes that run only from the average token count.

**Stop** waits for confirmation from Souz once submission has started. The panel stops polling after 15 minutes per turn, with up to 60 seconds after a stop request and up to 30 seconds for recovering a missing final reply within that limit. A timeout does not guarantee that the backend stopped the agent. Check the conversation in **History** before retrying.

**Clear history** removes the selected tester's browser history, including the scenario runs used in Statistics. Souz retains chats and executions in PostgreSQL.

The two train demo scenarios run three turns on the configured model. The panel's `demo.trains` client tool supplies two synthetic departures and returns a controlled error for seat availability. The success scenario checks that the agent requested the demo schedule and correctly recalled the afternoon train number and departure time. The error scenario displays the tool failure in the transcript and run history. The demo tool makes no requests to external booking services.

**Settings → Skills** shows that `polza-web-search` requires a connection until an external model at `https://polza.ai/api/v1` and its key have been applied. The skill starts inactive. **Connect** and **Disconnect** confirm the choice with the panel server before saving it in the browser for the selected tester. Disconnect revokes search across that tester's existing panel channels and aborts pending search requests. Requests already sent to the provider may still incur charges. Start a new chat after enabling it so the panel can declare `web.search` to Souz. The panel uses the first matching applied connection to call Polza with `web_search_options`. The model must return search annotations with source excerpts. The panel sends the excerpts back through the chat WebSocket for the agent to use. The provider may charge for this request. [Polza Chat Completions](https://github.com/polza-ai/docs/blob/main/gaidy/chat-completions.mdx#дополнительные-параметры)

Delivery channels are configured on the stand. The Kotlin evaluation suite supplies search and delivery fixtures inside its own harness. The inspector highlights requests for device tools when the panel has no tool for the action. [Model scenario tests](../backend/docs/agent-scenario-tests.md)

## Souz user settings API

| Settings | Effect | Editable in this panel |
| --- | --- | --- |
| `defaultModel` | Default chat model | Yes |
| `temperature` | Generation parameter, subject to model support | Model |
| `locale`, `timeZone` | Runtime locale and time zone | Yes |
| `systemPrompt` | Conversation system instruction | Yes |
| `enabledTools`, `mcp` | Allowed tools and owner-scoped MCP servers with enabled flag, description, URL and optional authorization profile | Tools and MCP |
| `requestTimeoutMillis`, `useFewShotExamples` | LLM request timeout and inclusion of tool call examples | Model and Tools |
| `streamingMessages`, `showToolEvents`, `intermediateMessages`, `narrateSteps` | Streaming, event visibility, intermediate messages and narration before tool calls | Messages. Streaming and tool events also require the corresponding server feature. |
| `interfaceLanguage` | Client interface preference stored by Souz | General |

Provider keys use their own API. Souz exposes personality parameters and revision as read-only settings, with edits through the `personality.update` Skill. Skill bundles are stored in the runtime sandbox. [Personality settings](../backend/docs/personality-settings.md) · [MCP](../backend/docs/mcp.md) · [Runtime skills](../sharedLogic/docs/runtime-sandbox-and-skills.md)
