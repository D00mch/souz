# OAuth lifecycle and concurrency

Skills share credentials per `(userId, provider)`. Authorization and reconnect links include both
the credential's granted scopes and the caller's required scopes. Durable requested-scope
tracking also includes overlapping authorizations, even after their pending states are consumed.
Tracking untouched before the active cutoff is ignored; consuming a valid state refreshes its
timestamp so an in-flight code exchange is included in that union.

`ensureAuthorized` reuses a live link covering the requested scopes without changing its state,
generation, expiry, or tracking timestamp. Force bypasses connection checks and link reuse.
Expiry equality is valid for pending states, but expired for access tokens.

Pending-state creation and consumption use one transaction each. Both lock requested-scope
tracking before touching the pending row. Reuse decisions and scope/generation updates must stay
inside that lock; splitting the transaction can invalidate links or introduce deadlocks.

MCP stores `mcp:<provider>:<serverId>:<normalized HTTPS URL>` in the provider column of all
three tables. Only the URL may contain colons. The callback validates the binding against the
catalog before exchange. Skill and plugin calls cannot select this namespace or MCP-only providers.

MCP authorization uses S256. Store only an encrypted verifier on the pending row and derive the
challenge from the returned row, including on link reuse. Consume the row on denial or exchange.
Keep provider descriptions and callback parameters out of diagnostics.

Credential upsert and deletion are single atomic SQL statements on autocommit connections outside refresh.
Generation rejects older authorizations; revision rejects stale refreshes at the same generation.
Provider-reported scopes cannot order writes because the token response may omit them.

Connection checks use actual token expiry. Proactive refresh applies the safety margin only when
a refresh token exists. Only `invalid_grant` clears that token and produces a reconnect outcome;
other provider errors propagate without changing stored credentials. Refresh locks the credential
row in PostgreSQL, rereads it and uses the winner if another backend has already rotated it.
Keep the lock through token exchange and storage in the same transaction. A revision check after
the exchange alone cannot prevent reuse of a single-use refresh token.

Validate HTTPS and the provider's exact host allowlist before attaching an access token.
`SkillOAuthValidationException` identifies invalid provider or URL inputs separately
from provider, transport and storage failures, allowing callers to classify validation correctly.
Caller headers cannot override authorization. Ktor takes content type from the request body's
metadata, so explicit content types belong on `TextContent`.

`ApiCallRequest.maxResponseBytes` optionally limits response bytes while streaming,
before charset decoding. A response exceeding the limit fails and closes its body,
including unfinished streams. Omission preserves the normal transport behavior.
Plugin adapters impose their own finite maximum before calling this gateway.

Keep the provider-neutral API, callback route, provider catalog, token payload format, and schema
compatible during internal refactors. Verify with:

```bash
./gradlew :skill-oauth-api:test :skill-oauth-impl:test
```

`SkillOAuthFlowTest` exercises real token exchange, encrypted persistence, and refresh through a
mock HTTP engine and PostgreSQL. Repository tests cover generation/revision rejection, link
reuse, scope widening, and concurrent creation/consumption without deadlock.
