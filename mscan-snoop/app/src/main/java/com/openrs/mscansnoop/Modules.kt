package com.openrs.mscansnoop

/**
 * Diagnostic reads on MS-CAN: which modules answer, which data identifiers (DIDs) they answer, and which DIDs change
 * when the driver does something (a heated seat press, say). Pure, so it is unit-tested.
 *
 * Only reads are ever sent: TesterPresent (3E 00) to find a module and ReadDataByIdentifier (22 hh ll) for DIDs. The
 * VIN DID (F190) is never read.
 */
object Modules {

    /** Ford module names by request ID, for the ones commonly on MS-CAN. Others show as "Module 0x7xx". */
    val NAMES = mapOf(
        0x720 to "Instrument cluster (IPC)",
        0x724 to "Steering column (SCCM)",
        0x726 to "Body control (BCM)",
        0x727 to "Audio (ACM)",
        0x733 to "Climate (HVAC)",
        0x736 to "Parking aid (PAM)",
        0x740 to "Driver door (DDM)",
        0x741 to "Passenger door (PDM)",
        0x7A7 to "Front controls (FCIM)",
        0x7D0 to "SYNC (APIM)",
    )

    fun name(req: Int) = NAMES[req] ?: "Module 0x%03X".format(req)

    /** Response ID for a request ID: Ford answers on request + 8. */
    fun responseId(req: Int) = req + 8

    /** DIDs never read: the VIN. */
    val SKIP = setOf(0xF190)

    /** Quick scan: the ranges where Ford modules keep most live values and identification. ~6,400 reads. */
    val QUICK = listOf(0x4000..0x40FF, 0x4800..0x48FF, 0x9800..0x9AFF, 0xD000..0xD1FF, 0xDD00..0xDDFF, 0xDE00..0xDE0F,
        0xEE00..0xEEFF, 0xF100..0xF1FF, 0x0100..0x01FF, 0x0200..0x02FF, 0x2800..0x28FF, 0x4100..0x41FF, 0x5800..0x58FF,
        0x6000..0x60FF, 0x9900..0x99FF)
        .flatMap { it.toList() }.distinct().filter { it !in SKIP }

    /** Every DID except the VIN: ~65,000 reads (10–20 min a module). */
    fun full(): Sequence<Int> = (0x0000..0xFFFF).asSequence().filter { it !in SKIP }

    /** Request payload for one DID. */
    fun readDid(did: Int) = byteArrayOf(0x22, (did shr 8).toByte(), did.toByte())

    /**
     * Reassembles one ISO-TP reply from the frames printed for it (each the 8 data bytes with the PCI byte first).
     * Returns the UDS payload, or null when the frames don't make a whole message.
     */
    fun reassemble(frames: List<ByteArray>): ByteArray? {
        val first = frames.firstOrNull() ?: return null
        if (first.isEmpty()) return null
        val pci = first[0].toInt() and 0xFF
        return when (pci shr 4) {
            0 -> {
                val len = pci and 0x0F
                if (len == 0 || len > first.size - 1) null else first.copyOfRange(1, 1 + len)
            }
            1 -> {
                if (first.size < 2) return null
                val len = ((pci and 0x0F) shl 8) or (first[1].toInt() and 0xFF)
                val out = ArrayList<Byte>(len)
                for (i in 2 until first.size) if (out.size < len) out += first[i]
                var seq = 1
                for (f in frames.drop(1)) {
                    if (f.isEmpty()) continue
                    val p = f[0].toInt() and 0xFF
                    if (p shr 4 != 2) continue                      // flow control or anything else: not data
                    if ((p and 0x0F) != (seq and 0x0F)) return null   // a frame missing
                    seq++
                    for (i in 1 until f.size) if (out.size < len) out += f[i]
                }
                if (out.size == len) out.toByteArray() else null
            }
            else -> null
        }
    }

    /** A positive DID reply's value (bytes after 62 hh ll), or null for a negative or another DID's reply. */
    fun didValue(did: Int, payload: ByteArray?): ByteArray? {
        if (payload == null || payload.size < 3) return null
        if ((payload[0].toInt() and 0xFF) != 0x62) return null
        if ((payload[1].toInt() and 0xFF) != did shr 8 || (payload[2].toInt() and 0xFF) != (did and 0xFF)) return null
        return payload.copyOfRange(3, payload.size)
    }

    /** One DID whose value differs between two snapshots. */
    data class Change(val did: Int, val before: ByteArray, val after: ByteArray) {
        val changedBytes: List<Int> get() = before.indices.filter { it < after.size && before[it] != after[it] } +
            (before.size until after.size)
        fun label(): String = "DID %04X  %s → %s".format(did, hex(before), hex(after))
        override fun equals(other: Any?) = other is Change && other.did == did && other.before.contentEquals(before) && other.after.contentEquals(after)
        override fun hashCode() = did
    }

    /**
     * DIDs that changed between [before] and [after], ignoring those that also changed between [baselineA] and
     * [baselineB] (two snapshots taken with hands off: counters, clocks, sensor noise). Fewest changed bytes first.
     */
    fun diff(before: Map<Int, ByteArray>, after: Map<Int, ByteArray>, noisy: Set<Int> = emptySet()): List<Change> =
        before.keys.intersect(after.keys).filter { it !in noisy }
            .mapNotNull { d -> val b = before.getValue(d); val a = after.getValue(d); if (b.contentEquals(a)) null else Change(d, b, a) }
            .sortedWith(compareBy<Change> { it.changedBytes.size }.thenBy { it.did })

    /** DIDs that changed on their own between two hands-off snapshots. */
    fun noisy(a: Map<Int, ByteArray>, b: Map<Int, ByteArray>): Set<Int> =
        a.keys.intersect(b.keys).filter { !a.getValue(it).contentEquals(b.getValue(it)) }.toSet()

    fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }
}
