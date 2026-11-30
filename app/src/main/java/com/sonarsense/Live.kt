package com.sonarsense

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.sonarsense.dsp.SleepEpoch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Snapshot of the sonar for the live screen, published ~20 times a second. */
class LiveState(
    val mode: String,
    val status: String,
    /** Recent hand-position trace in mm (oldest first). */
    val trace: FloatArray,
    val probs: FloatArray,
    val snrDb: FloatArray,
    val interference: Boolean,
    val lastGesture: String?,
)

/** Tiny main-thread event bus between the service and the screens. */
object LiveBus {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = mutableSetOf<(LiveState) -> Unit>()
    @Volatile var latest: LiveState? = null
        private set

    fun post(s: LiveState) {
        latest = s
        main.post { listeners.toList().forEach { it(s) } }
    }

    fun clear() { latest = null }
    fun listen(l: (LiveState) -> Unit) { listeners += l }
    fun unlisten(l: (LiveState) -> Unit) { listeners -= l }
}

/** One file per night: a header line, then one JSON line per 30 s epoch (crash-safe appends). */
object SleepStore {
    private fun dir(ctx: Context) = File(ctx.filesDir, "sleep").also { it.mkdirs() }

    fun begin(ctx: Context, startMillis: Long): File {
        val f = File(dir(ctx), "$startMillis.jsonl")
        f.writeText(JSONObject().put("start", startMillis).toString() + "\n")
        return f
    }

    fun append(f: File, e: SleepEpoch) {
        val o = JSONObject().put("i", e.index).put("m", e.movement.toDouble())
            .put("r", if (e.breathRate.isNaN()) JSONObject.NULL else e.breathRate.toDouble())
            .put("s", e.breathSnr.toDouble()).put("a", e.breathAmp.toDouble()).put("p", e.pauses)
        f.appendText(o.toString() + "\n")
    }

    /** Nights, newest first. */
    fun list(ctx: Context): List<File> =
        dir(ctx).listFiles { f -> f.name.endsWith(".jsonl") }?.sortedByDescending { it.name } ?: emptyList()

    fun load(f: File): Pair<Long, List<SleepEpoch>> {
        val lines = f.readLines().filter { it.isNotBlank() }
        val start = JSONObject(lines.first()).getLong("start")
        val eps = lines.drop(1).mapNotNull { l ->
            runCatching {
                val o = JSONObject(l)
                SleepEpoch(o.getInt("i"), o.getDouble("m").toFloat(),
                    if (o.isNull("r")) Float.NaN else o.getDouble("r").toFloat(),
                    o.getDouble("s").toFloat(), o.getDouble("a").toFloat(), o.getInt("p"))
            }.getOrNull()
        }
        return start to eps
    }

    fun exportJson(f: File): String {
        val (start, eps) = load(f)
        val arr = JSONArray()
        eps.forEach { arr.put(JSONObject().put("minute", it.index / 2.0).put("movement", it.movement.toDouble())
            .put("breathRate", if (it.breathRate.isNaN()) JSONObject.NULL else it.breathRate.toDouble())) }
        return JSONObject().put("start", start).put("epochs", arr).toString(2)
    }
}
