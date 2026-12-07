package com.openrs.dash.can

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.openrs.dash.diagnostics.DiagnosticLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * OBDLink EX (or another STN-chip adapter) on a USB OTG cable, presented to [SlcanConnection] as an SLCAN transport.
 *
 * The STN listens to HS-CAN in monitor mode (`STMA`, raw frames: `ATCAF0`) with hardware pass filters for the IDs [CanDecoder] decodes plus
 * the diagnostic range 0x700–0x7FF; each frame it prints becomes an SLCAN line ([StnText.frameToSlcan]). A diagnostic
 * request the app writes is queued: the worker stops monitoring, sends it with the STN's own ISO-TP handling (so the
 * reply arrives whole, as frames the app reassembles as usual), then starts monitoring again. Live frames are not seen
 * while a request runs, typically 30–100 ms per request.
 *
 * Not available on this adapter: the openRS_ firmware commands (drive mode, Launch Control, ESC, start-stop). They
 * belong to the MeatPi firmware; their lines are ignored here, so those controls stay locked as on stock WiCAN.
 */
class ObdLinkUsbTransport(private val context: Context) : SlcanTransport {

    override val label: String get() = "USB " + (link?.kind?.let { if (it == UsbSerialLink.Kind.FTDI) "FTDI" else "CDC" } ?: "OBDLink")
    override val stockFirmwareLabel: String get() = identity.ifBlank { "OBDLink (STN)" }
    override val kind: String get() = "usb"

    private val usb = context.getSystemService(UsbManager::class.java)
    @Volatile private var link: UsbSerialLink? = null
    @Volatile private var device: UsbDevice? = null
    @Volatile private var identity = ""
    @Volatile private var legacyFilters = false

    private var scope: CoroutineScope? = null
    /** SLCAN lines for [readLine]. Closed when the adapter goes away. */
    private val inbox = Channel<String>(8_192)
    /** Diagnostic requests waiting for the worker. */
    private val requests = Channel<StnText.Write.Request>(64)
    /** Non-frame lines (OK, ?, identity strings) while a command runs. */
    private val replies = Channel<String>(64)
    /** Signalled each time the STN prints its `>` prompt. */
    @Volatile private var prompt = CompletableDeferred<Unit>()

    // ── SlcanTransport ────────────────────────────────────────────────────────

    override suspend fun open() = withContext(Dispatchers.IO) {
        val manager = usb ?: throw IOException("USB host is not available on this phone")
        val dev = UsbSerialLink.findDevice(manager)
            ?: throw IOException("No OBDLink found: plug it in with a USB OTG cable")
        if (!manager.hasPermission(dev) && !requestPermission(manager, dev)) {
            throw IOException("USB permission for the OBDLink was not granted")
        }
        device = dev
        val l = UsbSerialLink.open(manager, dev, BAUD_DEFAULT)
        link = l
        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s
        s.launch { readLoop(l, manager, dev) }
        try {
            initialise(l)
        } catch (e: Exception) {
            close(); throw e
        }
        s.launch { worker(l) }
        Unit
    }

    override suspend fun readLine(): String? = inbox.receiveCatching().getOrNull()

    override suspend fun writeLine(frame: String) {
        when (val w = StnText.classifyWrite(frame)) {
            is StnText.Write.Request -> if (!requests.trySend(w).isSuccess) {
                DiagnosticLogger.event(EVENT, "request queue full: dropped 0x%03X".format(w.header))
            }
            is StnText.Write.Refused -> DiagnosticLogger.event(EVENT, "not sent: ${w.reason}")
            StnText.Write.FlowControl, StnText.Write.Ignored -> Unit
        }
    }

    override fun close() {
        // Leave the adapter out of monitor mode, so the next app (or the next connection) finds it at its prompt
        link?.let { try { it.write("\r".toByteArray()) } catch (_: Exception) { } }
        scope?.cancel(); scope = null
        link?.close(); link = null
        inbox.close(); requests.close(); replies.close()
    }

    // ── Set-up ────────────────────────────────────────────────────────────────

    private suspend fun initialise(l: UsbSerialLink) {
        // The STN may still be at the fast speed from an earlier session (it keeps STBR until reset or power-off)
        val synced = sync(l, BAUD_DEFAULT) || (l.kind == UsbSerialLink.Kind.FTDI && sync(l, BAUD_FAST))
        if (!synced) throw IOException("The OBDLink did not answer: is it plugged into the car and powered?")
        send(l, "ATZ\r")                       // full reset: back to its default speed
        l.setBaud(BAUD_DEFAULT)
        delay(1_200)
        if (!sync(l, BAUD_DEFAULT)) throw IOException("The OBDLink did not answer after reset")
        listOf("ATE0", "ATL0", "ATS1", "ATH1", "ATD0", "ATSP6", "ATCAF1", "ATAT1").forEach { cmd ->
            val r = command(l, cmd, 1_000)
            if (r.none { it.equals("OK", true) }) throw IOException("Adapter refused $cmd: ${r.joinToString(" ")}")
        }
        val sti = command(l, "STI", 1_000)
        identity = sti.firstOrNull { it.startsWith("STN", true) || it.contains("OBDLink", true) } ?: ""
        if (identity.isBlank()) {
            throw IOException("This adapter is not an OBDLink / STN chip (it answered: ${sti.joinToString(" ").take(40)})")
        }
        DiagnosticLogger.event(EVENT, "adapter: $identity over $label")
        if (l.kind == UsbSerialLink.Kind.FTDI) raiseBaud(l)
        setFilters(l)
        startMonitor(l)
    }

    /** At [baud]: a carriage return ends any monitor or command, and the STN answers with its prompt. */
    private suspend fun sync(l: UsbSerialLink, baud: Int): Boolean {
        l.setBaud(baud)
        delay(50)
        while (replies.tryReceive().isSuccess) { /* drop noise */ }
        prompt = CompletableDeferred()
        send(l, "\r")
        return awaitPrompt(500)
    }

    /**
     * STBR: the STN answers OK at the old speed and switches straight away, with no prompt at the old speed, then keeps
     * the new speed only if a carriage return arrives within its short timeout. So wait for the OK line itself: waiting
     * for a prompt that never comes made the STN fall back to 115200 every time.
     */
    private suspend fun raiseBaud(l: UsbSerialLink) {
        while (replies.tryReceive().isSuccess) { /* drop stale */ }
        send(l, "STBR $BAUD_FAST\r")
        val ok = withTimeoutOrNull(500) {
            while (true) {
                val r = replies.receive()
                if (r.equals("OK", true)) break
                if (r == "?") return@withTimeoutOrNull false
            }
            true
        } == true
        if (!ok) { DiagnosticLogger.event(EVENT, "kept $BAUD_DEFAULT baud (STBR refused)"); return }
        l.setBaud(BAUD_FAST)
        prompt = CompletableDeferred()
        send(l, "\r")
        if (awaitPrompt(500)) {
            DiagnosticLogger.event(EVENT, "link at $BAUD_FAST baud")
        } else {
            delay(200)
            if (!sync(l, BAUD_DEFAULT)) throw IOException("Lost the OBDLink while changing speed")
            DiagnosticLogger.event(EVENT, "kept $BAUD_DEFAULT baud (no answer at $BAUD_FAST)")
        }
    }

    private suspend fun setFilters(l: UsbSerialLink) {
        var r = command(l, StnText.clearPassFilters(), 1_000)
        if (r.any { it == "?" }) { legacyFilters = true; r = command(l, StnText.clearPassFilters(legacy = true), 1_000) }
        val ids = CanDecoder.KNOWN_IDS.sorted()
        for (id in ids) command(l, StnText.passFilter(id, legacy = legacyFilters), 500)
        command(l, StnText.passFilter(0x700, 0x700, legacy = legacyFilters), 500)   // every diagnostic reply
        DiagnosticLogger.event(EVENT, "pass filters: ${ids.size} IDs + 0x7xx" + if (legacyFilters) " (STFAP)" else "")
    }

    // ── Running ───────────────────────────────────────────────────────────────

    /** Raw frames while monitoring (CAF0: no ISO-TP formatting of broadcast frames), then STMA. */
    private suspend fun startMonitor(l: UsbSerialLink) {
        command(l, "ATCAF0", 500)
        prompt = CompletableDeferred()
        send(l, "STMA\r")
    }

    /** Any character ends STMA; the STN then prints its prompt. */
    private suspend fun stopMonitor(l: UsbSerialLink) {
        prompt = CompletableDeferred()
        send(l, "\r")
        if (!awaitPrompt(500)) DiagnosticLogger.event(EVENT, "monitor did not stop within 500 ms")
    }

    private suspend fun worker(l: UsbSerialLink) {
        var header = -1
        val s = scope ?: return
        while (s.isActive) {
            val first = requests.receiveCatching().getOrNull() ?: return
            try {
                stopMonitor(l)
                command(l, "ATCAF1", 500)   // requests: the STN does ISO-TP, flow control included
                var next: StnText.Write.Request? = first
                while (next != null) {
                    if (next.header != header) { command(l, StnText.headerCommand(next.header), 500); header = next.header }
                    val timeout = if (next.service == 0x19 || next.service == 0x14) 3_000L else 1_000L
                    command(l, StnText.requestCommand(next), timeout)
                    next = requests.tryReceive().getOrNull()
                }
                startMonitor(l)
            } catch (e: IOException) {
                DiagnosticLogger.event(EVENT, "request failed: ${e.message}")
                return
            }
        }
    }

    private suspend fun readLoop(l: UsbSerialLink, manager: UsbManager, dev: UsbDevice) {
        val buf = ByteArray(16 * 1024)
        val line = StringBuilder(64)
        var idleMs = 0
        val s = scope ?: return
        try {
            while (s.isActive) {
                val n = l.read(buf, 100)
                if (n < 0) break
                if (n == 0) {
                    idleMs += 100
                    if (idleMs >= 1_000) {
                        idleMs = 0
                        if (manager.deviceList.values.none { it.deviceName == dev.deviceName }) break   // unplugged
                    }
                    continue
                }
                idleMs = 0
                for (i in 0 until n) {
                    when (val c = (buf[i].toInt() and 0xFF).toChar()) {
                        '\r', '\n' -> { if (line.isNotEmpty()) { dispatch(line.toString()); line.setLength(0) } }
                        '>' -> { if (line.isNotEmpty()) { dispatch(line.toString()); line.setLength(0) }; prompt.complete(Unit) }
                        else -> if (line.length < 128) line.append(c)
                    }
                }
            }
        } finally {
            DiagnosticLogger.event(EVENT, "adapter link ended")
            inbox.close(); replies.close()
            prompt.complete(Unit)
        }
    }

    private fun dispatch(text: String) {
        val slcan = StnText.frameToSlcan(text)
        if (slcan != null) {
            if (!inbox.trySend(slcan).isSuccess) droppedFrames++
        } else {
            if (text.trim().equals("BUFFER FULL", true)) DiagnosticLogger.event(EVENT, "adapter buffer full: frames lost")
            replies.trySend(text.trim())
        }
    }
    @Volatile private var droppedFrames = 0

    // ── Command helpers ───────────────────────────────────────────────────────

    private suspend fun send(l: UsbSerialLink, text: String) = withContext(Dispatchers.IO) {
        l.write(text.toByteArray(Charsets.US_ASCII))
    }

    /** Sends [cmd] and returns the non-frame lines printed before the prompt (frames go to the app as usual). */
    private suspend fun command(l: UsbSerialLink, cmd: String, timeoutMs: Long): List<String> {
        while (replies.tryReceive().isSuccess) { /* drop stale */ }
        prompt = CompletableDeferred()
        send(l, "$cmd\r")
        awaitPrompt(timeoutMs)
        val out = mutableListOf<String>()
        while (true) out += replies.tryReceive().getOrNull() ?: break
        return out.filter { it.isNotEmpty() && !it.equals(cmd, true) }
    }

    private suspend fun awaitPrompt(timeoutMs: Long): Boolean =
        withTimeoutOrNull(timeoutMs) { prompt.await(); true } ?: false

    private suspend fun requestPermission(manager: UsbManager, dev: UsbDevice): Boolean {
        val answer = CompletableDeferred<Boolean>()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action == ACTION_PERMISSION) answer.complete(intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION_PERMISSION), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName), flags)
            manager.requestPermission(dev, pi)
            return withTimeoutOrNull(60_000) { answer.await() } ?: false
        } finally {
            try { context.unregisterReceiver(receiver) } catch (_: Exception) { }
        }
    }

    companion object {
        const val EVENT = "OBDLINK"
        private const val ACTION_PERMISSION = "com.openrs.dash.USB_PERMISSION"
        private const val BAUD_DEFAULT = 115_200
        private const val BAUD_FAST = 2_000_000

        /** True when an adapter this transport can drive is plugged in. */
        fun isAttached(context: Context): Boolean =
            context.getSystemService(UsbManager::class.java)?.let { UsbSerialLink.findDevice(it) } != null
    }
}
