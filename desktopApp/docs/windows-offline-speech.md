# Windows offline speech

On Windows x64, **Settings → Models** offers the 60 MB multilingual Whisper Base model. The explicit download action obtains a pinned artifact and verifies its SHA-256 before installing it. Once selected, **Whisper Base (offline)** handles push-to-talk and supported ambient batch capture on-device. The interface language selects Russian or English. An unavailable offline model does not route audio to a cloud provider.

The desktop JAR bundles the x64 CPU-only `whisper-cli.exe` with its license. Rebuild it from the pinned upstream source with CMake, Ninja, and LLVM-MinGW UCRT on PATH.

```bash
CC=clang CXX=clang++ bash desktopApp/src/main/resources/scripts/build-whisper-windows.sh
```

Each request places its audio and transcript in a temporary directory adjacent to the verified model. The engine uses relative paths so Windows profile names can contain non-ASCII characters. Request cancellation terminates the child process before removing the temporary files.

Run the native regression with `SOUZ_TEST_WHISPER_FIXTURES` pointing to the pinned model and synthetic `en.wav`, `ru.wav` and `cancel.wav` fixtures, then run `./gradlew :desktopApp:test --tests '*WindowsWhisperSpeechProviderTest'`. Check the download action and microphone capture separately in the Windows installer smoke.
