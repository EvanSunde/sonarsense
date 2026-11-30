package com.sonarsense.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** Result of one breathing analysis window. */
data class BreathResult(
    /** Breaths per minute, or NaN when no clear rhythm was found. */
    val rateBpm: Float,
    /** Peak-to-background ratio of the breathing rhythm; above ~4 is a confident reading. */
    val snr: Float,
    /** Relative breathing depth (arbitrary units, comparable within one night). */
    val amplitude: Float,
    /** Which carrier gave the cleanest signal. */
    val carrier: Int,
)

/**
 * Reads breathing from the chest's echo.
 *
 * A breath moves the chest 2–6 mm, which turns the echo phase by roughly a full cycle at
 * 20 kHz, enough to see from a metre away. Steps:
 *  1. Average the 400 Hz baseband down to 20 Hz (removes fast noise).
 *  2. Per carrier, find the direction in which the echo vector actually swings (principal
 *     component) and project onto it. This turns the 2-D wobble into a clean 1-D breath wave.
 *  3. Search 6–42 breaths/min for the strongest rhythm and score it against the background
 *     (an empty room scores about 10, so readings need 25+).
 *  4. Keep the carrier with the cleanest rhythm. Different carriers fade at different
 *     distances (multipath), so one is almost always usable.
 */
class BreathingAnalyzer(private val k: Int, private val windowSec: Int = 60) {
    private val rate = Sonar.BASEBAND_RATE / DECIM // 20 Hz
    private val n = windowSec * rate
    private val re = Array(k) { FloatArray(n) }
    private val im = Array(k) { FloatArray(n) }
    private var head = 0
    private var filled = 0
    private val accRe = FloatArray(k)
    private val accIm = FloatArray(k)
    private var accN = 0
    private val lastAxis = Array(k) { floatArrayOf(1f, 0f) }

    /** Feed one 400 Hz baseband frame (carriers first; extra entries are ignored). */
    fun push(bRe: FloatArray, bIm: FloatArray) {
        for (c in 0 until k) { accRe[c] += bRe[c]; accIm[c] += bIm[c] }
        if (++accN == DECIM) {
            for (c in 0 until k) {
                re[c][head] = accRe[c] / DECIM; im[c][head] = accIm[c] / DECIM
                accRe[c] = 0f; accIm[c] = 0f
            }
            accN = 0
            head = (head + 1) % n
            if (filled < n) filled++
        }
    }

    fun ready(minSec: Int = 20) = filled >= minSec * rate

    /** Analyse the most recent [seconds] (up to the window length). */
    fun analyze(seconds: Int = windowSec): BreathResult {
        val m = minOf(seconds * rate, filled)
        if (m < 15 * rate) return BreathResult(Float.NaN, 0f, 0f, -1)
        var best = BreathResult(Float.NaN, 0f, 0f, -1)
        for (c in 0 until k) {
            val x = project(c, m, null)
            val r = spectrumPeak(x)
            if (r.second > best.snr) best = BreathResult(r.first * 60f, r.second, r.third, c)
        }
        if (best.snr < MIN_SNR) return best.copy(rateBpm = Float.NaN)
        return best
    }

    /**
     * Breath wave for display: the last [seconds] from the given carrier, slow drift removed,
     * scaled to about ±1. The sign is kept stable between calls so the wave does not flip.
     */
    fun waveform(carrier: Int, seconds: Int = 30): FloatArray {
        val m = minOf(seconds * rate, filled)
        if (carrier < 0 || m < 2 * rate) return FloatArray(0)
        val x = project(carrier, m, lastAxis[carrier])
        // Remove drift slower than ~0.1 Hz (8 s moving average), then light smoothing.
        val w = 8 * rate
        val y = FloatArray(m)
        var acc = 0.0
        val pre = DoubleArray(m + 1)
        for (i in 0 until m) { acc += x[i]; pre[i + 1] = acc }
        for (i in 0 until m) {
            val a = max(0, i - w / 2); val b = minOf(m, i + w / 2)
            y[i] = (x[i] - (pre[b] - pre[a]) / (b - a)).toFloat()
        }
        var peak = 1e-12f
        for (v in y) peak = max(peak, abs(v))
        for (i in y.indices) y[i] /= peak
        return y
    }

    /** Projects the last m samples of carrier c onto their main axis of variation. */
    private fun project(c: Int, m: Int, keepSign: FloatArray?): FloatArray {
        val start = (head - m + n) % n
        var mr = 0.0; var mi = 0.0
        for (i in 0 until m) { val j = (start + i) % n; mr += re[c][j]; mi += im[c][j] }
        mr /= m; mi /= m
        var sxx = 0.0; var syy = 0.0; var sxy = 0.0
        for (i in 0 until m) {
            val j = (start + i) % n
            val a = re[c][j] - mr; val b = im[c][j] - mi
            sxx += a * a; syy += b * b; sxy += a * b
        }
        // Principal axis of the 2x2 covariance.
        val theta = 0.5 * kotlin.math.atan2(2 * sxy, sxx - syy)
        var ax = cos(theta).toFloat(); var ay = sin(theta).toFloat()
        if (keepSign != null) {
            if (ax * keepSign[0] + ay * keepSign[1] < 0) { ax = -ax; ay = -ay }
            keepSign[0] = ax; keepSign[1] = ay
        }
        val out = FloatArray(m)
        for (i in 0 until m) {
            val j = (start + i) % n
            out[i] = ((re[c][j] - mr) * ax + (im[c][j] - mi) * ay).toFloat()
        }
        // Remove linear trend (slow drift of the static echo).
        val t0 = (m - 1) / 2.0
        var num = 0.0; var den = 0.0
        for (i in 0 until m) { num += (i - t0) * out[i]; den += (i - t0) * (i - t0) }
        val slope = num / den
        for (i in 0 until m) out[i] = (out[i] - slope * (i - t0)).toFloat()
        return out
    }

    /** Returns (peak frequency Hz, peak/background ratio, amplitude). */
    private fun spectrumPeak(x: FloatArray): Triple<Float, Float, Float> {
        val m = x.size
        val win = FloatArray(m) { (0.5 - 0.5 * cos(2 * PI * it / (m - 1))).toFloat() }
        fun power(f: Double): Double {
            var a = 0.0; var b = 0.0
            val w = 2 * PI * f / rate
            for (i in 0 until m) { val v = x[i] * win[i]; a += v * cos(w * i); b += v * sin(w * i) }
            return a * a + b * b
        }
        val freqs = DoubleArray(((F_HI - F_LO) / F_STEP).toInt() + 1) { F_LO + it * F_STEP }
        val p = DoubleArray(freqs.size) { power(freqs[it]) }
        var bi = 0
        for (i in p.indices) if (p[i] > p[bi]) bi = i
        // Parabolic refinement of the peak.
        var f = freqs[bi]
        if (bi > 0 && bi < p.size - 1) {
            val d = (p[bi - 1] - p[bi + 1]) / (2 * (p[bi - 1] - 2 * p[bi] + p[bi + 1]))
            if (d.isFinite() && abs(d) < 1) f += d * F_STEP
        }
        // Background: median power away from the peak and its first harmonic.
        val bg = p.indices.filter { abs(freqs[it] - freqs[bi]) > 0.04 && abs(freqs[it] - 2 * freqs[bi]) > 0.04 }
            .map { p[it] }.sorted()
        val med = if (bg.isEmpty()) p[bi] else bg[bg.size / 2]
        val amp = sqrt(p[bi]) / m
        return Triple(f.toFloat(), (p[bi] / max(med, 1e-30)).toFloat(), amp.toFloat())
    }

    companion object {
        const val DECIM = 20
        const val F_LO = 0.1   // 6 breaths/min
        const val F_HI = 0.7   // 42 breaths/min
        const val F_STEP = 0.005
        var MIN_SNR = 25f
    }
}
