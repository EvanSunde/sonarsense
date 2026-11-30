package com.sonarsense.dsp

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Shared constants for the sonar.
 *
 * Every carrier sits on a 400 Hz grid at 48 kHz. That makes every tone repeat exactly
 * every 120 samples, so:
 *  - the speaker signal is one precomputed 120-sample table (phase-continuous forever)
 *  - averaging the mixed-down mic signal over exactly 120 samples cancels every other
 *    carrier, the 2f mixing image and DC perfectly. That is the first stage of denoising.
 */
object Sonar {
    const val SAMPLE_RATE = 48_000
    const val PERIOD = 120                       // samples per 400 Hz grid period
    const val BASEBAND_RATE = SAMPLE_RATE / PERIOD // 400 Hz complex baseband per carrier
    const val SPEED_OF_SOUND = 343.0             // m/s at ~20 °C

    /** Candidate carriers, all >= 18 kHz so they are inaudible to most adults. */
    val CANDIDATES: IntArray = IntArray(9) { 18_000 + it * 400 } // 18.0 .. 21.2 kHz

    /** Sensible default if calibration has not been run yet. */
    val DEFAULT_CARRIERS = intArrayOf(18_400, 19_200, 20_000, 20_800)

    /**
     * Two silent "guard" frequencies on the grid that are not transmitted. They only ever
     * contain noise, so a jump in their power flags broadband interference
     * (keys, rustling, other ultrasonic devices). Picked as far from the carriers as possible.
     */
    fun pickGuards(carriers: IntArray): IntArray {
        val pool = (CANDIDATES.toList() + 17_600 + 21_600).filter { it !in carriers }
        fun gap(f: Int) = carriers.minOf { kotlin.math.abs(it - f) }
        return pool.sortedWith(compareByDescending<Int> { minOf(gap(it), 800) }.thenBy { kotlin.math.abs(it - 19_600) })
            .take(2).toIntArray()
    }

    /** Metres of hand movement per radian of echo phase change at frequency f. */
    fun metresPerRadian(freq: Int): Double = SPEED_OF_SOUND / (4.0 * PI * freq)
}

/** Builds the 120-sample speaker table: the sum of all carriers with a click-free fade-in. */
class ToneGenerator(carriers: IntArray, totalAmplitude: Float = 0.6f) {
    private val table = FloatArray(Sonar.PERIOD)
    private var index = 0
    private var rampSamples = 0
    private val rampLength = Sonar.SAMPLE_RATE / 3

    init {
        val perTone = totalAmplitude / carriers.size
        for (n in 0 until Sonar.PERIOD) {
            var s = 0.0
            // Spread the starting phases so the tones do not all peak together (lower crest factor).
            carriers.forEachIndexed { i, f ->
                s += perTone * cos(2 * PI * f * n / Sonar.SAMPLE_RATE + i * 2.39996)
            }
            table[n] = s.toFloat()
        }
    }

    /** Fills [out] with the next samples as 16-bit PCM. */
    fun fill(out: ShortArray, count: Int = out.size) {
        for (i in 0 until count) {
            val ramp = if (rampSamples < rampLength) (rampSamples++).toFloat() / rampLength else 1f
            out[i] = (table[index] * ramp * 32767f).toInt().toShort()
            index = if (index == Sonar.PERIOD - 1) 0 else index + 1
        }
    }
}

/**
 * Mixes the mic signal down to complex baseband for each carrier and averages over one
 * grid period: 48 kHz real audio in, 400 Hz complex echo phasor per carrier out.
 */
class IqDemodulator(val carriers: IntArray, private val sink: (re: FloatArray, im: FloatArray) -> Unit) {
    private val k = carriers.size
    private val cosT = Array(k) { c -> FloatArray(Sonar.PERIOD) { n -> cos(2 * PI * carriers[c] * n / Sonar.SAMPLE_RATE).toFloat() } }
    private val sinT = Array(k) { c -> FloatArray(Sonar.PERIOD) { n -> sin(2 * PI * carriers[c] * n / Sonar.SAMPLE_RATE).toFloat() } }
    private val accRe = FloatArray(k)
    private val accIm = FloatArray(k)
    private val outRe = FloatArray(k)
    private val outIm = FloatArray(k)
    private var idx = 0

    fun process(pcm: ShortArray, count: Int) {
        for (i in 0 until count) process(pcm[i] / 32768f)
    }

    fun process(samples: FloatArray, count: Int = samples.size) {
        for (i in 0 until count) process(samples[i])
    }

    private fun process(x: Float) {
        for (c in 0 until k) {
            accRe[c] += x * cosT[c][idx]
            accIm[c] -= x * sinT[c][idx]
        }
        idx++
        if (idx == Sonar.PERIOD) {
            idx = 0
            val norm = 2f / Sonar.PERIOD // so a tone of amplitude A gives |baseband| = A
            for (c in 0 until k) {
                outRe[c] = accRe[c] * norm; outIm[c] = accIm[c] * norm
                accRe[c] = 0f; accIm[c] = 0f
            }
            sink(outRe, outIm)
        }
    }
}
