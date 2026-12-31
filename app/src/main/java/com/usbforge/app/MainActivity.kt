package com.usbforge.app

import android.app.*
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.usb.*
import android.net.Uri
import android.os.*
import android.provider.OpenableColumns
import android.view.*
import android.widget.*
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

private const val CHUNK = 128 * 1024
private class Chunk(val data: ByteArray, val len: Int, val error: Exception? = null)

class MainActivity : Activity() {
    private var iso: Uri? = null
    private var isoName = ""
    private var isoSize = 0L
    private var hybrid = false
    @Volatile private var busy = false
    @Volatile private var cancel = false
    private lateinit var info: TextView
    private lateinit var status: TextView
    private lateinit var bar: ProgressBar
    private lateinit var verify: CheckBox
    private lateinit var pick: Button
    private lateinit var burn: Button

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        window.statusBarColor = Color.parseColor("#0B0F1A")
        showWelcome()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun page() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutDirection = View.LAYOUT_DIRECTION_RTL
        gravity = Gravity.CENTER
        setPadding(dp(24), dp(24), dp(24), dp(24))
        background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(Color.parseColor("#0B0F1A"), Color.parseColor("#1B1240")))
    }

    private fun LinearLayout.add(v: View) {
        addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
    }

    private fun label(t: String, sp: Float, c: String = "#E8ECF8") = TextView(this).apply {
        text = t; textSize = sp; gravity = Gravity.CENTER; setTextColor(Color.parseColor(c))
    }

    private fun button(t: String, a: String, b: String, run: () -> Unit) = Button(this).apply {
        text = t; textSize = 17f; isAllCaps = false; setTextColor(Color.WHITE)
        typeface = Typeface.DEFAULT_BOLD; minHeight = dp(56)
        background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
            intArrayOf(Color.parseColor(a), Color.parseColor(b))).apply { cornerRadius = dp(18).toFloat() }
        setOnClickListener { run() }
    }

    private fun showWelcome() {
        val p = page()
        val logo = ImageView(this).apply { setImageResource(R.drawable.icon); adjustViewBounds = true; maxHeight = dp(140) }
        p.add(logo)
        p.add(label("UsbForge", 40f).apply { typeface = Typeface.DEFAULT_BOLD })
        p.add(label("احرق أقلاع Linux من هاتفك مباشرة\nسرعة • تحقق • بدون روت", 16f, "#9AA6C8"))
        p.add(button("ابدأ الآن", "#FF5A1F", "#FF2E88") { showMain() })
        setContentView(p)
        p.alpha = 0f; p.animate().alpha(1f).setDuration(500).start()
    }

    private fun showMain() {
        val p = page()
        p.add(label("⚡ UsbForge", 28f))
        pick = button("① اختر ملف ISO", "#2563EB", "#7C3AED") {
            if (!busy) startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"), 1)
        }
        p.add(pick)
        info = label("لم يتم اختيار ملف", 14f, "#9AA6C8"); p.add(info)
        verify = CheckBox(this).apply { text = "تحقق من البيانات بعد الحرق"; isChecked = true; setTextColor(Color.WHITE) }
        p.add(verify)
        burn = button("② احرق على الفلاشة", "#FF5A1F", "#FF2E88") { if (busy) cancel = true else prepare() }
        p.add(burn)
        p.add(button("تهيئة FAT32", "#059669", "#0891B2") {
            if (!busy) withDisk("⚠️ سيتم مسح كل محتوى الفلاشة") { formatFat32(it); "✅ تمت التهيئة" }
        })
        p.add(button("نسخ الفلاشة إلى ملف", "#475569", "#334155") {
            if (!busy) startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE).setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, "usb-backup.img"), 2)
        })
        bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply { max = 1000 }
        p.add(bar)
        status = label("وصّل الفلاشة بوصلة OTG", 15f); p.add(status)
        setContentView(ScrollView(this).apply { isFillViewport = true; addView(p) })
    }

    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        val uri = data?.data ?: return
        if (res != RESULT_OK || busy) return
        if (req == 2) { backup(uri); return }
        try {
            contentResolver.query(uri, null, null, null, null)!!.use {
                it.moveToFirst()
                isoName = it.getString(it.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME))
                isoSize = it.getLong(it.getColumnIndexOrThrow(OpenableColumns.SIZE))
            }
            val head = ByteArray(512)
            open(uri).use { fill(it, head) }
            hybrid = head[510] == 0x55.toByte() && head[511] == 0xAA.toByte()
            iso = uri
            info.text = "$isoName\n${gb(isoSize)} — " +
                if (hybrid) "✅ صورة قابلة للإقلاع المباشر" else "⚠️ ليست ISOHybrid (مثل ويندوز): لن تقلع"
        } catch (e: Exception) { status.text = "تعذر قراءة الملف: ${e.message}" }
    }

    private fun gb(n: Long) = "%.2f GB".format(n / 1e9)

    private fun fill(input: InputStream, b: ByteArray): Int {
        var n = 0
        while (n < b.size) { val r = input.read(b, n, b.size - n); if (r < 0) break; n += r }
        return n
    }

    private fun open(uri: Uri): InputStream {
        val raw = contentResolver.openInputStream(uri)!!
        return if (isoName.endsWith(".gz", true)) java.util.zip.GZIPInputStream(raw, CHUNK) else raw
    }

    private fun prepare() {
        val uri = iso ?: run { status.text = "اختر ملف ISO أولاً"; return }
        val check = verify.isChecked
        withDisk("⚠️ سيتم مسح الفلاشة وحرق $isoName" + if (hybrid) "" else "\nتحذير: غالباً لن تقلع.") { flash(it, uri, check) }
    }

    private fun backup(uri: Uri) = withDisk("سيتم نسخ الفلاشة كاملة إلى الملف. تأكد من وجود مساحة كافية.") { d ->
        val buf = ByteArray(CHUNK)
        var pos = 0L
        val t = SystemClock.elapsedRealtime()
        contentResolver.openOutputStream(uri, "wt")!!.use { out ->
            while (pos < d.size && !cancel) {
                val n = minOf(CHUNK.toLong(), d.size - pos).toInt()
                d.read(pos / d.blockSize, buf, n)
                out.write(buf, 0, n); pos += n
                if (pos % (CHUNK * 32) == 0L) progress("جارٍ النسخ", pos, d.size, t)
            }
        }
        if (cancel) "⛔ أُوقف — ملف النسخة غير مكتمل" else "✅ تم حفظ النسخة"
    }

    private fun diagnose(usb: UsbManager): String {
        if (usb.deviceList.isEmpty())
            return "أندرويد لا يعرض أي جهاز USB للتطبيق.\nفعّل OTG من الإعدادات ثم انزع الفلاشة وأعد وصلها."
        return "لم أتعرف على الفلاشة. صوّر هذه الشاشة:\n" + usb.deviceList.values.joinToString("\n") { dev ->
            "${dev.productName} [${dev.vendorId}:${dev.productId}] " + (0 until dev.interfaceCount).joinToString(" ") {
                val i = dev.getInterface(it)
                "(${i.interfaceClass},${i.interfaceSubclass},${i.interfaceProtocol})"
            }
        }
    }

    private fun withDisk(message: String, action: (UsbDisk) -> String) {
        val usb = getSystemService(USB_SERVICE) as UsbManager
        val disks = usb.deviceList.values.filter { UsbDisk.findInterface(it) != null }
        if (disks.size != 1) { status.text = if (disks.isEmpty()) diagnose(usb) else "اترك فلاشة واحدة فقط"; return }
        val dev = disks[0]
        if (!usb.hasPermission(dev)) {
            usb.requestPermission(dev, PendingIntent.getBroadcast(this, 0,
                Intent("com.usbforge.USB").setPackage(packageName), PendingIntent.FLAG_IMMUTABLE))
            status.text = "اسمح بالوصول ثم أعد المحاولة"; return
        }
        AlertDialog.Builder(this).setTitle(dev.productName ?: "USB").setMessage(message)
            .setPositiveButton("متابعة") { _, _ ->
                busy = true; cancel = false
                burn.text = "إيقاف"; pick.isEnabled = false; bar.progress = 0
                status.text = "جارٍ العمل…"
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                thread {
                    val msg = try {
                        UsbDisk(usb, dev).use { d -> d.open(); action(d) }
                    } catch (e: Exception) { "❌ ${e.message}" }
                    runOnUiThread {
                        busy = false; status.text = msg
                        burn.text = "② احرق على الفلاشة"; pick.isEnabled = true
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    }
                }
            }.setNegativeButton("إلغاء", null).show()
    }

    private fun flash(d: UsbDisk, uri: Uri, check: Boolean): String {
        val gz = isoName.endsWith(".gz", true)
        if (!gz && isoSize > d.size) return "❌ الفلاشة أصغر من الملف"
        val queue = ArrayBlockingQueue<Chunk>(16)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val reader = thread {
            fun send(c: Chunk) { while (!stop.get() && !queue.offer(c, 200, TimeUnit.MILLISECONDS)) {} }
            try {
                open(uri).use { input ->
                    do {
                        val b = ByteArray(CHUNK); val n = fill(input, b); send(Chunk(b, n))
                    } while (n > 0 && !stop.get())
                }
            } catch (e: Exception) { send(Chunk(ByteArray(0), 0, e)) }
        }
        val sha = MessageDigest.getInstance("SHA-256")
        var done = 0L
        var t = SystemClock.elapsedRealtime()
        var last = 0L
        try {
            while (true) {
                if (cancel) return "⛔ تم الإيقاف — الفلاشة غير مكتملة"
                val c = queue.take()
                c.error?.let { throw it }
                if (c.len == 0) break
                if (done + c.len > d.size) return "❌ الفلاشة أصغر من الصورة"
                sha.update(c.data, 0, c.len)
                val padded = (c.len + d.blockSize - 1) / d.blockSize * d.blockSize
                d.write(done / d.blockSize, c.data, padded)
                done += c.len
                if (SystemClock.elapsedRealtime() - last > 400) { last = SystemClock.elapsedRealtime(); progress("جارٍ الحرق", done, if (gz) 0 else isoSize, t) }
            }
        } finally { stop.set(true); reader.join(1000) }
        if (!gz && done != isoSize) return "❌ لم يُقرأ الملف كاملاً"
        d.flush()
        val want = sha.digest()
        val hex = want.joinToString("") { "%02x".format(it) }
        if (check) {
            val buf = ByteArray(CHUNK)
            var pos = 0L
            t = SystemClock.elapsedRealtime()
            while (pos < done) {
                if (cancel) return "⛔ أُوقف التحقق"
                val n = minOf(CHUNK.toLong(), done - pos).toInt()
                d.read(pos / d.blockSize, buf, (n + d.blockSize - 1) / d.blockSize * d.blockSize)
                sha.update(buf, 0, n); pos += n
                if (SystemClock.elapsedRealtime() - last > 400) { last = SystemClock.elapsedRealtime(); progress("جارٍ التحقق", pos, done, t) }
            }
            if (!sha.digest().contentEquals(want)) return "❌ فشل التحقق: البيانات غير مطابقة"
        }
        runOnUiThread { bar.progress = 1000 }
        return "✅ تم بنجاح\nSHA-256:\n$hex"
    }

    private fun progress(what: String, done: Long, total: Long, t: Long) {
        val speed = done / 1e6 / ((SystemClock.elapsedRealtime() - t).coerceAtLeast(1) / 1000.0)
        val text = if (total > 0) {
            val left = ((total - done) / 1e6 / speed.coerceAtLeast(0.1)).toInt()
            "$what ${done * 100 / total}%\n" + "%.1f MB/s — متبقي %d:%02d".format(speed, left / 60, left % 60)
        } else "$what ${done / 1000000} MB\n" + "%.1f MB/s".format(speed)
        runOnUiThread {
            if (total > 0) bar.progress = (done * 1000 / total).toInt()
            status.text = text
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (busy) Toast.makeText(this, "أوقف الحرق أولاً", Toast.LENGTH_SHORT).show() else super.onBackPressed()
    }
}
