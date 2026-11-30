package com.sonarsense

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.KeyEvent
import com.sonarsense.dsp.Gesture
import com.sonarsense.dsp.GestureDetector
import com.sonarsense.dsp.MotionTracker
import com.sonarsense.dsp.SleepRecorder
import com.sonarsense.dsp.SleepStager
import com.sonarsense.dsp.Sonar
import java.io.File
import java.util.Calendar
import kotlin.math.abs

/**
 * Foreground service that runs the sonar in one of four modes:
 *  SCROLL   – air gestures scroll any app (needs the accessibility service)
 *  MEDIA    – tap = play/pause, toward = next, away = previous
 *  PRESENCE – pauses media when you walk away, resumes when you return
 *  SLEEP    – overnight breathing + movement tracking, optional smart alarm
 */
class SonarService : Service() {
    enum class Mode(val label: String) { SCROLL("Air scroll"), MEDIA("Media control"), PRESENCE("Presence"), SLEEP("Sleep tracking") }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private var engine: SonarEngine? = null
    private var mode = Mode.SCROLL
    private var wakeLock: PowerManager.WakeLock? = null

    // Pipeline state (touched only on the audio thread).
    private lateinit var tracker: MotionTracker
    private lateinit var detector: GestureDetector
    private var recorder: SleepRecorder? = null
    private var frames = 0L
    private val trace = FloatArray(400)
    private var tracePos = 0f
    private var lastGesture: String? = null
    private var lastGestureAt = 0L
    private var fineAcc = 0f
    private var fineHold = 0
    private var fineEnabled = true
    private var scrollGain = 45f

    // Presence.
    private var secEnergy = 0f
    private var secFrames = 0
    private val secHistory = ArrayDeque<Float>()
    private var lastSeen = 0L
    private var present = true
    private var pausedByUs = false

    // Sleep.
    private var sleepFile: File? = null
    private var sleepStart = 0L
    private var alarmStart = Long.MAX_VALUE
    private var alarmEnd = Long.MAX_VALUE
    private var alarmPlayer: MediaPlayer? = null
    private var status = ""

    override fun onBind(intent: Intent?): IBinder? = null
    private val nm get() = getSystemService(NotificationManager::class.java)!!

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        prefs = Prefs(this)
        when (intent?.action) {
            ACTION_STOP -> { stopEverything(); return START_NOT_STICKY }
            ACTION_STOP_ALARM -> { stopAlarm(); stopEverything(); return START_NOT_STICKY }
        }
        val newMode = intent?.getStringExtra(EXTRA_MODE)?.let { runCatching { Mode.valueOf(it) }.getOrNull() } ?: Mode.SCROLL
        createChannels()
        status = "Starting…"
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTIF_ID, n)
        if (engine != null) stopEngine()
        mode = newMode
        running = mode
        startPipeline()
        return START_NOT_STICKY
    }

    private fun startPipeline() {
        val carriers = prefs.carriers
        val guards = Sonar.pickGuards(carriers)
        tracker = MotionTracker(carriers, guards.size)
        detector = GestureDetector(carriers.size, prefs.loadGestureNet())
        recorder = null
        fineEnabled = prefs.fineScroll
        scrollGain = prefs.scrollGain
        frames = 0
        trace.fill(0f); tracePos = 0f
        lastSeen = System.currentTimeMillis(); present = true; pausedByUs = false
        secHistory.clear()

        if (mode == Mode.SLEEP) {
            recorder = SleepRecorder(carriers.size)
            sleepStart = System.currentTimeMillis()
            sleepFile = SleepStore.begin(this, sleepStart)
            setupAlarm()
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "sonarsense:sleep").also { it.acquire(14 * 3600_000L) }
        }
        engine = SonarEngine(this, carriers, guards) { re, im -> onFrame(re, im) }.also {
            it.onError = { msg -> main.post { status = msg; updateNotification(); stopEverything() } }
            it.start()
        }
        status = when (mode) {
            Mode.SCROLL -> if (ScrollAccessibilityService.instance == null) "Turn on the SonarSense accessibility service to scroll other apps" else "Wave over the phone to scroll"
            Mode.MEDIA -> "Tap the air = play/pause · toward = next · away = previous"
            Mode.PRESENCE -> "Watching for you"
            Mode.SLEEP -> if (prefs.alarmEnabled) "Tracking · smart alarm ${fmtTime(alarmStart)}–${fmtTime(alarmEnd)}" else "Tracking your sleep"
        }
        updateNotification()
    }

    /** Audio thread, 400 Hz. */
    private fun onFrame(re: FloatArray, im: FloatArray) {
        frames++
        val s = tracker.process(re, im)
        tracePos += s.deltaMm
        if (frames % 5 == 0L) {
            System.arraycopy(trace, 1, trace, 0, trace.size - 1)
            trace[trace.size - 1] = tracePos
        }
        when (mode) {
            Mode.SCROLL, Mode.MEDIA -> {
                val g = detector.push(s, tracker.interference)
                if (g != null) { fineAcc = 0f; fineHold = GestureDetector.REFRACTORY; main.post { onGesture(g) } }
                if (mode == Mode.SCROLL && fineEnabled) fineScroll(s.deltaMm, s.consistency)
            }
            Mode.PRESENCE -> presence(s.energy)
            Mode.SLEEP -> recorder?.push(re, im, s)?.let { epoch ->
                sleepFile?.let { SleepStore.append(it, epoch) }
                main.post { onEpoch() }
            }
        }
        if (frames % 20 == 0L) {
            LiveBus.post(LiveState(mode.label, status, trace.copyOf(), detector.lastProbs.copyOf(),
                tracker.snrDb.copyOf(), tracker.interference,
                if (System.currentTimeMillis() - lastGestureAt < 1500) lastGesture else null))
        }
    }

    /** Small, steady movements scroll continuously, like dragging a page with your finger. */
    private fun fineScroll(deltaMm: Float, consistency: Float) {
        if (fineHold > 0) { fineHold--; return }
        // Only while the network sees no flick in progress and the carriers agree well.
        if (detector.lastProbs[0] > 0.6f && consistency > 0.5f) fineAcc += deltaMm
        if (frames % 40 == 0L) {
            if (abs(fineAcc) >= 1.5f) {
                val px = -fineAcc * scrollGain // hand toward the phone (negative) = scroll down
                main.post { ScrollAccessibilityService.instance?.scroll(px, fling = false) }
            }
            fineAcc = 0f
        }
    }

    private fun onGesture(g: Gesture) {
        lastGesture = g.name.lowercase(); lastGestureAt = System.currentTimeMillis()
        when (mode) {
            Mode.SCROLL -> {
                val a11y = ScrollAccessibilityService.instance
                val h = resources.displayMetrics.heightPixels
                when (g) {
                    Gesture.TOWARD -> a11y?.scroll(h * 0.45f, fling = true)
                    Gesture.AWAY -> a11y?.scroll(-h * 0.45f, fling = true)
                    Gesture.TAP -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                    Gesture.NONE -> {}
                }
            }
            Mode.MEDIA -> when (g) {
                Gesture.TAP -> mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
                Gesture.TOWARD -> mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)
                Gesture.AWAY -> mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                Gesture.NONE -> {}
            }
            else -> {}
        }
    }

    private fun mediaKey(code: Int) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    /** Audio thread. Once a second: did anything move near the phone? */
    private fun presence(energy: Float) {
        secEnergy += energy
        if (++secFrames < Sonar.BASEBAND_RATE) return
        val e = secEnergy / secFrames
        secEnergy = 0f; secFrames = 0
        secHistory.addLast(e)
        if (secHistory.size > 600) secHistory.removeFirst()
        val sorted = secHistory.sorted()
        val floor = sorted[(sorted.size / 10).coerceAtMost(sorted.size - 1)]
        val now = System.currentTimeMillis()
        if (secHistory.size > 5 && e > floor + PRESENCE_MARGIN) lastSeen = now
        val isPresent = now - lastSeen < prefs.presenceTimeout * 1000L
        if (isPresent != present) {
            present = isPresent
            main.post { onPresenceChanged(isPresent) }
        }
    }

    private fun onPresenceChanged(isPresent: Boolean) {
        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (!isPresent && am.isMusicActive) {
            mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE); pausedByUs = true
            status = "You left · media paused"
        } else if (isPresent && pausedByUs) {
            mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY); pausedByUs = false
            status = "Welcome back · media resumed"
        } else status = if (isPresent) "You're here" else "Nobody nearby"
        updateNotification()
    }

    // ---------- sleep + smart alarm ----------

    private fun setupAlarm() {
        alarmStart = Long.MAX_VALUE; alarmEnd = Long.MAX_VALUE
        if (!prefs.alarmEnabled) return
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, prefs.alarmMinute / 60); set(Calendar.MINUTE, prefs.alarmMinute % 60)
            set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        alarmEnd = cal.timeInMillis
        alarmStart = alarmEnd - prefs.alarmWindow * 60_000L
    }

    private fun onEpoch() {
        val rec = recorder ?: return
        val now = System.currentTimeMillis()
        val last = rec.epochs.lastOrNull()
        val mins = (now - sleepStart) / 60_000
        status = "Tracking · ${mins / 60}h ${mins % 60}m" +
            (last?.breathRate?.takeIf { !it.isNaN() }?.let { " · breathing ${"%.0f".format(it)}/min" } ?: "") +
            (if (prefs.alarmEnabled) " · alarm ${fmtTime(alarmStart)}–${fmtTime(alarmEnd)}" else "")
        updateNotification()
        if (alarmPlayer == null && now >= alarmStart &&
            (now >= alarmEnd || SleepStager.goodMomentToWake(rec.epochs))) ringAlarm()
    }

    private fun ringAlarm() {
        engine?.stop(); engine = null // silence the sonar while the alarm plays
        status = "Good morning! Tap Stop to see your night."
        val uri = RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
        alarmPlayer = runCatching {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                setDataSource(this@SonarService, uri)
                isLooping = true
                prepare(); start()
            }
        }.getOrNull()
        @Suppress("DEPRECATION")
        (getSystemService(Context.VIBRATOR_SERVICE) as Vibrator).vibrate(VibrationEffect.createWaveform(longArrayOf(0, 800, 600), 0))
        nm.notify(NOTIF_ID, buildNotification(alarm = true))
    }

    private fun stopAlarm() {
        alarmPlayer?.runCatching { stop(); release() }
        alarmPlayer = null
        @Suppress("DEPRECATION")
        (getSystemService(Context.VIBRATOR_SERVICE) as Vibrator).cancel()
    }

    // ---------- lifecycle ----------

    private fun stopEngine() {
        engine?.stop(); engine = null
        wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
    }

    private fun stopEverything() {
        val wasSleep = mode == Mode.SLEEP && sleepFile != null
        stopAlarm()
        stopEngine()
        running = null
        LiveBus.clear()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        if (wasSleep) {
            sleepFile = null
            // Android blocks opening screens from a notification button, so offer the report as a notification.
            val report = PendingIntent.getActivity(this, 2, Intent(this, SleepReportActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
            nm.notify(REPORT_ID, Notification.Builder(this, CH_SONAR).setSmallIcon(R.drawable.ic_sonar)
                .setContentTitle("Your sleep report is ready").setContentText("Tap to see last night")
                .setContentIntent(report).setAutoCancel(true).build())
        }
    }

    override fun onDestroy() {
        stopAlarm(); stopEngine(); running = null
        super.onDestroy()
    }

    // ---------- notifications ----------

    private fun createChannels() {
        nm.createNotificationChannel(NotificationChannel(CH_SONAR, "Sonar running", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CH_ALARM, "Smart alarm", NotificationManager.IMPORTANCE_HIGH))
    }

    private fun buildNotification(alarm: Boolean = false): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, SonarService::class.java).setAction(if (alarm) ACTION_STOP_ALARM else ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, if (alarm) CH_ALARM else CH_SONAR)
            .setSmallIcon(R.drawable.ic_sonar)
            .setContentTitle(if (alarm) "Wake up" else "SonarSense · ${mode.label}")
            .setContentText(status)
            .setStyle(Notification.BigTextStyle().bigText(status))
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, if (alarm) "Stop alarm" else "Stop", stop).build())
            .apply { if (alarm) setCategory(Notification.CATEGORY_ALARM) }
            .build()
    }

    private fun updateNotification() {
        if (alarmPlayer != null) return
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun fmtTime(ms: Long): String {
        if (ms == Long.MAX_VALUE) return "--"
        val c = Calendar.getInstance().apply { timeInMillis = ms }
        return "%d:%02d".format(c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE))
    }

    companion object {
        const val EXTRA_MODE = "mode"
        const val ACTION_STOP = "com.sonarsense.STOP"
        const val ACTION_STOP_ALARM = "com.sonarsense.STOP_ALARM"
        private const val CH_SONAR = "sonar"
        private const val CH_ALARM = "alarm"
        private const val NOTIF_ID = 7
        private const val REPORT_ID = 8
        /** Seconds whose motion energy beats the quiet floor by this much count as "someone is here". */
        var PRESENCE_MARGIN = 1.0f

        /** Mode currently running, or null. */
        @Volatile var running: Mode? = null
            private set

        fun start(ctx: Context, mode: Mode) =
            ctx.startForegroundService(Intent(ctx, SonarService::class.java).putExtra(EXTRA_MODE, mode.name))

        fun stop(ctx: Context) =
            ctx.startService(Intent(ctx, SonarService::class.java).setAction(ACTION_STOP))
    }
}
