package com.sonarsense

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import com.sonarsense.Ui.button
import com.sonarsense.Ui.card
import com.sonarsense.Ui.dp
import com.sonarsense.Ui.row
import com.sonarsense.Ui.screen
import com.sonarsense.Ui.text
import com.sonarsense.Ui.title
import com.sonarsense.dsp.SleepStager
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One night at a time: score, stages, breathing, movement. */
class SleepReportActivity : Activity() {
    private var nights: List<File> = emptyList()
    private var index = 0
    private lateinit var body: LinearLayout

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = screen()
        col.addView(title("Sleep reports", "Estimated from breathing and movement. Not a medical test."))
        col.addView(row(
            button("◀ Older") { if (index < nights.size - 1) { index++; show() } },
            button("Newer ▶") { if (index > 0) { index--; show() } },
        ))
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(body)
        nights = SleepStore.list(this)
        show()
    }

    private fun show() {
        body.removeAllViews()
        if (nights.isEmpty()) { body.addView(card().apply { addView(text("No nights recorded yet.")) }); return }
        val (start, epochs) = SleepStore.load(nights[index])
        val fmt = SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault())
        val hm = SimpleDateFormat("HH:mm", Locale.getDefault())
        if (epochs.size < 10) {
            body.addView(card(fmt.format(Date(start)).uppercase()).apply { addView(text("Too short to analyse (under 5 minutes).")) })
            return
        }
        val stages = SleepStager.stage(epochs)
        val s = SleepStager.summarize(epochs, stages)
        val end = start + epochs.size * 30_000L

        body.addView(card(fmt.format(Date(start)).uppercase()).apply {
            addView(TextView(context).apply { text = "${s.score}"; textSize = 56f; setTextColor(Ui.ACCENT); gravity = Gravity.CENTER })
            addView(text("sleep score", 13f, Ui.MUTED).apply { gravity = Gravity.CENTER })
            addView(text("Asleep ${s.asleepMin / 60}h ${s.asleepMin % 60}m of ${s.inBedMin / 60}h ${s.inBedMin % 60}m in bed · efficiency ${s.efficiency}%"))
            addView(text("Fell asleep after ${s.onsetMin} min · woke up ${s.wakeUps} time${if (s.wakeUps == 1) "" else "s"} · restless ${s.restlessness}% of sleep"))
        })
        body.addView(card("STAGES").apply {
            addView(HypnogramView(context).apply {
                this.stages = stages; movement = epochs.map { it.movement }
                startLabel = hm.format(Date(start)); endLabel = hm.format(Date(end))
            })
            addView(text("Deep ${s.deepMin} min · Light ${s.lightMin} min · REM ${s.remMin} min", 14f))
        })
        body.addView(card("BREATHING").apply {
            addView(text(if (s.avgBreathRate.isNaN()) "No clean breathing readings." else "Average while asleep: %.1f breaths/min".format(s.avgBreathRate)))
            addView(LineView(context).apply { values = epochs.map { it.breathRate }; unit = "breaths/min" },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })
            if (s.pauses > 0) addView(text("${s.pauses} stretch${if (s.pauses == 1) "" else "es"} of 10 s+ with very little breathing movement. " +
                "Shifting position can cause this too, but if it happens often and you snore or wake up tired, consider talking to a doctor.", 13f, Ui.ACCENT2))
        })
        body.addView(button("Share this night (JSON)") {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("application/json")
                .putExtra(Intent.EXTRA_TEXT, SleepStore.exportJson(nights[index])), "Share night"))
        })
    }
}
