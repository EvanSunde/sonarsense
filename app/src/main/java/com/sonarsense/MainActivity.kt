package com.sonarsense

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.sonarsense.Ui.button
import com.sonarsense.Ui.card
import com.sonarsense.Ui.dp
import com.sonarsense.Ui.row
import com.sonarsense.Ui.screen
import com.sonarsense.Ui.text
import com.sonarsense.Ui.title

class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var calText: TextView
    private lateinit var a11yText: TextView
    private lateinit var modeText: TextView
    private lateinit var gestureText: TextView
    private lateinit var live: LiveView
    private lateinit var alarmText: TextView
    private var pending: (() -> Unit)? = null

    private val onLive: (LiveState) -> Unit = { s ->
        live.update(s)
        modeText.text = "${s.mode}: ${s.status}"
        gestureText.text = s.lastGesture?.let { "Gesture: $it" } ?: " "
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val col = screen()
        col.addView(title("SonarSense", "Your phone's speaker and mic as an ultrasonic sonar. Nothing is recorded or uploaded."))

        // Setup
        col.addView(card("SETUP").apply {
            calText = text(prefs.calibrationNote, 14f, Ui.MUTED); addView(calText)
            addView(button("Calibrate speaker + mic", primary = true) { withMic { calibrate() } })
            a11yText = text("", 14f, Ui.MUTED); addView(a11yText)
            addView(button("Allow air-scroll in other apps") { ScrollAccessibilityService.openSettings(this@MainActivity) })
            addView(button("Train on my hand (personal AI model)") { withMic { SonarService.stop(this@MainActivity); startActivity(Intent(this@MainActivity, TrainActivity::class.java)) } })
        })

        // Live view
        col.addView(card("LIVE").apply {
            modeText = text("Sonar off", 14f); addView(modeText)
            live = LiveView(context); addView(live, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            gestureText = text(" ", 16f, Ui.ACCENT2); addView(gestureText)
        })

        // Modes
        col.addView(card("AIR GESTURES").apply {
            addView(text("Hold your hand 5–20 cm above the phone. Quick push toward = scroll down, pull away = scroll up, " +
                "a short tap in the air = play/pause. Small slow movements scroll smoothly.", 14f, Ui.MUTED))
            addView(row(
                button("Air scroll", primary = true) { withMic { SonarService.start(this@MainActivity, SonarService.Mode.SCROLL) } },
                button("Media control") { withMic { SonarService.start(this@MainActivity, SonarService.Mode.MEDIA) } },
            ))
            addView(Switch(context).apply {
                text = "Smooth scrolling with small movements"; setTextColor(Ui.TEXT); isChecked = prefs.fineScroll
                setPadding(0, dp(10), 0, dp(4))
                setOnCheckedChangeListener { _, on -> prefs.fineScroll = on }
            })
            addView(text("Scroll sensitivity", 13f, Ui.MUTED))
            addView(SeekBar(context).apply {
                max = 100; progress = ((prefs.scrollGain - 10f) / 90f * 100).toInt()
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { prefs.scrollGain = 10f + 90f * p / 100 }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            })
        })

        col.addView(card("PRESENCE").apply {
            addView(text("Pauses your music or video when you walk away from the phone and resumes it when you're back.", 14f, Ui.MUTED))
            addView(button("Start presence") { withMic { SonarService.start(this@MainActivity, SonarService.Mode.PRESENCE) } })
        })

        col.addView(card("BREATHING").apply {
            addView(text("See your breathing live from up to about a metre away, no wearable. Includes a guided slow-breathing coach.", 14f, Ui.MUTED))
            addView(button("Open breathing") { withMic { SonarService.stop(this@MainActivity); startActivity(Intent(this@MainActivity, BreathingActivity::class.java)) } })
        })

        col.addView(card("SLEEP").apply {
            addView(text("Put the phone on the nightstand, speaker facing you, within about 1 m of your chest. Keep it charging.", 14f, Ui.MUTED))
            alarmText = text("", 14f); addView(alarmText); refreshAlarmText()
            addView(Switch(context).apply {
                text = "Smart alarm (wake in light sleep)"; setTextColor(Ui.TEXT); isChecked = prefs.alarmEnabled
                setPadding(0, dp(8), 0, dp(4))
                setOnCheckedChangeListener { _, on -> prefs.alarmEnabled = on; refreshAlarmText() }
            })
            addView(row(
                button("Wake by…") {
                    TimePickerDialog(this@MainActivity, { _, h, m -> prefs.alarmMinute = h * 60 + m; refreshAlarmText() },
                        prefs.alarmMinute / 60, prefs.alarmMinute % 60, true).show()
                },
                button("Window") {
                    val opts = arrayOf("10 min", "20 min", "30 min", "45 min")
                    AlertDialog.Builder(this@MainActivity).setTitle("Wake up to this much earlier")
                        .setItems(opts) { _, i -> prefs.alarmWindow = intArrayOf(10, 20, 30, 45)[i]; refreshAlarmText() }.show()
                },
            ))
            addView(button("Start sleep tracking", primary = true) { withMic { SonarService.start(this@MainActivity, SonarService.Mode.SLEEP) } })
            addView(button("Sleep reports") { startActivity(Intent(this@MainActivity, SleepReportActivity::class.java)) })
        })

        col.addView(button("Stop sonar") { SonarService.stop(this); modeText.text = "Sonar off" })
        col.addView(text("\nThe tones are 18–21 kHz: silent for most adults, though some young people and many pets can hear them. " +
            "Keep media volume above half, and unplug headphones (the sound must come from the loudspeaker).", 12f, Ui.MUTED))
    }

    override fun onResume() {
        super.onResume()
        LiveBus.listen(onLive)
        LiveBus.latest?.let(onLive)
        val on = ScrollAccessibilityService.isEnabled(this)
        a11yText.text = if (on) "Air-scroll in other apps: allowed" else "Air-scroll in other apps: not allowed yet (needed only for Air scroll)"
        if (SonarService.running == null) modeText.text = "Sonar off"
        if (SonarEngine.mediaVolume(this) < 0.4f) calText.text = prefs.calibrationNote + "\nMedia volume is low: raise it for a stronger sonar."
    }

    override fun onPause() { LiveBus.unlisten(onLive); super.onPause() }

    private fun refreshAlarmText() {
        val end = prefs.alarmMinute
        val start = (end - prefs.alarmWindow + 1440) % 1440
        alarmText.text = if (prefs.alarmEnabled) "Smart alarm: between %d:%02d and %d:%02d".format(start / 60, start % 60, end / 60, end % 60)
        else "Smart alarm off"
    }

    private fun calibrate() {
        SonarService.stop(this)
        calText.text = "Calibrating… keep still and quiet for 3 seconds."
        Calibrator.run(this) { cal, err ->
            runOnUiThread {
                if (cal == null) { calText.text = "Calibration failed: $err"; return@runOnUiThread }
                prefs.carriers = cal.chosen
                val lines = cal.candidates.indices.joinToString("  ") { "%.1fk %.0fdB".format(cal.candidates[it] / 1000f, cal.snrDb[it]) }
                prefs.calibrationNote = "Using ${cal.chosen.joinToString(", ") { "%.1f".format(it / 1000f) }} kHz · signal ${Calibrator.quality(cal)} · mic ${cal.source}\n$lines"
                calText.text = prefs.calibrationNote
            }
        }
    }

    /** Runs [action] once microphone (and on Android 13+, notification) permission is granted. */
    private fun withMic(action: () -> Unit) {
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) need += Manifest.permission.RECORD_AUDIO
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            need += Manifest.permission.POST_NOTIFICATIONS
        if (need.isEmpty()) { action(); return }
        pending = action
        requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        val micOk = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (micOk) pending?.invoke() else Toast.makeText(this, "The sonar needs the microphone to hear its echoes.", Toast.LENGTH_LONG).show()
        pending = null
    }
}
