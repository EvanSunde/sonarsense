package com.sonarsense.dsp

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.tanh

enum class Gesture { NONE, TOWARD, AWAY, TAP }

/**
 * Condenses the last 0.8 s of tracker output into 43 numbers for the neural network:
 * the shape of the hand's path, how strong the moving echo was, how much the carriers
 * agreed, and whether interference was present.
 */
class GestureFeatures(private val carriers: Int) {
    private val n = WINDOW
    private val delta = FloatArray(n)
    private val energy = FloatArray(n)
    private val cons = FloatArray(n)
    private val active = BooleanArray(n)
    private val interf = BooleanArray(n)
    private var head = 0
    var count = 0L
        private set

    fun push(s: MotionSample, interference: Boolean) {
        delta[head] = s.deltaMm
        energy[head] = s.energy
        cons[head] = s.consistency
        active[head] = s.active
        interf[head] = interference
        head = (head + 1) % n
        count++
    }

    fun ready() = count >= n

    fun extract(out: FloatArray = FloatArray(SIZE)): FloatArray {
        var p = 0
        var cum = 0f
        var path = 0f
        var maxC = 0f; var minC = 0f; var tExt = 0
        val block = n / POINTS
        val e = FloatArray(POINTS)
        val traj = FloatArray(POINTS)
        val actQ = FloatArray(4)
        var consSum = 0f; var consN = 0; var interfN = 0
        for (i in 0 until n) {
            val j = (head + i) % n // oldest first
            cum += delta[j]; path += abs(delta[j])
            if (cum > maxC) { maxC = cum; if (abs(maxC) >= abs(minC)) tExt = i }
            if (cum < minC) { minC = cum; if (abs(minC) > abs(maxC)) tExt = i }
            e[i / block] += energy[j] / block
            if (i % block == block - 1) traj[i / block] = cum
            if (active[j]) { actQ[i * 4 / n] += 4f / n; consSum += cons[j]; consN++ }
            if (interf[j]) interfN++
        }
        for (v in traj) out[p++] = tanh(v / 30f)
        for (v in e) out[p++] = tanh(v / carriers / 5f)
        for (v in actQ) out[p++] = v
        out[p++] = if (consN > 0) consSum / consN else 0f
        out[p++] = interfN.toFloat() / n
        out[p++] = tanh(cum / 30f)
        out[p++] = tanh(path / 60f)
        out[p++] = tanh(maxC / 30f)
        out[p++] = tanh(minC / 30f)
        out[p++] = tExt.toFloat() / n
        return out
    }

    companion object {
        /** 0.8 s of 400 Hz tracker steps. */
        const val WINDOW = 320
        const val POINTS = 16
        const val SIZE = POINTS * 2 + 4 + 7
    }
}

/**
 * Small neural network (43 -> 32 -> 16 -> 4, ReLU, softmax) that decides whether a window
 * holds a deliberate gesture or just noise / body movement / fine scrolling.
 * Supports on-device fine-tuning on the user's own recorded gestures.
 */
class GestureNet(val w1: FloatArray, val b1: FloatArray, val w2: FloatArray, val b2: FloatArray,
                 val w3: FloatArray, val b3: FloatArray) {
    private val h1 = FloatArray(H1)
    private val h2 = FloatArray(H2)
    private val o = FloatArray(OUT)

    fun predict(x: FloatArray): FloatArray {
        forward(x, h1, h2, o)
        return o.copyOf()
    }

    private fun forward(x: FloatArray, a1: FloatArray, a2: FloatArray, out: FloatArray) {
        for (j in 0 until H1) { var s = b1[j]; for (i in 0 until IN) s += x[i] * w1[i * H1 + j]; a1[j] = max(0f, s) }
        for (j in 0 until H2) { var s = b2[j]; for (i in 0 until H1) s += a1[i] * w2[i * H2 + j]; a2[j] = max(0f, s) }
        var mx = -1e9f
        for (j in 0 until OUT) { var s = b3[j]; for (i in 0 until H2) s += a2[i] * w3[i * OUT + j]; out[j] = s; mx = max(mx, s) }
        var z = 0f
        for (j in 0 until OUT) { out[j] = exp(out[j] - mx); z += out[j] }
        for (j in 0 until OUT) out[j] /= z
    }

    /**
     * Personalisation: a few epochs of gradient descent on the user's own examples, with a pull
     * back toward the factory weights so it adapts to this phone and hand without forgetting.
     * Returns accuracy on the examples after training.
     */
    fun fineTune(xs: List<FloatArray>, ys: List<Int>, base: GestureNet, epochs: Int = 30, lr: Float = 0.01f, pull: Float = 3e-3f): Float {
        val a1 = FloatArray(H1); val a2 = FloatArray(H2); val out = FloatArray(OUT)
        val g3 = FloatArray(OUT); val g2 = FloatArray(H2); val g1 = FloatArray(H1)
        val order = xs.indices.toMutableList()
        val rnd = java.util.Random(42)
        repeat(epochs) {
            order.shuffle(rnd)
            for (s in order) {
                val x = xs[s]
                forward(x, a1, a2, out)
                for (j in 0 until OUT) g3[j] = out[j] - if (j == ys[s]) 1f else 0f
                for (i in 0 until H2) { var g = 0f; for (j in 0 until OUT) g += g3[j] * w3[i * OUT + j]; g2[i] = if (a2[i] > 0) g else 0f }
                for (i in 0 until H1) { var g = 0f; for (j in 0 until H2) g += g2[j] * w2[i * H2 + j]; g1[i] = if (a1[i] > 0) g else 0f }
                for (i in 0 until H2) for (j in 0 until OUT) { val q = i * OUT + j; w3[q] -= lr * (g3[j] * a2[i] + pull * (w3[q] - base.w3[q])) }
                for (j in 0 until OUT) b3[j] -= lr * g3[j]
                for (i in 0 until H1) for (j in 0 until H2) { val q = i * H2 + j; w2[q] -= lr * (g2[j] * a1[i] + pull * (w2[q] - base.w2[q])) }
                for (j in 0 until H2) b2[j] -= lr * g2[j]
                for (i in 0 until IN) for (j in 0 until H1) { val q = i * H1 + j; w1[q] -= lr * (g1[j] * x[i] + pull * (w1[q] - base.w1[q])) }
                for (j in 0 until H1) b1[j] -= lr * g1[j]
            }
        }
        var correct = 0
        for (s in xs.indices) { forward(xs[s], a1, a2, out); if (out.indices.maxByOrNull { out[it] } == ys[s]) correct++ }
        return correct.toFloat() / xs.size
    }

    fun copy() = GestureNet(w1.copyOf(), b1.copyOf(), w2.copyOf(), b2.copyOf(), w3.copyOf(), b3.copyOf())

    fun toBytes(): ByteArray {
        val all = w1 + b1 + w2 + b2 + w3 + b3
        val bb = java.nio.ByteBuffer.allocate(all.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        for (v in all) bb.putFloat(v)
        return bb.array()
    }

    companion object {
        const val IN = GestureFeatures.SIZE
        const val H1 = 32
        const val H2 = 16
        const val OUT = 4
        const val PARAMS = IN * H1 + H1 + H1 * H2 + H2 + H2 * OUT + OUT

        fun fromBytes(bytes: ByteArray): GestureNet {
            val fb = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            require(fb.remaining() == PARAMS) { "model has ${fb.remaining()} params, expected $PARAMS" }
            fun take(k: Int) = FloatArray(k).also { fb.get(it) }
            return GestureNet(take(IN * H1), take(H1), take(H1 * H2), take(H2), take(H2 * OUT), take(OUT))
        }

        /** The factory model trained on simulated sonar echoes (see tools/train). */
        fun factory(): GestureNet = fromBytes(java.util.Base64.getDecoder().decode(GestureModelData.WEIGHTS))
    }
}

/**
 * Runs the network every 50 ms and turns confident predictions into gesture events,
 * with a refractory period so one movement fires once.
 */
class GestureDetector(carriers: Int, var net: GestureNet) {
    val features = GestureFeatures(carriers)
    private val x = FloatArray(GestureFeatures.SIZE)
    private var sinceEval = 0
    private var refractory = 0
    var lastProbs = FloatArray(GestureNet.OUT).also { it[0] = 1f }
        private set
    var threshold = 0.85f

    /** Returns a gesture when one is recognised, else null. */
    fun push(s: MotionSample, interference: Boolean): Gesture? {
        features.push(s, interference)
        if (refractory > 0) refractory--
        if (!features.ready() || ++sinceEval < EVAL_EVERY) return null
        sinceEval = 0
        lastProbs = net.predict(features.extract(x))
        if (refractory > 0) return null
        var best = 0
        for (i in 1 until GestureNet.OUT) if (lastProbs[i] > lastProbs[best]) best = i
        if (best != 0 && lastProbs[best] >= threshold) {
            refractory = REFRACTORY
            return Gesture.entries[best]
        }
        return null
    }

    /** Current feature vector, used when recording training examples. */
    fun snapshot(): FloatArray = features.extract(FloatArray(GestureFeatures.SIZE))

    companion object {
        const val EVAL_EVERY = 20      // 50 ms
        const val REFRACTORY = 280     // 0.7 s
    }
}
