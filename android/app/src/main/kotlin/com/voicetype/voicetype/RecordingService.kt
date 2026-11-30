package com.voicetype.voicetype

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat

/**
 * Foreground service with the microphone type, started while VoiceType is
 * recording (bubble tapped in another app, or the big mic in the app).
 * Android only lets a backgrounded app use the microphone when a foreground
 * service with the microphone type is running — the bubble plugin's own
 * service is `specialUse`, which does not grant mic access, so this one
 * exists.
 *
 * v3: the notification is the visible state indicator and is updated every
 * second while recording / processing, with elapsed time (mm:ss) and the
 * last live-transcription fragment, e.g. "● Recording 01:12" /
 * "Processing 00:08…". That is how the user can tell at a glance whether
 * the app is recording, processing, or dead — the bubble itself cannot
 * change colour without being restarted (the plugin has no live-update API),
 * so the notification carries the state instead.
 *
 * v5 hardening (user: bubble dies / app crashes around overlay + recording):
 * - start() is HARD-BOUNDED: it returns false (instead of throwing) when
 *   RECORD_AUDIO is not granted. On Android 14+, startForeground() with
 *   the microphone type throws SecurityException when the mic permission is
 *   missing — an uncaught throw here used to kill the whole process, which
 *   is one way a bubble tap could take the app down with it.
 * - onStartCommand re-checks the mic permission and wraps startForeground
 *   in try/catch, so a revoked permission stops the service cleanly.
 * - Every ACTION_UPDATE (sent ~once a second by Dart while recording /
 *   processing) writes a "dart_heartbeat_ms" timestamp into the shared
 *   bubble prefs. The native bubble's watchdog reads it: if Dart stops
 *   heartbeating while the bubble still says "recording"/"processing",
 *   Dart is dead and the bubble resets to idle instead of pretending to
 *   record forever. The native timer NO LONGER calls update() itself —
 *   that used to refresh the heartbeat even when Dart was dead, which
 *   defeated the whole check.
 */
class RecordingService : Service() {

    companion object {
        const val CHANNEL_ID = "voicetype_recording"
        const val NOTIFICATION_ID = 1001
        const val ACTION_START = "com.voicetype.voicetype.action.START_RECORDING"
        const val ACTION_STOP = "com.voicetype.voicetype.action.STOP_RECORDING"
        const val ACTION_UPDATE = "com.voicetype.voicetype.action.UPDATE_RECORDING"

        /** v5: the Dart-alive heartbeat, read by NativeBubbleService's watchdog. */
        const val HEARTBEAT_KEY = "dart_heartbeat_ms"

        @Volatile
        private var lastState: String = "recording"

        @Volatile
        private var lastElapsedSeconds: Int = 0

        @Volatile
        private var lastFragment: String = ""

        fun hasMicPermission(context: Context): Boolean =
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.RECORD_AUDIO,
            ) == PackageManager.PERMISSION_GRANTED

        /**
         * v5: hard-bounded start. Returns false (no throw, no crash) when
         * the mic permission is missing or the service could not be started.
         * Callers must check the return value and show the user what is
         * missing instead of assuming recording began.
         */
        fun start(context: Context): Boolean {
            if (!hasMicPermission(context)) return false
            lastState = "recording"
            lastElapsedSeconds = 0
            lastFragment = ""
            val intent = Intent(context, RecordingService::class.java).apply {
                action = ACTION_START
            }
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, RecordingService::class.java).apply {
                action = ACTION_STOP
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }

        /** Called ~once a second from Dart while recording / processing. */
        fun update(context: Context, state: String, elapsedSeconds: Int, fragment: String) {
            lastState = state
            lastElapsedSeconds = elapsedSeconds
            lastFragment = fragment
            val intent = Intent(context, RecordingService::class.java).apply {
                action = ACTION_UPDATE
                putExtra("state", state)
                putExtra("elapsedSeconds", elapsedSeconds)
                putExtra("fragment", fragment)
            }
            try {
                context.startService(intent)
            } catch (_: Exception) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return when (intent?.action) {
            ACTION_STOP -> {
                try {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                } catch (_: Exception) {
                }
                stopSelf()
                START_NOT_STICKY
            }
            ACTION_UPDATE -> {
                lastState = intent.getStringExtra("state") ?: lastState
                lastElapsedSeconds = intent.getIntExtra("elapsedSeconds", lastElapsedSeconds)
                lastFragment = intent.getStringExtra("fragment") ?: lastFragment
                // v5: Dart-alive heartbeat for the bubble watchdog.
                try {
                    getSharedPreferences("voicetype_bubble", Context.MODE_PRIVATE)
                        .edit()
                        .putLong(HEARTBEAT_KEY, System.currentTimeMillis())
                        .apply()
                } catch (_: Exception) {
                }
                refreshNotification()
                START_STICKY
            }
            else -> {
                // v5: never start a microphone foreground service without
                // the mic permission — Android 14+ throws SecurityException
                // from startForeground() in that case, which used to kill
                // the process. Stop cleanly instead.
                if (!hasMicPermission(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                createChannel()
                val notification = buildNotification(lastState, lastElapsedSeconds, lastFragment)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        startForeground(
                            NOTIFICATION_ID,
                            notification,
                            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                        )
                    } else {
                        startForeground(NOTIFICATION_ID, notification)
                    }
                } catch (_: Exception) {
                    // E.g. ForegroundServiceStartNotAllowedException when
                    // started from the background on Android 12+.
                    stopSelf()
                    return START_NOT_STICKY
                }
                START_STICKY
            }
        }
    }

    private fun refreshNotification() {
        try {
            val manager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(
                NOTIFICATION_ID,
                buildNotification(lastState, lastElapsedSeconds, lastFragment),
            )
        } catch (_: Exception) {
        }
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val manager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "VoiceType recording",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "Shows while VoiceType is listening or processing."
                    },
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun mmSs(seconds: Int): String {
        val m = seconds / 60
        val s = seconds % 60
        return "%02d:%02d".format(m, s)
    }

    private fun buildNotification(state: String, elapsedSeconds: Int, fragment: String): Notification {
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val title = when (state) {
            "processing" -> "Processing ${mmSs(elapsedSeconds)}…"
            "failed" -> "VoiceType — transcription failed"
            else -> "● Recording ${mmSs(elapsedSeconds)}"
        }
        val body = when {
            fragment.isNotBlank() && state == "recording" -> fragment
            state == "processing" -> "Working on what you said — tap to open VoiceType."
            state == "failed" -> "Tap to open VoiceType and retry from the saved recording."
            else -> "Tap the bubble to stop, or tap here to open VoiceType."
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }
}
