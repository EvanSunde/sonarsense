package com.sonarsense.dsp

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max

/** One 2.5 ms step of hand tracking. */
class MotionSample {
    /** Change in hand distance, millimetres (released 80 ms late). Negative = toward the phone. */
    var deltaMm = 0f
    /** Sum over carriers of log(motion power / noise power). About 0 when nothing moves. */
    var energy = 0f
    /** Same, but only from fast changes (<= 10 ms). Body movement shows here; breathing is too slow to. */
    var fastEnergy = 0f
    /** 0..1: how well the carriers agree on the movement. Real motion agrees, noise does not. */
    var consistency = 0f
    /** Carriers that saw a usable moving echo this step. */
    var validCarriers = 0
    var active = false
}

/**
 * Tracks millimetre-scale hand motion from the per-carrier echo phasors.
 *
 * Static echoes (speaker-to-mic leakage, walls, the desk, a hand that is resting) never change,
 * so they vanish from a time difference: d_L(n) = bb(n) - bb(n - L).
 * For a moving reflector, d_L keeps rotating at exactly the echo's phase speed, so the
 * phase step of d_L between consecutive samples gives the movement, with no need to know
 * what the static part is.
 *
 * Several lags L (2.5 ms .. 160 ms) run side by side. Fast movement is read on short lags
 * (no phase wrap); slow, tiny movement is read on long lags, where the echo has changed
 * enough to stand clear of the noise. Each step uses the lag with the strongest signal.
 *
 * Across carriers, the weighted median movement is used, plus a consistency score:
 * a real hand moves every carrier's echo by the same distance, noise does not.
 */
class MotionTracker(private val carriers: IntArray, private val guardCount: Int = 0) {
    private val k = carriers.size
    private val guardPow = FloatArray(guardCount)
    private val guardIdle = FloatArray(guardCount) { 1e-12f }
    /** True while broadband interference is present; motion is ignored then. */
    var interference = false
        private set
    private val mmPerRad = FloatArray(k) { (Sonar.metresPerRadian(carriers[it]) * 1000).toFloat() }

    private val hist = HISTORY
    private val bufRe = Array(k) { FloatArray(hist) }
    private val bufIm = Array(k) { FloatArray(hist) }
    private var head = 0
    private var frames = 0L

    private val nL = LAGS.size
    private val prevDRe = Array(k) { FloatArray(nL) }
    private val prevDIm = Array(k) { FloatArray(nL) }
    private val prevDPow = Array(k) { FloatArray(nL) }
    private val lagPow = Array(k) { FloatArray(nL) }
    /** Noise power of a difference of two baseband samples (= 2 x baseband noise variance). */
    private val noiseD = FloatArray(k) { 1e-12f }

    private val deltas = FloatArray(k)
    private val weights = FloatArray(k)
    val sample = MotionSample()
    /** Motion-to-noise ratio per carrier in dB, for the live view. */
    val snrDb = FloatArray(k)

    /** [re]/[im] hold the carriers first, then the guard frequencies. */
    fun process(re: FloatArray, im: FloatArray): MotionSample {
        frames++
        head = (head + 1) % hist
        for (c in 0 until k) { bufRe[c][head] = re[c]; bufIm[c][head] = im[c] }

        // Pass 1: lagged differences and their smoothed powers for every carrier.
        val warm = frames > LAGS.last() + SMOOTH.last() + 1
        var lag1Ratios = 0f
        for (c in 0 until k) {
            val dr = curRe[c]; val di = curIm[c]; val dp = curPow[c]
            for (li in 0 until nL) {
                val L = LAGS[li]
                val m = SMOOTH[li]
                if (frames <= L + m) { dr[li] = 0f; di[li] = 0f; dp[li] = 0f; continue }
                // Difference of two m-sample averages, L steps apart. Averaging cuts noise by m
                // while barely touching slow movement, which is what long lags are for.
                var aRe = 0f; var aIm = 0f; var bRe = 0f; var bIm = 0f
                for (q in 0 until m) {
                    val ja = (head - q + hist) % hist
                    val jb = (head - L - q + hist) % hist
                    aRe += bufRe[c][ja]; aIm += bufIm[c][ja]; bRe += bufRe[c][jb]; bIm += bufIm[c][jb]
                }
                dr[li] = (aRe - bRe) / m
                di[li] = (aIm - bIm) / m
                // Stored as SNR-equivalent power: noise of this difference is noiseD / m.
                dp[li] = (dr[li] * dr[li] + di[li] * di[li]) * m
                lagPow[c][li] += 0.1f * (dp[li] - lagPow[c][li])
            }
            lag1Fast[c] += 0.3f * (dp[0] - lag1Fast[c])
            ratioTmp[c] = lag1Fast[c] / noiseD[c]
        }
        lag1Ratios = ratioTmp.max() // spill-over comes from the strongest carrier
        debugCarrier = lag1Ratios

        // Guard bands: nothing is transmitted there. White interference raises guards and
        // carriers equally; a moving hand raises the carriers far more than its spill-over
        // into the guards. So: interference = guards up AND not explained by carrier motion.
        // Broadband interference lifts BOTH guards, so the weaker guard is what counts.
        var minGuard = Float.MAX_VALUE
        for (g in 0 until guardCount) {
            val p = re[k + g] * re[k + g] + im[k + g] * im[k + g]
            guardPow[g] += 0.1f * (p - guardPow[g])
            val gRatio = guardPow[g] / guardIdle[g]
            if (gRatio < minGuard) minGuard = gRatio
            if (frames <= 200) guardIdle[g] += (p - guardIdle[g]) / frames
            else if (gRatio < GUARD_FACTOR) guardIdle[g] += 0.002f * (minOf(p, 3f * guardIdle[g]) - guardIdle[g])
        }
        debugGuard = if (guardCount > 0) minGuard else 0f
        val noisy = guardCount > 0 && frames > 200 && minGuard > GUARD_FACTOR && minGuard * GUARD_SPILL > lag1Ratios
        // Hold the flag a little after the burst ends (the lagged differences still contain it).
        holdOff = if (noisy) LAGS.last() + 8 else maxOf(0, holdOff - 1)
        interference = holdOff > 0

        // Pass 2: per-carrier movement estimates.
        var valid = 0
        var energy = 0f
        var fastEnergy = 0f
        for (c in 0 until k) {
            val dr = curRe[c]; val di = curIm[c]; val dp = curPow[c]
            var maxPow = 0f
            for (li in 0 until nL) if (lagPow[c][li] > maxPow) maxPow = lagPow[c][li]
            // Phase step on every lag whose difference vector is clearly above noise.
            var shortest = -1
            for (li in 0 until nL) {
                rotOk[li] = frames > LAGS[li] + SMOOTH[li] + 1 &&
                    dp[li] > ECHO_FACTOR * noiseD[c] && prevDPow[c][li] > ECHO_FACTOR * noiseD[c]
                if (rotOk[li]) {
                    val cr = dr[li] * prevDRe[c][li] + di[li] * prevDIm[c][li]
                    val ci = di[li] * prevDRe[c][li] - dr[li] * prevDIm[c][li]
                    rot[li] = atan2(ci, cr)
                    if (shortest < 0) shortest = li
                }
            }
            // Speed check: the shortest usable lag gives the phase speed. A lag L only works
            // while L x speed stays below about pi (otherwise its difference vector wraps).
            if (shortest >= 0) speed[c] += 0.3f * (abs(rot[shortest]) - speed[c]) else speed[c] *= 0.9f
            val sp = max(speed[c], if (shortest >= 0) abs(rot[shortest]) else 0f)
            var bestL = -1
            for (li in 0 until nL) {
                if (!rotOk[li]) continue
                if (bestL >= 0 && (LAGS[li] + SMOOTH[li]) * sp > MAX_TURN) break
                bestL = li // longer usable lag = less noise
            }
            // Noise floor from the 1-step difference while nothing moves (clipped against bumps).
            if (frames in 2..200) noiseD[c] += (dp[0] - noiseD[c]) / (frames - 1)
            else if (frames > 200 && !interference && maxPow < MOTION_FACTOR * noiseD[c])
                noiseD[c] += 0.003f * (minOf(dp[0], 4f * noiseD[c]) - noiseD[c])
            val ratio = maxPow / noiseD[c]
            snrDb[c] = 10f * log10(max(ratio, 1e-3f))
            energy += ln(max(ratio, 1f))
            var fastPow = 0f
            for (li in 0 until FAST_LAGS) fastPow = max(fastPow, lagPow[c][li])
            fastEnergy += ln(max(fastPow / noiseD[c], 1f))
            val moving = warm && !interference && ratio > MOTION_FACTOR

            if (moving && bestL >= 0) {
                deltas[valid] = -rot[bestL] * mmPerRad[c]
                weights[valid] = minOf(dp[bestL], prevDPow[c][bestL]) / noiseD[c]
                valid++
            }
            for (li in 0 until nL) {
                prevDRe[c][li] = dr[li]; prevDIm[c][li] = di[li]; prevDPow[c][li] = dp[li]
            }
        }

        sample.energy = energy
        sample.fastEnergy = fastEnergy
        sample.validCarriers = valid
        if (valid == 0) {
            sample.consistency = 0f; sample.active = false
            return delayed(0f)
        }
        val median = weightedMedian(valid)
        var spread = 0f; var wSum = 0f
        for (i in 0 until valid) { spread += weights[i] * abs(deltas[i] - median); wSum += weights[i] }
        spread /= wSum
        sample.consistency = if (valid == 1) 0.4f else (1f - spread / (abs(median) + 0.02f)).coerceIn(0f, 1f)
        // Normally at least half the carriers must agree. A single carrier is trusted only when
        // its echo is very strong (a weak phone speaker can leave just one usable tone).
        sample.active = (valid * 2 >= k && sample.consistency > MIN_CONSISTENCY) ||
            (valid == 1 && weights[0] > SOLO_SNR)
        return delayed(if (sample.active) median else 0f)
    }

    /**
     * Movement is released DELAY steps (80 ms) late. Interference is only recognised a few
     * steps after a burst starts, so anything measured in that window is thrown away
     * retroactively instead of being turned into a phantom scroll.
     */
    private val pending = FloatArray(DELAY)
    private var pendHead = 0
    private fun delayed(d: Float): MotionSample {
        if (interference) pending.fill(0f)
        val out = pending[pendHead]
        pending[pendHead] = if (interference) 0f else d
        pendHead = (pendHead + 1) % DELAY
        sample.deltaMm = out
        return sample
    }

    private var holdOff = 0
    /** Diagnostics: strongest guard-band rise and strongest carrier lag-1 rise this step. */
    var debugGuard = 0f
        private set
    var debugCarrier = 0f
        private set
    private val curRe = Array(k) { FloatArray(nL) }
    private val curIm = Array(k) { FloatArray(nL) }
    private val curPow = Array(k) { FloatArray(nL) }
    private val lag1Fast = FloatArray(k)
    private val speed = FloatArray(k)
    private val rot = FloatArray(nL)
    private val rotOk = BooleanArray(nL)
    private val ratioTmp = FloatArray(k)

    private fun median(a: FloatArray, n: Int): Float {
        val s = a.copyOfRange(0, n); s.sort(); return s[n / 2]
    }

    private fun weightedMedian(n: Int): Float {
        val sorted = (0 until n).sortedBy { deltas[it] }
        var total = 0f
        for (i in sorted) total += weights[i]
        var acc = 0f
        for (i in sorted) { acc += weights[i]; if (acc >= total / 2) return deltas[i] }
        return deltas[sorted.last()]
    }

    companion object {
        /** Lags in baseband steps (2.5 ms each): 2.5 ms up to 160 ms. */
        val LAGS = intArrayOf(1, 2, 4, 8, 16, 32, 64)
        /** Averaging length used with each lag. */
        val SMOOTH = intArrayOf(1, 1, 1, 2, 4, 8, 16)
        const val HISTORY = 96
        /** Output delay in steps (80 ms), used to cancel movement measured just before a burst is recognised. */
        const val DELAY = 32
        /** Lags 1, 2, 4 (up to 10 ms) count as "fast" for body-movement detection. */
        const val FAST_LAGS = 3
        /** Motion power must beat the noise floor by this factor to count as movement. */
        var MOTION_FACTOR = 4f
        /** A difference vector must beat the noise floor by this factor for its phase to be trusted. */
        var ECHO_FACTOR = 6f
        /** Below this carrier agreement, a step is treated as noise. */
        var MIN_CONSISTENCY = 0.3f
        /** Guard-band power above this multiple of its quiet level = interference. */
        var GUARD_FACTOR = 3f
        /** How much louder a hand makes the carriers than the guards (ratio of noise-normalised powers). */
        var GUARD_SPILL = 4f
        /** Noise-normalised power needed to trust a lone carrier. */
        var SOLO_SNR = 40f
        /** Largest phase turn (radians) allowed across a lag before it is considered unsafe. */
        var MAX_TURN = 2.0f
    }
}
