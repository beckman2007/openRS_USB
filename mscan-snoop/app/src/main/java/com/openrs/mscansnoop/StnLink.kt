package com.openrs.mscansnoop

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * OBDLink EX (STN chip) on USB, listening to Ford MS-CAN (125 kbps) in silent monitor mode.
 *
 * Listening is silent: MS-CAN raw (STP 51), silent monitoring (ATCSM1: it does not even acknowledge frames) and STMA.
 *
 * Diagnostic mode ([enterDiagnostics] … [resumeMonitor]) is the only time anything goes on the bus: diagnostic READS
 * only (TesterPresent and ReadDataByIdentifier, built by [Modules]), each one asked for by the user on the MODULES tab.
 */
class StnLink(private val context: Context, private val onFrame: (id: Int, data: ByteArray, atMs: Long) -> Unit,
              private val log: (String) -> Unit) {

    @Volatile private var link: UsbSerialLink? = null
    private var scope: CoroutineScope? = null
    private val replies = Channel<String>(256)
    @Volatile private var prompt = CompletableDeferred<Unit>()
    @Volatile var identity = ""; private set
    /** True once STMA runs. A prompt while monitoring means the STN stopped it (buffer full): restart at once. */
    @Volatile private var monitoring = false
    @Volatile private var restarts = 0
    /** While non-null, frames go here (a diagnostic reply) instead of to the capture. */
    @Volatile private var replyFrames: MutableList<ByteArray>? = null
    private val diag = kotlinx.coroutines.sync.Mutex()
    @Volatile var inDiagnostics = false; private set
    private var header = -1

    /** Called once when the adapter goes away (unplugged, or the link failed). */
    var onClosed: (() -> Unit)? = null

    suspend fun open() = withContext(Dispatchers.IO) {
        val usb = context.getSystemService(UsbManager::class.java) ?: throw IOException("This phone has no USB host support")
        val dev = UsbSerialLink.findDevice(usb) ?: throw IOException("No OBDLink found: plug it in with a USB OTG cable")
        if (!usb.hasPermission(dev) && !requestPermission(usb, dev)) throw IOException("USB access was not allowed")
        val l = UsbSerialLink.open(usb, dev, BAUD_DEFAULT)
        link = l
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        s.launch { readLoop(l, usb, dev) }
        try { initialise(l) } catch (e: Exception) { close(); throw e }
    }

    fun close() {
        monitoring = false
        val l = link
        if (l != null) {
            try { l.write("\r".toByteArray()) } catch (_: Exception) { }   // leave the adapter out of monitor mode
        }
        scope?.cancel(); scope = null
        l?.close(); link = null
    }

    private suspend fun initialise(l: UsbSerialLink) {
        val synced = sync(l, BAUD_DEFAULT) || (l.kind == UsbSerialLink.Kind.FTDI && sync(l, BAUD_FAST))
        if (!synced) throw IOException("The OBDLink did not answer: is it plugged into the car?")
        send(l, "ATZ\r"); l.setBaud(BAUD_DEFAULT); delay(1_200)
        if (!sync(l, BAUD_DEFAULT)) throw IOException("The OBDLink did not answer after reset")
        for (cmd in listOf("ATE0", "ATL0", "ATS0", "ATH1", "ATD0", "ATCAF0")) expectOk(l, cmd)
        identity = command(l, "STI", 1_000).firstOrNull { it.startsWith("STN", true) || it.contains("OBDLink", true) }
            ?: throw IOException("This adapter is not an OBDLink / STN chip")
        log("Adapter: $identity")
        if (l.kind == UsbSerialLink.Kind.FTDI) raiseBaud(l)
        val p = command(l, "STP 51", 1_000)
        if (p.none { it.equals("OK", true) }) throw IOException("This adapter refused MS-CAN (STP 51): ${p.joinToString(" ")}")
        expectOk(l, "ATCSM1")          // silent: never acknowledge or send on MS-CAN
        command(l, "STFPC", 1_000)     // no filters: everything on the bus
        log("Listening to MS-CAN (125 kbps, silent)")
        prompt = CompletableDeferred()
        monitoring = true
        send(l, "STMA\r")
    }

    private suspend fun expectOk(l: UsbSerialLink, cmd: String) {
        val r = command(l, cmd, 1_000)
        if (r.none { it.equals("OK", true) }) throw IOException("Adapter refused $cmd: ${r.joinToString(" ")}")
    }

    private suspend fun sync(l: UsbSerialLink, baud: Int): Boolean {
        l.setBaud(baud); delay(50)
        while (replies.tryReceive().isSuccess) { }
        prompt = CompletableDeferred()
        send(l, "\r")
        return withTimeoutOrNull(500) { prompt.await(); true } ?: false
    }

    /**
     * STBR: the STN answers OK at the old speed and switches straight away, with NO prompt at the old speed; it keeps
     * the new speed only if a carriage return arrives within its short timeout. So: wait for the OK line itself, not a
     * prompt (waiting a second for a prompt that never comes let the STN fall back every time).
     */
    private suspend fun raiseBaud(l: UsbSerialLink) {
        while (replies.tryReceive().isSuccess) { }
        send(l, "STBR $BAUD_FAST\r")
        val ok = withTimeoutOrNull(500) {
            while (true) { val r = replies.receive(); if (r.equals("OK", true)) break; if (r == "?") return@withTimeoutOrNull false }
            true
        } == true
        if (!ok) { log("Kept 115200 baud (STBR refused)"); return }
        l.setBaud(BAUD_FAST)
        prompt = CompletableDeferred()
        send(l, "\r")
        if (withTimeoutOrNull(500) { prompt.await(); true } == true) { log("Link at 2 Mbaud"); return }
        delay(200)
        if (!sync(l, BAUD_DEFAULT)) throw IOException("Lost the OBDLink while changing speed")
        log("Kept 115200 baud: a busy bus may overflow the adapter")
    }

    private suspend fun command(l: UsbSerialLink, cmd: String, timeoutMs: Long): List<String> {
        while (replies.tryReceive().isSuccess) { }
        prompt = CompletableDeferred()
        send(l, "$cmd\r")
        withTimeoutOrNull(timeoutMs) { prompt.await() }
        val out = mutableListOf<String>()
        while (true) out += replies.tryReceive().getOrNull() ?: break
        return out.filter { it.isNotEmpty() && !it.equals(cmd, true) }
    }

    private suspend fun send(l: UsbSerialLink, text: String) = withContext(Dispatchers.IO) { l.write(text.toByteArray(Charsets.US_ASCII)) }

    private fun readLoop(l: UsbSerialLink, usb: UsbManager, dev: UsbDevice) {
        val buf = ByteArray(16 * 1024)
        val line = StringBuilder(64)
        var idleMs = 0
        try {
            while (scope?.isActive == true) {
                val n = l.read(buf, 100)
                if (n < 0) break
                if (n == 0) {
                    idleMs += 100
                    if (idleMs >= 1_000) {
                        idleMs = 0
                        if (usb.deviceList.values.none { it.deviceName == dev.deviceName }) break
                    }
                    continue
                }
                idleMs = 0
                val now = SystemClock.elapsedRealtime()
                for (i in 0 until n) {
                    when (val c = (buf[i].toInt() and 0xFF).toChar()) {
                        '\r', '\n' -> if (line.isNotEmpty()) { dispatch(line.toString(), now); line.setLength(0) }
                        '>' -> {
                            if (line.isNotEmpty()) { dispatch(line.toString(), now); line.setLength(0) }
                            prompt.complete(Unit)
                            if (monitoring) {
                                restarts++
                                if (restarts == 1 || restarts % 50 == 0) log("Monitor stopped by the adapter (restart $restarts): frames were lost")
                                try { l.write("STMA\r".toByteArray()) } catch (_: Exception) { break }
                            }
                        }
                        else -> if (line.length < 128) line.append(c)
                    }
                }
            }
        } finally {
            prompt.complete(Unit)
            onClosed?.invoke()
        }
    }

    private fun dispatch(text: String, atMs: Long) {
        val f = Analyzer.parseStnLine(text)
        val rf = replyFrames
        if (f != null && rf != null) synchronized(rf) { rf += f.second }
        else if (f != null) onFrame(f.first, f.second, atMs)
        else {
            if (text.trim().equals("BUFFER FULL", true)) log("Adapter buffer full: some frames lost")
            replies.trySend(text.trim())
        }
    }

    // ── Diagnostic reads (MODULES tab) ───────────────────────────────────────────

    /** Stops listening and sets MS-CAN ISO-TP (STP 53): the adapter does the flow control of multi-frame replies. */
    suspend fun enterDiagnostics() = diag.withLock {
        val l = link ?: throw IOException("Not connected")
        if (inDiagnostics) return@withLock
        monitoring = false
        prompt = CompletableDeferred(); send(l, "\r")
        withTimeoutOrNull(500) { prompt.await() }
        val p = command(l, "STP 53", 1_000)
        if (p.none { it.equals("OK", true) }) throw IOException("This adapter refused MS-CAN diagnostics (STP 53)")
        for (cmd in listOf("ATCAF1", "ATCFC1", "ATST19", "ATAT1")) command(l, cmd, 1_000)   // ATST19: 100 ms reply wait
        header = -1
        inDiagnostics = true
        log("Diagnostic reads on MS-CAN (listening paused)")
    }

    /** Back to silent listening. */
    suspend fun resumeMonitor() = diag.withLock {
        val l = link ?: return@withLock
        if (!inDiagnostics) return@withLock
        command(l, "STP 51", 1_000); command(l, "ATCAF0", 1_000); command(l, "ATCSM1", 1_000); command(l, "STFPC", 1_000)
        inDiagnostics = false
        prompt = CompletableDeferred(); monitoring = true
        send(l, "STMA\r")
        log("Listening to MS-CAN again")
    }

    /**
     * One diagnostic request to module [req] (reply on [Modules.responseId]); returns the reassembled UDS reply, or
     * null when nothing answered. Only call between [enterDiagnostics] and [resumeMonitor].
     */
    suspend fun request(req: Int, payload: ByteArray, timeoutMs: Long = 600): ByteArray? = diag.withLock {
        val l = link ?: throw IOException("Not connected")
        check(inDiagnostics) { "not in diagnostic mode" }
        if (header != req) {
            command(l, "ATSH%03X".format(req), 500)
            command(l, "ATCRA%03X".format(Modules.responseId(req)), 500)
            header = req
        }
        val frames = ArrayList<ByteArray>()
        replyFrames = frames
        try {
            command(l, Modules.hex(payload).replace(" ", "") + "1", timeoutMs)   // "1": return after one reply
        } finally { replyFrames = null }
        Modules.reassemble(synchronized(frames) { frames.toList() })
    }

    private suspend fun requestPermission(usb: UsbManager, dev: UsbDevice): Boolean {
        val answer = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == ACTION_PERMISSION) answer.complete(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName),
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            usb.requestPermission(dev, pi)
            return withTimeoutOrNull(60_000) { answer.await() } ?: false
        } finally {
            try { context.unregisterReceiver(receiver) } catch (_: Exception) { }
        }
    }

    companion object {
        private const val ACTION_PERMISSION = "com.openrs.mscansnoop.USB_PERMISSION"
        private const val BAUD_DEFAULT = 115_200
        private const val BAUD_FAST = 2_000_000
    }
}
