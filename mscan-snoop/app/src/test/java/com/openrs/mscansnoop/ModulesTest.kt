package com.openrs.mscansnoop

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModulesTest {

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test
    fun `single frame reply`() {
        val p = Modules.reassemble(listOf(b(0x04, 0x62, 0xDD, 0x04, 0x3C, 0x00, 0x00, 0x00)))
        assertArrayEquals(b(0x62, 0xDD, 0x04, 0x3C), p)
        assertArrayEquals(b(0x3C), Modules.didValue(0xDD04, p))
    }

    @Test
    fun `multi frame reply, and a missing frame is refused`() {
        val ff = b(0x10, 0x0A, 0x62, 0x40, 0x01, 1, 2, 3)
        val cf = b(0x21, 4, 5, 6, 7, 0, 0, 0)
        assertArrayEquals(b(0x62, 0x40, 0x01, 1, 2, 3, 4, 5, 6, 7), Modules.reassemble(listOf(ff, cf)))
        assertNull(Modules.reassemble(listOf(ff, b(0x22, 4, 5, 6, 7, 0, 0, 0))))
    }

    @Test
    fun `negative and mismatched replies have no value`() {
        assertNull(Modules.didValue(0xDD04, b(0x7F, 0x22, 0x31)))
        assertNull(Modules.didValue(0xDD04, b(0x62, 0xDD, 0x05, 0x01)))
    }

    @Test
    fun `the VIN is never read`() {
        assertFalse(0xF190 in Modules.QUICK)
        assertFalse(Modules.full().any { it == 0xF190 })
        assertTrue(0xDD04 in Modules.QUICK)
    }

    @Test
    fun `diff ignores DIDs that move on their own, fewest changed bytes first`() {
        val calA = mapOf(1 to b(0), 2 to b(5, 5), 3 to b(9))
        val calB = mapOf(1 to b(1), 2 to b(5, 5), 3 to b(9))
        val noisy = Modules.noisy(calA, calB)
        assertEquals(setOf(1), noisy)
        val before = mapOf(1 to b(7), 2 to b(5, 5), 3 to b(9), 4 to b(0, 0))
        val after = mapOf(1 to b(8), 2 to b(6, 6), 3 to b(10), 4 to b(0, 0))
        val d = Modules.diff(before, after, noisy)
        assertEquals(listOf(3, 2), d.map { it.did })
        assertEquals("DID 0003  09 → 0A", d[0].label())
    }

    @Test
    fun `response IDs and names`() {
        assertEquals(0x73B, Modules.responseId(0x733))
        assertEquals("Climate (HVAC)", Modules.name(0x733))
        assertEquals("Module 0x7E5", Modules.name(0x7E5))
    }
}
