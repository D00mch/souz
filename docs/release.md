# Release

Release-specific notes moved from `AGENTS.md`.

## macOS Packaging and Signing

- macOS JNI/native binaries for packaged app resources are bundled from `desktopApp/src/main/resources/common` (`darwin-arm64`, `darwin-x64`, plus top-level `libsqlitejdbc.dylib`); the llama bridge source binaries now live in `native/src/main/resources/darwin-*` and are mirrored into the app bundle during packaging.
- macOS `.dylib` and `.jnilib` files are excluded from the `desktopApp` jar and shipped as standalone app resources so Developer ID signing can timestamp them before notarization.
- macOS signing config is split by build mode: App Store builds (`-PmacOsAppStoreRelease=true`) use provisioning profiles + sandbox entitlements, while Developer ID DMG builds use non-App-Store entitlements and do not embed provisioning profiles.
- App Store sandbox entitlements include Calendar access + Downloads and user-selected file access, and runtime Info.plist adds calendar privacy usage descriptions; sandbox builds also degrade voice hotkey behavior gracefully when global input monitoring is unavailable (microphone-button voice input still works). `FilesToolUtil` also maps `~` to the real user home under sandbox (instead of container home), so `~/Downloads` resolves to the actual Downloads folder.
- macOS runtime image explicitly includes `java.net.http` so release app bundles contain `java.net.http.HttpClient` used by Telegram service startup.
- Homebrew distribution is documented in `docs/homebrew.md`.

## Windows Development Packages

The tested desktop target is Windows 11 x64. Use a Windows x64 host with JDK 21. Set `WIX_PATH` to the WiX 3.14.1 directory containing `candle.exe` and `light.exe` when building the MSI. The release distributable is a self-contained application image. The MSI uses a per-user installation, a Start menu entry, and a desktop shortcut. Preserve the upgrade UUID across versions.

```sh
./gradlew :desktopApp:createReleaseDistributable :desktopApp:packageReleaseMsi
```

The development MSI is unsigned. For shell-script Skills, supply a prepared x64 Portable Git directory with its license and notices using `-Pwindows.portableGitDir=<path>`. Start Portable Git once in its source directory so the initial login scripts finish before packaging. Packages built without this option use an installed Git for Windows.
