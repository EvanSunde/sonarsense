package com.sonarsense.dsp

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** One 30-second slice of the night (the standard sleep-scoring unit). */
data class SleepEpoch(
    val index: Int,
    /** 0..1, share of seconds with body movement. */
    val movement: Float,
    /** Breaths per minute, NaN if no clean reading (e.g. while moving). */
    val breathRate: Float,
    /** Rhythm clarity; higher = steadier breathing. */
    val breathSnr: Float,
    val breathAmp: Float,
    /** Stretches of 10 s+ with almost no breathing movement and no body movement. */
    val pauses: Int,
)

enum class Stage { WAKE, LIGHT, DEEP, REM }

data class SleepSummary(
    val inBedMin: Int,
    val asleepMin: Int,
    val onsetMin: Int,
    val efficiency: Int,
    val wakeUps: Int,
    val deepMin: Int,
    val lightMin: Int,
    val remMin: Int,
    val avgBreathRate: Float,
    val pauses: Int,
    val restlessness: Int,
    val score: Int,
)

/**
 * Turns the live sonar stream into 30 s epochs: body movement from the motion tracker's
 * energy, breathing from the breathing analyzer.
 */
class SleepRecorder(k: Int) {
    val breathing = BreathingAnalyzer(k, 60)
    private var secEnergy = 0f
    private var secCount = 0
    private val secHistory = ArrayDeque<Float>()   // per-second energy, last 10 min
    private var movingSecs = 0
    private var secsInEpoch = 0
    private var refAmp = 0f
    val epochs = ArrayList<SleepEpoch>()

    /** Feed every 400 Hz frame together with the motion tracker's output for it. */
    fun push(re: FloatArray, im: FloatArray, motion: MotionSample): SleepEpoch? {
        breathing.push(re, im)
        secEnergy += motion.fastEnergy
        if (++secCount < Sonar.BASEBAND_RATE) return null
        val e = secEnergy / secCount
        secEnergy = 0f; secCount = 0

        // Movement = this second is well above the quiet baseline (low percentile of the last 10 min).
        secHistory.addLast(e)
        if (secHistory.size > 600) secHistory.removeFirst()
        val sorted = secHistory.sorted()
        val baseline = sorted[(sorted.size * 0.2).toInt().coerceAtMost(sorted.size - 1)]
        if (secHistory.size > 20 && e > baseline + MOVE_MARGIN) movingSecs++

        if (++secsInEpoch < 30) return null
        val movement = movingSecs / 30f
        movingSecs = 0; secsInEpoch = 0

        val br = breathing.analyze(60)
        val valid = !br.rateBpm.isNaN() && movement < 0.2f
        var pauses = 0
        if (valid) {
            refAmp = if (refAmp == 0f) br.amplitude else refAmp + 0.1f * (br.amplitude - refAmp)
        }
        if (movement < 0.1f && refAmp > 0f) pauses = countPauses(br.carrier)
        val ep = SleepEpoch(epochs.size, movement, if (valid) br.rateBpm else Float.NaN,
            br.snr, br.amplitude, pauses)
        epochs.add(ep)
        return ep
    }

    /** Pauses within the newest 30 s: a 10 s+ run where the breath wave nearly stops. */
    private fun countPauses(carrier: Int): Int {
        if (carrier < 0) return 0
        val w = breathing.waveform(carrier, 60)
        if (w.size < 40 * 20) return 0
        // RMS in 2 s blocks; the reference is the typical block level over the full minute.
        val blocks = w.size / 40
        val rms = FloatArray(blocks) { b ->
            var s = 0f; for (i in b * 40 until (b + 1) * 40) s += w[i] * w[i]; sqrt(s / 40)
        }
        val ref = rms.sorted()[blocks * 3 / 4]
        var run = 0; var count = 0
        // Scan the whole minute, but only count a pause in the epoch where it reaches 10 s,
        // so a pause spanning two epochs is counted once.
        for (b in 0 until blocks) {
            if (rms[b] < 0.25f * ref) { run++; if (run == 5 && b >= blocks / 2) count++ } else run = 0
        }
        return count
    }

    companion object {
        /** Seconds whose motion energy exceeds the quiet baseline by this much count as movement. */
        var MOVE_MARGIN = 1.5f
    }
}

/**
 * Estimates sleep stages from movement and breathing, the same signals consumer sleep
 * trackers use. This is an estimate, not a medical test:
 *  - WAKE: body movement, or before you first settle.
 *  - DEEP: still body and very regular, slow breathing.
 *  - REM: still body but irregular breathing (dreaming), rarely in the first hour.
 *  - LIGHT: everything else while asleep.
 */
object SleepStager {
    fun stage(epochs: List<SleepEpoch>): List<Stage> {
        val n = epochs.size
        if (n == 0) return emptyList()
        val still = BooleanArray(n) { epochs[it].movement < 0.08f }
        // Sleep onset: first 5 straight minutes of stillness.
        var onset = n
        var run = 0
        for (i in 0 until n) { if (still[i]) { if (++run == 10) { onset = i - 9; break } } else run = 0 }

        // Breathing variability: spread of the rate over +-5 min, plus rhythm clarity.
        val rv = FloatArray(n) { Float.NaN }
        for (i in 0 until n) {
            val rates = (max(0, i - 10)..min(n - 1, i + 10)).map { epochs[it].breathRate }.filter { !it.isNaN() }
            if (rates.size >= 6) {
                val m = rates.average().toFloat()
                rv[i] = sqrt(rates.map { (it - m) * (it - m) }.average().toFloat()) / max(m, 1f)
            }
        }
        val rvValid = rv.filter { !it.isNaN() }.sorted()
        val lowRv = if (rvValid.isEmpty()) 0f else rvValid[(rvValid.size * 0.3).toInt()]
        val highRv = if (rvValid.isEmpty()) 1f else rvValid[(rvValid.size * 0.75).toInt().coerceAtMost(rvValid.size - 1)]
        val snrs = epochs.map { it.breathSnr }.sorted()
        val medSnr = snrs[snrs.size / 2]

        val raw = Array(n) { i ->
            val e = epochs[i]
            val nearMove = (max(0, i - 2)..min(n - 1, i + 2)).any { epochs[it].movement > 0.15f }
            when {
                i < onset -> Stage.WAKE
                e.movement > 0.3f -> Stage.WAKE
                e.movement > 0.12f && i > 0 && epochs[i - 1].movement > 0.12f -> Stage.WAKE
                !nearMove && !rv[i].isNaN() && rv[i] <= lowRv && e.breathSnr >= medSnr -> Stage.DEEP
                !nearMove && !rv[i].isNaN() && rv[i] >= highRv && i - onset > 120 -> Stage.REM
                else -> Stage.LIGHT
            }
        }
        // Smooth out single-epoch flickers (stages last minutes, not 30 s).
        val out = raw.copyOf()
        for (i in 1 until n - 1) if (raw[i - 1] == raw[i + 1] && raw[i] != raw[i - 1] && raw[i] != Stage.WAKE) out[i] = raw[i - 1]
        return out.toList()
    }

    fun summarize(epochs: List<SleepEpoch>, stages: List<Stage>): SleepSummary {
        val n = epochs.size
        val asleep = stages.count { it != Stage.WAKE }
        val onset = stages.indexOfFirst { it != Stage.WAKE }.let { if (it < 0) n else it }
        var wakeUps = 0
        var i = onset
        while (i < n) {
            if (stages[i] == Stage.WAKE) {
                var j = i; while (j < n && stages[j] == Stage.WAKE) j++
                if (j - i >= 2 && j < n) wakeUps++   // 1 min+ awake, then back to sleep
                i = j
            } else i++
        }
        val rates = epochs.indices.filter { stages[it] != Stage.WAKE }.map { epochs[it].breathRate }.filter { !it.isNaN() }
        val restless = epochs.indices.filter { stages[it] != Stage.WAKE }.count { epochs[it].movement > 0.03f }
        val eff = if (n == 0) 0 else (100f * asleep / n).roundToInt()
        val deep = stages.count { it == Stage.DEEP }
        val rem = stages.count { it == Stage.REM }
        // Score: duration (target 7.5 h), efficiency, deep+REM share, fewer wake-ups.
        val durScore = min(1f, asleep / 900f)
        val qualScore = if (asleep == 0) 0f else min(1f, (deep + rem) / (asleep * 0.45f))
        val score = (40 * durScore + 30 * (eff / 100f) + 20 * qualScore + 10 * max(0f, 1f - wakeUps / 6f)).roundToInt()
        return SleepSummary(
            inBedMin = n / 2, asleepMin = asleep / 2, onsetMin = onset / 2, efficiency = eff,
            wakeUps = wakeUps, deepMin = deep / 2, lightMin = stages.count { it == Stage.LIGHT } / 2,
            remMin = rem / 2, avgBreathRate = if (rates.isEmpty()) Float.NaN else rates.average().toFloat(),
            pauses = epochs.sumOf { it.pauses }, restlessness = if (asleep == 0) 0 else (100f * restless / asleep).roundToInt(),
            score = score.coerceIn(0, 100),
        )
    }

    /**
     * Smart alarm check: true when the sleeper looks lightly asleep right now
     * (moved in the last few minutes, or breathing has turned irregular).
     */
    fun goodMomentToWake(epochs: List<SleepEpoch>): Boolean {
        if (epochs.size < 6) return true
        val recent = epochs.takeLast(6)
        if (recent.takeLast(3).any { it.movement > 0.05f }) return true
        val rates = recent.map { it.breathRate }.filter { !it.isNaN() }
        if (rates.size < 4) return true
        val m = rates.average().toFloat()
        val sd = sqrt(rates.map { (it - m) * (it - m) }.average().toFloat())
        return sd / m > 0.08f || abs(rates.last() - m) / m > 0.12f
    }
}
