package com.usbforge.app

import android.hardware.usb.*
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** USB Mass Storage (Bulk-Only) + SCSI, no root */
class UsbDisk(manager: UsbManager, device: UsbDevice) : AutoCloseable {
    private val intf = findInterface(device) ?: throw IOException("ليس جهاز تخزين")
    private val conn = manager.openDevice(device) ?: throw IOException("تعذر فتح الفلاشة")
    private val eps = (0 until intf.endpointCount).map { intf.getEndpoint(it) }
        .filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
    private val epIn = eps.first { it.direction == UsbConstants.USB_DIR_IN }
    private val epOut = eps.first { it.direction == UsbConstants.USB_DIR_OUT }
    private var tag = 0
    var blockSize = 512; private set
    var blocks = 0L; private set
    val size get() = blocks * blockSize

    companion object {
        fun findInterface(d: UsbDevice) = (0 until d.interfaceCount).map { d.getInterface(it) }
            .firstOrNull { it.interfaceClass == 8 && it.interfaceProtocol == 80 }
    }

    fun open() {
        if (!conn.claimInterface(intf, true)) throw IOException("تعذر حجز الفلاشة")
        conn.setInterface(intf)
        var ready = false
        for (i in 1..20) {
            if (command(ByteArray(6), null, 0, false)) { ready = true; break }
            command(byteArrayOf(3, 0, 0, 0, 18, 0), ByteArray(18), 18, true)
            Thread.sleep(300)
        }
        if (!ready) throw IOException("الفلاشة غير جاهزة")
        val cap = ByteArray(8)
        if (!command(ByteArray(10).also { it[0] = 0x25 }, cap, 8, true)) throw IOException("تعذر قراءة السعة")
        val b = ByteBuffer.wrap(cap)
        val last = b.int.toLong() and 0xffffffffL
        blockSize = b.int
        if (last == 0xffffffffL || blockSize !in listOf(512, 4096)) throw IOException("سعة غير مدعومة")
        blocks = last + 1
    }

    private fun move(ep: UsbEndpoint, data: ByteArray, len: Int) {
        var done = 0
        while (done < len) {
            val n = conn.bulkTransfer(ep, data, done, len - done, 30000)
            if (n <= 0) throw IOException("انقطع الاتصال بالفلاشة")
            done += n
        }
    }

    private fun command(cb: ByteArray, data: ByteArray?, len: Int, input: Boolean): Boolean {
        val w = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN)
        w.putInt(0x43425355).putInt(++tag).putInt(len)
        w.put((if (input) 0x80 else 0).toByte()).put(0).put(cb.size.toByte()).put(cb)
        move(epOut, w.array(), 31)
        if (data != null) {
            if (input) {
                // short reads are legal for REQUEST SENSE
                if (len <= 18) conn.bulkTransfer(epIn, data, len, 5000) else move(epIn, data, len)
            } else move(epOut, data, len)
        }
        val csw = ByteArray(13)
        move(epIn, csw, 13)
        return csw[12].toInt() == 0
    }

    private fun rw(op: Int, lba: Long, data: ByteArray, len: Int, input: Boolean) {
        val cb = ByteBuffer.allocate(10).put(op.toByte()).put(0).putInt(lba.toInt())
            .put(0).putShort((len / blockSize).toShort()).put(0).array()
        if (!command(cb, data, len, input)) throw IOException("خطأ عند القطاع $lba")
    }

    fun write(lba: Long, data: ByteArray, len: Int) = rw(0x2A, lba, data, len, false)
    fun read(lba: Long, data: ByteArray, len: Int) = rw(0x28, lba, data, len, true)
    fun flush() { command(ByteArray(10).also { it[0] = 0x35 }, null, 0, false) }
    override fun close() { conn.releaseInterface(intf); conn.close() }
}
