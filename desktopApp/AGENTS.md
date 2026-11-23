# Desktop App

`:desktopApp` is the runnable Compose Desktop host. It owns process lifecycle and DI composition, OS integrations, desktop-only tools and services, desktop persistence adapters, and packaging resources.

Before changing this module, read the relevant pain-point topics below.

## Boundaries

- Keep screens, ViewModels, UI host-port contracts, and UI tests in `:sharedUI`; keep portable runtime logic in `:sharedLogic`.
- Keep the desktop composition root and lifecycle ownership here. Platform services may implement shared contracts, but shared modules must not depend on desktop implementations.
- OS-bound browser, mail, calendar, automation, audio, native-key, indexing, and Telegram integrations belong here.
- Bind an OS-bound integration only on the host OS it supports. A tool category without an implementation for the current OS stays out of the desktop tool catalog instead of failing at call time.
- Desktop-only persistence belongs here when shared layers depend only on its contracts.
- Preserve the build's native-resource preparation, signing, and distribution boundaries when changing packaged resources.

## Pain points

- [Telegram runtime and tool safety](docs/telegram-runtime-and-tool-safety.md) — authorization readiness, cache semantics, selection UX, attachments, and SafeMode.
- [Clipboard transactions](docs/clipboard-transactions.md) — shared ownership and cancellation of native copy/paste tools.
- [Microsoft account on Windows](docs/windows-microsoft-integration.md) — setup, sign-in, and Outlook and Sticky Notes integration.
- [Calendar and Notes](docs/calendar-and-notes.md) — background automation, EventKit access, launch triggers, and packaged smoke checks.
- [Process shutdown](docs/process-shutdown.md) — cancel-and-join ordering, shared completion, and resource failure aggregation.
- [Windows offline speech](docs/windows-offline-speech.md) — engine, model installation, and process ownership.
- [Audio recording](docs/audio-recording.md) — native capture, session publication, and lifecycle locking.
- [State retention](docs/state-retention.md) — desktop cleanup cadence, file ages, and deletion boundaries.
- [Agent scenario tests](docs/agent-scenario-tests.md) — deterministic fixtures, completion checks, and live provider runs.
- [Release shrinking](docs/release-shrinking.md) — macOS icon shrinking, packaged classpath checks, and size comparison.

Add a focused topic under `docs/` only for a lasting, non-obvious constraint and link it here. Keep each topic current-state and operational.

## Verification

- Run the app: `./gradlew :desktopApp:run`
- Run host/tool/service tests: `./gradlew :desktopApp:test`
- Build a release distribution: `./gradlew :desktopApp:createReleaseDistributable`
- Verify macOS release shrinking: `./gradlew :desktopApp:verifyMacReleaseShrinking`
