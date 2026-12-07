package com.openrs.dash.can

/**
 * Text translation between an OBDLink (STN-chip) adapter and the SLCAN lines the rest of the app reads and writes.
 *
 * The STN is set up with headers on, spaces on and DLC display off (`ATH1 ATS1 ATD0`), so every CAN frame it prints,
 * in monitor mode (`STMA`) or as a reply to a request, is one line: `0F8 01 02 03 04 05 06 07 08`. [frameToSlcan]
 * turns that into the SLCAN line `t0F8801020304050607 08` (without the space) that [SlcanParser] already reads, so the
 * decoders never know which adapter is plugged in.
 *
 * Going the other way, the app writes SLCAN frames. Only diagnostic requests are passed on ([Write.Request]): a
 * single-frame ISO-TP request to an ID in 0x700..0x7FF. The STN itself does the ISO-TP flow control for the reply, so
 * the app's own flow-control frames are dropped ([Write.FlowControl]). Every other frame is refused ([Write.Refused]):
 * this transport never puts a non-diagnostic frame on the car's bus. Adapter set-up lines meant for a MeatPi (`C`,
 * `S6`, `O`, `OPENRS?`, `AT+FRS…`) are ignored ([Write.Ignored]).
 *
 * Pure and Android-free, so it is unit-tested on the JVM.
 */
object StnText {

    /** The lines an STN prints that are status, not frames. Compared after trimming and upper-casing. */
    private val STATUS_LINES = setOf(
        "OK", "?", "STOPPED", "NO DATA", "BUFFER FULL", "CAN ERROR", "BUS ERROR", "BUS BUSY", "DATA ERROR",
        "FB ERROR", "RX ERROR", "SEARCHING...", "UNABLE TO CONNECT", "<RX ERROR", "ERR94", "LV RESET", "ACT ALERT",
    )

    /** True when [line] is one of the STN's status replies (not a frame and not an identity string). */
    fun isStatus(line: String): Boolean = line.trim().uppercase() in STATUS_LINES

    /**
     * One STN frame line → the matching SLCAN line, or null when the line is not an 11-bit frame (a status line, an
     * echo, an identity string, a 29-bit frame).
     */
    fun frameToSlcan(line: String): String? {
        val parts = line.trim().split(' ').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.size > 9) return null
        val id = parts[0]
        if (id.length != 3 || !id.all(::isHex)) return null
        if ((id.toInt(16)) > 0x7FF) return null
        val data = parts.drop(1)
        if (data.any { it.length != 2 || !it.all(::isHex) }) return null
        return buildString(5 + data.size * 2) {
            append('t'); append(id.uppercase()); append(data.size)
            data.forEach { append(it.uppercase()) }
        }
    }

    /** What to do with one SLCAN line the app wrote. */
    sealed class Write {
        /** A single-frame diagnostic request: [header] is the CAN ID, [payload] the UDS bytes (no PCI byte). */
        data class Request(val header: Int, val payload: ByteArray) : Write() {
            override fun equals(other: Any?) =
                other is Request && other.header == header && other.payload.contentEquals(payload)
            override fun hashCode() = header * 31 + payload.contentHashCode()
            /** UDS service ID (first payload byte). */
            val service: Int get() = payload[0].toInt() and 0xFF
        }
        /** An ISO-TP flow-control frame: the STN already answered the ECU's first frame itself. */
        object FlowControl : Write()
        /** A MeatPi set-up or firmware line with no meaning for an STN. */
        object Ignored : Write()
        /** A frame this transport will not send, with the reason for the event log. */
        data class Refused(val reason: String) : Write()
    }

    fun classifyWrite(raw: String): Write {
        val line = raw.trim('\r', '\n', ' ')
        if (line.isEmpty() || (line[0] != 't' && line[0] != 'T')) return Write.Ignored
        // An SLCAN write can carry several frames separated by \r (as SLCAN_INIT does); a request is always one
        if (line.contains('\r')) return Write.Refused("several frames in one write")
        val frame = SlcanParser.parse(line) ?: return Write.Refused("unparseable frame")
        val (id, data) = frame
        if (line[0] == 'T' || id !in 0x700..0x7FF) return Write.Refused("not a diagnostic request ID (0x%X)".format(id))
        if (data.isEmpty()) return Write.Refused("empty frame")
        val pci = data[0].toInt() and 0xFF
        return when (pci shr 4) {
            0 -> {
                val len = pci and 0x0F
                if (len == 0 || len > data.size - 1) Write.Refused("bad single-frame length")
                else Write.Request(id, data.copyOfRange(1, 1 + len))
            }
            3 -> Write.FlowControl
            else -> Write.Refused("multi-frame request")
        }
    }

    /**
     * The STN command for [request]. A reply count of 1 lets the STN return as soon as the reply has arrived instead of
     * waiting out its timeout; DTC services (0x19 read, 0x14 clear) may answer "response pending" first, so they wait.
     */
    fun requestCommand(request: Write.Request): String {
        val hex = request.payload.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        return if (request.service == 0x19 || request.service == 0x14) hex else hex + "1"
    }

    fun headerCommand(header: Int): String = "ATSH%03X".format(header)

    /** STN pass filter for one 11-bit ID ([mask] 0x7FF) or a range. Newer firmware spells it STFPA, older STFAP. */
    fun passFilter(id: Int, mask: Int = 0x7FF, legacy: Boolean = false): String =
        (if (legacy) "STFAP " else "STFPA ") + "%03X,%03X".format(id, mask)

    fun clearPassFilters(legacy: Boolean = false): String = if (legacy) "STFCP" else "STFPC"

    private fun isHex(c: Char) = c in '0'..'9' || c in 'A'..'F' || c in 'a'..'f'
}
