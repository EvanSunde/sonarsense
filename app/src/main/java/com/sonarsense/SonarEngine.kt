package com.sonarsense

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import com.sonarsense.dsp.IqDemodulator
import com.sonarsense.dsp.Sonar
import com.sonarsense.dsp.ToneGenerator
import kotlin.math.log10

/**
 * Plays the inaudible carriers through the loudspeaker and streams the microphone through
 * the I/Q demodulator. [onFrame] is called on the audio thread 400 times a second with one
 * echo phasor per frequency (carriers first, then the silent guard frequencies).
 */
class SonarEngine(
    private val context: Context,
    val carriers: IntArray,
    val guards: IntArray = Sonar.pickGuards(carriers),
    private val onFrame: (re: FloatArray, im: FloatArray) -> Unit,
) {
    @Volatile private var running = false
    private var playThread: Thread? = null
    private var recThread: Thread? = null
    var onError: ((String) -> Unit)? = null
    /** Mic source actually used (UNPROCESSED keeps ultrasound; voice processing would filter it). */
    var sourceName = ""
        private set

    val isRunning get() = running

    @SuppressLint("MissingPermission") // callers check RECORD_AUDIO first
    fun start() {
        if (running) return
        running = true
        val gen = ToneGenerator(carriers)
        playThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val min = AudioTrack.getMinBufferSize(Sonar.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setSampleRate(Sonar.SAMPLE_RATE)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(min, 9600 * 2))
                .build()
            val buf = ShortArray(Sonar.PERIOD * 20) // 50 ms
            try {
                track.play()
                while (running) {
                    gen.fill(buf)
                    track.write(buf, 0, buf.size)
                }
            } catch (e: Exception) {
                fail("Speaker error: ${e.message}")
            } finally {
                runCatching { track.stop() }
                track.release()
            }
        }, "sonar-play").also { it.start() }

        recThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val unprocessed = am.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"
            val source = if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.VOICE_RECOGNITION
            sourceName = if (unprocessed) "unprocessed" else "voice-recognition"
            val min = AudioRecord.getMinBufferSize(Sonar.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val rec = try {
                AudioRecord(source, Sonar.SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min * 4, Sonar.SAMPLE_RATE * 2)) // 1 s of slack for the occasional heavy analysis step
            } catch (e: Exception) { fail("Microphone error: ${e.message}"); return@Thread }
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release(); fail("Could not open the microphone at 48 kHz."); return@Thread
            }
            val demod = IqDemodulator(carriers + guards, onFrame)
            val buf = ShortArray(Sonar.PERIOD * 8) // 20 ms
            try {
                rec.startRecording()
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) demod.process(buf, n)
                    else if (n < 0) { fail("Microphone read error $n"); break }
                }
            } finally {
                runCatching { rec.stop() }
                rec.release()
            }
        }, "sonar-rec").also { it.start() }
    }

    fun stop() {
        running = false
        playThread?.join(500); recThread?.join(500)
        playThread = null; recThread = null
    }

    private fun fail(msg: String) {
        Log.e("SonarEngine", msg)
        running = false
        onError?.invoke(msg)
    }

    companion object {
        /** Media volume share (0..1). The tones follow the media volume, so very low volume weakens the sonar. */
        fun mediaVolume(context: Context): Float {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            return am.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        }
    }
}

/** Result of measuring how well each candidate frequency gets from speaker to mic. */
data class Calibration(val candidates: IntArray, val snrDb: FloatArray, val chosen: IntArray, val source: String)

/**
 * Plays every candidate frequency at once for a couple of seconds and measures, for each,
 * how strong it arrives at the mic compared to the noise. Phones differ a lot above 18 kHz,
 * so the four cleanest frequencies are kept.
 */
object Calibrator {
    fun run(context: Context, seconds: Float = 2.5f, done: (Calibration?, String?) -> Unit) {
        val cands = Sonar.CANDIDATES
        val k = cands.size
        val sumRe = DoubleArray(k); val sumIm = DoubleArray(k); val noise = DoubleArray(k)
        val prevRe = FloatArray(k); val prevIm = FloatArray(k)
        var frames = 0
        val skip = Sonar.BASEBAND_RATE / 2 // ignore the fade-in
        val total = (seconds * Sonar.BASEBAND_RATE).toInt()
        var error: String? = null
        val lock = Object()
        val engine = SonarEngine(context, cands, IntArray(0)) { re, im ->
            frames++
            if (frames > skip) for (c in 0 until k) {
                sumRe[c] += re[c]; sumIm[c] += im[c]
                val dr = re[c] - prevRe[c]; val di = im[c] - prevIm[c]
                noise[c] += (dr * dr + di * di) / 2.0
            }
            for (c in 0 until k) { prevRe[c] = re[c]; prevIm[c] = im[c] }
            if (frames >= total) synchronized(lock) { lock.notifyAll() }
        }
        engine.onError = { error = it; synchronized(lock) { lock.notifyAll() } }
        Thread {
            engine.start()
            synchronized(lock) { lock.wait(((seconds + 3) * 1000).toLong()) }
            val source = engine.sourceName
            engine.stop()
            if (error != null || frames < total) { done(null, error ?: "No audio from the microphone."); return@Thread }
            val m = (frames - skip).toDouble()
            val snr = FloatArray(k) { c ->
                val a2 = (sumRe[c] / m) * (sumRe[c] / m) + (sumIm[c] / m) * (sumIm[c] / m)
                (10 * log10(a2 / (noise[c] / m + 1e-20))).toFloat()
            }
            val chosen = cands.indices.sortedByDescending { snr[it] }.take(4).map { cands[it] }.sorted().toIntArray()
            done(Calibration(cands, snr, chosen, source), null)
        }.start()
    }

    /** Rough quality label for the weakest chosen frequency. */
    fun quality(cal: Calibration): String {
        val worst = cal.chosen.minOf { f -> cal.snrDb[cal.candidates.indexOf(f)] }
        return when {
            worst >= 40 -> "excellent"
            worst >= 30 -> "good"
            worst >= 20 -> "usable"
            else -> "weak: raise media volume, take off the case, unplug headphones"
        }
    }
}
