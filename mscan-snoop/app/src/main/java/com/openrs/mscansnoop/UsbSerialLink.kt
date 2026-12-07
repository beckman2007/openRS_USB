package com.openrs.mscansnoop

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.IOException

/**
 * A minimal USB serial port over Android's USB host API, for an OBDLink EX (and other STN adapters) on a USB OTG cable.
 *
 * Two kinds of chip are handled: FTDI (vendor 0x0403, the chip OBDLink's own driver package is for) and USB CDC-ACM
 * (a chip that presents itself as a standard serial class device). Nothing else is needed for an STN adapter: 8 data
 * bits, no parity, one stop bit, no flow control.
 *
 * Blocking calls: use from an IO thread.
 */
class UsbSerialLink private constructor(
    private val connection: UsbDeviceConnection,
    private val dataInterface: UsbInterface,
    private val controlInterface: UsbInterface?,
    private val inEp: UsbEndpoint,
    private val outEp: UsbEndpoint,
    val kind: Kind,
) {
    enum class Kind { FTDI, CDC }

    private val packetSize = inEp.maxPacketSize.coerceAtLeast(64)
    private val readBuf = ByteArray(packetSize * 16)
    private val writeLock = Any()
    @Volatile private var closed = false

    /** Sets the line speed. A CDC device that ignores it (native USB) still works. */
    fun setBaud(baud: Int) {
        when (kind) {
            Kind.FTDI -> {
                val (value, index) = ftdiBaudDivisor(baud)
                control(FTDI_OUT, FTDI_SET_BAUD, value, index)
            }
            Kind.CDC -> {
                val coding = byteArrayOf(
                    (baud and 0xFF).toByte(), (baud shr 8 and 0xFF).toByte(),
                    (baud shr 16 and 0xFF).toByte(), (baud shr 24 and 0xFF).toByte(),
                    0, 0, 8,   // 1 stop bit, no parity, 8 data bits
                )
                val r = connection.controlTransfer(CDC_OUT, CDC_SET_LINE_CODING, 0,
                    controlInterface?.id ?: dataInterface.id, coding, coding.size, TIMEOUT_MS)
                if (r < 0) throw IOException("USB: line coding refused")
            }
        }
    }

    /**
     * Reads what has arrived, up to [timeoutMs]. Returns the number of bytes copied into [dest] (0 on timeout), or -1
     * when the device is gone. FTDI's two status bytes at the start of every USB packet are removed here.
     */
    fun read(dest: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        val n = connection.bulkTransfer(inEp, readBuf, readBuf.size, timeoutMs)
        if (n < 0) return if (closed) -1 else 0   // timeout and disconnect look alike here: the caller checks [isAttached]
        if (kind == Kind.CDC) {
            val take = minOf(n, dest.size)
            System.arraycopy(readBuf, 0, dest, 0, take)
            return take
        }
        var out = 0
        var off = 0
        while (off < n) {
            val chunk = minOf(packetSize, n - off)
            val payload = chunk - 2
            if (payload > 0 && out + payload <= dest.size) {
                System.arraycopy(readBuf, off + 2, dest, out, payload)
                out += payload
            }
            off += chunk
        }
        return out
    }

    fun write(bytes: ByteArray) {
        synchronized(writeLock) {
            var off = 0
            while (off < bytes.size) {
                val len = minOf(bytes.size - off, outEp.maxPacketSize.coerceAtLeast(64))
                val chunk = if (off == 0 && len == bytes.size) bytes else bytes.copyOfRange(off, off + len)
                val r = connection.bulkTransfer(outEp, chunk, len, TIMEOUT_MS)
                if (r < 0) throw IOException("USB: write failed")
                off += r
            }
        }
    }

    fun close() {
        closed = true
        try { connection.releaseInterface(dataInterface) } catch (_: Exception) { }
        controlInterface?.let { try { connection.releaseInterface(it) } catch (_: Exception) { } }
        try { connection.close() } catch (_: Exception) { }
    }

    private fun control(type: Int, request: Int, value: Int, index: Int) {
        val r = connection.controlTransfer(type, request, value, index, null, 0, TIMEOUT_MS)
        if (r < 0) throw IOException("USB: control request $request refused")
    }

    companion object {
        const val FTDI_VENDOR = 0x0403
        private const val TIMEOUT_MS = 1_000

        private const val FTDI_OUT = 0x40
        private const val FTDI_RESET = 0
        private const val FTDI_MODEM_CTRL = 1
        private const val FTDI_FLOW_CTRL = 2
        private const val FTDI_SET_BAUD = 3
        private const val FTDI_SET_DATA = 4
        private const val FTDI_LATENCY = 9

        private const val CDC_OUT = 0x21
        private const val CDC_SET_LINE_CODING = 0x20
        private const val CDC_SET_CONTROL_LINE_STATE = 0x22

        /** The first attached device this class can drive, FTDI first. */
        fun findDevice(manager: UsbManager): UsbDevice? {
            val devices = manager.deviceList.values
            return devices.firstOrNull { it.vendorId == FTDI_VENDOR }
                ?: devices.firstOrNull { d -> (0 until d.interfaceCount).any { isCdcData(d.getInterface(it)) } }
        }

        private fun isCdcData(i: UsbInterface) =
            i.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA && bulkPair(i) != null

        private fun bulkPair(i: UsbInterface): Pair<UsbEndpoint, UsbEndpoint>? {
            var inEp: UsbEndpoint? = null; var outEp: UsbEndpoint? = null
            for (e in 0 until i.endpointCount) {
                val ep = i.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) inEp = inEp ?: ep else outEp = outEp ?: ep
            }
            return if (inEp != null && outEp != null) inEp to outEp else null
        }

        /** Opens [device] (permission must already be granted) and sets it to 8N1, no flow control, [baud]. */
        fun open(manager: UsbManager, device: UsbDevice, baud: Int): UsbSerialLink {
            val conn = manager.openDevice(device) ?: throw IOException("USB: could not open the adapter")
            try {
                val link = if (device.vendorId == FTDI_VENDOR) openFtdi(conn, device) else openCdc(conn, device)
                link.setBaud(baud)
                return link
            } catch (e: Exception) {
                conn.close(); throw e
            }
        }

        private fun openFtdi(conn: UsbDeviceConnection, device: UsbDevice): UsbSerialLink {
            val intf = device.getInterface(0)
            if (!conn.claimInterface(intf, true)) throw IOException("USB: adapter interface busy")
            val (inEp, outEp) = bulkPair(intf) ?: throw IOException("USB: no data endpoints")
            val link = UsbSerialLink(conn, intf, null, inEp, outEp, Kind.FTDI)
            link.control(FTDI_OUT, FTDI_RESET, 0, 0)
            link.control(FTDI_OUT, FTDI_SET_DATA, 8, 0)            // 8N1
            link.control(FTDI_OUT, FTDI_FLOW_CTRL, 0, 0)           // none
            link.control(FTDI_OUT, FTDI_MODEM_CTRL, 0x0303, 0)     // DTR + RTS on
            link.control(FTDI_OUT, FTDI_LATENCY, 1, 0)             // 1 ms: frames reach the app without a 16 ms batch
            return link
        }

        private fun openCdc(conn: UsbDeviceConnection, device: UsbDevice): UsbSerialLink {
            val all = (0 until device.interfaceCount).map { device.getInterface(it) }
            val data = all.first { isCdcData(it) }
            val control = all.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM }
            control?.let { if (!conn.claimInterface(it, true)) throw IOException("USB: adapter control interface busy") }
            if (!conn.claimInterface(data, true)) throw IOException("USB: adapter interface busy")
            val (inEp, outEp) = bulkPair(data)!!
            val link = UsbSerialLink(conn, data, control, inEp, outEp, Kind.CDC)
            conn.controlTransfer(CDC_OUT, CDC_SET_CONTROL_LINE_STATE, 0x03, control?.id ?: data.id, null, 0, TIMEOUT_MS)
            return link
        }

        /**
         * FTDI baud divisor (FT232R / FT231X / FT232BM: 3 MHz base clock, eighths encoded per FTDI AN232B-05) as the
         * (wValue, wIndex) of the set-baud request. 3 Mbaud and 2 Mbaud have their own codes.
         */
        fun ftdiBaudDivisor(baud: Int): Pair<Int, Int> {
            require(baud > 0)
            if (baud >= 2_900_000) return 0 to 0
            if (baud >= 1_900_000) return 1 to 0
            val eighths = ((3_000_000L * 8 + baud / 2) / baud).toInt()
            val integer = eighths shr 3
            val code = FRACTION_CODE[eighths and 7]
            require(integer <= 0x3FFF) { "baud too low" }
            return (integer or ((code and 3) shl 14)) to (code shr 2)
        }

        /** Sub-integer divisor code by eighths: 0, 1/8, 1/4, 3/8, 1/2, 5/8, 3/4, 7/8. */
        private val FRACTION_CODE = intArrayOf(0, 3, 2, 4, 1, 5, 6, 7)
    }
}
