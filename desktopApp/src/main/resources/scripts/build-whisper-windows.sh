#!/usr/bin/env bash
# Rebuild the bundled Windows x64 speech command with LLVM-MinGW UCRT.
set -euo pipefail

root="$(git rev-parse --show-toplevel)"
build_root="$root/desktopApp/build/whisper-windows"
revision=96ec4d9823e9d0211944172da35f9f29134af990
archive_sha=b11e0931fc90e3186c196f2fb3845a8018a8335db8e31fd03c559adb2bbce084
mkdir -p "$build_root"

source_dir="${WHISPER_CPP_SOURCE_DIR:-$build_root/whisper.cpp-$revision}"
if [[ -z "${WHISPER_CPP_SOURCE_DIR:-}" && ! -f "$source_dir/CMakeLists.txt" ]]; then
  archive="$build_root/whisper.zip"
  curl --fail --silent --show-error --location --max-time 90 \
    "https://codeload.github.com/ggml-org/whisper.cpp/zip/$revision" --output "$archive"
  echo "$archive_sha *$archive" | sha256sum --check
  (cd "$build_root" && cmake -E tar xf "$archive")
fi
[[ -f "$source_dir/CMakeLists.txt" && -f "$source_dir/LICENSE" ]]
cmake -S "$source_dir" -B "$build_root/build" -G Ninja \
  -DCMAKE_BUILD_TYPE=Release -DCMAKE_EXE_LINKER_FLAGS=-static \
  -DBUILD_SHARED_LIBS=OFF -DWHISPER_BUILD_TESTS=OFF -DWHISPER_BUILD_SERVER=OFF \
  -DWHISPER_BUILD_EXAMPLES=ON -DGGML_NATIVE=OFF -DGGML_OPENMP=OFF \
  -DGGML_AVX=OFF -DGGML_AVX2=OFF -DGGML_BMI2=OFF -DGGML_F16C=OFF -DGGML_FMA=OFF -DGGML_SSE42=OFF
cmake --build "$build_root/build" --target whisper-cli --parallel "${WHISPER_BUILD_JOBS:-4}"

out="$root/desktopApp/src/main/resources/speech/windows-x64"
mkdir -p "$out"
cp "$build_root/build/bin/whisper-cli.exe" "$out/whisper-cli.exe"
cp "$source_dir/LICENSE" "$out/LICENSE.whisper.cpp.txt"
