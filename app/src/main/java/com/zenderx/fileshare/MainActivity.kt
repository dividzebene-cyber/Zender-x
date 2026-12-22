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
import android.text.format.DateUtils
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
import androidx.activity.result.IntentSenderRequest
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
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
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

// የማስተላለፍ ሁኔታዎች
const val ST_QUEUED = 0
const val ST_ACTIVE = 1
const val ST_DONE = 2
const val ST_CANCELLED = 3
const val ST_FAILED = 4

// የመረጃ ፍሬም ምልክቶች (መላክ)
const val FRAME_END = 0
const val FRAME_CANCEL = -1

// ከተቀባዩ ወደ ላኪ የሚሄዱ የመሰረዝ ትዕዛዞች
const val CTRL_CANCEL_FILE = 1
const val CTRL_CANCEL_ALL = 2

// በዝርዝሩ ውስጥ የሚታይ አንድ ፋይል (ተልኳል/ተቀብሏል/በሂደት ላይ)
class TransferEntry(
    val id: Long,
    val name: String,
    val outgoing: Boolean,
    item: ShareItem?,
    total: Long
) {
    @Volatile var item: ShareItem? = item
    @Volatile var totalBytes: Long = total
    @Volatile var doneBytes: Long = 0L
    @Volatile var status: Int = ST_QUEUED
    @Volatile var cancelRequested: Boolean = false
    @Volatile var cancelSignaled: Boolean = false
    @Volatile var note: String = ""
    // አዲስ፦ የተጠናቀቀ ማስተላለፍ አማካይ ፍጥነት (MB/s)፤ 0 ከሆነ አይታይም
    @Volatile var speedMbps: Double = 0.0
    var createdAt: Long = System.currentTimeMillis()
}

// አንድ ሙሉ የመላክ ወይም የመቀበል ቡድን
class TransferBatch {
    @Volatile var cancelAll: Boolean = false
    @Volatile var cancelAllSignaled: Boolean = false
}

// ላኪው ለተቀባዩ የሚልከው የፋይል መግለጫ (ለዝውውር መቀጠል)
class ManifestEntry(val name: String, val size: Long, val key: String)

class MainActivity : AppCompatActivity() {

    private val ioExecutor = Executors.newCachedThreadPool()
    private val thumbExecutor = Executors.newFixedThreadPool(3)
    private val transferPort = 8988
    private val streamBufferSize = 256 * 1024
    private val frameSize = 256 * 1024
    private val socketBufferSize = 1024 * 1024
    private val maxFilesPerBatch = 500

    // ===== ማስታወቂያ (AdMob) =====
    private var bannerAdView: AdView? = null
    private var interstitialAd: InterstitialAd? = null
    private var lastInterstitialTime = 0L
    private var interstitialLoadedAt = 0L
    private var interstitialShowScheduled = false
    private var transferCompleteCount = 0

    // አዲስ፦ ማስታወቂያ በአንድ ጊዜ ሁለት ጊዜ እንዳይጫን እና ቢከሽፍ እንደገና (ቢበዛ 3 ጊዜ) እንዲሞክር
    private var isLoadingInterstitial = false
    private var interstitialRetryCount = 0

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
    private lateinit var btnCancelAll: Button
    private lateinit var btnSelectAllToggle: Button
    private lateinit var btnPickDocumentFiles: Button

    // ፎቶ/ቪዲዮ/አፕ በሳጥን ረድፍ ለማሳየት
    private lateinit var gridItems: GridView
    private lateinit var gridAdapter: MediaGridAdapter

    // RECEIVED ትር፦ ንዑስ ትሮች እና የማስተላለፊያ ዝርዝር
    private lateinit var subTabBar: LinearLayout
    private lateinit var btnSubReceived: Button
    private lateinit var btnSubSent: Button
    private lateinit var btnClearHistory: Button
    private lateinit var transferAdapter: TransferAdapter
    private lateinit var tabButtons: Map<String, Button>
    private val transferRows = mutableListOf<TransferEntry>()
    private val liveReceived = mutableListOf<TransferEntry>()
    private val liveSent = mutableListOf<TransferEntry>()
    private var persistedReceived: List<TransferEntry> = emptyList()
    private val persistedSent = mutableListOf<TransferEntry>()

    @Volatile
    private var transferSubTab = "RECEIVED"
    private val entryIdCounter = AtomicLong(1L)

    @Volatile
    private var activeSendBatch: TransferBatch? = null

    @Volatile
    private var activeReceiveBatch: TransferBatch? = null

    private val historyPrefs by lazy {
        getSharedPreferences("zenderx_history", Context.MODE_PRIVATE)
    }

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

    private class TransferRowHolder(
        val root: LinearLayout,
        val check: TextView,
        val title: TextView,
        val sub: TextView,
        val bar: ProgressBar,
        val play: TextView,
        val cancel: TextView
    ) {
        var entry: TransferEntry? = null
    }

    private class PendingFile(
        val out: OutputStream,
        val mediaUri: Uri?,
        val file: File?,
        val displayName: String
    )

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

    // አዲስ፦ የዚህ ስልክ Wi-Fi Direct ስም (በQR ውስጥ ይገባል) እና ከQR የተቃኘው የተቀባይ ስም
    @Volatile
    private var thisDeviceName: String? = null

    @Volatile
    private var scanTargetName: String? = null

    // ===== ባለ አንድ አቅጣጫ ራዳር (v2)፦ ተቀባይ ይታያል፣ ላኪ ብቻ ይፈልጋል =====
    // true ከሆነ ይህ ስልክ ተቀባይ ነው (ሌሎችን አይፈልግም፤ ራሱን ብቻ ያሳያል)
    @Volatile
    private var isReceiverRole = false

    // ላኪው ተቀባይን ከራዳር ሲነካ true ይሆናል፤ ግንኙነቱ እንደተፈጠረ ፋይሎቹ በራስ-ሰር ይላካሉ
    private val pendingAutoSend = AtomicBoolean(false)

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    // የ RECEIVE ቁልፍ የመጀመሪያ መልክ (ከላኪነት ስንመለስ ለመመለስ)
    private var receiveDefaultText: CharSequence? = null
    private var receiveDefaultBg: android.graphics.drawable.Drawable? = null

    // Wi-Fi Direct ፍለጋ ከ~2 ደቂቃ በኋላ ይቆማል፤ ተቀባዩ ሁልጊዜ እንዲታይ በየ45 ሰከንዱ እንደገና ይነሳል
    // ፍጥነት፦ ግንኙነት ከተፈጠረ በኋላ ወይም ማስተላለፍ ሲካሄድ ፍለጋ (scan) መደረግ የለበትም፤
    // ፍለጋ የ Wi-Fi ሬዲዮውን ከዳታ ማስተላለፍ ስለሚያዘናጋ ፍጥነቱን በእጅጉ ይቀንሳል።
    @Volatile
    private var p2pGroupFormed = false

    private val receiverKeepAlive = object : Runnable {
        override fun run() {
            if (!isReceiverRole || isFinishing || isDestroyed) return
            if (!p2pGroupFormed && activeTransfers.get() == 0) {
                discoverPeers()
            }
            mainHandler.postDelayed(this, 45_000L)
        }
    }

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

    // አዲስ፦ በ ZenderX ውስጥ ያለ ካሜራ QR ስካነር (ZXing Embedded)፤ የካሜራ ፈቃድ ራሱ ይጠይቃል
    private val qrScanLauncher = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents
        if (!text.isNullOrBlank()) {
            handleScannedQrData(text)
        }
    }

    private val uninstallLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        loadItemsForTab(currentTab)
        updateStorageInfo()
    }

    // አዲስ፦ ወደ ካዝና ከገባ በኋላ ዋናውን ፎቶ/ቪዲዮ ለመሰረዝ የሲስተም ማረጋገጫ (Android 11+)
    private val deleteRequestLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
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
            Toast.makeText(this, trf("%d document(s) selected for send", added), Toast.LENGTH_SHORT).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lang.init(this)
        try {
            setContentView(R.layout.activity_main)
            MobileAds.initialize(this) {}
            loadInterstitialAd()
            bindViews()
            setupBigSpeedDashboardAndControls()
            setupGrid()
            setupSubTabs()
            loadSentHistory()
            setupAdapters()
            setupListeners()
            applyTabLayout("APP")
            setupWifiDirect()
            requestNeededPermissions()
            updateStorageInfo()
            generateRealDeviceQr()
            // አዲስ፦ ከ7 ቀን በላይ የቆዩ ያልተሟሉ (partial) ፋይሎችን ማጽዳት
            ioExecutor.execute { cleanOldPartials() }
            startReceiveServerIfNeeded()
            loadItemsForTab("APP")
            updateStatus(tr("Ready — Tap items to select multiple, hold for more options"))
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
            text = tr("Tap = Select • ▶ = Play • Hold = More")
            setTextColor(Color.parseColor("#A7F3D0"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        btnPickDocumentFiles = Button(this).apply {
            text = tr("+ Docs/PDF")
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
            text = tr("Select All")
            textSize = 11f
            setBackgroundColor(Color.parseColor("#0D9488"))
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(4), dp(12), dp(4))
            setOnClickListener { toggleSelectAllVisible() }
        }

        // አዲስ፦ Web Share ቁልፍ (PC / iPhone በ browser እንዲገናኙ)
        val btnWebShare = Button(this).apply {
            text = "🌐 Web"
            textSize = 11f
            setBackgroundColor(Color.parseColor("#7C3AED"))
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                marginEnd = dp(6)
            }
            setOnClickListener { openWebShare() }
        }

        selectionBar.addView(tvHint)
        selectionBar.addView(btnPickDocumentFiles)
        selectionBar.addView(btnWebShare)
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
            text = tr("Preparing transfer...")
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

        btnCancelAll = Button(this).apply {
            text = tr("✕ Cancel all")
            textSize = 12f
            setBackgroundColor(Color.parseColor("#B91C1C"))
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(40)
            ).apply {
                topMargin = dp(8)
            }
            setOnClickListener { cancelAllTransfers() }
        }

        speedDashboardCard.addView(tvBigTransferDirection)
        speedDashboardCard.addView(metricsRow)
        speedDashboardCard.addView(tvBigFileName)
        speedDashboardCard.addView(bigProgressBar)
        speedDashboardCard.addView(btnCancelAll)

        parentLayout.addView(speedDashboardCard, listIndex)
        parentLayout.addView(selectionBar, listIndex + 1)

        // ባነር ማስታወቂያ (ከታች) — አዲስ፦ ሙሉ ስፋት የሚሞላ Anchored Adaptive Banner
        // (በግራና በቀኝ ያሉት የ dp(10) ህዳጎች = 20dp ይቀነሳሉ)
        val dm = resources.displayMetrics
        val adWidthDp = ((dm.widthPixels / dm.density).toInt() - 20).coerceAtLeast(320)
        val adaptiveSize = AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(this, adWidthDp)

        val banner = AdView(this).apply {
            setAdSize(adaptiveSize)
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

    // ===== RECEIVED ንዑስ ትሮች (📥 RECEIVED / 📤 SENT) =====

    private fun setupSubTabs() {
        subTabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setBackgroundColor(Color.parseColor("#0F172A"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        btnSubReceived = Button(this).apply {
            text = tr("📥 RECEIVED")
            textSize = 12f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                transferSubTab = "RECEIVED"
                updateSubTabButtons()
                rebuildTransferRows()
            }
        }
        btnSubSent = Button(this).apply {
            text = tr("📤 SENT")
            textSize = 12f
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                marginStart = dp(4)
            }
            setOnClickListener {
                transferSubTab = "SENT"
                updateSubTabButtons()
                rebuildTransferRows()
            }
        }
        // አዲስ፦ tr("Clear") ቁልፍ (በ SENT ትር ላይ ብቻ ይታያል)
        btnClearHistory = Button(this).apply {
            text = tr("🗑 Clear")
            textSize = 12f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#B91C1C"))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                marginStart = dp(8)
            }
            setOnClickListener { confirmClearHistory() }
        }
        subTabBar.addView(btnSubReceived)
        subTabBar.addView(btnSubSent)
        subTabBar.addView(btnClearHistory)

        val parentLayout = lvItems.parent as? ViewGroup ?: return
        parentLayout.addView(subTabBar, parentLayout.indexOfChild(lvItems))
    }

    private fun updateSubTabButtons() {
        if (!::btnSubReceived.isInitialized) return
        btnSubReceived.setBackgroundColor(
            Color.parseColor(if (transferSubTab == "RECEIVED") "#10B981" else "#0A5936")
        )
        btnSubSent.setBackgroundColor(
            Color.parseColor(if (transferSubTab == "SENT") "#10B981" else "#0A5936")
        )
        if (::btnClearHistory.isInitialized) {
            btnClearHistory.visibility = if (transferSubTab == "SENT") View.VISIBLE else View.GONE
        }
    }

    // አዲስ፦ የተላኩ ታሪክን ማጽዳት (ማረጋገጫ ይጠይቃል፤ ዋናዎቹ ፋይሎች አይሰረዙም)
    private fun confirmClearHistory() {
        AlertDialog.Builder(this)
            .setTitle(tr("Clear sent history?"))
            .setMessage(tr("Only the list is removed. Your files are not deleted."))
            .setPositiveButton(tr("Clear")) { _, _ ->
                persistedSent.clear()
                saveSentHistory()
                rebuildTransferRows()
                Toast.makeText(this, tr("History cleared"), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(tr("Cancel"), null)
            .show()
    }

    // ንዑስ ትሮቹ ከዝርዝሩ በላይ ሁልጊዜ እንዲታዩ ያደርጋል።
    // ማስታወሻ፦ ወላጁ LinearLayout ከሆነ bringToFront() እይታውን ወደ መጨረሻ (ከዝርዝሩ በታች) ያንቀሳቅሰዋል፤
    // ስለዚህ በዚያ ጊዜ ቦታውን ሳንቀይር በ elevation ብቻ ከላይ እናደርገዋለን።
    private fun keepSubTabsOnTop() {
        subTabBar.visibility = View.VISIBLE
        subTabBar.alpha = 1f
        subTabBar.elevation = dp(6).toFloat()
        subTabBar.translationZ = dp(6).toFloat()
        val parent = subTabBar.parent as? ViewGroup ?: return
        if (parent !is LinearLayout) {
            subTabBar.bringToFront()
        }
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

        if (tab == "RECEIVED") {
            if (lvItems.adapter !== transferAdapter) lvItems.adapter = transferAdapter
            // 📥 RECEIVED / 📤 SENT ንዑስ ትሮች በ RECEIVED ትር ውስጥ ሁልጊዜ ይታያሉ
            subTabBar.visibility = View.VISIBLE
            keepSubTabsOnTop()
        } else {
            if (lvItems.adapter !== itemAdapter) lvItems.adapter = itemAdapter
            subTabBar.visibility = View.GONE
        }
        updateSubTabButtons()
    }

    // ትር መምረጥ (በመንካት ወይም በራስ-ሰር)
    private fun selectTab(tabName: String) {
        currentTab = tabName
        btnPickDocumentFiles.visibility = if (tabName == "FILES") View.VISIBLE else View.GONE
        highlightActiveTab(tabButtons, tabName)
        applyTabLayout(tabName)
        filteredItems.clear()
        refreshLists()
        if (tabName == "RECEIVED") {
            rebuildTransferRows()
        }
        if (hasMediaAccess(tabName)) {
            loadItemsForTab(tabName)
        } else {
            ensureMediaPermission(tabName)
        }
    }

    // ወደ RECEIVED ትር ሄዶ ንዑስ ትሩን (SENT ወይም RECEIVED) መምረጥ
    private fun goToTransfers(sent: Boolean) {
        transferSubTab = if (sent) "SENT" else "RECEIVED"
        if (currentTab != "RECEIVED") {
            selectTab("RECEIVED")
        } else {
            updateSubTabButtons()
            rebuildTransferRows()
        }
    }

    private fun refreshLists() {
        itemAdapter.notifyDataSetChanged()
        if (::gridAdapter.isInitialized) gridAdapter.notifyDataSetChanged()
        if (::transferAdapter.isInitialized) transferAdapter.notifyDataSetChanged()
    }

    // የሂደት ቁጥሮች ብቻ ሲቀየሩ ዝርዝሩን ማደስ
    private fun refreshTransferProgress() {
        if (::transferAdapter.isInitialized) transferAdapter.notifyDataSetChanged()
    }

    // የሚታየውን የማስተላለፊያ ዝርዝር እንደገና መገንባት (አዲሱ ከላይ)
    private fun rebuildTransferRows() {
        val q = etSearch.text?.toString().orEmpty().trim().lowercase(Locale.US)
        val source: List<TransferEntry> = if (transferSubTab == "SENT") {
            liveSent + persistedSent
        } else {
            liveReceived + persistedReceived
        }
        transferRows.clear()
        for (e in source) {
            if (q.isEmpty() || e.name.lowercase(Locale.US).contains(q)) {
                transferRows.add(e)
            }
        }
        refreshTransferProgress()
    }

    private fun wrapDone(item: ShareItem): TransferEntry {
        val e = TransferEntry(entryIdCounter.getAndIncrement(), item.title, false, item, item.sizeBytes)
        e.doneBytes = item.sizeBytes
        e.status = ST_DONE
        e.createdAt = 0L
        return e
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
            elevation = dp(6).toFloat()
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
            elevation = dp(6).toFloat()
        }
        root.addView(image)
        root.addView(glyph)
        root.addView(tint)
        root.addView(caption)
        root.addView(play)
        root.addView(badge)
        // ✓ ምልክት እና ▶ ሁልጊዜ ከምስሉ፣ ከመጋረጃው (tint) እና ከጽሑፉ በላይ እንዲታዩ
        play.bringToFront()
        badge.bringToFront()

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

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri != null && uri.scheme == "content") {
            try {
                return contentResolver.loadThumbnail(uri, Size(sizePx, sizePx), null)
            } catch (_: Throwable) {
            }
        }

        if (uri != null && uri.scheme == "content") {
            try {
                val bmp = if (isVideo) videoFrameFromUri(uri) else decodeSampledFromUri(uri, sizePx)
                if (bmp != null) return scaleDown(bmp, sizePx)
            } catch (_: Throwable) {
            }
        }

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

        transferAdapter = TransferAdapter(this, transferRows)

        peerAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, mutableListOf())
        lvPeers.adapter = peerAdapter
    }

    private fun setupListeners() {
        applyLanguageToStaticViews()
        val tabMap = mapOf(
            "RECEIVED" to tabReceived,
            "APP" to tabApp,
            "VIDEO" to tabVideo,
            "PHOTO" to tabPhoto,
            "MUSIC" to tabMusic,
            "FILES" to tabFiles
        )
        tabButtons = tabMap

        tabMap.forEach { (tabName, button) ->
            button.setOnClickListener { selectTab(tabName) }
        }
        highlightActiveTab(tabMap, "APP")

        etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                if (currentTab == "RECEIVED") {
                    rebuildTransferRows()
                } else {
                    filterItems(s?.toString().orEmpty())
                }
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // የ RECEIVE ቁልፍ የመጀመሪያ መልክ ተቀምጦ ይቆያል
        receiveDefaultText = btnReceive.text
        receiveDefaultBg = btnReceive.background?.constantState?.newDrawable()?.mutate()

        // QR / Connect፦ ላኪ ሆኖ ራዳሩን ይከፍታል (ተቀባዮችን ይፈልጋል)
        btnQrConnect.setOnClickListener {
            if (p2pGroupFormed) {
                // ቀድሞ ተገናኝተናል፤ እንደገና መፈለግ ፍጥነትን ስለሚቀንስ መጀመሪያ ማቋረጥ ይጠይቃል
                confirmDisconnectAndRescan()
            } else if (connectionPanel.visibility != View.VISIBLE || isReceiverRole) {
                startSenderRadarScan()
            } else {
                toggleConnectionPanel(show = false)
            }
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
                Toast.makeText(this, tr("Tap items in the list to select them first"), Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val targetIp = connectedPeerIp
            if (!targetIp.isNullOrBlank()) {
                // ቀድሞ ከተገናኘን እንደገና መገናኘት አያስፈልግም፤ ሚናው ተቀባይም ቢሆን በቀጥታ ይልካል
                switchToSenderRole()
                sendSelectedFilesToPeer(targetIp)
            } else {
                // ላኪ ሆኖ ተቀባዮችን በራዳር ላይ ይፈልጋል፤ ተቀባይ ሲነካ ፋይሎቹ በራስ-ሰር ይላካሉ
                startSenderRadarScan()
                Toast.makeText(this, tr("Tap a receiver on the radar to send"), Toast.LENGTH_SHORT).show()
            }
        }

        // Receive፦ ይህ ስልክ ብቻ ይታያል (broadcast)፤ ሌሎች ስልኮችን አይፈልግም
        btnReceive.setOnClickListener {
            startReceiveBroadcastMode()
        }

        lvItems.setOnItemClickListener { _, _, position, _ ->
            if (currentTab == "RECEIVED") {
                onTransferRowClick(position)
                return@setOnItemClickListener
            }
            if (position !in filteredItems.indices) return@setOnItemClickListener
            toggleItemSelection(filteredItems[position])
        }

        lvItems.setOnItemLongClickListener { _, _, position, _ ->
            if (currentTab == "RECEIVED") {
                onTransferRowLongClick(position)
            } else if (position in filteredItems.indices) {
                showItemActionDialog(filteredItems[position])
            }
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
            if (isReceiverRole) return@setOnItemClickListener
            if (position in peers.indices) {
                // ግንኙነቱ እንደተፈጠረ የተመረጡት ፋይሎች በራስ-ሰር እንዲላኩ ምልክት እናደርጋለን
                pendingAutoSend.set(true)
                connectToPeer(peers[position])
            }
        }
    }

    private fun updateSendButton() {
        btnSend.text = tr("SEND") + " (${selectedItems.size})"
        if (selectedItems.isNotEmpty()) {
            val total = selectedItems.values.sumOf { it.sizeBytes }
            updateStatus(trf("Selected %d • %s", selectedItems.size, formatSize(total)))
        }
    }

    private fun visibleSelectableItems(): List<ShareItem> {
        return if (currentTab == "RECEIVED") {
            transferRows.filter { it.status == ST_DONE }.mapNotNull { it.item }
        } else {
            filteredItems
        }
    }

    private fun toggleSelectAllVisible() {
        val visible = visibleSelectableItems()
        if (visible.isEmpty()) return
        val allSelected = visible.all { selectedItems.containsKey(itemKey(it)) }
        if (allSelected) {
            visible.forEach { selectedItems.remove(itemKey(it)) }
            btnSelectAllToggle.text = tr("Select All")
        } else {
            visible.forEach { selectedItems[itemKey(it)] = it }
            btnSelectAllToggle.text = tr("Clear All")
        }
        updateSendButton()
        refreshLists()
    }

    private fun promptDirectIpOrConnect() {
        val input = EditText(this).apply {
            hint = "Peer IP (default Wi-Fi Direct host: 192.168.49.1)"
        }
        startSenderRadarScan()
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
        val lower = item.title.lowercase(Locale.US)
        val isApk = item.isApp || lower.endsWith(".apk") ||
            item.mimeType == "application/vnd.android.package-archive"
        val isImage = item.mimeType.startsWith("image/") ||
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp")

        val actions = mutableListOf<Pair<String, () -> Unit>>()
        fun add(label: String, action: () -> Unit) {
            actions.add(Pair(label, action))
        }

        add(if (isSelected) tr("Deselect") else tr("Select for Send")) { toggleItemSelection(item) }
        if (isVideoItem(item)) add(tr("Play Video in ZenderX")) { playVideoInApp(item) }
        if (isAudioItem(item)) add(tr("Play Music in ZenderX")) { playAudioInApp(item) }
        if (isImage) add(tr("View Photo in ZenderX")) { viewPhotoInApp(item) }
        if (isApk) add(tr("Install APK")) { installApkItem(item) }
        if (item.isApp && !item.packageName.isNullOrBlank() && item.packageName != packageName) {
            add(tr("Uninstall App")) { uninstallAppItem(item) }
        }
        add(tr("Share File")) { shareItem(item) }
        add(tr("Open with External App")) { openItemExternal(item) }
        if (!item.isApp && (!item.filePath.isNullOrBlank() || item.uri != null)) {
            add("🔒 " + tr("Move to Vault")) { moveToVault(item) }
            add(tr("Delete File")) { deleteLocalFileItem(item) }
        }

        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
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
                    text = tr("Close Photo")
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
            startActivity(Intent.createChooser(intent, tr("Share via")))
        } catch (ex: Exception) {
            Toast.makeText(this, "Share error: ${ex.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteLocalFileItem(item: ShareItem) {
        AlertDialog.Builder(this)
            .setTitle(tr("Delete File"))
            .setMessage("Delete ${item.title}?")
            .setPositiveButton(tr("Delete")) { _, _ ->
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
                    Toast.makeText(this, tr("Deleted"), Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, tr("Could not delete file"), Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton(tr("Cancel"), null)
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
            text = tr("Close Player")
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
                .setTitle(tr("Now Playing"))
                .setMessage(item.title)
                .setPositiveButton(tr("Pause / Resume"), null)
                .setNeutralButton(tr("Stop Music")) { _, _ -> stopAudioPlayer() }
                .setNegativeButton(tr("Hide"), null)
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
                    tr("Allow 'Install unknown apps' for ZenderX, then return"),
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
        if (interstitialAd == null) {
            interstitialRetryCount = 0
            loadInterstitialAd()
        }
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

    // አዲስ፦ Transfer Center — ሁሉም ባህሪያት በአንድ ምናሌ
    private fun showSendReceiveChooserDialog() {
        val summary = trf(
            "Sent: %d | Received: %d | Total: %s",
            sentCount.get(), receivedCount.get(), formatSize(totalTransferredBytes.get())
        )
        val quickIp = connectedPeerIp
        val actions = mutableListOf<Pair<String, () -> Unit>>()
        fun add(label: String, action: () -> Unit) {
            actions.add(Pair(label, action))
        }

        add("📲 " + tr("Share ZenderX App")) { shareZenderXApp() }
        add("🌐 " + tr("Web Share (PC / iPhone)")) { openWebShare() }
        add("🔒 " + tr("Private Vault")) { openVault() }
        if (!quickIp.isNullOrBlank() && p2pGroupFormed) {
            add("⚡ " + trf("Quick Send (%d)", selectedItems.size)) { quickSend() }
        }
        add(trf("Send selected files (%d)", selectedItems.size)) { btnSend.performClick() }
        add(tr("Receive mode (Continuous auto-save)")) { btnReceive.performClick() }
        add(tr("Scan QR Code")) { startQrScanner() }
        add("🗜 " + tr("Compress selected to ZIP")) { zipSelected() }
        add("📋 " + tr("Send clipboard text")) { sendClipboardText() }
        if (audioPlayer != null) {
            add(tr("Stop background music") + " (${currentPlayingTitle.orEmpty()})") { stopAudioPlayer() }
        } else {
            add(tr("Enter Peer IP manually")) { promptDirectIpOrConnect() }
        }
        add("🌍 Language / ቋንቋ") { toggleLanguage() }

        AlertDialog.Builder(this)
            .setTitle(tr("ZenderX Transfer Center"))
            .setMessage(summary)
            .setItems(actions.map { it.first }.toTypedArray()) { _, which -> actions[which].second() }
            .show()
    }

    // ===== አዲስ ባህሪዎች፦ ካዝና፣ ZIP፣ Clipboard፣ ቋንቋ =====

    private fun outgoingDir(): File {
        val d = File(cacheDir, "outgoing")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun openVault() {
        startActivity(Intent(this, VaultActivity::class.java))
    }

    private fun toggleLanguage() {
        Lang.set(this, !Lang.amharic)
        recreate()
    }

    // አማርኛ ሲመረጥ በ layout ውስጥ ያሉ ቋሚ ቁልፎችን ጽሑፍ ይቀይራል
    private fun applyLanguageToStaticViews() {
        if (!Lang.amharic) return
        tabReceived.text = "የደረሱ"
        tabApp.text = "መተግበሪያ"
        tabVideo.text = "ቪዲዮ"
        tabPhoto.text = "ፎቶ"
        tabMusic.text = "ሙዚቃ"
        tabFiles.text = "ፋይሎች"
        btnReceive.text = "ተቀበል"
        btnQrConnect.text = "QR / አገናኝ"
        btnScanQr.text = "QR ቃኝ"
        btnClosePanel.text = "ዝጋ"
        btnSend.text = "ላክ (0)"
        etSearch.hint = "ፈልግ"
    }

    // ፋይሉን አመስጥሮ ወደ ካዝና ያስገባል፤ ዋናውን ይሰርዛል
    private fun moveToVault(item: ShareItem) {
        if (!VaultStore.hasPin(this)) {
            Toast.makeText(this, tr("Open Private Vault first to set a PIN"), Toast.LENGTH_LONG).show()
            openVault()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(tr("Move to Vault"))
            .setMessage(tr("Encrypt and hide this file? The original will be deleted."))
            .setPositiveButton(tr("Move to Vault")) { _, _ ->
                ioExecutor.execute {
                    try {
                        openItemStream(item).use { input ->
                            VaultStore.add(this, sanitizeTransferFileName(item), item.mimeType, input)
                        }
                        val deleted = deleteOriginal(item)
                        val uri = item.uri
                        val needsConfirm = !deleted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                            uri != null && uri.scheme == "content"
                        runOnUiThread {
                            selectedItems.remove(itemKey(item))
                            updateSendButton()
                            if (needsConfirm && uri != null) {
                                try {
                                    val pi = MediaStore.createDeleteRequest(contentResolver, listOf(uri))
                                    deleteRequestLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build())
                                    Toast.makeText(this, tr("Added to Vault. Confirm deleting the original."), Toast.LENGTH_LONG).show()
                                } catch (_: Exception) {
                                    Toast.makeText(this, tr("Added to Vault, but the original could not be deleted"), Toast.LENGTH_LONG).show()
                                }
                            } else {
                                Toast.makeText(
                                    this,
                                    tr(if (deleted) "Moved to Vault" else "Added to Vault, but the original could not be deleted"),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            loadItemsForTab(currentTab)
                            updateStorageInfo()
                        }
                    } catch (ex: Exception) {
                        runOnUiThread {
                            Toast.makeText(this, tr("Could not move to Vault") + ": " + (ex.message ?: ""), Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton(tr("Cancel"), null)
            .show()
    }

    private fun deleteOriginal(item: ShareItem): Boolean {
        var deleted = false
        item.filePath?.let { p ->
            val f = File(p)
            if (f.exists()) deleted = f.delete()
        }
        if (!deleted) {
            val u = item.uri
            if (u != null && u.scheme == "content") {
                try {
                    deleted = contentResolver.delete(u, null, null) > 0
                } catch (_: Exception) {
                }
            }
        }
        return deleted
    }

    // የተመረጡትን ፋይሎች ወደ አንድ ZIP በማሳምቅ ለመላክ ያዘጋጃል
    private fun zipSelected() {
        if (selectedItems.isEmpty()) {
            Toast.makeText(this, tr("Select files first"), Toast.LENGTH_SHORT).show()
            return
        }
        val list = selectedItems.values.toList()
        updateStatus(tr("Compressing..."))
        ioExecutor.execute {
            try {
                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val zipFile = File(outgoingDir(), "ZenderX_$stamp.zip")
                val used = HashSet<String>()
                ZipOutputStream(BufferedOutputStream(FileOutputStream(zipFile), streamBufferSize)).use { zo ->
                    zo.setLevel(java.util.zip.Deflater.BEST_SPEED)
                    for (item in list) {
                        val base = sanitizeTransferFileName(item)
                        val dot = base.lastIndexOf('.')
                        val stem = if (dot > 0) base.substring(0, dot) else base
                        val ext = if (dot > 0) base.substring(dot) else ""
                        var entryName = base
                        var n = 1
                        while (!used.add(entryName)) {
                            entryName = "${stem}_($n)$ext"
                            n++
                        }
                        zo.putNextEntry(ZipEntry(entryName))
                        openItemStream(item).use { it.copyTo(zo, streamBufferSize) }
                        zo.closeEntry()
                    }
                }
                val zipItem = ShareItem(zipFile.name, zipFile.length(), "application/zip", null, zipFile.absolutePath)
                runOnUiThread {
                    selectedItems.clear()
                    selectedItems[itemKey(zipItem)] = zipItem
                    updateSendButton()
                    refreshLists()
                    updateStatus(tr("ZIP is ready and selected for send"))
                    Toast.makeText(this, tr("ZIP is ready and selected for send"), Toast.LENGTH_SHORT).show()
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    Toast.makeText(this, tr("ZIP failed") + ": " + (ex.message ?: ""), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // የ clipboard ጽሑፍን እንደ .txt ፋይል ለመላክ ያዘጋጃል
    private fun sendClipboardText() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        val clip = cm.primaryClip
        val text = if (clip != null && clip.itemCount > 0) {
            clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
        } else {
            ""
        }
        if (text.isBlank()) {
            Toast.makeText(this, tr("Clipboard is empty"), Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val f = File(outgoingDir(), "Clipboard_$stamp.txt")
            f.writeText(text)
            val item = ShareItem(f.name, f.length(), "text/plain", null, f.absolutePath)
            selectedItems[itemKey(item)] = item
            updateSendButton()
            refreshLists()
            Toast.makeText(this, tr("Clipboard text is ready to send"), Toast.LENGTH_SHORT).show()
        } catch (ex: Exception) {
            Toast.makeText(this, ex.message ?: "Error", Toast.LENGTH_SHORT).show()
        }
    }

    // አዲስ፦ Web Share፦ የተመረጡትን ፋይሎች ለ PC / iPhone በ browser እንዲወርዱ ያደርጋል
    private fun openWebShare() {
        WebShareHolder.items = selectedItems.values.toList()
        startActivity(Intent(this, WebShareActivity::class.java))
    }

    // አዲስ፦ ቀድሞ ከተገናኘን፣ ራዳሩን ሳንከፍት በመጨረሻው connectedPeerIp ወዲያው መላክ
    private fun quickSend() {
        val ip = connectedPeerIp
        if (ip.isNullOrBlank() || !p2pGroupFormed) {
            Toast.makeText(this, tr("No active connection. Use Scan QR or the radar."), Toast.LENGTH_SHORT).show()
            return
        }
        if (selectedItems.isEmpty()) {
            Toast.makeText(this, tr("Select files first"), Toast.LENGTH_SHORT).show()
            return
        }
        switchToSenderRole()
        sendSelectedFilesToPeer(ip)
    }

    // አዲስ፦ የተጫነውን ZenderX APK ወደ cache ኮፒ አድርጎ በ FileProvider በኩል ለጓደኛ ይልካል
    private fun shareZenderXApp() {
        ioExecutor.execute {
            try {
                val dir = File(cacheDir, "share").apply { mkdirs() }
                val apk = File(dir, "ZenderX.apk")
                File(applicationInfo.sourceDir).copyTo(apk, overwrite = true)
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", apk)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val i = Intent(Intent.ACTION_SEND).apply {
                        type = "application/vnd.android.package-archive"
                        putExtra(Intent.EXTRA_STREAM, uri)
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(Intent.createChooser(i, tr("Share ZenderX")))
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Share error: ${ex.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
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
            startActivity(Intent.createChooser(intent, tr("Open with")))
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

                if (tab == "RECEIVED") {
                    // ከDownloads/ZenderX ብቻ የተነበቡ (ከአፑ መዝጋት በኋላም ይቀራሉ)
                    persistedReceived = loaded.map { wrapDone(it) }
                    rebuildTransferRows()
                    return@runOnUiThread
                }

                allTabItems.clear()
                allTabItems.addAll(loaded)
                btnSelectAllToggle.text = tr("Select All")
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

    // በZenderX የተቀበልናቸው ብቻ (Downloads/ZenderX)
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

    // QR ውስጥ የሚገባው ስም የ Wi-Fi Direct ስም ነው (thisDeviceName)፤ ላኪው በዚህ ስም ተቀባዩን በራዳር ያገኛል
    private fun generateRealDeviceQr() {
        val deviceName = thisDeviceName ?: Build.MODEL ?: "ZenderX-Device"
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

    // አዲስ፦ በ ZenderX ውስጥ ካሜራውን በቀጥታ ይከፍታል (ውጫዊ አፕ አያስፈልግም)
    private fun startQrScanner() {
        val options = ScanOptions().apply {
            setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            setPrompt(tr("Scan the receiver's QR code"))
            setBeepEnabled(false)
            setOrientationLocked(true)
        }
        try {
            qrScanLauncher.launch(options)
        } catch (ex: Exception) {
            Toast.makeText(this, "Camera error: ${ex.message}", Toast.LENGTH_SHORT).show()
        }
    }

    // የተቃኘው ስም ያለው ተቀባይ በራዳር ዝርዝር ውስጥ ካለ ወዲያው ያገናኛል
    private fun tryConnectScannedTarget() {
        val target = scanTargetName ?: return
        val device = peers.firstOrNull { it.deviceName == target } ?: return
        scanTargetName = null
        pendingAutoSend.set(true)
        connectToPeer(device)
    }

    private fun handleScannedQrData(raw: String) {
        val parts = raw.split("|")
        if (parts.size >= 2 && parts[0] == "ZENDERX_P2P") {
            // QR የሚቃኘው ስልክ ላኪ ነው
            switchToSenderRole()
            val targetName = parts[1]
            tvConnectionHeader.text = "Connecting: $targetName"

            if (p2pGroupFormed) {
                updateStatus(tr("Already connected — tap SEND to send files"))
                return
            }

            scanTargetName = targetName
            updateStatus("QR scanned — looking for $targetName...")
            lvPeers.visibility = View.VISIBLE
            toggleConnectionPanel(show = true)

            // ቀድሞ በዝርዝሩ ውስጥ ካለ ወዲያው ያገናኛል፤ ካልሆነ ፍለጋ ይጀምራል
            tryConnectScannedTarget()
            if (scanTargetName != null) {
                discoverPeers()
                // ለ30 ሰከንድ ካልተገኘ ተጠቃሚው ከራዳር በእጅ እንዲመርጥ ይነገረዋል
                mainHandler.postDelayed({
                    if (scanTargetName == targetName && !isFinishing && !isDestroyed) {
                        scanTargetName = null
                        updateStatus(tr("Receiver not found. Make sure it pressed Receive, then pick it from the radar"))
                    }
                }, 30_000L)
            }
        } else if (raw.trim().matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"))) {
            connectedPeerIp = raw.trim()
            updateStatus("IP set: ${raw.trim()}")
            if (!isReceiverRole && !p2pGroupFormed) discoverPeers()
        } else {
            updateStatus(tr("Unknown QR code"))
        }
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
                                // ተቀባይ ሌሎች ስልኮችን በራዳሩ ላይ አያሳይም
                                if (isReceiverRole) {
                                    peers.clear()
                                    peerAdapter.clear()
                                    peerAdapter.notifyDataSetChanged()
                                    return@requestPeers
                                }
                                peers.clear()
                                peers.addAll(peerList.deviceList)
                                peerAdapter.clear()
                                peerAdapter.addAll(peers.map { "${it.deviceName} (${it.deviceAddress})" })
                                peerAdapter.notifyDataSetChanged()
                                // አዲስ፦ ከQR የተቃኘው ስም ያለው መሣሪያ ሲገኝ ወዲያው ያገናኛል
                                tryConnectScannedTarget()
                            }
                        }
                    }

                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        wifiP2pManager?.requestConnectionInfo(p2pChannel) { info: WifiP2pInfo? ->
                            if (info != null && info.groupFormed) {
                                p2pGroupFormed = true
                                // ግንኙነት ተፈጥሯል፤ ፍለጋውን አቁም (ፍጥነት እንዳይቀንስ)
                                try {
                                    wifiP2pManager?.stopPeerDiscovery(p2pChannel, null)
                                } catch (_: Exception) {
                                }
                                isGroupOwner = info.isGroupOwner
                                val ownerIp = info.groupOwnerAddress?.hostAddress
                                if (!isGroupOwner && !ownerIp.isNullOrBlank()) {
                                    connectedPeerIp = ownerIp
                                    // ባለቤቱ ስልክ የእኔን IP እንዲያውቅ "ሰላም" እልካለሁ
                                    sendHello(ownerIp)
                                    // ላኪ ከሆንኩ ፋይሎቹን በራስ-ሰር እልካለሁ
                                    autoSendIfPending(ownerIp)
                                }
                                generateRealDeviceQr()
                                startReceiveServerIfNeeded()
                                toggleConnectionPanel(show = false)
                                updateStatus(tr("Connected! Ready to send or receive."))
                            } else {
                                // ግንኙነቱ ተቋርጧል፤ ተቀባይ ከሆንኩ እንደገና እንዲታይ አደርጋለሁ
                                p2pGroupFormed = false
                                // ያረጀ የWi-Fi Direct IP እንዳይቀር እናጸዳለን
                                if (connectedPeerIp?.startsWith("192.168.49.") == true) {
                                    connectedPeerIp = null
                                }
                                if (isReceiverRole && !isFinishing) {
                                    discoverPeers()
                                }
                            }
                        }
                    }

                    // አዲስ፦ የዚህ ስልክ Wi-Fi Direct ስም ሲታወቅ QR እንደገና ይሠራል
                    WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION -> {
                        @Suppress("DEPRECATION")
                        val dev = intent.getParcelableExtra<WifiP2pDevice>(WifiP2pManager.EXTRA_WIFI_P2P_DEVICE)
                        if (dev != null && dev.deviceName.isNotBlank()) {
                            thisDeviceName = dev.deviceName
                            generateRealDeviceQr()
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

    // ተቀባይ፦ ራሱን ለሌሎች እንዲታይ ያደርጋል፤ ዝርዝር አያሳይም
    private fun startReceiveBroadcastMode() {
        isReceiverRole = true
        pendingAutoSend.set(false)
        scanTargetName = null

        // ራዳሩን መደበቅ እና የድሮውን ዝርዝር ማጽዳት
        peers.clear()
        peerAdapter.clear()
        peerAdapter.notifyDataSetChanged()
        lvPeers.visibility = View.GONE

        startReceiveServerIfNeeded()

        btnReceive.text = tr("RECEIVING ✓")
        btnReceive.setBackgroundColor(Color.parseColor("#059669"))

        mainHandler.removeCallbacks(receiverKeepAlive)
        if (p2pGroupFormed) {
            // ቀድሞ ተገናኝተናል፤ መፈለግ አያስፈልግም (ፍጥነት እንዳይቀንስ)
            toggleConnectionPanel(show = false)
            updateStatus(tr("Connected — ready to receive. Accept/Decline prompt will appear when files arrive"))
        } else {
            toggleConnectionPanel(show = true)
            discoverPeers()
            updateStatus(tr("Receive Ready — visible to senders. Accept/Decline prompt will appear when a sender connects"))
        }
        mainHandler.postDelayed(receiverKeepAlive, 45_000L)
    }

    // ተቀባይ ከነበረ ስልክ ላይ Send ሲነካ ሚናውን ወደ ላኪ ይቀይራል (እንደገና መፈለግ ሳያስፈልግ)
    private fun switchToSenderRole() {
        isReceiverRole = false
        mainHandler.removeCallbacks(receiverKeepAlive)
        resetReceiveButton()
    }

    @SuppressLint("MissingPermission")
    private fun stopDiscoveryQuietly() {
        try {
            wifiP2pManager?.stopPeerDiscovery(p2pChannel, null)
        } catch (_: Exception) {
        }
    }

    private fun confirmDisconnectAndRescan() {
        AlertDialog.Builder(this)
            .setTitle(tr("Already connected"))
            .setMessage(tr("You are already connected. Disconnect and search for other devices?"))
            .setPositiveButton(tr("Disconnect & Search")) { _, _ -> disconnectGroup(thenScan = true) }
            .setNegativeButton(tr("Keep connection"), null)
            .show()
    }

    @SuppressLint("MissingPermission")
    private fun disconnectGroup(thenScan: Boolean) {
        pendingAutoSend.set(false)
        val finish = {
            p2pGroupFormed = false
            connectedPeerIp = null
            if (thenScan && !isFinishing) startSenderRadarScan()
        }
        try {
            wifiP2pManager?.removeGroup(p2pChannel, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    finish()
                }

                override fun onFailure(reason: Int) {
                    finish()
                }
            }) ?: finish()
        } catch (_: Exception) {
            finish()
        }
    }

    // ላኪ፦ አካባቢ ያሉ ተቀባዮችን በራዳር (lvPeers) ላይ ይፈልጋል
    private fun startSenderRadarScan() {
        isReceiverRole = false
        mainHandler.removeCallbacks(receiverKeepAlive)
        resetReceiveButton()

        if (p2pGroupFormed) {
            // ቀድሞ ተገናኝተናል፤ እንደገና መፈለግ ፍጥነትን ይቀንሳል
            toggleConnectionPanel(show = false)
            updateStatus(tr("Already connected — tap SEND to send files"))
            return
        }
        lvPeers.visibility = View.VISIBLE
        toggleConnectionPanel(show = true)
        discoverPeers()
    }

    private fun resetReceiveButton() {
        receiveDefaultText?.let { btnReceive.text = it }
        receiveDefaultBg?.constantState?.newDrawable()?.let { btnReceive.background = it }
    }

    // የላኪው IP በዚህ ስልክ የWi-Fi Direct (p2p) በይነገጽ ንዑስ አውታረ መረብ ውስጥ መሆኑን ያረጋግጣል
    private fun isFromWifiDirectGroup(ip: String): Boolean {
        try {
            val remote = java.net.InetAddress.getByName(ip)
            if (remote !is java.net.Inet4Address) return false
            val remoteBytes = remote.address
            var foundP2pInterface = false
            val ifaces = java.net.NetworkInterface.getNetworkInterfaces()
            if (ifaces != null) {
                for (nif in ifaces) {
                    if (!nif.name.startsWith("p2p", ignoreCase = true)) continue
                    foundP2pInterface = true
                    for (ia in nif.interfaceAddresses) {
                        val local = ia.address as? java.net.Inet4Address ?: continue
                        if (sameSubnet(local.address, remoteBytes, ia.networkPrefixLength.toInt())) {
                            return true
                        }
                    }
                }
            }
            // የp2p በይነገጽ ማግኘት ካልተቻለ (አንዳንድ ስልኮች)፣ መደበኛውን የWi-Fi Direct ክልል ብቻ እንቀበላለን
            return !foundP2pInterface && ip.startsWith("192.168.49.")
        } catch (_: Exception) {
            return false
        }
    }

    private fun sameSubnet(a: ByteArray, b: ByteArray, prefix: Int): Boolean {
        if (a.size != b.size || prefix !in 0..32) return false
        var bits = prefix
        var i = 0
        while (bits > 0 && i < a.size) {
            val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
            if ((a[i].toInt() and mask) != (b[i].toInt() and mask)) return false
            bits -= 8
            i++
        }
        return true
    }

    // የራሱን IP (Loopback / Self-send) ለመለየት
    private fun getLocalIpv4Addresses(): Set<String> {
        val result = mutableSetOf("127.0.0.1", "0.0.0.0")
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return result
            for (nif in ifaces) {
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.hostAddress.isNullOrBlank()) {
                        result.add(addr.hostAddress!!)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return result
    }

    private fun isSelfIp(ip: String): Boolean {
        val clean = ip.trim()
        if (clean.isEmpty()) return true
        return getLocalIpv4Addresses().contains(clean)
    }

    // ላኪ ተቀባይን ከነካ በኋላ ግንኙነቱ ሲፈጠር የተመረጡትን ፋይሎች በራስ-ሰር ይልካል
    // (ተቀባዩ ስልክ ላይ ወዲያው Accept / Decline መስኮት ይመጣል — requestUserReceiveApproval)
    private fun autoSendIfPending(ip: String) {
        if (isReceiverRole) return
        if (!pendingAutoSend.compareAndSet(true, false)) return
        runOnUiThread {
            // ኔትወርኩ እንዲረጋጋ ትንሽ ቆይተን እንልካለን
            mainHandler.postDelayed({
                if (isFinishing || isDestroyed) return@postDelayed
                if (selectedItems.isEmpty()) {
                    updateStatus("Connected! Select files, then tap SEND")
                    return@postDelayed
                }
                toggleConnectionPanel(show = false)
                sendSelectedFilesToPeer(ip)
            }, 700L)
        }
    }

    @SuppressLint("MissingPermission")
    private fun discoverPeers() {
        if (!hasWifiDirectPermissions()) {
            requestNeededPermissions()
            return
        }
        // ማስተላለፍ በሂደት ላይ ሳለ ፍለጋ አይጀምርም (ፍጥነት እንዳይቀንስ)
        if (activeTransfers.get() > 0) return
        wifiP2pManager?.discoverPeers(p2pChannel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                updateStatus(
                    if (isReceiverRole) tr("Waiting for a sender to connect...")
                    else tr("Scanning nearby ZenderX devices...")
                )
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
                    pendingAutoSend.set(false)
                    updateStatus("Connection failed (code $reason). Try again.")
                }
            }
        })
    }

    // ===== መቀበል =====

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
                                // ደህንነት፦ "ሰላም" ከWi-Fi Direct ቡድን (p2p) ውስጥ ካለ መሣሪያ ብቻ ይቀበላል።
                                // ሌላ ማንኛውም መሣሪያ የ connectedPeerIp ን እንዳይቀይር ወይም ፋይሎችን ወደ ራሱ እንዳይጠልፍ።
                                if (remoteIp != "127.0.0.1" && remoteIp != "Unknown" &&
                                    isFromWifiDirectGroup(remoteIp)
                                ) {
                                    connectedPeerIp = remoteIp
                                    // እኔ ላኪ እና ባለቤት (Group Owner) ከሆንኩ፣ የተቀባዩ IP አሁን ታወቀ → በራስ-ሰር ላክ
                                    autoSendIfPending(remoteIp)
                                    updateStatus("Peer connected: $remoteIp — ready to send or receive")
                                }
                                return@use
                            }

                            if (fileCount < 0 || fileCount > maxFilesPerBatch) {
                                output.writeBoolean(false)
                                output.flush()
                                throw IOException("Invalid file batch count: $fileCount")
                            }

                            // አዲስ፦ ላኪው የፋይሎቹን መግለጫ (manifest) መጀመሪያ ይልካል (ለዝውውር መቀጠል)
                            val manifest = ArrayList<ManifestEntry>(fileCount)
                            repeat(fileCount) {
                                manifest.add(
                                    ManifestEntry(input.readUTF(), input.readLong(), input.readUTF())
                                )
                            }

                            val accepted = requestUserReceiveApproval(remoteIp, fileCount)
                            output.writeBoolean(accepted)

                            // አዲስ፦ ለእያንዳንዱ ፋይል ቀድሞ የደረሰውን የባይት መጠን (offset) ለላኪው እንመልሳለን
                            val offsets = LongArray(fileCount)
                            if (accepted) {
                                for (i in 0 until fileCount) {
                                    offsets[i] = resumeOffsetFor(manifest[i])
                                    output.writeLong(offsets[i])
                                }
                            }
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
                                receiveBatch(input, output, fileCount, remoteIp, manifest, offsets)
                            } finally {
                                endTransferBoost()
                            }
                        }
                    } catch (clientEx: Exception) {
                        runOnUiThread {
                            speedDashboardCard.visibility = View.GONE
                            updateStatus(trf("Transfer interrupted: %s. Partial data is kept — resend to resume", clientEx.message ?: ""))
                            Toast.makeText(
                                this@MainActivity,
                                "Transfer interrupted: ${clientEx.message}",
                                Toast.LENGTH_SHORT
                            ).show()
                            rebuildTransferRows()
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

    // አንድ ሙሉ የመቀበል ቡድን (ብዙ ፋይሎች)
    private fun receiveBatch(
        input: DataInputStream,
        output: DataOutputStream,
        fileCount: Int,
        remoteIp: String,
        manifest: List<ManifestEntry>,
        offsets: LongArray
    ) {
        val batch = TransferBatch()
        activeReceiveBatch = batch
        val batchStart = System.nanoTime()
        var batchBytes = 0L
        var doneCount = 0
        var currentEntry: TransferEntry? = null

        try {
            runOnUiThread {
                goToTransfers(sent = false)
                showBigSpeedDashboard(
                    direction = trf("RECEIVING %d FILE(S)", fileCount),
                    fileName = trf("Incoming transfer from %s...", remoteIp),
                    speedMb = 0.0,
                    percent = 0
                )
            }

            for (i in 0 until fileCount) {
                val rawName = input.readUTF()
                val fileSize = input.readLong()
                if (fileSize < 0L) {
                    throw IOException("Invalid file size for $rawName")
                }
                if (fileSize != manifest[i].size) {
                    throw IOException("Manifest mismatch for $rawName")
                }
                val entry = TransferEntry(
                    entryIdCounter.getAndIncrement(),
                    sanitizeIncomingFileName(rawName),
                    false,
                    null,
                    fileSize
                )
                entry.status = ST_ACTIVE
                entry.doneBytes = offsets[i]
                currentEntry = entry
                runOnUiThread {
                    liveReceived.add(0, entry)
                    rebuildTransferRows()
                }

                val got = receiveOneFile(
                    input, output, entry, i, fileCount, batch,
                    manifest[i].key, offsets[i]
                )
                if (entry.status == ST_DONE) {
                    doneCount++
                    batchBytes += got
                }
            }
        } catch (ex: Exception) {
            currentEntry?.let {
                if (it.status == ST_ACTIVE) {
                    it.status = ST_FAILED
                    it.note = ex.message ?: "connection error"
                }
            }
            throw ex
        } finally {
            activeReceiveBatch = null
        }

        val secs = ((System.nanoTime() - batchStart) / 1_000_000_000.0).coerceAtLeast(0.05)
        val avgMb = (batchBytes.toDouble() / (1024.0 * 1024.0)) / secs
        val completed = doneCount

        runOnUiThread {
            if (completed > 0) {
                tvBigTransferDirection.text =
                    trf("RECEIVED COMPLETE ✓  (avg %.1f MB/s)", avgMb)
                tvBigProgressPercent.text = "100%"
                bigProgressBar.progress = 100
                scheduleDashboardHide()
                showInterstitialIfReady()
            } else {
                speedDashboardCard.visibility = View.GONE
                updateStatus(tr("Receive cancelled"))
            }
            updateStorageInfo()
            if (currentTab == "RECEIVED") {
                loadItemsForTab("RECEIVED")
            }
            rebuildTransferRows()
        }
    }

    // አንድ ፋይል በፍሬሞች መቀበል። ያልተሟላው በ partial ፋይል ውስጥ ይቆያል (ግንኙነት ቢቋረጥ)።
    // ተጠቃሚው ከሰረዘ partial ይጠፋል። ሲጠናቀቅ ወደ Downloads/ZenderX ይገለበጣል።
    private fun receiveOneFile(
        input: DataInputStream,
        output: DataOutputStream,
        entry: TransferEntry,
        index: Int,
        totalFiles: Int,
        batch: TransferBatch,
        key: String,
        offset: Long
    ): Long {
        var discard = entry.cancelRequested || batch.cancelAll
        val part = partialFile(key)
        var partOut: OutputStream? = null
        if (!discard) {
            // offset > 0 ከሆነ ከፋይሉ መጨረሻ ይቀጥላል፤ ካልሆነ ከባዶ
            partOut = BufferedOutputStream(FileOutputStream(part, offset > 0L), streamBufferSize)
        }
        val buffer = ByteArray(frameSize)
        var received = offset
        var finished = false
        val startTime = System.nanoTime()
        var lastUi = startTime

        try {
            while (true) {
                if (!discard && (entry.cancelRequested || batch.cancelAll)) {
                    discard = true
                }
                if (discard) {
                    // ለላኪው ማቋረጡን አሳውቅ (አንድ ጊዜ)
                    if (batch.cancelAll) {
                        if (!batch.cancelAllSignaled) {
                            batch.cancelAllSignaled = true
                            output.writeInt(CTRL_CANCEL_ALL)
                            output.flush()
                        }
                    } else if (!entry.cancelSignaled) {
                        entry.cancelSignaled = true
                        output.writeInt(CTRL_CANCEL_FILE)
                        output.writeInt(index)
                        output.flush()
                    }
                    // ተጠቃሚው ሰርዟል፤ partial አያስፈልግም
                    try {
                        partOut?.close()
                    } catch (_: Exception) {
                    }
                    partOut = null
                    part.delete()
                }

                val n = input.readInt()
                if (n == FRAME_END) {
                    finished = true
                    break
                }
                if (n == FRAME_CANCEL) {
                    break
                }
                if (n < 0 || n > frameSize) {
                    throw IOException("Corrupt data frame ($n)")
                }
                input.readFully(buffer, 0, n)
                received += n.toLong()
                entry.doneBytes = received
                partOut?.write(buffer, 0, n)

                val now = System.nanoTime()
                if (now - lastUi >= 200_000_000L) {
                    lastUi = now
                    val elapsedSec = ((now - startTime) / 1_000_000_000.0).coerceAtLeast(0.05)
                    // ፍጥነት የሚሰላው በዚህ ክፍለ ጊዜ በተቀበለው ባይት ብቻ ነው
                    val speedMb = ((received - offset).toDouble() / (1024.0 * 1024.0)) / elapsedSec
                    val frac = if (entry.totalBytes > 0L) received.toDouble() / entry.totalBytes.toDouble() else 1.0
                    val pct = (((index.toDouble() + frac) * 100.0) / totalFiles.coerceAtLeast(1).toDouble())
                        .toInt().coerceIn(0, 100)
                    val label = if (offset > 0L) "${entry.name} (resumed)" else entry.name
                    runOnUiThread {
                        showBigSpeedDashboard(
                            direction = trf("RECEIVING (%d/%d)", index + 1, totalFiles),
                            fileName = label,
                            speedMb = speedMb,
                            percent = pct
                        )
                        refreshTransferProgress()
                    }
                }
            }
        } catch (ex: Exception) {
            // ግንኙነት ተቋርጧል፦ የደረሰውን በ partial ውስጥ አስቀምጠን እንዘጋለን (ለቀጣይ መቀጠል)
            try {
                partOut?.flush()
                partOut?.close()
            } catch (_: Exception) {
            }
            throw ex
        }

        if (finished && !discard) {
            val p = partOut
            if (p == null || received != entry.totalBytes) {
                try {
                    p?.close()
                } catch (_: Exception) {
                }
                part.delete() // የተበላሸ፤ ከባዶ ይጀምር
                throw IOException("Incomplete file: ${entry.name} ($received / ${entry.totalBytes} bytes)")
            }
            p.flush()
            p.close()

            // ከ partial ወደ Downloads/ZenderX መገልበጥ
            val pending = openPendingFile(entry.name, guessMimeType(entry.name))
            try {
                FileInputStream(part).use { it.copyTo(pending.out, streamBufferSize) }
                finishPendingFile(pending)
            } catch (ex: Exception) {
                discardPendingFile(pending)
                throw ex
            }
            part.delete()

            entry.status = ST_DONE
            receivedCount.incrementAndGet()
            val newBytes = received - offset
            totalTransferredBytes.addAndGet(newBytes)
            runOnUiThread {
                liveReceived.remove(entry)
                rebuildTransferRows()
                if (currentTab == "RECEIVED") {
                    loadItemsForTab("RECEIVED")
                }
            }
            return newBytes
        }

        // ተቋርጧል (በላኪ ወይም በተቀባይ)፦ partial ይጠፋል
        try {
            partOut?.close()
        } catch (_: Exception) {
        }
        part.delete()
        entry.status = ST_CANCELLED
        runOnUiThread { rebuildTransferRows() }
        return 0L
    }

    private fun openPendingFile(fileName: String, mime: String): PendingFile {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val unique = resolveUniqueMediaStoreName(fileName)
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, unique)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ZenderX")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Failed to create MediaStore entry for $unique")
            val stream = contentResolver.openOutputStream(uri)
            if (stream == null) {
                try {
                    contentResolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                throw IOException("Cannot open output stream for $unique")
            }
            return PendingFile(BufferedOutputStream(stream, streamBufferSize), uri, null, unique)
        } else {
            val outDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "ZenderX"
            )
            if (!outDir.exists()) outDir.mkdirs()
            val outFile = resolveUniqueLocalFile(outDir, fileName)
            return PendingFile(
                BufferedOutputStream(FileOutputStream(outFile), streamBufferSize),
                null,
                outFile,
                outFile.name
            )
        }
    }

    private fun finishPendingFile(p: PendingFile) {
        p.out.flush()
        p.out.close()
        val uri = p.mediaUri
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && uri != null) {
            val done = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            contentResolver.update(uri, done, null, null)
        }
    }

    private fun discardPendingFile(p: PendingFile) {
        try {
            p.out.close()
        } catch (_: Exception) {
        }
        try {
            p.mediaUri?.let { contentResolver.delete(it, null, null) }
        } catch (_: Exception) {
        }
        try {
            p.file?.delete()
        } catch (_: Exception) {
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
                .setTitle(tr("Incoming Files"))
                .setMessage("Device ($senderIp) wants to send $fileCount file(s). Accept?")
                .setCancelable(false)
                .setPositiveButton(tr("Accept")) { _, _ ->
                    approved.set(true)
                    latch.countDown()
                }
                .setNegativeButton(tr("Decline")) { _, _ ->
                    approved.set(false)
                    latch.countDown()
                }
                .show()
        }

        val answered = latch.await(25, TimeUnit.SECONDS)
        if (!answered) {
            runOnUiThread {
                try {
                    dialogRef?.dismiss()
                } catch (_: Exception) {
                }
            }
        }
        return approved.get()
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

    // ===== መላክ =====

    private fun sendSelectedFilesToPeer(hostIp: String) {
        if (isSelfIp(hostIp)) {
            updateStatus("Self-send blocked: Connect to another phone first")
            Toast.makeText(
                this,
                "Self-send blocked ($hostIp is this phone). Connect to another device first.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val selectedList = selectedItems.values.toList()
        if (selectedList.isEmpty()) return

        ioExecutor.execute {
            beginTransferBoost()
            var entries: List<TransferEntry> = emptyList()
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
                        Toast.makeText(this, tr("Nothing to send (size is 0 or unknown)"), Toast.LENGTH_LONG).show()
                    }
                    return@execute
                }
                if (skipped > 0) {
                    runOnUiThread {
                        Toast.makeText(this, "$skipped file(s) skipped (unknown size)", Toast.LENGTH_SHORT).show()
                    }
                }

                entries = toSend.map { item ->
                    TransferEntry(
                        entryIdCounter.getAndIncrement(),
                        sanitizeTransferFileName(item),
                        true,
                        item,
                        sizes[itemKey(item)] ?: 0L
                    )
                }
                val created = entries

                runOnUiThread {
                    liveSent.addAll(0, created)
                    goToTransfers(sent = true)
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = 0
                    showBigSpeedDashboard(
                        direction = tr("WAITING FOR APPROVAL"),
                        fileName = trf("Asking %s to accept %d file(s)...", hostIp, created.size),
                        speedMb = 0.0,
                        percent = 0
                    )
                    updateStatus(trf("Waiting for %s to accept %d item(s)...", hostIp, created.size))
                }

                val batch = TransferBatch()
                activeSendBatch = batch
                var avgMbResult = 0.0

                Socket().use { socket ->
                    socket.sendBufferSize = socketBufferSize
                    socket.tcpNoDelay = true
                    socket.soTimeout = 30_000
                    socket.connect(InetSocketAddress(hostIp, transferPort), 8000)

                    val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), streamBufferSize))
                    val inAck = DataInputStream(BufferedInputStream(socket.getInputStream()))

                    out.writeInt(created.size)
                    // አዲስ፦ የፋይሎች መግለጫ (ስም፣ መጠን፣ መለያ ቁልፍ) ለዝውውር መቀጠል
                    for (e in created) {
                        val src = e.item ?: throw IllegalStateException("No source for ${e.name}")
                        out.writeUTF(e.name)
                        out.writeLong(e.totalBytes)
                        out.writeUTF(transferKey(src, e.name, e.totalBytes))
                    }
                    out.flush()

                    val accepted = inAck.readBoolean()
                    if (!accepted) {
                        created.forEach {
                            it.status = ST_FAILED
                            it.note = "Declined by receiver"
                        }
                        runOnUiThread {
                            progressBar.visibility = View.GONE
                            speedDashboardCard.visibility = View.GONE
                            updateStatus(tr("Receiver declined the transfer"))
                            Toast.makeText(this, tr("Transfer declined by receiver"), Toast.LENGTH_SHORT).show()
                            rebuildTransferRows()
                        }
                        return@execute
                    }

                    // አዲስ፦ ተቀባዩ ለእያንዳንዱ ፋይል ምን ያህል ባይት እንዳለው ይነግረናል
                    val offsets = LongArray(created.size) { inAck.readLong() }

                    // ከተቀባዩ የሚመጡ የመሰረዝ ትዕዛዞችን የሚያዳምጥ ክር
                    socket.soTimeout = 0
                    val control = Thread {
                        try {
                            while (true) {
                                when (inAck.readInt()) {
                                    CTRL_CANCEL_FILE -> {
                                        val idx = inAck.readInt()
                                        created.getOrNull(idx)?.cancelRequested = true
                                    }
                                    CTRL_CANCEL_ALL -> batch.cancelAll = true
                                }
                            }
                        } catch (_: Exception) {
                        }
                    }
                    control.isDaemon = true
                    control.start()

                    val buffer = ByteArray(frameSize)
                    val safeCount = created.size.coerceAtLeast(1).toDouble()
                    val batchStart = System.nanoTime()
                    var batchBytes = 0L

                    created.forEachIndexed { idx, entry ->
                        val item = entry.item ?: throw IllegalStateException("No source for ${entry.name}")
                        val total = entry.totalBytes

                        out.writeUTF(entry.name)
                        out.writeLong(total)

                        if (batch.cancelAll || entry.cancelRequested) {
                            out.writeInt(FRAME_CANCEL)
                            out.flush()
                            entry.status = ST_CANCELLED
                            return@forEachIndexed
                        }

                        entry.status = ST_ACTIVE
                        // አዲስ፦ ተቀባዩ ካለው ባይት ጀምሮ እንልካለን
                        val startOffset = offsets[idx].let { if (it in 0 until total) it else 0L }
                        var sent = startOffset
                        entry.doneBytes = startOffset
                        var cancelled = false
                        val startTime = System.nanoTime()
                        var lastUi = startTime

                        openItemStream(item).use { stream ->
                            if (startOffset > 0L) skipFully(stream, startOffset)
                            while (sent < total) {
                                if (batch.cancelAll || entry.cancelRequested) {
                                    cancelled = true
                                    break
                                }
                                val toRead = minOf(buffer.size.toLong(), total - sent).toInt()
                                val read = stream.read(buffer, 0, toRead)
                                if (read == -1) break
                                out.writeInt(read)
                                out.write(buffer, 0, read)
                                sent += read.toLong()
                                entry.doneBytes = sent
                                batchBytes += read.toLong()

                                val now = System.nanoTime()
                                if (now - lastUi >= 200_000_000L) {
                                    lastUi = now
                                    val elapsedSec = ((now - startTime) / 1_000_000_000.0).coerceAtLeast(0.05)
                                    // ፍጥነት የሚሰላው በዚህ ክፍለ ጊዜ በተላከው ባይት ብቻ ነው
                                    val speedMb = ((sent - startOffset).toDouble() / (1024.0 * 1024.0)) / elapsedSec
                                    val frac = sent.toDouble() / total.toDouble()
                                    val pct = (((idx.toDouble() + frac) * 100.0) / safeCount).toInt().coerceIn(0, 100)
                                    val label = if (startOffset > 0L) "${entry.name} (resumed)" else entry.name
                                    runOnUiThread {
                                        progressBar.progress = pct
                                        showBigSpeedDashboard(
                                            direction = trf("SENDING (%d/%d)", idx + 1, created.size),
                                            fileName = label,
                                            speedMb = speedMb,
                                            percent = pct
                                        )
                                        refreshTransferProgress()
                                    }
                                }
                            }
                        }

                        if (cancelled) {
                            out.writeInt(FRAME_CANCEL)
                            out.flush()
                            entry.status = ST_CANCELLED
                        } else {
                            if (sent < total) {
                                throw IOException("Could not read the whole file: ${entry.name}")
                            }
                            out.writeInt(FRAME_END)
                            out.flush()
                            // አዲስ፦ የዚህን ፋይል አማካይ ፍጥነት (MB/s) አስልተን እናስቀምጣለን
                            val fileSecs = ((System.nanoTime() - startTime) / 1_000_000_000.0).coerceAtLeast(0.05)
                            entry.speedMbps = ((sent - startOffset).toDouble() / (1024.0 * 1024.0)) / fileSecs
                            entry.status = ST_DONE
                            entry.createdAt = System.currentTimeMillis()
                            sentCount.incrementAndGet()
                            totalTransferredBytes.addAndGet(sent - startOffset)
                            runOnUiThread { finishSentEntry(entry) }
                        }
                    }

                    out.flush()
                    val secs = ((System.nanoTime() - batchStart) / 1_000_000_000.0).coerceAtLeast(0.05)
                    avgMbResult = (batchBytes.toDouble() / (1024.0 * 1024.0)) / secs
                }

                val doneCount = created.count { it.status == ST_DONE }
                runOnUiThread {
                    selectedItems.clear()
                    updateSendButton()
                    btnSelectAllToggle.text = tr("Select All")
                    refreshLists()
                    progressBar.visibility = View.GONE
                    if (doneCount > 0) {
                        tvBigTransferDirection.text =
                            trf("SENT COMPLETE ✓  (avg %.1f MB/s)", avgMbResult)
                        tvBigProgressPercent.text = "100%"
                        bigProgressBar.progress = 100
                        updateStatus(trf("Sent %d of %d item(s) (%s total)", doneCount, created.size, formatSize(totalTransferredBytes.get())))
                        scheduleDashboardHide()
                        showInterstitialIfReady()
                    } else {
                        speedDashboardCard.visibility = View.GONE
                        updateStatus(tr("Transfer cancelled"))
                    }
                    rebuildTransferRows()
                }
            } catch (ex: Exception) {
                entries.forEach {
                    if (it.status == ST_ACTIVE || it.status == ST_QUEUED) {
                        it.status = ST_FAILED
                        it.note = ex.message ?: "connection error"
                    }
                }
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    speedDashboardCard.visibility = View.GONE
                    updateStatus(trf("Send interrupted: %s. Reconnect and tap SEND to resume", ex.message ?: ""))
                    rebuildTransferRows()
                }
            } finally {
                activeSendBatch = null
                endTransferBoost()
            }
        }
    }

    // ሙሉ በሙሉ የተላከ ፋይል ወደ SENT ታሪክ ይሄዳል
    private fun finishSentEntry(entry: TransferEntry) {
        liveSent.remove(entry)
        persistedSent.add(0, entry)
        while (persistedSent.size > 200) {
            persistedSent.removeAt(persistedSent.size - 1)
        }
        saveSentHistory()
        rebuildTransferRows()
    }

    private fun saveSentHistory() {
        try {
            val arr = JSONArray()
            for (e in persistedSent) {
                val src = e.item ?: continue
                val o = JSONObject()
                o.put("name", e.name)
                o.put("size", e.totalBytes)
                o.put("mime", src.mimeType)
                o.put("uri", src.uri?.toString() ?: "")
                o.put("path", src.filePath ?: "")
                o.put("app", src.isApp)
                o.put("pkg", src.packageName ?: "")
                o.put("time", e.createdAt)
                o.put("speed", e.speedMbps)
                arr.put(o)
            }
            historyPrefs.edit().putString("sent", arr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun loadSentHistory() {
        try {
            val raw = historyPrefs.getString("sent", null) ?: return
            val arr = JSONArray(raw)
            val list = mutableListOf<TransferEntry>()
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("name")
                val size = o.optLong("size")
                val uriStr = o.optString("uri")
                val path = o.optString("path")
                val src = ShareItem(
                    title = name,
                    sizeBytes = size,
                    mimeType = o.optString("mime", "application/octet-stream"),
                    uri = if (uriStr.isNotEmpty()) Uri.parse(uriStr) else null,
                    filePath = if (path.isNotEmpty()) path else null,
                    isApp = o.optBoolean("app", false),
                    packageName = o.optString("pkg").ifEmpty { null }
                )
                val e = TransferEntry(entryIdCounter.getAndIncrement(), name, true, src, size)
                e.doneBytes = size
                e.status = ST_DONE
                e.createdAt = o.optLong("time", 0L)
                e.speedMbps = o.optDouble("speed", 0.0)
                list.add(e)
            }
            persistedSent.clear()
            persistedSent.addAll(list)
        } catch (_: Exception) {
        }
    }

    // ሁሉንም በሂደት ላይ ያሉ ማስተላለፎች ማቋረጥ
    private fun cancelAllTransfers() {
        activeSendBatch?.cancelAll = true
        activeReceiveBatch?.cancelAll = true
        for (e in liveSent + liveReceived) {
            if (e.status == ST_QUEUED) e.status = ST_CANCELLED
        }
        refreshTransferProgress()
        updateStatus(tr("Cancelling..."))
    }

    // አንድ ፋይል ማቋረጥ
    private fun cancelEntry(e: TransferEntry) {
        if (e.status == ST_ACTIVE || e.status == ST_QUEUED) {
            e.cancelRequested = true
            if (e.status == ST_QUEUED) e.status = ST_CANCELLED
            refreshTransferProgress()
        }
    }

    private fun removeTransferEntry(e: TransferEntry) {
        liveSent.remove(e)
        liveReceived.remove(e)
        rebuildTransferRows()
    }

    // ===== RECEIVED/SENT ረድፎች፦ መንካትና መጫን =====

    private fun onTransferRowClick(position: Int) {
        if (position !in transferRows.indices) return
        val e = transferRows[position]
        when (e.status) {
            ST_DONE -> {
                val src = e.item ?: return
                openTransferItem(src, e.outgoing)
            }
            ST_CANCELLED, ST_FAILED -> removeTransferEntry(e)
            else -> Toast.makeText(this, tr("In progress — use ✕ to cancel"), Toast.LENGTH_SHORT).show()
        }
    }

    private fun onTransferRowLongClick(position: Int) {
        if (position !in transferRows.indices) return
        val e = transferRows[position]
        if (e.status != ST_DONE) return
        val src = e.item ?: return
        if (e.outgoing) {
            showSentItemDialog(src)
        } else {
            showItemActionDialog(src)
        }
    }

    // የተቀበለውን/የተላከውን ፋይል አይነት አይቶ በቀጥታ መክፈት
    private fun openTransferItem(item: ShareItem, outgoing: Boolean) {
        val lower = item.title.lowercase(Locale.US)
        when {
            item.isApp || lower.endsWith(".apk") -> {
                if (outgoing) {
                    Toast.makeText(this, "App already sent: ${item.title}", Toast.LENGTH_SHORT).show()
                } else {
                    installApkItem(item)
                }
            }
            isVideoItem(item) -> playVideoInApp(item)
            isAudioItem(item) -> playAudioInApp(item)
            item.mimeType.startsWith("image/") -> viewPhotoInApp(item)
            else -> openItemExternal(item)
        }
    }

    // SENT ፋይል ሲጫን፦ ዋናውን ፋይል የሚሰርዝ ምርጫ የለም (ደህንነት)
    private fun showSentItemDialog(item: ShareItem) {
        val isSelected = selectedItems.containsKey(itemKey(item))
        val selectLabel = if (isSelected) tr("Deselect") else tr("Select for Send")
        val actions = arrayOf(selectLabel, tr("Open"))
        AlertDialog.Builder(this)
            .setTitle(item.title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> toggleItemSelection(item)
                    1 -> openTransferItem(item, true)
                }
            }
            .show()
    }

    private fun createTransferRow(): TransferRowHolder {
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
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(34), ViewGroup.LayoutParams.WRAP_CONTENT)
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
        val bar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(6)
            ).apply {
                topMargin = dp(6)
            }
            visibility = View.GONE
        }
        textCol.addView(title)
        textCol.addView(sub)
        textCol.addView(bar)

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
        val cancel = TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginStart = dp(8)
            }
            gravity = Gravity.CENTER
            text = "✕"
            textSize = 16f
            setTextColor(Color.WHITE)
            background = circleDrawable("#B91C1C", "#FCA5A5")
            elevation = dp(6).toFloat()
            visibility = View.GONE
        }
        play.elevation = dp(6).toFloat()

        root.addView(check)
        root.addView(textCol)
        root.addView(play)
        root.addView(cancel)
        // ✕ እና ▶ ሁልጊዜ ከሌሎች እይታዎች (progress bar ወዘተ) በላይ እንዲታዩ
        play.bringToFront()
        cancel.bringToFront()

        val holder = TransferRowHolder(root, check, title, sub, bar, play, cancel)
        check.setOnClickListener {
            val e = holder.entry
            if (e != null && e.status == ST_DONE) {
                e.item?.let { toggleItemSelection(it) }
            }
        }
        play.setOnClickListener {
            holder.entry?.item?.let { playItemInApp(it) }
        }
        cancel.setOnClickListener {
            holder.entry?.let { cancelEntry(it) }
        }
        root.tag = holder
        return holder
    }

    private fun bindTransferRow(h: TransferRowHolder, e: TransferEntry) {
        val src = e.item
        val selected = e.status == ST_DONE && src != null && selectedItems.containsKey(itemKey(src))
        val gray = Color.parseColor("#94A3B8")
        val green = Color.parseColor("#34D399")
        val red = Color.parseColor("#F87171")

        h.root.setBackgroundColor(Color.parseColor(if (selected) "#0F2E24" else "#121619"))
        h.title.text = e.name
        h.title.setTextColor(Color.parseColor(if (selected) "#34D399" else "#F8FAFC"))
        h.bar.visibility = View.GONE
        h.cancel.visibility = View.GONE
        h.play.visibility = View.GONE

        when (e.status) {
            ST_QUEUED -> {
                h.check.text = "…"
                h.check.setTextColor(gray)
                h.sub.text = trf("Waiting • %s", formatSize(e.totalBytes))
                h.sub.setTextColor(gray)
                h.cancel.visibility = View.VISIBLE
            }
            ST_ACTIVE -> {
                val total = e.totalBytes
                val done = e.doneBytes
                val pct = if (total > 0L) ((done * 100L) / total).toInt().coerceIn(0, 100) else 0
                h.check.text = if (e.outgoing) "↑" else "↓"
                h.check.setTextColor(green)
                h.sub.text = if (e.cancelRequested) {
                    tr("Cancelling…")
                } else {
                    "${formatSize(done)} / ${formatSize(total)} • $pct%"
                }
                h.sub.setTextColor(green)
                h.bar.progress = pct
                h.bar.visibility = View.VISIBLE
                h.cancel.visibility = View.VISIBLE
            }
            ST_DONE -> {
                h.check.text = if (selected) "☑" else "☐"
                h.check.setTextColor(if (selected) green else gray)
                val whenText = if (e.createdAt > 0L) {
                    " • " + DateUtils.getRelativeTimeSpanString(
                        e.createdAt,
                        System.currentTimeMillis(),
                        DateUtils.MINUTE_IN_MILLIS
                    )
                } else {
                    ""
                }
                // አዲስ፦ ፍጥነት ካለ ከመጠኑ አጠገብ ይታያል (ለምሳሌ 12.4 MB/s)
                val speedText = if (e.speedMbps > 0.0) {
                    String.format(Locale.US, " • %.1f MB/s", e.speedMbps)
                } else {
                    ""
                }
                h.sub.text = "${formatSize(e.totalBytes)}$speedText$whenText"
                h.sub.setTextColor(gray)
                if (src != null && (isVideoItem(src) || isAudioItem(src))) {
                    h.play.visibility = View.VISIBLE
                }
            }
            ST_CANCELLED -> {
                h.check.text = "✕"
                h.check.setTextColor(red)
                h.sub.text = tr("✕ Cancelled • tap to remove")
                h.sub.setTextColor(red)
            }
            else -> {
                h.check.text = "!"
                h.check.setTextColor(red)
                h.sub.text = trf("⚠ Failed: %s • tap to remove", e.note)
                h.sub.setTextColor(red)
            }
        }
    }

    // ===== የፋይል መጠንና ምንጭ =====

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

    // ===== ዝውውር መቀጠል (Resume) =====

    private fun partialDir(): File {
        val base = getExternalFilesDir("partial") ?: File(filesDir, "partial")
        if (!base.exists()) base.mkdirs()
        return base
    }

    private fun partialFile(key: String): File = File(partialDir(), "$key.part")

    // ለአንድ ፋይል ቋሚ መለያ፤ ፋይሉ ከተቀየረ (መጠን/ጊዜ) መለያው ይቀየራል፤ ያኔ ከባዶ ይጀምራል
    private fun transferKey(item: ShareItem, name: String, size: Long): String {
        val mtime = item.filePath?.let { File(it).lastModified() } ?: 0L
        val raw = "$name|$size|$mtime"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray())
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    // ተቀባይ፦ ለዚህ ፋይል ምን ያህል ባይት አለን?
    private fun resumeOffsetFor(m: ManifestEntry): Long {
        val part = partialFile(m.key)
        if (!part.exists()) return 0L
        val len = part.length()
        return if (len in 1 until m.size) {
            len
        } else {
            part.delete()
            0L
        }
    }

    // ከ7 ቀን በላይ የቆዩ ያልተሟሉ ፋይሎችን ማጽዳት
    private fun cleanOldPartials() {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
        try {
            partialDir().listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
            val dayAgo = System.currentTimeMillis() - 24L * 60 * 60 * 1000
            File(cacheDir, "outgoing").listFiles()?.forEach { if (it.lastModified() < dayAgo) it.delete() }
        } catch (_: Exception) {
        }
    }

    private fun skipFully(s: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val k = s.skip(left)
            if (k > 0) {
                left -= k
            } else {
                if (s.read() == -1) throw IOException("Cannot skip to resume position")
                left--
            }
        }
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
            // ፍጥነት፦ ማስተላለፍ ሲጀምር የሚሰራ ማንኛውንም ፍለጋ (scan) አቁም
            stopDiscoveryQuietly()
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
            .setTitle(tr("Permission needed"))
            .setMessage(tr("Open App settings → Permissions, then allow 'Photos and videos' / 'Music and audio' for ZenderX."))
            .setPositiveButton(tr("Open Settings")) { _, _ ->
                waitingForSettings = true
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.fromParts("package", packageName, null)
                    )
                )
            }
            .setNegativeButton(tr("Later"), null)
            .show()
    }

    private fun allRuntimePermissions(): Array<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
            list.add(Manifest.permission.ACCESS_COARSE_LOCATION)
        }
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

    // አዲስ፦ አስተማማኝ ቅድመ-መጫን፦ በአንድ ጊዜ አንድ ጥያቄ ብቻ፤ ቢከሽፍ ቢበዛ 3 ጊዜ (30፣ 60፣ 90 ሰከንድ) እንደገና ይሞክራል
    private fun loadInterstitialAd() {
        if (isLoadingInterstitial || interstitialAd != null) return
        isLoadingInterstitial = true
        InterstitialAd.load(
            this,
            interstitialUnitId,
            AdRequest.Builder().build(),
            object : InterstitialAdLoadCallback() {
                override fun onAdLoaded(ad: InterstitialAd) {
                    interstitialAd = ad
                    interstitialLoadedAt = System.currentTimeMillis()
                    isLoadingInterstitial = false
                    interstitialRetryCount = 0
                }

                override fun onAdFailedToLoad(error: LoadAdError) {
                    interstitialAd = null
                    isLoadingInterstitial = false
                    if (interstitialRetryCount < 3) {
                        interstitialRetryCount++
                        mainHandler.postDelayed({
                            if (!isFinishing && !isDestroyed) loadInterstitialAd()
                        }, 30_000L * interstitialRetryCount)
                    }
                }
            }
        )
    }

    // ማስተላለፍ ሲያልቅ፤ በ1 ደቂቃ ውስጥ ቢበዛ አንድ ጊዜ
    // አዲስ፦ (1) የ"COMPLETE ✓" ውጤት ለተጠቃሚው ከታየ በኋላ (~1.2 ሰከንድ) ይታያል፣
    // (2) መተግበሪያው ከፊት (foreground) ካልሆነ አይታይም (ማሳያ አይባክንም)፣
    // (3) ከ55 ደቂቃ በላይ የቆየ ማስታወቂያ ጊዜው ስላለፈበት ተጥሎ አዲስ ይጫናል
    private fun showInterstitialIfReady() {
        if (isFinishing || isDestroyed || interstitialShowScheduled) return
        val now = System.currentTimeMillis()
        // ማስታወቂያ ጣልቃ እንዳይገባ፦ በየ3ኛው ማስተላለፍ ብቻ፣ ቢያንስ በ3 ደቂቃ ልዩነት
        transferCompleteCount++
        if (transferCompleteCount % 3 != 0) return
        if (now - lastInterstitialTime < 3 * 60_000L) return

        if (interstitialAd != null && now - interstitialLoadedAt > 55 * 60_000L) {
            interstitialAd = null
        }
        if (interstitialAd == null) {
            loadInterstitialAd()
            return
        }

        interstitialShowScheduled = true
        mainHandler.postDelayed({
            interstitialShowScheduled = false
            presentInterstitial()
        }, 1_200L)
    }

    private fun presentInterstitial() {
        if (isFinishing || isDestroyed) return
        if (!lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return
        val ad = interstitialAd ?: return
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
        lastInterstitialTime = System.currentTimeMillis()
        ad.show(this)
    }

    override fun onDestroy() {
        bannerAdView?.destroy()
        bannerAdView = null

        hideDashboardRunnable?.let { speedDashboardCard.removeCallbacks(it) }
        hideDashboardRunnable = null

        mainHandler.removeCallbacksAndMessages(null)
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

    // ዝርዝር (ሙዚቃ፣ ፋይሎች)፦ ለዘፈንና ለቪዲዮ ▶ ቁልፍ አለው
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

            holder.sub.text = "${formatSize(item.sizeBytes)} • ${tr("Tap to select")}"

            holder.play.visibility =
                if (isVideoItem(item) || isAudioItem(item)) View.VISIBLE else View.GONE

            return holder.root
        }
    }

    // RECEIVED/SENT ዝርዝር፦ በቀጥታ ሂደት፣ መጠን፣ መቶኛና ✕ ማቋረጫ
    private inner class TransferAdapter(
        ctx: Context,
        private val rows: List<TransferEntry>
    ) : ArrayAdapter<TransferEntry>(ctx, 0, rows) {

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val holder: TransferRowHolder = (convertView?.tag as? TransferRowHolder) ?: createTransferRow()
            val e = rows[position]
            holder.entry = e
            bindTransferRow(holder, e)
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
