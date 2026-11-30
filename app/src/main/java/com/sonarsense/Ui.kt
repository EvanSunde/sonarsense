package com.sonarsense

import android.app.Activity
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.sonarsense.dsp.Stage
import kotlin.math.max
import kotlin.math.min

/** Colours and small builders so every screen is written in code, without layout XML. */
object Ui {
    val BG = Color.parseColor("#0E1A1F")
    val CARD = Color.parseColor("#16262D")
    val TEXT = Color.parseColor("#E8F1F2")
    val MUTED = Color.parseColor("#8FA6AC")
    val ACCENT = Color.parseColor("#7CF0D0")
    val ACCENT2 = Color.parseColor("#F2B46D")
    val WARN = Color.parseColor("#F27D72")
    val DEEP = Color.parseColor("#4C6FFF")
    val LIGHT = Color.parseColor("#7FB2FF")
    val REM = Color.parseColor("#C38BFF")

    fun Context.dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Full-screen scrolling column; returns the column to add content to. */
    fun Activity.screen(): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(32))
        }
        // fitsSystemWindows keeps content clear of the status and navigation bars (Android 15 draws edge-to-edge).
        setContentView(ScrollView(this).apply { setBackgroundColor(BG); fitsSystemWindows = true; addView(col) })
        return col
    }

    fun Context.title(text: String, sub: String? = null): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(TextView(context).apply { this.text = text; textSize = 26f; setTextColor(TEXT); typeface = Typeface.DEFAULT_BOLD })
        if (sub != null) addView(TextView(context).apply { this.text = sub; textSize = 14f; setTextColor(MUTED); setPadding(0, dp(4), 0, dp(8)) })
    }

    fun Context.card(heading: String? = null): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(14), dp(16), dp(16))
        background = GradientDrawable().apply { setColor(CARD); cornerRadius = dp(16).toFloat() }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = dp(12) }
        if (heading != null) addView(TextView(context).apply {
            text = heading; textSize = 13f; setTextColor(ACCENT); typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.08f; setPadding(0, 0, 0, dp(6))
        })
    }

    fun Context.text(s: String, size: Float = 15f, color: Int = TEXT): TextView = TextView(this).apply {
        text = s; textSize = size; setTextColor(color); setLineSpacing(0f, 1.15f); setPadding(0, dp(2), 0, dp(2))
    }

    fun Context.button(label: String, primary: Boolean = false, onClick: () -> Unit): Button = Button(this).apply {
        text = label; isAllCaps = false; textSize = 15f
        setTextColor(if (primary) BG else TEXT)
        background = GradientDrawable().apply {
            setColor(if (primary) ACCENT else Color.parseColor("#22363E")); cornerRadius = dp(12).toFloat()
        }
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(8) }
        setOnClickListener { onClick() }
    }

    fun Context.row(vararg views: View): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        views.forEachIndexed { i, v ->
            addView(v, LinearLayout.LayoutParams(0, dp(48), 1f).apply { if (i > 0) leftMargin = dp(8); topMargin = dp(8) })
        }
    }
}

/** Live hand-position trace plus gesture-probability bars and per-carrier signal meters. */
class LiveView(ctx: Context) : View(ctx) {
    private var trace = FloatArray(0)
    private var probs = FloatArray(4)
    private var snr = FloatArray(0)
    private var interference = false
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val labels = arrayOf("none", "toward", "away", "tap")

    fun update(s: LiveState) {
        trace = s.trace; probs = s.probs; snr = s.snrDb; interference = s.interference; invalidate()
    }

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(MeasureSpec.getSize(w), (resources.displayMetrics.density * 200).toInt())

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val w = width.toFloat(); val h = height.toFloat()
        val traceH = h * 0.55f
        p.style = Paint.Style.FILL; p.color = Color.parseColor("#0F1E24")
        c.drawRoundRect(RectF(0f, 0f, w, traceH), 12 * d, 12 * d, p)
        if (trace.isNotEmpty()) {
            // Show the last 5 s, centred on the latest position, ±40 mm.
            val last = trace.last()
            path.reset()
            for (i in trace.indices) {
                val x = w * i / (trace.size - 1)
                val y = traceH / 2 + ((trace[i] - last) / 40f).coerceIn(-1f, 1f) * traceH * 0.45f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            p.style = Paint.Style.STROKE; p.strokeWidth = 2.5f * d
            p.color = if (interference) Ui.WARN else Ui.ACCENT
            c.drawPath(path, p)
        }
        p.style = Paint.Style.FILL; p.textSize = 11 * d; p.color = Ui.MUTED
        c.drawText(if (interference) "interference: ignoring" else "hand position (down = closer)", 8 * d, 14 * d, p)

        // Gesture probabilities.
        val barTop = traceH + 10 * d
        val bw = (w - 3 * 8 * d) / 4
        for (i in 0 until 4) {
            val x = i * (bw + 8 * d)
            p.color = Color.parseColor("#22363E")
            c.drawRoundRect(RectF(x, barTop, x + bw, barTop + 22 * d), 6 * d, 6 * d, p)
            p.color = if (i == 0) Ui.MUTED else Ui.ACCENT2
            c.drawRoundRect(RectF(x, barTop, x + bw * probs.getOrElse(i) { 0f }, barTop + 22 * d), 6 * d, 6 * d, p)
            p.color = Ui.TEXT; p.textSize = 11 * d
            c.drawText(labels[i], x + 6 * d, barTop + 15 * d, p)
        }
        // Carrier meters.
        val mTop = barTop + 32 * d
        p.color = Ui.MUTED; p.textSize = 11 * d
        c.drawText("echo motion per tone", 0f, mTop + 10 * d, p)
        val mw = (w - 130 * d) / max(1, snr.size)
        for (i in snr.indices) {
            val x = 130 * d + i * mw
            val f = (snr[i] / 30f).coerceIn(0f, 1f)
            p.color = Color.parseColor("#22363E"); c.drawRect(x, mTop, x + mw - 4 * d, mTop + 12 * d, p)
            p.color = Ui.ACCENT; c.drawRect(x, mTop, x + (mw - 4 * d) * f, mTop + 12 * d, p)
        }
    }
}

/** Scrolling breath wave with an optional pacing guide drawn behind it. */
class WaveView(ctx: Context) : View(ctx) {
    var wave = FloatArray(0)
        set(v) { field = v; invalidate() }
    /** Pacer phase function for the last N seconds (null = no guide). Returns -1..1. */
    var guide: ((secondsAgo: Float) -> Float)? = null
    var seconds = 30f
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(MeasureSpec.getSize(w), (resources.displayMetrics.density * 180).toInt())

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val w = width.toFloat(); val h = height.toFloat()
        p.style = Paint.Style.FILL; p.color = Color.parseColor("#0F1E24")
        c.drawRoundRect(RectF(0f, 0f, w, h), 12 * d, 12 * d, p)
        p.style = Paint.Style.STROKE
        guide?.let { g ->
            path.reset()
            for (i in 0..200) {
                val x = w * i / 200f
                val y = h / 2 - g(seconds * (1 - i / 200f)) * h * 0.38f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            p.strokeWidth = 6 * d; p.color = Color.argb(70, 242, 180, 109); c.drawPath(path, p)
        }
        if (wave.size > 1) {
            path.reset()
            for (i in wave.indices) {
                val x = w * i / (wave.size - 1)
                val y = h / 2 - wave[i] * h * 0.4f
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            p.strokeWidth = 3 * d; p.color = Ui.ACCENT; c.drawPath(path, p)
        }
    }
}

/** Hypnogram: one bar per 30 s epoch, height by stage, plus a movement strip. */
class HypnogramView(ctx: Context) : View(ctx) {
    var stages: List<Stage> = emptyList()
        set(v) { field = v; invalidate() }
    var movement: List<Float> = emptyList()
    var startLabel = ""
    var endLabel = ""
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(MeasureSpec.getSize(w), (resources.displayMetrics.density * 190).toInt())

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val w = width.toFloat()
        val rows = listOf(Stage.WAKE, Stage.REM, Stage.LIGHT, Stage.DEEP)
        val left = 52 * d; val top = 6 * d; val rowH = 30 * d
        p.textSize = 11 * d
        rows.forEachIndexed { i, s ->
            p.color = Ui.MUTED; c.drawText(s.name.lowercase(), 0f, top + i * rowH + rowH * 0.65f, p)
            p.color = Color.parseColor("#1D3038"); c.drawRect(left, top + i * rowH + rowH / 2 - 0.5f * d, w, top + i * rowH + rowH / 2 + 0.5f * d, p)
        }
        val n = stages.size
        if (n == 0) return
        val bw = (w - left) / n
        for (i in 0 until n) {
            val r = rows.indexOf(stages[i])
            p.color = when (stages[i]) { Stage.WAKE -> Ui.ACCENT2; Stage.REM -> Ui.REM; Stage.LIGHT -> Ui.LIGHT; Stage.DEEP -> Ui.DEEP }
            c.drawRect(left + i * bw, top + r * rowH + 6 * d, left + (i + 1) * bw + 0.5f, top + (r + 1) * rowH - 6 * d, p)
        }
        // Movement strip.
        val mTop = top + 4 * rowH + 8 * d
        p.color = Ui.MUTED; c.drawText("moves", 0f, mTop + 16 * d, p)
        for (i in movement.indices) {
            val m = min(1f, movement[i] * 3)
            if (m <= 0.01f) continue
            p.color = Color.argb((60 + 195 * m).toInt(), 242, 125, 114)
            c.drawRect(left + i * bw, mTop + (1 - m) * 22 * d, left + (i + 1) * bw + 0.5f, mTop + 22 * d, p)
        }
        p.color = Ui.MUTED
        c.drawText(startLabel, left, mTop + 40 * d, p)
        val ew = p.measureText(endLabel)
        c.drawText(endLabel, w - ew, mTop + 40 * d, p)
    }
}

/** Minimal line chart for breathing rate across the night. */
class LineView(ctx: Context) : View(ctx) {
    var values: List<Float> = emptyList()
        set(v) { field = v; invalidate() }
    var unit = ""
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onMeasure(w: Int, h: Int) =
        setMeasuredDimension(MeasureSpec.getSize(w), (resources.displayMetrics.density * 110).toInt())

    override fun onDraw(c: Canvas) {
        val d = resources.displayMetrics.density
        val v = values.filter { !it.isNaN() }
        if (v.size < 2) { p.color = Ui.MUTED; p.textSize = 12 * d; c.drawText("not enough clean readings", 0f, 20 * d, p); return }
        val lo = v.min() - 1; val hi = v.max() + 1
        val w = width.toFloat(); val h = height - 16 * d
        p.style = Paint.Style.STROKE; p.strokeWidth = 2 * d; p.color = Ui.ACCENT
        var prev: Pair<Float, Float>? = null
        values.forEachIndexed { i, x ->
            if (x.isNaN()) { prev = null; return@forEachIndexed }
            val px = 36 * d + (w - 36 * d) * i / (values.size - 1)
            val py = h - (x - lo) / (hi - lo) * h
            prev?.let { c.drawLine(it.first, it.second, px, py, p) }
            prev = px to py
        }
        p.style = Paint.Style.FILL; p.color = Ui.MUTED; p.textSize = 11 * d
        c.drawText("%.0f".format(hi), 0f, 12 * d, p)
        c.drawText("%.0f".format(lo), 0f, h, p)
        c.drawText(unit, 0f, h + 14 * d, p)
    }
}
