package com.voicetype.voicetype

import android.animation.ValueAnimator
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.content.res.ColorStateList
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import io.flutter.embedding.engine.FlutterEngine
import io.flutter.embedding.engine.FlutterEngineCache
import io.flutter.embedding.engine.dart.DartExecutor
import io.flutter.plugin.common.MethodChannel
import androidx.core.app.NotificationCompat
import kotlin.math.abs

/**
 * v4: NATIVE floating bubble — replaces floating_bubble_overlay entirely.
 *
 * Why: the plugin delivered taps to Dart via a LocalBroadcast -> MethodChannel,
 * so a tap only worked while the Flutter engine/Dart isolate was alive, and
 * v3 set openAppOnTap=false, so a dead engine meant a tap did literally
 * nothing (drag/close still worked because they are handled natively by the
 * plugin's WindowManager view). This service OWNS the overlay view and
 * handles taps in Kotlin, in the service, with no Dart involved:
 *
 * Tap chain (guaranteed, no Dart dependency):
 *  1. onTap() runs in this service. It changes the bubble IMMEDIATELY
 *     (red + pulsing + timer 00:00, or amber for stop) and starts the
 *     RecordingService notification ("● Recording 00:00") within 1s.
 *  2. It stores the wanted action ("start"/"stop") as a pending action in
 *     SharedPreferences, then launches MainActivity with the same action
 *     as an intent extra (FLAG_ACTIVITY_NEW_TASK | SINGLE_TOP |
 *     REORDER_TO_FRONT). A foreground service may start an activity, so
 *     this works even when the app process was dead.
 *  3. MainActivity hands the action to Dart (live MethodChannel if the
 *     engine is already up, otherwise Dart consumes the stored pending
 *     action once the Whisper model is ready). Dart starts/stops the real
 *     recording and reports state back via setBubbleState().
 *  4. If the user never opens the app again, the pending action is still
 *     there on the next launch — a tap is never silently lost.
 *
 * State is shared with Dart through SharedPreferences "voicetype_bubble":
 * key "state" = idle|starting|recording|processing|stopping|failed, key
 * "pending_action" = start|stop (cleared when consumed), keys
 * "bubble_x"/"bubble_y" = last position in dp.
 *
 * The bubble itself shows the state: teal idle, red pulsing + mm:ss timer
 * while recording, amber while processing/stopping. The timer is driven by
 * a Handler in this service, so it ticks from the moment of the tap, even
 * before Dart has started the Whisper session.
 *
 * Drag: drag to move; while dragging a close (X) target appears at the
 * bottom-centre — drop the bubble on it to close it (same as v2/v3).
 *
 * v5 hardening (user, S23: bubble still dies after 1–2 uses, taps
 * sometimes do nothing, crashes around overlay interaction). Root causes
 * found by auditing v4 (not guessed):
 *  a) The swipe-away / kill restart used an INEXACT alarm
 *     (setAndAllowWhileIdle). On Android 12+ only EXACT alarms (or a few
 *     other exemptions) may start a foreground service from the
 *     background, so the restart silently never happened — the bubble
 *     died after the app was swiped away and never came back. v5 uses
 *     setExactAndAllowWhileIdle when SCHEDULE_EXACT_ALARM is granted
 *     (new permission-checklist item), falls back to inexact otherwise,
 *     and adds a 15-minute watchdog alarm that revives a dead service.
 *  b) If the overlay permission was revoked, v4's onCreate() called
 *     stopSelf() but onStartCommand() still ran startForeground(), and
 *     onDestroy() scheduled a restart — an infinite restart loop with no
 *     bubble. v5 gates onStartCommand on the overlay permission and
 *     stops cleanly with no restart when it is gone.
 *  c) startForeground() was unguarded: on Android 12+ it throws
 *     ForegroundServiceStartNotAllowedException when a background start
 *     is not exempt, killing the process. Every startForeground() call
 *     is now wrapped in try/catch (same in RecordingService, where a
 *     missing mic permission made startForeground(MICROPHONE) throw
 *     SecurityException).
 *  d) Native and Dart could disagree about recording forever: a tap set
 *     "starting", but if Dart never confirmed (model loading, mic
 *     denied, process killed) the bubble stayed red/stuck, and the next
 *     tap sent "stop" to a Dart that was never recording — which ignored
 *     it, leaving the bubble stuck. v5 adds a watchdog (every 10 s) that
 *     reads a Dart heartbeat (written by RecordingService on every
 *     update from Dart): "starting" older than 90 s, or
 *     "recording"/"processing" with no Dart heartbeat for 45 s, resets
 *     the bubble to idle and stops the mic service. The native timer no
 *     longer refreshes the heartbeat itself, so it cannot mask a dead
 *     Dart any more. Dart also reconciles on every tap it cannot honour.
 *  e) Taps during "processing"/"stopping" used to queue a bogus "start".
 *     They are now ignored — a stop is already in flight.
 *  f) Dragging the bubble to the X mid-recording used to leave the
 *     session recording silently with no stop button. It now stores a
 *     pending "stop" for Dart and stops the mic service immediately.
 *  g) Pending actions older than 30 minutes are discarded as stale, so
 *     an old tap cannot start a surprise recording on a later app open.
 */
class NativeBubbleService : Service() {

    companion object {
        const val CHANNEL_ID = "voicetype_native_bubble"
        const val NOTIFICATION_ID = 1003
        const val ACTION_START = "com.voicetype.voicetype.nativebubble.START"
        const val ACTION_STOP = "com.voicetype.voicetype.nativebubble.STOP"
        const val ACTION_SET_STATE = "com.voicetype.voicetype.nativebubble.SET_STATE"
        const val ACTION_UPDATE = "com.voicetype.voicetype.nativebubble.UPDATE"
        const val ACTION_WATCHDOG = "com.voicetype.voicetype.nativebubble.WATCHDOG"
        const val EXTRA_BUBBLE_ACTION = "bubble_action"
        const val EXTRA_STATE = "state"
        /** v6: id of the ONE shared FlutterEngine (see ensureBackgroundEngine). */
        const val ENGINE_ID = "voicetype_engine"
        /** v6: close-target diameter, Messenger-style (was 56dp square). */
        const val CLOSE_SIZE_DP = 42

        private const val PREFS = "voicetype_bubble"
        private const val KEY_STATE = "state"
        private const val KEY_STATE_TIME = "state_time"
        private const val KEY_PENDING = "pending_action"
        private const val KEY_PENDING_TIME = "pending_action_time"
        private const val KEY_X = "bubble_x"
        private const val KEY_Y = "bubble_y"

        /** v5: after this long with no Dart heartbeat, the bubble is lying. */
        private const val STUCK_STARTING_MS = 90_000L
        private const val HEARTBEAT_TIMEOUT_MS = 45_000L
        private const val PENDING_STALE_MS = 30_000L
        private const val WATCHDOG_ALARM_MS = 15 * 60 * 1000L

        @Volatile
        var stopRequested = false

        private fun bubblePrefs(context: Context) =
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        fun getState(context: Context): String =
            bubblePrefs(context).getString(KEY_STATE, "idle") ?: "idle"

        /** Persists the state without touching the service (bubble off). */
        fun persistState(context: Context, state: String) {
            // v5: also stamp the change time — the watchdog uses it to
            // spot a state Dart never confirmed (e.g. "starting" forever).
            bubblePrefs(context).edit()
                .putString(KEY_STATE, state)
                .putLong(KEY_STATE_TIME, System.currentTimeMillis())
                .apply()
        }

        fun setState(context: Context, state: String) {
            persistState(context, state)
            val intent = Intent(context, NativeBubbleService::class.java).apply {
                action = ACTION_SET_STATE
                putExtra(EXTRA_STATE, state)
            }
            try { context.startService(intent) } catch (_: Exception) { }
        }

        fun setPendingAction(context: Context, action: String) {
            bubblePrefs(context).edit()
                .putString(KEY_PENDING, action)
                .putLong(KEY_PENDING_TIME, System.currentTimeMillis())
                .apply()
        }

        /** Returns the pending action and clears it, or null. v5: stale
         * actions (> 30 seconds old) are discarded, not fired. */
        fun takePendingAction(context: Context): String? {
            val prefs = bubblePrefs(context)
            val action = prefs.getString(KEY_PENDING, null) ?: return null
            val whenMs = prefs.getLong(KEY_PENDING_TIME, 0L)
            prefs.edit().remove(KEY_PENDING).remove(KEY_PENDING_TIME).apply()
            if (whenMs != 0L &&
                System.currentTimeMillis() - whenMs > PENDING_STALE_MS
            ) {
                return null
            }
            return action
        }

        fun peekPendingAction(context: Context): String? =
            bubblePrefs(context).getString(KEY_PENDING, null)

        /** Reads the Flutter SharedPreferences flag the app sets when the bubble is on. */
        fun isBubbleEnabled(context: Context): Boolean {
            return try {
                val prefs = context.getSharedPreferences(
                    "FlutterSharedPreferences", Context.MODE_PRIVATE,
                )
                prefs.getBoolean("flutter.bubbleEnabled", false)
            } catch (_: Exception) { false }
        }

        // ---- v6: ONE shared background FlutterEngine ------------------
        // Why it exists: in v4/v5 a bubble tap had to launch MainActivity
        // (visible, ~1s flash, then moveTaskToBack) because the Whisper
        // session lives in Dart. That flash is what the user complained
        // about. The fix is a single cached engine that the bubble service
        // and MainActivity SHARE:
        //  * NativeBubbleService.ensureBackgroundEngine() creates it (once)
        //    and runs Dart main() headless — HomePage._init loads the model
        //    and the session, exactly as when the app opens normally.
        //  * MainActivity.getCachedEngineId() returns ENGINE_ID when the
        //    cache holds it, so opening the app reuses the SAME engine —
        //    never a second engine, never a second Whisper session or a
        //    second mic capture. TranscribeCppPlugin / SharedPreferences
        //    are auto-registered by the FlutterEngine constructor, so a
        //    manually created engine gets the same plugins as the UI one.
        //  * A tap then invokes "bubbleAction" on that engine's
        //    binaryMessenger directly — no Activity is launched at all.
        //    MainActivity is only launched as a last resort if the engine
        //    cannot be created/invoked (documented fallback, v6).
        // No new permission is needed for this: the engine runs inside
        // the app's own foreground service process.
        @Synchronized
        fun ensureBackgroundEngine(context: Context): Boolean {
            try {
                val cache = FlutterEngineCache.getInstance()
                if (cache.get(ENGINE_ID) != null) return true
                val app = context.applicationContext
                val engine = FlutterEngine(app)
                NativeBridge.channel(engine).setMethodCallHandler { call, result ->
                    if (!NativeBridge.handle(app, call, result)) result.notImplemented()
                }
                cache.put(ENGINE_ID, engine)
                engine.dartExecutor.executeDartEntrypoint(
                    DartExecutor.DartEntrypoint.createDefault(),
                )
                return true
            } catch (_: Exception) {
                FlutterEngineCache.getInstance().remove(ENGINE_ID)
                return false
            }
        }

        fun isEngineRunning(context: Context): Boolean {
            return try {
                FlutterEngineCache.getInstance().get(ENGINE_ID) != null
            } catch (_: Exception) {
                false
            }
        }

        /** Invokes "bubbleAction" on the shared engine. False = no engine. */
        fun invokeBubbleAction(context: Context, action: String): Boolean {
            return try {
                val engine = FlutterEngineCache.getInstance().get(ENGINE_ID)
                    ?: return false
                MethodChannel(
                    engine.dartExecutor.binaryMessenger,
                    "voicetype/native",
                ).invokeMethod("bubbleAction", mapOf("action" to action))
                true
            } catch (_: Exception) {
                false
            }
        }

        fun setBubbleEnabled(context: Context, enabled: Boolean) {
            try {
                context.getSharedPreferences(
                    "FlutterSharedPreferences", Context.MODE_PRIVATE,
                ).edit().putBoolean("flutter.bubbleEnabled", enabled).apply()
            } catch (_: Exception) { }
        }

        /**
         * v5: hard-bounded start. Returns false (no throw) when the overlay
         * permission is missing or the service could not be started — the
         * caller must show the user what is missing instead of assuming
         * the bubble is up.
         */
        fun start(context: Context): Boolean {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                !Settings.canDrawOverlays(context)
            ) {
                return false
            }
            stopRequested = false
            val intent = Intent(context, NativeBubbleService::class.java).apply {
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
            stopRequested = true
            val intent = Intent(context, NativeBubbleService::class.java).apply {
                action = ACTION_STOP
            }
            try { context.startService(intent) } catch (_: Exception) { }
        }

        fun update(context: Context) {
            val intent = Intent(context, NativeBubbleService::class.java).apply {
                action = ACTION_UPDATE
            }
            try { context.startService(intent) } catch (_: Exception) { }
        }

        private fun restartIntent(context: Context): PendingIntent {
            val intent = Intent(context, NativeBubbleService::class.java).apply {
                action = ACTION_START
            }
            return PendingIntent.getService(
                context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }

        /** v5: may this app use exact alarms (Android 12+ gate)? */
        fun canScheduleExact(context: Context): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
            return try {
                val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                alarm.canScheduleExactAlarms()
            } catch (_: Exception) {
                false
            }
        }

        /** v5: exact alarm when allowed — on Android 12+ only exact alarms
         * (among alarms) may start a foreground service from the
         * background, which is exactly what a killed bubble needs. Falls
         * back to an inexact alarm when exact alarms are not granted. */
        fun scheduleRestart(context: Context, delayMs: Long = 2000) {
            try {
                val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val at = SystemClock.elapsedRealtime() + delayMs
                val pi = restartIntent(context)
                if (canScheduleExact(context)) {
                    try {
                        alarm.setExactAndAllowWhileIdle(
                            AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi,
                        )
                        return
                    } catch (_: Exception) {
                    }
                }
                alarm.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi,
                )
            } catch (_: Exception) { }
        }

        /** v5: the 15-minute revival alarm. If the service was killed and
         * START_STICKY did not bring it back, this alarm fires and the
         * service re-draws the bubble (when it is still enabled). */
        fun scheduleWatchdog(context: Context) {
            try {
                val alarm = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
                val intent = Intent(context, NativeBubbleService::class.java).apply {
                    action = ACTION_WATCHDOG
                }
                val pi = PendingIntent.getService(
                    context, 1, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                val at = SystemClock.elapsedRealtime() + WATCHDOG_ALARM_MS
                if (canScheduleExact(context)) {
                    try {
                        alarm.setExactAndAllowWhileIdle(
                            AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi,
                        )
                        return
                    } catch (_: Exception) {
                    }
                }
                alarm.setAndAllowWhileIdle(
                    AlarmManager.ELAPSED_REALTIME_WAKEUP, at, pi,
                )
            } catch (_: Exception) { }
        }
    }

    private var windowManager: WindowManager? = null
    private var bubbleView: FrameLayout? = null
    private var closeView: ImageView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var closeParams: WindowManager.LayoutParams? = null
    private var bubbleBackground: GradientDrawable? = null
    private var timerText: TextView? = null
    private var micIcon: ImageView? = null
    private var spinner: ProgressBar? = null
    /** v6: state the bubble is currently showing (for applyAppearance). */
    private var currentState: String = "idle"
    private var pulseAnimator: ValueAnimator? = null

    private val handler = Handler(Looper.getMainLooper())
    private var elapsedSeconds = 0
    private var timerRunning = false
    private val timerTick = object : Runnable {
        override fun run() {
            if (!timerRunning) return
            elapsedSeconds++
            updateTimerText()
            // v5: the native timer updates the bubble's own clock ONLY.
            // It used to call RecordingService.update() here too, which
            // refreshed the Dart heartbeat even when Dart was dead — that
            // masked a dead Dart from the watchdog. The heartbeat now
            // comes from Dart alone (RecordingService.ACTION_UPDATE).
            handler.postDelayed(this, 1000)
        }
    }

    /** v5: every 10 s while the service runs — re-add a lost overlay,
     * reconcile a stuck state against the Dart heartbeat, keep the
     * revival alarm armed. */
    private val watchdogTick = object : Runnable {
        override fun run() {
            runWatchdogChecks()
            handler.postDelayed(this, 10_000)
        }
    }

    private fun startWatchdog() {
        handler.removeCallbacks(watchdogTick)
        handler.postDelayed(watchdogTick, 10_000)
    }

    private fun runWatchdogChecks() {
        try {
            // Overlay permission revoked while running: stop cleanly and
            // do NOT restart (v4 looped forever here).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
                !Settings.canDrawOverlays(this)
            ) {
                stopRequested = true
                removeViews()
                try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }
                stopSelf()
                return
            }
            // The overlay view vanished (system dropped it, rotation, a
            // transient WindowManager failure): draw it again.
            if (bubbleView == null) {
                addBubble()
                applyState(getState(this), fromDart = false)
            } else if (bubbleView?.isAttachedToWindow == false) {
                removeViews()
                addBubble()
                applyState(getState(this), fromDart = false)
            }
            // State reconciliation: is Dart still alive behind this state?
            val prefs = bubblePrefs(this)
            val state = prefs.getString(KEY_STATE, "idle") ?: "idle"
            val stateTime = prefs.getLong(KEY_STATE_TIME, 0L)
            val heartbeat = prefs.getLong(RecordingService.HEARTBEAT_KEY, 0L)
            val now = System.currentTimeMillis()
            val stateAge = if (stateTime == 0L) Long.MAX_VALUE else now - stateTime
            val heartbeatAge = if (heartbeat == 0L) Long.MAX_VALUE else now - heartbeat
            when (state) {
                "starting" -> {
                    // Dart never confirmed the tap (model still loading,
                    // mic denied, process died). Do not pretend to record.
                    if (stateAge > STUCK_STARTING_MS) resetToIdle()
                }
                "recording", "processing" -> {
                    // Dart heartbeats ~every second while recording /
                    // processing. Silence means Dart is dead — the session
                    // is gone, so the bubble must not stay red.
                    val proofreadingTranscript = state == "processing" &&
                        NativeBridge.voiceWork && LocalCorrection.busy
                    if (!proofreadingTranscript && heartbeatAge > HEARTBEAT_TIMEOUT_MS) resetToIdle()
                }
            }
            // Keep the revival alarm armed while the bubble is on.
            if (isBubbleEnabled(this)) scheduleWatchdog(this)
        } catch (_: Exception) {
            // The watchdog must never be the thing that kills the service.
        }
    }

    /** v5: forced return to the one true idle state — mic service off,
     * native timer off, bubble teal. Used when Dart is gone or a start
     * could not happen. The pending action (if any) stays stored, so a
     * tap is still never silently lost. */
    private fun resetToIdle() {
        try { RecordingService.stop(this) } catch (_: Exception) { }
        persistState(this, "idle")
        applyState("idle", fromDart = false)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // v5: no overlay check here any more — v4 called stopSelf() here
        // and onStartCommand() still ran startForeground(), which left a
        // zombie service that onDestroy() then kept restarting forever.
        // The overlay gate lives in onStartCommand() now.
        try {
            windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        } catch (_: Exception) {
            windowManager = null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRequested = true
                removeViews()
                try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_WATCHDOG -> {
                // Revival alarm: only do anything if the bubble is on.
                if (!isBubbleEnabled(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                return ensureForegroundAndBubble()
            }
            ACTION_SET_STATE -> {
                // v6 (issue 3): a state push must never be lost because the
                // view was dropped — re-add it first, then apply the state.
                if (bubbleView == null) addBubble()
                val state = intent.getStringExtra(EXTRA_STATE) ?: getState(this)
                applyState(state, fromDart = true)
                return START_STICKY
            }
            ACTION_UPDATE -> {
                // v6 (issue 4): live-apply size/opacity/colour, not just
                // re-apply the state. Also re-adds a lost view (issue 3).
                if (bubbleView == null) addBubble()
                applyAppearance()
                applyState(getState(this), fromDart = false)
                return START_STICKY
            }
            else -> {
                return ensureForegroundAndBubble()
            }
        }
    }

    /** v5: the single entry that puts the service in the foreground and
     * draws the bubble. Hard-bounded: no overlay permission, or a
     * startForeground() the system refuses (Android 12+ background-start
     * rules), stops cleanly instead of throwing and killing the process. */
    private fun ensureForegroundAndBubble(): Int {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            !Settings.canDrawOverlays(this)
        ) {
            stopRequested = true
            stopSelf()
            return START_NOT_STICKY
        }
        stopRequested = false
        createChannel()
        val notification = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } catch (_: Exception) {
            // E.g. ForegroundServiceStartNotAllowedException — started
            // from the background without an exemption. Stop cleanly; the
            // watchdog alarm / a later app open retries.
            stopSelf()
            return START_NOT_STICKY
        }
        if (bubbleView == null) addBubble()
        applyState(getState(this), fromDart = false)
        // v6: warm the shared background engine now, while the service is
        // foreground — so a later tap can reach Dart with no Activity.
        // Best-effort: engine creation failing must never kill the bubble.
        try { ensureBackgroundEngine(this) } catch (_: Exception) { }
        startWatchdog()
        if (isBubbleEnabled(this)) scheduleWatchdog(this)
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (!stopRequested && isBubbleEnabled(this)) scheduleRestart(this)
    }

    override fun onDestroy() {
        removeViews()
        handler.removeCallbacks(timerTick)
        handler.removeCallbacks(watchdogTick)
        pulseAnimator?.cancel()
        super.onDestroy()
        if (!stopRequested && isBubbleEnabled(this)) scheduleRestart(this)
    }

    // ---- overlay view ------------------------------------------------------

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics,
        ).toInt()

    private fun bubbleSizePx(): Int {
        // SharedPreferences has no getDouble — the Flutter plugin stores
        // Dart doubles as floats on Android.
        val sizeDp = try {
            getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE)
                .getFloat("flutter.bubbleSize", 64f).toInt()
        } catch (_: Exception) { 64 }
        return dp(sizeDp.coerceIn(40, 80))
    }

    private fun bubbleColor(): Int {
        return try {
            val raw = getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE)
                .getLong("flutter.bubbleColor", 0xFF00695CL)
            raw.toInt()
        } catch (_: Exception) { 0xFF00695C.toInt() }
    }

    private fun bubbleOpacity(): Float {
        return try {
            getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE)
                .getFloat("flutter.bubbleOpacity", 1.0f).coerceIn(0.3f, 1.0f)
        } catch (_: Exception) { 1.0f }
    }

    /** v5: any failure leaves bubbleView null, so the watchdog re-tries
     * on its next tick instead of the service running with a phantom
     * bubble nobody can see or tap. */
    private fun addBubble() {
        val wm = windowManager ?: return
        try {
            val size = bubbleSizePx()
            val prefs = bubblePrefs(this)
            val startX = prefs.getInt(KEY_X, 0)
            val startY = prefs.getInt(KEY_Y, 200)

            bubbleBackground = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(bubbleColor())
                setStroke(dp(2), Color.WHITE)
            }
            val layout = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
            }
            val icon = ImageView(this).apply {
                setImageResource(android.R.drawable.ic_btn_speak_now)
                setColorFilter(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
            }
            micIcon = icon
            // v6: Processing spinner — amber rotating wheel, replaces the
            // mic icon while processing (user-approved: icon, no text).
            spinner = ProgressBar(this).apply {
                isIndeterminate = true
                indeterminateTintList = ColorStateList.valueOf(0xFFF9A825.toInt())
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26))
                visibility = View.GONE
            }
            timerText = TextView(this).apply {
                text = "00:00"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                gravity = Gravity.CENTER
                visibility = View.GONE
            }
            layout.addView(icon)
            layout.addView(spinner)
            layout.addView(timerText)
            val root = FrameLayout(this).apply {
                background = bubbleBackground
                alpha = bubbleOpacity()
                addView(layout, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                ))
            }
            bubbleView = root

            bubbleParams = WindowManager.LayoutParams(
                size, size,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = dp(startX)
                y = dp(startY)
            }
            root.contentDescription = "VoiceType microphone. Long press to proofread."
        root.setOnClickListener { handleTap() }
        root.setOnLongClickListener { handleCorrection(); true }
        root.setOnTouchListener(BubbleTouchListener())
            wm.addView(root, bubbleParams)

            // v6: close target, Messenger-style — small (42dp) CIRCLE,
            // dark translucent (not solid bright red), white X centred,
            // subtle. Only visible while dragging (fades in/out, see the
            // touch listener). Behaviour unchanged: drop the bubble on it
            // to close (and stop recording, see closeBubble()).
            closeView = ImageView(this).apply {
                setImageResource(android.R.drawable.ic_menu_close_clear_cancel)
                setColorFilter(Color.WHITE)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.argb(170, 30, 30, 30))
                    setStroke(dp(1), Color.argb(90, 255, 255, 255))
                }
                setPadding(dp(11), dp(11), dp(11), dp(11))
                alpha = 0f
                visibility = View.GONE
            }
            closeParams = WindowManager.LayoutParams(
                dp(CLOSE_SIZE_DP), dp(CLOSE_SIZE_DP),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else
                    @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = dp(80)
            }
            try { wm.addView(closeView, closeParams) } catch (_: Exception) { }
        } catch (_: Exception) {
            // addView threw (e.g. BadTokenException / SecurityException):
            // leave nothing half-added; the watchdog retries.
            try { bubbleView?.let { wm.removeView(it) } } catch (_: Exception) { }
            bubbleView = null
            closeView = null
        }
    }

    private fun removeViews() {
        stopPulse()
        val wm = windowManager ?: return
        try { bubbleView?.let { wm.removeView(it) } } catch (_: Exception) { }
        try { closeView?.let { wm.removeView(it) } } catch (_: Exception) { }
        bubbleView = null
        closeView = null
    }

    private fun mmSs(seconds: Int): String =
        "%02d:%02d".format(seconds / 60, seconds % 60)

    private fun updateTimerText() {
        try { timerText?.text = mmSs(elapsedSeconds) } catch (_: Exception) { }
    }

    private fun stateColor(state: String): Int = when (state) {
        "recording", "starting" -> 0xFFD32F2F.toInt() // red
        "processing", "stopping" -> 0xFFF9A825.toInt() // amber
        "failed" -> 0xFFD32F2F.toInt()
        else -> bubbleColor() // idle: user's chosen colour (teal default)
    }

    /** v6 (issue 4): live-apply size / opacity / colour to the
     * existing view — no service restart, no bubble restart. Called from
     * ACTION_UPDATE (sliders / colour chips in the app). Size and opacity
     * are Dart doubles stored as floats by SharedPreferences (same
     * float-vs-double fix as v4 bubbleSizePx). */
    private fun applyAppearance() {
        val root = try { bubbleView } catch (_: Exception) { null } ?: return
        try {
            val size = bubbleSizePx()
            bubbleParams?.let { p ->
                p.width = size
                p.height = size
                try { windowManager?.updateViewLayout(root, p) } catch (_: Exception) { }
            }
            root.alpha = bubbleOpacity()
            bubbleBackground?.setColor(stateColor(currentState))
            root.invalidate()
            closeParams?.let { p ->
                p.width = dp(CLOSE_SIZE_DP)
                p.height = dp(CLOSE_SIZE_DP)
                try { closeView?.let { windowManager?.updateViewLayout(it, p) } } catch (_: Exception) { }
            }
        } catch (_: Exception) { }
    }

    /** Applies a state to the bubble view itself. Runs in the service, no Dart.
     * v6 (Processing fix): on "processing"/"stopping" the native timer is
     * stopped IMMEDIATELY — timerRunning = false, callbacks removed, timer
     * text hidden — and the mic icon is replaced by the amber spinner.
     * The count never keeps running (9, 10, 11…) while processing. */
    private fun applyState(state: String, fromDart: Boolean) {
        currentState = state
        val root = try { bubbleView } catch (_: Exception) { null } ?: return
        try {
            bubbleBackground?.setColor(stateColor(state))
            root.invalidate()
        } catch (_: Exception) { }
        when (state) {
            "recording", "starting" -> {
                // Red mic + mm:ss counting.
                try { micIcon?.visibility = View.VISIBLE } catch (_: Exception) { }
                try { spinner?.visibility = View.GONE } catch (_: Exception) { }
                timerText?.visibility = View.VISIBLE
                if (!timerRunning) {
                    // Dart confirming "recording" must not reset the clock
                    // that started at the tap; only start it if stopped.
                    timerRunning = true
                    handler.removeCallbacks(timerTick)
                    handler.postDelayed(timerTick, 1000)
                }
                startPulse()
                updateTimerText()
            }
            "processing", "stopping" -> {
                // v6: freeze the clock the instant the user taps stop.
                // Amber spinner instead of the mic, no counting, no text.
                timerRunning = false
                handler.removeCallbacks(timerTick)
                timerText?.visibility = View.GONE
                stopPulse()
                try { micIcon?.visibility = View.GONE } catch (_: Exception) { }
                try { spinner?.visibility = View.VISIBLE } catch (_: Exception) { }
            }
            else -> {
                // idle / failed / ready: teal mic, timer stops and resets.
                timerRunning = false
                handler.removeCallbacks(timerTick)
                elapsedSeconds = 0
                timerText?.visibility = View.GONE
                stopPulse()
                try { micIcon?.visibility = View.VISIBLE } catch (_: Exception) { }
                try { spinner?.visibility = View.GONE } catch (_: Exception) { }
            }
        }
    }

    private fun startPulse() {
        try {
            if (pulseAnimator?.isRunning == true) return
            pulseAnimator?.cancel()
            pulseAnimator = ValueAnimator.ofFloat(1.0f, 0.82f, 1.0f).apply {
                duration = 900
                repeatCount = ValueAnimator.INFINITE
                addUpdateListener { anim ->
                    try {
                        bubbleView?.scaleX = anim.animatedValue as Float
                        bubbleView?.scaleY = anim.animatedValue as Float
                    } catch (_: Exception) { }
                }
                start()
            }
        } catch (_: Exception) { }
    }

    private fun stopPulse() {
        try {
            pulseAnimator?.cancel()
            pulseAnimator = null
            bubbleView?.scaleX = 1.0f
            bubbleView?.scaleY = 1.0f
        } catch (_: Exception) { }
    }

    // ---- tap / drag ----------------------------------------------------------

    private inner class BubbleTouchListener : View.OnTouchListener {
        private var downX = 0f
        private var downY = 0f
        private var downTime = 0L
        private var startParamX = 0
        private var startParamY = 0
        private var moved = false

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val params = bubbleParams ?: return false
            return try {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.rawX
                        downY = event.rawY
                        downTime = SystemClock.uptimeMillis()
                        startParamX = params.x
                        startParamY = params.y
                        moved = false
                        // v6: close target fades in while dragging.
                        try {
                            closeView?.visibility = View.VISIBLE
                            closeView?.animate()?.alpha(1f)?.setDuration(150)?.start()
                        } catch (_: Exception) { }
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = (event.rawX - downX).toInt()
                        val dy = (event.rawY - downY).toInt()
                        if (abs(dx) > dp(8) || abs(dy) > dp(8)) moved = true
                        params.x = startParamX + dx
                        params.y = startParamY + dy
                        try { windowManager?.updateViewLayout(v, params) } catch (_: Exception) { }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        // v6: close target fades out when the drag ends.
                        try {
                            closeView?.animate()?.alpha(0f)?.setDuration(150)
                                ?.withEndAction {
                                    try { closeView?.visibility = View.GONE } catch (_: Exception) { }
                                }?.start()
                        } catch (_: Exception) {
                            try { closeView?.visibility = View.GONE } catch (_: Exception) { }
                        }
                        if (event.action == MotionEvent.ACTION_CANCEL) {
                            params.x = startParamX
                            params.y = startParamY
                            windowManager?.updateViewLayout(v, params)
                            return true
                        }
                        if (!moved) {
                            params.x = startParamX
                            params.y = startParamY
                            windowManager?.updateViewLayout(v, params)
                            if (SystemClock.uptimeMillis() - downTime < 500) handleTap()
                            else handleCorrection()
                        } else if (isOverClose(event.rawX, event.rawY)) {
                            closeBubble()
                        } else {
                            // Save position for the next start.
                            try {
                                bubblePrefs(this@NativeBubbleService).edit()
                                    .putInt(KEY_X, (params.x / resources.displayMetrics.density).toInt())
                                    .putInt(KEY_Y, (params.y / resources.displayMetrics.density).toInt())
                                    .apply()
                            } catch (_: Exception) { }
                        }
                        true
                    }
                    else -> false
                }
            } catch (_: Exception) {
                // A touch handler must never throw — a crash here kills
                // the service and takes the bubble with it.
                false
            }
        }

        private fun isOverClose(rawX: Float, rawY: Float): Boolean {
            // v6: hit area matches the visible 42dp circle (its bounding
            // square) — not the old 56dp size.
            return try {
                val metrics = resources.displayMetrics
                val closeSize = dp(CLOSE_SIZE_DP)
                val cx = metrics.widthPixels / 2
                val cy = metrics.heightPixels - dp(80) - closeSize / 2
                abs(rawX - cx) < closeSize && abs(rawY - cy) < closeSize
            } catch (_: Exception) {
                false
            }
        }
    }

    /** v5: closing the bubble mid-recording used to leave the session
     * recording silently with no stop button. Now Dart is told to stop
     * (pending action, consumed on next open) and the mic service is
     * stopped immediately. */
    private fun closeBubble() {
        try {
            val state = getState(this)
            if (state == "recording" || state == "starting" || state == "processing") {
                setPendingAction(this, "stop")
                invokeBubbleAction(this, "stop")
                try { RecordingService.stop(this) } catch (_: Exception) { }
            }
            stopRequested = true
            setBubbleEnabled(this, false)
            persistState(this, "idle")
            removeViews()
            try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Exception) { }
            stopSelf()
        } catch (_: Exception) { }
    }

    /**
     * THE tap handler. Runs entirely in this service — no Dart, no engine.
     * Gives visible feedback first, then hands the real work to the app.
     * v5: fully guarded — a tap must never throw, and a tap while a stop
     * is already in flight is ignored instead of queueing a bogus start.
     */
    private fun handleCorrection() {
        if (NativeBridge.voiceWork) {
            LocalCorrection.cancel()
            return
        }
        if (getState(this) in setOf("recording", "starting", "stopping", "processing") && !LocalCorrection.busy) return
        applyState("processing", fromDart = false)
        LocalCorrection.correctFocused(this) { applyState(getState(this), fromDart = false) }
    }

    private fun voiceEnabled(): Boolean =
        getSharedPreferences("FlutterSharedPreferences", MODE_PRIVATE)
            .getBoolean("flutter.voiceEnabled", true)

    private fun handleTap() {
        try {
            val state = getState(this)
            // v5: a stop is already in flight — ignore the tap. (Before,
            // this queued a "start" that Dart then refused, leaving the
            // bubble stuck on "starting".)
            if (state == "processing" || state == "stopping") return
            val wantStop = state == "recording" || state == "starting"
            if (!wantStop && (LocalCorrection.busy || NativeBridge.voiceWork || !voiceEnabled())) return
            val action = if (wantStop) "stop" else "start"
            // 1) Visible feedback NOW, before anything else.
            if (wantStop) {
                setState(this, "stopping")
                applyState("stopping", fromDart = false)
            } else {
                elapsedSeconds = 0
                setState(this, "starting")
                applyState("starting", fromDart = false)
                if (!RecordingService.hasMicPermission(this)) {
                    showMicMissingNotification()
                    resetToIdle()
                    return
                }
                PasteAccessibilityService.captureDictationTarget()
            }
            // 2) Store the action so it survives even if the launch below fails.
            setPendingAction(this, action)
            // 3) v6: reach Dart WITHOUT opening the visible main app.
            // The shared background engine (created/warmed when the bubble
            // started) runs the same Dart isolate MainActivity uses, so a
            // tap invokes "bubbleAction" on it directly — the user stays in
            // WhatsApp / Notes / whatever they were in, no flash, no
            // moveTaskToBack dance. If the engine cannot be created or
            // reached (last resort only), fall back to launching
            // MainActivity with the action — the pending action stored
            // above still lets Dart consume it once the model is ready.
            val delivered = try {
                ensureBackgroundEngine(this) && invokeBubbleAction(this, action)
            } catch (_: Exception) {
                false
            }
            if (!delivered) {
                try {
                    val intent = Intent(this, MainActivity::class.java).apply {
                        putExtra(EXTRA_BUBBLE_ACTION, action)
                        addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                                Intent.FLAG_ACTIVITY_REORDER_TO_FRONT,
                        )
                    }
                    startActivity(intent)
                } catch (_: Exception) {
                    // Launch failed too: the pending action stays stored
                    // and is consumed on the next app open, and the bubble
                    // + notification already show the state, so the tap
                    // was not silent.
                }
            }
        } catch (_: Exception) {
            // A tap must never crash the service — that is exactly the
            // "bubble closes after one or two uses" failure.
        }
    }

    /** v5: the tap cannot start recording without the mic — say so in a
     * notification (with a tap-to-open action) instead of silently
     * showing red and doing nothing. */
    private fun showMicMissingNotification() {
        try {
            createChannel()
            val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
            val pending = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentTitle("VoiceType — microphone permission needed")
                .setContentText("Open VoiceType to allow the microphone, then tap the bubble again.")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            val manager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            manager.notify(NOTIFICATION_ID + 2, notification)
        } catch (_: Exception) { }
    }

    // ---- notification ---------------------------------------------------------

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        try {
            val manager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (manager.getNotificationChannel(CHANNEL_ID) == null) {
                manager.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "VoiceType bubble",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "Keeps the VoiceType floating bubble alive."
                    },
                )
            }
        } catch (_: Exception) { }
    }

    private fun buildNotification(): Notification {
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("VoiceType bubble is on")
            .setContentText("Tap the bubble to dictate in any app.")
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }
}
