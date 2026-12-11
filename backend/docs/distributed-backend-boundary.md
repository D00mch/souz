# Distributed backend boundary

## Invariant

[PostgreSQL enforces one active execution per chat](../src/main/resources/db/migration/V4__stage12_option_rename.sql). Only the [Client-Souz public WebSocket thread path](public-client-websocket.md#invariant) has distributed-safe execution ownership. Route active-thread submits, tool results, and cancellation to the runtime owner. A local runtime miss on a still-active thread means unavailable. The owner renews its durable lease and holds live waiters in its process. Cross-channel tool callers and target subscriptions must share that process. Threadless history append can commit on any replica without consulting the live registry.

Run [thread recovery](../src/main/kotlin/ru/souz/backend/client/ClientThreadRecoveryService.kt) before accepting connections and periodically thereafter. Fail expired public leases and persist any missing terminal `thread.failed` events.

Ordinary trusted-proxy HTTP executions and [scheduled-task occurrences](scheduled-tasks.md) have process-local runtimes without renewable execution leases. [Job claims](../../job-impl/docs/job-ownership.md), [hook receipts](hooks.md), and [JVM plugin leases and pins](jvm-plugins.md) protect only the jobs, receipts, and invocations they own.

Flyway V32 moves the legacy Codex preferences into one `codex_oauth_state` row and decrypts existing values once with `SOUZ_MASTER_KEY`. The row stores tokens in plaintext and represents a rejected deployment refresh token by its SHA-256 fingerprint. Database access and backups grant access to the tokens. Each ordinary provider attempt reads its credentials once. Rotation replaces the row atomically. Absent fields use `CODEX_ACCESS_TOKEN`, `CODEX_REFRESH_TOKEN`, `CODEX_ACCOUNT_ID` and `CODEX_EXPIRES_AT` from deployment configuration. Stop the old backend before upgrading so it cannot rotate tokens against the old schema.

Enable server-managed Codex OAuth on one process only. A terminal refresh rejection suppresses deployment credentials until the configured refresh token changes. Replace the access token, refresh token, account ID, and expiry together before restarting.

## Why it is fragile

If a process-local ordinary execution is stranded in `queued`, `running`, or `cancelling`, later chat turns can be rejected as active-execution conflicts even though no runtime job exists. Treating all active statuses as crashed work is also unsafe because `waiting_option` intentionally outlives the runtime job while waiting for user input.

## Safe-change guidance

- Keep `waiting_option` separate from owned runtime work. Clear any runtime lease when entering `waiting_option`, and acquire a fresh lease when an option continuation resumes.
- Use a shared ownership model when extending recovery. In multi-replica deployments, fail an ordinary execution on startup only when ownership proves it was abandoned.
- Multi-replica Codex OAuth requires database-coordinated refresh that serializes refresh across processes and rereads credentials under that lock.

## Verification

Run `./gradlew :backend:test` with Docker. Use the [public WebSocket tests](../src/test/kotlin/ru/souz/backend/e2e/BackendPublicWebSocketE2eTest.kt) and [finalization tests](../src/test/kotlin/ru/souz/backend/e2e/BackendExecutionFinalizationE2eTest.kt) for owner routing, expired leases, cancellation races and option resume. Changes to ordinary recovery must cover HTTP-triggered crashes. Verify concurrent refresh before deploying server-managed Codex across replicas.
