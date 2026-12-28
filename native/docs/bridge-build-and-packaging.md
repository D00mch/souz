# Bridge build and packaging

## Invariant

`third_party/llama.cpp` and `native/llama-bridge/build-*` are local build inputs and must stay untracked. The bridge source, local upstream patch, C header, and packaged libraries are repository assets. Desktop packaging consumes the platform library from `native/src/main/resources/darwin-*` or `native/src/main/resources/windows-x64`.

The canonical rebuild script is `desktopApp/src/main/resources/scripts/build-llama-bridge.sh`. It resolves `llama.cpp` from `LLAMA_CPP_SOURCE_DIR`, then the local vendor checkout, then a cached checkout at the ref declared by the script. macOS builds apply the tracked Metal compatibility patch.

On Windows x64, use Git Bash with CMake, Ninja and LLVM-MinGW UCRT on `PATH`.

```sh
CC=clang CXX=clang++ bash desktopApp/src/main/resources/scripts/build-llama-bridge.sh
```

The Windows bridge uses a CPU build with SSE4.2 and exports the C API. The LLVM-MinGW build links the compiler runtime statically. Windows loads the DLL from a directory named after its SHA-256 so different releases and running processes can share the state root.

## Why this is fragile

The JVM JNA declarations, exported C header, C++ implementation, upstream `llama.cpp` API, and packaged platforms share one ABI. Updating only source code or one binary can pass Kotlin compilation and fail on another host or in the packaged desktop app.

The bridge exchanges UTF-8 JSON. Set the encoding on the JNA library for requests and decode returned pointers and streaming events explicitly. The default Windows code page can corrupt model paths, prompts and replies.

The macOS bridge disables Metal residency sets by default to avoid shutdown failures. Enabling them globally can reintroduce process-exit crashes.

## Safe changes

- Keep the JNA interface, C header, and C++ exports synchronized in name, argument order, ownership, and error handling.
- Change the upstream ref or patch in the build inputs, then rebuild the affected platforms through the script.
- Do not commit the vendor checkout or build directories. Review binary changes as expected outputs of a source/ABI change.
- Preserve `GGML_METAL_NO_RESIDENCY=1` as the default before library load. Use `SOUZ_LLAMA_METAL_RESIDENCY=1` only as an explicit debugging override.
- Keep returned native strings paired with the bridge free function and keep cancellation wired through the runtime handle.

## Verification

Run the rebuild script, then `./gradlew :native:test`. Confirm each packaged library matches its declared architecture and that vendor and build directories are untracked. Exercise bridge healthcheck, model load and unload, generation cancellation, and embeddings when the ABI changes.
