package com.openrs.mscansnoop

import org.junit.Assert.*
import org.junit.Test

class AnalyzerTest {

    private fun f(t: Long, id: Int, vararg b: Int) = Frame(t, id, ByteArray(b.size) { b[it].toByte() })

    @Test
    fun `a bit steady before and flipped during the action is found`() {
        val before = (0L until 30).map { f(it * 100, 0x3B3, 0x00, 0x10, 0x00) }
        val during = (30L until 60).map { f(it * 100, 0x3B3, 0x00, 0x30, 0x00) }   // byte 1 bit 5 set
        val c = Analyzer.analyze(before, during, emptyMap())
        assertEquals(1, c.size)
        assertEquals(0x3B3, c[0].id); assertEquals(1, c[0].byte)
        assertEquals(0x20, c[0].changedBits); assertEquals(0x10, c[0].before); assertEquals(0x30, c[0].after)
        assertEquals(1.0, c[0].share, 1e-9)
    }

    @Test
    fun `counters found in calibration are ignored`() {
        val calib = (0L until 40).map { f(it * 100, 0x200, it.toInt() and 0x0F, 0x00) }   // byte 0 low nibble counts
        val noisy = Analyzer.noisyBits(calib)
        val before = (0L until 20).map { f(it * 100, 0x200, 0x05, 0x00) }
        val during = (20L until 40).map { f(it * 100, 0x200, (it.toInt() and 0x0F), 0x01) }
        val c = Analyzer.analyze(before, during, noisy)
        assertEquals(listOf(1), c.map { it.byte })
    }

    @Test
    fun `bytes already moving in the baseline are ignored`() {
        val before = (0L until 20).map { f(it * 100, 0x100, (it * 7).toInt() and 0xFF) }
        val during = (20L until 40).map { f(it * 100, 0x100, (it * 7).toInt() and 0xFF) }
        // Every bit that moved before is ignored; bits that never moved before may still show, so only check no false 1-bit hit
        assertTrue(Analyzer.analyze(before, during, Analyzer.noisyBits(before + during)).isEmpty())
    }

    @Test
    fun `an ID that appears only during the action is reported first`() {
        val before = (0L until 10).map { f(it * 100, 0x100, 1) }
        val during = listOf(f(1000, 0x100, 1), f(1050, 0x5A0, 0xAA, 0xBB))
        val c = Analyzer.analyze(before, during, emptyMap())
        assertTrue(c.first().newId); assertEquals(0x5A0, c.first().id)
    }

    @Test
    fun `a change in bits that drift during calibration is still listed, marked weaker`() {
        val calib = (0L until 40).map { f(it * 100, 0x3D0, (it.toInt() % 3)) }        // byte 0 bits 0-1 drift
        val noisy = Analyzer.noisyBits(calib)
        val before = (0L until 20).map { f(it * 100, 0x3D0, 0x01) }
        val during = (20L until 40).map { f(it * 100, 0x3D0, 0x00) }                    // "climate off" clears bit 0
        assertTrue(Analyzer.analyze(before, during, noisy).isEmpty())
        val all = Analyzer.analyzeAll(before, during, noisy)
        assertEquals(1, all.size); assertTrue(all[0].alsoMovesAlone); assertEquals(0x3D0, all[0].id)
    }

    @Test
    fun `STN lines parse and junk does not`() {
        val (id, data) = Analyzer.parseStnLine("3B3 01 02 AA")!!
        assertEquals(0x3B3, id); assertArrayEquals(byteArrayOf(1, 2, 0xAA.toByte()), data)
        listOf("OK", "STOPPED", "BUFFER FULL", "STN2255 v5.10.3", "3B3 1 2", "800 01", "", "ELM327", "SEARCHING").forEach { assertNull(it, Analyzer.parseStnLine(it)) }
        val (id2, data2) = Analyzer.parseStnLine("3B30102AA")!!                       // ATS0: no spaces
        assertEquals(0x3B3, id2); assertArrayEquals(byteArrayOf(1, 2, 0xAA.toByte()), data2)
        assertEquals(0x1A4, Analyzer.parseStnLine("1A44000000201C80001")!!.first)
    }

    @Test
    fun `the clock and paged messages are left out of the results`() {
        val before = (0L until 20).map { f(it * 100, 0x230, 0x90, 0x11, 0x1A, 0x0C, 0x07, 0x0C, 0x0D, 0x10) }
        val during = (20L until 40).map { f(it * 100, 0x230, 0x90, 0x11, 0x1A, 0x0C, 0x07, 0x0C, 0x0D, 0x11) }
        assertTrue(Analyzer.analyze(before, during, emptyMap()).isEmpty())
    }

    @Test
    fun `noisy bits keep only bytes that moved`() {
        val calib = (0L until 10).map { f(it * 100, 0x100, 0x00, it.toInt() and 1) }
        assertEquals(mapOf((0x100 shl 3) or 1 to 1), Analyzer.noisyBits(calib))
    }

    @Test
    fun `candump line`() {
        assertEquals("(1700000000.123000) can0 3B3#01FF", Analyzer.candump(f(123, 0x3B3, 0x01, 0xFF), 1_700_000_000_000))
    }
}
