package com.zenderx.fileshare

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.media.AudioAttributes
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.ThumbnailUtils
import android.net.MacAddress
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.Editable
import android.text.TextUtils
import android.text.TextWatcher
import android.util.LruCache
import android.util.Size
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.MimeTypeMap
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.toBitmap
import com.google.android.gms.ads.AdError
import com.google.android.gms.ads.AdRequest
import com.google.android.gms.ads.AdSize
import com.google.android.gms.ads.AdView
import com.google.android.gms.ads.FullScreenContentCallback
import com.google.android.gms.ads.LoadAdError
import com.google.android.gms.ads.MobileAds
import com.google.android.gms.ads.interstitial.InterstitialAd
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

data class ShareItem(
    val title: String,
    val sizeBytes: Long,
    val mimeType: String,
    val uri: Uri?,
    val filePath: String?,
    val isApp: Boolean = false,
    val packageName: String? = null
)

class MainActivity : AppCompatActivity() {

    private val ioExecutor = Executors.newCachedThreadPool()
    private val thumbExecutor = Executors.newFixedThreadPool(3)
    private val transferPort = 8988
    private val streamBufferSize = 256 * 1024
    private val socketBufferSize = 1024 * 1024
    private val maxFilesPerBatch = 500

    // ===== ማስታወቂያ (AdMob) =====
    private var bannerAdView: AdView? = null
    private var interstitialAd: InterstitialAd? = null
    private var lastInterstitialTime = 0L

    // ሙከራ (debug) ግንባታ ላይ የGoogle ናሙና መታወቂያ፤ እውነተኛ (release) ግንባታ ላይ እውነተኛው
    private val useTestAds: Boolean
        get() = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    private val bannerUnitId: String
        get() = if (useTestAds) {
            "ca-app-pub-3940256099942544/6300978111"
        } else {
            "ca-app-pub-7108393771865616/6194733949"
        }

    private val interstitialUnitId: String
        get() = if (useTestAds) {
            "ca-app-pub-3940256099942544/1033173712"
        } else {
            "ca-app-pub-7108393771865616/4893260566"
        }

    private lateinit var tvStorageInfo: TextView
    private lateinit var btnQrConnect: Button
    private lateinit var tabReceived: Button
    private lateinit var tabApp: Button
    private lateinit var tabVideo: Button
    private lateinit var tabPhoto: Button
    private lateinit var tabMusic: Button
    private lateinit var tabFiles: Button
    private lateinit var etSearch: EditText
    private lateinit var tvStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var connectionPanel: LinearLayout
    private lateinit var tvConnectionHeader: TextView
    private lateinit var btnClosePanel: Button
    private lateinit var ivQrCode: ImageView
    private lateinit var tvQrInfo: TextView
    private lateinit var btnScanQr: Button
    private lateinit var lvPeers: ListView
    private lateinit var btnSend: Button
    private lateinit var btnTransferCenter: Button
    private lateinit var btnReceive: Button
    private lateinit var lvItems: ListView

    private lateinit var speedDashboardCard: LinearLayout
    private lateinit var tvBigTransferDirection: TextView
    private lateinit var tvBigSpeedValue: TextView
    private lateinit var tvBigProgressPercent: TextView
    private lateinit var tvBigFileName: TextView
    private lateinit var bigProgressBar: ProgressBar
    private lateinit var btnSelectAllToggle: Button
    private lateinit var btnPickDocumentFiles: Button

    // ፎቶ/ቪዲዮ/አፕ በሳጥን ረድፍ ለማሳየት
    private lateinit var gridItems: GridView
    private lateinit var gridAdapter: MediaGridAdapter

    private class GridHolder(
        val root: FrameLayout,
        val image: ImageView,
        val tint: View,
        val badge: TextView,
        val caption: TextView,
        val play: TextView,
        val glyph: TextView
    ) {
        var item: ShareItem? = null
    }

    private class ListHolder(
        val root: LinearLayout,
        val check: TextView,
        val title: TextView,
        val sub: TextView,
        val play: TextView
    ) {
        var item: ShareItem? = null
    }

    // ድንክዬ ምስሎች ማስቀመጫ (ደግመው እንዳይጫኑ)
    private val thumbCache = object : LruCache<String, Bitmap>(
        (Runtime.getRuntime().maxMemory() / 8L).toInt().coerceAtLeast(4 * 1024 * 1024)
    ) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    @Volatile
    private var currentTab = "APP"
    private val allTabItems = mutableListOf<ShareItem>()
    private val filteredItems = mutableListOf<ShareItem>()
    private val selectedItems = linkedMapOf<String, ShareItem>()
    private lateinit var itemAdapter: ShareItemAdapter

    private val peers = mutableListOf<WifiP2pDevice>()
    private lateinit var peerAdapter: ArrayAdapter<String>

    private var wifiP2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var p2pReceiver: BroadcastReceiver? = null

    @Volatile
    private var connectedPeerIp: String? = null

    @Volatile
    private var isGroupOwner = false

    private val serverRunning = AtomicBoolean(false)

    @Volatile
    private var activeServerSocket: ServerSocket? = null

    private val sentCount = AtomicInteger(0)
    private val receivedCount = AtomicInteger(0)
    private val totalTransferredBytes = AtomicLong(0L)

    private var audioPlayer: MediaPlayer? = null
    private var currentPlayingTitle: String? = null
    private var pendingInstallItem: ShareItem? = null
    private var hideDashboardRunnable: Runnable? = null

    // ከSettings ስንመለስ ዝርዝሩን ለማደስ
    private var waitingForSettings = false

    // ፍጥነት፦ ማስተላለፍ ሲካሄድ ስክሪንና Wi-Fi እንዳይተኙ
    private var wifiLock: WifiManager.WifiLock? = null
    private val activeTransfers = AtomicInteger(0)

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updateStorageInfo()
        if (!hasMediaAccess(currentTab)) {
            showOpenSettingsDialog()
        }
        loadItemsForTab(currentTab)
    }

    private val qrScanLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            val scanResult = result.data?.getStringExtra("SCAN_RESULT")
                ?: result.data?.getStringExtra("result")
            if (!scanResult.isNullOrBlank()) {
                handleScannedQrData(scanResult)
            }
        }
    }

    private val uninstallLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        loadItemsForTab(currentTab)
        updateStorageInfo()
    }

    private val documentPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        var added = 0
        for (uri in uris) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            } catch (_: Exception) {
            }
            val item = querySingleDocumentUri(uri) ?: continue
            selectedItems[itemKey(item)] = item
            if (currentTab == "FILES" && allTabItems.none { it.uri == uri }) {
                allTabItems.add(0, item)
            }
            added++
        }
        if (added > 0) {
            if (currentTab == "FILES") {
                filterItems(etSearch.text?.toString().orEmpty())
            }
            updateSendButton()
            Toast.makeText(this, "$added document(s) selected for send", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            MobileAds.initialize(this) {}
            loadInterstitialAd()
            bindViews()
            setupBigSpeedDashboardAndControls()
            setupGrid()
            setupAdapters()
            setupListeners()
            applyTabLayout("APP")
            setupWifiDirect()
            requestNeededPermissions()
            updateStorageInfo()
            generateRealDeviceQr()
            startReceiveServerIfNeeded()
            loadItemsForTab("APP")
            updateStatus("Ready — Tap items to select multiple, hold for more options")
        } catch (ex: Exception) {
            Toast.makeText(this, "Startup error: ${ex.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP,
            value.toFloat(),
            resources.displayMetrics
        ).toInt()
    }

    private fun itemKey(item: ShareItem): String {
        return item.filePath ?: item.uri?.toString() ?: item.title
    }

    private fun isVideoItem(item: ShareItem): Boolean {
        val lower = item.title.lowercase(Locale.US)
        return item.mimeType.startsWith("video/") ||
            lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".3gp") ||
            lower.endsWith(".avi") || lower.endsWith(".webm")
    }

    private fun isAudioItem(item: ShareItem): Boolean {
        val lower = item.title.lowercase(Locale.US)
        return item.mimeType.startsWith("audio/") ||
            lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".wav") ||
            lower.endsWith(".ogg") || lower.endsWith(".aac") || lower.endsWith(".flac")
    }

    // ▶ ሲነካ ቪዲዮ ወይም ሙዚቃ ወዲያው ይጫወታል
    private fun playItemInApp(item: ShareItem) {
        when {
            isVideoItem(item) -> playVideoInApp(item)
            isAudioItem(item) -> playAudioInApp(item)
        }
    }

    private fun bindViews() {
        tvStorageInfo = findViewById(R.id.tvStorageInfo)
        btnQrConnect = findViewById(R.id.btnQrConnect)
        tabReceived = findViewById(R.id.tabReceived)
        tabApp = findViewById(R.id.tabApp)
        tabVideo = findViewById(R.id.tabVideo)
        tabPhoto = findViewById(R.id.tabPhoto)
        tabMusic = findViewById(R.id.tabMusic)
        tabFiles = findViewById(R.id.tabFiles)
        etSearch = findViewById(R.id.etSearch)
        tvStatus = findViewById(R.id.tvStatus)
        progressBar = findViewById(R.id.progressBar)
        connectionPanel = findViewById(R.id.connectionPanel)
        tvConnectionHeader = findViewById(R.id.tvConnectionHeader)
        btnClosePanel = findViewById(R.id.btnClosePanel)
        ivQrCode = findViewById(R.id.ivQrCode)
        tvQrInfo = findViewById(R.id.tvQrInfo)
        btnScanQr = findViewById(R.id.btnScanQr)
        lvPeers = findViewById(R.id.lvPeers)
        btnSend = findViewById(R.id.btnSend)
        btnTransferCenter = findViewById(R.id.btnTransferCenter)
        btnReceive = findViewById(R.id.btnReceive)
        lvItems = findViewById(R.id.lvItems)
    }

    private fun setupBigSpeedDashboardAndControls() {
        val parentLayout = lvItems.parent as? ViewGroup ?: return
        val listIndex = parentLayout.indexOfChild(lvItems)

        val selectionBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setBackgroundColor(Color.parseColor("#16211D"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val tvHint = TextView(this).apply {
            text = "Tap = Select • ▶ = Play • Hold = More"
            setTextColor(Color.parseColor("#A7F3D0"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        btnPickDocumentFiles = Button(this).apply {
            text = "+ Docs/PDF"
            textSize = 11f
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#0284C7"))
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                documentPickerLauncher.launch(arrayOf("*/*"))
            }
        }

        btnSelectAllToggle = Button(this).apply {
            text = "Select All"
            textSize = 11f
            setBackgroundColor(Color.parseColor("#0D9488"))
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setOnClickListener { toggleSelectAllVisible() }
        }

        selectionBar.addView(tvHint)
        selectionBar.addView(btnPickDocumentFiles)
        selectionBar.addView(btnSelectAllToggle)

        speedDashboardCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#064E3B"))
            setPadding(dp(16), dp(12), dp(16), dp(12))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(10), dp(6), dp(10), dp(6))
            }
        }

        tvBigTransferDirection = TextView(this).apply {
            text = "SENDING FILES"
            setTextColor(Color.parseColor("#6EE7B7"))
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
        }

        val metricsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        tvBigSpeedValue = TextView(this).apply {
            text = "0.0 MB/s"
            setTextColor(Color.WHITE)
            textSize = 32f
            setTypeface(null, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        tvBigProgressPercent = TextView(this).apply {
            text = "0%"
            setTextColor(Color.parseColor("#34D399"))
            textSize = 26f
            setTypeface(null, Typeface.BOLD)
        }

        metricsRow.addView(tvBigSpeedValue)
        metricsRow.addView(tvBigProgressPercent)

        tvBigFileName = TextView(this).apply {
            text = "Preparing transfer..."
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 14f
            maxLines = 1
            setPadding(0, dp(4), 0, dp(6))
        }

        bigProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(12)
            )
        }

        speedDashboardCard.addView(tvBigTransferDirection)
        speedDashboardCard.addView(metricsRow)
        speedDashboardCard.addView(tvBigFileName)
        speedDashboardCard.addView(bigProgressBar)

        parentLayout.addView(speedDashboardCard, listIndex)
        parentLayout.addView(selectionBar, listIndex + 1)

        // ባነር ማስታወቂያ (ከታች)
        val banner = AdView(this).apply {
            setAdSize(AdSize.BANNER)
            adUnitId = bannerUnitId
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(10), dp(4), dp(10), dp(4))
            }
            loadAd(AdRequest.Builder().build())
        }
        bannerAdView = banner
        parentLayout.addView(banner)
    }

    // ===== ሳጥን ረድፍ (Grid) =====

    private fun setupGrid() {
        gridItems = GridView(this).apply {
            numColumns = 3
            stretchMode = GridView.STRETCH_COLUMN_WIDTH
            horizontalSpacing = dp(3)
            verticalSpacing = dp(3)
            setBackgroundColor(Color.parseColor("#121619"))
            selector = ColorDrawable(Color.TRANSPARENT)
            visibility = View.GONE
        }

        val parentLayout = lvItems.parent as? ViewGroup ?: return
        val lp = lvItems.layoutParams
        val newLp: ViewGroup.LayoutParams = when (lp) {
            is LinearLayout.LayoutParams -> LinearLayout.LayoutParams(lp)
            is ViewGroup.MarginLayoutParams -> ViewGroup.MarginLayoutParams(lp)
            else -> ViewGroup.LayoutParams(lp)
        }
        parentLayout.addView(gridItems, parentLayout.indexOfChild(lvItems) + 1, newLp)
    }

    private fun applyTabLayout(tab: String) {
        val useGrid = (tab == "APP" || tab == "VIDEO" || tab == "PHOTO") && gridItems.parent != null
        if (useGrid) {
            gridItems.numColumns = if (tab == "APP") 4 else 3
            gridItems.visibility = View.VISIBLE
            lvItems.visibility = View.GONE
        } else {
            gridItems.visibility = View.GONE
            lvItems.visibility = View.VISIBLE
        }
    }

    private fun refreshLists() {
        itemAdapter.notifyDataSetChanged()
        if (::gridAdapter.isInitialized) gridAdapter.notifyDataSetChanged()
    }

    private fun cellSizePx(): Int {
        val cols = gridItems.numColumns.coerceAtLeast(1)
        val gap = dp(3)
        return ((resources.displayMetrics.widthPixels - gap * (cols - 1)) / cols).coerceAtLeast(dp(60))
    }

    private fun circleDrawable(fillHex: String, strokeHex: String): GradientDrawable {
        return GradientDrawable().apply {
            setShape(GradientDrawable.OVAL)
            setColor(Color.parseColor(fillHex))
            setStroke(dp(2), Color.parseColor(strokeHex))
        }
    }

    private fun createGridCell(): GridHolder {
        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#1E293B"))
        }
        val image = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            scaleType = ImageView.ScaleType.CENTER_CROP
        }
        val glyph = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            gravity = Gravity.CENTER
            text = "🖼"
            textSize = 30f
            setTextColor(Color.parseColor("#64748B"))
            visibility = View.GONE
        }
        val tint = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.parseColor("#6610B981"))
            visibility = View.GONE
        }
        val caption = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            setBackgroundColor(Color.parseColor("#99000000"))
            setTextColor(Color.WHITE)
            textSize = 10f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(4), dp(2), dp(4), dp(2))
        }
        val play = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER)
            gravity = Gravity.CENTER
            text = "▶"
            textSize = 18f
            setTextColor(Color.WHITE)
            background = circleDrawable("#99000000", "#FFFFFF")
            visibility = View.GONE
        }
        val badge = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                dp(24),
                dp(24),
                Gravity.TOP or Gravity.END
            ).apply {
                setMargins(0, dp(4), dp(4), 0)
            }
            gravity = Gravity.CENTER
            textSize = 14f
            setTextColor(Color.WHITE)
            setTypeface(null, Typeface.BOLD)
        }
        root.addView(image)
        root.addView(glyph)
        root.addView(tint)
        root.addView(caption)
        root.addView(play)
        root.addView(badge)

        val holder = GridHolder(root, image, tint, badge, caption, play, glyph)
        play.setOnClickListener {
            holder.item?.let { playItemInApp(it) }
        }
        root.tag = holder
        return holder
    }

    private fun createListRow(): ListHolder {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val check = TextView(this).apply {
            textSize = 20f
            setPadding(0, 0, dp(10), 0)
        }
        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val title = TextView(this).apply {
            textSize = 14f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        textCol.addView(title)
        textCol.addView(sub)

        val play = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginStart = dp(8)
            }
            gravity = Gravity.CENTER
            text = "▶"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = circleDrawable("#117A4A", "#10B981")
            visibility = View.GONE
        }

        root.addView(check)
        root.addView(textCol)
        root.addView(play)

        val holder = ListHolder(root, check, title, sub, play)
        play.setOnClickListener {
            holder.item?.let { playItemInApp(it) }
        }
        root.tag = holder
        return holder
    }

    // ድንክዬ ምስል ወይም የአፕ አዶ መጫን (ከUI ክር ውጪ ይሠራል)
    private fun loadThumbnailBitmap(item: ShareItem, sizePx: Int): Bitmap? {
        return try {
            val pkg = item.packageName
            if (item.isApp && !pkg.isNullOrBlank()) {
                val side = minOf(sizePx, 192)
                packageManager.getApplicationIcon(pkg).toBitmap(side, side)
            } else if (item.mimeType.startsWith("image/") || item.mimeType.startsWith("video/")) {
                loadMediaThumbnail(item, sizePx)
            } else {
                null
            }
        } catch (_: Throwable) {
            null
        }
    }

    // አንድ መንገድ ቢከሽፍ ቀጣዩን ይሞክራል
    @Suppress("DEPRECATION")
    private fun loadMediaThumbnail(item: ShareItem, sizePx: Int): Bitmap? {
        val isVideo = item.mimeType.startsWith("video/") || isVideoItem(item)
        val uri = item.uri

        // 1) የሥርዓቱ ድንክዬ (አንድሮይድ 10+)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri != null && uri.scheme == "content") {
            try {
                return contentResolver.loadThumbnail(uri, Size(sizePx, sizePx), null)
            } catch (_: Throwable) {
            }
        }

        // 2) ከይዘቱ በቀጥታ መሳል
        if (uri != null && uri.scheme == "content") {
            try {
                val bmp = if (isVideo) videoFrameFromUri(uri) else decodeSampledFromUri(uri, sizePx)
                if (bmp != null) return scaleDown(bmp, sizePx)
            } catch (_: Throwable) {
            }
        }

        // 3) ከፋይል መንገድ
        val path = item.filePath
        if (path != null && File(path).exists()) {
            try {
                val bmp = if (isVideo) {
                    ThumbnailUtils.createVideoThumbnail(path, MediaStore.Video.Thumbnails.MINI_KIND)
                } else {
                    decodeSampledBitmap(path, sizePx)
                }
                if (bmp != null) return bmp
            } catch (_: Throwable) {
            }
        }
        return null
    }

    private fun videoFrameFromUri(uri: Uri): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(this, uri)
            retriever.getFrameAtTime(1_000_000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: retriever.getFrameAtTime(0L)
        } catch (_: Throwable) {
            null
        } finally {
            try {
                retriever.release()
            } catch (_: Throwable) {
            }
        }
    }

    private fun decodeSampledFromUri(uri: Uri, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun decodeSampledBitmap(path: String, targetPx: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeFile(path, opts)
    }

    private fun scaleDown(src: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(src.width, src.height)
        if (longest <= maxSide || longest == 0) return src
        val scale = maxSide.toFloat() / longest.toFloat()
        val w = (src.width * scale).toInt().coerceAtLeast(1)
        val h = (src.height * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, w, h, true)
    }

    private fun showBigSpeedDashboard(
        direction: String,
        fileName: String,
        speedMb: Double,
        percent: Int
    ) {
        hideDashboardRunnable?.let { speedDashboardCard.removeCallbacks(it) }
        speedDashboardCard.visibility = View.VISIBLE
        tvBigTransferDirection.text = direction
        tvBigSpeedValue.text = String.format(Locale.US, "%.1f MB/s", speedMb)
        tvBigProgressPercent.text = "$percent%"
        tvBigFileName.text = fileName
        bigProgressBar.progress = percent.coerceIn(0, 100)
    }

    private fun setupAdapters() {
        itemAdapter = ShareItemAdapter(this, filteredItems)
        lvItems.adapter = itemAdapter

        gridAdapter = MediaGridAdapter(this, filteredItems)
        gridItems.adapter = gridAdapter

        peerAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        lvPeers.adapter = peerAdapter
    }

    private fun setupListeners() {
        val tabMap = mapOf(
            "RECEIVED" to tabReceived,
            "APP" to tabApp,
            "VIDEO" to tabVideo,
            "PHOTO" to tabPhoto,
            "MUSIC" to tabMusic,
            "FILES" to tabFiles
        )

        tabMap.forEach { (tabName, button) ->
            button.setOnClickListener {
                currentTab = tabName
                btnPickDocumentFiles.visibility = if (tabName == "FILES") View.VISIBLE else View.GONE
                highlightActiveTab(tabMap, tabName)
                applyTabLayout(tabName)
                filteredItems.clear()
                refreshLists()
                if (hasMediaAccess(tabName)) {
                    loadItemsForTab(tabName)
                } else {
                    ensureMediaPermission(tabName)
                }
            }
        }
        highlightActiveTab(tabMap, "APP")

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                filterItems(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        btnQrConnect.setOnClickListener {
            toggleConnectionPanel(show = connectionPanel.visibility != View.VISIBLE)
            discoverPeers()
        }

        btnClosePanel.setOnClickListener {
            toggleConnectionPanel(show = false)
        }

        btnScanQr.setOnClickListener {
            startQrScanner()
        }

        btnTransferCenter.setOnClickListener {
            showSendReceiveChooserDialog()
        }

        btnSend.setOnClickListener {
            if (selectedItems.isEmpty()) {
                Toast.makeText(this, "Tap items in the list to select them first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val targetIp = connectedPeerIp
            if (!targetIp.isNullOrBlank()) {
                sendSelectedFilesToPeer(targetIp)
            } else {
                promptDirectIpOrConnect()
            }
        }

        btnReceive.setOnClickListener {
            startReceiveServerIfNeeded()
            toggleConnectionPanel(show = true)
            discoverPeers()
            btnReceive.text = "RECEIVING ✓"
            btnReceive.setBackgroundColor(Color.parseColor("#059669"))
            updateStatus("Receive Ready — Approval prompt will appear when a sender connects")
        }

        lvItems.setOnItemClickListener { _, _, position, _ ->
            if (position !in filteredItems.indices) return@setOnItemClickListener
            toggleItemSelection(filteredItems[position])
        }

        lvItems.setOnItemLongClickListener { _, _, position, _ ->
            if (position !in filteredItems.indices) return@setOnItemLongClickListener true
            showItemActionDialog(filteredItems[position])
            true
        }

        gridItems.setOnItemClickListener { _, _, position, _ ->
            if (position !in filteredItems.indices) return@setOnItemClickListener
            toggleItemSelection(filteredItems[position])
        }

        gridItems.setOnItemLongClickListener { _, _, position, _ ->
            if (position !in filteredItems.indices) return@setOnItemLongClickListener true
            showItemActionDialog(filteredItems[position])
            true
        }

        lvPeers.setOnItemClickListener { _, _, position, _ ->
            if (position in peers.indices) {
                connectToPeer(peers[position])
            }
        }
    }

    private fun updateSendButton() {
        btnSend.text = "SEND (${selectedItems.size})"
        if (selectedItems.isNotEmpty()) {
            val total = selectedItems.values.sumOf { it.sizeBytes }
            updateStatus("Selected ${selectedItems.size} • ${formatSize(total)}")
        }
    }

    private fun toggleSelectAllVisible() {
        if (filteredItems.isEmpty()) return
        val allVisibleSelected = filteredItems.all { item ->
            selectedItems.containsKey(itemKey(item))
        }
        if (allVisibleSelected) {
            filteredItems.forEach { item ->
                selectedItems.remove(itemKey(item))
            }
            btnSelectAllToggle.text = "Select All"
        } else {
            filteredItems.forEach { item ->
                selectedItems[itemKey(item)] = item
            }
            btnSelectAllToggle.text = "Clear All"
        }
        updateSendButton()
        refreshLists()
    }

    private fun promptDirectIpOrConnect() {
        val input = EditText(this).apply {
            hint = "Peer IP (default Wi-Fi Direct host: 192.168.49.1)"
        }
        toggleConnectionPanel(show = true)
        discoverPeers()
        AlertDialog.Builder(this)
            .setTitle("Send (${selectedItems.size} selected)")
            .setMessage("Tap a discovered device in the list, scan QR, or enter Peer IP:")
            .setView(input)
            .setPositiveButton("Send Now") { _, _ ->
                val ip = input.text?.toString()?.trim().orEmpty().ifEmpty { "192.168.49.1" }
                connectedPeerIp = ip
                sendSelectedFilesToPeer(ip)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showItemActionDialog(item: ShareItem) {
        val isSelected = selectedItems.containsKey(itemKey(item))
        val selectLabel = if (isSelected) "Deselect" else "Select for Send"
        val lower = item.title.lowercase(Locale.US)
        val isApk = item.isApp || lower.endsWith(".apk") ||
            item.mimeType == "application/vnd.android.package-archive"
        val isImage = item.mimeType.startsWith("image/") ||
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp")

        val actions = mutableListOf<String>()
        actions.add(selectLabel)

        if (isVideoItem(item)) actions.add("Play Video in ZenderX")
        if (isAudioItem(item)) actions.add("Play Music in ZenderX")
        if (isImage) actions.add("View Photo in ZenderX")
        if (isApk) actions.add("Install APK")
        if (item.isApp && !item.packageName.isNullOrBlank() && item.packageName != packageName) {
            actions.add("Uninstall App")
        }
        actions.add("Share File")
        actions.add("Open with External App")
        if (!item.isApp && (!item.filePath.isNullOrBlank() || item.uri != null)) {
            actions.add("Delete File")
        }

        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    selectLabel -> toggleItemSelection(item)
                    "Play Video in ZenderX" -> playVideoInApp(item)
                    "Play Music in ZenderX" -> playAudioInApp(item)
                    "View Photo in ZenderX" -> viewPhotoInApp(item)
                    "Install APK" -> installApkItem(item)
                    "Uninstall App" -> uninstallAppItem(item)
                    "Share File" -> shareItem(item)
                    "Open with External App" -> openItemExternal(item)
                    "Delete File" -> deleteLocalFileItem(item)
                }
            }
            .show()
    }

    private fun viewPhotoInApp(item: ShareItem) {
        val uri = resolvePlayableUri(item) ?: return
        ioExecutor.execute {
            val bitmap: Bitmap? = try {
                contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
            } catch (_: Exception) {
                null
            }

            runOnUiThread {
                if (bitmap == null) {
                    openItemExternal(item)
                    return@runOnUiThread
                }
                val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
                val container = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.BLACK)
                }
                val btnClose = Button(this).apply {
                    text = "Close Photo"
                    setBackgroundColor(Color.parseColor("#10B981"))
                    setTextColor(Color.WHITE)
                    setOnClickListener { dialog.dismiss() }
                }
                val imageView = ImageView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        0,
                        1f
                    )
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    setImageBitmap(bitmap)
                }
                container.addView(btnClose)
                container.addView(imageView)
                dialog.setContentView(container)
                dialog.show()
            }
        }
    }

    private fun shareItem(item: ShareItem) {
        try {
            val targetUri = getShareableUri(item) ?: return
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = item.mimeType.ifBlank { "*/*" }
                putExtra(Intent.EXTRA_STREAM, targetUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, "Share via"))
        } catch (ex: Exception) {
            Toast.makeText(this, "Share error: ${ex.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteLocalFileItem(item: ShareItem) {
        AlertDialog.Builder(this)
            .setTitle("Delete File")
            .setMessage("Delete ${item.title}?")
            .setPositiveButton("Delete") { _, _ ->
                var deleted = false
                if (!item.filePath.isNullOrBlank()) {
                    val file = File(item.filePath)
                    if (file.exists()) {
                        deleted = file.delete()
                    }
                }
                if (!deleted && item.uri != null && item.uri.scheme == "content") {
                    try {
                        deleted = contentResolver.delete(item.uri, null, null) > 0
                    } catch (_: Exception) {
                    }
                }
                if (deleted) {
                    selectedItems.remove(itemKey(item))
                    updateSendButton()
                    loadItemsForTab(currentTab)
                    updateStorageInfo()
                    Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Could not delete file", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun getShareableUri(item: ShareItem): Uri? {
        if (!item.filePath.isNullOrBlank()) {
            val f = File(item.filePath)
            if (f.exists()) {
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    FileProvider.getUriForFile(this, "${packageName}.fileprovider", f)
                } else {
                    Uri.fromFile(f)
                }
            }
        }
        return item.uri
    }

    private fun playVideoInApp(item: ShareItem) {
        stopAudioPlayer()
        val uri = resolvePlayableUri(item) ?: return
        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
        }
        val btnClose = Button(this).apply {
            text = "Close Player"
            setBackgroundColor(Color.parseColor("#10B981"))
            setTextColor(Color.WHITE)
        }
        val videoView = VideoView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
            setVideoURI(uri)
            val controller = MediaController(this@MainActivity)
            controller.setAnchorView(this)
            setMediaController(controller)
        }
        btnClose.setOnClickListener {
            try {
                videoView.stopPlayback()
            } catch (_: Exception) {
            }
            dialog.dismiss()
        }
        dialog.setOnDismissListener {
            try {
                videoView.stopPlayback()
            } catch (_: Exception) {
            }
        }
        container.addView(btnClose)
        container.addView(videoView)
        dialog.setContentView(container)
        dialog.show()
        videoView.setOnPreparedListener { videoView.start() }
    }

    private fun playAudioInApp(item: ShareItem) {
        stopAudioPlayer()
        val uri = resolvePlayableUri(item) ?: return
        try {
            updateStatus("Loading music: ${item.title}...")
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setDataSource(this@MainActivity, uri)
                setOnPreparedListener { player ->
                    player.start()
                    currentPlayingTitle = item.title
                    updateStatus("Playing music: ${item.title}")
                }
                setOnErrorListener { _, _, _ ->
                    Toast.makeText(this@MainActivity, "Cannot play audio file", Toast.LENGTH_SHORT).show()
                    stopAudioPlayer()
                    true
                }
                setOnCompletionListener {
                    currentPlayingTitle = null
                    updateStatus("Finished playing: ${item.title}")
                }
                prepareAsync()
            }
            audioPlayer = mp

            val dialog = AlertDialog.Builder(this)
                .setTitle("Now Playing")
                .setMessage(item.title)
                .setPositiveButton("Pause / Resume", null)
                .setNeutralButton("Stop Music") { _, _ -> stopAudioPlayer() }
                .setNegativeButton("Hide", null)
                .create()

            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val player = audioPlayer ?: return@setOnClickListener
                try {
                    if (player.isPlaying) {
                        player.pause()
                        updateStatus("Paused: ${item.title}")
                    } else {
                        player.start()
                        updateStatus("Playing music: ${item.title}")
                    }
                } catch (_: Exception) {
                }
            }
        } catch (ex: Exception) {
            Toast.makeText(this, "Audio error: ${ex.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun stopAudioPlayer() {
        try {
            audioPlayer?.stop()
            audioPlayer?.release()
        } catch (_: Exception) {
        } finally {
            audioPlayer = null
            currentPlayingTitle = null
        }
    }

    // ደህንነቱ የተጠበቀ የይዘት አድራሻ (content://) ይመረጣል
    private fun resolvePlayableUri(item: ShareItem): Uri? {
        item.uri?.let { return it }
        if (!item.filePath.isNullOrBlank()) {
            val f = File(item.filePath)
            if (f.exists()) return Uri.fromFile(f)
        }
        return null
    }

    private fun installApkItem(item: ShareItem) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                pendingInstallItem = item
                Toast.makeText(
                    this,
                    "Allow 'Install unknown apps' for ZenderX, then return",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(
                    Intent(
                        Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:$packageName")
                    )
                )
                return
            }
            val apkUri = getShareableUri(item) ?: return
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (ex: Exception) {
            Toast.makeText(this, "Install error: ${ex.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun uninstallAppItem(item: ShareItem) {
        val pkg = item.packageName
        if (pkg.isNullOrBlank() || pkg == packageName) return
        try {
            uninstallLauncher.launch(Intent(Intent.ACTION_DELETE, Uri.parse("package:$pkg")))
        } catch (ex: Exception) {
            Toast.makeText(this, "Uninstall error: ${ex.message}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onResume() {
        super.onResume()
        bannerAdView?.resume()
        val pending = pendingInstallItem
        if (pending != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())) {
            pendingInstallItem = null
            installApkItem(pending)
        }
        // ከSettings ሲመለሱ ዝርዝሩን እንደገና ጫን
        if (waitingForSettings) {
            waitingForSettings = false
            loadItemsForTab(currentTab)
        }
    }

    override fun onPause() {
        bannerAdView?.pause()
        super.onPause()
    }

    private fun highlightActiveTab(tabMap: Map<String, Button>, activeKey: String) {
        tabMap.forEach { (key, btn) ->
            btn.setBackgroundColor(
                Color.parseColor(if (key == activeKey) "#10B981" else "#0A5936")
            )
        }
    }

    private fun toggleConnectionPanel(show: Boolean) {
        connectionPanel.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun showSendReceiveChooserDialog() {
        val summary = "Sent: ${sentCount.get()} | Received: ${receivedCount.get()} | Total: ${formatSize(totalTransferredBytes.get())}"
        val options = arrayOf(
            "Send selected files (${selectedItems.size})",
            "Receive mode (Continuous auto-save)",
            "Scan QR Code",
            if (audioPlayer != null) "Stop background music (${currentPlayingTitle.orEmpty()})" else "Enter Peer IP manually"
        )
        AlertDialog.Builder(this)
            .setTitle("ZenderX Transfer Center")
            .setMessage(summary)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> btnSend.performClick()
                    1 -> btnReceive.performClick()
                    2 -> startQrScanner()
                    3 -> {
                        if (audioPlayer != null) stopAudioPlayer()
                        else promptDirectIpOrConnect()
                    }
                }
            }
            .show()
    }

    private fun toggleItemSelection(item: ShareItem) {
        val key = itemKey(item)
        if (selectedItems.containsKey(key)) {
            selectedItems.remove(key)
        } else {
            selectedItems[key] = item
        }
        updateSendButton()
        refreshLists()
    }

    private fun openItemExternal(item: ShareItem) {
        try {
            val targetUri = getShareableUri(item) ?: return
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(targetUri, item.mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(Intent.createChooser(intent, "Open with"))
        } catch (ex: Exception) {
            Toast.makeText(this, "No app found: ${ex.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateStorageInfo() {
        try {
            val stat = StatFs(Environment.getExternalStorageDirectory().path)
            val totalBytes = stat.blockCountLong * stat.blockSizeLong
            val freeBytes = stat.availableBlocksLong * stat.blockSizeLong
            val gb = 1024.0 * 1024.0 * 1024.0
            val freeGb = String.format(Locale.US, "%.1f", freeBytes / gb)
            val totalGb = String.format(Locale.US, "%.1f", totalBytes / gb)
            tvStorageInfo.text = "Free: $freeGb / $totalGb GB"
        } catch (_: Exception) {
            tvStorageInfo.text = "Storage: Ready"
        }
    }

    private fun formatSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = 1024.0
        val mb = kb * 1024.0
        val gb = mb * 1024.0
        return when {
            bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    private fun loadItemsForTab(tab: String) {
        ioExecutor.execute {
            val loaded = mutableListOf<ShareItem>()
            try {
                when (tab) {
                    "RECEIVED" -> loadReceivedItems(loaded)
                    "APP" -> loadInstalledApps(loaded)
                    "VIDEO" -> loadMediaItems(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, "video/*", loaded)
                    "PHOTO" -> loadMediaItems(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, "image/*", loaded)
                    "MUSIC" -> loadMediaItems(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, "audio/*", loaded)
                    "FILES" -> loadDocumentAndDownloadFiles(loaded)
                }
            } catch (ex: Exception) {
                updateStatus("Load info ($tab): ${ex.message}")
            }

            runOnUiThread {
                // ተጠቃሚው ወደ ሌላ ትር ከተሸጋገረ የድሮውን ውጤት አታሳይ
                if (tab != currentTab) return@runOnUiThread
                allTabItems.clear()
                allTabItems.addAll(loaded)
                btnSelectAllToggle.text = "Select All"
                filterItems(etSearch.text?.toString().orEmpty())

                if (loaded.isEmpty() && tab != "APP") {
                    val reason = if (!hasMediaAccess(tab)) " — permission missing" else ""
                    updateStatus("No items found in $tab$reason")
                }
            }
        }
    }

    private fun loadInstalledApps(out: MutableList<ShareItem>) {
        val pm = packageManager
        val packages = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.getInstalledApplications(PackageManager.ApplicationInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.getInstalledApplications(0)
        }

        for (appInfo in packages) {
            val isSystem = (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSystem) continue
            val label = pm.getApplicationLabel(appInfo)?.toString() ?: appInfo.packageName
            val apkPath = appInfo.sourceDir ?: continue
            val apkFile = File(apkPath)
            if (!apkFile.exists()) continue
            out.add(
                ShareItem(
                    title = "$label (${appInfo.packageName})",
                    sizeBytes = apkFile.length(),
                    mimeType = "application/vnd.android.package-archive",
                    uri = null,
                    filePath = apkFile.absolutePath,
                    isApp = true,
                    packageName = appInfo.packageName
                )
            )
        }
        out.sortBy { it.title.lowercase(Locale.US) }
    }

    private fun loadMediaItems(collectionUri: Uri, defaultMime: String, out: MutableList<ShareItem>) {
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.DATA
        )
        contentResolver.query(
            collectionUri,
            projection,
            null,
            null,
            "${MediaStore.MediaColumns.DATE_ADDED} DESC"
        )?.use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val mimeCol = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
            val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)

            while (cursor.moveToNext()) {
                val id = cursor.getLong(idCol)
                val name = cursor.getString(nameCol) ?: "File_$id"
                val size = cursor.getLong(sizeCol)
                val mime = if (mimeCol >= 0) cursor.getString(mimeCol) ?: defaultMime else defaultMime
                val path = if (dataCol >= 0) cursor.getString(dataCol) else null
                val contentUri = Uri.withAppendedPath(collectionUri, id.toString())
                out.add(ShareItem(name, size, mime, contentUri, path))
            }
        }
    }

    private fun loadDocumentAndDownloadFiles(out: MutableList<ShareItem>) {
        for (perm in contentResolver.persistedUriPermissions) {
            if (perm.isReadPermission) {
                querySingleDocumentUri(perm.uri)?.let { out.add(it) }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            loadMediaItems(MediaStore.Downloads.EXTERNAL_CONTENT_URI, "*/*", out)
        } else {
            loadMediaItems(MediaStore.Files.getContentUri("external"), "*/*", out)
        }
    }

    private fun querySingleDocumentUri(uri: Uri): ShareItem? {
        return try {
            contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (!cursor.moveToFirst()) return null
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                val name = if (nameIdx >= 0) cursor.getString(nameIdx) else (uri.lastPathSegment ?: "Document")
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                val mime = contentResolver.getType(uri) ?: guessMimeType(name)
                ShareItem(
                    title = name,
                    sizeBytes = size,
                    mimeType = mime,
                    uri = uri,
                    filePath = null,
                    isApp = mime == "application/vnd.android.package-archive"
                )
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun loadReceivedItems(out: MutableList<ShareItem>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val projection = arrayOf(
                MediaStore.Downloads._ID,
                MediaStore.Downloads.DISPLAY_NAME,
                MediaStore.Downloads.SIZE,
                MediaStore.Downloads.MIME_TYPE,
                MediaStore.Downloads.RELATIVE_PATH
            )
            val selection = "${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
            val selectionArgs = arrayOf("%ZenderX%")
            contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                "${MediaStore.Downloads.DATE_ADDED} DESC"
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.Downloads.SIZE)
                val mimeCol = cursor.getColumnIndex(MediaStore.Downloads.MIME_TYPE)

                while (cursor.moveToNext()) {
                    val id = cursor.getLong(idCol)
                    val name = cursor.getString(nameCol) ?: "Received_$id"
                    val size = cursor.getLong(sizeCol)
                    val mime = if (mimeCol >= 0) cursor.getString(mimeCol) ?: guessMimeType(name) else guessMimeType(name)
                    val contentUri = Uri.withAppendedPath(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id.toString())
                    out.add(
                        ShareItem(
                            title = name,
                            sizeBytes = size,
                            mimeType = mime,
                            uri = contentUri,
                            filePath = null,
                            isApp = mime == "application/vnd.android.package-archive"
                        )
                    )
                }
            }
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "ZenderX"
            )
            if (dir.exists() && dir.isDirectory) {
                dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { file ->
                    if (file.isFile) {
                        val mime = guessMimeType(file.name)
                        out.add(
                            ShareItem(
                                title = file.name,
                                sizeBytes = file.length(),
                                mimeType = mime,
                                uri = Uri.fromFile(file),
                                filePath = file.absolutePath,
                                isApp = mime == "application/vnd.android.package-archive"
                            )
                        )
                    }
                }
            }
        }
    }

    // እውነተኛ MIME አይነት ከፋይል ቅጥያ
    private fun guessMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isNotEmpty()) {
            val found = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            if (found != null) return found
        }
        return "application/octet-stream"
    }

    private fun filterItems(query: String) {
        val q = query.trim().lowercase(Locale.US)
        filteredItems.clear()
        if (q.isEmpty()) {
            filteredItems.addAll(allTabItems)
        } else {
            filteredItems.addAll(allTabItems.filter { it.title.lowercase(Locale.US).contains(q) })
        }
        refreshLists()
    }

    private fun generateRealDeviceQr() {
        val deviceName = Build.MODEL ?: "ZenderX-Device"
        val ipHint = connectedPeerIp ?: "192.168.49.1"
        val payload = "ZENDERX_P2P|$deviceName|$ipHint|$transferPort"
        tvQrInfo.text = "Device: $deviceName (Port $transferPort)"

        val size = dp(180).coerceAtLeast(240)
        try {
            val writer = QRCodeWriter()
            val bitMatrix = writer.encode(payload, BarcodeFormat.QR_CODE, size, size)
            val width = bitMatrix.width
            val height = bitMatrix.height
            val pixels = IntArray(width * height)
            for (y in 0 until height) {
                val offset = y * width
                for (x in 0 until width) {
                    pixels[offset + x] = if (bitMatrix[x, y]) Color.BLACK else Color.WHITE
                }
            }
            val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixels, 0, width, 0, 0, width, height)
            ivQrCode.setImageBitmap(bmp)
        } catch (ex: Exception) {
            tvQrInfo.text = "QR Error: ${ex.message}"
        }
    }

    private fun startQrScanner() {
        try {
            val intent = Intent("com.google.zxing.client.android.SCAN")
            intent.putExtra("SCAN_MODE", "QR_CODE_MODE")
            qrScanLauncher.launch(intent)
        } catch (_: Exception) {
            val manualInput = EditText(this).apply {
                hint = "Enter peer IP or QR code text"
            }
            AlertDialog.Builder(this)
                .setTitle("QR / Peer Connect")
                .setMessage("Camera QR scanner app not installed. Enter peer IP/code or pick a discovered Wi-Fi Direct peer:")
                .setView(manualInput)
                .setPositiveButton("Connect") { _, _ ->
                    val text = manualInput.text?.toString().orEmpty()
                    if (text.isNotBlank()) handleScannedQrData(text)
                }
                .setNegativeButton("Close", null)
                .show()
        }
    }

    private fun handleScannedQrData(raw: String) {
        updateStatus("QR connected: $raw")
        val parts = raw.split("|")
        if (parts.size >= 2 && parts[0] == "ZENDERX_P2P") {
            tvConnectionHeader.text = "Connected: ${parts[1]}"
            if (parts.size >= 3 && parts[2].matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"))) {
                connectedPeerIp = parts[2]
            }
        } else if (raw.trim().matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"))) {
            connectedPeerIp = raw.trim()
        }
        discoverPeers()
    }

    @SuppressLint("MissingPermission")
    private fun setupWifiDirect() {
        wifiP2pManager = getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        p2pChannel = wifiP2pManager?.initialize(this, mainLooper, null)

        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }

        p2pReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        if (hasWifiDirectPermissions()) {
                            wifiP2pManager?.requestPeers(p2pChannel) { peerList ->
                                peers.clear()
                                peers.addAll(peerList.deviceList)
                                peerAdapter.clear()
                                peerAdapter.addAll(peers.map { "${it.deviceName} (${it.deviceAddress})" })
                                peerAdapter.notifyDataSetChanged()
                            }
                        }
                    }

                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        wifiP2pManager?.requestConnectionInfo(p2pChannel) { info: WifiP2pInfo? ->
                            if (info != null && info.groupFormed) {
                                isGroupOwner = info.isGroupOwner
                                val ownerIp = info.groupOwnerAddress?.hostAddress
                                if (!isGroupOwner && !ownerIp.isNullOrBlank()) {
                                    connectedPeerIp = ownerIp
                                    // ባለቤቱ ስልክ የእኔን IP እንዲያውቅ "ሰላም" እልካለሁ
                                    sendHello(ownerIp)
                                }
                                generateRealDeviceQr()
                                startReceiveServerIfNeeded()
                                toggleConnectionPanel(show = false)
                                updateStatus("Connected! Ready to send or receive.")
                            }
                        }
                    }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(p2pReceiver, filter)
        }
    }

    // ትንሽ "ሰላም" መልእክት (ፋይል ቁጥር 0)፤ ባለቤቱ የደንበኛውን IP እንዲያውቅ
    private fun sendHello(ip: String) {
        ioExecutor.execute {
            repeat(4) {
                try {
                    Socket().use { s ->
                        s.connect(InetSocketAddress(ip, transferPort), 3000)
                        val o = DataOutputStream(s.getOutputStream())
                        o.writeInt(0)
                        o.flush()
                    }
                    return@execute
                } catch (_: Exception) {
                    try {
                        Thread.sleep(1000)
                    } catch (_: InterruptedException) {
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun discoverPeers() {
        if (!hasWifiDirectPermissions()) {
            requestNeededPermissions()
            return
        }
        wifiP2pManager?.discoverPeers(p2pChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                updateStatus("Scanning nearby ZenderX devices...")
            }

            override fun onFailure(reason: Int) {
                updateStatus("Peer scan hint: Enable Location & Wi-Fi (code $reason)")
            }
        })
    }

    // ፍጥነት፦ 5GHz Wi-Fi Direct ይጠይቃል (አንድሮይድ 10+)፤ ካልተሳካ መደበኛውን ይሞክራል
    @SuppressLint("MissingPermission")
    private fun connectToPeer(device: WifiP2pDevice, prefer5Ghz: Boolean = true) {
        if (!hasWifiDirectPermissions()) {
            requestNeededPermissions()
            return
        }
        val use5Ghz = prefer5Ghz && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

        val config: WifiP2pConfig = if (use5Ghz) {
            try {
                WifiP2pConfig.Builder()
                    .setDeviceAddress(MacAddress.fromString(device.deviceAddress))
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    .build()
            } catch (_: Exception) {
                WifiP2pConfig().apply { deviceAddress = device.deviceAddress }
            }
        } else {
            WifiP2pConfig().apply { deviceAddress = device.deviceAddress }
        }
        // መገናኘቱን የጀመረው ስልክ ባለቤት (Group Owner) እንዲሆን፤ 5GHz የሚሠራው በባለቤቱ ነው
        config.groupOwnerIntent = 15

        wifiP2pManager?.connect(p2pChannel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                updateStatus("Connecting to ${device.deviceName}${if (use5Ghz) " (5GHz)" else ""}...")
            }

            override fun onFailure(reason: Int) {
                if (use5Ghz) {
                    updateStatus("5GHz failed (code $reason), retrying standard mode...")
                    connectToPeer(device, false)
                } else {
                    updateStatus("Connection failed (code $reason). Try again.")
                }
            }
        })
    }

    private fun startReceiveServerIfNeeded() {
        if (!serverRunning.compareAndSet(false, true)) return

        ioExecutor.execute {
            try {
                val server = ServerSocket().apply {
                    reuseAddress = true
                    receiveBufferSize = socketBufferSize
                    bind(InetSocketAddress(transferPort))
                }
                activeServerSocket = server

                while (!isFinishing && serverRunning.get()) {
                    val client = try {
                        server.accept()
                    } catch (_: Exception) {
                        if (!serverRunning.get() || isFinishing) break
                        continue
                    }

                    try {
                        client.use { sock ->
                            sock.soTimeout = 30_000
                            sock.tcpNoDelay = true
                            val remoteIp = sock.inetAddress?.hostAddress ?: "Unknown"
                            val input = DataInputStream(BufferedInputStream(sock.getInputStream(), streamBufferSize))
                            val output = DataOutputStream(BufferedOutputStream(sock.getOutputStream()))

                            val fileCount = input.readInt()

                            // "ሰላም" መልእክት፦ የሌላው ስልክ IP ተመዘገበ
                            if (fileCount == 0) {
                                if (remoteIp != "127.0.0.1" && remoteIp != "Unknown") {
                                    connectedPeerIp = remoteIp
                                }
                                updateStatus("Peer connected: $remoteIp — ready to send or receive")
                                return@use
                            }

                            if (fileCount < 0 || fileCount > maxFilesPerBatch) {
                                output.writeBoolean(false)
                                output.flush()
                                throw IOException("Invalid file batch count: $fileCount")
                            }

                            val accepted = requestUserReceiveApproval(remoteIp, fileCount)
                            output.writeBoolean(accepted)
                            output.flush()

                            if (!accepted) {
                                updateStatus("Declined transfer from $remoteIp")
                                return@use
                            }

                            if (remoteIp != "127.0.0.1" && remoteIp != "Unknown") {
                                connectedPeerIp = remoteIp
                            }

                            beginTransferBoost()
                            try {
                                val batchStart = System.nanoTime()
                                var batchBytes = 0L

                                runOnUiThread {
                                    showBigSpeedDashboard(
                                        direction = "RECEIVING $fileCount FILE(S)",
                                        fileName = "Incoming transfer from $remoteIp...",
                                        speedMb = 0.0,
                                        percent = 0
                                    )
                                }

                                for (i in 0 until fileCount) {
                                    val rawName = input.readUTF()
                                    val fileSize = input.readLong()
                                    if (fileSize < 0L) {
                                        throw IOException("Invalid negative file size for $rawName")
                                    }
                                    val safeName = sanitizeIncomingFileName(rawName)
                                    val savedLabel = saveIncomingFileStreamOnce(
                                        fileName = safeName,
                                        fileSize = fileSize,
                                        input = input,
                                        itemIndex = i,
                                        totalItems = fileCount
                                    )
                                    receivedCount.incrementAndGet()
                                    totalTransferredBytes.addAndGet(fileSize)
                                    batchBytes += fileSize

                                    runOnUiThread {
                                        updateStatus("Received (${i + 1}/$fileCount): $savedLabel")
                                        updateStorageInfo()
                                        if (currentTab == "RECEIVED") {
                                            loadItemsForTab("RECEIVED")
                                        }
                                    }
                                }

                                val secs = ((System.nanoTime() - batchStart) / 1_000_000_000.0).coerceAtLeast(0.05)
                                val avgMb = (batchBytes.toDouble() / (1024.0 * 1024.0)) / secs

                                runOnUiThread {
                                    tvBigTransferDirection.text =
                                        String.format(Locale.US, "RECEIVED COMPLETE ✓  (avg %.1f MB/s)", avgMb)
                                    tvBigProgressPercent.text = "100%"
                                    bigProgressBar.progress = 100
                                    scheduleDashboardHide()
                                    showInterstitialIfReady()
                                }
                            } finally {
                                endTransferBoost()
                            }
                        }
                    } catch (clientEx: Exception) {
                        runOnUiThread {
                            speedDashboardCard.visibility = View.GONE
                            updateStatus("Transfer interrupted: ${clientEx.message}")
                            Toast.makeText(
                                this@MainActivity,
                                "Incomplete transfer discarded: ${clientEx.message}",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            } catch (ex: Exception) {
                if (!isFinishing && serverRunning.get()) {
                    updateStatus("Receiver server error: ${ex.message}")
                }
            } finally {
                serverRunning.set(false)
                try {
                    activeServerSocket?.close()
                } catch (_: Exception) {
                }
                activeServerSocket = null
            }
        }
    }

    private fun requestUserReceiveApproval(senderIp: String, fileCount: Int): Boolean {
        if (isFinishing) return false
        val latch = CountDownLatch(1)
        val approved = AtomicBoolean(false)
        var dialogRef: AlertDialog? = null

        runOnUiThread {
            if (isFinishing) {
                latch.countDown()
                return@runOnUiThread
            }
            dialogRef = AlertDialog.Builder(this)
                .setTitle("Incoming Files")
                .setMessage("Device ($senderIp) wants to send $fileCount file(s). Accept?")
                .setCancelable(false)
                .setPositiveButton("Accept") { _, _ ->
                    approved.set(true)
                    latch.countDown()
                }
                .setNegativeButton("Decline") { _, _ ->
                    approved.set(false)
                    latch.countDown()
                }
                .show()
        }

        val answered = latch.await(25, TimeUnit.SECONDS)
        if (!answered) {
            // ጊዜው ካለፈ ሳጥኑን ዝጋ
            runOnUiThread {
                try {
                    dialogRef?.dismiss()
                } catch (_: Exception) {
                }
            }
        }
        return approved.get()
    }

    private fun saveIncomingFileStreamOnce(
        fileName: String,
        fileSize: Long,
        input: DataInputStream,
        itemIndex: Int,
        totalItems: Int
    ): String {
        val mime = guessMimeType(fileName)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uniqueName = resolveUniqueMediaStoreName(fileName)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, uniqueName)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ZenderX")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Failed to create MediaStore entry for $uniqueName")

            try {
                contentResolver.openOutputStream(uri)?.use { out ->
                    BufferedOutputStream(out, streamBufferSize).use { bos ->
                        streamExactBytesWithProgress(
                            input = input,
                            bos = bos,
                            fileSize = fileSize,
                            displayName = uniqueName,
                            itemIndex = itemIndex,
                            totalItems = totalItems
                        )
                        bos.flush()
                    }
                } ?: throw IOException("Cannot open output stream for $uniqueName")

                val doneValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                contentResolver.update(uri, doneValues, null, null)
                return uniqueName
            } catch (ex: Exception) {
                try {
                    contentResolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                throw ex
            }
        } else {
            val outDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "ZenderX"
            )
            if (!outDir.exists()) outDir.mkdirs()
            val outFile = resolveUniqueLocalFile(outDir, fileName)

            try {
                FileOutputStream(outFile).use { fos ->
                    BufferedOutputStream(fos, streamBufferSize).use { bos ->
                        streamExactBytesWithProgress(
                            input = input,
                            bos = bos,
                            fileSize = fileSize,
                            displayName = outFile.name,
                            itemIndex = itemIndex,
                            totalItems = totalItems
                        )
                        bos.flush()
                    }
                }
                return outFile.name
            } catch (ex: Exception) {
                if (outFile.exists()) {
                    outFile.delete()
                }
                throw ex
            }
        }
    }

    private fun streamExactBytesWithProgress(
        input: DataInputStream,
        bos: BufferedOutputStream,
        fileSize: Long,
        displayName: String,
        itemIndex: Int,
        totalItems: Int
    ) {
        var remaining = fileSize
        var receivedForItem = 0L
        val buffer = ByteArray(streamBufferSize)
        val startTime = System.nanoTime()
        var lastUiUpdate = startTime
        val safeTotalItems = totalItems.coerceAtLeast(1).toDouble()

        while (remaining > 0L) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read == -1) {
                break
            }
            bos.write(buffer, 0, read)
            remaining -= read.toLong()
            receivedForItem += read.toLong()

            val now = System.nanoTime()
            if (now - lastUiUpdate >= 200_000_000L) {
                lastUiUpdate = now
                val elapsedSec = ((now - startTime) / 1_000_000_000.0).coerceAtLeast(0.05)
                val speedMb = (receivedForItem.toDouble() / (1024.0 * 1024.0)) / elapsedSec
                val itemFraction = if (fileSize > 0L) receivedForItem.toDouble() / fileSize.toDouble() else 1.0
                val rawPct = ((itemIndex.toDouble() + itemFraction) * 100.0) / safeTotalItems
                val overallPct = rawPct.toInt().coerceIn(0, 100)

                runOnUiThread {
                    showBigSpeedDashboard(
                        direction = "RECEIVING (${itemIndex + 1}/$totalItems)",
                        fileName = displayName,
                        speedMb = speedMb,
                        percent = overallPct
                    )
                }
            }
        }

        if (remaining > 0L) {
            throw IOException("Connection dropped early ($remaining bytes missing for $displayName)")
        }
    }

    private fun resolveUniqueLocalFile(dir: File, desiredName: String): File {
        var candidate = File(dir, desiredName)
        if (!candidate.exists()) return candidate
        val dotIdx = desiredName.lastIndexOf('.')
        val base = if (dotIdx > 0) desiredName.substring(0, dotIdx) else desiredName
        val ext = if (dotIdx > 0) desiredName.substring(dotIdx) else ""
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "${base}_($counter)$ext")
            counter++
        }
        return candidate
    }

    private fun resolveUniqueMediaStoreName(desiredName: String): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return desiredName
        var candidate = desiredName
        val dotIdx = desiredName.lastIndexOf('.')
        val base = if (dotIdx > 0) desiredName.substring(0, dotIdx) else desiredName
        val ext = if (dotIdx > 0) desiredName.substring(dotIdx) else ""
        var counter = 1

        while (mediaStoreFileExists(candidate)) {
            candidate = "${base}_($counter)$ext"
            counter++
        }
        return candidate
    }

    private fun mediaStoreFileExists(fileName: String): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val projection = arrayOf(MediaStore.Downloads._ID)
        val selection = "${MediaStore.Downloads.DISPLAY_NAME} = ? AND ${MediaStore.Downloads.RELATIVE_PATH} LIKE ?"
        val args = arrayOf(fileName, "%ZenderX%")
        contentResolver.query(
            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            args,
            null
        )?.use { cursor ->
            return cursor.count > 0
        }
        return false
    }

    private fun sendSelectedFilesToPeer(hostIp: String) {
        val selectedList = selectedItems.values.toList()
        if (selectedList.isEmpty()) return

        ioExecutor.execute {
            beginTransferBoost()
            try {
                // መጠናቸው የታወቀ (ከ0 በላይ) ፋይሎች ብቻ ይላካሉ
                val sizes = HashMap<String, Long>()
                val toSend = selectedList.filter { item ->
                    val s = knownSize(item)
                    if (s > 0L) sizes[itemKey(item)] = s
                    s > 0L
                }
                val skipped = selectedList.size - toSend.size
                if (toSend.isEmpty()) {
                    runOnUiThread {
                        Toast.makeText(this, "Nothing to send (size is 0 or unknown)", Toast.LENGTH_LONG).show()
                    }
                    return@execute
                }
                if (skipped > 0) {
                    runOnUiThread {
                        Toast.makeText(this, "$skipped file(s) skipped (unknown size)", Toast.LENGTH_SHORT).show()
                    }
                }

                runOnUiThread {
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = 0
                    showBigSpeedDashboard(
                        direction = "WAITING FOR APPROVAL",
                        fileName = "Asking $hostIp to accept ${toSend.size} file(s)...",
                        speedMb = 0.0,
                        percent = 0
                    )
                    updateStatus("Waiting for $hostIp to accept ${toSend.size} item(s)...")
                }

                var avgMbResult = 0.0

                Socket().use { socket ->
                    socket.sendBufferSize = socketBufferSize
                    socket.tcpNoDelay = true
                    socket.soTimeout = 30_000
                    socket.connect(InetSocketAddress(hostIp, transferPort), 8000)

                    val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), streamBufferSize))
                    val inAck = DataInputStream(BufferedInputStream(socket.getInputStream()))

                    out.writeInt(toSend.size)
                    out.flush()

                    val accepted = inAck.readBoolean()
                    if (!accepted) {
                        runOnUiThread {
                            progressBar.visibility = View.GONE
                            speedDashboardCard.visibility = View.GONE
                            updateStatus("Receiver declined the transfer")
                            Toast.makeText(this, "Transfer declined by receiver", Toast.LENGTH_SHORT).show()
                        }
                        return@execute
                    }

                    val buffer = ByteArray(streamBufferSize)
                    val safeTotalCount = toSend.size.coerceAtLeast(1).toDouble()
                    val batchStart = System.nanoTime()
                    var batchBytes = 0L

                    toSend.forEachIndexed { idx, item ->
                        val cleanName = sanitizeTransferFileName(item)
                        val totalBytes = sizes[itemKey(item)] ?: 0L
                        val rawStream = openItemStream(item)

                        out.writeUTF(cleanName)
                        out.writeLong(totalBytes)

                        var sentForItem = 0L
                        val startTime = System.nanoTime()
                        var lastUiUpdate = startTime

                        rawStream.use { stream ->
                            // ከተነገረው መጠን በላይ አያነብም
                            while (sentForItem < totalBytes) {
                                val toRead = minOf(buffer.size.toLong(), totalBytes - sentForItem).toInt()
                                val read = stream.read(buffer, 0, toRead)
                                if (read == -1) break
                                out.write(buffer, 0, read)
                                sentForItem += read.toLong()
                                batchBytes += read.toLong()

                                val now = System.nanoTime()
                                if (now - lastUiUpdate >= 200_000_000L) {
                                    lastUiUpdate = now
                                    val elapsedSec = ((now - startTime) / 1_000_000_000.0).coerceAtLeast(0.05)
                                    val speedMb = (sentForItem.toDouble() / (1024.0 * 1024.0)) / elapsedSec
                                    val itemFraction = sentForItem.toDouble() / totalBytes.toDouble()
                                    val rawPct = ((idx.toDouble() + itemFraction) * 100.0) / safeTotalCount
                                    val overallPct = rawPct.toInt().coerceIn(0, 100)

                                    runOnUiThread {
                                        progressBar.progress = overallPct
                                        showBigSpeedDashboard(
                                            direction = "SENDING (${idx + 1}/${toSend.size})",
                                            fileName = cleanName,
                                            speedMb = speedMb,
                                            percent = overallPct
                                        )
                                    }
                                }
                            }
                        }

                        if (sentForItem < totalBytes) {
                            throw IOException("Could not read the whole file: $cleanName")
                        }
                        out.flush()
                        sentCount.incrementAndGet()
                        totalTransferredBytes.addAndGet(sentForItem)
                    }

                    out.flush()
                    val secs = ((System.nanoTime() - batchStart) / 1_000_000_000.0).coerceAtLeast(0.05)
                    avgMbResult = (batchBytes.toDouble() / (1024.0 * 1024.0)) / secs
                }

                runOnUiThread {
                    selectedItems.clear()
                    updateSendButton()
                    btnSelectAllToggle.text = "Select All"
                    refreshLists()
                    progressBar.visibility = View.GONE
                    tvBigTransferDirection.text =
                        String.format(Locale.US, "SENT COMPLETE ✓  (avg %.1f MB/s)", avgMbResult)
                    tvBigProgressPercent.text = "100%"
                    bigProgressBar.progress = 100
                    updateStatus("All ${toSend.size} item(s) sent! (${formatSize(totalTransferredBytes.get())} total)")
                    scheduleDashboardHide()
                    showInterstitialIfReady()
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    speedDashboardCard.visibility = View.GONE
                    updateStatus("Send failed: ${ex.message}")
                }
            } finally {
                endTransferBoost()
            }
        }
    }

    private fun scheduleDashboardHide() {
        hideDashboardRunnable?.let { speedDashboardCard.removeCallbacks(it) }
        val runnable = Runnable {
            if (!isFinishing && !isDestroyed) {
                speedDashboardCard.visibility = View.GONE
            }
        }
        hideDashboardRunnable = runnable
        speedDashboardCard.postDelayed(runnable, 3500L)
    }

    private fun sanitizeTransferFileName(item: ShareItem): String {
        val rawBase = if (item.isApp) item.title.substringBefore(" (") else item.title
        val safeBase = sanitizeIncomingFileName(rawBase)
        return if (item.isApp && !safeBase.endsWith(".apk", ignoreCase = true)) "$safeBase.apk" else safeBase
    }

    private fun sanitizeIncomingFileName(rawName: String): String {
        val cleaned = rawName
            .replace('/', '_')
            .replace('\\', '_')
            .replace("\u0000", "")
            .trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "file_${System.currentTimeMillis()}" else cleaned
    }

    // የፋይሉ መጠን እውነተኛ ዋጋ (0 ከሆነ አይላክም)
    private fun knownSize(item: ShareItem): Long {
        item.filePath?.let { p ->
            val f = File(p)
            if (f.exists()) return f.length()
        }
        if (item.sizeBytes > 0L) return item.sizeBytes
        val uri = item.uri ?: return 0L
        return try {
            contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
                    } catch (_: Exception) {
            0L
        }
    }

    private fun openItemStream(item: ShareItem): InputStream {
        val path = item.filePath
        if (!path.isNullOrBlank()) {
            val f = File(path)
            if (f.exists() && f.canRead()) {
                return FileInputStream(f)
            }
        }
        val uri = item.uri ?: throw IllegalStateException("No readable source for ${item.title}")
        return contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Unable to open stream for ${item.title}")
    }

    // ፍጥነት፦ ስክሪን እንዳይጠፋና Wi-Fi እንዳይዘገይ (WAKE_LOCK ከሌለ በጸጥታ ይዘለላል)
    @Suppress("DEPRECATION")
    private fun beginTransferBoost() {
        if (activeTransfers.incrementAndGet() == 1) {
            runOnUiThread {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            try {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm?.createWifiLock(mode, "ZenderX:transfer")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun endTransferBoost() {
        if (activeTransfers.decrementAndGet() <= 0) {
            activeTransfers.set(0)
            runOnUiThread {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
            try {
                wifiLock?.let { if (it.isHeld) it.release() }
            } catch (_: Exception) {
            }
            wifiLock = null
        }
    }

    // ===== ፈቃዶች =====

    private fun isGranted(permission: String): Boolean {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    }

    // Wi-Fi Direct ለመጠቀም የሚያስፈልገው ብቻ (የፎቶ ፈቃድ ራዳሩን አይከለክልም)
    private fun hasWifiDirectPermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            isGranted(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            isGranted(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    // ለአንድ ትር የሚያስፈልግ የሚዲያ ፈቃድ
    private fun mediaPermissionsFor(tab: String): List<String> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            when (tab) {
                "PHOTO" -> listOf(Manifest.permission.READ_MEDIA_IMAGES)
                "VIDEO" -> listOf(Manifest.permission.READ_MEDIA_VIDEO)
                "MUSIC" -> listOf(Manifest.permission.READ_MEDIA_AUDIO)
                else -> emptyList()
            }
        } else {
            if (tab == "PHOTO" || tab == "VIDEO" || tab == "MUSIC" || tab == "FILES") {
                listOf(Manifest.permission.READ_EXTERNAL_STORAGE)
            } else {
                emptyList()
            }
        }
    }

    private fun hasMediaAccess(tab: String): Boolean {
        val needed = mediaPermissionsFor(tab)
        if (needed.isEmpty()) return true
        if (needed.all { isGranted(it) }) return true
        // አንድሮይድ 14፦ "የተመረጡ ፎቶዎች ብቻ" ከፊል መዳረሻ
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            (tab == "PHOTO" || tab == "VIDEO") &&
            isGranted(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        ) {
            return true
        }
        return false
    }

    private fun ensureMediaPermission(tab: String) {
        if (hasMediaAccess(tab)) return
        val toAsk = mutableListOf<String>()
        toAsk.addAll(mediaPermissionsFor(tab))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE &&
            (tab == "PHOTO" || tab == "VIDEO")
        ) {
            toAsk.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        }
        if (toAsk.isNotEmpty()) {
            permissionLauncher.launch(toAsk.toTypedArray())
        }
    }

    private fun showOpenSettingsDialog() {
        if (isFinishing) return
        AlertDialog.Builder(this)
            .setTitle("Permission needed")
            .setMessage("Open App settings → Permissions, then allow 'Photos and videos' / 'Music and audio' for ZenderX.")
            .setPositiveButton("Open Settings") { _, _ ->
                waitingForSettings = true
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)
                    )
                )
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun allRuntimePermissions(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            list.add(Manifest.permission.READ_MEDIA_IMAGES)
            list.add(Manifest.permission.READ_MEDIA_VIDEO)
            list.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            list.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            list.add(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        }
        return list.toTypedArray()
    }

    private fun requestNeededPermissions() {
        val missing = allRuntimePermissions().filter { !isGranted(it) }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun updateStatus(msg: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                tvStatus.text = "Status: $msg"
            }
        }
    }
        // ===== ማስታወቂያ =====

    private fun loadInterstitialAd() {
        InterstitialAd.load(
            this,
            interstitialUnitId,
            AdRequest.Builder().build(),
            object : InterstitialAdLoadCallback() {
                override fun onAdLoaded(ad: InterstitialAd) {
                    interstitialAd = ad
                }

                override fun onAdFailedToLoad(error: LoadAdError) {
                    interstitialAd = null
                }
            }
        )
    }

    // ማስተላለፍ ሲያልቅ፤ በ2 ደቂቃ ውስጥ ቢበዛ አንድ ጊዜ
    private fun showInterstitialIfReady() {
        if (isFinishing || isDestroyed) return
        val now = System.currentTimeMillis()
        if (now - lastInterstitialTime < 120_000L) return

        val ad = interstitialAd
        if (ad != null) {
            ad.fullScreenContentCallback = object : FullScreenContentCallback() {
                override fun onAdDismissedFullScreenContent() {
                    interstitialAd = null
                    loadInterstitialAd()
                }

                override fun onAdFailedToShowFullScreenContent(error: AdError) {
                    interstitialAd = null
                    loadInterstitialAd()
                }
            }
            lastInterstitialTime = now
            ad.show(this)
        } else {
            loadInterstitialAd()
        }
    }

    override fun onDestroy() {
        bannerAdView?.destroy()
        bannerAdView = null

        hideDashboardRunnable?.let { speedDashboardCard.removeCallbacks(it) }
        hideDashboardRunnable = null

        serverRunning.set(false)
        try {
            activeServerSocket?.close()
        } catch (_: Exception) {
        }
        activeServerSocket = null

        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wifiLock = null

        stopAudioPlayer()
        p2pReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        thumbExecutor.shutdownNow()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    // ዝርዝር (ሙዚቃ፣ ፋይሎች፣ የተቀበሉ)፦ ለዘፈንና ለቪዲዮ ▶ ቁልፍ አለው
    private inner class ShareItemAdapter(
        ctx: Context,
        private val items: List<ShareItem>
    ) : ArrayAdapter<ShareItem>(ctx, 0, items) {

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: ListHolder = (convertView?.tag as? ListHolder) ?: createListRow()
            val item = items[position]
            holder.item = item

            val isSelected = selectedItems.containsKey(itemKey(item))

            holder.root.setBackgroundColor(
                Color.parseColor(if (isSelected) "#0F2E24" else "#121619")
            )

            holder.check.text = if (isSelected) "☑" else "☐"
            holder.check.setTextColor(Color.parseColor(if (isSelected) "#34D399" else "#94A3B8"))

            holder.title.text = item.title
            holder.title.setTextColor(Color.parseColor(if (isSelected) "#34D399" else "#F8FAFC"))

            holder.sub.text = "${formatSize(item.sizeBytes)} • Tap to select"

            holder.play.visibility =
                if (isVideoItem(item) || isAudioItem(item)) View.VISIBLE else View.GONE

            return holder.root
        }
    }

    // ሳጥን ረድፍ (ፎቶ፣ ቪዲዮ፣ አፕ)፦ ድንክዬ ምስል + ✓ ምልክት + ለቪዲዮ ▶
    private inner class MediaGridAdapter(
        ctx: Context,
        private val items: List<ShareItem>
    ) : ArrayAdapter<ShareItem>(ctx, 0, items) {

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: GridHolder = (convertView?.tag as? GridHolder) ?: createGridCell()
            val item = items[position]
            holder.item = item
            val key = itemKey(item)
            val size = cellSizePx()

            holder.root.layoutParams = AbsListView.LayoutParams(size, size)

            // አፕ፦ አዶ በመሃል፤ ፎቶ/ቪዲዮ፦ ሙሉ ምስል
            if (item.isApp) {
                holder.image.scaleType = ImageView.ScaleType.FIT_CENTER
                holder.image.setPadding(dp(16), dp(16), dp(16), dp(26))
            } else {
                holder.image.scaleType = ImageView.ScaleType.CENTER_CROP
                holder.image.setPadding(0, 0, 0, 0)
            }

            holder.caption.text = when {
                item.isApp -> item.title.substringBefore(" (")
                isVideoItem(item) -> "▶ ${formatSize(item.sizeBytes)}"
                else -> formatSize(item.sizeBytes)
            }

            val selected = selectedItems.containsKey(key)
            holder.tint.visibility = if (selected) View.VISIBLE else View.GONE
            holder.badge.text = if (selected) "✓" else ""
            holder.badge.background = circleDrawable(
                if (selected) "#10B981" else "#66000000",
                "#FFFFFF"
            )

            holder.play.visibility = if (isVideoItem(item)) View.VISIBLE else View.GONE
            holder.glyph.visibility = View.GONE

            // ድንክዬ ምስል፦ ከማስቀመጫ ወይም ከበስተጀርባ መጫን
            holder.image.tag = key
            val cached = thumbCache.get(key)
            if (cached != null) {
                holder.image.setImageBitmap(cached)
            } else {
                holder.image.setImageDrawable(null)
                thumbExecutor.execute {
                    val bmp = loadThumbnailBitmap(item, size)
                    if (bmp != null) {
                        thumbCache.put(key, bmp)
                    }
                    runOnUiThread {
                        if (holder.image.tag == key) {
                            if (bmp != null) {
                                holder.image.setImageBitmap(bmp)
                            } else if (!item.isApp && !isVideoItem(item)) {
                                holder.glyph.visibility = View.VISIBLE
                            }
                        }
                    }
                }
            }

            return holder.root
        }
    }
}
