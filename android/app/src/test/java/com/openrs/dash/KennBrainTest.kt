package com.openrs.dash

import com.openrs.dash.data.DriveMode
import com.openrs.dash.kenn.KennBrain
import com.openrs.dash.kenn.KennInput
import com.openrs.dash.kenn.KennTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** KENN's rules: what is said, once, and when. Variations always pick the first option here. */
class KennBrainTest {

    private fun brain(best: Double = 0.0) = KennBrain(allTimeBestPsi = best, pick = { 0 })
    private fun input(t: Long, running: Boolean = true, month: Int = 6, day: Int = 15, f: KennInput.() -> KennInput = { this }) =
        KennInput(nowMs = t, month = month, day = day, connected = true, engineRunning = running).f()

    @Test
    fun `greets once per engine start and again after the next start`() {
        val b = brain()
        assertEquals(KennTag.START, b.step(input(0)).single().tag)
        assertTrue(b.step(input(250)).isEmpty())
        b.step(input(500, running = false))
        assertEquals(KennTag.START, b.step(input(750)).single().tag)
    }

    @Test
    fun `nothing is said with the engine off`() {
        assertTrue(brain().step(input(0, running = false) { copy(ptuC = 130.0) }).isEmpty())
    }

    @Test
    fun `the two dates change the greeting`() {
        assertEquals("Engine's up. Drive one for the legend today.", brain().step(input(0, month = 1, day = 2)).single().text)
        assertTrue(brain().step(input(0, month = 11, day = 21)).single().text.startsWith("Engine's up. Today's a good day"))
    }

    @Test
    fun `oil ready only after it was cold, and only once`() {
        val b = brain()
        b.step(input(0) { copy(oilC = 40.0) })
        val ready = b.step(input(1000) { copy(oilC = 81.0) })
        assertEquals(KennTag.READY, ready.single().tag)
        assertTrue(b.step(input(2000) { copy(oilC = 85.0) }).isEmpty())
        // Already warm at start: nothing to announce
        val warm = brain(); warm.step(input(0) { copy(oilC = 90.0) })
        assertTrue(warm.step(input(1000) { copy(oilC = 91.0) }).isEmpty())
    }

    @Test
    fun `PTU warning is urgent, not repeated within 5 minutes, re-armed after cooling`() {
        val b = brain(); b.step(input(0))
        val w = b.step(input(1000) { copy(ptuC = 115.0) }).single()
        assertEquals(KennTag.WARN, w.tag); assertTrue(w.urgent); assertTrue(w.text.contains("239 degrees"))
        assertTrue(b.step(input(2000) { copy(ptuC = 118.0) }).isEmpty())
        b.step(input(3000) { copy(ptuC = 95.0) })                                  // cooled: re-armed
        assertTrue(b.step(input(60_000) { copy(ptuC = 115.0) }).isEmpty())         // but still within 5 min
        assertEquals(KennTag.WARN, b.step(input(400_000) { copy(ptuC = 115.0) }).single().tag)
    }

    @Test
    fun `one low tire is named, once`() {
        val b = brain(); b.step(input(0))
        val l = b.step(input(1000) { copy(tiresPsi = listOf(38.0, 38.0, 36.0, 32.0)) }).single()
        assertEquals("Rear right is 5 psi low. Fix it before we play.", l.text)
        assertTrue(b.step(input(2000) { copy(tiresPsi = listOf(38.0, 38.0, 36.0, 32.0)) }).isEmpty())
    }

    @Test
    fun `boost record is announced after the pull, and only above the best`() {
        val b = brain(best = 20.0); b.step(input(0))
        assertTrue(b.step(input(1000) { copy(boostPsi = 22.6) }).isEmpty())         // during the pull: quiet
        val r = b.step(input(2000) { copy(boostPsi = 1.0) }).single()
        assertEquals("22.6 psi. New personal best. Again?", r.text)
        assertEquals(22.6, b.allTimeBestPsi, 0.01)
        b.step(input(3000) { copy(boostPsi = 21.0) })
        assertTrue(b.step(input(4000) { copy(boostPsi = 1.0) }).isEmpty())          // not higher than the drive's peak
    }

    @Test
    fun `drift mode is the exciting one, and the first mode reading says nothing`() {
        val b = brain(); b.step(input(0))
        assertTrue(b.step(input(100) { copy(driveMode = DriveMode.NORMAL) }).isEmpty())
        assertEquals("Now we're talking.", b.step(input(200) { copy(driveMode = DriveMode.DRIFT) }).single().text)
        assertEquals("Sport mode.", b.step(input(300) { copy(driveMode = DriveMode.SPORT) }).single().text)
    }

    @Test
    fun `snow day below freezing, once`() {
        val b = brain(); b.step(input(0))
        assertEquals("Snow day. Find an empty lot.", b.step(input(100) { copy(ambientC = -3.0) }).single().text)
        assertTrue(b.step(input(200) { copy(ambientC = -4.0) }).isEmpty())
    }

    @Test
    fun `a donut held for 3 seconds gets one word`() {
        val b = brain(); b.step(input(0))
        fun d(t: Long) = b.step(input(t) { copy(speedKph = 15.0, steeringDeg = 480.0, yawDegS = 60.0) })
        assertTrue(d(1000).isEmpty()); assertTrue(d(3000).isEmpty())
        assertEquals("Again.", d(4100).single().text)
        assertTrue(d(5000).isEmpty())
    }

    @Test
    fun `forty-three miles into the drive`() {
        val b = brain(); b.step(input(0) { copy(odometerKm = 10_000) })
        assertTrue(b.step(input(100) { copy(odometerKm = 10_068) }).isEmpty())
        assertEquals("Forty-three. Good number.", b.step(input(200) { copy(odometerKm = 10_069) }).single().text)
    }
}
