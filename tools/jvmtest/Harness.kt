import com.sonarsense.dsp.IqDemodulator
import com.sonarsense.dsp.MotionTracker
import com.sonarsense.dsp.SleepRecorder
import com.sonarsense.dsp.Sonar
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Runs the app's real DSP code on simulated audio.
 *   motion <carriers,comma> <in.f32> <out.csv>
 *   sleep  <carriers,comma> <in.f32> <out.csv>
 */
fun readF32(path: String): FloatArray {
    val bytes = File(path).readBytes()
    val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
    return FloatArray(fb.remaining()).also { fb.get(it) }
}

fun main(args: Array<String>) {
    if (args[0] == "features") { extractBatch(args[1], args[2]); return }
    if (args[0] == "finetune") {
        // Simulates a user recording 10 examples per gesture on a phone the factory model handles badly:
        // all features are distorted (scaled/shifted) to mimic a different speaker and mic.
        val rows = File(args[1]).readLines().map { l -> l.split(",").map { it.toFloat() } }
        val rnd = java.util.Random(3)
        val scale = FloatArray(43) { 0.35f + 1.3f * rnd.nextFloat() }; val shift = FloatArray(43) { 0.25f * (rnd.nextFloat() - 0.5f) }
        fun distort(r: List<Float>) = FloatArray(43) { r[it + 1] * scale[it] + shift[it] }
        val ys = rows.map { it[0].toInt() }
        val xs = rows.map { distort(it) }
        val base = com.sonarsense.dsp.GestureNet.factory()
        fun acc(n: com.sonarsense.dsp.GestureNet, from: Int, to: Int) = (from until to).count { i ->
            val p = n.predict(xs[i]); p.indices.maxByOrNull { p[it] } == ys[i] }.toFloat() / (to - from)
        val train = (0 until 400).groupBy { ys[it] }.flatMap { it.value.take(10) }
        val tuned = base.copy()
        val ep = (System.getenv("EP") ?: "60").toInt(); val lr = (System.getenv("LR") ?: "0.02").toFloat(); val pull = (System.getenv("PULL") ?: "0.001").toFloat()
        val fit = tuned.fineTune(train.map { xs[it] }, train.map { ys[it] }, base, ep, lr, pull)
        println("distorted phone: factory ${"%.1f".format(acc(base, 400, 2000) * 100)}% -> after 40 examples ${"%.1f".format(acc(tuned, 400, 2000) * 100)}% (fit ${"%.0f".format(fit * 100)}%)")
        return
    }
    if (args[0] == "stager") {
        val eps = File(args[1]).readLines().mapIndexed { i, l -> val v = l.split(",").map { it.toFloat() }
            com.sonarsense.dsp.SleepEpoch(i, v[0], v[1], v[2], 1f, v[3].toInt()) }
        val st = com.sonarsense.dsp.SleepStager.stage(eps)
        File(args[2]).writeText(st.joinToString("\n") { it.name })
        println(com.sonarsense.dsp.SleepStager.summarize(eps, st))
        return
    }
    if (args[0] == "predict") {
        val net = com.sonarsense.dsp.GestureNet.factory()
        val out = File(args[1]).readLines().joinToString("\n") { line ->
            net.predict(line.split(",").map { it.toFloat() }.toFloatArray()).joinToString(",")
        }
        File(args[2]).writeText(out); return
    }
    val carriers = args[1].split(",").map { it.toInt() }.toIntArray()
    val x = readF32(args[2])
    System.getenv("ECHO")?.let { MotionTracker.ECHO_FACTOR = it.toFloat() }
    System.getenv("MOTION")?.let { MotionTracker.MOTION_FACTOR = it.toFloat() }
    System.getenv("CONS")?.let { MotionTracker.MIN_CONSISTENCY = it.toFloat() }
    val guards = Sonar.pickGuards(carriers)
    val tracker = MotionTracker(carriers, guards.size)
    when (args[0]) {
        "motion" -> {
            val sb = StringBuilder("delta_mm,energy,consistency,valid,active,interf,g,cr\n")
            val demod = IqDemodulator(carriers + guards) { re, im ->
                val s = tracker.process(re, im)
                sb.append("${s.deltaMm},${s.energy},${s.consistency},${s.validCarriers},${if (s.active) 1 else 0},")
                sb.append("${if (tracker.interference) 1 else 0},${tracker.debugGuard},${tracker.debugCarrier}\n")
            }
            demod.process(x)
            File(args[3]).writeText(sb.toString())
        }
        "sleep" -> {
            val rec = SleepRecorder(carriers.size)
            val sb = StringBuilder("epoch,movement,rate,snr,amp,pauses\n")
            val demod = IqDemodulator(carriers + guards) { re, im ->
                val m = tracker.process(re, im)
                rec.push(re, im, m)?.let { e ->
                    sb.append("${e.index},${e.movement},${e.breathRate},${e.breathSnr},${e.breathAmp},${e.pauses}\n")
                }
            }
            demod.process(x)
            File(args[3]).writeText(sb.toString())
        }
    }
}
