# Remote MCP servers

Souz uses Streamable HTTP. Each execution snapshots one owner's enabled servers and owns their sessions. Check owner identity on discovery and invocation.

## Configuration

Trusted `GET /v1/me/settings` returns `settings.mcp`. In `PATCH /v1/me/settings`, supplying `mcp` replaces the map, omitting it preserves the map, and `"mcp": {}` clears it.

```json
{"mcp":{"calendar":{"enabled":true,"description":"Calendar events","url":"https://calendar.example.com/mcp"}}}
```

Use HTTP(S) URLs without credentials or fragments. Omit both `authProfile` and `oauthProvider` for open endpoints. Authenticated entries select exactly one mode. Legacy command-only entries are inert, and enabled legacy HTTP entries without a description use their ID. `enabledTools` governs compiled tools and JVM plugins independently. See [settings validation](../src/main/kotlin/ru/souz/backend/settings/service/McpSettings.kt) for ID, description, and count limits.

Set `MCP_PRIVATE_ENDPOINT_ALLOWLIST` in the backend environment to allow private destinations. It defaults to empty and accepts comma-separated full URLs. An allowlisted host accepts only the listed normalized URLs and trusts its DNS answers. See [Compose configuration](../../compose.yaml) and [destination policy](../../sharedLogic/src/main/kotlin/ru/souz/http/NetworkPolicy.kt).

### Delegated OAuth

The [provider catalog](../../skill-oauth-impl/src/main/resources/oauth-providers.json) binds each MCP provider to an exact HTTPS resource and fixed permissions. For [VkusVill](https://mcp.vkusvill.ru/), register the browser-reachable Souz `/oauth/callback` URI and grant `purchase_history.read offline_access`. Set `VKUSVILL_OAUTH_CLIENT_ID`, `VKUSVILL_OAUTH_CLIENT_SECRET`, `VKUSVILL_OAUTH_REDIRECT_URI` and the existing `SKILL_OAUTH_TOKEN_ENCRYPTION_KEY` (32 bytes in Base64) through the backend secret store.

Use the same candidate for trusted `POST /v1/me/settings/mcp/check` and `POST /v1/me/settings/mcp/authorize`.

```json
{"serverId":"store","server":{"enabled":true,"description":"Groceries","url":"https://mcp.vkusvill.ru/mcp","oauthProvider":"vkusvill"}}
```

1. Check the candidate. A mismatched OAuth provider or endpoint returns HTTP 400. A valid binding without a grant returns `AUTHORIZATION_REQUIRED` even if anonymous discovery is available.
2. On explicit sign-in, request `/authorize` and open the returned `authorizationUrl` in the owner's browser. The public callback consumes the state once. Keep the link and callback query private.
3. Check again and save the complete MCP map with the entry under its server ID. Neither endpoint saves settings or invokes a tool. Background discovery never starts consent.

Each grant belongs to the owner, provider, server ID and normalized endpoint. Disabling a connection stops calls. Reusing the same binding can reuse the grant. Operator-protected endpoints still require their matching profile.
Souz advertises `ConnectOAuthProvider` and `SafeApiCall` only when at least one configured provider supports Skills.

### Static Bearer profiles

Set `SOUZ_MCP_PROFILES_FILE` to a JSON file readable by the backend process. Each profile binds one owner, one server ID, and one exact normalized HTTPS URL. Set the token in the named backend environment variable using the deployment's secret store. The profile file contains the variable name.

```json
{
  "home-bearer": {
    "type": "bearer",
    "owner": "example-owner",
    "serverId": "home",
    "url": "https://home.example.com/mcp",
    "tokenEnv": "EXAMPLE_HOME_MCP_TOKEN",
    "shbe": {
      "accountId": "example-account",
      "tools": ["get_homes", "get_devices", "get_device_history", "get_device_timeseries"]
    }
  }
}
```

Include the matching ID, URL, and profile name in the owner's settings.

```json
{
  "mcp": {
    "home": {
      "enabled": true,
      "description": "Smart home",
      "url": "https://home.example.com/mcp",
      "authProfile": "home-bearer"
    }
  }
}
```

Souz applies the token only to requests to the bound HTTPS URL. A configured endpoint requires a matching profile. Souz rejects the corresponding HTTP URL. Missing credentials and mismatches fail before connecting. To rotate a token, update the deployment secret and restart the backend. To remove an owner's connection, omit the entry from the replacement `mcp` map and remove the operator profile when it is no longer needed.

Trusted `POST /v1/me/settings/mcp/check` accepts a `serverId` and a candidate `server` with the same fields as a settings entry. It validates the destination and profile, initializes an MCP session through the dedicated transport, and closes it. It returns an availability, authorization, access-denied, or connection-failure status without persisting the candidate or invoking tools. Disabled entries remain inert and can be saved before credentials are configured.

The optional `shbe` policy publishes the intersection of its configured tools and the remote tool list. It hides the `_user` input field and inserts the authorized account when calling a published tool. Treat the profile file and the route providing owner identity as trusted operator inputs.

## Discovery

The Skill classifier selects servers for preload under a shared deadline. Every enabled server remains explicitly discoverable, including after an empty selection or failed preload. The light route stays tool-free, and steering reuses the active catalogue.

- `LoadMcpTools(serverId, offset?, limit?)` returns `tools`, `totalTools`, and nullable `nextOffset`. Repeated loads reuse the session and cache successful empty listings.
- `GetSkillByName(skillId)` exposes the SDK-decoded schema. The SDK can omit root keywords such as `additionalProperties`. `RunSkillCommand` sends arguments to `tools/call` under the configured integration policy.
- `GetSkillsNamesByCategory` and `GetSkillsByCategory` page one filtered catalogue snapshot independently of the MCP tool cap. Both return `totalSkills` and nullable `nextOffset`. Detail pages retain per-entry errors and advance past oversized entries with guidance to use exact lookup.

All three paging tools take a nonnegative integer `offset` (default 0) and an integer `limit` from 1 to 50 (default 20). The response byte budget can shorten a page. Continue at `nextOffset` until it is `null`. See [paging validation and budget](../../sharedLogic/src/main/kotlin/ru/souz/tool/skills/SkillDiscoveryPage.kt).

The [MCP catalogue](../../sharedLogic/src/main/kotlin/ru/souz/mcp/McpToolCatalog.kt) publishes complete listings atomically for immediate lookup and invocation in the same execution. Failed listings leave the previous snapshot intact. Reserve `mcp.` IDs against file and client Skills, and `LoadMcpTools` against client declarations. Children receive only selected immutable tool snapshots without the loader.

## Transport and limits

Resolve OAuth credentials in the dedicated Ktor client before each send, including on an existing session. Match the normalized HTTPS resource, including path and query, before resolving a token. A missing grant stops the request.

Use the dedicated transport without proxies, redirects, or connection retries. Outside the operator allowlist, reject non-public literals and any DNS set containing a non-public answer. Accept only UTF-8 and identity encoding. Bound JSON and SSE bytes and nesting before SDK buffering. [Transport guards](../../sharedLogic/src/main/kotlin/ru/souz/http/RestrictedHttpClient.kt)

Reject duplicate tool names and repeated listing cursors. Bound each remote listing by time, page count, tool count, and metadata bytes. Across all servers, the execution budget counts the tools and metadata retained after integration policy filtering. See [MCP limits](../../sharedLogic/src/main/kotlin/ru/souz/mcp/McpLimits.kt).

## Results and cleanup

Preserve SDK result JSON, including `isError`. `mcp_timeout` and `mcp_request_failed` can leave the outcome unknown. Never replay tool calls automatically. Propagate cancellation and omit URLs, arguments, and remote errors from diagnostics.

After child cleanup, close sessions concurrently even on cancellation or failure. An OAuth session sends `DELETE` only with an unexpired access token and never starts a refresh during termination. Keep independent deadlines for protocol notifications and remote termination, then always close local session resources. The backend closes the borrowed transport after application work stops. See [session lifecycle](../../sharedLogic/src/main/kotlin/ru/souz/mcp/McpHttpSession.kt).

## Verification

Run `./gradlew :agent:test :sharedLogic:test :backend:test` with Docker. See the [MCP runtime tests](../../sharedLogic/src/test/kotlin/ru/souz/mcp) and [backend scenarios](../src/test/kotlin/ru/souz/backend/e2e/BackendMcpE2eTest.kt).
