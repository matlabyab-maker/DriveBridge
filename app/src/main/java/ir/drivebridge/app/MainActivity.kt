package ir.drivebridge.app

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    private val cancelled = AtomicBoolean(false)
    private var sourceUri: Uri? = null
    private var destinationUri: Uri? = null
    private val selected = linkedSetOf<Uri>()
    private var entries: List<DocumentFile> = emptyList()
    private lateinit var root: LinearLayout
    private lateinit var sourceLabel: TextView
    private lateinit var destinationLabel: TextView
    private lateinit var usbStatusLabel: TextView
    private lateinit var usbDetailsLabel: TextView
    private lateinit var listing: LinearLayout
    private lateinit var status: TextView
    private lateinit var progress: ProgressBar
    private lateinit var transferButton: Button
    private var busy = false
    private var usbReceiverRegistered = false
    private val usbManager by lazy { getSystemService(Context.USB_SERVICE) as UsbManager }
    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    updateUsbStatus("حافظه/دستگاه USB متصل شد")
                    refreshUsbStatus()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    cancelled.set(true)
                    updateUsbStatus("اتصال USB قطع شد؛ عملیات جاری متوقف می‌شود")
                    refreshUsbStatus()
                }
            }
        }
    }

    companion object {
        private const val PICK_SOURCE = 101
        private const val PICK_DESTINATION = 102
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        sourceUri = savedInstanceState?.getString("source")?.let(Uri::parse)
        destinationUri = savedInstanceState?.getString("destination")?.let(Uri::parse)
        refreshLabels()
        refreshUsbStatus()
        loadSourceEntries()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        sourceUri?.let { outState.putString("source", it.toString()) }
        destinationUri?.let { outState.putString("destination", it.toString()) }
        super.onSaveInstanceState(outState)
    }

    private fun buildUi() {
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setBackgroundColor(0xFFF7F7F7.toInt())
        }
        val title = TextView(this).apply {
            text = "DriveBridge  |  مدیریت حافظه و انتقال"
            textSize = 20f
            setTextColor(0xFF222222.toInt())
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(12))
        }
        root.addView(title)
        sourceLabel = label("مبدأ: انتخاب نشده")
        destinationLabel = label("مقصد: انتخاب نشده")
        root.addView(sourceLabel)
        row(root,
            button("انتخاب مبدأ / هارد") { chooseTree(PICK_SOURCE) },
            button("انتخاب مقصد") { chooseTree(PICK_DESTINATION) })
        root.addView(destinationLabel)
        usbStatusLabel = label("USB: در حال بررسی…")
        root.addView(usbStatusLabel)
        root.addView(button("جزئیات اختیاری USB / کابل / OTG") {
            usbDetailsLabel.visibility = if (usbDetailsLabel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            refreshUsbDetails()
        })
        usbDetailsLabel = label("جزئیات فنی در صورت گزارش دستگاه نمایش داده می‌شود.").apply { visibility = View.GONE }
        root.addView(usbDetailsLabel)
        root.addView(button("بررسی دوباره اتصال USB") { refreshUsbStatus(); refreshUsbDetails() })
        row(root,
            button("به‌روزرسانی فهرست") { loadSourceEntries() },
            button("انتخاب همه") { selected.clear(); selected.addAll(entries.map { it.uri }); renderEntries() },
            button("لغو انتخاب") { selected.clear(); renderEntries() })
        val hint = label("برای انتخاب موارد، روی نام آن‌ها بزنید. پوشه‌ها به‌صورت بازگشتی منتقل می‌شوند.")
        root.addView(hint)
        val scroll = ScrollView(this)
        listing = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listing)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        root.addView(progress, LinearLayout.LayoutParams(-1, dp(8)))
        status = label("آماده")
        root.addView(status)
        transferButton = button("انتقال موارد انتخاب‌شده") { startTransfer() }
        root.addView(transferButton, LinearLayout.LayoutParams(-1, dp(52)))
        root.addView(button("توقف انتقال") { cancelled.set(true); status.text = "درخواست توقف ثبت شد…" })
        setContentView(root)
    }

    private fun label(textValue: String) = TextView(this).apply {
        text = textValue
        textSize = 14f
        setTextColor(0xFF333333.toInt())
        setPadding(dp(4), dp(8), dp(4), dp(8))
    }

    private fun button(textValue: String, action: () -> Unit) = Button(this).apply {
        text = textValue
        isAllCaps = false
        setOnClickListener { action() }
    }

    private fun row(parent: LinearLayout, vararg views: View) {
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        views.forEach { line.addView(it, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }) }
        parent.addView(line)
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun chooseTree(request: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        }
        startActivityForResult(intent, request)
    }

    @Deprecated("Deprecated by platform API; retained for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) return
        val uri = data?.data ?: return
        val flags = (data.flags and (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        try { contentResolver.takePersistableUriPermission(uri, flags) } catch (_: Exception) { }
        if (requestCode == PICK_SOURCE) {
            sourceUri = uri
            selected.clear()
            loadSourceEntries()
        } else if (requestCode == PICK_DESTINATION) destinationUri = uri
        refreshLabels()
    }

    override fun onResume() {
        super.onResume()
        if (!usbReceiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
                addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            }
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(usbReceiver, filter, Context.RECEIVER_EXPORTED)
            else registerReceiver(usbReceiver, filter)
            usbReceiverRegistered = true
        }
        refreshUsbStatus()
    }

    override fun onPause() {
        if (usbReceiverRegistered) {
            try { unregisterReceiver(usbReceiver) } catch (_: Exception) { }
            usbReceiverRegistered = false
        }
        super.onPause()
    }

    private fun updateUsbStatus(message: String) {
        if (::usbStatusLabel.isInitialized) runOnUiThread { usbStatusLabel.text = message }
    }

    private fun refreshUsbStatus() {
        if (!::usbStatusLabel.isInitialized) return
        val hasHost = packageManager.hasSystemFeature("android.hardware.usb.host")
        val devices = try { usbManager.deviceList.values.toList() } catch (_: Exception) { emptyList() }
        if (devices.isEmpty()) {
            usbStatusLabel.text = if (hasHost)
                "USB OTG: میزبان USB پشتیبانی می‌شود؛ دستگاهی از طریق UsbManager دیده نشد. انتخاب حافظه از ابزار اندروید همچنان آزاد است."
            else "USB OTG: پشتیبانی میزبان USB اعلام نشده؛ برنامه همچنان قابل استفاده است و انتخاب حافظه به قابلیت‌های گوشی بستگی دارد."
            refreshUsbDetails()
            return
        }
        usbStatusLabel.text = "${devices.size} دستگاه USB از طریق اطلاعات عمومی اندروید شناسایی شد. انتخاب حافظه از مسیر استاندارد اندروید انجام می‌شود؛ این تشخیص برای انتقال الزامی نیست."
        refreshUsbDetails()
    }

    private fun refreshUsbDetails() {
        if (!::usbDetailsLabel.isInitialized) return
        val host = packageManager.hasSystemFeature("android.hardware.usb.host")
        val devices = try { usbManager.deviceList.values.toList() } catch (_: Exception) { emptyList() }
        val lines = mutableListOf<String>()
        lines += "میزبانی USB در مشخصات گوشی: ${if (host) "پشتیبانی‌شده" else "اعلام‌نشده"}"
        lines += "تعداد دستگاه‌های USB قابل مشاهده برای UsbManager: ${devices.size}"
        devices.forEachIndexed { index, device ->
            val version = try { device.version } catch (_: Exception) { "نامشخص" }
            val versionText = when {
                version.startsWith("3") -> "USB 3.x در شناسه توصیفی دستگاه (نه سرعت قطعی لینک)"
                version.startsWith("2") -> "USB 2.0 در شناسه توصیفی دستگاه (نه سرعت قطعی لینک)"
                version == "نامشخص" -> "نسخه گزارش نشده"
                else -> "نسخه توصیفی: $version"
            }
            val massStorage = (0 until device.interfaceCount).any { i ->
                try { device.getInterface(i).interfaceClass == 8 } catch (_: Exception) { false }
            }
            val label = try {
                listOfNotNull(device.manufacturerName, device.productName).joinToString(" ").ifBlank { device.deviceName }
            } catch (_: Exception) { device.deviceName }
            lines += "${index + 1}) $label — $versionText — ${if (massStorage) "رابط Mass Storage گزارش شده" else "رابط Mass Storage گزارش نشده"}"
        }
        lines += "نوع سر فیزیکی کابل (USB-A / USB-C / Mini-USB / Micro-USB): از API عمومی اندروید به‌طور قابل اعتماد قابل تشخیص نیست."
        lines += "سرعت واقعی اتصال، توان برق هارد و کیفیت کابل: ممکن است توسط گوشی گزارش نشود؛ این موارد مانع بازشدن فایل‌منیجر یا انتخاب حافظه نمی‌شوند."
        lines += "اگر دستگاه در انتخاب‌گر حافظه اندروید نمایش داده شود، می‌توان آن را انتخاب کرد؛ حتی اگر جزئیات USB در این صفحه خالی باشد."
        usbDetailsLabel.text = lines.joinToString("\n")
    }

    private fun refreshLabels() {
        sourceLabel.text = "مبدأ: ${sourceUri?.let { displayTreeName(it) } ?: "انتخاب نشده"}"
        destinationLabel.text = "مقصد: ${destinationUri?.let { displayTreeName(it) } ?: "انتخاب نشده"}"
    }

    private fun displayTreeName(uri: Uri): String = try {
        DocumentFile.fromTreeUri(this, uri)?.name ?: uri.lastPathSegment ?: "حافظه انتخاب‌شده"
    } catch (_: Exception) { "حافظه انتخاب‌شده" }

    private fun loadSourceEntries() {
        val uri = sourceUri
        if (uri == null) { renderEntries(); return }
        status.text = "در حال خواندن فهرست مبدأ…"
        worker.execute {
            val found = try { DocumentFile.fromTreeUri(this, uri)?.listFiles()?.sortedWith(compareBy<DocumentFile> { !it.isDirectory }.thenBy { it.name?.lowercase() }) ?: emptyList() }
            catch (e: Exception) { runOnUiThread { status.text = "خطا در خواندن مبدأ: ${e.message}" }; emptyList() }
            runOnUiThread {
                entries = found
                selected.retainAll(found.map { it.uri }.toSet())
                renderEntries()
                status.text = "${found.size} مورد در مبدأ پیدا شد"
            }
        }
    }

    private fun renderEntries() {
        listing.removeAllViews()
        if (entries.isEmpty()) {
            listing.addView(label("محتوایی برای نمایش نیست. ابتدا مبدأ را انتخاب کنید."))
            return
        }
        entries.forEach { doc ->
            val name = doc.name ?: "بدون نام"
            val prefix = if (doc.isDirectory) "📁" else "📄"
            val checked = selected.contains(doc.uri)
            val line = TextView(this).apply {
                text = "${if (checked) "☑" else "□"}   $prefix  $name${if (doc.isDirectory) "/" else ""}"
                textSize = 16f
                setTextColor(0xFF222222.toInt())
                setPadding(dp(8), dp(13), dp(8), dp(13))
                setBackgroundColor(if (checked) 0xFFFFF1B8.toInt() else 0xFFFFFFFF.toInt())
                setOnClickListener {
                    if (selected.contains(doc.uri)) selected.remove(doc.uri) else selected.add(doc.uri)
                    renderEntries()
                }
            }
            listing.addView(line)
        }
    }

    private fun startTransfer() {
        if (busy) return
        val src = sourceUri
        val dst = destinationUri
        if (src == null || dst == null) { toast("ابتدا مبدأ و مقصد را انتخاب کنید"); return }
        if (src == dst) { toast("مبدأ و مقصد نمی‌توانند یکسان باشند"); return }
        val chosen = entries.filter { selected.contains(it.uri) }
        if (chosen.isEmpty()) { toast("حداقل یک فایل یا پوشه انتخاب کنید"); return }
        busy = true
        cancelled.set(false)
        transferButton.isEnabled = false
        progress.progress = 0
        status.text = "در حال آماده‌سازی انتقال…"
        worker.execute {
            var copied = 0L
            var total = 0L
            var completed = 0
            var errors = 0
            try {
                val destination = DocumentFile.fromTreeUri(this, dst) ?: error("مقصد در دسترس نیست")
                total = chosen.sumOf { treeSize(it) }
                for (item in chosen) {
                    if (cancelled.get()) break
                    try {
                        copyNode(item, destination, { delta ->
                            copied += delta
                            val pct = if (total > 0) ((copied * 100) / total).toInt().coerceIn(0, 100) else 0
                            runOnUiThread { progress.progress = pct; status.text = "انتقال: $pct٪  |  ${formatBytes(copied)} از ${formatBytes(total)}" }
                        })
                        completed++
                    } catch (e: Exception) {
                        errors++
                        runOnUiThread { status.text = "خطا در ${item.name}: ${e.message}" }
                    }
                }
            } catch (e: Exception) {
                errors++
                runOnUiThread { status.text = "خطای انتقال: ${e.message}" }
            }
            val wasCancelled = cancelled.get()
            runOnUiThread {
                busy = false
                transferButton.isEnabled = true
                progress.progress = if (!wasCancelled && errors == 0) 100 else progress.progress
                status.text = when {
                    wasCancelled -> "انتقال متوقف شد. موارد کامل‌شده: $completed"
                    errors > 0 -> "پایان با خطا. کامل: $completed | خطا: $errors"
                    else -> "انتقال با موفقیت تمام شد. موارد: $completed"
                }
                toast(status.text.toString())
                loadSourceEntries()
            }
        }
    }

    private fun treeSize(node: DocumentFile): Long {
        if (cancelled.get()) return 0L
        if (node.isFile) return node.length().coerceAtLeast(0L)
        return try { node.listFiles().sumOf { treeSize(it) } } catch (_: Exception) { 0L }
    }

    private fun copyNode(source: DocumentFile, targetFolder: DocumentFile, onBytes: (Long) -> Unit) {
        check(!cancelled.get()) { "لغو شد" }
        val safeName = uniqueName(targetFolder, source.name ?: "unnamed")
        if (source.isDirectory) {
            val newFolder = targetFolder.createDirectory(safeName) ?: error("ساخت پوشه مقصد ناموفق بود: $safeName")
            try {
                source.listFiles().forEach { child ->
                    check(!cancelled.get()) { "لغو شد" }
                    copyNode(child, newFolder, onBytes)
                }
            } catch (e: Exception) {
                try { newFolder.delete() } catch (_: Exception) { }
                throw e
            }
        } else {
            val mime = source.type ?: "application/octet-stream"
            val out = targetFolder.createFile(mime, safeName) ?: error("ساخت فایل مقصد ناموفق بود: $safeName")
            try {
                val inputStream = contentResolver.openInputStream(source.uri) ?: error("خواندن فایل ممکن نیست")
                inputStream.use { input ->
                    val outputStream = contentResolver.openOutputStream(out.uri, "w") ?: error("نوشتن روی مقصد ممکن نیست")
                    outputStream.use { output ->
                        val buffer = ByteArray(transferBufferSize())
                        while (true) {
                            check(!cancelled.get()) { "لغو شد" }
                            val n = input.read(buffer)
                            if (n < 0) break
                            output.write(buffer, 0, n)
                            onBytes(n.toLong())
                        }
                        output.flush()
                    }
                }
                val expected = source.length()
                val actual = out.length()
                if (expected > 0 && actual > 0 && expected != actual) {
                    out.delete()
                    error("بررسی حجم ناموفق بود: $safeName")
                }
            } catch (e: Exception) {
                try { out.delete() } catch (_: Exception) { }
                throw e
            }
        }
    }

    // SAF does not expose negotiated USB link speed. Do not require USB 2/3 metadata
    // or connector identification for transfers; use a conservative common buffer.
    private fun transferBufferSize(): Int = 256 * 1024

    private fun uniqueName(folder: DocumentFile, requested: String): String {
        if (folder.findFile(requested) == null) return requested
        val dot = requested.lastIndexOf('.')
        val base = if (dot > 0) requested.substring(0, dot) else requested
        val ext = if (dot > 0) requested.substring(dot) else ""
        var index = 1
        while (folder.findFile("$base ($index)$ext") != null) index++
        return "$base ($index)$ext"
    }

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024) return "%.1f KB".format(kb)
        val mb = kb / 1024.0
        if (mb < 1024) return "%.1f MB".format(mb)
        return "%.2f GB".format(mb / 1024.0)
    }

    private fun toast(message: String) = Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    override fun onDestroy() {
        worker.shutdownNow()
        super.onDestroy()
    }
}
