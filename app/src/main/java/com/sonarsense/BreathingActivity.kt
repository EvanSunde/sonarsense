package com.sonarsense

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.sonarsense.Ui.button
import com.sonarsense.Ui.card
import com.sonarsense.Ui.dp
import com.sonarsense.Ui.row
import com.sonarsense.Ui.screen
import com.sonarsense.Ui.text
import com.sonarsense.Ui.title
import com.sonarsense.dsp.BreathingAnalyzer
import kotlin.math.PI
import kotlin.math.cos

/**
 * Live breathing from the sonar, plus a slow-breathing coach: a pacing wave to follow,
 * with your real breath drawn over it and your measured rate compared to the target.
 */
class BreathingActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = HandlerThread("breath").apply { start() }
    private val work = Handler(worker.looper)
    private var engine: SonarEngine? = null
    private lateinit var analyzer: BreathingAnalyzer
    private lateinit var wave: WaveView
    private lateinit var rate: TextView
    private lateinit var hint: TextView
    private lateinit var coachText: TextView
    private var startedAt = 0L
    /** Coach pattern in seconds (inhale, exhale); null = coach off. */
    private var coach: Pair<Float, Float>? = null
    private var coachStart = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val col = screen()
        col.addView(title("Breathing", "Place the phone 20 cm–1 m from your chest, speaker toward you, and stay still."))
        col.addView(card("YOUR BREATH").apply {
            rate = TextView(context).apply { textSize = 44f; setTextColor(Ui.TEXT); gravity = Gravity.CENTER; text = "--" }
            addView(rate)
            addView(text("breaths per minute", 13f, Ui.MUTED).apply { gravity = Gravity.CENTER })
            wave = WaveView(context)
            addView(wave, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })
            hint = text("Listening… a first reading takes about 20 seconds.", 13f, Ui.MUTED); addView(hint)
        })
        col.addView(card("COACH").apply {
            coachText = text("Follow the orange wave: breathe in as it rises, out as it falls. Slow breathing (about 6 a minute) tends to feel calming.", 14f, Ui.MUTED)
            addView(coachText)
            addView(row(
                button("6/min (4-6)") { setCoach(4f, 6f) },
                button("Box (4-4)") { setCoach(4f, 4f) },
                button("Off") { coach = null; wave.guide = null },
            ))
        })
        col.addView(button("Done") { finish() })
        start()
    }

    private fun setCoach(inhale: Float, exhale: Float) {
        coach = inhale to exhale
        coachStart = System.currentTimeMillis()
        wave.guide = { ago -> pacer(((System.currentTimeMillis() - coachStart) / 1000f) - ago) }
    }

    /** -1 (empty lungs) .. 1 (full) for the current coach pattern at time t seconds. */
    private fun pacer(t: Float): Float {
        val (i, e) = coach ?: return 0f
        if (t < 0) return -1f
        val u = t % (i + e)
        return if (u < i) -cos(PI * u / i).toFloat() else cos(PI * (u - i) / e).toFloat()
    }

    private fun start() {
        val carriers = Prefs(this).carriers
        analyzer = BreathingAnalyzer(carriers.size, 30)
        engine = SonarEngine(this, carriers) { re, im -> synchronized(analyzer) { analyzer.push(re, im) } }.also {
            it.onError = { msg -> main.post { hint.text = msg } }
            it.start()
        }
        startedAt = System.currentTimeMillis()
        work.post(tick)
    }

    private val tick = object : Runnable {
        override fun run() {
            val (res, w) = synchronized(analyzer) {
                val r = analyzer.analyze(30)
                r to analyzer.waveform(r.carrier, 30)
            }
            main.post {
                if (w.isNotEmpty()) wave.wave = w
                val secs = (System.currentTimeMillis() - startedAt) / 1000
                if (!res.rateBpm.isNaN()) {
                    rate.text = "%.1f".format(res.rateBpm)
                    hint.text = "Signal clarity ${"%.0f".format(res.snr)} (higher is better)"
                    coach?.let { (i, e) ->
                        val target = 60f / (i + e)
                        coachText.text = "Target %.1f/min · you %.1f/min".format(target, res.rateBpm) +
                            if (kotlin.math.abs(res.rateBpm - target) < 1f) " · right on pace" else ""
                    }
                } else if (secs > 25) {
                    rate.text = "--"
                    hint.text = "No clear breathing yet: move the phone closer, point the speaker at your chest, and keep still."
                }
            }
            work.postDelayed(this, 1000)
        }
    }

    override fun onDestroy() {
        work.removeCallbacksAndMessages(null)
        worker.quitSafely()
        engine?.stop()
        super.onDestroy()
    }
}
