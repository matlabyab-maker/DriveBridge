package ir.drivebridge.app

import android.app.Activity
import android.app.AlertDialog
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
import android.widget.EditText
import android.text.InputType
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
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
    private var currentFolder: DocumentFile? = null
    private val folderStack = mutableListOf<DocumentFile>()
    private var currentPathLabel: TextView? = null
    private var topToolsRow: LinearLayout? = null
    private var bottomToolsRow: LinearLayout? = null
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
    // Default is safe non-overwrite. User can change this in Tools.
    private var conflictMode: String = "rename"
    private var showHiddenFiles: Boolean = false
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
        currentFolder = sourceUri?.let { DocumentFile.fromTreeUri(this, it) }
        savedInstanceState?.getString("currentFolder")?.let { saved ->
            currentFolder = DocumentFile.fromTreeUri(this, sourceUri ?: Uri.parse(saved))
                ?.let { rootDoc -> findDocumentForUri(rootDoc, Uri.parse(saved)) } ?: currentFolder
        }
        folderStack.clear()
        currentFolder?.let { folderStack.add(it) }
        refreshLabels()
        refreshUsbStatus()
        loadSourceEntries()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        sourceUri?.let { outState.putString("source", it.toString()) }
        destinationUri?.let { outState.putString("destination", it.toString()) }
        currentFolder?.uri?.let { outState.putString("currentFolder", it.toString()) }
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
        topToolsRow = toolbarRow(
            toolButton("کپی") { startTransfer() },
            toolButton("حذف", 0xFFFFDADA.toInt()) { deleteSelected() },
            toolButton("Tools") { showTools() },
            toolButton("جستجو") { showSearch() }
        )
        root.addView(topToolsRow)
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
        val hint = label("برای بازکردن پوشه لمس کنید؛ برای انتخاب، انگشت را نگه دارید.")
        root.addView(hint)
        currentPathLabel = label("مسیر: ریشه مبدأ")
        root.addView(currentPathLabel)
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
        bottomToolsRow = toolbarRow(
            toolButton("تغییرنام") { renameSelected() },
            toolButton("پوشه جدید") { createFolder() },
            toolButton("بازگشت") { navigateUp() },
            toolButton("تازه‌سازی") { loadSourceEntries() },
            toolButton("Tools") { showTools() }
        )
        val bottomToolsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(bottomToolsRow)
        }
        root.addView(bottomToolsScroll)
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

    private fun toolButton(caption: String, color: Int? = null, action: () -> Unit) = Button(this).apply {
        text = caption
        isAllCaps = false
        textSize = 12f
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(2), 0, dp(2), 0)
        color?.let { setBackgroundColor(it) }
        setOnClickListener { action() }
    }

    private fun toolbarRow(vararg buttons: Button): LinearLayout {
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.forEach { b ->
            line.addView(b, LinearLayout.LayoutParams(dp(80), dp(45)).apply {
                setMargins(dp(2), dp(2), dp(2), dp(2))
            })
        }
        return line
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
            currentFolder = DocumentFile.fromTreeUri(this, uri)
            folderStack.clear()
            currentFolder?.let { folderStack.add(it) }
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
        val folder = currentFolder ?: sourceUri?.let { DocumentFile.fromTreeUri(this, it) }
        if (folder == null) { renderEntries(); return }
        currentFolder = folder
        if (folderStack.isEmpty() || folderStack.last().uri != folder.uri) {
            folderStack.clear()
            folderStack.add(folder)
        }
        currentPathLabel?.text = "مسیر: " + folderStack.joinToString(" / ") { it.name ?: "ریشه" }
        status.text = "در حال خواندن فهرست…"
        worker.execute {
            val found = try {
                folder.listFiles()
                    ?.filter { showHiddenFiles || !(it.name ?: "").startsWith(".") }
                    ?.sortedWith(compareBy<DocumentFile> { !it.isDirectory }.thenBy { it.name?.lowercase() })
                    ?: emptyList()
            }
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
                    if (doc.isDirectory) {
                        currentFolder = doc
                        if (folderStack.isEmpty() || folderStack.last().uri != doc.uri) folderStack.add(doc)
                        selected.clear()
                        loadSourceEntries()
                    } else {
                        if (selected.contains(doc.uri)) selected.remove(doc.uri) else selected.add(doc.uri)
                        renderEntries()
                    }
                }
                setOnLongClickListener {
                    if (selected.contains(doc.uri)) selected.remove(doc.uri) else selected.add(doc.uri)
                    renderEntries()
                    true
                }
            }
            listing.addView(line)
        }
    }

    private fun navigateUp() {
        val current = currentFolder ?: return
        val rootDoc = sourceUri?.let { DocumentFile.fromTreeUri(this, it) } ?: return
        if (current.uri == rootDoc.uri) return
        if (folderStack.size > 1 && folderStack.last().uri == current.uri) {
            folderStack.removeAt(folderStack.lastIndex)
            currentFolder = folderStack.last()
        } else {
            currentFolder = current.parentFile ?: rootDoc
            folderStack.clear()
            folderStack.add(currentFolder!!)
        }
        selected.clear()
        loadSourceEntries()
    }

    private fun findDocumentForUri(rootDoc: DocumentFile, uri: Uri): DocumentFile? {
        if (rootDoc.uri == uri) return rootDoc
        return try {
            rootDoc.listFiles().firstNotNullOfOrNull { child ->
                if (child.uri == uri) child else if (child.isDirectory) findDocumentForUri(child, uri) else null
            }
        } catch (_: Exception) { null }
    }

    private fun deleteSelected() {
        val chosen = entries.filter { selected.contains(it.uri) }
        if (chosen.isEmpty()) { toast("ابتدا موردی را انتخاب کنید"); return }
        AlertDialog.Builder(this).setTitle("حذف موارد")
            .setMessage("${chosen.size} مورد انتخاب شده حذف شود؟")
            .setNegativeButton("انصراف", null)
            .setPositiveButton("حذف") { _, _ ->
                worker.execute {
                    var ok = 0; var fail = 0
                    chosen.forEach { if (it.delete()) ok++ else fail++ }
                    runOnUiThread { selected.clear(); status.text = "حذف‌شده: $ok | ناموفق: $fail"; loadSourceEntries() }
                }
            }.show()
    }

    private fun renameSelected() {
        val chosen = entries.filter { selected.contains(it.uri) }
        if (chosen.size != 1) { toast("برای تغییر نام دقیقاً یک مورد انتخاب کنید"); return }
        val item = chosen.first()
        val input = EditText(this).apply { setText(item.name ?: ""); setSelection(text.length) }
        AlertDialog.Builder(this).setTitle("تغییر نام")
            .setView(input).setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره") { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty()) {
                    val renamed = item.renameTo(newName)
                    toast(if (renamed) "نام تغییر کرد" else "تغییر نام توسط ارائه‌دهنده حافظه پشتیبانی نشد")
                    selected.clear(); loadSourceEntries()
                }
            }.show()
    }

    private fun createFolder() {
        val input = EditText(this).apply { hint = "نام پوشه" }
        AlertDialog.Builder(this).setTitle("ساخت پوشه جدید")
            .setView(input).setNegativeButton("انصراف", null)
            .setPositiveButton("ساخت") { _, _ ->
                val name = input.text.toString().trim()
                val folder = currentFolder
                if (name.isNotEmpty() && folder != null) {
                    val created = folder.createDirectory(name)
                    toast(if (created != null) "پوشه ساخته شد" else "ساخت پوشه ناموفق بود")
                    loadSourceEntries()
                }
            }.show()
    }

    private fun showTools() {
        val options = arrayOf("مخفی‌کردن نوار بالایی", "مخفی‌کردن نوار پایینی", "نمایش هر دو نوار", "نمایش فایل‌های مخفی / پنهان‌کردن آن‌ها", "جستجوی عمومی", "جستجو در پوشه فعلی و زیرشاخه‌های آن", "تنظیم رفتار فایل همنام هنگام کپی")
        AlertDialog.Builder(this).setTitle("Tools")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> topToolsRow?.visibility = View.GONE
                    1 -> bottomToolsRow?.visibility = View.GONE
                    2 -> { topToolsRow?.visibility = View.VISIBLE; bottomToolsRow?.visibility = View.VISIBLE }
                    3 -> { showHiddenFiles = !showHiddenFiles; loadSourceEntries(); toast(if (showHiddenFiles) "فایل‌های مخفی نمایش داده می‌شوند" else "فایل‌های مخفی پنهان شدند") }
                    4 -> showSearch(global = true)
                    5 -> showSearch(global = false)
                    6 -> chooseConflictMode()
                }
            }.show()
    }

    private fun chooseConflictMode() {
        val choices = arrayOf("تغییر نام خودکار (ایمن)", "جایگزینی فایل/پوشه موجود", "ردکردن مورد همنام")
        val checked = when (conflictMode) { "replace" -> 1; "skip" -> 2; else -> 0 }
        AlertDialog.Builder(this).setTitle("رفتار هنگام وجود نام تکراری")
            .setSingleChoiceItems(choices, checked) { dialog, which ->
                conflictMode = when (which) { 1 -> "replace"; 2 -> "skip"; else -> "rename" }
                dialog.dismiss()
                toast("تنظیم رفتار فایل همنام ذخیره شد")
            }.setNegativeButton("انصراف", null).show()
    }

    private fun showSearch(global: Boolean? = null) {
        val input = EditText(this).apply {
            hint = "نام فایل یا پوشه"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val scopes = arrayOf("جستجوی عمومی در کل مبدأ", "جستجو در پوشه فعلی و زیرشاخه‌ها")
        AlertDialog.Builder(this).setTitle("جستجو")
            .setView(input)
            .setItems(scopes) { _, which ->
                val query = input.text.toString().trim()
                if (query.isEmpty()) { toast("عبارت جستجو را وارد کنید"); return@setItems }
                val start = if (which == 0) sourceUri?.let { DocumentFile.fromTreeUri(this, it) } else currentFolder
                if (start == null) { toast("ابتدا مبدأ را انتخاب کنید"); return@setItems }
                status.text = "در حال جستجو…"
                cancelled.set(false)
                worker.execute {
                    val matches = mutableListOf<DocumentFile>()
                    fun scan(folder: DocumentFile, depth: Int) {
                        if (cancelled.get() || depth > 40 || matches.size >= 5000) return
                        try {
                            folder.listFiles().forEach { child ->
                                if (cancelled.get() || matches.size >= 5000) return@forEach
                                val name = child.name ?: ""
                                if ((showHiddenFiles || !name.startsWith(".")) && name.contains(query, ignoreCase = true)) matches += child
                                if (child.isDirectory) scan(child, depth + 1)
                            }
                        } catch (_: Exception) { }
                    }
                    scan(start, 0)
                    runOnUiThread {
                        entries = matches
                        selected.clear()
                        renderEntries()
                        status.text = "${matches.size} نتیجه برای «$query»"
                        currentPathLabel?.text = if (which == 0) "نتایج جستجوی عمومی" else "نتایج جستجوی زیرشاخه"
                    }
                }
            }
            .setNegativeButton("انصراف", null).show()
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
        val requestedName = source.name ?: "unnamed"
        val existing = targetFolder.findFile(requestedName)
        val safeName = if (existing == null) requestedName else when (conflictMode) {
            "replace" -> {
                if (!existing.delete()) error("جایگزینی مورد همنام ممکن نشد: $requestedName")
                requestedName
            }
            "skip" -> error("مورد همنام رد شد: $requestedName")
            else -> uniqueName(targetFolder, requestedName)
        }
        if (source.isDirectory) {
            val newFolder = targetFolder.createDirectory(safeName) ?: error("ساخت پوشه مقصد ناموفق بود: $safeName")
            // Keep already-copied children if a later child fails or the USB drive
            // disconnects. Deleting the whole destination folder here could erase
            // successfully transferred data. The incomplete folder is reported as
            // a failed item and can be inspected before retrying.
            source.listFiles().forEach { child ->
                check(!cancelled.get()) { "لغو شد" }
                copyNode(child, newFolder, onBytes)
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

    // SAF does not expose negotiated USB link speed. Use a larger streaming buffer
    // to reduce per-read/write overhead on external HDDs (including the reported
    // Toshiba USB Mass Storage drive). This is a software tuning choice, not a
    // claim that the physical link negotiated USB 3.x. No USB metadata is required.
    private fun transferBufferSize(): Int = 1024 * 1024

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
