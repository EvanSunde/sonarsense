package com.sonarsense

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import com.sonarsense.Ui.button
import com.sonarsense.Ui.card
import com.sonarsense.Ui.dp
import com.sonarsense.Ui.screen
import com.sonarsense.Ui.text
import com.sonarsense.Ui.title
import com.sonarsense.dsp.Gesture
import com.sonarsense.dsp.GestureDetector
import com.sonarsense.dsp.GestureNet
import com.sonarsense.dsp.MotionTracker

/**
 * Records a few examples of each gesture on this phone with this hand, then fine-tunes the
 * neural network on them. Real speakers, mics, cases and hands differ from the simulator the
 * factory model was trained on; this closes that gap.
 */
class TrainActivity : Activity() {
    private val main = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var prompt: TextView
    private lateinit var progress: TextView
    private var engine: SonarEngine? = null
    private lateinit var tracker: MotionTracker
    private lateinit var detector: GestureDetector

    @Volatile private var capturing = false
    private val shots = ArrayList<Pair<FloatArray, Float>>()
    private var frame = 0L
    private val xs = ArrayList<FloatArray>()
    private val ys = ArrayList<Int>()
    private var step = 0

    private val plan: List<Gesture> = (0 until REPS).flatMap { listOf(Gesture.TOWARD, Gesture.AWAY, Gesture.TAP, Gesture.NONE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)
        val col = screen()
        col.addView(title("Train on my hand", "${plan.size} short recordings, about 2 minutes. Hold your hand 5–20 cm over the phone."))
        col.addView(card().apply {
            prompt = TextView(context).apply {
                textSize = 30f; setTextColor(Ui.TEXT); gravity = Gravity.CENTER; setPadding(0, dp(40), 0, dp(40))
                text = "Ready when you are"
            }
            addView(prompt)
            progress = text("", 14f, Ui.MUTED).apply { gravity = Gravity.CENTER }; addView(progress)
        })
        col.addView(button("Start", primary = true) { begin() })
        col.addView(button(if (prefs.hasPersonalModel()) "Reset to factory model" else "Cancel") {
            if (prefs.hasPersonalModel()) { prefs.resetPersonal(); progress.text = "Factory model restored." } else finish()
        })
        col.addView(text("\nToward: a quick push toward the phone.\nAway: a quick pull away from it.\n" +
            "Tap: dip toward the phone and straight back, like tapping the air.\nNothing: keep your hand still, or move it slowly and casually.", 14f, Ui.MUTED))
    }

    private fun begin() {
        if (engine != null) return
        val carriers = prefs.carriers
        tracker = MotionTracker(carriers, com.sonarsense.dsp.Sonar.pickGuards(carriers).size)
        detector = GestureDetector(carriers.size, GestureNet.factory())
        xs.clear(); ys.clear(); step = 0
        engine = SonarEngine(this, carriers) { re, im ->
            val s = tracker.process(re, im)
            detector.push(s, tracker.interference)
            if (capturing && ++frame % 20 == 0L && detector.features.ready()) {
                val f = detector.snapshot()
                // Score = how much happened in the window: total path + active share.
                val score = f[39] + f[32] + f[33] + f[34] + f[35]
                synchronized(shots) { shots += f to score }
            }
        }.also {
            it.onError = { msg -> main.post { prompt.text = msg } }
            it.start()
        }
        prompt.text = "Hold still…"
        main.postDelayed({ next() }, 2500)
    }

    private fun next() {
        if (step >= plan.size) { finishTraining(); return }
        val g = plan[step]
        progress.text = "${step + 1} / ${plan.size}"
        prompt.text = "Get ready:\n" + label(g)
        prompt.setTextColor(Ui.MUTED)
        main.postDelayed({
            synchronized(shots) { shots.clear() }
            capturing = true
            prompt.text = if (g == Gesture.NONE) "Nothing…" else "Now: " + label(g)
            prompt.setTextColor(Ui.ACCENT)
            main.postDelayed({
                capturing = false
                val taken = synchronized(shots) { shots.toList() }
                if (taken.isNotEmpty()) {
                    if (g == Gesture.NONE) taken.shuffled().take(2).forEach { xs += it.first; ys += 0 }
                    else { xs += taken.maxBy { it.second }.first; ys += g.ordinal }
                }
                step++
                next()
            }, 1400)
        }, 1100)
    }

    private fun finishTraining() {
        engine?.stop(); engine = null
        prompt.setTextColor(Ui.TEXT)
        prompt.text = "Learning…"
        Thread {
            val base = GestureNet.factory()
            val before = accuracy(base)
            val tuned = base.copy()
            val after = tuned.fineTune(xs, ys, base)
            prefs.savePersonal(tuned)
            main.post {
                prompt.text = "Done"
                progress.text = "On your examples: factory model %.0f%% → personal model %.0f%%. It is now used for gestures."
                    .format(before * 100, after * 100)
            }
        }.start()
    }

    private fun accuracy(net: GestureNet): Float =
        xs.indices.count { i -> val p = net.predict(xs[i]); p.indices.maxBy { p[it] } == ys[i] }.toFloat() / maxOf(1, xs.size)

    private fun label(g: Gesture) = when (g) {
        Gesture.TOWARD -> "push toward"
        Gesture.AWAY -> "pull away"
        Gesture.TAP -> "tap the air"
        Gesture.NONE -> "do nothing"
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        engine?.stop()
        super.onDestroy()
    }

    companion object { const val REPS = 8 }
}
