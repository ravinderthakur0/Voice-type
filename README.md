# VoiceType

Floating-mic offline speech-to-text for Android. Press the floating mic, speak, get text pasted into whatever app you are in. No cloud, no API key — Whisper runs on the phone.

Version 6.0.0 — bubble-only changes over v5. Transcription, Whisper model, grammar cleanup, live text and saved recordings are unchanged from v5.

## What v6 fixes (bubble only)

- **No main-app flash:** the bubble talks to a shared background FlutterEngine, so tapping it never opens the main app. You stay in WhatsApp / Notes / Messages.
- **Paste in any app:** paste is retried against every editable field on screen, not just WhatsApp. Password / secure fields are skipped by Android design — those fall back to clipboard + notification.
- **Bubble stays after done:** the bubble service is re-asserted after every stop/delivery. It only goes away when you turn the bubble off or drag it to the close target.
- **Size / transparency sliders work live:** size, opacity and colour are applied immediately via `WindowManager.updateViewLayout`, no service restart.
- **Close target:** 42 dp dark translucent circle with a white X, like Facebook Messenger. Fades in only while dragging.
- **Processing indicator:** on stop, the timer freezes instantly and the bubble turns amber with a rotating wheel. No counting seconds while processing, no text on the bubble. Recording = red mic + mm:ss. Idle = teal mic.

## Install

The APK is **not** in this repo (GitHub uploads here are text-only). Install `VoiceType-v6.apk` from the release / chat where it was delivered, over v5 — the downloaded Whisper model stays.

Open the app once and check Permissions 8/8, Bubble health "Alive" + "Background engine: running".

## Build from source

Flutter 3.50.1, JDK 17, Android SDK. See `BUILD_NOTES.md` for the full v1–v6 history, root causes and limits.

```bash
./build-v6.sh
```

## What is NOT in this repo

This repo is the text source only, because the upload path used for it accepts UTF-8 files only:

- **Whisper engine binaries** — `packages/transcribe_cpp/android/src/main/jniLibs/*.so` (13 MB) and `packages/transcribe_cpp/assets/silero_vad.bin` are not here. They ship in the `transcribe_cpp` 0.1.4 package on pub.dev. The build will fail with "the Android engine is missing" until those files are present — copy them from the pub.dev package cache or from a local build that has them.
- **Launcher icons** — `android/app/src/main/res/mipmap-*/ic_launcher.png` are not here. Flutter regenerates them from the app icon, or copy them from a local checkout.
- **APK** — see Install above.
- **Build outputs** — `build/`, `.dart_tool/`, `.gradle/`, `.cxx/`, `local.properties`.

The vendored `packages/transcribe_cpp` is the pub.dev 0.1.4 package plus a Dart-only patch that wires a Whisper language hint through (`PATCHES.md` in that folder). No native code was changed in the patch.

## Project layout

- `lib/main.dart` — Flutter UI, recording state machine, permissions checklist, bubble settings
- `android/app/src/main/kotlin/com/voicetype/voicetype/` — `MainActivity.kt`, `NativeBubbleService.kt` (bubble, background engine, processing wheel), `RecordingService.kt`, `PasteAccessibilityService.kt`, `BootReceiver.kt`
- `packages/transcribe_cpp/` — local fork of the Whisper plugin (see `PATCHES.md`)
- `BUILD_NOTES.md` — per-version notes, root causes, fixes and limits
