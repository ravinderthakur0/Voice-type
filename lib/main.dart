// VoiceType v2 — very basic offline speech-to-text, Whisperflow-style.
// Real AI: Whisper running on the phone via transcribe_cpp (local fork in
// packages/transcribe_cpp — adds a language hint the published plugin lacks).
// No cloud, no API key, no Android SpeechRecognizer.
//
// v2 behaviour:
// - Tap the floating bubble in ANY app -> it listens in the background
//   (bubble turns red = stop). Tap again -> it transcribes, then pastes the
//   text straight into the text box you were typing in (Accessibility
//   service). If pasting is not possible, the text is copied to the
//   clipboard instead and a notification says it is ready. The text is
//   always kept on the main screen too, so it is never lost.
// v4: the bubble is NATIVE (NativeBubbleService, Kotlin) — it draws the
// overlay and handles taps in the service, so a tap works even when the
// Flutter engine is dead. The tap launches MainActivity with a pending
// start/stop action that Dart consumes once the model is ready. The old
// floating_bubble_overlay plugin is gone (its taps only worked while Dart
// was alive, which is exactly the v3 bug).
// - Bubble size / transparency / colour, Whisper model picker (all Whisper
//   models from the plugin catalogue) and language selection, all in the app.
// v5 (bubble hardening + permissions, 2026-11-29): the v4 bubble still
// died after 1–2 uses on the S23. Fixes: (1) a permission pass on app
// open with a visible checklist (mic / overlay / notifications /
// foreground-service / battery exemption / Samsung Never-sleeping-apps /
// Accessibility / exact alarms) — every entry point re-verifies its
// permission first and bails safely instead of throwing; (2) bubble
// hardening in NativeBubbleService — exact-alarm restart (Android 12+
// only exempts exact alarms from the background FGS-start ban), a
// 10-second watchdog that re-adds a lost overlay and resets a stuck
// state (no Dart heartbeat = Dart is dead), guarded startForeground,
// taps during processing ignored, closing the bubble mid-recording stops
// the session; (3) single source of truth — Dart pushes its TRUE state
// to the native bubble on every transition; (4) always-save — every
// finished transcription is written to local storage BEFORE paste /
// clipboard, and listed in the app. Transcription, models, grammar
// cleanup, saved recordings/Retry, paste — all unchanged from v4.
import 'dart:async';
import 'dart:convert';
import 'dart:io';

import 'writing_tools.dart';

import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:shared_preferences/shared_preferences.dart';
import 'package:transcribe_cpp/transcribe_cpp.dart';

// ---- persisted settings -------------------------------------------------
const _bubblePrefKey = 'bubbleEnabled';
const _bubbleSizeKey = 'bubbleSize';
const _bubbleOpacityKey = 'bubbleOpacity';
const _bubbleColorKey = 'bubbleColor';
const _modelPrefKey = 'activeModelId';
const _languagePrefKey = 'languageCode';
const _grammarPrefKey = 'grammarCleanup';

const _defaultModelId = 'whisper-base-Q8_0'; // Whisper base, 81 MB, multilingual
const _defaultLanguage = 'en';

/// Languages offered. Code 'auto' = no hint, let Whisper detect.
const _languages = <(String, String)>[
  ('auto', 'Auto-detect'),
  ('en', 'English'),
  ('hi', 'Hindi'),
  ('pa', 'Punjabi'),
  ('ur', 'Urdu'),
  ('fr', 'French'),
  ('es', 'Spanish'),
  ('de', 'German'),
];

/// Bubble colours offered (label, value).
const _bubbleColours = <(String, int)>[
  ('Teal', 0xFF00695C),
  ('Red', 0xFFD32F2F),
  ('Blue', 0xFF1565C0),
  ('Dark', 0xFF37474F),
];

const _nativeChannel = MethodChannel('voicetype/native');

/// v3: what the app is doing right now. Shown in the app, in the mic colour
/// and in the notification, so the user can always tell recording /
/// processing / dead apart at a glance.
enum _AppState { idle, recording, processing, ready, failed }

String _mmSs(int seconds) =>
    '${(seconds ~/ 60).toString().padLeft(2, '0')}:${(seconds % 60).toString().padLeft(2, '0')}';

/// v5: one permission-checklist row. `fix` opens the right dialog /
/// Settings screen; the checklist is re-checked on every app resume, so
/// the row flips to granted when the user comes back.
class _PermItem {
  final String id;
  final String title;
  final String detail;
  final Future<void> Function() fix;
  bool granted;
  _PermItem({
    required this.id,
    required this.title,
    required this.detail,
    required this.fix,
    this.granted = false,
  });
}

/// v5: one always-saved transcript (filesDir/voicetype_transcripts.json).
class _SavedTranscript {
  final String time;
  final String text;
  final String source;
  final bool pasted;
  _SavedTranscript({
    required this.time,
    required this.text,
    required this.source,
    required this.pasted,
  });
  Map<String, dynamic> toJson() => {
    'time': time,
    'text': text,
    'source': source,
    'pasted': pasted,
  };
  static _SavedTranscript fromJson(Map<String, dynamic> j) =>
      _SavedTranscript(
        time: j['time'] as String? ?? '',
        text: j['text'] as String? ?? '',
        source: j['source'] as String? ?? '',
        pasted: j['pasted'] as bool? ?? false,
      );
}

String _formatTranscriptTime(String iso) {
  try {
    final d = DateTime.parse(iso);
    return '${d.day}/${d.month} ${d.hour.toString().padLeft(2, '0')}:${d.minute.toString().padLeft(2, '0')}';
  } catch (_) {
    return iso;
  }
}

/// v3: fast offline grammar cleanup. No model, no network, ~0 ms: capitalise
/// the first letter and after sentence ends, " i " -> "I", collapse double
/// spaces, drop spaces before punctuation. Deliberately narrow — it never
/// rewords anything, so it cannot invent words; if it ever changes a word
/// the user wanted, the toggle in the app turns it off. Applied to the
/// settled (finished) text only, never to the live interim fragment.
String cleanupGrammar(String input) {
  var s = input.replaceAll(RegExp(r'\s+'), ' ').trim();
  if (s.isEmpty) return s;
  s = s.replaceAllMapped(RegExp(r'\s+([,.!?])'), (m) => m.group(1)!);
  s = s.replaceAllMapped(RegExp(r'([,!?])(?=[A-Za-z])'), (m) => '${m.group(1)} ');
  s = s.replaceAllMapped(RegExp(r'\bi\b'), (m) => 'I');
  s = s[0].toUpperCase() + s.substring(1);
  s = s.replaceAllMapped(
    RegExp(r'([.!?]\s+)([a-z])'),
    (m) => '${m.group(1)}${m.group(2)!.toUpperCase()}',
  );
  return s;
}

void main() {
  WidgetsFlutterBinding.ensureInitialized();
  runApp(const VoiceTypeApp());
}

class VoiceTypeApp extends StatelessWidget {
  const VoiceTypeApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'VoiceType',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        colorScheme: ColorScheme.fromSeed(seedColor: Colors.teal),
        useMaterial3: true,
      ),
      darkTheme: ThemeData(
        colorScheme: ColorScheme.fromSeed(seedColor: Colors.teal, brightness: Brightness.dark),
        useMaterial3: true,
      ),
      home: const HomePage(),
    );
  }
}

class HomePage extends StatefulWidget {
  const HomePage({super.key});

  @override
  State<HomePage> createState() => _HomePageState();
}

class _HomePageState extends State<HomePage> with WidgetsBindingObserver {
  // v4: no plugin bubble — the native bubble lives in NativeBubbleService.
  // (Whether a recording came from a bubble tap is carried by the
  // fromBubble parameter of _startRecording/_stopRecording, not a field.)

  ModelManager? _models;
  List<ModelDescriptor> _whisperModels = [];
  Map<ModelId, ModelStatus> _modelStatuses = {};
  final Map<String, double> _downloadProgress = {};

  TranscribeSession? _session;
  String _activeModelId = _defaultModelId;
  String _languageCode = _defaultLanguage;

  String _status = 'Starting…';
  bool _modelReady = false;
  bool _recording = false;
  String _text = '';
  String _interimText = '';
  String? _error;
  // v3: state machine + live timer + live level.
  _AppState _appState = _AppState.idle;
  int _elapsedSeconds = 0;
  Timer? _timer;
  double _levelProb = 0;
  bool _hearing = false;
  DateTime _lastLevelUi = DateTime.fromMillisecondsSinceEpoch(0);
  bool _grammarOn = false;
  bool _proofreadVoice = false;
  bool _voiceEnabled = true;
  bool _starting = false;
  bool _stopAfterStart = false;
  bool _loadingWhisper = false;
  bool _stopping = false;
  bool _consumingBubbleAction = false;
  bool _bubbleRecording = false;
  final _modelsSection = GlobalKey();
  final _settingsSection = GlobalKey();
  final _whisperDownloads = <ModelId, CancelToken>{};
  Timer? _whisperProgressTimer;
  String? _cacheDir;
  String? _lastRecordingPath;
  String _lastDeliveredText = '';
  bool _replaying = false;
  // v3: bubble health / keep-alive.
  bool _keepAliveRunning = false;
  bool _bubbleServiceRunning = false;
  bool _engineRunning = false;
  bool _batteryExempt = false;
  String _bubbleHealth = 'Checking…';
  bool _healthCheckedOnce = false;

  bool _bubbleEnabled = false;
  double _bubbleSize = 64;
  double _bubbleOpacity = 1.0;
  int _bubbleColor = _bubbleColours.first.$2;
  // v4: bubble position is kept by the native service itself.

  bool _a11yEnabled = false;

  // v5: permission pass — one checklist, re-checked on every resume.
  // Nothing here ever throws: a denied permission degrades gracefully
  // and stays visible as missing.
  final List<_PermItem> _permItems = [];
  bool _permissionsLoading = true;
  int get _permGrantedCount => _permItems.where((p) => p.granted).length;
  bool _pendingOverlayGrant = false;
  bool _fixAllActive = false;
  final Set<String> _fixAllAttempted = {};
  // v5: always-save transcripts — every finished transcription is written
  // to local storage BEFORE paste/clipboard, so no path can lose it.
  String? _filesDir;
  List<_SavedTranscript> _savedTranscripts = [];

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    // v4: live bubble actions from MainActivity (engine already up).
    _nativeChannel.setMethodCallHandler(_handleNativeCall);
    _init();
  }

  /// Native -> Dart calls. "bubbleAction" is the v4 tap chain;
  /// "micPermissionResult" is the v5 mic-dialog outcome.
  Future<void> _handleNativeCall(MethodCall call) async {
    if (call.method == 'bubbleAction') {
      await _consumePendingBubbleAction();
    } else if (call.method == 'micPermissionResult') {
      // v5: the mic dialog closed — refresh the checklist right away,
      // and continue a "Fix all" pass if one is running.
      await _refreshPermissions();
      await _continueFixAll();
    }
  }

  @override
  void dispose() {
    WidgetsBinding.instance.removeObserver(this);
    _whisperProgressTimer?.cancel();
    _session?.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    // v4: the native bubble is always visible (it is the stop button) —
    // nothing to show/hide from Dart. On resume, refresh health and pick
    // up any bubble tap that arrived while the engine was starting.
    // v5: also re-check the permission checklist (a Settings screen the
    // user just left may have granted something), finish a pending
    // overlay grant, and continue a "Fix all" pass.
    if (state == AppLifecycleState.resumed) {
      _refreshA11y();
      _refreshHealth();
      _refreshPermissions();
      _handlePendingOverlayGrant();
      _continueFixAll();
      _consumePendingBubbleAction();
    }
  }

  // ---- setup -------------------------------------------------------------

  Future<void> _init() async {
    final prefs = await SharedPreferences.getInstance();
    _bubbleEnabled = prefs.getBool(_bubblePrefKey) ?? false;
    _bubbleSize = prefs.getDouble(_bubbleSizeKey) ?? 64;
    _bubbleOpacity = prefs.getDouble(_bubbleOpacityKey) ?? 1.0;
    _bubbleColor = prefs.getInt(_bubbleColorKey) ?? _bubbleColours.first.$2;
    _activeModelId = prefs.getString(_modelPrefKey) ?? _defaultModelId;
    _languageCode = prefs.getString(_languagePrefKey) ?? _defaultLanguage;
    _grammarOn = prefs.getBool(_grammarPrefKey) ?? false;
    _proofreadVoice = prefs.getBool('proofreadVoice') ?? false;
    _voiceEnabled = prefs.getBool('voiceEnabled') ?? true;
    _refreshA11y();
    _refreshHealth();
    await _refreshPermissions();
    // v5: the microphone is requested on app open, as its own dedicated
    // step, before anything else needs it.
    await _requestMicOnOpen();
    await _loadTranscripts();
    if (_bubbleEnabled) {
      // v4: start the native bubble service (draws the overlay, handles
      // taps in Kotlin — no Dart callback to re-attach).
      await _startBubble();
      // v6: warm the shared background engine now, so a later bubble tap
      // reaches Dart with no Activity launch (no main-app flash).
      try {
        await _nativeChannel.invokeMethod('ensureBackgroundEngine');
      } catch (_) {}
      // v5: confirm the service actually came up (start() now returns a
      // real Boolean); if it did not, the checklist shows the missing
      // overlay permission instead of pretending the bubble is on.
      await _refreshHealth();
    }
    await _prepareModels();
    // v4: a bubble tap may have launched the app while the model was
    // loading — act on it now that the session is ready.
    await _consumePendingBubbleAction();
  }

  Future<void> _refreshA11y() async {
    try {
      final enabled =
          await _nativeChannel.invokeMethod<bool>('isAccessibilityEnabled');
      if (mounted && enabled != null) setState(() => _a11yEnabled = enabled);
    } catch (_) {
      // Native bridge unavailable; paste falls back to clipboard.
    }
  }

  // ---- v5: permission pass --------------------------------------------

  Future<bool> _nativeBool(String method) async {
    try {
      return await _nativeChannel.invokeMethod<bool>(method) ?? false;
    } catch (_) {
      return false;
    }
  }

  /// Re-reads every permission the bubble needs and rebuilds the
  /// checklist. Called on app open and on every resume — a permission
  /// granted in Settings flips to green the moment the user comes back.
  /// Never throws: an unreadable item just shows as missing.
  Future<void> _refreshPermissions() async {
    final mic = await _nativeBool('hasMicPermission');
    final overlay = await _nativeBool('hasOverlayPermission');
    final notif = await _nativeBool('hasNotificationPermission');
    final fgs = await _nativeBool('hasForegroundServicePermission');
    final battery = await _nativeBool('isIgnoringBatteryOptimizations');
    final exact = await _nativeBool('canScheduleExactAlarms');
    final a11y = _a11yEnabled;
    if (!mounted) return;
    setState(() {
      _permItems
        ..clear()
        ..addAll([
          _PermItem(
            id: 'mic',
            title: 'Microphone',
            detail: 'VoiceType cannot hear anything without it.',
            granted: mic,
            fix: _requestMic,
          ),
          _PermItem(
            id: 'overlay',
            title: 'Display over other apps',
            detail: 'This is what lets the floating mic bubble exist.',
            granted: overlay,
            fix: _fixOverlay,
          ),
          _PermItem(
            id: 'notifications',
            title: 'Notifications',
            detail: 'Recording timer and "transcription ready" notices.',
            granted: notif,
            fix: () async {
              try {
                await _nativeChannel.invokeMethod(
                  'requestPostNotificationsPermission',
                );
              } catch (_) {}
            },
          ),
          _PermItem(
            id: 'foreground',
            title: 'Foreground service',
            detail: 'Lets recording keep running while you are in WhatsApp.',
            granted: fgs,
            fix: () async {
              try {
                await _nativeChannel.invokeMethod('openAppSettings');
              } catch (_) {}
            },
          ),
          _PermItem(
            id: 'battery',
            title: 'Ignore battery optimisations',
            detail: 'Stops Android killing the bubble to save battery.',
            granted: battery,
            fix: () async {
              try {
                await _nativeChannel.invokeMethod('requestBatteryExemption');
              } catch (_) {}
            },
          ),
          _PermItem(
            id: 'exactAlarm',
            title: 'Alarms & reminders',
            detail: 'Lets the bubble restart itself if Android kills it.',
            granted: exact,
            fix: () async {
              try {
                await _nativeChannel.invokeMethod(
                  'requestExactAlarmPermission',
                );
              } catch (_) {}
            },
          ),
          _PermItem(
            id: 'accessibility',
            title: 'Accessibility',
            detail: 'Enables inserting dictation, expanding shortcuts and proofreading in supported text fields.',
            granted: a11y,
            fix: () async {
              try {
                await _nativeChannel.invokeMethod(
                  'openAccessibilitySettings',
                );
              } catch (_) {}
            },
          ),
        ]);
      _permissionsLoading = false;
    });
  }

  /// v5: the microphone is requested on app open as its own dedicated
  /// step. If it is permanently denied ("Don't ask again"), the system
  /// dialog will not show — the checklist then offers App settings
  /// instead of asking again pointlessly.
  Future<void> _requestMicOnOpen() async {
    try {
      final granted =
          await _nativeChannel.invokeMethod<bool>('hasMicPermission') ??
          false;
      if (granted) return;
      await _nativeChannel.invokeMethod<String>('requestMicPermission');
    } catch (_) {}
  }

  Future<void> _requestMic() async {
    try {
      final res = await _nativeChannel.invokeMethod<String>(
        'requestMicPermission',
      );
      if (res == 'permanently_denied') {
        _snack('Microphone is blocked — open App settings to allow it.');
        await _nativeChannel.invokeMethod('openAppSettings');
      }
    } catch (_) {}
    await _refreshPermissions();
  }

  Future<void> _fixOverlay() async {
    try {
      await _nativeChannel.invokeMethod('requestOverlayPermission');
      // v5: the Settings screen has only just opened — do NOT re-check
      // immediately (the old code did, always failed, and the tap looked
      // dead). The resume handler below starts the bubble if granted.
      _pendingOverlayGrant = true;
      _snack(
        'Allow "Display over other apps", then come back — the bubble will start.',
      );
    } catch (_) {}
  }

  /// The user came back from the overlay Settings screen: if they
  /// granted it, start the bubble now.
  Future<void> _handlePendingOverlayGrant() async {
    if (!_pendingOverlayGrant) return;
    _pendingOverlayGrant = false;
    final granted = await _nativeBool('hasOverlayPermission');
    if (granted) {
      final ok = await _startBubble();
      if (ok) {
        setState(() => _bubbleEnabled = true);
        final prefs = await SharedPreferences.getInstance();
        await prefs.setBool(_bubblePrefKey, true);
        _snack('Floating mic is on.');
      }
      _refreshHealth();
    }
    await _refreshPermissions();
  }

  /// "Fix all missing": walks the missing items one at a time. Each fix
  /// opens a dialog / Settings screen; the pass continues when the user
  /// comes back (resume -> _continueFixAll). Bounded: each item is
  /// attempted at most once per tap, so a user who keeps denying is
  /// never trapped in a loop of dialogs.
  Future<void> _fixAllPermissions() async {
    _fixAllActive = true;
    _fixAllAttempted.clear();
    await _continueFixAll();
  }

  Future<void> _continueFixAll() async {
    if (!_fixAllActive) return;
    await _refreshPermissions();
    _PermItem? next;
    for (final p in _permItems) {
      if (!p.granted && !_fixAllAttempted.contains(p.id)) {
        next = p;
        break;
      }
    }
    if (next == null) {
      _fixAllActive = false;
      _snack(
        'Permission check done — see the list for anything still missing.',
      );
      return;
    }
    _fixAllAttempted.add(next.id);
    await next.fix();
    // The fix opened a dialog / Settings screen; the rest continues
    // when the user comes back (resumed -> _continueFixAll).
  }

  // ---- v5: always-save transcripts -------------------------------------

  Future<String?> _getFilesDir() async {
    if (_filesDir != null) return _filesDir;
    try {
      _filesDir = await _nativeChannel.invokeMethod<String>('getFilesDirPath');
    } catch (_) {}
    return _filesDir;
  }

  Future<void> _loadTranscripts() async {
    final dir = await _getFilesDir();
    if (dir == null) return;
    try {
      final file = File('$dir/voicetype_transcripts.json');
      if (!await file.exists()) return;
      final raw = await file.readAsString();
      final list = (jsonDecode(raw) as List)
          .map((e) => _SavedTranscript.fromJson(e as Map<String, dynamic>))
          .toList();
      if (mounted) setState(() => _savedTranscripts = list);
    } catch (_) {}
  }

  /// v5: ALWAYS-SAVE. Called FIRST in _deliverText, before paste and
  /// clipboard, and awaited — so even if the app is killed right after
  /// transcription, or paste AND clipboard both fail, the text is on disk
  /// (filesDir, not the cache dir — the system may clear the cache) and
  /// listed in the app under "Saved transcripts". A save failure never
  /// breaks delivery: the text is still on screen and on the clipboard.
  Future<void> _saveTranscript(
    String text, {
    required String source,
    required bool pasted,
  }) async {
    final dir = await _getFilesDir();
    if (dir == null) return;
    final entry = _SavedTranscript(
      time: DateTime.now().toIso8601String(),
      text: text,
      source: source,
      pasted: pasted,
    );
    try {
      // Belt and braces: a plain-text copy of the very last transcript.
      await File('$dir/last_transcript.txt').writeAsString(text);
      final file = File('$dir/voicetype_transcripts.json');
      var all = <_SavedTranscript>[entry, ..._savedTranscripts];
      if (all.length > 50) all = all.sublist(0, 50);
      await _writeTranscripts(file, all);
      if (mounted) setState(() => _savedTranscripts = all);
    } catch (_) {}
  }

  Future<void> _writeTranscripts(File destination, List<_SavedTranscript> entries) async {
    final pending = File('${destination.path}.tmp');
    await pending.writeAsString(jsonEncode(entries.map((entry) => entry.toJson()).toList()), flush: true);
    await pending.rename(destination.path);
  }

  /// The paste landed after the save — mark the newest entry as pasted.
  Future<void> _markLastTranscriptPasted() async {
    if (_savedTranscripts.isEmpty) return;
    final dir = await _getFilesDir();
    if (dir == null) return;
    try {
      final first = _savedTranscripts.first;
      final updated = _SavedTranscript(
        time: first.time,
        text: first.text,
        source: first.source,
        pasted: true,
      );
      final all = <_SavedTranscript>[updated, ..._savedTranscripts.skip(1)];
      await _writeTranscripts(File('$dir/voicetype_transcripts.json'), all);
      if (mounted) setState(() => _savedTranscripts = all);
    } catch (_) {}
  }

  // ---- v3: bubble health / watchdog ----------------------------------

  /// Reads the real native-bubble / battery state from Android.
  /// If the bubble should be on but its service is gone, restarts it once.
  /// v4: "keep-alive" and "bubble service" are the same native service now.
  Future<void> _refreshHealth({bool attemptRestart = true}) async {
    try {
      // The user may have closed the bubble by dragging it to the X, which
      // the native service records in SharedPreferences — re-read it.
      final prefs = await SharedPreferences.getInstance();
      final enabledNow = prefs.getBool(_bubblePrefKey) ?? false;
      final bubbleSvc =
          await _nativeChannel.invokeMethod<bool>('isBubbleServiceRunning') ??
          false;
      final engineOk =
          await _nativeChannel.invokeMethod<bool>('isEngineRunning') ??
          false;
      final exempt =
          await _nativeChannel.invokeMethod<bool>(
            'isIgnoringBatteryOptimizations',
          ) ??
          false;
      if (!mounted) return;
      setState(() {
        _bubbleEnabled = enabledNow;
        _keepAliveRunning = bubbleSvc;
        _bubbleServiceRunning = bubbleSvc;
        _engineRunning = engineOk;
        _batteryExempt = exempt;
        _bubbleHealth = !enabledNow
            ? 'Bubble off'
            : bubbleSvc
            ? 'Bubble: Alive'
            : 'Bubble: Dead — tap Restart';
      });
      if (attemptRestart &&
          _healthCheckedOnce &&
          enabledNow &&
          !bubbleSvc &&
          _modelReady) {
        await _startBubble();
        await _refreshHealth(attemptRestart: false);
      }
      // v5: the bubble was closed (dragged to the X) while recording —
      // the native service stored a pending "stop"; consume it now so the
      // session actually stops instead of recording with no UI.
      if (!enabledNow && _recording) {
        await _consumePendingBubbleAction();
      }
      _healthCheckedOnce = true;
    } catch (_) {
      // Native bridge unavailable; health row keeps its last value.
    }
  }

  // ---- v4: native bubble state + tap actions ---------------------------

  /// Tells the native bubble what state to show (teal idle / red recording
  /// / amber processing). Fire-and-forget — the service already changed
  /// colour/timer on the tap itself, this just confirms it from Dart.
  Future<void> _setBubbleState(String state) async {
    try {
      await _nativeChannel.invokeMethod('setBubbleState', {'state': state});
    } catch (_) {}
  }

  /// Acts on a bubble tap ("start"/"stop"). Called live from MainActivity
  /// when the engine is up, or from _consumePendingBubbleAction() when the
  /// tap launched a dead app and the model has only just become ready.
  /// v5: every path that refuses an action pushes Dart's TRUE state back
  /// to the native bubble (_syncBubbleState) — before, a refused "start"
  /// left the bubble stuck on red "starting", and a "stop" for a
  /// recording that never began was silently dropped, leaving the bubble
  /// red forever. Dart is the single source of truth for recording state.
  Future<void> _handleBubbleAction(String action) async {
    if (action == 'stop') {
      if (_recording) {
        await _stopRecording();
      } else {
        // Reconcile: the native bubble thinks something is recording but
        // Dart is idle (failed start, bubble closed mid-recording, or a
        // tap that raced a stop). Push the true state and make sure the
        // mic service is really off.
        await _syncBubbleState();
        try {
          await _nativeChannel.invokeMethod('stopRecordingService');
        } catch (_) {}
      }
      return;
    }
    // action == 'start'
    if (_recording) return;
    if (!_voiceEnabled) {
      await _nativeChannel.invokeMethod('clearDictationTarget');
      await _syncBubbleState();
      return;
    }
    if (_appState == _AppState.processing || _replaying) {
      // Cannot start now — push the true state so the bubble does not
      // stay stuck on "starting" (it already turned red on the tap).
      await _syncBubbleState();
      return;
    }
    if (!_modelReady || _session == null) {
      await _nativeChannel.invokeMethod('clearDictationTarget');
      await _syncBubbleState();
      try {
        await _nativeChannel.invokeMethod('showNotification', {
          'title': 'VoiceType needs a Whisper model',
          'body': 'Open Models to download or select a speech model.',
        });
      } catch (_) {}
      return;
    }
    // v5: mic check before starting from a bubble tap. If it is missing,
    // keep the action stored so the resume re-check retries it after the
    // user grants the permission, and ask for the permission now.
    final micOk = await _nativeBool('hasMicPermission');
    if (!micOk) {
      try {
        await _nativeChannel.invokeMethod(
          'setPendingBubbleAction',
          {'action': 'start'},
        );
      } catch (_) {}
      await _requestMic();
      await _syncBubbleState();
      return;
    }
    await _startRecording(background: true, fromBubble: true);
  }

  /// v5: push Dart's TRUE state to the native bubble — the single source
  /// of truth for what is actually happening. Called whenever Dart refuses
  /// or finishes an action, so the bubble can never disagree with reality.
  Future<void> _syncBubbleState() async {
    final state = _recording
        ? 'recording'
        : switch (_appState) {
            _AppState.processing => 'processing',
            _AppState.failed => 'failed',
            _ => 'idle',
          };
    await _setBubbleState(state);
  }

  /// Consumes a stored bubble tap action, if any. Safe to call on resume:
  /// the action is cleared when taken, so it can never fire twice.
  Future<void> _consumePendingBubbleAction() async {
    if (_consumingBubbleAction) return;
    _consumingBubbleAction = true;
    try {
      while (mounted) {
        final pending = await _nativeChannel.invokeMethod<String>('getPendingBubbleAction');
        if (pending == null || (pending == 'start' && _models == null)) return;
        final action = await _nativeChannel.invokeMethod<String>('takePendingBubbleAction');
        if (action == 'start' || action == 'stop') {
          await _handleBubbleAction(action!);
        }
      }
    } catch (_) {
      await _syncBubbleState();
    } finally {
      _consumingBubbleAction = false;
    }
  }

  // ---- v3: live text + live level ----------------------------------------

  void _onLiveText() {
    if (!mounted || _session == null) return;
    final live = _session!.text.value;
    final settled = _grammarOn && !_proofreadVoice
        ? cleanupGrammar(live.settled)
        : live.settled;
    final interim = live.interim;
    final full = interim.isEmpty
        ? settled
        : settled.isEmpty
        ? interim
        : '$settled $interim';
    setState(() {
      _text = full;
      _interimText = interim;
    });
  }

  void _onLevel() {
    if (!mounted || _session == null || !_recording) return;
    final now = DateTime.now();
    if (now.difference(_lastLevelUi).inMilliseconds < 250) return;
    _lastLevelUi = now;
    final prob = _session!.level.value.probability;
    setState(() {
      _levelProb = prob;
      _hearing = prob > 0.5;
    });
  }

  // ---- v3: timer + notification state ------------------------------------

  void _startTimer() {
    _timer?.cancel();
    _elapsedSeconds = 0;
    _timer = Timer.periodic(const Duration(seconds: 1), (_) {
      if (!mounted) return;
      setState(() => _elapsedSeconds++);
      _pushStateToNotification();
    });
  }

  void _stopTimer() {
    _timer?.cancel();
    _timer = null;
  }

  Future<void> _pushStateToNotification() async {
    if (!_recording && _appState != _AppState.processing) return;
    try {
      await _nativeChannel.invokeMethod('updateRecordingNotification', {
        'state': _appState.name,
        'elapsedSeconds': _elapsedSeconds,
      });
    } catch (_) {}
  }

  // ---- v3: saved recordings ----------------------------------------------

  Future<String?> _getCacheDir() async {
    if (_cacheDir != null) return _cacheDir;
    try {
      _cacheDir = await _nativeChannel.invokeMethod<String>('getCacheDirPath');
    } catch (_) {}
    return _cacheDir;
  }

  /// Path for the recording about to start. The previous recording is NOT
  /// deleted yet — it is rotated into the rec1 slot only after this one
  /// stops cleanly, so a failed start never destroys the last good audio.
  Future<String?> _newRecordingPath() async {
    final dir = await _getCacheDir();
    if (dir == null) return null;
    return '$dir/voicetype_rec_new.wav';
  }

  /// After a clean stop, rotate rec_new -> rec1 (rec1 -> rec2 -> rec3).
  /// Keeps the last 3 recordings on the phone for Retry.
  Future<void> _finishRecordingFile() async {
    final dir = _cacheDir;
    if (dir == null) return;
    try {
      final fresh = File('$dir/voicetype_rec_new.wav');
      if (!await fresh.exists() || await fresh.length() <= 100) return;
      final f3 = File('$dir/voicetype_rec3.wav');
      final f2 = File('$dir/voicetype_rec2.wav');
      final f1 = File('$dir/voicetype_rec1.wav');
      if (await f3.exists()) await f3.delete();
      if (await f2.exists()) await f2.rename(f3.path);
      if (await f1.exists()) await f1.rename(f2.path);
      await fresh.rename(f1.path);
      _lastRecordingPath = f1.path;
    } catch (_) {}
  }

  Future<void> _prepareModels() async {
    setState(() {
      _status = 'Loading Whisper models…';
      _error = null;
    });
    try {
      final models = await ModelManager.open();
      _models = models;
      // Every Whisper model the engine can load, smallest first.
      _whisperModels = models.available
          .where((d) => d.family == 'whisper')
          .toList()
        ..sort((a, b) => a.sizeBytes.compareTo(b.sizeBytes));
      models.installed.addListener(() {
        if (mounted) {
          setState(() => _modelStatuses = models.installed.value);
        }
      });
      _modelStatuses = models.installed.value;
      final active = ModelId(_activeModelId);
      if (_modelStatuses[active] == ModelStatus.installed) {
        await _openSession(active);
      } else if (mounted) {
        setState(() => _status = 'Download a Whisper model in Models to start dictation.');
      }
    } catch (e) {
      _fail('Could not set up Whisper. Check your connection and reopen the app.\n$e');
    }
  }

  /// Loads [id] (downloading it first if needed) and opens a session on it.
  Future<void> _openSession(ModelId id) async {
    final models = _models;
    if (models == null || _loadingWhisper || _recording || _starting || _stopping || _replaying) return;
    _loadingWhisper = true;
    setState(() {
      _modelReady = false;
      _status = 'Loading Whisper model…';
      _error = null;
    });
    try {
      final model = await models.ensure(id);
      await _session?.dispose();
      final session = await TranscribeSession.open(model);
      // v3: live text (settled + interim) and the mic level meter.
      session.text.addListener(_onLiveText);
      session.level.addListener(_onLevel);
      session.utterances.listen(
        (_) {},
        onError: (Object e) {
          if (mounted) {
            setState(() {
              _error = 'Transcription error: $e';
              _appState = _AppState.failed;
              _status = 'Transcription failed — tap Retry';
            });
          }
        },
      );
      _session = session;
      _activeModelId = id.value;
      final prefs = await SharedPreferences.getInstance();
      await prefs.setString(_modelPrefKey, id.value);
      if (mounted) {
        setState(() {
          _modelReady = true;
          _status = 'Ready — hold the mic and speak';
        });
      }
    } on InsufficientStorageException {
      _fail('Not enough storage for this model. Free some space and try again.');
    } on DownloadCancelledException {
      _fail('Model download was cancelled. Try the download again.');
    } catch (e) {
      _fail('Could not load the Whisper model. Check your connection and try again.\n$e');
      } finally {
      _loadingWhisper = false;
    }
  }

  void _watchWhisperDownloads() {
    _whisperProgressTimer ??= Timer.periodic(const Duration(milliseconds: 400), (timer) {
      if (!mounted || _whisperDownloads.isEmpty) {
        timer.cancel();
        _whisperProgressTimer = null;
        return;
      }
      setState(() {
        for (final id in _whisperDownloads.keys) {
          final progress = _models?.progressOf(id)?.value.fraction;
          if (progress != null) _downloadProgress[id.value] = progress;
        }
      });
    });
  }

  void _fail(String message) {
    if (mounted) {
      setState(() {
        _error = message;
        _status = 'Model not ready';
      });
    }
  }

  void _snack(String message) {
    if (!mounted) return;
    ScaffoldMessenger.of(context).showSnackBar(SnackBar(content: Text(message)));
  }

  // ---- language ----------------------------------------------------------

  /// Whisper language hint for this run, or null for auto-detect.
  String? get _languageHint =>
      _languageCode == 'auto' ? null : _languageCode;

  bool _isEnModel(String id) => id.contains('.en-');

  /// 'whisper-base.en-Q8_0' -> 'whisper-base-Q8_0', or null if no such model.
  String? _multilingualCounterpart(String id) {
    if (!_isEnModel(id)) return null;
    final other = id.replaceFirst('.en-', '-');
    return _models?.catalog[ModelId(other)] == null ? null : other;
  }

  /// 'whisper-base-Q8_0' -> 'whisper-base.en-Q8_0', or null if no such model.
  String? _enCounterpart(String id) {
    if (_isEnModel(id)) return null;
    final other = id.replaceFirst('-Q', '.en-Q');
    if (other == id) return null; // e.g. F16/F32 variants have no '.en'
    return _models?.catalog[ModelId(other)] == null ? null : other;
  }

  Future<void> _onLanguageChanged(String? code) async {
    if (code == null || code == _languageCode || _loadingWhisper || _starting || _stopping || _recording || _replaying) return;
    // English-only models reject any hint other than 'en', so switch to the
    // multilingual model first when leaving English.
    if (code != 'en' && code != 'auto' && _isEnModel(_activeModelId)) {
      final other = _multilingualCounterpart(_activeModelId);
      if (other != null) {
        _snack('Switching to the multilingual model for this language…');
        final id = ModelId(other);
        if (_modelStatuses[id] == ModelStatus.installed) {
          await _openSession(id);
        } else {
          await _downloadModel(id, select: true);
        }
        if (_activeModelId != other || !_modelReady) return;
      }
    }
    // Going to English: prefer the English-only model if it is already
    // downloaded (it cannot mis-hear another language). Otherwise the
    // multilingual model + the 'en' hint does the same job.
    if (code == 'en' && !_isEnModel(_activeModelId)) {
      final other = _enCounterpart(_activeModelId);
      if (other != null &&
          _modelStatuses[ModelId(other)] == ModelStatus.installed) {
        await _openSession(ModelId(other));
      }
    }
    setState(() => _languageCode = code);
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(_languagePrefKey, code);
  }

  // ---- recording ---------------------------------------------------------

  Future<void> _startRecording({
    required bool background,
    bool fromBubble = false,
  }) async {
    if (!_voiceEnabled || _starting || _stopping || _replaying || _recording || _loadingWhisper) return;
    _starting = true;
    var reserved = false;
    try {
      reserved = await _nativeBool('beginVoiceWork');
      if (!reserved) {
        await _syncBubbleState();
        return;
      }
      if (!fromBubble) await _nativeChannel.invokeMethod('clearDictationTarget');
      await _startReservedRecording(background: background);
    } finally {
      _starting = false;
      if (reserved && !_recording) {
        await _nativeChannel.invokeMethod('endVoiceWork');
        await _nativeChannel.invokeMethod('clearDictationTarget');
        await _syncBubbleState();
      }
      if (_stopAfterStart) {
        _stopAfterStart = false;
        if (_recording) await _stopRecording();
      }
    }
  }

  Future<void> _startReservedRecording({required bool background}) async {
    _bubbleRecording = background;
    if (!_modelReady || _session == null) {
      _snack('Wait for the Whisper model to finish downloading first.');
      return;
    }
    if (_recording) return;
    // v5: hard-bound mic check BEFORE touching the session — a missing
    // mic used to throw inside session.start() and leave the bubble
    // stuck on red. Bail cleanly and tell the user what is missing.
    final micOk = await _nativeBool('hasMicPermission');
    if (!micOk) {
      _setBubbleState('idle');
      _snack('Microphone permission is missing — allow it to record.');
      await _requestMic();
      return;
    }
    // v3: save this recording to a WAV as it arrives (engine's recordTo),
    // so a failed transcription can be retried without re-recording.
    final recordTo = await _newRecordingPath();
    setState(() {
      _text = '';
      _interimText = '';
        _levelProb = 0;
      _hearing = false;
      _recording = true;
      _appState = _AppState.recording;
      _status = background
          ? 'Listening in the background… speak now'
          : 'Listening… speak now';
      _error = null;
    });
    _startTimer();
    // v3: the mic foreground service runs for every recording (not only
    // background ones) — its notification is the recording/processing
    // indicator with the live timer. v4: confirm the state to the native
    // bubble (it already turned red on the tap itself).
    // v5: startRecordingService now returns a real Boolean — false means
    // the service refused to start (mic missing / background-start ban).
    // Roll the UI back instead of recording with no service behind it.
    _setBubbleState('recording');
    bool svcOk = false;
    try {
      svcOk =
          await _nativeChannel.invokeMethod<bool>('startRecordingService') ??
          false;
    } catch (_) {}
    if (!svcOk) {
      await _endRecordingUi();
      _setBubbleState('failed');
      setState(() {
        _appState = _AppState.failed;
        _status = 'Ready';
        _error =
            'Could not start the microphone service. Check the microphone permission in the list above and try again.';
      });
      return;
    }
    _pushStateToNotification();
    try {
      await _session!.start(language: _languageHint, recordTo: recordTo);
    } catch (e) {
      await _endRecordingUi();
      _setBubbleState('failed');
      setState(() {
        _appState = _AppState.failed;
        _status = 'Ready';
        _error =
            'Could not start the microphone. Allow microphone permission and try again.\n$e';
      });
      return;
    }
    // v6: a bubble tap NO LONGER launches the app — the tap reaches
    // Dart through the shared background engine, so VoiceType never came
    // to the front and there is nothing to move back from. The native
    // bubble + notification stay visible as the stop button. (The old
    // 700 ms moveTaskToBack dance is deleted, not just commented out.)
  }

  Future<void> _stopRecording() async {
    if (_starting) {
      _stopAfterStart = true;
      return;
    }
    if (_stopping || !_recording || _session == null) return;
    _stopping = true;
    _stopTimer();
    setState(() {
      _appState = _AppState.processing;
      _status = 'Processing…';
    });
    _setBubbleState('processing');
    _pushStateToNotification();
    try {
      try {
        await _session!.stop();
      } catch (e) {
        _error = 'Transcription stopped with an error: $e';
      }
      await _finishRecordingFile();
      await _endRecordingUi();
      await _deliverText(source: _bubbleRecording ? 'bubble' : 'app');
      if (_bubbleEnabled) await _nativeChannel.invokeMethod('updateNativeBubble');
    } finally {
      _stopping = false;
      await _nativeChannel.invokeMethod('endVoiceWork');
      await _nativeChannel.invokeMethod('clearDictationTarget');
    }
  }

  /// Retry: re-send the last good text, or re-transcribe the saved WAV.
  Future<void> _retry() async {
    if (_lastDeliveredText.trim().isNotEmpty) {
      try {
        await _nativeChannel.invokeMethod<void>('copyText', {'text': _lastDeliveredText});
        _snack('The last transcript was copied.');
      } catch (_) {
        _snack('Open Saved transcripts to copy the last result.');
      }
      return;
    }
    await _retryFromRecording();
  }

  Future<void> _retryFromRecording() async {
    final path = _lastRecordingPath;
    if (_session == null || !_modelReady || path == null) {
      _snack('No saved recording to retry from yet.');
      return;
    }
    final file = File(path);
    if (!await file.exists() || await file.length() <= 100) {
      _snack('Saved recording is missing or empty.');
      return;
    }
    if (_recording || _replaying || _stopping || _starting) return;
    if (!await _nativeBool('beginVoiceWork')) return;
    setState(() {
      _replaying = true;
      _appState = _AppState.processing;
      _status = 'Retrying from the saved recording…';
      _error = null;
    });
    _startTimer();
    try {
      // replay() re-runs the same live pipeline over the saved audio.
      // It clears the live text first and rebuilds it, so keep the old
      // text to restore if the retry comes back empty.
      final previous = _text;
      final audio = Wav.read(path);
      await _session!.replay(audio);
      if (_text.trim().isEmpty && previous.trim().isNotEmpty) {
        setState(() => _text = previous);
      }
      await _deliverText(source: 'retry');
    } catch (e) {
      if (mounted) {
        setState(() {
          _appState = _AppState.failed;
          _error = 'Retry failed: $e';
          _status = 'Retry failed';
        });
      }
    } finally {
      _stopTimer();
      if (mounted) setState(() => _replaying = false);
      await _nativeChannel.invokeMethod('endVoiceWork');
    }
  }

  /// Shared tail of stopping: timer off, mic service off. v3: the bubble
  /// is NOT restarted here — the plugin has no live-update call, and the
  /// stop/start restart was part of what killed it. State is shown in the
  /// notification and the app instead.
  Future<void> _endRecordingUi() async {
    _stopTimer();
    if (mounted) {
      setState(() {
        _recording = false;
      });
    } else {
      _recording = false;
    }
    try {
      await _nativeChannel.invokeMethod('stopRecordingService');
    } catch (_) {}
  }

  Future<void> _toggleRecording() async {
    if (_recording) {
      await _stopRecording();
    } else {
      await _startRecording(background: false);
    }
  }

  /// Tries the Accessibility paste for [text]. Returns true if it landed.
  /// v4: extracted so a bubble stop can retry it after moving back to the
  /// app the user was in (see _stopRecording).
  Future<bool> _attemptPaste(String text) async {
    try {
      final pasted =
          await _nativeChannel.invokeMethod<bool>(
            'pasteText',
            {'text': text},
          ) ??
          false;
      if (pasted && mounted) {
        setState(() {
          _appState = _AppState.ready;
          _status = 'Pasted into the original field';
        });
        _snack('Pasted into the app you were using.');
      }
      return pasted;
    } catch (_) {
      return false;
    }
  }

  /// Delivers the finished text: paste into the app the user was in if
  /// possible, otherwise copy to the clipboard + notify. The text is always
  /// kept on the main screen too, so it is never lost.
  /// Returns true if the text was pasted. (v4: return value only — the
  /// paste/copy behaviour itself is unchanged from v3.)
  /// v5: the text is SAVED to local storage FIRST (awaited), before paste
  /// and clipboard — see _saveTranscript. No path can lose a transcription.
  Future<bool> _deliverText({String source = 'app'}) async {
    var text = _text.trim();
    if (text.isEmpty) {
      _setBubbleState('failed');
      if (mounted) {
        setState(() {
          _appState = _AppState.failed;
          _status =
              'Nothing heard — tap Retry to re-transcribe the saved recording';
        });
      }
      try {
        await _nativeChannel.invokeMethod('showNotification', {
          'title': 'VoiceType — nothing heard',
          'body': 'Tap to open VoiceType and retry from the saved recording.',
        });
      } catch (_) {}
      return false;
    }
    await _saveTranscript(text, source: source, pasted: false);
    if (_proofreadVoice) {
      try {
        final corrected = await _nativeChannel.invokeMethod<String>('correctVoice', {'text': text});
        if (corrected != null && corrected.isNotEmpty) text = corrected;
      } catch (_) {}
    }
    _lastDeliveredText = text;
    if (mounted) setState(() => _text = text);
    final pasted = source == 'bubble' && await _attemptPaste(text);
    if (pasted) {
      await _markLastTranscriptPasted();
    } else {
      try {
        await _nativeChannel.invokeMethod<void>('copyText', {'text': text});
      } catch (_) {}
    }
    if (mounted) {
      if (pasted) {
        _setBubbleState('idle');
        // _attemptPaste already set the ready status + snackbar.
      } else {
        _setBubbleState('idle');
        setState(() {
          _appState = _AppState.ready;
          _status =
              'Transcript saved. Paste from the clipboard or open Saved transcripts.';
        });
        _snack('Copied to the clipboard.');
        try {
          await _nativeChannel.invokeMethod('showNotification', {
            'title': 'VoiceType — transcription ready',
            'body': 'Open VoiceType to review your saved transcript.',
          });
        } catch (_) {}
      }
    }
    return pasted;
  }

  // ---- floating bubble (v4: NATIVE — see NativeBubbleService.kt) --------

  /// v4: starts the NATIVE bubble service. There is no Dart tap handler
  /// any more — the native service handles the tap in Kotlin (turns red +
  /// starts the timer + launches the app), and the action arrives here as
  /// _handleBubbleAction() — live via MainActivity, or as a stored pending
  /// action consumed on init/resume.
  Future<bool> _startBubble() async {
    try {
      final ok =
          await _nativeChannel.invokeMethod<bool>('startNativeBubble') ??
          false;
      return ok;
    } catch (_) {
      return false;
    }
  }

  /// Pushes size / opacity / colour to the running native bubble.
  /// v4: no stop/start restart — the service updates its view live, and
  /// restarting is what killed the v2/v3 bubble.
  Future<void> _applyBubble() async {
    if (!_bubbleEnabled) return;
    await _saveBubblePrefs();
    try {
      await _nativeChannel.invokeMethod('updateNativeBubble');
    } catch (_) {}
  }

  Future<void> _toggleBubble() async {
    if (_bubbleEnabled) {
      try {
        await _nativeChannel.invokeMethod('stopNativeBubble');
      } catch (_) {}
      setState(() => _bubbleEnabled = false);
      final prefs = await SharedPreferences.getInstance();
      await prefs.setBool(_bubblePrefKey, false);
      _refreshHealth();
      return;
    }
    // v4: overlay permission via the native bridge (no plugin). This is
    // the one permission the bubble needs, and it is requested here.
    final hasOverlay = await _nativeBool('hasOverlayPermission');
    if (!hasOverlay) {
      // v5: do NOT re-check the permission right after opening Settings
      // — the screen has only just opened, so the instant re-check always
      // failed and the tap looked dead. _handlePendingOverlayGrant()
      // (on resume) starts the bubble if the user granted it.
      _pendingOverlayGrant = true;
      await _nativeChannel.invokeMethod('requestOverlayPermission');
      _snack(
        'Allow "Display over other apps", then come back — the bubble will start.',
      );
      return;
    }
    try {
      await _nativeChannel.invokeMethod('requestPostNotificationsPermission');
    } catch (_) {}
    final ok = await _startBubble();
    if (ok) {
      setState(() => _bubbleEnabled = true);
      final prefs = await SharedPreferences.getInstance();
      await prefs.setBool(_bubblePrefKey, true);
      _refreshHealth();
    } else {
      _snack('Could not start the floating mic. Try again from the app.');
    }
  }

  Future<void> _saveBubblePrefs() async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setDouble(_bubbleSizeKey, _bubbleSize);
    await prefs.setDouble(_bubbleOpacityKey, _bubbleOpacity);
    await prefs.setInt(_bubbleColorKey, _bubbleColor);
  }

  // ---- models ------------------------------------------------------------

  Future<void> _downloadModel(ModelId id, {bool select = false}) async {
    if (_recording) {
      _snack('Stop recording first — downloading and transcribing at once is too much for the phone.');
      return;
    }
    final models = _models;
    if (models == null) return;
    if (_whisperDownloads.containsKey(id)) return;
    final cancel = CancelToken();
    setState(() {
      _whisperDownloads[id] = cancel;
      _status = 'Downloading Whisper model…';
    });
    _watchWhisperDownloads();
    try {
      await models.ensure(id, cancel: cancel);
      if ((select || !_modelReady) && !_recording && !_stopping && !_replaying) {
        await _openSession(id);
      } else if (mounted) {
        setState(() => _status = 'Ready');
      }
    } on DownloadCancelledException {
      if (mounted) setState(() => _status = 'Download cancelled');
    } catch (e) {
      _snack('Download failed. Check storage or your connection and try again.\n$e');
      if (mounted) setState(() => _status = 'Whisper download failed');
    } finally {
      if (mounted) {
        setState(() {
          _whisperDownloads.remove(id);
          _downloadProgress.remove(id.value);
        });
      }
    }
  }

  Future<void> _deleteWhisper(ModelDescriptor descriptor) async {
    if (!await confirmAction(context, 'Delete Whisper model?',
      'You can download this model again from Models.', 'Delete') || !mounted) {
      return;
    }
    try {
      await _models?.remove(descriptor.id);
    } catch (_) {
      _snack('Could not delete the model. Try again after the download finishes.');
    }
  }

  Future<void> _useModel(ModelId id) async {
    if (_recording) {
      _snack('Stop recording first.');
      return;
    }
    if (id.value == _activeModelId && _modelReady) return;
    if (_isEnModel(id.value) && _languageCode != 'en' && _languageCode != 'auto') {
      _snack('Choose English or Auto-detect before using an English-only model.');
      return;
    }
    await _openSession(id);
  }

  String _modelSize(ModelDescriptor d) {
    final mb = d.sizeBytes / 1048576;
    return mb >= 100 ? '${mb.round()} MB' : '${mb.toStringAsFixed(0)} MB';
  }

  bool _modelIsEn(ModelDescriptor d) => d.variant.contains('.en');

  // ---- UI ----------------------------------------------------------------

  String get _stateLabel => switch (_appState) {
    _AppState.idle => 'Idle',
    _AppState.recording => '● Recording',
    _AppState.processing => 'Processing…',
    _AppState.ready => 'Ready',
    _AppState.failed => 'Failed — Retry available',
  };

  Color get _stateColor => switch (_appState) {
    _AppState.idle => Colors.grey,
    _AppState.recording => Colors.red,
    _AppState.processing => Colors.amber.shade700,
    _AppState.ready => Colors.green,
    _AppState.failed => Colors.red,
  };

  void _copyText() {
    if (_text.trim().isEmpty) return;
    try {
      Clipboard.setData(ClipboardData(text: _text.trim()));
    } catch (_) {
      return;
    }
    _snack('Copied');
  }

  @override
  Widget build(BuildContext context) {
    final hasText = _text.trim().isNotEmpty;
    final activeDescriptor = _models?.catalog[ModelId(_activeModelId)];
    return Scaffold(
      appBar: AppBar(
        title: const Text('VoiceType'),
        actions: [
          PopupMenuButton<String>(
            onSelected: (section) async {
              if (section == 'Shortcuts') {
                await Navigator.of(context).push(MaterialPageRoute<void>(builder: (_) => const ShortcutPage()));
                return;
              }
              final target = section == 'Models' ? _modelsSection.currentContext : _settingsSection.currentContext;
              if (target != null) await Scrollable.ensureVisible(target, duration: const Duration(milliseconds: 220));
            },
            itemBuilder: (_) => [
              for (final section in ['Shortcuts', 'Models', 'Settings'])
                PopupMenuItem(value: section, child: Text(section)),
            ],
          ),
        ],
      ),
      body: SafeArea(
        child: SingleChildScrollView(
          padding: const EdgeInsets.all(20),
          child: Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Row(
                children: [
                  Container(
                    width: 12,
                    height: 12,
                    decoration: BoxDecoration(
                      shape: BoxShape.circle,
                      color: _stateColor,
                    ),
                  ),
                  const SizedBox(width: 8),
                  Text(
                    _stateLabel,
                    style: Theme.of(context).textTheme.titleMedium,
                  ),
                  const Spacer(),
                  Text(
                    _mmSs(_elapsedSeconds),
                    style: const TextStyle(
                      fontSize: 22,
                      fontWeight: FontWeight.bold,
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 4),
              Text(_status, style: Theme.of(context).textTheme.bodyMedium),
              const SizedBox(height: 8),
              if (!_modelReady)
                TextButton(
                  onPressed: () {
                    final target = _modelsSection.currentContext;
                    if (target != null) Scrollable.ensureVisible(target);
                  },
                  child: const Text('Open models'),
                ),
              if (_error != null) ...[
                const SizedBox(height: 8),
                Text(_error!, style: const TextStyle(color: Colors.red)),
              ],
              const SizedBox(height: 16),
              // ---- v5: permission checklist ----
              // One list of everything the floating mic needs. Re-checked
              // on every app open / resume; a missing item shows its fix
              // right here. Nothing is ever requested twice without reason,
              // and a denial never crashes anything — it just stays listed.
              Card(
                child: ExpansionTile(
                  leading: Icon(
                    !_permissionsLoading &&
                            _permItems.isNotEmpty &&
                            _permGrantedCount == _permItems.length
                        ? Icons.check_circle
                        : Icons.warning_amber,
                    color:
                        !_permissionsLoading &&
                            _permItems.isNotEmpty &&
                            _permGrantedCount == _permItems.length
                        ? Colors.green
                        : Colors.orange,
                  ),
                  title: Text(
                    _permissionsLoading
                        ? 'Permissions — checking…'
                        : 'Permissions — $_permGrantedCount/${_permItems.length} granted',
                  ),
                  subtitle: const Text(
                    'Everything the floating mic needs. Fix what is missing here.',
                  ),
                  children: [
                    ..._permItems.map(
                      (item) => ListTile(
                        leading: Icon(
                          item.granted
                              ? Icons.check_circle
                              : Icons.warning_amber,
                          color: item.granted ? Colors.green : Colors.orange,
                        ),
                        title: Text(item.title),
                        subtitle: Text(item.detail),
                        trailing: item.granted
                            ? const Text(
                                'OK',
                                style: TextStyle(color: Colors.green),
                              )
                            : FilledButton(
                                onPressed: item.fix,
                                child: const Text('Fix'),
                              ),
                      ),
                    ),
                    ListTile(
                      title: const Text('Samsung background settings'),
                      subtitle: const Text('Optional. Add VoiceType to Never sleeping apps if the floating mic stops in the background.'),
                      trailing: TextButton(
                        onPressed: () => _nativeChannel.invokeMethod('openSamsungBatterySettings'),
                        child: const Text('Open'),
                      ),
                    ),
                    Padding(
                      padding: const EdgeInsets.fromLTRB(16, 0, 16, 12),
                      child: Row(
                        children: [
                          Expanded(
                            child: OutlinedButton.icon(
                              onPressed: _fixAllPermissions,
                              icon: const Icon(Icons.auto_fix_high),
                              label: const Text('Fix all missing'),
                            ),
                          ),
                          const SizedBox(width: 12),
                          Expanded(
                            child: OutlinedButton.icon(
                              onPressed: _refreshPermissions,
                              icon: const Icon(Icons.refresh),
                              label: const Text('Check again'),
                            ),
                          ),
                        ],
                      ),
                    ),
                  ],
                ),
              ),
              const SizedBox(height: 16),
              // Transcribed text.
              Container(
                height: 200,
                padding: const EdgeInsets.all(16),
                decoration: BoxDecoration(
                  border: Border.all(color: Colors.grey.shade300),
                  borderRadius: BorderRadius.circular(12),
                ),
                child: SingleChildScrollView(
                  child: SelectableText(
                    hasText ? _text : 'Your words will appear here.',
                    style: const TextStyle(fontSize: 20, height: 1.5),
                  ),
                ),
              ),
              const SizedBox(height: 16),
              // Big mic: hold to talk, or tap to start/stop.
              Center(
                child: GestureDetector(
                  onTap: _toggleRecording,
                  onLongPressStart: (_) {
                    _startRecording(background: false);
                  },
                  onLongPressEnd: (_) {
                    _stopRecording();
                  },
                  child: AnimatedContainer(
                    duration: const Duration(milliseconds: 150),
                    width: 96,
                    height: 96,
                    decoration: BoxDecoration(
                      shape: BoxShape.circle,
                      color: _appState == _AppState.processing
                          ? Colors.amber.shade700
                          : _recording
                          ? Colors.red
                          : Colors.teal,
                    ),
                    child: Icon(
                      _appState == _AppState.processing
                          ? Icons.hourglass_top
                          : _recording
                          ? Icons.stop
                          : Icons.mic,
                      size: 44,
                      color: Colors.white,
                    ),
                  ),
                ),
              ),
              const SizedBox(height: 8),
              Text(
                _mmSs(_elapsedSeconds),
                textAlign: TextAlign.center,
                style: const TextStyle(
                  fontSize: 32,
                  fontWeight: FontWeight.bold,
                ),
              ),
              const SizedBox(height: 4),
              Text(
                _recording
                    ? (_hearing
                        ? '● Hearing you… tap mic to stop'
                        : 'Listening… speak now (tap mic to stop)')
                    : _appState == _AppState.processing
                    ? 'Processing… please wait'
                    : _appState == _AppState.failed
                    ? 'Failed — tap Retry below'
                    : 'Hold the mic, or tap it to start / stop',
                textAlign: TextAlign.center,
              ),
              if (_recording) ...[
                const SizedBox(height: 8),
                LinearProgressIndicator(value: _levelProb),
                const SizedBox(height: 4),
                Text(
                  _hearing
                      ? 'Voice detected'
                      : 'No voice yet — check the mic',
                  textAlign: TextAlign.center,
                  style: const TextStyle(color: Colors.grey, fontSize: 12),
                ),
              ],
              if (_recording && _interimText.isNotEmpty) ...[
                const SizedBox(height: 8),
                Text(
                  'Live: $_interimText',
                  textAlign: TextAlign.center,
                  style: const TextStyle(
                    color: Colors.grey,
                    fontStyle: FontStyle.italic,
                  ),
                ),
              ],
              const SizedBox(height: 16),
              Row(
                children: [
                  Expanded(
                    child: FilledButton.icon(
                      onPressed: hasText ? _copyText : null,
                      icon: const Icon(Icons.copy),
                      label: const Text('Copy'),
                    ),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: OutlinedButton.icon(
                      onPressed: _toggleBubble,
                      icon: const Icon(Icons.bubble_chart_outlined),
                      label: Text(_bubbleEnabled ? 'Bubble: ON' : 'Floating mic: OFF'),
                    ),
                  ),
                ],
              ),
              if (_appState == _AppState.failed ||
                  _lastRecordingPath != null) ...[
                const SizedBox(height: 12),
                OutlinedButton.icon(
                  onPressed:
                      (_appState == _AppState.processing || _replaying)
                      ? null
                      : _retry,
                  icon: const Icon(Icons.replay),
                  label: const Text('Retry from saved recording'),
                ),
                const SizedBox(height: 4),
                Text(
                  _lastRecordingPath == null
                      ? 'No saved recording yet — record once first.'
                      : 'Last recording saved on this phone (last 3 kept). Retry re-transcribes it without recording again.',
                  textAlign: TextAlign.center,
                  style: const TextStyle(color: Colors.grey, fontSize: 12),
                ),
              ],
              const SizedBox(height: 24),

              // ---- v5: saved transcripts (always-save) ----
              Text(
                'Saved transcripts',
                style: Theme.of(context).textTheme.titleMedium,
              ),
              const SizedBox(height: 4),
              const Text(
                'Every finished transcription is saved on this phone first — even if pasting and copying both fail, it is here.',
                style: TextStyle(color: Colors.grey, fontSize: 12),
              ),
              const SizedBox(height: 8),
              if (_savedTranscripts.isEmpty)
                const Text(
                  'Nothing saved yet — record once first.',
                  style: TextStyle(color: Colors.grey),
                ),
              ..._savedTranscripts.take(5).map(
                (t) => Card(
                  child: ListTile(
                    title: Text(
                      t.text.length > 80
                          ? '${t.text.substring(0, 80)}…'
                          : t.text,
                      maxLines: 2,
                      overflow: TextOverflow.ellipsis,
                    ),
                    subtitle: Text(
                      '${_formatTranscriptTime(t.time)} · ${t.source}${t.pasted ? ' · pasted ✓' : ''}',
                    ),
                    trailing: Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        IconButton(
                          icon: const Icon(Icons.copy),
                          tooltip: 'Copy',
                          onPressed: () async {
                            try {
                              await Clipboard.setData(
                                ClipboardData(text: t.text),
                              );
                            } catch (_) {}
                            _snack('Copied');
                          },
                        ),
                      ],
                    ),
                  ),
                ),
              ),
              const SizedBox(height: 24),

              // ---- Paste into other apps (Accessibility) ----
              Text('Paste into other apps', style: Theme.of(context).textTheme.titleMedium),
              const SizedBox(height: 4),
              const Text(
                'VoiceType can insert dictation, expand shortcuts and proofread in supported fields. If dictation cannot be inserted, VoiceType saves it and tries to copy it.',
              ),
              const SizedBox(height: 8),
              Row(
                children: [
                  Icon(
                    _a11yEnabled ? Icons.check_circle : Icons.warning_amber,
                    color: _a11yEnabled ? Colors.green : Colors.orange,
                  ),
                  const SizedBox(width: 8),
                  Expanded(
                    child: Text(_a11yEnabled ? 'Paste is ON' : 'Paste is OFF — copy fallback is used'),
                  ),
                  FilledButton(
                    onPressed: () async {
                      await _nativeChannel.invokeMethod('openAccessibilitySettings');
                    },
                    child: Text(_a11yEnabled ? 'Settings' : 'Enable'),
                  ),
                ],
              ),
              const SizedBox(height: 8),
              const Text(
                'In Settings > Accessibility, turn on VoiceType. The bubble runs on its own in the background — you do not need to keep VoiceType in your recent apps for it to respond.',
                style: TextStyle(color: Colors.grey, fontSize: 12),
              ),
              const SizedBox(height: 24),

              // ---- Bubble health (v3) ----
              Text(
                'Bubble health',
                style: Theme.of(context).textTheme.titleMedium,
              ),
              const SizedBox(height: 8),
              Row(
                children: [
                  Icon(
                    _bubbleServiceRunning
                        ? Icons.check_circle
                        : Icons.warning_amber,
                    color: _bubbleServiceRunning
                        ? Colors.green
                        : Colors.orange,
                  ),
                  const SizedBox(width: 8),
                  Expanded(child: Text(_bubbleHealth)),
                  FilledButton(
                    onPressed: () async {
                      await _startBubble();
                      try {
                        await _nativeChannel.invokeMethod(
                          'startKeepAliveService',
                        );
                      } catch (_) {}
                      _refreshHealth();
                    },
                    child: const Text('Restart'),
                  ),
                ],
              ),
              const SizedBox(height: 4),
              Text(
                'Keep-alive service: ${_keepAliveRunning ? 'running' : 'not running'} · Background engine: ${_engineRunning ? 'running ✓' : 'not running'} · Battery optimisation: ${_batteryExempt ? 'exempt ✓' : 'NOT exempt — Android may kill the bubble'} · Permissions: $_permGrantedCount/${_permItems.length} granted',
                style: const TextStyle(color: Colors.grey, fontSize: 12),
              ),
              const SizedBox(height: 8),
              Row(
                children: [
                  Expanded(
                    child: OutlinedButton(
                      onPressed: () async {
                        await _nativeChannel.invokeMethod(
                          'requestBatteryExemption',
                        );
                        _refreshHealth();
                      },
                      child: const Text('Allow background running'),
                    ),
                  ),
                  const SizedBox(width: 12),
                  Expanded(
                    child: OutlinedButton(
                      onPressed: () async {
                        await _nativeChannel.invokeMethod('openAppSettings');
                      },
                      child: const Text('App settings'),
                    ),
                  ),
                ],
              ),
              const SizedBox(height: 4),
              const Text(
                'Samsung: also add VoiceType to Battery > Background usage limits > Never sleeping apps. If the bubble ever goes dead, open this app once — the watchdog restarts it.',
                style: TextStyle(color: Colors.grey, fontSize: 12),
              ),
              const SizedBox(height: 24),

              // ---- Language ----
              Text('Language', style: Theme.of(context).textTheme.titleMedium),
              const SizedBox(height: 8),
              DropdownButtonFormField<String>(
                initialValue: _languageCode,
                decoration: const InputDecoration(border: OutlineInputBorder()),
                items: _languages
                    .map(
                      (l) => DropdownMenuItem(value: l.$1, child: Text(l.$2)),
                    )
                    .toList(),
                onChanged: _onLanguageChanged,
              ),
              const SizedBox(height: 4),
              const Text(
                'English uses an English-only model when one is downloaded, so it cannot mis-hear another language. Other languages use the multilingual model.',
                style: TextStyle(color: Colors.grey, fontSize: 12),
              ),
              const SizedBox(height: 24),

              // ---- Grammar cleanup (v3) ----
              Text(
                'Writing settings',
                key: _settingsSection,
                style: Theme.of(context).textTheme.titleMedium,
              ),
              SwitchListTile(
                title: const Text('Voice typing'),
                value: _voiceEnabled,
                onChanged: _recording || _starting || _stopping ? null : (value) async {
                  setState(() => _voiceEnabled = value);
                  final prefs = await SharedPreferences.getInstance();
                  await prefs.setBool('voiceEnabled', value);
                },
              ),
              SwitchListTile(
                title: const Text('AI proofread voice transcripts'),
                subtitle: const Text('Uses the downloaded proofreading model. Keeps the original if correction fails.'),
                value: _proofreadVoice,
                onChanged: _recording || _starting || _stopping ? null : (value) async {
                  setState(() => _proofreadVoice = value);
                  final prefs = await SharedPreferences.getInstance();
                  await prefs.setBool('proofreadVoice', value);
                },
              ),
              SwitchListTile(
                title: const Text('Basic cleanup for dictation'),
                subtitle: const Text(
                  'Fix capitalization and spacing without the proofreading model.',
                ),
                value: _grammarOn,
                onChanged: _proofreadVoice || _recording || _stopping ? null : (v) async {
                  setState(() => _grammarOn = v);
                  final prefs = await SharedPreferences.getInstance();
                  await prefs.setBool(_grammarPrefKey, v);
                },
              ),
              const SizedBox(height: 24),

              // ---- Floating bubble ----
              Text('Floating bubble', style: Theme.of(context).textTheme.titleMedium),
              const SizedBox(height: 8),
              Row(
                children: [
                  const Text('Size'),
                  Expanded(
                    child: Slider(
                      value: _bubbleSize,
                      min: 40,
                      max: 80,
                      divisions: 8,
                      label: '${_bubbleSize.round()}',
                      onChanged: (v) => setState(() => _bubbleSize = v),
                      onChangeEnd: (_) async {
                        await _saveBubblePrefs();
                        await _applyBubble();
                      },
                    ),
                  ),
                  Text('${_bubbleSize.round()}'),
                ],
              ),
              Row(
                children: [
                  const Text('See-through'),
                  Expanded(
                    child: Slider(
                      value: 1 - _bubbleOpacity,
                      min: 0,
                      max: 0.7,
                      divisions: 7,
                      label: '${((1 - _bubbleOpacity) * 100).round()}%',
                      onChanged: (v) => setState(() => _bubbleOpacity = 1 - v),
                      onChangeEnd: (_) async {
                        await _saveBubblePrefs();
                        await _applyBubble();
                      },
                    ),
                  ),
                  Text('${((1 - _bubbleOpacity) * 100).round()}%'),
                ],
              ),
              const SizedBox(height: 4),
              Wrap(
                spacing: 8,
                children: _bubbleColours.map((c) {
                  final selected = _bubbleColor == c.$2;
                  return ChoiceChip(
                    label: Text(c.$1),
                    selected: selected,
                    selectedColor: Color(c.$2).withAlpha(60),
                    onSelected: (_) async {
                      setState(() => _bubbleColor = c.$2);
                      await _saveBubblePrefs();
                      await _applyBubble();
                    },
                  );
                }).toList(),
              ),
              const SizedBox(height: 4),
              const Text(
                'Tap the bubble to start — it turns red with a live timer, and you stay in the app you were in (the main app does not open). Tap again to stop: it turns amber with a spinning wheel while it processes, then back to teal. Size and see-through apply live while the bubble is on screen.',
                style: TextStyle(color: Colors.grey, fontSize: 12),
              ),
              const SizedBox(height: 24),

              // ---- Whisper model ----
              Text('Models', key: _modelsSection, style: Theme.of(context).textTheme.titleLarge),
              const ProofreadingModelCard(),
              const SizedBox(height: 16),
              Text('Whisper models', style: Theme.of(context).textTheme.titleMedium),
              const SizedBox(height: 4),
              Text(
                activeDescriptor == null
                    ? 'Loading…'
                    : '${_modelReady ? 'Using' : 'Preferred'}: ${activeDescriptor.displayName} · ${activeDescriptor.quant} (${_modelSize(activeDescriptor)})',
              ),
              const SizedBox(height: 4),
              const Text(
                'Bigger = more accurate, slower. Large models are 500 MB–1 GB — Wi-Fi only. Tap Download to get another model, tap Use to switch to one you already have.',
                style: TextStyle(color: Colors.grey, fontSize: 12),
              ),
              const SizedBox(height: 8),
              ListView.builder(
                shrinkWrap: true,
                physics: const NeverScrollableScrollPhysics(),
                itemCount: _whisperModels.length,
                itemBuilder: (context, index) {
                  final d = _whisperModels[index];
                  final id = d.id;
                  final isActive = id.value == _activeModelId;
                  final status = _modelStatuses[id];
                  final progress = _downloadProgress[id.value];
                  final installed = status == ModelStatus.installed;
                  final cancel = _whisperDownloads[id];
                  final downloading = cancel != null || status == ModelStatus.downloading;
                  Widget trailing;
                  if (isActive && _modelReady) {
                    trailing = const Chip(label: Text('Active'));
                  } else if (downloading) {
                    trailing = TextButton(
                      onPressed: cancel?.cancel,
                      child: Text(progress == null ? 'Cancel' : '${(progress * 100).round()}% · Cancel'),
                    );
                  } else if (installed) {
                    trailing = Row(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        TextButton(onPressed: _recording || _stopping ? null : () => _useModel(id), child: const Text('Use')),
                        IconButton(
                          tooltip: 'Delete model',
                          onPressed: _recording || _stopping ? null : () => _deleteWhisper(d),
                          icon: const Icon(Icons.delete_outline),
                        ),
                      ],
                    );
                  } else {
                    trailing = TextButton(
                      onPressed: _recording ? null : () => _downloadModel(id),
                      child: Text(
                        status == ModelStatus.partial ? 'Resume' : 'Download',
                      ),
                    );
                  }
                  return ListTile(
                    contentPadding: EdgeInsets.zero,
                    title: Text('${d.displayName} · ${d.quant}'),
                    subtitle: Text(
                      '${_modelSize(d)} · ${_modelIsEn(d) ? 'English only' : 'Multilingual'}${id.value == _defaultModelId ? ' · Recommended' : ''}',
                    ),
                    trailing: trailing,
                  );
                },
              ),
              const SizedBox(height: 16),
              const Text(
                'Offline Whisper AI — your voice never leaves the phone.',
                textAlign: TextAlign.center,
                style: TextStyle(color: Colors.grey, fontSize: 12),
              ),
            ],
          ),
        ),
      ),
    );
  }
}
