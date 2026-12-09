# Workspace hook admission and recovery

See the [operator guide](../../docs/hooks.md) for configuration, HTTP behavior, and limits.

## Ownership and admission

Resolve owners from the host allowlist and workspace. Match DOCKER definitions to the workspace owner. For trusted LOCAL files, filter readable foreign-owner definitions before validating other fields. Fail closed on invalid auth or conflicting IDs. Keep YAML, credentials, and payloads out of logs. [Definition loading](../src/main/kotlin/ru/souz/backend/hooks/HookDefinitions.kt)

Authorize before admitting a receipt or initializing agent, Skill, or OAuth work. Check Bearer auth before taking an intake slot. Bound verifier I/O and share intake permits per configured owner across reloads. Release permits on completion or cancellation. Run trusted verifier snapshots in the owner's sandbox, keep request data out of shell commands, and clean up temporary files on completion or cancellation. Use the verified event ID and recheck the loaded definition after verification. [Verifier](../src/main/kotlin/ru/souz/backend/hooks/HookVerifier.kt)

Serialize deduplication and quota checks per owner. Count active receipts against the hook queue limit and new receipts against the owner's UTC daily limit. Commit each new receipt with its hidden chat before acknowledging. Duplicates reuse the existing receipt and chat. Use the receipt ID as the execution ID and the sole basis for hook recovery and budgets. [Receipt and quota transactions](../src/main/kotlin/ru/souz/backend/hooks/HookStore.kt)

For Bearer multipart, check the receipt and quota before uploading. Repeat admission under the owner lock and validate file ownership and availability in the receipt transaction. Store file references in part order so dispatch and recovery use the same [attachment path](attachments.md). An accepted retry returns its receipt even after file expiry. Files saved before a rejected admission follow normal storage retention.

## Execution and recovery

Scheduled tasks use the internal trigger. `HookStore` saves their admission receipts in `scheduled_hook_receipts`, keyed by execution ID. The job worker owns retries and uses scheduled-task quotas and capacity. Webhook recovery, receipt lookup, and quotas apply only to workspace webhooks. [Scheduled tasks](scheduled-tasks.md)

Run hooks in one backend process and serialize dispatch per hook. Check the saved owner and revision before dispatch. Initial turns and option continuations share execution capacity and timeouts. `waiting_option` releases capacity while keeping the receipt running and its queue position and budget intact. [Dispatch and recovery](../src/main/kotlin/ru/souz/backend/hooks/HookService.kt)

Recovery resumes pending receipts and preserves `waiting_option`. Fail interrupted receipt-linked work without replaying uncertain effects. Persist or repair the terminal event before finishing its receipt, including when the execution state is already terminal. [Execution finalization](../src/main/kotlin/ru/souz/backend/execution/service/AgentExecutionService.kt) · [Recovery scope](distributed-backend-boundary.md)

Apply hook provider quotas to webhook receipt executions. Acquire provider capacity before reserving an attempt and hold it through the full call, including stream collection. Reserve the per-event and per-owner UTC daily budgets together before each attempt, including retries, nested tools, and continuations. If either quota rejects the reservation, charge neither. Limit serialized control JSON to 128 KiB. Prepared PNG, JPEG and WebP data URLs share a 14,000,000-byte budget per request, including their prefixes. Count the ASCII URLs in the format supplied by vision preparation. Preserve lower request output limits when applying the hook cap. [Provider budget](../src/main/kotlin/ru/souz/backend/hooks/HookLlmBudget.kt)

## Verification

For runtime changes, run `./gradlew :backend:test --tests '*HookVerifierTest' --tests '*BackendHooksE2eTest' --tests '*HookLlmBudgetTest'` with local Python and Docker. Run the backend suite for lifecycle or provider integration changes.
