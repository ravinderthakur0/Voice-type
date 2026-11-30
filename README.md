# VoiceType V7 for Android

VoiceType combines offline Whisper dictation, automatic text shortcuts, and optional on-device proofreading. It works alongside the keyboard already installed on the phone.

## Set up

1. Install the ARM64 APK. V7 installs alongside V6 with its own app data. Keep V6 to retain access to its recordings, transcripts and settings. Turn off its floating mic if you see two bubbles.
2. Open **Models** to download a Whisper model for dictation and the 1.12 GB Qwen proofreading model if you want AI correction.
3. Enable VoiceType Accessibility and the floating mic. Tap the mic to start or stop dictation. Long-press it to proofread the selection or focused field, and long-press again to cancel.
4. Open **Shortcuts** to add abbreviations and turn on automatic expansion. A space or newline expands a shortcut by default. The menu contains delimiter and JSON backup options.

Accessibility insertion requires an editable field exposed by Android. Password fields and fields marked sensitive are excluded. If the original dictation field changes, VoiceType retains the transcript and attempts to copy it. For proofreading, select smaller passages when a field is too large.

## Reproduce the ARM64 build

Use Flutter 3.50.1, JDK 17, Android SDK 35 and 36, build-tools 36.0.0, NDK 28.2.13676358, and CMake 3.22.1.

```bash
scripts/restore-android-deps.sh
flutter pub get --enforce-lockfile
flutter analyze --no-fatal-infos
flutter test
flutter build apk --release --target-platform android-arm64
(cd android && ./gradlew :app:testReleaseUnitTest -Ptarget-platform=android-arm64)
```

The restoration script verifies the original transcribe_cpp 0.1.4 archive and restores only its missing native and VAD assets. The vendored Dart language patch stays in place. The offline proofreading runtime is pinned llama.cpp with a separate, checksum-verified model download. See [the Qwen model card](https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF) for its license and model details.

The APK uses a local debug signing key for sideloading. Android requires matching signing certificates to update an existing installation. See [BUILD_NOTES.md](BUILD_NOTES.md) for the V6 history.
