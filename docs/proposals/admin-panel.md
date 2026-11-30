# Souz Admin Panel

Implementation plan for [#1016](https://github.com/D00mch/souz/issues/1016). The browser prototype uses fixtures, and the local pilot connects to Souz. Shared-stand access and expanded production telemetry are proposed.

## Component review

The [scenario workspace](admin-panel-demo/review.html) is the primary demo. It covers all ten interactions below. The [dataset concept](admin-panel-demo/dataset.html) remains a separate reference for bulk editing. Its sample history is independent of the scenario workspace.

To review the complete workflow, open the guide, copy Movie night, change the first message and scripted title, and launch with scripted replies. Inspect the player receipt, events, per-call measurements and saved configuration. Open Models, select that scenario, compare three models and check the batch. Select a model and open an attempt to inspect the evidence behind its result.

| Step | Interaction to review | What the reviewer can try |
| --- | --- | --- |
| 1 | Identify the Scenarios section. | Inspect the header at laptop and phone widths in RU and EN. |
| 2 | Choose a starter scenario. | Open the simple scenario picker, then preview an option by hover or keyboard. Move onto the description to read it, then choose an option or dismiss with Escape. At phone widths the description fits below the list. |
| 3 | Launch a scenario. | Inspect all conversation turns up to the first model call, then launch and follow the reply in the same chat. |
| 4 | Follow the conversation. | Read the transcript, answer a waiting question and inspect the resulting device action or receipt. |
| 5 | Inspect measurements. | Review total duration and individual LLM calls with their model, latency, token usage and estimated cost. |
| 6 | Manage runs. | Stop a run, reopen its partial evidence from personal history and repeat it. |
| 7 | Configure a workspace. | Switch interface language and select the model, Skill bundle and MCP profile for the active tester. |
| 8 | Create a personal scenario. | Copy a starter, change the input and run the new version. |
| 9 | Try the first-visit guide. | Use the tour to choose and run a case, then dismiss or replay it. |
| 10 | Compare models and optionally grade a trajectory. | Compare measurements across models first. Opt into checks and inspect the graded denominator and underlying evidence. |

The engineering milestones cover shared-stand identity and telemetry beyond the local pilot.

## Product and deployment

The [local pilot](../../admin-panel/README.md) runs beside Souz and PostgreSQL in Docker. The Scenarios workspace uses test users and settings backed by Souz. The panel loads the selected user’s models through bootstrap and runs scenario turns in a Souz chat. The run inspector displays real replies, durable execution events and reported token usage by turn. The shared-stand deployment described below is proposed.

A teammate should be able to select an agent scenario, run it, see the turns and actions, and inspect elapsed time, model calls, token usage and estimated cost where available. A saved execution remains useful without a grader. A later, optional review can compare a trajectory against expectations and explain a mismatch.

Keep the application in `admin-panel/` in the Souz repository, with its own dependency lockfile, tests, image, and optional Compose service. A single PR can then review a contract change alongside the panel that consumes it. Release and roll back the panel independently. Extract it into a separate repository if ownership or access requirements diverge, or if it becomes a client of several independently versioned products.

Use one web application that serves the UI and a small server. The server authenticates the stand user, establishes their test identity, checks run ownership, and operates the Souz HTTP and WebSocket clients. The browser only connects to the panel. This boundary matters because the public client socket trusts upstream identity and can address multiple owners. The server keeps the Souz connection alive when a browser tab closes. Give the panel its own database or schema and database role for preferences, run snapshots, observed events, and fixture receipts. Souz owns agent state and conversation execution. [Public client contract](../public-souz-contract/README.md) · [Trusted proxy](../../backend/docs/trusted-proxy.md)

This is a design choice for Souz. LangSmith Studio illustrates a web client operating through an agent protocol and offering chat and graph views. Langfuse illustrates one repository with separately packaged web and worker services. Phoenix illustrates the progression from inspecting one example to evaluating a versioned dataset. [LangSmith Studio](https://docs.langchain.com/langsmith/studio) · [Langfuse repository](https://github.com/langfuse/langfuse) · [Langfuse deployment](https://langfuse.com/self-hosting) · [Phoenix](https://github.com/Arize-ai/phoenix)

## Technology choice

The prototype and local pilot share HTML, CSS and JavaScript. The pilot uses Node.js to serve the UI and connect to Souz over HTTP and WebSocket. For a shared stand, consider React and TypeScript with Vite, a Fastify server with authentication, server-sent events for browser updates, and panel-owned PostgreSQL storage for run evidence. [Vite](https://vite.dev/guide/) · [Fastify with TypeScript](https://fastify.dev/docs/latest/Reference/TypeScript/)

The [interactive prototype](admin-panel-demo/review.html) runs entirely in the browser. The Settings page opens a second demo profile in another tab. Each profile keeps its copies, history, preferences and simulated environment in this browser. A personal scenario stores its starter, name, first message, scripted reply and revision. Each attempt captures that revision and the run environment. Skill selection records the ZIP filename. MCP presets, model responses, usage and prices are simulated. Interactive elapsed time includes actual waits. The matched-batch runner fast-forwards its simulated clock. The optional check compares the observed device or inbox action with the requested result. Results and raw event payloads are available on the corresponding attempt.

### Skill-switch conversations and delivery

Simple scenarios run independently. Compound mode starts with physician, train and theatre, in the order used by the Kotlin harness. The tester can add, remove or reorder steps, including personal copies and repeated steps. A launch freezes the ordered inputs and Moscow dates, appends all turns to one transcript and records one history entry. The physician segment includes the two seeded history messages. The scripted tester turns and manual reply suggestions use the same fixture text. Agent responses and example links are simulated. [Merged scenario fixture](https://github.com/D00mch/souz/blob/8745c7c5362cd3efe0254452da54ae2272fe7b99/backend/src/test/kotlin/ru/souz/agent/scenarios/ScenarioFixture.kt)

Without a configured delivery destination, the requested links appear in the chat. For an external destination, a tester can select Telegram or VK in Settings and supply an existing stand delivery hook URL and its bearer token. The token stays in memory in that tab. Bind the hook on the stand to the intended owner's linked recipient and configure its prompt to forward the payload's `text` unchanged. Telegram and VK bots connect separately via the public WebSocket API. The registered `public_client` provider resolves an owned chat ID. Bot credentials belong to the external bot service. [Backend registry](https://github.com/D00mch/souz/blob/8745c7c5362cd3efe0254452da54ae2272fe7b99/backend/src/main/kotlin/ru/souz/backend/app/BackendDiModule.kt) · [Channel provider](../../backend/src/main/kotlin/ru/souz/backend/channels/PublicClientChannelProvider.kt)

The tester can inspect the prepared payload and send it to the selected hook. An optional recipient-chat link opens Telegram or VK for a direct delivery check. The browser posts JSON to `/hooks/{hookId}` with a stable idempotency key per run and step. The stand must accept the panel origin and the Content-Type, Authorization and Idempotency-Key headers for cross-origin requests. A 200 or 202 with a receipt ID means the stand accepted the job. Check the destination conversation or the successful delivery tool event for delivery evidence. Comparisons generate chat results locally. [Stand hook configuration and receipt semantics](../../docs/hooks.md)

## Stand sign-in and personal workspaces

The proposed stand opens on **Sign in with your work account**. The panel redirects to the stand's configured OIDC identity provider. After the callback, the panel maps the verified issuer and subject to a tester and establishes a server session with a Secure, HttpOnly cookie. Returning testers open their own workspace. The profile menu shows the signed-in account, active stand, and sign-out. Confirm the provider and the team allowed to sign in before the shared pilot.

### Access from home and local testing

For the shared pilot, give invited testers an HTTPS panel URL reachable from a home browser, with an identity provider that accepts their account and personal device. The provider can be configured per deployment. Only the panel needs external ingress; the Souz API, databases and provider credentials stay on the internal network. Use the same authenticated identity at home and in the office so the tester sees the same runs. If the stand is VPN-only, its existing VPN is needed from home. A provider policy requiring a managed device still applies even over VPN. Verify the actual network and device policy with a home-browser sign-in before declaring remote access ready.

The local pilot listens on loopback and uses configured tester identities and a local Souz instance. The standalone prototype uses fixture responses. To exercise a real model, configure a provider connection on the local backend. Shared-stand access requires its own authenticated access path.

Run the browser demo from the repository root with `python -m http.server 8080 --bind 127.0.0.1 --directory docs/proposals/admin-panel-demo`. Open `http://127.0.0.1:8080/` and use Settings to open the other demo profile. History belongs to that browser and origin.

### Workspace isolation

Keep one independently provisioned Souz owner UUID for each tester, stand and mutable environment. The panel resolves that mapping from the authenticated session for every HTTP operation, browser stream, and backend WebSocket subscription. Scope run IDs, event replay, receipts, user-authored datasets and model aggregates to that workspace. Keep the proxy credential and provider/MCP credentials server-side. The client may request a permitted model by name. A model choice changes a single run or a personal default; the stand's shared model credentials stay with its operator. [Trusted-proxy boundary](../../backend/docs/trusted-proxy.md) · [MCP ownership](../../backend/docs/mcp.md)

Everyone starts with the same versioned scenario templates and approved starter Skills. Copying a scenario creates a private editable revision. For personal Skill bundles, store an approved archive as an immutable version, record its digest, and provision it only into its intended sandbox. Capture the model request, scenario revision, Skill version and MCP profile revision at launch. If a second run needs different owner-scoped state while the first is active, provision a separate owner or defer that change until the current run releases the environment. A snapshot alone cannot isolate a mutable backend resource.

Pilot acceptance: two staff accounts run the same starter simultaneously with different models. Their results, history, statistics and settings are independent, including after refresh. A direct link to the other account's run reveals no data. At the Skill milestone, repeat with different archive digests and MCP configurations and verify each run receives its own versions.

## Interface language

Author the starter conversations and their scripted replies in Russian. In the live stand pilot send the tester's turns to Souz and present the actual assistant replies and tool activity. Set the scenario locale to Russian independently of the interface, request Russian replies in its instructions, and check the observed language in pilot acceptance. Keep user input, proper names, and stored transcripts verbatim.

Offer RU and EN in workspace Settings. Default to the browser language when supported, and persist an explicit choice. Translate actions, guidance, scenario catalog labels, inspection tabs, time and number formats, and statistics. Preserve authored prompts, transcripts, feedback, raw trace payloads, and custom scenario names verbatim. UI language and the language used to test the agent are independent.

## First session

1. Sign in to one configured stand. Open Scenarios and choose a case. Inspect the seeded conversation and starting request in the chat.
2. Run an example interactively or replay its scripted turns. Open its measurements to inspect time, model calls and usage.
3. Run each scenario in a new chat. Group its turns and their Souz thread IDs under one panel run ID. For the film scenario, the panel acts as a device. It declares the client tools, shows the agent's question, and returns the user's answer as a tool result. The tester names a specific film to open. The simulated player records the received title and call count, giving the scenario a check independent of the assistant's wording. The existing protocol example covers these exchanges. [Client exchange](../public-souz-contract/examples/happy-path.jsonl)
4. Show the conversation, elapsed time, and current action. Keep **Execution** and **Scenario checks** separate. A completed answer can still fail the check that the requested film reached the player. Expanding that check reveals the received title and the tool call that produced it. Show a pending question, cancellation, a provider error, and missing evidence as distinct outcomes.
5. Offer Stop, reopen from **My runs**, and **Run again**. Save the scenario revision, resolved inputs, sent turns, requested model, stand and fixture versions when known, and observed results. A repeat creates a fresh chat from the snapshot. Show changed dependencies when an exact fixture version is unavailable. Free edits to the task that invalidate its checks produce an exploratory run.

## Inputs, identity, and evidence

| Scope | First release | Later |
| --- | --- | --- |
| Stand | One configured Souz URL, sign-in, available models, fixture capabilities and readiness. Server-managed credentials. | Named stands and capability checks per stand. |
| Person | Preferred model or stand default, default inspector visibility, private run history. | Saved profiles, text size, density, and explicit sharing. |
| Run | Starting message, scenario parameters, model selection. Snapshot the resolved date and time zone when dates enter a scenario. | Versioned Skill and integration profiles, sets of input values, and model comparison. |

Read models and access from bootstrap. Preserve automatic routing by omitting the model override for the stand default. An explicit model belongs in the submit metadata. Keep the requested model distinct from an effective model reported by Souz. The WS also accepts locale and time zone. Remote MCP configuration and enabled tools belong to the Souz owner. Use separate test owners for independently mutable profiles. Fixture runs that depend on clean memory or device inventory need isolated, provisioned identities. A fresh chat resets conversation history while owner-scoped resources persist. Start with a known fixture profile on the stand. Later, let people select approved MCP configurations within their profile. [Model selection](../../backend/docs/named-llm-connections.md) · [MCP settings](../../backend/docs/mcp.md) · [Client tool catalog](../public-souz-contract/README.md#client-tool-catalogue)

Build the timeline from evidence. The public socket delivers terminal events, live assistant progress when available, and live client tool requests. The panel can retain its own observations and fixture receipts. Resume durable events using the saved cursor, deduplicate them by chat and sequence, and flag gaps in live coverage after a disconnect. A browser refresh must never resubmit a turn or repeat a device action. The trusted HTTP event feed can replay stored events, but the backend emits internal tool events differently for public and proxy executions. Verify coverage on the chosen submission path before promising internal Skill calls, per-model timings, or token counts. If a specific missing field blocks diagnosis, propose an owner-scoped read API separately. [Replay rules](../public-souz-contract/README.md#subscriptions-and-reconnect) · [Runtime event sink](../../backend/src/main/kotlin/ru/souz/backend/agent/runtime/BackendAgentRuntimeEventSink.kt) · [HTTP event feed](../../backend/src/main/kotlin/ru/souz/backend/http/routes/EventRoutes.kt)

## Measuring executions and comparing models

Keep the dataset compact. Selecting an example opens **LLM calls** with one row per provider attempt: turn, call number, purpose, actual model, duration, input tokens, cached input, output tokens, completion or provider error, and estimated cost. Show scenario wall time alongside summed call time. Human waits and tools contribute to wall time, and provider calls can overlap. Missing measurements display as a dash. Store a reported zero as zero.

The harness in [PR #1058](https://github.com/D00mch/souz/pull/1058) already writes JSONL records of type `run`, `scenario`, and `summary`. The run header includes the selected model, provider, revision, scenario version and Skill archive hash. A trial records its duration, assertions, turn evidence, and `calls[]`; each call can include `responseModel`, `durationMs`, nullable usage, and provider status. Use a sanitized report as the first verified data source for the inspector. Import idempotently by report run ID, scenario, repeat, and call number. Preserve partial reports and provenance. A separate owner-scoped backend contract is needed to obtain equivalent per-attempt measurements for live public-client runs. [JSONL writer](https://github.com/D00mch/souz/blob/18cf05fd45ee72ea2b19bb5ab3244c18111dce26/backend/src/test/kotlin/ru/souz/agent/scenarios/ScenarioEvaluationReport.kt) · [Call fields](https://github.com/D00mch/souz/blob/18cf05fd45ee72ea2b19bb5ab3244c18111dce26/backend/src/test/kotlin/ru/souz/agent/scenarios/ScenarioWireCapture.kt)

**Models** defaults to all-time history within the viewer's workspace and supports a scenario filter. Sort by model, number of attempts, scenario coverage, success rate, latency, tokens, or estimated cost. Open a model to inspect the runs behind its numbers. Switch to a matched batch when choosing a model: freeze the same examples and revisions, prompt, grader, fixtures, and repeat count for each candidate. Human feedback and individual assertion counts are separate from the scenario verdict. Group runs by resolved execution model or routing profile; retain the actual provider model on each call, including fallbacks. Keep mixed or unknown identities explicit.

| Metric | Definition |
| --- | --- |
| Success rate | Passed attempts divided by attempts with a pass/fail grade. Display the numerator, denominator, total attempts, and distinct scenarios. A cancelled, errored, pending, or ungraded attempt remains visible by status. Show operational failures separately when selecting a model. Repeats count once each; grading the same attempt again updates its current verdict. |
| Timing | Mean reported provider-call duration and median elapsed time of completed scenario runs. Show call count, and how many attempts supplied call records. Summed tokens include all observed provider attempts, including retries. |
| Estimated cost | Snapshot a versioned price schedule per provider, actual model, currency, and effective date. For a schedule with input, cached-input and output rates per million, compute `((input - cached) × inputRate + cached × cachedRate + output × outputRate) / 1,000,000`. Cached input is a subset of input. Preserve provider-specific billing dimensions. Unknown usage or an unsupported price schedule gives an unavailable estimate. |
| Cost and token comparison | Average full-run costs and token counts over completed attempts with complete measurements. Record coverage and make partial measurements available at call level. In production keep observed spend on retries, stopped runs, and provider errors available for cost accounting. Demo prices are fictional USD rates. |

Keep simulated fixtures in their own data source. Production statistics default to real stand runs. Imported harness reports and live runs can be inspected separately even when they name the same model.

## First-visit guidance

Ship a short, skippable spotlight tour with the first shared-stand pilot. Anchor it to the scenario picker, launch controls, personal copy action, history and model statistics. Support keyboard navigation, Escape, mobile placement, and restart from **Tour**. On the stand persist completion or dismissal per user. In the prototype this preference lives in browser storage.

## Delivery plan

| Milestone | Scope and acceptance |
| --- | --- |
| 1. Browser pilot | One independently deployed panel on a shared stand, compact dataset, personal history, first-visit guide and starter scenario copies. Two different users can run a case without API tools. Each can stop, refresh, reopen, and repeat it. A test player records the selected film. The received title and elapsed time are available in the saved run. |
| 2. Multi-turn Skill scenarios | Port the doctor case first, then train and theatre. Version the Skill bundle and controlled search data, provision the test sandbox, and provide a receiving test channel. For doctor, seed the back-pain conversation, find five physicians, require a fresh search capped at RUB 2,500 with exactly two matches, and require one delivery containing both eligible links only after the user asks. The run exposes the search and inbox receipts. These can later supply evidence for optional checks. |
| 3. Authoring and shared scenarios | Extract the working cases into a shared, versioned scenario format with initial history, turns, typed parameters, fixture requirements, and expected observations. Where practical, give the Kotlin suite and panel runner the same case data. Let an analyst copy a case, change a parameter and expectation, validate it, and publish a revision. Existing runs retain their snapshots. |
| 4. Comparison and diagnosis | Import a #1058 JSONL twice with identical counts; verify one trial's call times and token totals against the harness HTML. Then replay a frozen dataset across two real profiles. The sortable all-time and matched-batch views show counts, verdicts, latency, usage coverage, and versioned cost estimates. Add live call instrumentation once its contract is agreed. |

[PR #1058](https://github.com/D00mch/souz/pull/1058) contains a ZIP of 31 Skills. The test supplies its search executor, Telegram receiver, and assertions in Kotlin. Deploying corresponding stand fixtures is part of milestone 2. The archive is a source of Skills, and the scenario definition specifies how to exercise them. Reuse the report's turn-level presentation and received-message evidence. [Fixture implementation](https://github.com/D00mch/souz/blob/18cf05fd45ee72ea2b19bb5ab3244c18111dce26/backend/src/test/kotlin/ru/souz/agent/scenarios/ScenarioFixture.kt) · [Read-only Skill inventory](../../sharedLogic/docs/runtime-sandbox-and-skills.md)

## Interaction design to discuss

The reference is the OpenAI Datasets editor. Use the compact dataset row as a reference for scenario selection. Keep the picker, conversation and launch controls on the main screen. The pre-launch transcript shows the first step’s seeded history and starting request. Later steps appear as the run advances. The adjacent run inspector shows the result, events, LLM calls and the settings captured at launch as results arrive. It moves below the chat at narrow widths. Use the left navigation to switch between Scenarios, Statistics, History and Settings. The question mark in the header opens the guide. Selecting a saved run opens its conversation and inspector. Trajectory grading is an optional follow-up. For Souz, the observed output can be a device action or a delivery receipt. A completed conversation can therefore receive a failing grade. [OpenAI Datasets guide](https://developers.openai.com/api/docs/guides/evaluation-getting-started?api-mode=responses)

Promptfoo's evaluation matrix places the pass count next to the percentage; its comparison report breaks results down by category. Souz uses the same two ideas for agent scenarios and exposes prices and per-call measurements in the relevant drill-down. [Evaluation matrix](https://www.promptfoo.dev/docs/intro/) · [Model comparison](https://www.promptfoo.dev/model-security/)

## First implementation session

1. Create the independently buildable `admin-panel/` application and optional Compose service. Confirm the stand identity source and provision two isolated test users. Deliver a protected URL with the scenario table.
2. Connect one movie example end to end. Create a chat, submit input, respond to the live tool request from the test device, and persist the terminal status and receipt. Show the actual received title and measured duration to the tester.
3. Repeat the example, disconnect and reconnect mid-run, and open history as the other user. Verify one attempt per launch, one device action per tool call, and owner-scoped visibility. This is the first milestone to demo.
4. Use the first sanitized #1058 report to map and validate the telemetry fields before agreeing any new live API. Keep the richer multi-model comparison, price schedule administration, and remaining fixtures as separately reviewable work.
