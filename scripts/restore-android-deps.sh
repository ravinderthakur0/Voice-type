#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
mkdir -p .native-deps android/gradle/wrapper

download() {
    local url="$1" path="$2" checksum="$3"
    if ! printf '%s  %s\n' "$checksum" "$path" | sha256sum --check --status; then
        curl --fail --silent --show-error --location --retry 3 "$url" --output "$path.tmp"
        printf '%s  %s\n' "$checksum" "$path.tmp" | sha256sum --check --status
        mv "$path.tmp" "$path"
    fi
}

download https://pub.dev/api/archives/transcribe_cpp-0.1.4.tar.gz \
    .native-deps/transcribe-0.1.4.tar.gz 18028fb657e764520d6580b27736ba2943c6061549dcb417af7d2cedee4216be
tar -xzf .native-deps/transcribe-0.1.4.tar.gz -C packages/transcribe_cpp \
    android/src/main/jniLibs assets/silero_vad.bin

download https://raw.githubusercontent.com/gradle/gradle/v9.5.0/gradle/wrapper/gradle-wrapper.jar \
    android/gradle/wrapper/gradle-wrapper.jar 497c8c2a7e5031f6aa847f88104aa80a93532ec32ee17bdb8d1d2f67a194a9c7

revision=074f1f3f730c1d17f34645d62c1859c74bedbdd8
if [[ ! -f ".native-deps/llama/.revision-$revision" ]]; then
    download "https://codeload.github.com/ggml-org/llama.cpp/tar.gz/$revision" \
        .native-deps/llama.tar.gz a4ab8157415ab30b991de66efbf1b0582c098f98122123db433cdb1ef6402e2e
    staging="$(mktemp -d .native-deps/llama.XXXXXX)"
    trap 'rm -rf "$staging"' EXIT
    tar -xzf .native-deps/llama.tar.gz --strip-components=1 -C "$staging"
    touch "$staging/.revision-$revision"
    rm -rf .native-deps/llama
    mv "$staging" .native-deps/llama
fi
