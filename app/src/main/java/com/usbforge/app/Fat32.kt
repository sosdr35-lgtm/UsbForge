package com.usbforge.app

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** MBR + one FAT32 partition starting at sector 2048 */
fun formatFat32(d: UsbDisk) {
    if (d.blockSize != 512) throw IOException("التهيئة تدعم قطاعات 512 فقط")
    val start = 2048L
    val total = minOf(d.blocks, 0xffffffffL) - start
    if (total < 70000) throw IOException("الفلاشة صغيرة جداً")
    val spc = when {
        total <= 532480 -> 1
        total <= 16777216 -> 8
        total <= 33554432 -> 16
        total <= 67108864 -> 32
        else -> 64
    }
    val div = (256L * spc + 2) / 2
    val fat = (total - 32 + div - 1) / div
    fun buf(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
    fun zero(lba: Long, count: Long) {
        val z = ByteArray(128 * 1024)
        var done = 0L
        while (done < count) {
            val n = minOf(256L, count - done).toInt()
            d.write(lba + done, z, n * 512)
            done += n
        }
    }
    fun put(lba: Long, b: ByteBuffer) = d.write(lba, b.array(), 512)
    val label = "USBFORGE   ".toByteArray()

    // wipe old MBR/GPT (both copies), reserved area, FATs and root
    zero(0, start)
    zero(d.blocks - 34, 34)
    zero(start, 32 + 2 * fat + spc)

    val boot = buf(512)
    boot.put(byteArrayOf(0xEB.toByte(), 0x58, 0x90.toByte())).put("MSWIN4.1".toByteArray())
    boot.putShort(11, 512).put(13, spc.toByte()).putShort(14, 32).put(16, 2).put(21, 0xF8.toByte())
    boot.putShort(24, 63).putShort(26, 255).putInt(28, start.toInt()).putInt(32, total.toInt())
    boot.putInt(36, fat.toInt()).putInt(44, 2).putShort(48, 1).putShort(50, 6)
    boot.put(64, 0x80.toByte()).put(66, 0x29).putInt(67, System.currentTimeMillis().toInt())
    boot.position(71); boot.put(label).put("FAT32   ".toByteArray())
    boot.putShort(510, 0xAA55.toShort())
    val fs = buf(512)
    fs.putInt(0, 0x41615252).putInt(484, 0x61417272).putInt(488, -1).putInt(492, -1).putInt(508, 0xAA550000.toInt())
    for (s in longArrayOf(0, 6)) { put(start + s, boot); put(start + s + 1, fs) }

    val table = buf(512)
    table.putInt(0x0FFFFFF8).putInt(0x0FFFFFFF).putInt(0x0FFFFFFF)
    put(start + 32, table); put(start + 32 + fat, table)
    val root = buf(512)
    root.put(label).put(8)
    put(start + 32 + 2 * fat, root)

    val mbr = buf(512)
    mbr.position(446)
    mbr.put(byteArrayOf(0, -2, -1, -1, 0x0C, -2, -1, -1)).putInt(start.toInt()).putInt(total.toInt())
    mbr.putShort(510, 0xAA55.toShort())
    put(0, mbr)
    d.flush()
}
