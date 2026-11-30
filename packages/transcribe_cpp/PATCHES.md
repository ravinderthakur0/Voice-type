# VoiceType local fork of transcribe_cpp 0.1.4

This is a vendored copy of the pub.dev package `transcribe_cpp` 0.1.4, kept
under `packages/transcribe_cpp` so the app can pass a Whisper language hint
to the engine. Only the change below differs from the published package;
everything else (native engine, VAD, model catalogue, downloads) is untouched.

## Why

The published 0.1.4 API has no way to tell Whisper which language to expect:
`TranscribeSession.start()` always auto-detects. On short English speech the
model sometimes mis-detects the language (e.g. Chinese) and the transcript
comes out in the wrong language. The native engine *does* support a hint
(`transcribe_run_params.language`), it just was not wired through the Dart
API. This patch wires it through.

## The patch (all Dart, no native change)

- `lib/src/engine.dart` — `Session.run(Float32List pcm, {String? language})`:
  when `language` is non-null it is written into
  `transcribe_run_params.language` (arena-allocated, lives for the call).
  `null` keeps the old behaviour (auto-detect).
- `lib/src/worker.dart` — `Transcriber.transcribe(pcm, {String? language})`
  sends `(pcm, language)` as the `_Op.run` payload; the worker isolate
  unpacks it and calls `session.run(pcm, language: language)`, including on
  the CPU-fallback retry.
- `lib/src/pipeline.dart` — `UtteranceDecoder.transcribe(pcm,
  {String? language})`; `UtteranceTranscriber` takes an optional `language`
  and passes it on every decode (final and provisional).
- `lib/src/session.dart` — `TranscribeSession.start({String? language})`
  stores the hint in `ReaderSettings.language` and passes it to `_begin`,
  which hands it to the `UtteranceTranscriber`.

## Rules the app must follow

- Only pass a language the loaded model supports. English-only (`.en`)
  models reject any hint other than `'en'` — the engine throws
  `TRANSCRIBE_ERR_UNSUPPORTED_LANGUAGE`, which surfaces as an error on the
  session's `utterances` stream. The app therefore switches to the
  multilingual counterpart model before using a non-English hint.
- Whisper language codes: `en`, `hi`, `pa` (Punjabi), `ur`, `fr`, `es`,
  `de`. `null` = auto-detect.

## If the published package gains a language parameter

Delete this vendored copy, restore `transcribe_cpp: ^0.1.4` (or newer) in
the app's `pubspec.yaml`, and use the upstream API instead.
