package com.sonarsense

import android.content.Context
import com.sonarsense.dsp.GestureNet
import com.sonarsense.dsp.Sonar
import java.io.File

/** Small settings store plus the personal gesture model file. */
class Prefs(private val context: Context) {
    private val sp = context.getSharedPreferences("sonar", Context.MODE_PRIVATE)

    var carriers: IntArray
        get() = sp.getString("carriers", null)?.split(",")?.mapNotNull { it.toIntOrNull() }?.toIntArray()
            ?.takeIf { it.isNotEmpty() } ?: Sonar.DEFAULT_CARRIERS
        set(v) = sp.edit().putString("carriers", v.joinToString(",")).apply()

    var calibrationNote: String
        get() = sp.getString("calNote", "Not calibrated yet, using default frequencies.")!!
        set(v) = sp.edit().putString("calNote", v).apply()

    /** Continuous small-movement scrolling in addition to flicks. */
    var fineScroll: Boolean
        get() = sp.getBoolean("fine", true)
        set(v) = sp.edit().putBoolean("fine", v).apply()

    /** Screen pixels scrolled per millimetre of hand movement. */
    var scrollGain: Float
        get() = sp.getFloat("gain", 45f)
        set(v) = sp.edit().putFloat("gain", v).apply()

    /** Seconds without detected movement before Presence mode pauses media. */
    var presenceTimeout: Int
        get() = sp.getInt("presence", 30)
        set(v) = sp.edit().putInt("presence", v).apply()

    var alarmEnabled: Boolean
        get() = sp.getBoolean("alarmOn", false)
        set(v) = sp.edit().putBoolean("alarmOn", v).apply()

    /** Latest wake time, minutes after midnight. */
    var alarmMinute: Int
        get() = sp.getInt("alarmMin", 7 * 60)
        set(v) = sp.edit().putInt("alarmMin", v).apply()

    /** Smart window before the latest wake time, minutes. */
    var alarmWindow: Int
        get() = sp.getInt("alarmWin", 30)
        set(v) = sp.edit().putInt("alarmWin", v).apply()

    private val personalFile get() = File(context.filesDir, "gesture_personal.bin")

    fun loadGestureNet(): GestureNet =
        runCatching { GestureNet.fromBytes(personalFile.readBytes()) }.getOrNull() ?: GestureNet.factory()

    fun hasPersonalModel() = personalFile.exists()
    fun savePersonal(net: GestureNet) = personalFile.writeBytes(net.toBytes())
    fun resetPersonal() { personalFile.delete() }
}
