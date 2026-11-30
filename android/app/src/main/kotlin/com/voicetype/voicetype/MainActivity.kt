package com.voicetype.voicetype

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.Manifest
import android.net.Uri
import android.os.PowerManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import androidx.core.app.ActivityCompat
import androidx.core.app.NotificationCompat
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
    private val channelName = "voicetype/native"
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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val action = intent.getStringExtra(NativeBubbleService.EXTRA_BUBBLE_ACTION)
        if (action != null) {
            NativeBubbleService.setPendingAction(this, action)
            deliverBubbleAction(action)
        }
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
        val channel = MethodChannel(
            flutterEngine.dartExecutor.binaryMessenger,
            channelName,
        )
        nativeChannel = channel
        channel.setMethodCallHandler { call, result ->
            when (call.method) {
                "isAccessibilityEnabled" -> {
                    result.success(isAccessibilityEnabled())
                }
                "openAccessibilitySettings" -> {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    result.success(true)
                }
                "pasteText" -> {
                    val text = call.argument<String>("text").orEmpty()
                    result.success(PasteAccessibilityService.pasteText(this, text))
                }
                "startRecordingService" -> {
                    // v5: return the real result — false means the mic
                    // permission is missing or the service refused to start.
                    try {
                        result.success(RecordingService.start(this))
                    } catch (e: Exception) {
                        result.success(false)
                    }
                }
                "stopRecordingService" -> {
                    try {
                        RecordingService.stop(this)
                    } catch (_: Exception) {
                    }
                    result.success(true)
                }
                "showNotification" -> {
                    val title = call.argument<String>("title") ?: "VoiceType"
                    val body = call.argument<String>("body") ?: ""
                    showReadyNotification(title, body)
                    result.success(true)
                }
                "getCacheDirPath" -> {
                    result.success(cacheDir.absolutePath)
                }
                "getFilesDirPath" -> {
                    // v5: saved transcripts live here (not the cache dir —
                    // the system may clear the cache, the files dir stays).
                    result.success(filesDir.absolutePath)
                }
                // ---- v5: permission pass --------------------------------
                "hasMicPermission" -> {
                    result.success(RecordingService.hasMicPermission(this))
                }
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
                "hasNotificationPermission" -> {
                    result.success(
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            ContextCompat.checkSelfPermission(
                                this, Manifest.permission.POST_NOTIFICATIONS,
                            ) == PackageManager.PERMISSION_GRANTED
                        } else {
                            true
                        },
                    )
                }
                "hasForegroundServicePermission" -> {
                    // Normal (install-time) permissions — granted in
                    // practice; checked so the checklist never lies.
                    val fgs = ContextCompat.checkSelfPermission(
                        this, Manifest.permission.FOREGROUND_SERVICE,
                    ) == PackageManager.PERMISSION_GRANTED
                    val mic = ContextCompat.checkSelfPermission(
                        this, Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
                    ) == PackageManager.PERMISSION_GRANTED
                    result.success(fgs && mic)
                }
                "canScheduleExactAlarms" -> {
                    result.success(NativeBubbleService.canScheduleExact(this))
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
                "updateRecordingNotification" -> {
                    val state = call.argument<String>("state") ?: "recording"
                    val elapsed = call.argument<Int>("elapsedSeconds") ?: 0
                    val fragment = call.argument<String>("fragment") ?: ""
                    RecordingService.update(this, state, elapsed, fragment)
                    result.success(true)
                }
                "startKeepAliveService" -> {
                    // v4: keep-alive IS the native bubble service now.
                    // v5: return the real result (false = overlay missing).
                    try {
                        result.success(NativeBubbleService.start(this))
                    } catch (e: Exception) {
                        result.success(false)
                    }
                }
                "stopKeepAliveService" -> {
                    try {
                        NativeBubbleService.stop(this)
                    } catch (_: Exception) {
                    }
                    result.success(true)
                }
                "startNativeBubble" -> {
                    // v5: return the real result (false = overlay missing).
                    try {
                        result.success(NativeBubbleService.start(this))
                    } catch (e: Exception) {
                        result.success(false)
                    }
                }
                "stopNativeBubble" -> {
                    try {
                        NativeBubbleService.stop(this)
                    } catch (_: Exception) {
                    }
                    result.success(true)
                }
                "updateNativeBubble" -> {
                    try {
                        NativeBubbleService.update(this)
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "setBubbleState" -> {
                    val state = call.argument<String>("state") ?: "idle"
                    try {
                        // v4: only push to the running service — an in-app
                        // recording with the bubble OFF must not start a
                        // stray background service; just persist the state.
                        if (isServiceRunning(
                                "com.voicetype.voicetype.NativeBubbleService",
                            )
                        ) {
                            NativeBubbleService.setState(this, state)
                        } else {
                            NativeBubbleService.persistState(this, state)
                        }
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "getPendingBubbleAction" -> {
                    result.success(NativeBubbleService.peekPendingAction(this))
                }
                "takePendingBubbleAction" -> {
                    result.success(NativeBubbleService.takePendingAction(this))
                }
                "setPendingBubbleAction" -> {
                    val action = call.argument<String>("action")
                    if (action != null) NativeBubbleService.setPendingAction(this, action)
                    result.success(true)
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
                "hasOverlayPermission" -> {
                    result.success(
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                            Settings.canDrawOverlays(this) else true,
                    )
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
                "isKeepAliveRunning" -> {
                    result.success(
                        isServiceRunning(
                            "com.voicetype.voicetype.NativeBubbleService",
                        ),
                    )
                }
                "isBubbleServiceRunning" -> {
                    result.success(
                        isServiceRunning(
                            "com.voicetype.voicetype.NativeBubbleService",
                        ),
                    )
                }
                "isIgnoringBatteryOptimizations" -> {
                    val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                    result.success(pm.isIgnoringBatteryOptimizations(packageName))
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
                "ensureBackgroundEngine" -> {
                    // v6: create/warm the shared background engine (no
                    // Activity launch). No new permission is needed for
                    // this — it runs in the app's foreground-service
                    // process. Surfaced in the app as "Background engine"
                    // in the Bubble health row (see isEngineRunning).
                    try {
                        result.success(
                            NativeBubbleService.ensureBackgroundEngine(this),
                        )
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "isEngineRunning" -> {
                    try {
                        result.success(
                            NativeBubbleService.isEngineRunning(this),
                        )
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
        // v5: if this launch came from a bubble tap, store the action so
        // Dart consumes it once the model is ready (single consumer —
        // _consumePendingBubbleAction). The old 500 ms delayed live
        // delivery is gone: it could fire a stale action after Dart had
        // already consumed the pending one (a stale "stop" landing after
        // a new recording started). onNewIntent still forwards live
        // actions when the engine is already up.
        intent.getStringExtra(NativeBubbleService.EXTRA_BUBBLE_ACTION)?.let { action ->
            NativeBubbleService.setPendingAction(this, action)
        }
    }

    private fun isServiceRunning(className: String): Boolean {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            @Suppress("DEPRECATION")
            am.getRunningServices(Integer.MAX_VALUE).any {
                it.service.className == className
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val expected = ComponentName(this, PasteAccessibilityService::class.java)
            .flattenToString()
        return TextUtils.split(enabled, ":").any { it == expected }
    }

    private fun showReadyNotification(title: String, body: String) {
        val channelId = "voicetype_ready"
        val manager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel(channelId) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "VoiceType transcriptions",
                    NotificationManager.IMPORTANCE_DEFAULT,
                ).apply {
                    description = "Transcription ready notices."
                },
            )
        }
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, channelId)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(1002, notification)
    }
}
