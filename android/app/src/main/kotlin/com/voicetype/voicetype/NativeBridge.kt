package com.voicetype.voicetype

import android.app.ActivityManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.pm.PackageManager
import android.Manifest
import android.os.PowerManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.plugin.common.MethodChannel
import io.flutter.plugin.common.MethodCall

internal object NativeBridge {
    var voiceWork = false
        private set

    fun channel(engine: FlutterEngine) =
        MethodChannel(engine.dartExecutor.binaryMessenger, "voicetype/native")

    fun handle(context: Context, call: MethodCall, result: MethodChannel.Result): Boolean {
        try {
            when (call.method) {
                "isAccessibilityEnabled" -> {
                    result.success(context.isAccessibilityEnabled())
                }
                "startRecordingService" -> {
                    // v5: return the real result — false means the mic
                    // permission is missing or the service refused to start.
                    try {
                        result.success(RecordingService.start(context))
                    } catch (e: Exception) {
                        result.success(false)
                    }
                }
                "stopRecordingService" -> {
                    try {
                        RecordingService.stop(context)
                    } catch (_: Exception) {
                    }
                    result.success(true)
                }
                "showNotification" -> {
                    val title = call.argument<String>("title") ?: "VoiceType"
                    val body = call.argument<String>("body") ?: ""
                    context.showReadyNotification(title, body)
                    result.success(true)
                }
                "getCacheDirPath" -> {
                    result.success(context.cacheDir.absolutePath)
                }
                "getFilesDirPath" -> {
                    // v5: saved transcripts live here (not the cache dir —
                    // the system may clear the cache, the files dir stays).
                    result.success(context.filesDir.absolutePath)
                }
                "hasMicPermission" -> {
                    result.success(RecordingService.hasMicPermission(context))
                }
                "hasNotificationPermission" -> {
                    result.success(
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            ContextCompat.checkSelfPermission(
                                context, Manifest.permission.POST_NOTIFICATIONS,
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
                        context, Manifest.permission.FOREGROUND_SERVICE,
                    ) == PackageManager.PERMISSION_GRANTED
                    val mic = ContextCompat.checkSelfPermission(
                        context, Manifest.permission.FOREGROUND_SERVICE_MICROPHONE,
                    ) == PackageManager.PERMISSION_GRANTED
                    result.success(fgs && mic)
                }
                "canScheduleExactAlarms" -> {
                    result.success(NativeBubbleService.canScheduleExact(context))
                }
                "updateRecordingNotification" -> {
                    val state = call.argument<String>("state") ?: "recording"
                    val elapsed = call.argument<Int>("elapsedSeconds") ?: 0
                    RecordingService.update(context, state, elapsed, "")
                    result.success(true)
                }
                "startKeepAliveService" -> {
                    // v4: keep-alive IS the native bubble service now.
                    // v5: return the real result (false = overlay missing).
                    try {
                        result.success(NativeBubbleService.start(context))
                    } catch (e: Exception) {
                        result.success(false)
                    }
                }
                "stopKeepAliveService" -> {
                    try {
                        NativeBubbleService.stop(context)
                    } catch (_: Exception) {
                    }
                    result.success(true)
                }
                "startNativeBubble" -> {
                    // v5: return the real result (false = overlay missing).
                    try {
                        result.success(NativeBubbleService.start(context))
                    } catch (e: Exception) {
                        result.success(false)
                    }
                }
                "stopNativeBubble" -> {
                    try {
                        NativeBubbleService.stop(context)
                    } catch (_: Exception) {
                    }
                    result.success(true)
                }
                "updateNativeBubble" -> {
                    try {
                        NativeBubbleService.update(context)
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
                        if (context.isServiceRunning(
                                "com.voicetype.voicetype.NativeBubbleService",
                            )
                        ) {
                            NativeBubbleService.setState(context, state)
                        } else {
                            NativeBubbleService.persistState(context, state)
                        }
                        result.success(true)
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "getPendingBubbleAction" -> {
                    result.success(NativeBubbleService.peekPendingAction(context))
                }
                "takePendingBubbleAction" -> {
                    result.success(NativeBubbleService.takePendingAction(context))
                }
                "setPendingBubbleAction" -> {
                    val action = call.argument<String>("action")
                    if (action != null) NativeBubbleService.setPendingAction(context, action)
                    result.success(true)
                }
                "hasOverlayPermission" -> {
                    result.success(
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                            Settings.canDrawOverlays(context) else true,
                    )
                }
                "isKeepAliveRunning" -> {
                    result.success(
                        context.isServiceRunning(
                            "com.voicetype.voicetype.NativeBubbleService",
                        ),
                    )
                }
                "isBubbleServiceRunning" -> {
                    result.success(
                        context.isServiceRunning(
                            "com.voicetype.voicetype.NativeBubbleService",
                        ),
                    )
                }
                "isIgnoringBatteryOptimizations" -> {
                    val pm = context.getSystemService(Context.POWER_SERVICE) as PowerManager
                    result.success(pm.isIgnoringBatteryOptimizations(context.packageName))
                }
                "ensureBackgroundEngine" -> {
                    // v6: create/warm the shared background engine (no
                    // Activity launch). No new permission is needed for
                    // context — it runs in the app's foreground-service
                    // process. Surfaced in the app as "Background engine"
                    // in the Bubble health row (see isEngineRunning).
                    try {
                        result.success(
                            NativeBubbleService.ensureBackgroundEngine(context),
                        )
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "isEngineRunning" -> {
                    try {
                        result.success(
                            NativeBubbleService.isEngineRunning(context),
                        )
                    } catch (_: Exception) {
                        result.success(false)
                    }
                }
                "pasteText" -> result.success(PasteAccessibilityService.deliverDictation(call.argument<String>("text").orEmpty()))
                "clearDictationTarget" -> {
                    PasteAccessibilityService.clearDictationTarget()
                    result.success(null)
                }
                "copyText" -> {
                    LocalCorrection.copy(context, call.argument<String>("text").orEmpty())
                    result.success(null)
                }
                "beginVoiceWork" -> {
                    val available = !voiceWork && !LocalCorrection.busy
                    if (available) voiceWork = true
                    result.success(available)
                }
                "endVoiceWork" -> {
                    voiceWork = false
                    result.success(null)
                }
                "correctVoice" -> {
                    LocalCorrection.correct(context, call.argument<String>("text").orEmpty()) { value, _ ->
                        result.success(value)
                    }
                }
                "cancelCorrection" -> {
                    LocalCorrection.cancel()
                    result.success(null)
                }
                "aiStatus" -> result.success(LocalCorrection.status(context))
                "enableFocusedCorrection" -> {
                    LocalCorrection.setEnabled(context, call.arguments == true)
                    result.success(null)
                }
                "downloadAiModel" -> {
                    LocalCorrection.download(context)
                    result.success(null)
                }
                "cancelAiDownload" -> {
                    LocalCorrection.stopDownload()
                    result.success(null)
                }
                "deleteAiModel" -> {
                    LocalCorrection.delete(context)
                    result.success(null)
                }
                else -> return false
            }
        } catch (e: Exception) {
            result.error("native_error", e.message ?: "VoiceType could not complete the operation.", null)
        }
        return true
    }

    private fun Context.isServiceRunning(className: String): Boolean {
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

    private fun Context.isAccessibilityEnabled(): Boolean {
        val enabled = Settings.Secure.getString(
            contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val expected = ComponentName(this, PasteAccessibilityService::class.java)
            .flattenToString()
        return TextUtils.split(enabled, ":").any { it == expected }
    }

    private fun Context.showReadyNotification(title: String, body: String) {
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
