package com.openrs.dash.kenn

import android.content.Context
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.openrs.dash.data.BoostRule
import com.openrs.dash.data.VehicleState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.util.Locale
import kotlin.math.abs

/**
 * KENN: the car's voice. Watches the live readings, asks [KennBrain] what is worth saying, and speaks it with the
 * phone's own text-to-speech (offline). [speaking] and [line] drive the on-screen voice light.
 *
 * Phase 1 is phone TTS with written lines; a conversational AI voice can replace [say] later without touching the rules.
 */
object Kenn {
    private val _speaking = MutableStateFlow(false)
    val speaking: StateFlow<Boolean> = _speaking.asStateFlow()
    private val _line = MutableStateFlow<KennLine?>(null)
    /** The last line KENN said (the voice light shows it while [speaking]). */
    val line: StateFlow<KennLine?> = _line.asStateFlow()
    private val _history = MutableStateFlow<List<KennEntry>>(emptyList())
    /** What KENN has said since the app started, newest first (at most [HISTORY]). */
    val history: StateFlow<List<KennEntry>> = _history.asStateFlow()

    private var tts: TextToSpeech? = null
    private var ready = false
    private val held = ArrayDeque<KennLine>()
    private var started = false
    private lateinit var app: Context

    /** Starts watching [readings]. Called once from the Application. */
    fun start(context: Context, readings: StateFlow<VehicleState>) {
        if (started) return
        started = true
        app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val brain = KennBrain(allTimeBestPsi = prefs.getFloat(KEY_BEST, 0f).toDouble())
        tts = TextToSpeech(app) { status ->
            ready = status == TextToSpeech.SUCCESS
            if (ready) {
                tts?.language = Locale.US
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) { _speaking.value = true }
                    override fun onDone(id: String?) { _speaking.value = false }
                    @Deprecated("Deprecated in Java") override fun onError(id: String?) { _speaking.value = false }
                    override fun onError(id: String?, code: Int) { _speaking.value = false }
                })
            }
        }
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
            @OptIn(kotlinx.coroutines.FlowPreview::class)
            readings.sample(250).collect { vs ->
                try { listen(vs, brain, prefs) } catch (e: Exception) {
                    android.util.Log.w("KENN", "skipped an update", e)   // KENN never takes the app down
                }
            }
        }
    }

    private fun listen(vs: VehicleState, brain: KennBrain, prefs: android.content.SharedPreferences) {
        if (!enabled(app)) { held.clear(); return }
        val input = toInput(vs, System.currentTimeMillis())
        val pushing = abs(vs.lateralG) > 0.5 || (input.boostPsi ?: 0.0) > 10.0
        for (l in brain.step(input)) if (l.urgent || !pushing) say(l) else held.addLast(l)
        if (!pushing) while (held.isNotEmpty()) say(held.removeFirst())
        // Demo data never persists (demo-mode rule): a simulated pull is not a personal best
        if (!com.openrs.dash.demo.DemoMode.isActive && brain.allTimeBestPsi > prefs.getFloat(KEY_BEST, 0f) + 0.01) {
            prefs.edit().putFloat(KEY_BEST, brain.allTimeBestPsi.toFloat()).apply()
        }
    }

    /** Speaks [l] now (queued behind anything already speaking). */
    fun say(l: KennLine) {
        _line.value = l
        _history.value = (listOf(KennEntry(System.currentTimeMillis(), l)) + _history.value).take(HISTORY)
        val t = tts ?: return
        if (!ready) return
        t.speak(l.text, TextToSpeech.QUEUE_ADD, null, "kenn-${System.nanoTime()}")
    }

    /** A test line from Settings. */
    fun sayHello() = say(KennLine(KennTag.START, "KENN here. Engine's not running, but I'm ready when you are."))

    fun enabled(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, true)
    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ENABLED, on).apply()
        if (!on) tts?.stop()
    }

    internal fun toInput(vs: VehicleState, nowMs: Long): KennInput {
        val today = LocalDate.now()
        fun t(c: Double) = c.takeIf { it > -90.0 }
        val tires = listOf(vs.tirePressLF, vs.tirePressRF, vs.tirePressLR, vs.tirePressRR)
        val running = (vs.engineState360 >= 0 && (vs.engineState360 and 0x80) != 0) || vs.rpm > 400
        return KennInput(
            nowMs = nowMs, month = today.monthValue, day = today.dayOfMonth,
            connected = vs.isConnected, engineRunning = running,
            oilC = t(vs.oilTempC), ptuC = t(vs.ptuTempC), coolantC = t(vs.coolantTempC), ambientC = t(vs.ambientTempC),
            boostPsi = BoostRule.read(vs, nowMs).psi,
            tiresPsi = if (tires.all { it > 0 }) tires else emptyList(),
            driveMode = vs.driveMode, speedKph = vs.speedKph, steeringDeg = vs.steeringAngle, yawDegS = vs.yawRate,
            odometerKm = vs.odometerKm,
        )
    }

    private const val HISTORY = 40
    private const val PREFS = "kenn"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_BEST = "best_boost_psi"
}

/** One spoken line and when it was said (wall clock). */
data class KennEntry(val atMs: Long, val line: KennLine)
