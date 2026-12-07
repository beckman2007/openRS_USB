package com.openrs.dash

import com.openrs.dash.can.SlcanParser
import com.openrs.dash.can.StnText
import com.openrs.dash.can.StnText.Write
import com.openrs.dash.can.UsbSerialLink
import org.junit.Assert.*
import org.junit.Test

/** OBDLink (STN) text ↔ SLCAN translation used by the USB transport. */
class StnTextTest {

    @Test
    fun `monitor line becomes an SLCAN frame the parser reads`() {
        val slcan = StnText.frameToSlcan("0F8 01 02 03 04 05 06 07 08")
        assertEquals("t0F880102030405060708", slcan)
        val (id, data) = SlcanParser.parse(slcan!!)!!
        assertEquals(0x0F8, id)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8), data)
    }

    @Test
    fun `short frames keep their length`() {
        assertEquals("t0761A5", StnText.frameToSlcan("076 a5"))
        assertEquals("t1A40", StnText.frameToSlcan("1A4"))
    }

    @Test
    fun `diagnostic reply frames pass through with their PCI byte`() {
        assertEquals("t7E860562F40B1234", StnText.frameToSlcan("7E8 05 62 F4 0B 12 34"))
    }

    @Test
    fun `status lines and junk are not frames`() {
        listOf("OK", "?", "STOPPED", "NO DATA", "BUFFER FULL", "STN2255 v5.10.3", "ELM327 v1.4b", "", ">",
            "18 DA F1 10 03 22 F4", "0F8 1 2", "800 01", "0F8 01 02 03 04 05 06 07 08 09").forEach {
            assertNull(it, StnText.frameToSlcan(it))
        }
        assertTrue(StnText.isStatus(" buffer full "))
    }

    @Test
    fun `single-frame diagnostic request is passed on`() {
        val w = StnText.classifyWrite("t7E080322F40B00000000\r")
        assertEquals(Write.Request(0x7E0, byteArrayOf(0x22, 0xF4.toByte(), 0x0B)), w)
        assertEquals("ATSH7E0", StnText.headerCommand(0x7E0))
        assertEquals("22F40B1", StnText.requestCommand(w as Write.Request))
    }

    @Test
    fun `DTC requests wait for the full reply`() {
        val w = StnText.classifyWrite("t7D28031902FF00000000\r") as Write.Request
        assertEquals("1902FF", StnText.requestCommand(w))
    }

    @Test
    fun `flow control is dropped and set-up lines ignored`() {
        assertEquals(Write.FlowControl, StnText.classifyWrite("t72683000000000000000\r"))
        listOf("C\rS6\rO\r", "OPENRS?\r", "AT+FRS=MODE,1\r", "V\r").forEach {
            assertEquals(it, Write.Ignored, StnText.classifyWrite(it))
        }
    }

    @Test
    fun `nothing but diagnostic requests reaches the bus`() {
        assertTrue(StnText.classifyWrite("t1B080000000000000000\r") is Write.Refused)       // a broadcast ID
        assertTrue(StnText.classifyWrite("T18DAF1108031902FF00000000\r") is Write.Refused) // 29-bit
        assertTrue(StnText.classifyWrite("t7E0810142EF40B010203\r") is Write.Refused)        // multi-frame request
        assertTrue(StnText.classifyWrite("t7E080922F40B00000000\r") is Write.Refused)       // length beyond the frame
    }

    @Test
    fun `pass filter commands`() {
        assertEquals("STFPA 0F8,7FF", StnText.passFilter(0x0F8))
        assertEquals("STFAP 700,700", StnText.passFilter(0x700, 0x700, legacy = true))
        assertEquals("STFPC", StnText.clearPassFilters())
    }

    @Test
    fun `FTDI baud divisors`() {
        assertEquals(26 to 0, UsbSerialLink.ftdiBaudDivisor(115_200))    // 0x001A, the documented value
        assertEquals(1 to 0, UsbSerialLink.ftdiBaudDivisor(2_000_000))
        assertEquals(0 to 0, UsbSerialLink.ftdiBaudDivisor(3_000_000))
        assertEquals(0x4138 to 0, UsbSerialLink.ftdiBaudDivisor(9_600))  // 312.5 → 312 + 1/2 (code 1)
    }
}
