# Souz admin panel

- Keep browser assets in `public/` and the Node.js HTTP and WebSocket code in `server/`. Keep proxy credentials and deployment state outside the public directory.
- Use the [public Souz contract](../docs/public-souz-contract/README.md) for backend behavior. Use the same scenario catalog for the picker, history and statistics.
- Reuse existing controls, theme tokens and translation helpers. When changing the UI, check RU and EN, all three themes, and narrow and wide layouts. Check that long content wraps or scrolls within its own area.
- Use the [local setup guide](README.md) for Compose and test identities.

## Pain points

- [Souz integration](docs/souz-integration.md) — chat threads, inspector data sources and configuration readiness.

## Verification

From the repository root, syntax-check the scripts and run the panel tests with Node.js 24.

```bash
for file in admin-panel/server/*.mjs admin-panel/public/js/*.js; do
  node --check "$file" || exit
done
node --test admin-panel/test/*.test.mjs
```

For changes to the execution path, send a chat message, cancel a turn and run both train scenarios. Reopen a saved chat and a run from History and inspect the resulting statistics. For changes to startup or asset paths, render the merged Compose configuration and open the panel through its Node.js server.
