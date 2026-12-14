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
import android.os.Environment
import android.os.StatFs
import android.provider.Settings
import android.provider.DocumentsContract
import android.view.Gravity
import android.view.View
import android.view.animation.AlphaAnimation
import android.view.animation.LinearInterpolator
import android.widget.Button
import android.widget.ImageView
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.widget.EditText
import android.widget.FrameLayout
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.documentfile.provider.DocumentFile
import java.util.concurrent.Executors
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : Activity() {
    private val worker = Executors.newSingleThreadExecutor()
    // Directory navigation has its own pool: long transfers or SAF calls must
    // never queue folder opening behind the transfer executor.
    private val navigationWorker = Executors.newFixedThreadPool(3)
    private val navigationGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val folderListingCache = object : LinkedHashMap<String, List<DocumentFile>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<DocumentFile>>?): Boolean = size > 64
    }
    private val folderCacheLock = Any()
    // Independent pool keeps image decoding and icon analysis off the UI thread
    // without blocking directory reads and file transfers.
    private val previewWorker = Executors.newFixedThreadPool(2)
    private val folderGlyphCache = ConcurrentHashMap<String, String>()
    private val navigationPrefs by lazy { getSharedPreferences("drivebridge_navigation", MODE_PRIVATE) }
    private val thumbnailLoading = ConcurrentHashMap.newKeySet<String>()
    private val pageSize = 80
    private var displayLimit = pageSize
    private val cancelled = AtomicBoolean(false)
    private var sourceUri: Uri? = null
    private var destinationUri: Uri? = null
    private val selected = linkedSetOf<Uri>()
    private var entries: List<DocumentFile> = emptyList()
    private var currentFolder: DocumentFile? = null
    private val folderStack = mutableListOf<DocumentFile>()
    private var currentPathLabel: TextView? = null
    private var storageInfoLabel: TextView? = null
    private var storageBar: ProgressBar? = null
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
    private var gridView: Boolean = true
    private var showingRecent: Boolean = false
    // 0 disables age grouping; otherwise entries are grouped into minute-sized age ranges.
    private var groupingIntervalMinutes: Int = 0
    private var transferAsMove: Boolean = false
    private var favorites: MutableSet<String> = linkedSetOf()
    private var sortMode: String = "name"
    private var activeTagFilter: String = ""
    private val folderStylePrefs by lazy { getSharedPreferences("folder_styles", MODE_PRIVATE) }
    private val customTagPrefs by lazy { getSharedPreferences("custom_file_tags", MODE_PRIVATE) }
    private val thumbnailCache = object : LruCache<String, Bitmap>(8 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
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
                    updateUsbStatus("اتصال USB قطع شد؛ عملیات در انتظار اتصال مجدد می‌ماند")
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
        installCrashDiagnostics()
        try {
            buildUi()
            // Keep the user's chosen storage tree across process/app restarts.
            sourceUri = savedInstanceState?.getString("source")?.let(Uri::parse)
                ?: navigationPrefs.getString("source", null)?.let(Uri::parse)
            destinationUri = savedInstanceState?.getString("destination")?.let(Uri::parse)
                ?: navigationPrefs.getString("destination", null)?.let(Uri::parse)
            currentFolder = sourceUri?.let { DocumentFile.fromTreeUri(this, it) }
            val savedCurrentFolder = savedInstanceState?.getString("currentFolder")
                ?: navigationPrefs.getString("currentFolder", null)
            savedCurrentFolder?.let { saved ->
                currentFolder = sourceUri?.let { DocumentFile.fromTreeUri(this, it) }
                    ?.let { rootDoc -> findDocumentForUri(rootDoc, Uri.parse(saved)) } ?: currentFolder
            }
            folderStack.clear()
            currentFolder?.let { folderStack.add(it) }
            refreshLabels()
            refreshUsbStatus()
            refreshStorageCapacity()
            if (sourceUri == null) {
                status.text = "برای نمایش حافظه داخلی، یک‌بار ریشه حافظه دستگاه را در انتخاب‌گر اندروید تأیید کنید."
                chooseTree(PICK_SOURCE)
            } else {
                loadSourceEntries()
            }
        } catch (error: Throwable) {
            recordStartupFailure("onCreate", error)
            showStartupRecovery(error)
        }
    }

    private fun installCrashDiagnostics() {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                openFileOutput("drivebridge-crash.txt", MODE_PRIVATE).bufferedWriter().use {
                    it.appendLine("Thread: ${thread.name}")
                    it.appendLine(android.util.Log.getStackTraceString(error))
                }
            } catch (_: Exception) { }
            previous?.uncaughtException(thread, error)
        }
    }

    private fun recordStartupFailure(stage: String, error: Throwable) {
        try {
            openFileOutput("drivebridge-startup-error.txt", MODE_PRIVATE).bufferedWriter().use {
                it.appendLine("Stage: $stage")
                it.appendLine(android.util.Log.getStackTraceString(error))
            }
        } catch (_: Exception) { }
        android.util.Log.e("DriveBridge", "Startup failure at $stage", error)
    }

    private fun showStartupRecovery(error: Throwable) {
        val message = "Startup problem: ${error.javaClass.simpleName}. Open Tools > Export Debug Log."
        try {
            val fallback = TextView(this).apply {
                text = message
                textSize = 16f
                setPadding(dp(20), dp(24), dp(20), dp(24))
            }
            setContentView(fallback)
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        } catch (_: Exception) {
            Toast.makeText(this, "DriveBridge could not start. Diagnostic log saved.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        sourceUri?.let { outState.putString("source", it.toString()) }
        destinationUri?.let { outState.putString("destination", it.toString()) }
        currentFolder?.uri?.let { outState.putString("currentFolder", it.toString()) }
        super.onSaveInstanceState(outState)
    }

    private fun buildUi() {
        // Full-screen workspace: fixed top and bottom toolbars, with the
        // repository/file pane taking every remaining pixel between them.
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, 0)
            setBackgroundColor(0xFFFFF5F8.toInt())
        }

        topToolsRow = toolbarRow(
            toolButton("Copy") { startTransfer() },
            toolButton("Move") { startMove() },
            toolButton("Delete", 0xFFFFDADA.toInt()) { deleteSelected() },
            toolButton("Select Source") { chooseTree(PICK_SOURCE) },
            toolButton("Select Destination") { chooseTree(PICK_DESTINATION) },
            toolButton("USB Details") {
                if (::usbDetailsLabel.isInitialized) {
                    usbDetailsLabel.visibility =
                        if (usbDetailsLabel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    refreshUsbDetails()
                } else {
                    refreshUsbStatus()
                    refreshUsbDetails()
                    toast("USB status refreshed")
                }
            },
            toolButton("Select All") {
                selected.clear()
                selected.addAll(entries.map { it.uri })
                renderEntries()
            },
            toolButton("Clear Selection") {
                selected.clear()
                renderEntries()
            },
            toolButton("Grid View") {
                gridView = true
                renderEntries()
                status.text = "Grid view enabled"
            },
            toolButton("List View") {
                gridView = false
                renderEntries()
                status.text = "List view enabled"
            },
            toolButton("Search") { showSearch() },
            toolButton("Tools") { showTools() }
        )

        val topScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            setBackgroundColor(0xFFFFE8EF.toInt())
            addView(topToolsRow)
        }
        root.addView(topScroll, LinearLayout.LayoutParams(-1, dp(50)))

        // The center workspace is the only expanding area on the screen.
        val workspace = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(3), dp(4), dp(3))
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
        }

        currentPathLabel = TextView(this).apply {
            text = "Repository / Select a source"
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setTextColor(0xFF4D3941.toInt())
            setPadding(dp(8), dp(5), dp(8), dp(5))
            setBackgroundColor(0xFFFFEDF3.toInt())
        }
        workspace.addView(currentPathLabel, LinearLayout.LayoutParams(-1, dp(30)))

        // Internal-device storage card, modeled on the supplied file-manager reference.
        val storageCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = roundedBackground(0xFFFFFFFF.toInt(), 0x22000000, 9)
        }
        storageInfoLabel = TextView(this).apply {
            textSize = 11f
            setTextColor(0xFF444444.toInt())
            maxLines = 1
        }
        storageCard.addView(storageInfoLabel, LinearLayout.LayoutParams(-1, dp(20)))
        storageBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            progressTintList = android.content.res.ColorStateList.valueOf(0xFF0AAEAA.toInt())
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(0xFFE8E8E8.toInt())
        }
        storageCard.addView(storageBar, LinearLayout.LayoutParams(-1, dp(7)))
        workspace.addView(storageCard, LinearLayout.LayoutParams(-1, dp(48)).apply {
            setMargins(dp(2), dp(3), dp(2), dp(4))
        })

        usbStatusLabel = TextView(this).apply {
            text = "USB: Checking..."
            textSize = 11f
            setTextColor(0xFF555555.toInt())
            setPadding(dp(8), dp(2), dp(8), dp(2))
            maxLines = 1
        }
        workspace.addView(usbStatusLabel, LinearLayout.LayoutParams(-1, dp(22)))

        usbDetailsLabel = label("USB device details are shown when available.").apply {
            visibility = View.GONE
        }

        val contentFrame = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            background = roundedBackground(0xFFFFF0F5.toInt(), 0x55A66B4F, 8)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            isVerticalScrollBarEnabled = true
        }
        listing = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(4), dp(4), dp(4), dp(4))
        }
        scroll.addView(listing, FrameLayout.LayoutParams(-1, -2))
        contentFrame.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        workspace.addView(contentFrame, LinearLayout.LayoutParams(-1, 0, 1f))

        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        workspace.addView(progress, LinearLayout.LayoutParams(-1, dp(4)))

        status = TextView(this).apply {
            text = "Ready"
            textSize = 11f
            setTextColor(0xFF5A4650.toInt())
            setPadding(dp(8), dp(3), dp(8), dp(3))
            maxLines = 1
            setBackgroundColor(0xFFFFEDF3.toInt())
        }
        workspace.addView(status, LinearLayout.LayoutParams(-1, dp(24)))
        root.addView(workspace, LinearLayout.LayoutParams(-1, 0, 1f))

        bottomToolsRow = toolbarRow(
            toolButton("Back") { navigateUp() },
            toolButton("Refresh") { invalidateFolderCache(currentFolder?.uri); loadSourceEntries(forceRefresh = true) },
            toolButton("Rename") { renameSelected() },
            toolButton("New Folder") { createFolder() },
            toolButton("Favorites") { showFavorites() },
            toolButton("Recent") { showRecent() },
            toolButton("Last Project") { openLatestProject() },
            toolButton("Last Modified") { showRecent() },
            toolButton("Stop Transfer") {
                cancelled.set(true)
                status.text = "Stop requested..."
            }
        )
        val bottomScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            setBackgroundColor(0xFFFFE8EF.toInt())
            addView(bottomToolsRow)
        }
        root.addView(bottomScroll, LinearLayout.LayoutParams(-1, dp(50)))

        transferButton = toolButton("Transfer Selected") { startTransfer() }
        // Keep the legacy field initialized; transfer is available in the top toolbar.
        setContentView(root)
    }

    private fun label(textValue: String) = TextView(this).apply {
        text = textValue
        textSize = 14f
        setTextColor(0xFF333333.toInt())
        setPadding(dp(4), dp(7), dp(4), dp(7))
    }

    private fun button(textValue: String, action: () -> Unit) = Button(this).apply {
        text = textValue
        isAllCaps = false
        background = pressedButtonBackground()
        setTextColor(0xFF382B2B.toInt())
        setOnClickListener { action() }
    }

    private fun row(parent: LinearLayout, vararg views: View) {
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        views.forEach { line.addView(it, LinearLayout.LayoutParams(0, dp(48), 1f).apply { setMargins(dp(2), dp(2), dp(2), dp(2)) }) }
        parent.addView(line)
    }

    private fun toolButton(caption: String, color: Int? = null, action: () -> Unit) = Button(this).apply {
        text = if (caption.contains("آخرین‌ها")) SpannableString(caption).apply {
            setSpan(ForegroundColorSpan(0xFFFF8C00.toInt()), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        } else caption
        isAllCaps = false
        textSize = 12f
        minWidth = 0
        minimumWidth = 0
        setPadding(dp(2), 0, dp(2), 0)
        background = pressedButtonBackground(color ?: 0xFFFFF7FA.toInt())
        setTextColor(0xFF382B2B.toInt())
        setOnClickListener { action() }
        if (caption.contains("آخرین‌ها")) {
            animation = AlphaAnimation(0.35f, 1.0f).apply {
                duration = 850
                repeatMode = AlphaAnimation.REVERSE
                repeatCount = AlphaAnimation.INFINITE
                interpolator = LinearInterpolator()
            }
        }
    }

    private fun toolbarRow(vararg buttons: Button): LinearLayout {
        val line = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        buttons.forEach { b ->
            line.addView(b, LinearLayout.LayoutParams(dp(80), dp(45)).apply {
                setMargins(dp(1), dp(1), dp(1), dp(1))
            })
        }
        return line
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun chooseTree(request: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            // On first launch, open the Android picker at the primary internal-storage root.
            // Android still requires the user to confirm the SAF grant.
            if (request == PICK_SOURCE && sourceUri == null && Build.VERSION.SDK_INT >= 26) {
                putExtra(
                    DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:")
                )
            }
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
            navigationPrefs.edit()
                .putString("source", uri.toString())
                .putString("currentFolder", uri.toString())
                .apply()
            selected.clear()
            loadSourceEntries()
        } else if (requestCode == PICK_DESTINATION) {
            destinationUri = uri
            navigationPrefs.edit().putString("destination", uri.toString()).apply()
        }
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
        refreshStorageCapacity()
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
        // The compact full-screen layout no longer creates separate source/destination
        // TextViews. Update the visible path label instead of touching uninitialized
        // legacy lateinit properties (which caused an immediate startup crash).
        val sourceName = sourceUri?.let { displayTreeName(it) } ?: "Not selected"
        val destinationName = destinationUri?.let { displayTreeName(it) } ?: "Not selected"
        currentPathLabel?.text = buildString {
            append("Source: ")
            append(sourceName)
            append("  |  Destination: ")
            append(destinationName)
        }
    }

    private fun displayTreeName(uri: Uri): String = try {
        DocumentFile.fromTreeUri(this, uri)?.name ?: uri.lastPathSegment ?: "حافظه انتخاب‌شده"
    } catch (_: Exception) { "حافظه انتخاب‌شده" }

    private fun loadSourceEntries(forceRefresh: Boolean = false) {
        val folder = currentFolder ?: sourceUri?.let { DocumentFile.fromTreeUri(this, it) }
        if (folder == null) { renderEntries(); return }
        currentFolder = folder
        navigationPrefs.edit().putString("currentFolder", folder.uri.toString()).apply()
        if (folderStack.isEmpty() || folderStack.last().uri != folder.uri) {
            folderStack.clear()
            folderStack.add(folder)
        }
        currentPathLabel?.text = "مسیر: " + folderStack.joinToString(" / ") { it.name ?: "ریشه" }
        displayLimit = pageSize

        val generation = navigationGeneration.incrementAndGet()
        val key = "${folder.uri}|hidden=$showHiddenFiles|sort=$sortMode"
        val cached = synchronized(folderCacheLock) { folderListingCache[key] }
        if (!forceRefresh && cached != null) {
            // Show the last known listing immediately; refresh quietly in background.
            entries = cached
            selected.retainAll(cached.map { it.uri }.toSet())
            renderEntries()
            status.text = "${cached.size} مورد (نمایش سریع از حافظه موقت)"
        } else {
            entries = emptyList()
            listing.removeAllViews()
            listing.addView(label("در حال بازکردن پوشه…"))
            status.text = "در حال خواندن فهرست…"
        }

        navigationWorker.execute {
            val found = try {
                folder.listFiles()
                    ?.filter { showHiddenFiles || !(it.name ?: "").startsWith(".") }
                    ?.let { sortDocuments(it) }
                    ?: emptyList()
            } catch (e: Exception) {
                runOnUiThread {
                    if (navigationGeneration.get() == generation) {
                        status.text = "خطا در خواندن پوشه: ${e.message}"
                    }
                }
                null
            } ?: return@execute

            synchronized(folderCacheLock) { folderListingCache[key] = found }
            runOnUiThread {
                // Ignore late responses from a folder the user has already left.
                if (navigationGeneration.get() != generation || currentFolder?.uri != folder.uri) return@runOnUiThread
                entries = found
                selected.retainAll(found.map { it.uri }.toSet())
                renderEntries()
                status.text = "${found.size} مورد در پوشه"
            }
            // Deliberately do not recursively inspect every child folder for a
            // decorative icon. That caused dozens of extra SAF listFiles calls.
        }
    }

    private fun invalidateFolderCache(uri: Uri? = null) {
        synchronized(folderCacheLock) {
            if (uri == null) folderListingCache.clear()
            else folderListingCache.keys.removeAll { it.startsWith("${uri}|") }
        }
    }

    private fun renderEntries() {
        listing.removeAllViews()
        val filteredEntries = applyTagFilter(entries)
        if (filteredEntries.isEmpty()) {
            listing.addView(label("محتوایی برای نمایش نیست. ابتدا مبدأ را انتخاب کنید."))
            return
        }
        val hasMore = filteredEntries.size > displayLimit
        val visibleEntries = filteredEntries.take(displayLimit)

        val now = System.currentTimeMillis()
        val sections: List<Pair<String, List<DocumentFile>>> = if (groupingIntervalMinutes > 0) {
            val known = visibleEntries.filter { it.lastModified() > 0L }
                .groupBy { doc ->
                    val ageMinutes = ((now - doc.lastModified()).coerceAtLeast(0L) / 60_000L).toInt()
                    ageMinutes / groupingIntervalMinutes
                }
                .toSortedMap()
                .map { (bucket, docs) ->
                    val from = bucket * groupingIntervalMinutes
                    val until = from + groupingIntervalMinutes
                    val title = if (from == 0) "کمتر از $until دقیقه پیش" else "$from تا کمتر از $until دقیقه پیش"
                    title to docs.sortedByDescending { it.lastModified() }
                }
            val unknown = visibleEntries.filter { it.lastModified() <= 0L }
            known + if (unknown.isNotEmpty()) listOf("زمان نامشخص" to unknown) else emptyList()
        } else listOf("" to visibleEntries)

        fun addGroupHeader(title: String) {
            if (title.isBlank()) return
            listing.addView(TextView(this).apply {
                text = title
                textSize = 14f
                setTextColor(0xFF70452F.toInt())
                setPadding(dp(9), dp(10), dp(9), dp(6))
                setBackgroundColor(0xFFFFE8EF.toInt())
            }, LinearLayout.LayoutParams(-1, -2).apply {
                setMargins(dp(2), dp(7), dp(2), dp(3))
            })
        }

        fun openOrSelect(doc: DocumentFile) {
            if (doc.isDirectory) {
                currentFolder = doc
                if (folderStack.isEmpty() || folderStack.last().uri != doc.uri) folderStack.add(doc)
                selected.clear()
                groupingIntervalMinutes = 0
                loadSourceEntries()
            } else {
                if (selected.contains(doc.uri)) selected.remove(doc.uri) else selected.add(doc.uri)
                renderEntries()
            }
        }

        if (!gridView) {
            sections.forEach { (heading, docs) ->
                addGroupHeader(heading)
                docs.forEach { doc ->
                    val checked = selected.contains(doc.uri)
                    val line = TextView(this).apply {
                        text = "${if (checked) "☑" else "□"}   ${displayGlyph(doc)}  ${doc.name ?: "بدون نام"}${if (doc.isDirectory) "/" else ""}\n${if (doc.isDirectory) "پوشه" else formatBytes(doc.length())}  •  ${doc.type ?: extensionOf(doc)}  •  ${if (doc.lastModified() > 0) java.text.SimpleDateFormat("yyyy/MM/dd", java.util.Locale.getDefault()).format(java.util.Date(doc.lastModified())) else "تاریخ نامشخص"}${if (customTags(doc).isNotEmpty()) "\nTag: ${customTags(doc).joinToString(", ")}" else ""}"
                        textSize = 16f
                        setTextColor(0xFF222222.toInt())
                        setPadding(dp(9), dp(13), dp(9), dp(13))
                        background = roundedBackground(
                            if (checked) 0xFFFFF1B8.toInt() else if (isSystemFile(doc)) 0xFFE4F3E5.toInt() else folderColor(doc),
                            0x44A66B4F, 8
                        )
                        setOnClickListener { openOrSelect(doc) }
                        setOnLongClickListener {
                            if (selected.contains(doc.uri)) selected.remove(doc.uri) else selected.add(doc.uri)
                            renderEntries()
                            true
                        }
                    }
                    listing.addView(line, LinearLayout.LayoutParams(-1, -2).apply {
                        setMargins(dp(2), dp(2), dp(2), dp(2))
                    })
                }
            }
        } else {
            sections.forEach { (heading, docs) ->
                addGroupHeader(heading)
                val columns = gridColumnCount()
                var row: LinearLayout? = null
                docs.forEachIndexed { index, doc ->
                    if (index % columns == 0) {
                        row = LinearLayout(this).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.TOP
                        }
                        listing.addView(row, LinearLayout.LayoutParams(-1, -2))
                    }
                    val card = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.CENTER
                        setPadding(dp(5), dp(7), dp(5), dp(7))
                        background = roundedBackground(
                            if (selected.contains(doc.uri)) 0xFFFFF1B8.toInt() else if (isSystemFile(doc)) 0xFFE4F3E5.toInt() else folderColor(doc),
                            0x44A66B4F, 9
                        )
                        setOnClickListener { openOrSelect(doc) }
                        setOnLongClickListener {
                            if (selected.contains(doc.uri)) selected.remove(doc.uri) else selected.add(doc.uri)
                            renderEntries()
                            true
                        }
                    }
                    val preview = ImageView(this).apply {
                        setImageResource(android.R.drawable.ic_menu_gallery)
                        scaleType = ImageView.ScaleType.CENTER_INSIDE
                        tag = doc.uri.toString()
                    }
                    loadThumbnailAsync(doc, preview)
                    card.addView(preview, LinearLayout.LayoutParams(-1, dp(76)))
                    val title = TextView(this).apply {
                        text = "${if (selected.contains(doc.uri)) "☑ " else ""}${displayGlyph(doc)} ${doc.name ?: "بدون نام"}\\n${if (doc.isDirectory) "پوشه" else extensionOf(doc).ifBlank { "فایل" }}${if (customTags(doc).isNotEmpty()) "\\n${customTags(doc).joinToString(", ")}" else ""}"
                        textSize = 12f
                        maxLines = 3
                        gravity = Gravity.CENTER
                        setTextColor(0xFF292323.toInt())
                    }
                    card.addView(title)
                    row?.addView(card, LinearLayout.LayoutParams(0, dp(142), 1f).apply {
                        setMargins(dp(2), dp(2), dp(2), dp(2))
                    })
                }
                val remainder = docs.size % columns
                if (remainder != 0) {
                    repeat(columns - remainder) {
                        row?.addView(View(this), LinearLayout.LayoutParams(0, dp(1), 1f))
                    }
                }
            }
        }
        if (hasMore) {
            val remaining = filteredEntries.size - visibleEntries.size
            val more = toolButton("Load More ($remaining)") {
                displayLimit = (displayLimit + pageSize).coerceAtMost(filteredEntries.size)
                renderEntries()
            }
            listing.addView(more, LinearLayout.LayoutParams(-1, dp(44)).apply {
                setMargins(dp(3), dp(6), dp(3), dp(8))
            })
        }
    }

    // DriveBridge's default grid is deliberately fixed at four columns on every screen size.
    private fun gridColumnCount(): Int = 4

    private fun configureAgeGrouping() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "مثلاً 5"
            setText(if (groupingIntervalMinutes > 0) groupingIntervalMinutes.toString() else "5")
        }
        AlertDialog.Builder(this)
            .setTitle("گروه‌بندی بر اساس سن فایل")
            .setMessage("فاصله هر گروه را به دقیقه وارد کنید. برای خاموش‌کردن گروه‌بندی عدد صفر را وارد کنید.\n\nتوجه: اندروید از طریق بسیاری از حافظه‌ها زمان ایجاد واقعی را ارائه نمی‌کند؛ در این حالت برنامه از زمان آخرین تغییر گزارش‌شده توسط حافظه استفاده می‌کند.")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Apply") { _, _ ->
                val minutes = input.text.toString().toIntOrNull()
                if (minutes == null || minutes < 0 || minutes > 525600) {
                    toast("یک عدد بین صفر تا ۵۲۵۶۰۰ دقیقه وارد کنید")
                } else {
                    groupingIntervalMinutes = minutes
                    renderEntries()
                    status.text = if (minutes == 0) "گروه‌بندی زمانی خاموش شد" else "گروه‌بندی در بازه‌های $minutes دقیقه‌ای فعال شد"
                }
            }.show()
    }

    private fun fileCategory(doc: DocumentFile): String {
        val ext = extensionOf(doc)
        return when (ext) {
            "jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "avif" -> "image"
            "mp4", "mkv", "mov", "avi", "webm", "3gp" -> "video"
            "mp3", "wav", "flac", "ogg", "m4a", "aac" -> "audio"
            "pdf", "doc", "docx", "odt", "rtf", "txt", "md" -> "document"
            "xls", "xlsx", "csv" -> "spreadsheet"
            "ppt", "pptx" -> "presentation"
            "zip", "rar", "7z", "tar", "gz" -> "archive"
            "apk", "aab" -> "package"
            "kt", "java", "xml", "json", "html", "css", "js", "py", "gradle", "properties", "sh" -> "code"
            else -> "other"
        }
    }

    // SAF providers do not expose a universal system-file flag. Use conservative,
    // recognizable metadata/configuration names and hidden dot-files as indicators.
    private fun isSystemFile(doc: DocumentFile): Boolean {
        if (doc.isDirectory) return false
        val name = (doc.name ?: "").lowercase()
        val ext = extensionOf(doc)
        return name.startsWith(".") || name in setOf(
            "thumbs.db", "desktop.ini", "ehthumbs.db", "ntuser.dat", "boot.ini",
            "androidmanifest.xml", "build.gradle", "build.gradle.kts", "settings.gradle",
            "settings.gradle.kts", "gradle.properties", "proguard-rules.pro"
        ) || ext in setOf("ini", "cfg", "conf", "sys", "dll", "so", "dat", "db", "lock")
    }

    private fun fileGlyph(doc: DocumentFile): String {
        if (doc.isDirectory) return folderGlyph(doc)
        if (isSystemFile(doc)) {
            val name = (doc.name ?: "").lowercase()
            return when {
                name == "androidmanifest.xml" -> "🛡️"
                name in setOf("build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts", "gradle.properties") -> "⚙️"
                name == ".gitignore" || name == ".gitattributes" -> "🔧"
                name == ".nomedia" -> "🚫"
                else -> "🗃️"
            }
        }
        return when (fileCategory(doc)) {
            "image" -> "🖼️"
            "video" -> "🎬"
            "audio" -> "🎵"
            "document" -> if (extensionOf(doc) == "pdf") "📕" else "📝"
            "spreadsheet" -> "📊"
            "presentation" -> "📽️"
            "archive" -> "🗜️"
            "package" -> "📦"
            "code" -> "💻"
            else -> "📄"
        }
    }

    private fun folderGlyph(doc: DocumentFile): String {
        val custom = folderStylePrefs.getString("icon:${doc.uri}", null)
        if (!custom.isNullOrBlank()) return custom
        // Never call DocumentFile.listFiles() while building views on the UI thread.
        return folderGlyphCache[doc.uri.toString()] ?: "📁"
    }

    private fun cacheFolderGlyph(doc: DocumentFile) {
        val key = doc.uri.toString()
        if (folderGlyphCache.containsKey(key)) return
        val counts = try {
            doc.listFiles().asSequence().filter { !it.isDirectory }
                .map { fileCategory(it) }.filter { it != "other" }
                .groupingBy { it }.eachCount()
        } catch (_: Exception) { emptyMap() }
        val glyph = when (counts.maxByOrNull { it.value }?.key) {
            "image" -> "🖼️"
            "video" -> "🎬"
            "audio" -> "🎵"
            "document" -> "📚"
            "spreadsheet" -> "📊"
            "presentation" -> "📽️"
            "archive" -> "🗜️"
            "package" -> "📦"
            "code" -> "💻"
            else -> "📁"
        }
        folderGlyphCache.putIfAbsent(key, glyph)
    }

    private fun thumbnailFor(doc: DocumentFile): Bitmap? {
        if (doc.isDirectory) return null
        val name = doc.name ?: return null
        val ext = name.substringAfterLast('.', "").lowercase()
        if (ext !in setOf("jpg", "jpeg", "png", "gif", "webp", "bmp")) return null
        thumbnailCache.get(doc.uri.toString())?.let { return it }
        return try {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(doc.uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            if (options.outWidth <= 0 || options.outHeight <= 0) return null
            options.inSampleSize = maxOf(1, maxOf(options.outWidth / 240, options.outHeight / 180))
            options.inJustDecodeBounds = false
            val bitmap = contentResolver.openInputStream(doc.uri)?.use { BitmapFactory.decodeStream(it, null, options) }
            if (bitmap != null) thumbnailCache.put(doc.uri.toString(), bitmap)
            bitmap
        } catch (_: Exception) { null }
    }

    private fun loadThumbnailAsync(doc: DocumentFile, target: ImageView) {
        val key = doc.uri.toString()
        thumbnailCache.get(key)?.let { target.setImageBitmap(it); return }
        if (!thumbnailLoading.add(key)) return
        previewWorker.execute {
            val bitmap = thumbnailFor(doc)
            thumbnailLoading.remove(key)
            if (bitmap != null) runOnUiThread {
                if (target.tag == key) target.setImageBitmap(bitmap)
            }
        }
    }

    private fun roundedBackground(fill: Int, stroke: Int, radius: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(fill)
            cornerRadius = dp(radius).toFloat()
            setStroke(dp(1), stroke)
        }

    private fun pressedButtonBackground(fill: Int = 0xFFFFF7FA.toInt()): android.graphics.drawable.Drawable {
        val normal = roundedBackground(fill, 0x55A66B4F, 7)
        val pressed = roundedBackground(0xFFFFE58A.toInt(), 0x88966A32.toInt(), 7)
        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), normal)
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
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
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
            .setView(input).setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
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
            .setView(input).setNegativeButton("Cancel", null)
            .setPositiveButton("Create") { _, _ ->
                val name = input.text.toString().trim()
                val folder = currentFolder
                if (name.isNotEmpty() && folder != null) {
                    val created = folder.createDirectory(name)
                    toast(if (created != null) "پوشه ساخته شد" else "ساخت پوشه ناموفق بود")
                    loadSourceEntries()
                }
            }.show()
    }

    private fun openLatestProject() {
        val rootDoc = sourceUri?.let { DocumentFile.fromTreeUri(this, it) }
        if (rootDoc == null) {
            toast("ابتدا مبدأ را انتخاب کنید")
            return
        }
        status.text = "در حال جست‌وجوی آخرین پوشه پروژه‌ای…"
        worker.execute {
            data class ProjectCandidate(val folder: DocumentFile, val modified: Long, val score: Int)
            val candidates = mutableListOf<ProjectCandidate>()
            var visited = 0
            val maxDirectories = 5000
            val maxDepth = 12

            // Project-root markers are intentionally broad enough to cover Android,
            // Gradle, web, Python, C/C++, and ordinary source-code repositories.
            val strongMarkers = setOf(
                "settings.gradle", "settings.gradle.kts", "build.gradle", "build.gradle.kts",
                "gradlew", "gradlew.bat", "pom.xml", "package.json", "Cargo.toml",
                "go.mod", "pyproject.toml", "requirements.txt", "CMakeLists.txt",
                "AndroidManifest.xml", ".git", ".github"
            )
            val sourceExtensions = setOf(
                "kt", "kts", "java", "xml", "gradle", "js", "ts", "jsx", "tsx",
                "py", "c", "h", "cpp", "hpp", "cs", "swift", "rs", "go", "html", "css"
            )

            fun scan(folder: DocumentFile, depth: Int): Long {
                if (depth > maxDepth || visited >= maxDirectories) return folder.lastModified()
                visited++
                val children = try { folder.listFiles().toList() } catch (_: Exception) { emptyList() }
                val folderModified = folder.lastModified()
                var newestDirectItem = folderModified
                var newestInSubtree = folderModified
                var directProjectFiles = 0
                var markerScore = 0
                var hasReadme = false
                var hasSource = false
                for (child in children) {
                    val name = child.name ?: continue
                    val lower = name.lowercase()
                    val modified = child.lastModified()
                    if (modified > newestDirectItem) newestDirectItem = modified
                    if (modified > newestInSubtree) newestInSubtree = modified
                    if (child.isFile) {
                        if (lower in strongMarkers) markerScore += 3
                        if (lower.startsWith("readme")) hasReadme = true
                        val ext = lower.substringAfterLast('.', "")
                        if (ext in sourceExtensions) { directProjectFiles++; hasSource = true }
                        if (lower == "androidmanifest.xml") directProjectFiles += 2
                    }
                }
                // Count child directories' newest timestamps and discover nested roots.
                for (child in children) {
                    if (child.isDirectory) {
                        val childNewest = scan(child, depth + 1)
                        if (childNewest > newestInSubtree) newestInSubtree = childNewest
                    }
                }
                val score = markerScore + directProjectFiles + (if (hasReadme) 1 else 0)
                // Avoid classifying generic folders containing only one unrelated source file.
                val isProject = markerScore >= 3 || (directProjectFiles >= 2 && (hasReadme || hasSource))
                // Prefer the directory's own timestamp; if unavailable, fall back only
                // to its direct children so a changed nested project does not make every
                // ancestor look equally recent.
                val candidateTime = if (folderModified > 0L) folderModified else newestDirectItem
                if (isProject) candidates += ProjectCandidate(folder, candidateTime, score)
                return newestInSubtree
            }

            scan(rootDoc, 0)
            val best = candidates.maxWithOrNull(compareBy<ProjectCandidate> { it.modified }.thenBy { it.score })
            runOnUiThread {
                if (best == null) {
                    toast("پوشه پروژه‌ای در مبدأ پیدا نشد")
                    status.text = "پوشه پروژه‌ای پیدا نشد"
                } else {
                    showingRecent = false
                    activeTagFilter = ""
                    currentFolder = best.folder
                    folderStack.clear()
                    // Build the navigation stack from the selected source root to the project folder.
                    fun buildPath(parent: DocumentFile, target: Uri, path: MutableList<DocumentFile>, depth: Int): Boolean {
                        if (depth > maxDepth) return false
                        if (parent.uri == target) { path.add(parent); return true }
                        val children = try { parent.listFiles().filter { it.isDirectory } } catch (_: Exception) { emptyList() }
                        for (child in children) {
                            path.add(parent)
                            if (buildPath(child, target, path, depth + 1)) return true
                            path.removeAt(path.lastIndex)
                        }
                        return false
                    }
                    val path = mutableListOf<DocumentFile>()
                    if (buildPath(rootDoc, best.folder.uri, path, 0)) folderStack.addAll(path)
                    else folderStack.add(best.folder)
                    selected.clear()
                    loadSourceEntries()
                    status.text = "آخرین پوشه پروژه باز شد: ${best.folder.name ?: "Project"}"
                }
            }
        }
    }

    private fun showRecent() {
        val rootDoc = sourceUri?.let { DocumentFile.fromTreeUri(this, it) }
        if (rootDoc == null) { toast("ابتدا مبدأ را انتخاب کنید"); return }
        showingRecent = true
        status.text = "در حال گردآوری فایل‌های اخیر…"
        worker.execute {
            val found = mutableListOf<DocumentFile>()
            fun scan(folder: DocumentFile, depth: Int) {
                if (depth > 20 || found.size >= 1000) return
                try { folder.listFiles().forEach { child ->
                    if (showHiddenFiles || !(child.name ?: "").startsWith(".")) {
                        if (child.isFile) found += child
                        if (child.isDirectory) scan(child, depth + 1)
                    }
                } } catch (_: Exception) { }
            }
            scan(rootDoc, 0)
            val recent = found.sortedByDescending { it.lastModified() }.take(100)
            runOnUiThread { entries = recent; selected.clear(); renderEntries(); currentPathLabel?.text = "آخرین فایل‌ها"; status.text = "${recent.size} فایل اخیر" }
        }
    }

    private fun showFavorites() {
        val saved = getSharedPreferences("drivebridge", MODE_PRIVATE).getStringSet("favorites", emptySet()) ?: emptySet()
        favorites = saved.toMutableSet()
        val choices = arrayOf("افزودن موارد انتخاب‌شده به علاقه‌مندی‌ها", "نمایش علاقه‌مندی‌ها")
        AlertDialog.Builder(this).setTitle("علاقه‌مندی‌ها").setItems(choices) { _, which ->
            if (which == 0) {
                if (selected.isEmpty()) toast("ابتدا موردی را انتخاب کنید") else {
                    favorites.addAll(selected.map { it.toString() })
                    getSharedPreferences("drivebridge", MODE_PRIVATE).edit().putStringSet("favorites", favorites).apply()
                    toast("به علاقه‌مندی‌ها افزوده شد")
                }
            } else {
                val rootDoc = sourceUri?.let { DocumentFile.fromTreeUri(this, it) }
                if (rootDoc == null) { toast("ابتدا مبدأ را انتخاب کنید"); return@setItems }
                val matches = mutableListOf<DocumentFile>()
                fun scan(folder: DocumentFile, depth: Int) { if (depth > 30) return; try { folder.listFiles().forEach { d -> if (d.uri.toString() in favorites) matches += d; if (d.isDirectory) scan(d, depth + 1) } } catch (_: Exception) { } }
                worker.execute { scan(rootDoc, 0); runOnUiThread { entries = matches; selected.clear(); renderEntries(); currentPathLabel?.text = "علاقه‌مندی‌ها"; status.text = "${matches.size} مورد" } }
            }
        }.show()
    }

    private fun startMove() {
        if (selected.isEmpty()) { toast("ابتدا فایل یا پوشه‌ای را انتخاب کنید"); return }
        AlertDialog.Builder(this).setTitle("جابجایی ایمن")
            .setMessage("ابتدا نسخه مقصد کپی و بررسی می‌شود. فقط پس از تأیید موفقیت مقصد، مبدأ حذف خواهد شد. در صورت خطا، مبدأ حفظ می‌شود. ادامه می‌دهید؟")
            .setNegativeButton("Cancel", null).setPositiveButton("Continue") { _, _ ->
                transferAsMove = true
                startTransfer()
            }.show()
    }

    private fun verifyCopiedTree(source: DocumentFile, target: DocumentFile): Boolean {
        if (source.isDirectory != target.isDirectory) return false
        if (source.isFile) return source.length() == target.length() && target.length() >= 0
        val sourceChildren = source.listFiles()
        val targetChildren = target.listFiles()
        if (sourceChildren.size != targetChildren.size) return false
        return sourceChildren.all { child ->
            val match = targetChildren.firstOrNull { it.name == child.name } ?: return@all false
            verifyCopiedTree(child, match)
        }
    }

    private fun sortDocuments(items: List<DocumentFile>): List<DocumentFile> {
        val comparator = when (sortMode) {
            "date_new" -> compareByDescending<DocumentFile> { it.lastModified() }
            "date_old" -> compareBy<DocumentFile> { it.lastModified() }
            "size_big" -> compareByDescending<DocumentFile> { if (it.isDirectory) -1L else it.length() }
            "size_small" -> compareBy<DocumentFile> { if (it.isDirectory) Long.MAX_VALUE else it.length() }
            "type" -> compareBy<DocumentFile> { if (it.isDirectory) "0-folder" else (it.type ?: extensionOf(it)).lowercase() }.thenBy { it.name?.lowercase() }
            "tag" -> compareBy<DocumentFile> { customTags(it).sorted().joinToString(",").lowercase() }.thenBy { it.name?.lowercase() }
            "maker" -> compareBy<DocumentFile> { customTags(it).firstOrNull { tag -> tag.startsWith("maker:", true) }?.lowercase() ?: "~unknown" }.thenBy { it.name?.lowercase() }
            else -> compareBy<DocumentFile> { !it.isDirectory }.thenBy { it.name?.lowercase() }
        }
        return items.sortedWith(comparator)
    }

    private fun extensionOf(doc: DocumentFile): String = (doc.name ?: "").substringAfterLast('.', "").lowercase()

    private fun applyTagFilter(items: List<DocumentFile>): List<DocumentFile> {
        if (activeTagFilter.isBlank()) return items
        return items.filter { doc ->
            when {
                activeTagFilter == "type:folder" -> doc.isDirectory
                activeTagFilter == "type:image" -> extensionOf(doc) in setOf("jpg","jpeg","png","gif","webp","bmp","heic","avif")
                activeTagFilter == "type:video" -> extensionOf(doc) in setOf("mp4","mkv","avi","mov","webm","3gp")
                activeTagFilter == "type:audio" -> extensionOf(doc) in setOf("mp3","m4a","aac","wav","flac","ogg")
                activeTagFilter == "type:document" -> extensionOf(doc) in setOf("pdf","doc","docx","xls","xlsx","ppt","pptx","txt","rtf","odt")
                activeTagFilter == "manufacturer:known" -> customTags(doc).any { it.startsWith("maker:", true) }
                activeTagFilter == "manufacturer:unknown" -> customTags(doc).none { it.startsWith("maker:", true) }
                activeTagFilter == "created:recent" -> doc.lastModified() > System.currentTimeMillis() - 7L*24*60*60*1000
                activeTagFilter == "created:older" -> doc.lastModified() in 1 until (System.currentTimeMillis() - 7L*24*60*60*1000)
                activeTagFilter == "parts" -> customTags(doc).any { it.equals("Parts", true) }
                activeTagFilter.startsWith("custom:") -> customTags(doc).any { it.equals(activeTagFilter.removePrefix("custom:"), true) }
                else -> true
            }
        }
    }

    private fun customTags(doc: DocumentFile): Set<String> = customTagPrefs.getString(doc.uri.toString(), "")
        ?.split("|")?.filter { it.isNotBlank() }?.toSet() ?: emptySet()

    private fun showSortBy() {
        val labels = arrayOf("نام (A–Z)", "تاریخ ساخت/آخرین تغییر (جدیدتر اول)", "تاریخ ساخت/آخرین تغییر (قدیمی‌تر اول)", "حجم (بزرگ‌تر اول)", "حجم (کوچک‌تر اول)", "نوع فایل", "Tag", "سازنده (Maker Tag)")
        val keys = arrayOf("name", "date_new", "date_old", "size_big", "size_small", "type", "tag", "maker")
        val current = keys.indexOf(sortMode).coerceAtLeast(0)
        AlertDialog.Builder(this).setTitle("Sort By")
            .setSingleChoiceItems(labels, current) { dialog, which ->
                sortMode = keys[which]
                dialog.dismiss()
                renderEntries()
                status.text = "مرتب‌سازی: ${labels[which]}"
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showTagFilters() {
        val labels = arrayOf("همه موارد", "نوع: پوشه‌ها", "نوع: تصاویر", "نوع: ویدئوها", "نوع: موسیقی", "نوع: اسناد", "سازنده: مشخص‌شده", "سازنده: نامشخص", "تاریخ ساخت/آخرین تغییر: ۷ روز اخیر", "تاریخ ساخت/آخرین تغییر: قدیمی‌تر", "Parts", "Tagهای سفارشی")
        val keys = arrayOf("", "type:folder", "type:image", "type:video", "type:audio", "type:document", "manufacturer:known", "manufacturer:unknown", "created:recent", "created:older", "parts", "custom:")
        AlertDialog.Builder(this).setTitle("فیلتر بر اساس Tag")
            .setItems(labels) { _, which ->
                if (which == 11) {
                    val allTags = entries.flatMap { customTags(it) }.distinct().sorted()
                    if (allTags.isEmpty()) { toast("هنوز Tag سفارشی ثبت نشده است"); return@setItems }
                    AlertDialog.Builder(this).setTitle("انتخاب Tag").setItems(allTags.toTypedArray()) { _, index ->
                        activeTagFilter = "custom:${allTags[index]}"; renderEntries()
                    }.show()
                } else {
                    activeTagFilter = keys[which]
                    renderEntries()
                    status.text = "فیلتر Tag: ${labels[which]}"
                }
            }.show()
    }

    private fun editSelectedTags() {
        val chosen = entries.filter { selected.contains(it.uri) }
        if (chosen.isEmpty()) { toast("ابتدا یک یا چند مورد را انتخاب کنید"); return }
        val input = EditText(this).apply {
            hint = "Tagها را با ویرگول جدا کنید؛ برای افزودن Parts بنویسید Parts"
            setText(customTags(chosen.first()).joinToString(", "))
        }
        AlertDialog.Builder(this).setTitle("Tag برای موارد انتخاب‌شده")
            .setMessage("Tagها به‌صورت محلی در برنامه ذخیره می‌شوند. برای ثبت سازنده از قالب maker:نام‌سازنده استفاده کنید؛ برای قطعات/Parts، Tag برابر Parts را اضافه کنید. ارائه‌دهنده‌های عمومی Android معمولاً سازنده و تاریخ ایجاد واقعی فایل را ارائه نمی‌کنند؛ تاریخ آخرین تغییر به‌عنوان جایگزین نمایش داده می‌شود.")
            .setView(input).setNegativeButton("Cancel", null)
            .setPositiveButton("Save") { _, _ ->
                val value = input.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString("|")
                chosen.forEach { customTagPrefs.edit().putString(it.uri.toString(), value).apply() }
                toast("Tag برای ${chosen.size} مورد ذخیره شد")
                renderEntries()
            }.show()
    }

    private fun styleSelectedFolder() {
        val folder = entries.firstOrNull { selected.contains(it.uri) && it.isDirectory }
        if (folder == null) { toast("برای تغییر ظاهر، یک پوشه را انتخاب کنید"); return }
        val colors = intArrayOf(0xFFFFFBFD.toInt(), 0xFFFFE6EC.toInt(), 0xFFFFF0B3.toInt(), 0xFFE3F2FD.toInt(), 0xFFE8F5E9.toInt(), 0xFFF3E5F5.toInt(), 0xFFFFE0B2.toInt())
        val names = arrayOf("پیش‌فرض", "صورتی", "زرد", "آبی", "سبز", "بنفش", "نارنجی")
        val icons = arrayOf("📁", "⭐", "📷", "🎬", "🎵", "📚", "🧩", "🛠️", "📦", "❤️")
        AlertDialog.Builder(this).setTitle("رنگ پوشه")
            .setItems(names) { _, colorIndex ->
                if (colorIndex == 0) folderStylePrefs.edit().remove("color:${folder.uri}").apply()
                else folderStylePrefs.edit().putInt("color:${folder.uri}", colors[colorIndex]).apply()
                AlertDialog.Builder(this).setTitle("آیکون کوچک پوشه")
                    .setItems(icons) { _, iconIndex ->
                        folderStylePrefs.edit().putString("icon:${folder.uri}", icons[iconIndex]).apply()
                        renderEntries(); toast("رنگ و آیکون پوشه ذخیره شد")
                    }.setNeutralButton("Remove Custom Icon") { _, _ ->
                        folderStylePrefs.edit().remove("icon:${folder.uri}").apply(); renderEntries()
                    }.show()
            }.show()
    }

    private fun folderColor(doc: DocumentFile): Int = if (doc.isDirectory)
        folderStylePrefs.getInt("color:${doc.uri}", 0xFFFFFBFD.toInt()) else 0xFFFFFBFD.toInt()

    private fun displayGlyph(doc: DocumentFile): String = if (doc.isDirectory) folderGlyph(doc) else fileGlyph(doc)

    private fun hasUsageAccess(): Boolean {
        return try {
            val manager = getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
            @Suppress("DEPRECATION")
            val mode = manager.checkOpNoThrow("android:get_usage_stats", android.os.Process.myUid(), packageName)
            mode == android.app.AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) { false }
    }

    private fun showAndroidAccessManager() {
        val usage = if (hasUsageAccess()) "فعال" else "نیازمند اجازه"
        val install = if (Build.VERSION.SDK_INT >= 26 && packageManager.canRequestPackageInstalls()) "فعال" else "نیازمند اجازه"
        val modify = if (Build.VERSION.SDK_INT >= 23 && Settings.System.canWrite(this)) "فعال" else "نیازمند اجازه"
        val options = arrayOf(
            "Usage Access — $usage",
            "Install Unknown Apps — $install",
            "Modify System Settings — $modify",
            "انتخاب حافظه داخلی / USB (SAF)",
            "گزارش میزان استفاده برنامه‌ها (۲۴ ساعت اخیر)",
            "نصب APK انتخاب‌شده",
            "تنظیم روشنایی سیستم",
            "بازخوانی وضعیت مجوزها"
        )
        AlertDialog.Builder(this).setTitle("Android Access Manager")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> openSpecialAccess(Settings.ACTION_USAGE_ACCESS_SETTINGS)
                    1 -> if (Build.VERSION.SDK_INT >= 26) openSpecialAccess(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")) else toast("این مجوز در نسخه اندروید فعلی جداگانه لازم نیست.")
                    2 -> if (Build.VERSION.SDK_INT >= 23) openSpecialAccess(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")) else toast("این مجوز در نسخه اندروید فعلی جداگانه لازم نیست.")
                    3 -> chooseTree(PICK_SOURCE)
                    4 -> showUsageReport()
                    5 -> installSelectedApk()
                    6 -> showBrightnessControl()
                    7 -> showAndroidAccessManager()
                }
            }.show()
    }

    private fun showBrightnessControl() {
        if (Build.VERSION.SDK_INT >= 23 && !Settings.System.canWrite(this)) {
            AlertDialog.Builder(this).setTitle("Modify System Settings لازم است")
                .setMessage("برای تغییر روشنایی کلی دستگاه، اجازه تغییر تنظیمات سیستم را فعال کنید.")
                .setPositiveButton("تنظیمات") { _, _ -> openSpecialAccess(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$packageName")) }
                .setNegativeButton("لغو", null).show()
            return
        }
        val current = try { Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) } catch (_: Exception) { 128 }
        val seek = android.widget.SeekBar(this).apply { max = 255; progress = current }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(12), dp(20), dp(4)); addView(seek) }
        AlertDialog.Builder(this).setTitle("روشنایی صفحه دستگاه")
            .setView(box).setPositiveButton("اعمال") { _, _ ->
                try {
                    Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, seek.progress.coerceIn(1, 255))
                    toast("روشنایی سیستم تغییر کرد.")
                } catch (e: Exception) { toast("تغییر روشنایی ناموفق بود: ${e.message}") }
            }.setNegativeButton("لغو", null).show()
    }

    private fun showUsageReport() {
        if (!hasUsageAccess()) {
            AlertDialog.Builder(this).setTitle("Usage Access لازم است")
                .setMessage("برای گزارش زمان استفاده برنامه‌ها، ابتدا Usage Access را فعال کنید.")
                .setPositiveButton("رفتن به تنظیمات") { _, _ -> openSpecialAccess(Settings.ACTION_USAGE_ACCESS_SETTINGS) }
                .setNegativeButton("لغو", null).show()
            return
        }
        try {
            val manager = getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            val end = System.currentTimeMillis()
            val start = end - 24L * 60L * 60L * 1000L
            val stats = manager.queryUsageStats(android.app.usage.UsageStatsManager.INTERVAL_DAILY, start, end)
                .orEmpty().filter { it.totalTimeInForeground > 0L }
                .sortedByDescending { it.totalTimeInForeground }.take(20)
            val report = if (stats.isEmpty()) "برای ۲۴ ساعت اخیر اطلاعاتی از اندروید دریافت نشد." else stats.joinToString("\n") {
                val appName = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(it.packageName, 0)).toString() }
                catch (_: Exception) { it.packageName }
                val minutes = it.totalTimeInForeground / 60000L
                "$appName — $minutes دقیقه"
            }
            AlertDialog.Builder(this).setTitle("گزارش استفاده — ۲۴ ساعت اخیر")
                .setMessage(report).setPositiveButton("بستن", null).show()
        } catch (e: Exception) { toast("خواندن گزارش استفاده ناموفق بود: ${e.message}") }
    }

    private fun installSelectedApk() {
        val apk = selected.firstOrNull { uri ->
            val name = try { DocumentFile.fromSingleUri(this, uri)?.name } catch (_: Exception) { null }
            name?.endsWith(".apk", ignoreCase = true) == true
        }
        if (apk == null) { toast("ابتدا یک فایل APK را انتخاب کنید."); return }
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            AlertDialog.Builder(this).setTitle("اجازه نصب برنامه لازم است")
                .setMessage("برای نصب APK انتخاب‌شده، اجازه Install Unknown Apps را برای DriveBridge فعال کنید.")
                .setPositiveButton("تنظیمات") { _, _ -> openSpecialAccess(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")) }
                .setNegativeButton("لغو", null).show()
            return
        }
        try {
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apk, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(intent)
        } catch (e: Exception) { toast("بازکردن نصب‌کننده APK ناموفق بود: ${e.message}") }
    }

    private fun openSpecialAccess(action: String, data: Uri? = null) {
        try {
            val intent = Intent(action).apply { if (data != null) this.data = data }
            startActivity(intent)
        } catch (_: Exception) {
            try { startActivity(Intent(Settings.ACTION_SETTINGS)) }
            catch (_: Exception) { toast("صفحه تنظیمات اندروید در دسترس نیست.") }
        }
    }

    private fun refreshStorageCapacity() {
        val info = storageInfoLabel ?: return
        val bar = storageBar ?: return
        try {
            val stats = StatFs(Environment.getDataDirectory().absolutePath)
            val total = stats.totalBytes.coerceAtLeast(0L)
            val free = stats.availableBytes.coerceIn(0L, total)
            val used = (total - free).coerceAtLeast(0L)
            val ratio = if (total > 0L) used.toDouble() / total.toDouble() else 0.0
            bar.progress = (ratio * 1000.0).toInt().coerceIn(0, 1000)
            info.text = "حافظه داخلی: کل ${formatBytes(total)} | مصرف‌شده ${formatBytes(used)} | آزاد ${formatBytes(free)}"
        } catch (_: Exception) {
            info.text = "ظرفیت حافظه داخلی در این دستگاه قابل خواندن نیست."
            bar.progress = 0
        }
    }

    private fun showTools() {
        val options = arrayOf("مجوزها و دسترسی‌های اندروید", "مخفی‌کردن نوار بالایی", "مخفی‌کردن نوار پایینی", "نمایش هر دو نوار", "نمایش فایل‌های مخفی / پنهان‌کردن آن‌ها", "جستجوی عمومی", "جستجو در پوشه فعلی و زیرشاخه‌های آن", "تنظیم رفتار فایل همنام هنگام کپی", "تغییر نمای فهرست / شبکه", "بررسی و تلاش مجدد اتصال", "دسته‌بندی فایل‌ها", "نمایش فایل‌های اخیر", "گروه‌بندی بر اساس چند دقیقه قبل", "علاقه‌مندی‌ها", "پاک‌کردن فیلتر و بازگشت به پوشه مبدأ", "Sort By / مرتب‌سازی", "فیلتر بر اساس Tag", "تغییر رنگ و آیکون پوشه", "افزودن یا ویرایش Tag انتخاب‌شده")
        AlertDialog.Builder(this).setTitle("Tools")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showAndroidAccessManager()
                    1 -> topToolsRow?.visibility = View.GONE
                    2 -> bottomToolsRow?.visibility = View.GONE
                    3 -> { topToolsRow?.visibility = View.VISIBLE; bottomToolsRow?.visibility = View.VISIBLE }
                    4 -> { showHiddenFiles = !showHiddenFiles; loadSourceEntries(); toast(if (showHiddenFiles) "فایل‌های مخفی نمایش داده می‌شوند" else "فایل‌های مخفی پنهان شدند") }
                    5 -> showSearch(global = true)
                    6 -> showSearch(global = false)
                    7 -> chooseConflictMode()
                    8 -> { gridView = !gridView; renderEntries(); toast(if (gridView) "نمای شبکه‌ای فعال شد" else "نمای فهرستی فعال شد") }
                    9 -> { refreshUsbStatus(); invalidateFolderCache(currentFolder?.uri); loadSourceEntries(forceRefresh = true); status.text = "در حال بررسی دسترسی حافظه‌ها…" }
                    10 -> showCategories()
                    11 -> showRecent()
                    12 -> configureAgeGrouping()
                    13 -> showFavorites()
                    14 -> { showingRecent = false; groupingIntervalMinutes = 0; activeTagFilter = ""; loadSourceEntries() }
                    15 -> showSortBy()
                    16 -> showTagFilters()
                    17 -> styleSelectedFolder()
                    18 -> editSelectedTags()
                }
            }.show()
    }

    private fun showCategories() {
        val labels = arrayOf("تصاویر", "ویدئوها", "موسیقی", "اسناد", "فایل‌های فشرده", "APKها", "فایل‌های بزرگ (بیش از 100MB)", "پوشه‌ها")
        AlertDialog.Builder(this).setTitle("دسته‌بندی").setItems(labels) { _, which ->
            val rootDoc = sourceUri?.let { DocumentFile.fromTreeUri(this, it) }
            if (rootDoc == null) { toast("ابتدا مبدأ را انتخاب کنید"); return@setItems }
            status.text = "در حال فیلتر دسته‌بندی…"
            worker.execute {
                val found = mutableListOf<DocumentFile>()
                val imageExt = setOf("jpg","jpeg","png","gif","webp","bmp","heic","avif")
                val videoExt = setOf("mp4","mkv","avi","mov","webm","3gp")
                val audioExt = setOf("mp3","m4a","aac","wav","flac","ogg")
                val docsExt = setOf("pdf","doc","docx","xls","xlsx","ppt","pptx","txt","rtf","odt")
                val zipExt = setOf("zip","rar","7z","tar","gz")
                val apkExt = setOf("apk","aab","xapk")
                fun scan(folder: DocumentFile, depth: Int) { if (depth > 30 || found.size >= 5000) return; try { folder.listFiles().forEach { d ->
                    val ext = (d.name ?: "").substringAfterLast('.', "").lowercase()
                    val match = when(which) { 0 -> ext in imageExt; 1 -> ext in videoExt; 2 -> ext in audioExt; 3 -> ext in docsExt; 4 -> ext in zipExt; 5 -> ext in apkExt; 6 -> d.isFile && d.length() >= 100L*1024*1024; else -> d.isDirectory }
                    if (match) found += d
                    if (d.isDirectory) scan(d, depth + 1)
                } } catch (_: Exception) { } }
                scan(rootDoc, 0)
                runOnUiThread { entries = found; selected.clear(); renderEntries(); currentPathLabel?.text = "دسته‌بندی: ${labels[which]}"; status.text = "${found.size} مورد" }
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
            }.setNegativeButton("Cancel", null).show()
    }

    private fun showSearch(global: Boolean? = null) {
        val input = EditText(this).apply {
            hint = "نام فایل یا پوشه"
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val scopes = arrayOf("جستجوی عمومی در کل مبدأ", "جستجو در پوشه فعلی و زیرشاخه‌ها")
        AlertDialog.Builder(this).setTitle("Search")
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
            .setNegativeButton("Cancel", null).show()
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
                    var itemDone = false
                    while (!itemDone && !cancelled.get()) {
                        try {
                            val previousConflictMode = conflictMode
                            if (transferAsMove) conflictMode = "rename" // never overwrite a destination during a move
                            val targetName = if (destination.findFile(item.name ?: "unnamed") == null) (item.name ?: "unnamed") else uniqueName(destination, item.name ?: "unnamed")
                            try {
                                copyNode(item, destination, { delta ->
                                    copied += delta
                                    val pct = if (total > 0) ((copied * 100) / total).toInt().coerceIn(0, 100) else 0
                                    runOnUiThread { progress.progress = pct; status.text = "انتقال: $pct٪  |  ${formatBytes(copied)} از ${formatBytes(total)}" }
                                })
                            } finally { conflictMode = previousConflictMode }
                            if (transferAsMove) {
                                val copiedTarget = destination.findFile(targetName) ?: error("نسخه مقصد پیدا نشد؛ مبدأ حفظ شد")
                                if (!verifyCopiedTree(item, copiedTarget)) error("بررسی مقصد ناموفق بود؛ مبدأ حفظ شد")
                                if (!item.delete()) error("مقصد تأیید شد اما حذف مبدأ ناموفق بود؛ هر دو نسخه حفظ شده‌اند")
                            }
                            completed++
                            itemDone = true
                        } catch (e: Exception) {
                            val rootsAvailable = treeIsReachable(src) && treeIsReachable(dst)
                            if (!rootsAvailable) {
                                if (!waitForStorageReconnect(src, dst)) break
                                // The current item is retried after the external storage
                                // provider becomes available again. Existing completed
                                // sibling items are never deleted.
                            } else {
                                errors++
                                runOnUiThread { status.text = "خطا در ${item.name}: ${e.message}" }
                                itemDone = true
                            }
                        }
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
                transferAsMove = false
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


    private fun treeIsReachable(uri: Uri): Boolean {
        return try {
            val tree = DocumentFile.fromTreeUri(this, uri)
            tree != null && tree.exists() && tree.isDirectory && tree.listFiles() != null
        } catch (_: Exception) { false }
    }

    // When Android's SAF provider temporarily loses an external drive, keep the
    // operation pending and poll both persisted tree grants until they are usable.
    private fun waitForStorageReconnect(source: Uri, destination: Uri): Boolean {
        runOnUiThread { status.text = "اتصال حافظه قطع شده؛ تلاش خودکار برای اتصال مجدد…" }
        while (!cancelled.get()) {
            if (treeIsReachable(source) && treeIsReachable(destination)) {
                runOnUiThread {
                    status.text = "حافظه دوباره در دسترس است؛ ادامه عملیات…"
                    refreshUsbStatus()
                }
                return true
            }
            try { Thread.sleep(2500) } catch (_: InterruptedException) { return false }
        }
        return false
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
        navigationGeneration.incrementAndGet()
        navigationWorker.shutdownNow()
        previewWorker.shutdownNow()
        worker.shutdownNow()
        super.onDestroy()
    }
}
