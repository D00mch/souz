# Trusted proxy

## Invariant

Protected `/v1/` routes derive identity from the proxy-managed `X-Souz-Proxy-Auth` and `X-User-Id` headers. The [request identity plugin](../src/main/kotlin/ru/souz/backend/security/RequestIdentity.kt) checks the configured proxy secret, validates the opaque user ID, and provisions the user before route logic runs. Public root, health, readiness, and documentation routes require no headers.

## Why it is fragile

Body-provided identities create an alternate authority path on protected routes. Keep their use inside the [public client identity boundary](public-client-websocket.md#invariant).

## Safe-change guidance

- Apply trusted ownership checks to every user resource, including nested resources. Scope sandbox access and file-backed Skill discovery and execution by `ToolInvocationMeta.userId` alone.
- Follow the [backend catalogue rules](../../sharedLogic/docs/tool-catalog-composition.md#backend-composition) when exposing or saving tool selections.
- Codex uses a server-managed login. The per-user provider-key endpoint rejects `codex`. Protect database and backup access because the [Codex OAuth row](distributed-backend-boundary.md#invariant) contains plaintext credentials.
- Document both proxy headers as jointly required OpenAPI security schemes for protected operations. Keep `POST /v1/chats` unsecured in OpenAPI and maintain WebSocket schemas in the public contract.

## Verification

Run `./gradlew :backend:test` with Docker. See [request identity](../src/test/kotlin/ru/souz/backend/security/RequestIdentityTest.kt), [resource ownership](../src/test/kotlin/ru/souz/backend/e2e/BackendOwnershipE2eTest.kt), and [OpenAPI security](../src/test/kotlin/ru/souz/backend/e2e/BackendCompositionE2eTest.kt) tests. Follow [public WebSocket verification](public-client-websocket.md#verification) for public identity and routing.
