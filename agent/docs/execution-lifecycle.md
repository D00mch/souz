# Execution lifecycle

## Invariant

The [execution kernel](../src/main/kotlin/ru/souz/agent/AgentExecutionKernel.kt) isolates each execution and normalizes unsupported persisted agent IDs to `SKILLS_GRAPH`. The host owns durable execution state.

Hosts using `agentDiModule` with the desktop facade bind [GraphSessionRepository](../src/main/kotlin/ru/souz/agent/session/GraphSessionRepository.kt) explicitly. Desktop supplies its SQLite adapter; backend owns execution persistence independently.

The desktop [facade](../src/main/kotlin/ru/souz/agent/AgentFacade.kt) owns one conversation and one active execution. Starting a turn or changing agent/context cancels that execution; settings setters must not run concurrently with it. Keep cancellation, generation capture, session start and finish in one lifecycle. Update context only from the current execution and restore base invocation metadata after per-call overrides. Session callbacks are thread-safe but trace only one task. Concurrent callers need separate kernels, graphs and session state.

Mid-run input uses the open controller rather than starting another facade task. A closed or sealed run rejects submission. Preserve classic turn ordering: history, memory recall, direct-tool classification, Skill inventory/core tools, desktop MCP, host context, then the model. The Skills graph omits direct classification and desktop MCP injection.

### Model routing

Jev selects simple when `simple >= 0.90` and `needs_capability <= 0.10` in the same classification request. The capability question considers every part of a mixed request. Attachments and oversized current requests go directly to complex. Classifier failure uses the turn's configured model. Complex and fallback routes retain core tools, and the selected provider and model become the defaults for later calls and children.

The simple model receives no tools. Souz starts its complete-response request alongside classification when the prepared input fits. Otherwise the selected model can compact the completed history first. A structured call, tool-call finish reason or opening DSML call tag in **any choice** discards the entire light response. The complex model then gets the original input and tools. With client streaming enabled, a validated light answer emits one delta. Complex and fallback answers stream normally. [Model calls](../src/main/kotlin/ru/souz/agent/nodes/NodesLLM.kt)

Escalation and provider retries share one completed compaction per input revision. A complex request that still exceeds the budget returns a context-budget error. [Request preparation and compaction](skills-oriented-graph.md#context-budget-and-compaction)

Classification receives bounded, untrusted capability hints from the filtered inventory without schemas or additional discovery. Treat earlier dialogue as reference and keep the current request separate. [Jev](../../sharedLogic/src/commonJvmMain/kotlin/ru/souz/llms/runtime/JevClassifier.kt)

A validated simple response suppresses `InitialWait` for the execution. Other routes, including escalation, can emit it once before the model call with the classifier's category when available. The host owns [best-effort waiting delivery](../../backend/docs/execution-openapi-and-events.md#live-and-replayed-events).

## Why this is fragile

Publishing input before durable commit can put unsaved history in the model context. Sealing while a reservation is pending can lose committed input. A superseded response can leak text or start tools unless the controller governs response acceptance and stream revisions.

## Safe changes

- Reserve the open [active-run mailbox](../src/main/kotlin/ru/souz/agent/runtime/ActiveRunInputController.kt) before committing. Run the producer outside the mailbox lock. Publish only after commit, bundling durable history in stored role order with the execute input that claims it. Protect accepted commits through batch construction, publication and reservation release. Release failed reservations and propagate cancellation after cleanup. Keep explicit controller closure serialized before graph cancellation.
- Keep LLM responses provisional until the controller accepts the tool batch or seals for finalization. [Steering](../src/main/kotlin/ru/souz/agent/nodes/SteerableChatNode.kt) cancels only the superseded model attempt and replans from its input context. Started tools finish before queued input returns directly to the LLM. Parent and provider cancellation still propagate.
- Advance the revision on each accepted continuation. Tag chunks with the revision captured before the attempt starts and discard older revisions at consumption. Emit ordered, nonblank assistant blocks only after tool-batch acceptance and before execution. Preserve whitespace and exclude reasoning and final answers.
- Restrict graph retries to provider nodes handling `LLMException`. Keep compaction inside request preparation and preserve consumed input across retries. Retrying a tool batch or its coordination can replay side effects. [Tool telemetry](../src/main/kotlin/ru/souz/agent/runtime/AgentToolExecutor.kt) records one completion with the typed failure even if cancellation interrupts event delivery.
- Run [memory recall](../src/main/kotlin/ru/souz/agent/nodes/NodesMemory.kt) after history input and before Skill inventory and host context enrichment. Clear structurally marked recall even when automatic recall is disabled or fails. Explicit memory tools and capture remain independent of that flag. Snapshot the accepted exchange at graph finalization and schedule asynchronous capture only after finalization succeeds. Capture failures stay isolated from the returned turn.
- Register completed-turn capture before finalization returns; yield before serialization or IO so capture stays asynchronous and owner deletion can account for pending work.
- Classify against the same filtered, nonempty categories used in the prompt. A null confidence is a completed provider decision; numeric confidence retains LLM/regex agreement handling. Empty selections and `HELP` retain the all-tools fallback. Remote category failures get two attempts before fallback. Keep tool arguments and results out of Jev classifier payloads. [Classification](../src/main/kotlin/ru/souz/agent/nodes/NodesClassification.kt)

## Verification

Run `./gradlew :agent:test` for runtime changes. See [mailbox tests](../src/test/kotlin/ru/souz/agent/runtime/ActiveRunInputControllerTest.kt), [model and steering tests](../src/test/kotlin/ru/souz/agent/nodes/NodesLLMTest.kt), [memory tests](../src/test/kotlin/ru/souz/agent/nodes/NodesMemoryTest.kt), and [kernel isolation tests](../src/test/kotlin/ru/souz/agent/AgentExecutionKernelFactoryTest.kt).
