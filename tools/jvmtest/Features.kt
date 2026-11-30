import com.sonarsense.dsp.GestureFeatures
import com.sonarsense.dsp.IqDemodulator
import com.sonarsense.dsp.MotionTracker
import com.sonarsense.dsp.Sonar
import java.io.DataInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Batch feature extraction for training: runs the app's tracker + feature code on each clip
 * and writes the feature vector at the requested moment.
 * Input (little-endian): int nClips, int nSamples, then per clip:
 *   int k, int[k] carriers, int nTargets, int[nTargets] targetFrames, float[nSamples] audio
 * Output CSV: clip index, target index, features...
 */
fun extractBatch(inPath: String, outPath: String) {
    val bytes = File(inPath).readBytes()
    val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    val nClips = bb.int
    val nSamples = bb.int
    val sb = StringBuilder()
    val audio = FloatArray(nSamples)
    repeat(nClips) { clip ->
        val k = bb.int
        val carriers = IntArray(k) { bb.int }
        val nT = bb.int
        val targets = IntArray(nT) { bb.int }
        for (i in 0 until nSamples) audio[i] = bb.float
        val guards = Sonar.pickGuards(carriers)
        val tracker = MotionTracker(carriers, guards.size)
        val feats = GestureFeatures(k)
        var frame = 0
        val demod = IqDemodulator(carriers + guards) { re, im ->
            val s = tracker.process(re, im)
            feats.push(s, tracker.interference)
            frame++
            for ((ti, t) in targets.withIndex()) if (t == frame) {
                sb.append(clip).append(',').append(ti)
                for (v in feats.extract()) sb.append(',').append(v)
                sb.append('\n')
            }
        }
        demod.process(audio)
    }
    File(outPath).writeText(sb.toString())
}
