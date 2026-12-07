package com.openrs.mscansnoop

import android.content.ContentValues
import android.content.Context
import android.os.Environment
import android.provider.MediaStore
import android.os.SystemClock

/** Everything captured since the snoop started, plus the guided-step results. Thread-safe. */
class Session {
    private val lock = Any()
    private val frames = ArrayList<Frame>(200_000)
    val startElapsedMs = SystemClock.elapsedRealtime()
    val startEpochMs = System.currentTimeMillis()
    @Volatile var dropped = 0; private set

    /** Per-ID live view: last bytes, count, and when each byte last changed. */
    class IdStats(val id: Int) {
        var last = ByteArray(0); var count = 0; var firstT = 0L; var lastT = 0L
        val byteChangedAt = LongArray(8) { -1L }
    }
    private val stats = HashMap<Int, IdStats>()

    val results = ArrayList<Pair<String, List<Candidate>>>()
    /** Status lines from the adapter link, with their time, for the findings file. */
    val events = java.util.Collections.synchronizedList(ArrayList<String>())
    var noisy: Map<Int, Int> = emptyMap()
    /** MODULES tab: modules that answered, and its scan / snapshot results as lines for the findings file. */
    val modulesFound = java.util.Collections.synchronizedList(ArrayList<Int>())
    val moduleLog = java.util.Collections.synchronizedList(ArrayList<String>())

    fun nowMs() = SystemClock.elapsedRealtime() - startElapsedMs

    fun add(id: Int, data: ByteArray, atElapsedMs: Long) {
        val t = atElapsedMs - startElapsedMs
        synchronized(lock) {
            if (frames.size < MAX_FRAMES) frames += Frame(t, id, data) else dropped++
            val s = stats.getOrPut(id) { IdStats(id).also { it.firstT = t } }
            for (i in data.indices) if (i >= s.last.size || s.last[i] != data[i]) if (i < 8) s.byteChangedAt[i] = t
            s.last = data; s.count++; s.lastT = t
        }
    }

    fun window(fromMs: Long, toMs: Long): List<Frame> = synchronized(lock) {
        // Frames are in time order: binary search the start
        var lo = 0; var hi = frames.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (frames[mid].t < fromMs) lo = mid + 1 else hi = mid }
        val out = ArrayList<Frame>()
        var i = lo
        while (i < frames.size && frames[i].t <= toMs) { out += frames[i]; i++ }
        out
    }

    fun frameCount() = synchronized(lock) { frames.size }

    /** A copy of the per-ID stats for the live screen. */
    fun snapshot(): List<IdStats> = synchronized(lock) {
        stats.values.map { s -> IdStats(s.id).also { c ->
            c.last = s.last.copyOf(); c.count = s.count; c.firstT = s.firstT; c.lastT = s.lastT
            s.byteChangedAt.copyInto(c.byteChangedAt)
        } }.sortedBy { it.id }
    }

    /** Writes the capture (candump) and the findings (text) to Downloads/MSCAN-snoop. Returns the folder shown to the user. */
    fun export(context: Context): String {
        val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date(startEpochMs))
        val log = buildString {
            synchronized(lock) { frames.forEach { append(Analyzer.candump(it, startEpochMs)).append('\n') } }
        }
        val report = buildString {
            append("MS-CAN snoop  ").append(stamp).append('\n')
            append("Frames: ").append(frameCount()).append(if (dropped > 0) "  (memory full: $dropped not kept)" else "").append("\n\n")
            append("IDs seen:\n")
            snapshot().forEach { s ->
                val secs = ((s.lastT - s.firstT).coerceAtLeast(1)) / 1000.0
                append("  0x%03X  %d frames  ~%.1f Hz  last %s\n".format(s.id, s.count, s.count / secs,
                    s.last.joinToString(" ") { "%02X".format(it.toInt() and 0xFF) }))
            }
            append("\nAdapter events:\n")
            synchronized(events) { events.forEach { append("  ").append(it).append('\n') } }
            append("\nNoisy (always changing) bytes, ignored by the guided steps:\n")
            noisy.entries.sortedBy { it.key }.forEach { (k, mask) ->
                append("  0x%03X byte %d  bits %s\n".format(k shr 3, k and 7, Candidate.bitList(mask)))
            }
            append("\nModule reads:\n")
            synchronized(moduleLog) { if (moduleLog.isEmpty()) append("  (none)\n") else moduleLog.forEach { append("  ").append(it).append('\n') } }
            append("\nGuided steps:\n")
            results.forEach { (step, cands) ->
                append("\n## ").append(step).append('\n')
                if (cands.isEmpty()) append("  (nothing changed)\n")
                cands.take(15).forEach { append("  ").append(it.label()).append('\n') }
            }
        }
        save(context, "mscan-$stamp.log", "text/plain", log)
        save(context, "mscan-$stamp-findings.txt", "text/plain", report)
        return "Downloads/MSCAN-snoop"
    }

    private fun save(context: Context, name: String, mime: String, text: String) {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/MSCAN-snoop")
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Could not create $name")
        resolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) } ?: error("Could not write $name")
    }

    companion object {
        /** About an hour of a busy MS-CAN bus; past that the live view goes on but frames are not kept. */
        const val MAX_FRAMES = 2_000_000
    }
}
