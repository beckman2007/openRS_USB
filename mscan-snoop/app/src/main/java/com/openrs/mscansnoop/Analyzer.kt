package com.openrs.mscansnoop

/** One CAN frame as received: [t] in ms since the capture started. */
class Frame(val t: Long, val id: Int, val data: ByteArray)

/**
 * A byte of one CAN ID that held still before the action and changed during it.
 * [changedBits] is a mask of the bits that changed; [before] is the byte's steady value, [after] its most common new value.
 * [share] is the fraction of the action-window frames of this ID that carried the new value (1.0 = held for the whole window).
 */
data class Candidate(
    val id: Int,
    val byte: Int,
    val changedBits: Int,
    val before: Int,
    val after: Int,
    val share: Double,
    val newId: Boolean = false,
    /** These bits also changed during calibration, so they may move on their own: a weaker lead. */
    val alsoMovesAlone: Boolean = false,
) {
    fun label(): String = if (newId) "0x%03X  new message (not sent before the action)".format(id)
    else "0x%03X  byte %d  %02X → %02X  bits %s  (%d%%)".format(
        id, byte, before, after, bitList(changedBits), (share * 100).toInt()) +
        if (alsoMovesAlone) "  · also moves on its own" else ""

    companion object {
        fun bitList(mask: Int) = (7 downTo 0).filter { mask shr it and 1 == 1 }.joinToString(",")
    }
}

/**
 * The guided snoop's maths. Pure, so it is unit-tested.
 *
 * Idea: a switch, lamp or door signal is a bit that is steady while nothing happens and flips when the driver does the
 * thing. Counters, checksums and sensor noise change all the time; the calibration window finds those ([noisyBits]) and
 * they are ignored for the rest of the session.
 */
object Analyzer {

    private fun key(id: Int, byte: Int) = (id shl 3) or byte

    /** Bits (per ID and byte, as a mask) that changed at all during [frames]: the "always moving" set. */
    fun noisyBits(frames: List<Frame>): Map<Int, Int> {
        val first = HashMap<Int, Int>()
        val noisy = HashMap<Int, Int>()
        for (f in frames) for (b in f.data.indices) {
            val k = key(f.id, b)
            val v = f.data[b].toInt() and 0xFF
            val seen = first[k]
            if (seen == null) first[k] = v else noisy[k] = (noisy[k] ?: 0) or (seen xor v)
        }
        return noisy.filterValues { it != 0 }
    }

    /**
     * IDs left out of the guided steps' results: 0x230 / 0x250 carry the car's date and clock (every second ticks), and
     * 0x400 / 0x405 / 0x40A cycle through pages of different data. All of them are still captured and saved.
     */
    val IGNORED_IDS = setOf(0x230, 0x250, 0x400, 0x405, 0x40A)

    /**
     * Bytes steady in [baseline] (ignoring [noisy] bits) that changed in [action], best first, plus IDs that only appeared
     * during the action. [minShare]: changes seen in fewer frames than this share are dropped as glitches.
     */
    fun analyze(
        baseline: List<Frame>,
        action: List<Frame>,
        noisy: Map<Int, Int>,
        minShare: Double = 0.0,
    ): List<Candidate> {
        // Baseline: per (id, byte) the steady value, or a mask of bits that moved
        val steady = HashMap<Int, Int>()
        val moved = HashMap<Int, Int>()
        val baseIds = HashSet<Int>()
        for (f in baseline) {
            baseIds += f.id
            for (b in f.data.indices) {
                val k = key(f.id, b); val v = f.data[b].toInt() and 0xFF
                val s = steady[k]
                if (s == null) steady[k] = v else moved[k] = (moved[k] ?: 0) or (s xor v)
            }
        }
        val out = ArrayList<Candidate>()
        val byId = action.filter { it.id !in IGNORED_IDS }.groupBy { it.id }
        for ((id, frames) in byId) {
            if (id !in baseIds) { out += Candidate(id, 0, 0, 0, 0, 1.0, newId = true); continue }
            val maxLen = frames.maxOf { it.data.size }
            for (b in 0 until maxLen) {
                val k = key(id, b)
                val base = steady[k] ?: continue
                val ignore = (moved[k] ?: 0) or (noisy[k] ?: 0)
                val watch = 0xFF and ignore.inv()
                if (watch == 0) continue
                var changedMask = 0
                var changedFrames = 0
                val afterCounts = HashMap<Int, Int>()
                var withByte = 0
                for (f in frames) {
                    if (b >= f.data.size) continue
                    withByte++
                    val v = f.data[b].toInt() and 0xFF
                    val diff = (v xor base) and watch
                    if (diff != 0) {
                        changedMask = changedMask or diff
                        changedFrames++
                        afterCounts[v] = (afterCounts[v] ?: 0) + 1
                    }
                }
                if (changedMask == 0 || withByte == 0) continue
                val share = changedFrames.toDouble() / withByte
                if (share < minShare) continue
                val after = afterCounts.maxBy { it.value }.key
                out += Candidate(id, b, changedMask, base, after, share)
            }
        }
        // New IDs first (event messages), then by fewest bits changed (a clean switch is one bit), then held longest
        return out.sortedWith(compareByDescending<Candidate> { it.newId }
            .thenBy { Integer.bitCount(it.changedBits) }
            .thenByDescending { it.share }
            .thenBy { it.id })
    }

    /**
     * [analyze] with the calibration filter, then again without it: changes hidden by the filter are added after the
     * clean ones, marked [Candidate.alsoMovesAlone], so a control whose bits also drift (AUTO climate, a fan that ramps
     * itself) still shows up.
     */
    fun analyzeAll(baseline: List<Frame>, action: List<Frame>, noisy: Map<Int, Int>): List<Candidate> {
        val clean = analyze(baseline, action, noisy)
        val seen = clean.map { (it.id shl 3) or it.byte }.toHashSet()
        val extra = analyze(baseline, action, emptyMap())
            .filter { !it.newId && ((it.id shl 3) or it.byte) !in seen }
            .map { it.copy(alsoMovesAlone = true) }
        return clean + extra
    }

    /** candump log line: `(12.345678) can0 3B3#0102AABB`, the format SavvyCAN and python-can read. */
    fun candump(f: Frame, startEpochMs: Long): String {
        val ms = startEpochMs + f.t
        val hex = f.data.joinToString("") { "%02X".format(it.toInt() and 0xFF) }
        return "(%d.%06d) can0 %03X#%s".format(ms / 1000, (ms % 1000) * 1000, f.id, hex)
    }

    /**
     * STN monitor line, headers on and DLC off: with spaces `3B3 01 02 AA BB`, without (`ATS0`) `3B30102AABB`
     * → id + bytes, else null (status lines, junk).
     */
    fun parseStnLine(line: String): Pair<Int, ByteArray>? {
        val t = line.trim()
        val parts = if (!t.contains(' ') && t.length >= 3 && (t.length - 3) % 2 == 0 && t.length <= 19)
            listOf(t.substring(0, 3)) + (3 until t.length step 2).map { t.substring(it, it + 2) }
        else t.split(' ').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.size > 9) return null
        val id = parts[0]
        if (id.length != 3) return null
        val idv = id.toIntOrNull(16) ?: return null
        if (idv > 0x7FF) return null
        val data = ByteArray(parts.size - 1)
        for (i in 1 until parts.size) {
            val p = parts[i]
            if (p.length != 2) return null
            data[i - 1] = (p.toIntOrNull(16) ?: return null).toByte()
        }
        return idv to data
    }
}
