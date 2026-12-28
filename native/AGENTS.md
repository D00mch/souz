# Native local runtime

Before changing this module, read the relevant pain-point topics below.

## Purpose and boundaries

- `:native` owns the JVM local-model provider, model/asset lifecycle, prompt rendering, strict tool output handling, and the thin `llama.cpp` bridge.
- It depends on `:llms` for shared contracts. Keep UI, host DI, and desktop packaging orchestration outside this module.
- Bridge sources and tracked macOS and Windows x64 bridge resources belong here. The desktop build consumes the packaged resources.

## Invariants

- Keep vendor checkouts and bridge build directories untracked. Rebuild tracked bridge binaries through the canonical script.
- Treat the main model, linked embeddings model, and any required multimodal projector as one readiness/download set.
- Preserve an explicitly configured context size across model profiles. Reserve completion space from actual token counts; multimodal requests must use the `mtmd` prompt/image count.
- Keep Metal residency disabled by default on macOS; opt back in only through the documented debugging override.

- Serialize native request preparation, model use and cancellation cleanup through one request mutex. Join bridge work before releasing a cancelled request so it cannot unload a sibling's model or cancel a sibling's generation. See [model ownership](docs/model-assets-and-context-budget.md#request-ownership).

## Pain points

- [Bridge build and packaging](docs/bridge-build-and-packaging.md) — vendor sources, local patches, ABI synchronization, packaged binaries, and Metal defaults.
- [Model assets and context budget](docs/model-assets-and-context-budget.md) — linked downloads, projector resolution, embeddings formatting, and multimodal token accounting.

Add a focused topic under `docs/` only for a lasting, non-obvious constraint and link it here. Keep each topic current-state and operational.

## Verification

For Kotlin runtime changes:

```bash
./gradlew :native:test
```

For bridge source or ABI changes, rebuild the packaged binaries for each affected platform:

```bash
desktopApp/src/main/resources/scripts/build-llama-bridge.sh
```
