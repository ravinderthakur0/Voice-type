package com.voicetype.voicetype

import android.content.pm.PackageManager
import android.Manifest
import android.net.Uri
import android.content.ComponentName
import android.os.PowerManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.android.FlutterActivity
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.FlutterEngineCache
import io.flutter.plugin.common.MethodChannel

/**
 * Native bridge for VoiceType v2.
 *
 * Channel "voicetype/native":
 * - isAccessibilityEnabled -> bool: is the VoiceType paste service on?
 * - openAccessibilitySettings: opens Settings > Accessibility.
 * - pasteText {text} -> bool: insert text into the focused text field of
 *   the app the user was in (needs the accessibility service enabled).
 * - startRecordingService / stopRecordingService: the microphone foreground
 *   service used while recording in the background.
 * - showNotification {title, body}: "Transcription ready" fallback notice;
 *   tapping it opens VoiceType.
 * - openApp: bring VoiceType to the foreground (used when the bubble is
 *   tapped but the model is not ready yet, so the user can download it).
 * v3 additions:
 * - getCacheDirPath -> String: app cache dir (saved recordings live here).
 * - updateRecordingNotification {state, elapsedSeconds, fragment}: refresh
 *   the RecordingService notification (state + mm:ss timer + live fragment).
 * - startKeepAliveService / stopKeepAliveService / isKeepAliveRunning /
 *   isBubbleServiceRunning: bubble health, for the in-app watchdog.
 * - isIgnoringBatteryOptimizations / requestBatteryExemption /
 *   openBatterySettings / openAppSettings: keep the app out of Samsung's
 *   sleeping-apps list.
 * v4 additions (bubble ONLY — nothing else changed):
 * - startNativeBubble / stopNativeBubble / updateNativeBubble /
 *   isNativeBubbleRunning / setBubbleState: the native bubble service
 *   (NativeBubbleService) that owns the overlay and handles taps in Kotlin.
 * - hasOverlayPermission / requestOverlayPermission: overlay permission
 *   without the floating_bubble_overlay plugin.
 * v5 additions (bubble hardening + permission pass):
 * - hasMicPermission / requestMicPermission (returns
 *   "granted"/"asked"/"permanently_denied") + onRequestPermissionsResult
 *   reporting the mic outcome back to Dart.
 * - hasNotificationPermission, hasForegroundServicePermission,
 *   canScheduleExactAlarms / requestExactAlarmPermission,
 *   openSamsungBatterySettings, getFilesDirPath (saved transcripts).
 * - startRecordingService / startNativeBubble / startKeepAliveService now
 *   return the service's real Boolean — v4 swallowed it.
 * - v5 REMOVED the 500 ms delayed deliverBubbleAction() for the launch
 *   intent: it could double-fire a stale action after Dart had already
 *   consumed the pending one (e.g. a stale "stop" landing after a new
 *   recording started). The stored pending action is the single source —
 *   Dart consumes it once the model is ready (see _consumePendingBubbleAction).
 */
class MainActivity : FlutterActivity() {
    private val shortcutBridge by lazy { ShortcutBridge(this) }
    private var nativeChannel: MethodChannel? = null

    // v6: reuse the shared background engine when the bubble service has
    // already created/warmed it. Returning null when there is none keeps
    // the normal cold-launch path (delegate creates its own engine, which
    // configureFlutterEngine() below then puts into the cache).
    override fun getCachedEngineId(): String? {
        return try {
            if (FlutterEngineCache.getInstance()
                    .get(NativeBubbleService.ENGINE_ID) != null
            ) {
                NativeBubbleService.ENGINE_ID
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    override fun shouldDestroyEngineWithHost(): Boolean {
        return try {
            if (FlutterEngineCache.getInstance()
                    .get(NativeBubbleService.ENGINE_ID) != null
            ) {
                // Shared engine: it must outlive this Activity, or the
                // bubble loses Dart the moment the user leaves the app.
                false
            } else {
                super.shouldDestroyEngineWithHost()
            }
        } catch (_: Exception) {
            super.shouldDestroyEngineWithHost()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // v5: report the mic outcome to Dart live (Dart also re-checks on
        // resume, so this is only the fast path).
        if (requestCode == 2002) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            try {
                getSharedPreferences("voicetype_bubble", MODE_PRIVATE)
                    .edit().putBoolean("mic_granted_result", granted).apply()
            } catch (_: Exception) { }
            try {
                nativeChannel?.invokeMethod(
                    "micPermissionResult",
                    mapOf("granted" to granted),
                )
            } catch (_: Exception) { }
        }
    }

    @Deprecated("Activity callback used by the document picker")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        shortcutBridge.onActivityResult(requestCode, resultCode, data)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        NativeBubbleService.peekPendingAction(this)?.let(::deliverBubbleAction)
    }

    /** Forwards a bubble tap action to Dart if the engine is up; Dart also
     * consumes the stored pending action on init, so a tap is never lost
     * when the engine was dead at tap time. */
    private fun deliverBubbleAction(action: String) {
        try {
            nativeChannel?.invokeMethod(
                "bubbleAction",
                mapOf("action" to action),
                object : MethodChannel.Result {
                    override fun success(result: Any?) {}
                    override fun error(code: String, msg: String?, details: Any?) {}
                    override fun notImplemented() {}
                },
            )
        } catch (_: Exception) { }
    }

    override fun configureFlutterEngine(flutterEngine: FlutterEngine) {
        super.configureFlutterEngine(flutterEngine)
        // v6: make THIS engine the shared one, so the bubble service
        // reuses it instead of creating a second engine/session/mic.
        try {
            if (FlutterEngineCache.getInstance()
                    .get(NativeBubbleService.ENGINE_ID) == null
            ) {
                FlutterEngineCache.getInstance()
                    .put(NativeBubbleService.ENGINE_ID, flutterEngine)
            }
        } catch (_: Exception) { }
        val channel = NativeBridge.channel(flutterEngine)
        nativeChannel = channel
        channel.setMethodCallHandler { call, result ->
            if (NativeBridge.handle(applicationContext, call, result)) return@setMethodCallHandler
            if (shortcutBridge.handle(call, result)) return@setMethodCallHandler
            when (call.method) {
                "openAccessibilitySettings" -> {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    result.success(true)
                }
                // ---- v5: permission pass --------------------------------
                "requestMicPermission" -> {
                    // Returns "granted" | "asked" | "permanently_denied" |
                    // "error". The system dialog is async — Dart re-checks
                    // the real status on resume (and gets
                    // "micPermissionResult" live, see
                    // onRequestPermissionsResult).
                    try {
                        if (RecordingService.hasMicPermission(this)) {
                            result.success("granted")
                        } else {
                            val askedBefore =
                                getSharedPreferences("voicetype_bubble", MODE_PRIVATE)
                                    .getBoolean("mic_asked", false)
                            val rationale =
                                ActivityCompat.shouldShowRequestPermissionRationale(
                                    this, Manifest.permission.RECORD_AUDIO,
                                )
                            if (askedBefore && !rationale) {
                                // "Don't ask again" (or denied twice): the
                                // system dialog will not show any more —
                                // the user must grant it in App settings.
                                result.success("permanently_denied")
                            } else {
                                getSharedPreferences("voicetype_bubble", MODE_PRIVATE)
                                    .edit().putBoolean("mic_asked", true).apply()
                                ActivityCompat.requestPermissions(
                                    this,
                                    arrayOf(Manifest.permission.RECORD_AUDIO),
                                    2002,
                                )
                                result.success("asked")
                            }
                        }
                    } catch (_: Exception) {
                        result.success("error")
                    }
                }
                "requestExactAlarmPermission" -> {
                    // Android 12+: opens the system "Alarms & reminders"
                    // screen for VoiceType. No-op below Android 12.
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                            startActivity(
                                Intent(
                                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                    Uri.parse("package:$packageName"),
                                ),
                            )
                        }
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "openSamsungBatterySettings" -> {
                    // Best effort: Samsung Device Care deep link (the exact
                    // activity varies by One UI version), falling back to
                    // the generic battery-optimisation settings screen.
                    var opened = false
                    try {
                        val intent = Intent().apply {
                            component = ComponentName(
                                "com.samsung.android.sm",
                                "com.samsung.android.sm.ui.battery.BatteryActivity",
                            )
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        startActivity(intent)
                        opened = true
                    } catch (_: Exception) { }
                    if (!opened) {
                        try {
                            startActivity(
                                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                            )
                            opened = true
                        } catch (_: Exception) { }
                    }
                    result.success(opened)
                }
                "moveTaskToBack" -> {
                    try {
                        moveTaskToBack(true)
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "requestPostNotificationsPermission" -> {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            androidx.core.app.ActivityCompat.requestPermissions(
                                this,
                                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS),
                                2001,
                            )
                        }
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "requestOverlayPermission" -> {
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                            !Settings.canDrawOverlays(this)
                        ) {
                            startActivity(
                                Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:$packageName"),
                                ),
                            )
                        }
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "requestBatteryExemption" -> {
                    try {
                        val intent = Intent(
                            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                            Uri.parse("package:$packageName"),
                        )
                        startActivity(intent)
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "openBatterySettings" -> {
                    try {
                        startActivity(
                            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                        )
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "openAppSettings" -> {
                    try {
                        val intent = Intent(
                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:$packageName"),
                        )
                        startActivity(intent)
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "openApp" -> {
                    val intent = packageManager.getLaunchIntentForPackage(packageName)
                    intent?.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP or
                            Intent.FLAG_ACTIVITY_CLEAR_TOP,
                    )
                    if (intent != null) startActivity(intent)
                    result.success(intent != null)
                }
                else -> result.notImplemented()
            }
        }
    }
}
