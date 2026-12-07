package com.openrs.dash.kenn

import com.openrs.dash.data.DriveMode
import kotlin.math.abs

/**
 * KENN's rules: what is worth saying, and when. Pure (no Android, no clock of its own), so it is unit-tested.
 *
 * Feed [step] one [KennInput] per telemetry update; it returns the lines to speak now. Warnings are [KennLine.urgent]
 * and go out at once; everything else waits for a calm moment (the caller holds it while [KennInput.pushing]).
 *
 * Personality: an original voice that loves driving, loud and sideways. It never claims to be a real person and quotes
 * no one. Warnings stay plain and clear; the fun is kept for the good news.
 */
class KennBrain(
    /** Best boost (psi) ever announced, from storage; [allTimeBestPsi] is the value to save back. */
    allTimeBestPsi: Double = 0.0,
    /** Picks a variation: index in 0 until n. Random in the app, fixed in tests. */
    private val pick: (Int) -> Int = { n -> (Math.random() * n).toInt().coerceIn(0, n - 1) },
) {
    var allTimeBestPsi = allTimeBestPsi; private set

    // Per drive (reset when the engine stops or the link drops)
    private var running = false
    private var oilWasCold = false
    private var oilReadySaid = false
    private var snowSaid = false
    private var tiresSaid = false
    private var fortyThreeSaid = false
    private var startOdoKm = -1L
    private var drivePeakPsi = 0.0
    private var announcedPeakPsi = 0.0
    private var lastMode = DriveMode.UNKNOWN
    // Rate limits / hysteresis
    private var ptuArmed = true
    private var oilHotArmed = true
    private var coolantHotArmed = true
    private var lastPtuWarnMs = -1L
    private var donutSinceMs = -1L
    private var lastDonutMs = -1L

    fun step(i: KennInput): List<KennLine> {
        val out = ArrayList<KennLine>()
        val nowRunning = i.connected && i.engineRunning
        if (!nowRunning) { if (running) endDrive(); return out }
        if (!running) { running = true; out += startLines(i) }

        // Ambient below freezing: once per drive
        if (!snowSaid && i.ambientC != null && i.ambientC < 0.0) {
            snowSaid = true
            out += KennLine(KennTag.START, pickOf("Snow day. Find an empty lot.", "Below freezing out there. Find an empty lot and have some fun."))
        }

        // Oil warm-up
        if (i.oilC != null) {
            if (i.oilC < OIL_READY_C - 5) oilWasCold = true
            if (oilWasCold && !oilReadySaid && i.oilC >= OIL_READY_C) {
                oilReadySaid = true
                out += KennLine(KennTag.READY, pickOf("Oil's warm. Go make some noise.", "Oil's up to temp. Have fun.", "Warm and ready. Let's go."))
            }
            if (i.oilC >= OIL_HOT_C && oilHotArmed) {
                oilHotArmed = false
                out += KennLine(KennTag.WARN, "Oil is at ${f(i.oilC)}. Back off and let it cool.", urgent = true)
            } else if (i.oilC < OIL_HOT_C - 8) oilHotArmed = true
        }

        // PTU heat: warn, then not again for 5 min or until it has cooled
        if (i.ptuC != null) {
            if (i.ptuC >= PTU_HOT_C && ptuArmed && (lastPtuWarnMs < 0 || i.nowMs - lastPtuWarnMs > 300_000)) {
                ptuArmed = false; lastPtuWarnMs = i.nowMs
                out += KennLine(KennTag.WARN, "PTU is at ${f(i.ptuC)}. Ease off for a lap and let it breathe.", urgent = true)
            } else if (i.ptuC < PTU_HOT_C - 10) ptuArmed = true
        }

        if (i.coolantC != null) {
            if (i.coolantC >= COOLANT_HOT_C && coolantHotArmed) {
                coolantHotArmed = false
                out += KennLine(KennTag.WARN, "Coolant is at ${f(i.coolantC)}. Take it easy.", urgent = true)
            } else if (i.coolantC < COOLANT_HOT_C - 5) coolantHotArmed = true
        }

        // One tire well below the others: once per drive
        if (!tiresSaid && i.tiresPsi.size == 4 && i.tiresPsi.all { it > 5 }) {
            val names = listOf("Front left", "Front right", "Rear left", "Rear right")
            for (k in 0 until 4) {
                val others = i.tiresPsi.filterIndexed { j, _ -> j != k }.average()
                val low = others - i.tiresPsi[k]
                if (low >= TIRE_LOW_PSI) {
                    tiresSaid = true
                    out += KennLine(KennTag.TIRES, "${names[k]} is ${low.toInt()} psi low. Fix it before we play.", urgent = true)
                    break
                }
            }
        }

        // Boost: announce the best pull once it is over, not during it
        i.boostPsi?.let { psi ->
            if (psi > drivePeakPsi) drivePeakPsi = psi
            if (psi < 3.0 && drivePeakPsi >= BOOST_ANNOUNCE_PSI && drivePeakPsi >= announcedPeakPsi + 0.5) {
                announcedPeakPsi = drivePeakPsi
                val p = "%.1f".format(drivePeakPsi)
                out += if (drivePeakPsi > allTimeBestPsi + 0.05) {
                    allTimeBestPsi = drivePeakPsi
                    KennLine(KennTag.RECORD, pickOf("$p psi. New personal best. Again?", "$p psi. That's a new record.", "New best: $p psi. Nice."))
                } else KennLine(KennTag.RECORD, "$p psi. Best pull of the drive.")
            }
        }

        // Drive mode: Drift is the only one KENN gets excited about
        if (i.driveMode != lastMode && i.driveMode != DriveMode.UNKNOWN) {
            if (lastMode != DriveMode.UNKNOWN) {
                out += when (i.driveMode) {
                    DriveMode.DRIFT -> KennLine(KennTag.MODE, pickOf("Now we're talking.", "Drift. Now we're talking."))
                    else -> KennLine(KennTag.MODE, "${i.driveMode.label} mode.")
                }
            }
            lastMode = i.driveMode
        }

        // Donut: full lock, yawing hard, slow, for 3 s
        val donut = i.speedKph in 3.0..40.0 && abs(i.steeringDeg) >= DONUT_STEER_DEG && abs(i.yawDegS) >= DONUT_YAW_DEG_S
        if (donut) {
            if (donutSinceMs < 0) donutSinceMs = i.nowMs
            if (i.nowMs - donutSinceMs >= 3_000 && (lastDonutMs < 0 || i.nowMs - lastDonutMs > 60_000)) {
                lastDonutMs = i.nowMs
                out += KennLine(KennTag.FUN, "Again.")
            }
        } else donutSinceMs = -1

        // 43 miles into the drive
        if (i.odometerKm >= 0) {
            if (startOdoKm < 0) startOdoKm = i.odometerKm
            if (!fortyThreeSaid && i.odometerKm - startOdoKm >= 69) {   // 43 mi = 69.2 km
                fortyThreeSaid = true
                out += KennLine(KennTag.FUN, "Forty-three. Good number.")
            }
        }
        return out
    }

    private fun startLines(i: KennInput): List<KennLine> {
        val greeting = when {
            i.month == 11 && i.day == 21 -> pickOf("Engine's up. Today's a good day to drive. Let's make it loud.",
                "Big day. Engine's up and so am I. Let's go.")
            i.month == 1 && i.day == 2 -> "Engine's up. Drive one for the legend today."
            i.winterMode -> "Engine's up. Heat, seats and wheel are cranking. Get in, we've got roads to ruin."
            else -> pickOf("Engine's up. Let's go somewhere fun.", "We're running. Where are we going?", "Engine's up. Let's make some noise.")
        }
        return listOf(KennLine(KennTag.START, greeting))
    }

    private fun endDrive() {
        running = false
        oilWasCold = false; oilReadySaid = false; snowSaid = false; tiresSaid = false; fortyThreeSaid = false
        startOdoKm = -1; drivePeakPsi = 0.0; announcedPeakPsi = 0.0; lastMode = DriveMode.UNKNOWN
        donutSinceMs = -1
    }

    private fun pickOf(vararg options: String) = options[pick(options.size).coerceIn(0, options.size - 1)]

    /** Temperatures are spoken in °F for now (the owner's units). */
    private fun f(c: Double) = "${(c * 9 / 5 + 32).toInt()} degrees"

    companion object {
        const val OIL_READY_C = 80.0      // 176 °F
        const val OIL_HOT_C = 127.0       // 260 °F
        const val PTU_HOT_C = 113.0       // 235 °F
        const val COOLANT_HOT_C = 108.0   // 226 °F
        const val TIRE_LOW_PSI = 4.0
        const val BOOST_ANNOUNCE_PSI = 15.0
        const val DONUT_STEER_DEG = 400.0
        const val DONUT_YAW_DEG_S = 40.0
    }
}

/** One telemetry snapshot in the units KENN thinks in; null = not known yet. */
data class KennInput(
    val nowMs: Long,
    val month: Int,
    val day: Int,
    val connected: Boolean,
    val engineRunning: Boolean,
    val oilC: Double? = null,
    val ptuC: Double? = null,
    val coolantC: Double? = null,
    val ambientC: Double? = null,
    val boostPsi: Double? = null,
    /** FL, FR, RL, RR; empty when not all four are known. */
    val tiresPsi: List<Double> = emptyList(),
    val driveMode: DriveMode = DriveMode.UNKNOWN,
    val speedKph: Double = 0.0,
    val steeringDeg: Double = 0.0,
    val yawDegS: Double = 0.0,
    val odometerKm: Long = -1,
    val winterMode: Boolean = false,
)

enum class KennTag { START, READY, WARN, TIRES, RECORD, MODE, FUN }

data class KennLine(val tag: KennTag, val text: String, val urgent: Boolean = false)
