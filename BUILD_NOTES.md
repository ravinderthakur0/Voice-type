# VoiceType — BUILD NOTES

Built 2026-11-22. App: **VoiceType** — very basic offline Whisper speech-to-text
with a floating mic bubble. No cloud, no API key, no Android SpeechRecognizer.
Call recording is NOT in this app (cancelled by the user on 2026-11-22 — do not
add it back without a new instruction).

## Deliverable — v6 (2026-11-30)

- **APK:** `~/workspace/your_files/voice-type-apk/VoiceType-v6.apk`
  (copy of the build output; the original is kept at
  `~/workspace/voice-type-apk/build/app/outputs/flutter-apk/app-release.apk`)
- **Size:** 32.4 MB
- **SHA-256:** `4ed7cb90e8a02e776009e6ed4e1efe9778509cda064ccf379850d5c70ec23a96`
- **Package:** `com.voicetype.voicetype`, version 6.0.0 (versionCode 6), arm64
- **Permissions (verified with aapt2):** v5 set, no new permission needed for
  v6 (the background engine runs inside the app's own foreground-service
  process). The 8-item permission checklist is unchanged; the Bubble health
  row now also shows "Background engine: running ✓ / not running" with a
  real status (new native `isEngineRunning`).
- **Services (verified in the compiled manifest with aapt2 xmltree):**
  `RecordingService` (microphone), `NativeBubbleService` (specialUse),
  `PasteAccessibilityService`, `BootReceiver` (BOOT_COMPLETED). 0
  `floating_bubble` entries in the APK strings.
- **Build result:** `✓ Built build/app/outputs/flutter-apk/app-release.apk (32.4MB)` via `build-v6.sh` (same toolchain/proxy recipe as v2–v5). First build failed on two Kotlin errors (`DartEntrypoint` is a nested class — `DartExecutor.DartEntrypoint` — and the amber colour literal needed `.toInt()`); both fixed, rebuilt clean.
- `flutter analyze`: clean except the known harmless `material.dart` deprecation info (same as v1–v5).
- Proxy credential file `~/.gradle/gradle.properties` deleted by the build trap (verified absent after the build).

### What changed in v6 — ONLY the 4 bubble issues below (+ close target + Processing look). Nothing else was touched: transcription, Whisper model, grammar cleanup, live text, saved recordings/Retry, paste fallback behaviour, and every other screen/UI are exactly as in v5.

User feedback (S23, v4/v5): recording + transcription + permissions all good. 4 remaining problems:

**1. WHY IT OPENS THE MAIN APP — fixed, no more flash.** Root cause in v5 code: the Whisper session lives in Dart, so a bubble tap had to launch MainActivity (~1 s, then `moveTaskToBack` after 700 ms) to reach Dart, and on stop it launched it again (then `moveTaskToBack` + 800 ms) to paste. Fix: ONE shared background FlutterEngine. `NativeBubbleService.ensureBackgroundEngine()` creates it once (FlutterEngine + `DartExecutor.DartEntrypoint.createDefault()`, plugins auto-registered by the FlutterEngine constructor) and puts it in `FlutterEngineCache` as `"voicetype_engine"`; `MainActivity.getCachedEngineId()` returns that id when present (and `configureFlutterEngine()` puts a freshly created UI engine into the same cache, so the service reuses the UI engine instead of creating a second one — never two engines, never two Whisper sessions or two mic captures). A tap now invokes `"bubbleAction"` on that engine's binaryMessenger directly from the service — no Activity is launched at all, the user stays in WhatsApp/Notes/whatever they were in. MainActivity is launched ONLY as a last resort if the engine cannot be created/reached. The 700 ms / 800 ms `moveTaskToBack` dance is deleted from Dart (the method still exists natively, unused in the bubble path). LIMIT: the first tap after a cold start / reboot still waits for Dart to warm up and load the model — the bubble already shows red + timer instantly in Kotlin, and the stored pending action is consumed once the model is ready, so the tap is never lost; it is just not instant on a cold engine. If the engine creation itself fails on the phone (unseen in the VM), the fallback MainActivity launch still happens — the user would see the flash once, and should report it.

**2. ONLY WORKS IN WHATSAPP — paste is now generic.** Root cause in v5 code: `PasteAccessibilityService.paste()` used `rootInActiveWindow` at paste time — but the paste ran while VoiceType was in front, so the root could be VoiceType itself or the wrong app, and it only tried the focused field. Fix: (a) with issue 1 fixed, VoiceType never comes to the front on a bubble tap, so the target app never loses focus in the first place; (b) `paste()` now re-reads the root FRESH on every call and tries, in order, the focused editable field, then EVERY other editable field on screen (Messages, Notes, Gmail, Chrome address/search, …), `ACTION_PASTE` on each until one lands, then `ACTION_SET_TEXT` (append) on the first target as a last resort; (c) Dart retries the paste twice on a timer (+800 ms, +1200 ms) with no task move, so a target app still regaining focus gets a second/third chance. LIMIT (by design, not a bug): password / secure fields are skipped — Android blocks Accessibility paste into them, and pasting a transcription there would be wrong; those fall back to clipboard + notification, exactly as before. Code-reviewed against WhatsApp, Messages, Notes, Gmail and Chrome address/search fields — the generic editable search covers all of them; no per-app special-casing was added.

**3. ICON GOES AWAY AFTER DONE — fixed.** Root cause audit of v5: no single line stopped the bubble — three paths could leave it gone after a delivery: (a) `ACTION_SET_STATE` applied the state to a null view and returned without re-adding it; (b) the Flutter engine died with MainActivity (not cached in v5), so after delivery there was no Dart left to re-assert the service; (c) the `moveTaskToBack` + activity-destruction path left the bubble with no live owner. Fix: `ACTION_SET_STATE` and `ACTION_UPDATE` now re-add the view if it is null before applying state; Dart re-asserts the bubble (`updateNativeBubble`) at the end of every bubble `_stopRecording`, after delivery; and the shared cached engine (issue 1) keeps Dart alive after the Activity is gone, so the watchdog heartbeat no longer misfires. Verified in code review: no stop path in `_stopRecording` / `_deliverText` calls `stopNativeBubble` / `stopSelf` on the bubble service — it stops ONLY when the user turns the bubble OFF or drags it to the X (existing `closeBubble()`). LIMIT: if Android kills the whole service process, the bubble comes back via the exact-alarm restart / watchdog alarm (v5 mechanism, unchanged) — that revival is best-effort under Android 12+ background-start rules, as before.

**4. SIZE / TRANSPARENCY SLIDERS DO NOTHING — fixed, live.** Root cause in v5 code: `ACTION_UPDATE` only did `if (bubbleView == null) addBubble(); applyState(...)` — it never re-applied size, alpha or colour to an existing view, so sliders only (maybe) took effect after a restart. Fix: new `NativeBubbleService.applyAppearance()`, called from `ACTION_UPDATE`: reads `bubbleSize` / `bubbleOpacity` / `bubbleColor` from FlutterSharedPreferences (Dart doubles stored as floats — same float fix as v4), resizes via `WindowManager.updateViewLayout` with new LayoutParams, sets root alpha, and recolours the bubble background (state colour: red while recording, amber while processing, chosen colour when idle), all without restarting the service or the bubble. Sliders in the app now visibly change the bubble while it is on screen.

**Close target — redesigned (user follow-up, bubble-only).** Was: 56dp solid bright-red square. Now: 42dp CIRCLE, dark translucent background (`argb(170, 30,30,30)` + thin white stroke), white X icon centred with padding, subtle. Only visible while dragging, fading in (150 ms) on drag start and out on drag end. Behaviour unchanged: drag the bubble onto it to close (and stop recording if recording, as v5 `closeBubble()` does), drag away to cancel. `isOverClose()` was updated to the new 42dp circle — hit area is the circle's bounding square, not the old 56dp size.

**Processing indicator — spinner, timer frozen (user follow-up, bubble-only).** Was: the native timer kept counting (9, 10, 11…) while processing, looking like it was still recording. Now: on `"stopping"` / `"processing"` (applied instantly in Kotlin on the tap, before Dart confirms, and again when Dart pushes `'processing'` via `_setBubbleState`), `applyState()` stops the native timer immediately (`timerRunning = false`, callbacks removed), hides the timer text, stops the pulse, hides the mic icon and shows the amber rotating wheel (indeterminate `ProgressBar`, amber tint, 26dp) in its place. No text label on the bubble — icon only, as the user approved ("rotating wheel is OK"). Recording = red mic + mm:ss counting. Processing = amber wheel, no counting. Idle = teal mic, timer reset.

### v6 phone setup + test steps (S23)
1. Install `VoiceType-v6.apk` over v5 (same package/signing — model stays). Open once; Permissions card should still be 8/8, Bubble health should say "Bubble: Alive" and "Background engine: running ✓".
2. No-flash tap: in WhatsApp, tap the bubble → it must turn RED at once with 00:00 → 00:01…, notification "● Recording 00:01", and the main app must NOT open. Speak, tap again → bubble must freeze the timer instantly and show the amber spinning wheel (no more counting), then text pasted into WhatsApp.
3. Other app: same test in Notes or Messages — the text must land in that app's text field, not only WhatsApp.
4. Bubble stays: after the paste, the bubble must still be there, teal, ready for the next tap — no need to reopen the app.
5. Sliders: in the app, drag Size and See-through while the bubble is on screen — the bubble must resize / go more transparent live.
6. Close target: drag the bubble — a small dark circle with a white X should fade in at the bottom centre (not the old big red square); drop the bubble on it to close, drag away to cancel.

### What was NOT verified (v6)

No real Android device or emulator exists in this VM, so **the no-flash tap, the background engine on the S23, generic paste in other apps, the bubble staying after delivery, live sliders, the new close target, and the processing spinner could NOT be tested live here**. Verified instead: `flutter analyze` clean, build succeeds, package/version/permissions/services/native libs via aapt2, 0 `floating_bubble` strings, and code review of the tap chain (native tap → immediate red+timer → background engine invoke → Dart consume → start/stop → generic paste retries → post-delivery bubble re-assert), the cached-engine sharing (one engine, MainActivity reuses it), and the appearance/close/spinner code. The user must confirm on his S23 using the test steps above. **Do not claim any of it works on the phone until he confirms it.**


## Deliverable — v5 (2026-11-29)

- **APK:** `~/workspace/your_files/voice-type-apk/VoiceType-v5.apk`
  (copy of the build output; the original is kept at
  `~/workspace/voice-type-apk/build/app/outputs/flutter-apk/app-release.apk`)
- **Size:** 32.4 MB (32,359,059 bytes)
- **SHA-256:** `33fc78c2c1a0e19d5df86cf06ac2c50a0263bb89f92bbf96e4521639081e1f3a`
- **Package:** `com.voicetype.voicetype`, version 5.0.0 (versionCode 5), arm64
- **Permissions (verified with aapt2):** v4 set + NEW `SCHEDULE_EXACT_ALARM`
- **Services (verified in the compiled manifest with aapt2 xmltree):**
  `RecordingService` (microphone), `NativeBubbleService` (specialUse),
  `PasteAccessibilityService`, `BootReceiver` (BOOT_COMPLETED).
- **Native libs (verified):** `lib/arm64-v8a/libtranscribe.so` + ggml libs.
- **Build result:** `✓ Built build/app/outputs/flutter-apk/app-release.apk (32.4MB)` via `build-v5.sh` (same toolchain/proxy recipe as v2/v3/v4). Build took ~346 s.
- `flutter analyze`: clean except the known harmless `material.dart` deprecation info (same as v1/v2/v3/v4).
- Proxy credential file `~/.gradle/gradle.properties` deleted by the build trap (verified absent after the build).

### What changed in v5 — ONLY bubble hardening + permissions (user-approved, narrow scope)

Nothing else was touched: transcription, Whisper model, grammar cleanup,
live text, saved recordings/Retry, paste/Accessibility, and every other
screen/UI are exactly as in v4.

**Confirmed symptom (user, S23, v4):** the floating icon still fails many
times — it closes after one or two uses, taps sometimes do nothing, and
the app crashes around overlay interaction. His diagnosis (overlay
permission / foreground-service lifecycle mismatch, recording state
decoupled from the UI toggle, fatal exceptions on context switching) was
treated as hypotheses and VERIFIED against the v4 code — the audit found
real bugs behind each one (see below).

**1. Permissions on app open (new) — one guided checklist, re-checked on
every resume.** A "Permissions" card at the top of the home screen lists
all 8 items with granted / missing state and a Fix button each, plus
"Fix all missing" (walks the missing items one at a time, bounded to one
attempt each per tap) and "Check again":
(a) Microphone — requested on app open as its own dedicated step
(`requestMicPermission`, returns granted/asked/permanently_denied; after
"Don't ask again" it offers App settings instead of asking pointlessly);
(b) draw-over-other-apps overlay; (c) notifications (Android 13+);
(d) foreground-service permissions; (e) battery-optimisation exemption;
(f) Samsung "Never sleeping apps" guidance (best-effort Device Care deep
link, falls back to generic battery settings, with an "I've added it"
button); (g) Accessibility paste (existing flow, now in the checklist);
(h) exact alarms / "Alarms & reminders" (new — see 2a). The Health row
now shows "Permissions: n/8 granted". **Hard-bounded:** every
overlay/service/recording entry point re-verifies its permission first
and bails safely with a user-visible message instead of throwing —
`NativeBubbleService.start()` and `RecordingService.start()` now return
a real Boolean (false = permission missing / service refused), the mic
is checked in Dart before `session.start()`, and a denied permission
never crashes anything — it just stays listed as missing.
**Fixed along the way:** v4's `_toggleBubble` re-checked the overlay
permission *immediately* after opening Settings, so it always failed and
the tap looked dead. v5 sets a pending flag and starts the bubble on
resume if the user granted it.

**2. Bubble hardening (the core fix) — NativeBubbleService audit:**
(a) **Restart that actually works.** v4's swipe-away/kill restart used an
INEXACT alarm (`setAndAllowWhileIdle`). On Android 12+ only EXACT alarms
may start a foreground service from the background, so the restart
silently never happened — the bubble died after the app was swiped away
and never came back. v5 uses `setExactAndAllowWhileIdle` when
SCHEDULE_EXACT_ALARM is granted (new checklist item), falls back to
inexact otherwise, and adds a 15-minute watchdog alarm that revives a
dead service (`ACTION_WATCHDOG`). BootReceiver now only shows its
"tap to reopen" notification when the service start actually failed
(before it fired even on success).
(b) **Single source of truth for recording state.** Dart pushes its TRUE
state to the native bubble on every transition (`_syncBubbleState()`),
and refuses a tap it cannot honour by pushing the true state back
instead of leaving the bubble stuck on red "starting". Taps during
"processing"/"stopping" are ignored (a stop is already in flight).
Closing the bubble by dragging it to the X mid-recording now stores a
pending "stop" for Dart and stops the mic service at once (before, the
session kept recording silently with no stop button). Pending actions
older than 30 minutes are discarded as stale.
(c) **Watchdog (new, in-service, every 10 s):** re-adds the overlay view
if it vanished or detached; stops cleanly (no restart loop) if the
overlay permission was revoked; reconciles state against a Dart
heartbeat — "starting" older than 90 s, or "recording"/"processing"
with no Dart heartbeat for 45 s, resets the bubble to idle and stops
the mic service. The heartbeat is written by RecordingService on every
update *from Dart only* — the native timer no longer refreshes it, so
it cannot mask a dead Dart any more.
(d) **No more fatal exceptions on context switching.** Every
`startForeground()` is wrapped in try/catch (Android 12+
`ForegroundServiceStartNotAllowedException`; Android 14+
`SecurityException` from startForeground(MICROPHONE) without the mic
permission — a real crash path in v4). The overlay gate moved from
`onCreate()` (where v4's `stopSelf()` + a still-running
`onStartCommand()` + `onDestroy()` restart made an infinite restart
loop with no bubble) into `onStartCommand()`, which stops cleanly with
no restart when the permission is gone. `addView`/`removeView`/
`updateViewLayout`/touch handling are all guarded; a failed `addView`
leaves `bubbleView` null so the watchdog retries instead of running a
phantom bubble. The v4 500 ms delayed live delivery of a launch-intent
bubble action in MainActivity is REMOVED — it could double-fire a stale
action after Dart had already consumed the pending one (a stale "stop"
landing after a new recording started); the stored pending action is now
the single consumer.

**3. Deep bubble↔app integration (verified by code review).** Tap opens
the app from a dead process (foreground service may start an activity;
pending action survives the launch and is consumed once the model is
ready) and brings the app forward when it is already open in the
background (`REORDER_TO_FRONT` + `SINGLE_TOP` + `onNewIntent` live
delivery). Conversely, when the app opens with the bubble enabled, the
service is started in `_init` and re-confirmed by the health watchdog,
and the in-service watchdog re-adds the view if it is lost. The v4
return-to-WhatsApp behaviour after a bubble start/stop is unchanged.

**4. Always-save text (never lose a transcription).** `_deliverText`
now writes the finished text to local storage FIRST (awaited) — a JSON
list (`filesDir/voicetype_transcripts.json`, last 50, with time/source/
pasted flag) plus a plain-text `last_transcript.txt` — before paste and
clipboard are even attempted. A new "Saved transcripts" section in the
app lists the last 5 with Copy and Paste-into-the-other-app buttons, so
a transcription survives paste failure, clipboard failure, and the app
being killed right after transcription. Save failures are swallowed so
they can never break delivery (text is still on screen + clipboard).

**5. Visible behaviour kept from v4:** bubble red pulsing + mm:ss timer
while recording, amber while processing, teal idle; app flashes open
briefly on bubble tap then returns; Health row reports bubble state
(now plus the permission count).

**Limits, stated honestly:**
- The tap still opens the app briefly (that is the guaranteed path) and
  then returns to the previous app — the user will see VoiceType flash
  on start/stop. That trade-off is unchanged from v4.
- The exact-alarm restart only works if "Alarms & reminders" is allowed
  (checklist item); without it the restart falls back to the old
  best-effort inexact alarm, and the 15-minute watchdog alarm has the
  same limitation. The in-service 10-second watchdog only runs while
  the service is alive — it cannot revive a service Android has killed.
- The Samsung Device Care deep link varies by One UI version; if it does
  not open, the generic battery-optimisation settings open instead and
  the on-screen instructions give the manual path.
- The watchdog's 45-second heartbeat timeout assumes Dart heartbeats
  every second while recording/processing (it does — the Dart timer
  pushes state every second until `_endRecordingUi`). On a heavily
  loaded phone a > 45 s stall would reset the bubble to idle even
  though Dart is alive; the recording itself is unaffected (only the
  bubble state), and the next tap works normally.

### v5 phone setup (in order)

1. Install `VoiceType-v5.apk` over v4 (same package/signing — model stays).
2. Open once. The microphone dialog appears — allow it. The
   Permissions card at the top shows what is still missing; tap
   **Fix all missing** and follow each prompt (overlay, notifications,
   battery, alarms, Accessibility). Samsung: add VoiceType to Battery >
   Background usage limits > Never sleeping apps, then tap "I've added it".
3. The bubble should already be on from v4 (same setting). Check the
   Health row says "Bubble: Alive" and "Permissions: 8/8 granted".
4. Test: in WhatsApp, tap the bubble → it must turn RED at once, timer
   00:00 → 00:01…, notification "● Recording 00:01" → tap again → amber
   "Processing…" → text pasted into WhatsApp. Then swipe VoiceType away
   from recents → the bubble must still be there and still respond to a
   tap (this is the bug v5 fixes — v4 lost it here). If the app flashes
   open on tap, that is expected — it returns to WhatsApp by itself.
5. If a transcription ever fails to paste: it is under "Saved transcripts"
   in the app — tap the paste button there to try again.

### What was NOT verified (v5)

No real Android device or emulator exists in this VM, so **the bubble
tap, swipe-away survival, reboot recovery, and the permission dialogs
on the S23 could NOT be tested live here**. Verified instead:
`flutter analyze` clean, build succeeds, package/version/permissions/
services/native libs in the APK via aapt2, and a code review of the tap
chain (native tap → immediate red+timer → pending action → MainActivity
→ Dart consume → start/stop → save-first delivery), the watchdog /
heartbeat reconciliation, and the permission checklist. The user must
confirm on his S23: tap in WhatsApp → red + timer within 1s → tap again
→ processing → paste; swipe-away → bubble still alive and tappable;
reboot → bubble back on its own; and the Permissions card reaching 8/8.
**Do not claim the tap works on the phone until he confirms it.**

## Deliverable — v4 (2026-11-29)

- **APK:** `~/workspace/your_files/voice-type-apk/VoiceType-v4.apk`
  (copy of the build output; the original is kept at
  `~/workspace/voice-type-apk/build/app/outputs/flutter-apk/app-release.apk`)
- **Size:** 32.3 MB (32,293,187 bytes)
- **SHA-256:** `f55fece5f2ac07d458c700b33bc7cdd28ffda6575f8d134a5e3c937ac431f02e` (final rebuild after the setBubbleState guard fix below; an earlier build of the same code had SHA `a895f65e…`)
- **Package:** `com.voicetype.voicetype`, version 4.0.0 (versionCode 4), arm64
- **Permissions (verified with aapt2):** v3 set + `SYSTEM_ALERT_WINDOW`
- **Services (verified in the compiled manifest with aapt2 xmltree):**
  `RecordingService` (microphone), `PasteAccessibilityService`, NEW
  `NativeBubbleService` (specialUse); `BootReceiver` (BOOT_COMPLETED).
  `BubbleKeepAliveService` is GONE and there are 0 `floating_bubble`
  entries left in the APK — the plugin is fully removed.
- **Native libs (verified):** `lib/arm64-v8a/libtranscribe.so` + ggml libs.
- **Build result:** `✓ Built build/app/outputs/flutter-apk/app-release.apk (32.3MB)` via `build-v4.sh` (same toolchain/proxy recipe as v2/v3). First build failed on one Kotlin error (`SharedPreferences` has no `getDouble` — the Flutter plugin stores Dart doubles as floats on Android); fixed in `NativeBubbleService.bubbleSizePx()` and rebuilt clean.
- `flutter analyze`: clean except the known harmless `material.dart` deprecation info (same as v1/v2/v3).
- One post-build guard fix, then rebuilt: `setBubbleState` from Dart
  is now only pushed to the service when it is actually running — an
  in-app recording with the bubble OFF previously would have started a
  stray background service; now the state is just persisted in that case
  (`NativeBubbleService.persistState`, guarded in MainActivity).

### What changed in v4 — ONLY the floating bubble (user-approved, narrow scope)

Nothing else was touched: transcription, Whisper model, grammar cleanup,
live text, saved recordings/Retry, paste/Accessibility, and every other
screen/UI are exactly as in v3.

**Confirmed symptom (user, S23, v3):** in-app mic works fine, permissions
granted, battery exemption done. The bubble can be dragged and dragged to
the X to close — those work — but tapping it does NOTHING: no recording,
no timer, no state change, the app does not even open.

**Root cause (verified in the plugin source, not guessed):** the plugin's
`BubbleCallbackListener.onClick()` only sends a `LocalBroadcast` ("onTap")
that the plugin's `BroadcastListener` forwards to Dart via MethodChannel —
and the plugin's own docs say "Callbacks are only delivered while the
Flutter app is alive. If the bubble outlives the app, events that happen
after the app is closed are lost." Drag/close are handled natively by the
plugin's WindowManager view, so they worked with no Dart. Tap needed a
live Dart isolate, and v3 set `openAppOnTap: false`, so a dead engine
meant a tap did literally nothing. v3's `BubbleKeepAliveService` only
raised the process importance — it could not recreate a killed Dart
isolate, and its AlarmManager restart is best-effort under Android 12+
background-start rules. The watchdog only ran when the app resumed, so
it could never revive a dead bubble while the user was in another app.

**The fix — a NATIVE bubble (`NativeBubbleService.kt`, Kotlin):**
1. The service draws the overlay itself (WindowManager,
   `TYPE_APPLICATION_OVERLAY`, draggable, close-on-drag-to-X like before,
   size/colour/opacity read from the existing bubble settings) and handles
   taps in Kotlin, in the service — no Dart involved in the tap.
2. Tap chain, in order: (a) the service changes the bubble IMMEDIATELY —
   red + pulsing + mm:ss timer starting at 00:00 (the timer is driven by
   a Handler in the service, so it ticks from the moment of the tap, even
   before Dart starts) — and starts the RecordingService notification
   ("● Recording 00:00") within 1s; (b) it stores the wanted action
   ("start"/"stop", read from the last known state) as a pending action
   in SharedPreferences; (c) it launches MainActivity with the same action
   as an intent extra (`NEW_TASK | SINGLE_TOP | REORDER_TO_FRONT` — a
   foreground service may start an activity, so this works even when the
   app process was dead). MainActivity forwards the action to Dart live
   via MethodChannel when the engine is up, and Dart consumes the stored
   pending action once the Whisper model is ready — a tap is never
   silently lost. No background FlutterEngine was attempted: a second
   engine sharing the transcribe_cpp session/mic would have been high
   risk, and the launch path is deterministic.
3. Bubble state on the bubble itself (required): teal = idle (user's
   chosen colour), red pulsing + mm:ss = recording, amber + mm:ss =
   processing/stopping. Dart confirms state back to the service via
   `setBubbleState()` on start/stop/deliver/fail.
4. Return-to-app behaviour (bubble-only, to keep paste working): after a
   bubble start, Dart moves the app to the background after 700 ms so the
   user is back in WhatsApp while speaking; after a bubble stop, if the
   first paste missed (the app was in front, so WhatsApp was not the
   active window), Dart moves back and retries the paste once after
   800 ms. In-app mic behaviour is unchanged.
5. Keep-alive: the native bubble service IS the foreground service
   (`START_STICKY`, AlarmManager restart on task-removed/destroy,
   `BootReceiver` restarts it after reboot — and unlike v3 it redraws
   the bubble itself after reboot, no engine needed). Turning the bubble
   off in the app stops the service and removes the overlay. Health row
   now reports the native service state.
6. Permissions taken (as instructed): overlay (`SYSTEM_ALERT_WINDOW`,
   requested in the app flow), foreground service, battery exemption
   (unchanged from v3), notifications. No new permission beyond overlay,
   which was already granted for v3.

**Limits, stated honestly:**
- The tap opens the app briefly (that is the guaranteed path) and then
  returns to the previous app — the user will see VoiceType flash on
  start/stop. That is the trade-off for a tap that always works.
- If the stop-paste retry still misses (e.g. WhatsApp lost focus), the
  text is still copied to the clipboard + a notification, exactly as in
  v3 — nothing is lost.
- The native timer and Dart's timer can differ by a second or two (the
  native one starts at the tap, Dart's at session start).

### v4 phone setup (in order)

1. Install `VoiceType-v4.apk` over v3 (same package/signing — model stays).
2. Open once. The bubble should already be on from v3 (same setting);
   if it is off, tap **Floating mic: OFF** → grant "Display over other
   apps" if asked. No new permission beyond overlay.
3. Battery exemption + Samsung Never sleeping apps: already done for v3,
   no need to redo — check the Health row says "Bubble: Alive".
4. Test: in WhatsApp, tap the bubble → it must turn RED at once, timer
   00:00 → 00:01…, notification "● Recording 00:01" → tap again → amber
   "Processing…" → text pasted into WhatsApp. If the app flashes open
   on tap, that is expected (see limits above) — it returns to WhatsApp
   by itself.

### What was NOT verified (v4)

No real Android device or emulator exists in this VM, so **the bubble
tap on the S23 could NOT be tested live here**. Verified instead:
`flutter analyze` clean, build succeeds, package/version/permissions/
services/native libs in the APK via aapt2, and code review of the tap
chain (native tap → immediate red+timer → pending action → MainActivity
→ Dart consume → start/stop → paste retry). The user must confirm on
his S23: tap in WhatsApp → red + timer within 1s → tap again →
processing → paste. **Do not claim the tap works on the phone until he
confirms it.**

## Deliverable — v3 (2026-11-29)

- **APK:** `~/workspace/your_files/voice-type-apk/VoiceType-v3.apk`
  (copy of the build output; the original is kept at
  `~/workspace/voice-type-apk/build/app/outputs/flutter-apk/app-release.apk`)
- **Size:** 32.3 MB (32,342,988 bytes)
- **SHA-256:** `711ef280acb0f5644620046e9990bb7d51eca03dfd3acddb520845a51ba2618a`
- **Package:** `com.voicetype.voicetype`, version 3.0.0 (versionCode 3)
- **Permissions (verify with aapt2):** v2 set + `REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`,
  `RECEIVE_BOOT_COMPLETED`, `FOREGROUND_SERVICE_SPECIAL_USE`
- **Services (verify in the compiled manifest):** `RecordingService`
  (microphone), `PasteAccessibilityService`, NEW `BubbleKeepAliveService`
  (specialUse); NEW `BootReceiver` (BOOT_COMPLETED)
- **Build result:** `✓ Built build/app/outputs/flutter-apk/app-release.apk (32.3MB)`, Gradle task 267.2 s via `build-v3.sh` (same toolchain/proxy recipe as v2; native Whisper build cached).
- `flutter analyze`: clean except the known harmless `material.dart` deprecation info (same as v1/v2). One warning during the build (`floating_bubble_overlay` applies the Kotlin Gradle Plugin — future Flutter versions may fail on it; plugin-side issue, build still succeeds).

### What changed in v3 (user-approved rebuild, 2026-11-29)

User's v2 complaints: bubble goes dead / sleeps after one recording, no way
to tell if it is recording, processing or dead, no timer, no live text while
speaking, long recordings slow to process, a failed transcription loses the
recording with no retry. All five fixes below are real code, with limits
stated honestly.

1. **Bubble stability.** Root cause (confirmed by reading the plugin):
   `floating_bubble_overlay` 1.1.1 delivers taps to Dart, so taps only work
   while the Flutter process is alive; the plugin has NO live-update API
   (only start/stop), and its service already returns START_REDELIVER_INTENT
   — the dead bubble is the dead process, not the bubble view. Fixes:
   (a) NEW `BubbleKeepAliveService` (Kotlin, foreground, `specialUse`,
   START_STICKY, `onTaskRemoved`/`onDestroy` schedule an AlarmManager
   restart, started when the bubble is on) — keeping the process alive is
   what keeps taps working; (b) battery-optimisation exemption flow
   (`requestBatteryExemption` + real status row) plus Samsung "Never
   sleeping apps" instructions in the app; (c) the bubble is NO LONGER
   restarted on recording start/stop — v2's stop/start on every state
   change is gone, because that restart was itself a failure point;
   (d) in-app watchdog: on resume, Dart checks the real keep-alive /
   bubble-service / battery state via MethodChannel and auto-restarts the
   bubble once if it should be on but its service is gone; a Health row
   shows "Bubble: Alive / Dead — Tap to restart". LIMIT: after a reboot
   the bubble still does NOT come back on its own (the plugin needs the
   Flutter engine); `BootReceiver` restarts the keep-alive service and
   posts a tap-to-reopen notification instead. Android 12+ background-start
   rules also mean the alarm restart is best-effort, not guaranteed.
2. **Clear state + live timer.** State machine idle / recording /
   processing / ready / failed, shown in the app (coloured dot + label +
   big mm:ss timer under the mic), in the mic colour (teal idle, red
   recording, amber processing) and in the `RecordingService` notification,
   updated every second with state + elapsed mm:ss + last live fragment
   ("● Recording 01:12", "Processing 00:08…"). The mic service now runs
   for EVERY recording (v2 only ran it for background ones). LIMIT: the
   bubble itself stays one colour — it cannot change colour without a
   restart, and restarting is what killed it; the notification is now the
   state indicator that works from any app.
3. **Live transcription + speed.** No model change — base-Q8_0 stays the
   default for speed. Live text is REAL, not faked: the engine already
   emits provisional text every ~350 ms (`LiveText.settled` + `interim`)
   and a level meter (`LiveLevel.probability`, ~60 ms). v3 surfaces them:
   settled text (grammar-cleaned, see 4) + interim fragment shown live in
   the app, a "● Hearing you…" / "No voice yet" line, a level bar, and the
   last live fragment in the notification, so 2–3 min recordings show
   progress instead of silence until stop. No chunked 20 s re-transcription
   was implemented — the engine's per-utterance provisional path already
   does this, and re-decoding chunks would have been slower, not faster.
4. **Grammar cleanup, offline + fast only.** NO extra LLM/grammar model
   (would be slow + huge). ONLY a ~0 ms Dart string cleanup applied to
   finished (settled) text: capitalise first letter + after `.` `!` `?`,
   " i " -> "I", collapse double spaces, drop space before punctuation.
   Toggle in the app, default ON. It never rewords anything, so it cannot
   invent words.
5. **Save recording + retry.** REAL audio retry, using the engine's own
   API: `session.start(recordTo: <cache>/voicetype_rec_new.wav)` writes
   the raw mic audio as it arrives; on a clean stop it is rotated into
   rec1 (last 3 kept: rec1/rec2/rec3). If transcription is empty or
   errors, state = failed and a Retry button (app + "nothing heard"
   notification) re-transcribes the saved WAV via `session.replay(
   Wav.read(path))` without re-recording; if the last text was delivered
   but paste failed, Retry re-sends it instead. LIMIT: `replay()` has no
   language parameter in the engine, so a retry auto-detects the language
   instead of using the picked hint; if the retry also comes back empty,
   the previous text is restored rather than lost.

### v3 phone setup (in order)

1. Install `VoiceType-v3.apk` over v2 (same package, same debug signing —
   installs as an update; the downloaded Whisper model stays on disk).
2. Open the app once, grant **Microphone** when asked.
3. Tap **Floating mic: OFF** → grant **"Display over other apps"** when
   Settings opens (and allow notifications when asked). The keep-alive
   service starts with the bubble.
4. Tap **Allow background running** (in the Bubble health section) → allow
   "Ignore battery optimisations" for VoiceType when asked.
5. Samsung only: Settings > Battery > Background usage limits > Never
   sleeping apps > add VoiceType.
6. In the app, tap **Enable** under "Paste into other apps" → Settings >
   Accessibility → turn on **VoiceType** (paste into WhatsApp).
7. Keep VoiceType in recent apps. How to tell the state: notification
   says "● Recording 01:12" (red mic in the app) while listening,
   "Processing 00:08…" (amber) while working, and the Health row says
   "Bubble: Alive". If the bubble ever goes dead, open the app once — the
   watchdog restarts it — or tap Restart in the Health row.
8. If a transcription fails: tap **Retry from saved recording** in the app
   (or tap the "nothing heard" notification) — it re-transcribes the saved
   audio, no need to speak again.

### What was NOT verified (v3)

No real Android device or emulator exists in this VM, so **bubble
keep-alive, the 1-second notification timer, live text on the S23, and
record/retry could NOT be tested live here**. Verified instead: `flutter
analyze`, build succeeds, package/permissions/services in the APK, and code
review of the happy + fallback paths. The user must test on the S23:
bubble tap → record (notification shows timer + live words) → stop →
processing state → paste, plus swipe-away / sleep / reboot behaviour and
Retry after a failed transcription. **Do not claim any of it works on the
phone until he confirms it.**

## Deliverable — v2 (2026-11-22)

- **APK:** `~/workspace/your_files/voice-type-apk/VoiceType-v2.apk`
  (copy of the build output; the original is kept at
  `~/workspace/voice-type-apk/build/app/outputs/flutter-apk/app-release.apk`)
- **Size:** 32.2 MB (smaller than v1's 61 MB because this build is **arm64-only**
  — `flutter build apk --release --target-platform android-arm64`. The S23 is
  arm64, so this is the right build for it; v1 was all ABIs via direct Gradle.)
- **SHA-256:** `6bad793bc3ef80b10b32905c15f9f1d4ffa6102de395db230da7580e5f7baa84`
- **Package:** `com.voicetype.voicetype`, version 2.0.0 (versionCode 2)
- **Permissions (verified with aapt2):** `RECORD_AUDIO`, `INTERNET`,
  `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE` (new),
  `POST_NOTIFICATIONS`, `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE_SPECIAL_USE`
- **Services (verified in the compiled manifest with aapt2 xmltree):**
  `RecordingService` (exported=false, foregroundServiceType microphone
  `0x80`); `PasteAccessibilityService` (permission
  `android.permission.BIND_ACCESSIBILITY_SERVICE`, accessibility intent-filter
  + config meta-data)
- **Whisper native libs still in the APK (verified):** `lib/arm64-v8a/libtranscribe.so`
  + `libggml-*.so` + `libtranscribe_cpp.so`
- **Build result:** `✓ Built build/app/outputs/flutter-apk/app-release.apk (32.2MB)`,
  ~5 min (native Whisper build was cached from v1), via `build-v2.sh`
  (same toolchain/proxy recipe as v1). `flutter analyze`: clean except the
  known harmless `material.dart` deprecation info (same as v1).

### What changed in v2

1. **True Whisperflow behaviour.** Tap the bubble in any app → it records in
   the background (no main app opens), bubble turns red = tap to stop. On stop
   it transcribes in the background, then pastes the text into the text box
   you were typing in (WhatsApp etc.) via `PasteAccessibilityService`
   (accessibility service, clipboard + `ACTION_PASTE`, `ACTION_SET_TEXT`
   fallback). Fallback, if Accessibility is off or paste fails: the text is
   auto-copied to the clipboard, a "Transcription ready" notification is
   posted (tap it to open the app), and the text is always kept on the main
   screen too — it is never lost silently. Background recording runs under
   `RecordingService`, a foreground service of type **microphone** (the
   bubble plugin's own service is `specialUse` and does not grant mic
   access). Native bridge: `MainActivity` MethodChannel `voicetype/native`
   (`isAccessibilityEnabled`, `openAccessibilitySettings`, `pasteText`,
   `startRecordingService`, `stopRecordingService`, `showNotification`,
   `openApp`). The main screen has a "Paste into other apps" section with
   status + a button that opens Accessibility Settings.
2. **Bubble customisation.** Size slider 40–80 dp, see-through slider 0–70%,
   colour chips Teal (default) / Red / Blue / Dark. Applies immediately
   (bubble restarts — the plugin has no live-update call) and persists in
   SharedPreferences. Last bubble position is remembered.
3. **Model picker.** Every Whisper model the plugin catalogue offers
   (family `whisper`, ≤1 GB): tiny/base/small/medium/large-v3-turbo, `.en`
   and multilingual, Q8_0/Q4_K_M/Q6_K/Q5_K_M/F32/F16 — listed at runtime from
   `ModelCatalog.bundled().available`, with size, downloaded/downloading/
   partial state, download progress and active model. Base-Q8_0 stays the
   default. Switching downloads first if needed.
4. **Language selection.** Dropdown: Auto-detect, English (default), Hindi,
   Punjabi, Urdu, French, Spanish, German. The hint is passed to the Whisper
   engine on every transcription. This needed a **local fork of
   transcribe_cpp 0.1.4** (vendored at `packages/transcribe_cpp`, see its
   `PATCHES.md`): the published plugin exposes no language parameter, though
   the native engine supports `run_params.language`. The fork threads the
   hint through `Session.run` → worker → pipeline → `TranscribeSession.start`.
   App guard: English-only (`.en`) models reject non-English hints, so the
   app auto-switches to the multilingual counterpart (downloading it first)
   when a non-English language is picked, and prefers a downloaded `.en`
   model when English is picked.
5. **Known limits (by design of the bubble plugin).** Bubble tap events only
   reach the app while its process is alive (backgrounded, in recents). If
   Android closes VoiceType or the user swipes it away, the bubble stops
   responding until the app is opened once — the app says so in the
   Accessibility section. The bubble opens the app to record if the model is
   not ready yet.

### v2 phone setup (in order)

1. Install `VoiceType-v2.apk` over v1 (same package, same debug signing —
   installs as an update; the already-downloaded base model stays on disk).
2. Open the app once, grant **Microphone** when asked.
3. Tap **Floating mic: OFF** → grant **"Display over other apps"** when
   Settings opens (and allow notifications when asked).
4. In the app, tap **Enable** under "Paste into other apps" → Settings >
   Accessibility → turn on **VoiceType** (this is what lets it type into
   WhatsApp). Without this step, dictation still works but the text is only
   copied to the clipboard.
5. Pick a language (default English) and, if wanted, download another model
   from the list (Wi-Fi recommended for the large ones).
6. Keep VoiceType in recent apps; the bubble only works while the app process
   is alive.

### What was NOT verified (v2)

No real Android device or emulator exists in this VM, so **background
recording + Accessibility paste into WhatsApp could NOT be tested live here**.
Verified instead: `flutter analyze` clean (except the known info), build
succeeds, package/permissions/services/native libs in the APK, and a code
review of the happy path AND the fallback path (paste fails → clipboard +
notification + main-screen text). The user must test the bubble → record →
stop → paste flow in WhatsApp on his S23. **Do not claim it works in
WhatsApp until he confirms it.**

## Deliverable — v1 (2026-11-22)

- **APK:** `~/workspace/your_files/voice-type-apk/VoiceType.apk`
  (copy of the build output; the original is kept at
  `~/workspace/voice-type-apk/build/app/outputs/flutter-apk/app-release.apk`)
- **Size:** 61 MB
- **SHA-256:** `fe521c07e40439316c6a5f4516b414f804ed5fa8083d38a93190f22c976069f0`
- **Package:** `com.voicetype.voicetype`, version 1.0.0 (versionCode 1)
- **minSdk 24, targetSdk 36, compileSdk 36**
- **Permissions (verified with aapt2):** `RECORD_AUDIO`, `INTERNET`,
  `POST_NOTIFICATIONS`, `SYSTEM_ALERT_WINDOW`, `FOREGROUND_SERVICE`,
  `FOREGROUND_SERVICE_SPECIAL_USE`
- **Build result:** `BUILD SUCCESSFUL in 19m 40s`, 224 tasks, via
  `./gradlew :app:assembleRelease` (see "How the build was run" — the direct
  Gradle invocation is why this APK contains arm64-v8a + armeabi-v7a + x86_64
  libs; a `flutter build apk --target-platform android-arm64` run would produce
  an arm64-only APK. Both work on the S23.)

## What is inside

- **Flutter 3.50.1** (Dart 3.14.0, DevTools 2.61.0), framework revision
  ae9b586f34 (2026-11-18)
- **Plugin `transcribe_cpp` 0.1.4** (pub.dev, MIT) — offline STT, transcribe.cpp
  engine, Whisper + Silero VAD, live text. *(v2: vendored as a local fork at
  `packages/transcribe_cpp` to add a language hint — see `PATCHES.md`.)* The APK contains the real native
  engine: `lib/arm64-v8a/libtranscribe.so` (2.2 MB) plus the ggml backend
  libs (`libggml*.so`). No SpeechRecognizer, no network call for transcription.
- **Plugin `floating_bubble_overlay` 1.1.1** — Messenger-style draggable mic
  bubble (SYSTEM_ALERT_WINDOW + foreground service).
- **Plugin `shared_preferences` 2.3.0** — remembers the bubble on/off choice.
- **Model:** `whisper-base-Q8_0` (81 MB, 99 languages, auto-detects language).
  NOT bundled in the APK — downloaded inside the app at first run, with a
  progress bar. Stored in the app's no-backup directory.
- **JDK:** Temurin 17.0.21.1 (`~/sdk/jdk17`)
- **Android SDK:** `~/sdk/android-sdk` — platforms android-35 + android-36,
  build-tools 35.0.1 + 36.0.0, platform-tools r37.0.3, CMake 3.22.1,
  NDK r27 (27.0.12077973) + r28c (28.2.13676358, the one the build uses)
- **Gradle:** 9.5.0 (distribution seeded by hand — see below), AGP 9.3.1,
  Kotlin 2.4.20 (project) / 2.3.20 (Gradle build tools)
- `flutter analyze`: clean except 1 harmless info (material.dart deprecated
  after Flutter 3.47 in favour of material_ui; the app still uses material.dart
  and works fine).

## Install (Samsung Galaxy S23)

1. Copy `VoiceType.apk` to the phone (USB, WhatsApp to self, Drive, etc.).
2. On the phone, tap the APK → allow "Install unknown apps" for that source
   when asked → Install.
3. Open VoiceType.

## First run

1. Grant **Microphone** permission when asked.
2. The app downloads the Whisper model (~81 MB) — do this on Wi-Fi. A progress
   bar + percentage is shown. (Needs internet once, only for the download;
   transcription itself is fully offline afterwards.)
3. **Hold the big mic button and speak**, release to finish — or tap it once
   to start/stop. Text appears live while you speak.
4. **Copy** button copies the text. The text box is selectable.

## Floating mic bubble (v1 behaviour — superseded by v2, see the v2 section at the top)

1. In the app, tap **"Floating mic: OFF"** → it turns ON. Grant **"Display over
   other apps"** permission when the system settings screen opens (and allow
   notifications if asked).
2. A teal mic bubble appears over other apps. **Drag it anywhere.**
3. **Tap the bubble** → the app comes to the foreground and recording starts
   automatically. Speak, then stop from the big mic button; the text is on the
   main screen, ready to copy.
4. The bubble hides while the app is in the foreground and reappears when you
   leave the app (if still enabled). Turn it off from the same button in the
   app, or from its notification ("Close bubble").
5. Note: the bubble opens the app to record — it does not record in the
   background by itself. This is a limitation of the bubble plugin (its tap
   callbacks only fire while the Flutter app is alive).

## Project

- Flutter project: `~/workspace/voice-type-apk/` (`lib/main.dart`,
  `pubspec.yaml`, `android/`)
- Handy reference clone (untouched): `~/workspace/handy`
- `android/gradle.properties` was changed from the Flutter template default:
  `org.gradle.jvmargs=-Xmx2g -XX:MaxMetaspaceSize=512m
  -Djava.net.preferIPv4Stack=true` (template had `-Xmx8G`, too big for this
  VM; preferIPv4Stack is required — see "Sandbox network quirks" below).

## How the build was run (for a later rebuild in this VM)

Toolchain env (all under `~/sdk`):

```sh
export PATH=$HOME/sdk/flutter350/bin:$HOME/sdk/jdk17/bin:$HOME/sdk/android-sdk/platform-tools:$HOME/sdk/android-sdk/cmdline-tools/latest/bin:$PATH
export JAVA_HOME=$HOME/sdk/jdk17 ANDROID_HOME=$HOME/sdk/android-sdk ANDROID_SDK_ROOT=$HOME/sdk/android-sdk
export GRADLE_USER_HOME=$HOME/.gradle
export JAVA_TOOL_OPTIONS="-Djava.net.preferIPv4Stack=true"   # see quirks
```

Proxy + trust store (values parsed from the `$https_proxy` env var at build
time — never hardcode the credential; the `|` in `nonProxyHosts` must NOT be
used because the gradlew script evals GRADLE_OPTS and `|` breaks it):

```sh
auth="${https_proxy#*://}"; auth="${auth%%@*}"
phost="${https_proxy#*@}"; phost="${phost%%:*}"; pport="${https_proxy##*:}"
puser="${auth%%:*}"; ppass="${auth#*:}"
export GRADLE_OPTS="-Djava.net.preferIPv4Stack=true \
 -Dhttp.proxyHost=$phost -Dhttp.proxyPort=$pport -Dhttp.proxyUser=$puser -Dhttp.proxyPassword=$ppass \
 -Dhttps.proxyHost=$phost -Dhttps.proxyPort=$pport -Dhttps.proxyUser=$puser -Dhttps.proxyPassword=$ppass \
 -Dhttp.nonProxyHosts=localhost -Dhttps.nonProxyHosts=localhost \
 -Djdk.http.auth.tunneling.disabledSchemes= \
 -Djavax.net.ssl.trustStore=$HOME/sdk/egress.jks -Djavax.net.ssl.trustStorePassword=changeit"
```

Before the build, write a **temporary** `~/.gradle/gradle.properties` with the
same values as `systemProp.*` entries (proxy host/port/user/password,
trustStore, `systemProp.java.net.preferIPv4Stack=true`,
`org.gradle.workers.max=2`) and **delete it when the build finishes** (a trap
does this) — the proxy password must not be left on disk. Then:

```sh
cd ~/workspace/voice-type-apk
flutter build apk --release --target-platform android-arm64
# (the successful 2026-11-22 build was run as ./gradlew :app:assembleRelease
#  from ~/workspace/voice-type-apk/android — equivalent, but builds all ABIs)
```

First build downloads ~800 MB of Gradle/Maven dependencies (cached afterwards
in `~/.gradle/caches/modules-2`) and takes ~20 minutes, mostly the
transcribe.cpp native (CMake/whisper.cpp) build.

## Sandbox network quirks (the hard-won part — read before rebuilding)

1. **Egress proxy + Java:** direct egress fails; Java's `HttpURLConnection`
   tunneling chokes on this proxy (its CONNECT-response parser throws
   `NoSuchElementException`). Workaround: pass proxy host/port/user/password
   via JVM `-D` flags (above) and use the custom trust store
   `~/sdk/egress.jks` (built from `/run/hatch/egress-tls/ca-bundle.pem`).
2. **Gradle distribution:** the wrapper could not download Gradle 9.5.0
   itself (same tunneling failure), so the zip was downloaded with curl and
   seeded at
   `~/.gradle/wrapper/dists/gradle-9.5.0-all/aca6g93cdtcf0oapcfka748qh/`
   (hash = MD5 of the distribution URL as a base-36 BigInteger — see the
   wrapper's `PathAssembler`). The wrapper re-unzips it on first use.
   NOTE: Java's `user.home` is `/root` here, not `$HOME` — so the wrapper
   defaults to `/root/.gradle`. Always export `GRADLE_USER_HOME=$HOME/.gradle`.
3. **Java IPv6 is blocked by the sandbox** ("Other TCP connections is turned
   off"): a Java socket that uses IPv6 gets its data swallowed — the Gradle
   daemon/client handshake times out, and Gradle's dependency downloads get
   "Connection reset" with the proxy returning that policy message instead of
   a tunnel. **Fix: `-Djava.net.preferIPv4Stack=true` must be a JVM startup
   argument** (via `JAVA_TOOL_OPTIONS` and as a `systemProp` so it lands on
   the daemon's command line). Setting it as a runtime system property does
   NOT work — `preferIPv4Stack` is only honoured at JVM startup, and
   `-D` flags in `org.gradle.jvmargs` are applied by Gradle after startup.
   `JAVA_TOOL_OPTIONS` is the reliable route because it hits every JVM
   (wrapper client, Gradle daemon, Kotlin daemon).
4. **Do not `pkill -f GradleDaemon`** inside a build command — the pattern
   matches the shell's own command line and kills your own session. Kill by
   PID or use `./gradlew --stop`.
5. `/tmp` is a 512 MB tmpfs — never unzip large archives there (NDK/Gradle
   zips go under `~/sdk/`).

## What was NOT verified

- **No live transcription test on a real device or emulator.** There is no
  Android device/emulator in this VM. The APK builds, installs (manifest +
  permissions verified with aapt2), and contains the real Whisper native
  libraries, but the first-run model download and live transcription have not
  been run on a phone. Test on the S23: open the app, download the model on
  Wi-Fi, hold the mic, speak.
- **Whisper native libs are arm64 + x86_64 only** in this APK (no
  `libtranscribe.so`/ggml under `armeabi-v7a`). Fine for the S23 (arm64);
  transcription would not work on a 32-bit ARM device.
- The APK is signed with the Flutter scaffold's **debug keys** (release build
  type, debug signing — the template default). Fine for sideloading; it is
  NOT Play Store-ready signing.
