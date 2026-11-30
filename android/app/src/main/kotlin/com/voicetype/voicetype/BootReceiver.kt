package com.voicetype.voicetype

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat

/**
 * v4: after a reboot, restart the NATIVE bubble service if the bubble was
 * on. Unlike v3, the native bubble is drawn by the service itself, so it
 * DOES come back on its own after a reboot — no Flutter engine needed for
 * the bubble to appear, and a tap after reboot still launches the app via
 * the pending-action chain. The reopen notification is kept as a backup
 * prompt in case the service could not start.
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED &&
            intent?.action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        if (!NativeBubbleService.isBubbleEnabled(context)) return
        // v5: only show the "tap to reopen" notification when the service
        // could NOT be started — before, it fired even on success, telling
        // the user to reopen an app whose bubble was already back.
        val started = try {
            NativeBubbleService.start(context)
        } catch (_: Exception) {
            false
        }
        if (!started) showReopenNotification(context)
    }

    private fun showReopenNotification(context: Context) {
        val channelId = NativeBubbleService.CHANNEL_ID
        val manager =
            context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            manager.getNotificationChannel(channelId) == null
        ) {
            manager.createNotificationChannel(
                NotificationChannel(
                    channelId,
                    "VoiceType bubble keep-alive",
                    NotificationManager.IMPORTANCE_LOW,
                ).apply {
                    description = "Keeps the VoiceType floating bubble alive in the background."
                },
            )
        }
        val openIntent =
            context.packageManager.getLaunchIntentForPackage(context.packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        val pending = PendingIntent.getActivity(
            context,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("VoiceType bubble was on")
            .setContentText("Tap to reopen VoiceType and bring the bubble back.")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        manager.notify(NativeBubbleService.NOTIFICATION_ID + 1, notification)
    }
}
