package com.zenderx.fileshare

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.BroadcastReceiver
import android.content.ContentUris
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
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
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
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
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
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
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

    companion object {
        private const val PROTOCOL_MAGIC = "ZENDERX1"
        private const val MAX_FILES_PER_BATCH = 1000
    }

    private val ioExecutor = Executors.newCachedThreadPool()
    private val transferPort = 8988
    private val streamBufferSize = 128 * 1024

    // Views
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

    // Dynamic speed dashboard
    private lateinit var speedDashboardCard: LinearLayout
    private lateinit var tvBigTransferDirection: TextView
    private lateinit var tvBigSpeedValue: TextView
    private lateinit var tvBigProgressPercent: TextView
    private lateinit var tvBigFileName: TextView
    private lateinit var bigProgressBar: ProgressBar
    private lateinit var btnSelectAllToggle: Button
    private val hideDashboardRunnable = Runnable { speedDashboardCard.visibility = View.GONE }

    private var currentTab = "APP"
    private val allTabItems = mutableListOf<ShareItem>()
    private val filteredItems = mutableListOf<ShareItem>()
    private val selectedItems = linkedMapOf<String, ShareItem>()
    private val pickedItems = CopyOnWriteArrayList<ShareItem>()
    private lateinit var itemAdapter: ShareItemAdapter

    private val peers = mutableListOf<WifiP2pDevice>()
    private lateinit var peerAdapter: ArrayAdapter<String>

    private var wifiP2pManager: WifiP2pManager? = null
    private var p2pChannel: WifiP2pManager.Channel? = null
    private var p2pReceiver: BroadcastReceiver? = null

    // Shared between threads
    @Volatile private var connectedPeerIp: String? = null
    @Volatile private var isGroupOwner = false
    @Volatile private var serverRunning = false
    @Volatile private var serverSocket: ServerSocket? = null

    private val sentCount = AtomicInteger(0)
    private val receivedCount = AtomicInteger(0)
    private val totalTransferredBytes = AtomicLong(0L)

    private var audioPlayer: MediaPlayer? = null
    private var currentPlayingTitle: String? = null
    private var pendingInstallItem: ShareItem? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        updateStorageInfo()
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

    // System file picker: lets the user pick documents (PDF, ZIP, ...) without any extra permission
    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                val (name, size) = queryNameAndSize(uri)
                val mime = contentResolver.getType(uri) ?: "*/*"
                val item = ShareItem(name, size, mime, uri, null)
                pickedItems.add(item)
                selectedItems[itemKey(item)] = item
            }
            btnSend.text = "SEND (${selectedItems.size})"
            if (currentTab == "FILES") loadItemsForTab("FILES") else itemAdapter.notifyDataSetChanged()
            updateStatus("${uris.size} file(s) added to the send list")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            bindViews()
            setupBigSpeedDashboardAndControls()
            setupAdapters()
            setupListeners()
            setupWifiDirect()
            requestNeededPermissions()
            updateStorageInfo()
            generateSimpleDeviceQr()
            startReceiveServerIfNeeded()
            loadItemsForTab("APP")
            updateStatus("Ready — Tap items to select multiple, long-press for Play/Install")
        } catch (ex: Exception) {
            Toast.makeText(this, "Startup error: ${ex.message}", Toast.LENGTH_LONG).show()
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun itemKey(item: ShareItem): String =
        item.filePath ?: item.uri?.toString() ?: item.title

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
            setPadding(dp(8), dp(4), dp(8), dp(4))
            setBackgroundColor(Color.parseColor("#16211D"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val tvHint = TextView(this).apply {
            text = "Tap = Select • Hold = Play/Install"
            setTextColor(Color.parseColor("#A7F3D0"))
            textSize = 12f
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnPickFiles = Button(this).apply {
            text = "Pick Files"
            textSize = 12f
            minWidth = 0
            minimumWidth = 0
            setBackgroundColor(Color.parseColor("#0A5936"))
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { pickFilesLauncher.launch(arrayOf("*/*")) }
        }

        btnSelectAllToggle = Button(this).apply {
            text = "Select All"
            textSize = 12f
            minWidth = 0
            minimumWidth = 0
            setBackgroundColor(Color.parseColor("#0D9488"))
            setTextColor(Color.WHITE)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { toggleSelectAllVisible() }
        }

        selectionBar.addView(tvHint)
        selectionBar.addView(btnPickFiles)
        selectionBar.addView(btnSelectAllToggle)

        speedDashboardCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#064E3B"))
            setPadding(dp(14), dp(11), dp(14), dp(11))
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(8), dp(5), dp(8), dp(5))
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
            setPadding(0, dp(3), 0, dp(5))
        }

        bigProgressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(8)
            )
        }

        speedDashboardCard.addView(tvBigTransferDirection)
        speedDashboardCard.addView(metricsRow)
        speedDashboardCard.addView(tvBigFileName)
        speedDashboardCard.addView(bigProgressBar)

        parentLayout.addView(speedDashboardCard, listIndex)
        parentLayout.addView(selectionBar, listIndex + 1)
    }

    private fun setupAdapters() {
        itemAdapter = ShareItemAdapter(this, filteredItems)
        lvItems.adapter = itemAdapter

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
                highlightActiveTab(tabMap, tabName)
                loadItemsForTab(tabName)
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

        btnClosePanel.setOnClickListener { toggleConnectionPanel(show = false) }

        btnScanQr.setOnClickListener { startQrScanner() }

        btnTransferCenter.setOnClickListener { showSendReceiveChooserDialog() }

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
            updateStatus("Receive Ready — Stay here; incoming files will ask for your approval")
        }

        lvItems.setOnItemClickListener { _, _, position, _ ->
            if (position !in filteredItems.indices) return@setOnItemClickListener
            toggleItemSelection(filteredItems[position])
        }

        lvItems.setOnItemLongClickListener { _, _, position, _ ->
            if (position in filteredItems.indices) showItemActionDialog(filteredItems[position])
            true
        }

        lvPeers.setOnItemClickListener { _, _, position, _ ->
            if (position in peers.indices) connectToPeer(peers[position])
        }
    }

    private fun toggleSelectAllVisible() {
        if (filteredItems.isEmpty()) return
        val allVisibleSelected = filteredItems.all { selectedItems.containsKey(itemKey(it)) }
        if (allVisibleSelected) {
            filteredItems.forEach { selectedItems.remove(itemKey(it)) }
            btnSelectAllToggle.text = "Select All"
        } else {
            filteredItems.forEach { selectedItems[itemKey(it)] = it }
            btnSelectAllToggle.text = "Clear All"
        }
        btnSend.text = "SEND (${selectedItems.size})"
        itemAdapter.notifyDataSetChanged()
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
        val isVideo = item.mimeType.startsWith("video/") ||
            lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".3gp") || lower.endsWith(".avi")
        val isAudio = item.mimeType.startsWith("audio/") ||
            lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".wav") || lower.endsWith(".ogg")
        val isImage = item.mimeType.startsWith("image/") ||
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp")

        val actions = mutableListOf<String>()
        actions.add(selectLabel)

        if (isVideo) actions.add("Play Video in ZenderX")
        if (isAudio) actions.add("Play Music in ZenderX")
        if (isImage) actions.add("View Photo in ZenderX")
        if (isApk) actions.add("Install APK")
        if (item.isApp && !item.packageName.isNullOrBlank() && item.packageName != packageName) {
            actions.add("Uninstall App")
        }
        actions.add("Share File")
        actions.add("Open with External App")
        // Installed apps (packageName != null) can't be deleted as files
        if (item.packageName == null && (item.filePath != null || item.uri != null)) {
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

    // ---------------------------------------------------------------- photo / video / audio

    /** Decodes a downscaled bitmap so large photos can't cause OutOfMemoryError. */
    private fun decodeSampledBitmap(uri: Uri, maxDim: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (bounds.outWidth / sample > maxDim || bounds.outHeight / sample > maxDim) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }

    private fun viewPhotoInApp(item: ShareItem) {
        val uri = resolvePlayableUri(item) ?: return
        ioExecutor.execute {
            val bitmap: Bitmap? = try {
                decodeSampledBitmap(uri, 2048)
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
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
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
                val ok = try {
                    val uri = item.uri
                    if (uri != null && uri.scheme == "content") {
                        contentResolver.delete(uri, null, null) > 0
                    } else {
                        item.filePath?.let { File(it).delete() } ?: false
                    }
                } catch (_: Exception) {
                    false
                }
                if (ok) {
                    selectedItems.remove(itemKey(item))
                    pickedItems.remove(item)
                    btnSend.text = "SEND (${selectedItems.size})"
                    loadItemsForTab(currentTab)
                    updateStorageInfo()
                    Toast.makeText(this, "Deleted", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "Could not delete this file", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun getShareableUri(item: ShareItem): Uri? {
        if (!item.filePath.isNullOrBlank()) {
            val f = File(item.filePath)
            if (f.exists()) {
                try {
                    return FileProvider.getUriForFile(this, "${packageName}.fileprovider", f)
                } catch (_: IllegalArgumentException) {
                    // File is outside the paths declared in file_paths.xml — fall back to its own uri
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
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setVideoURI(uri)
            val controller = MediaController(this@MainActivity)
            controller.setAnchorView(this)
            setMediaController(controller)
        }
        btnClose.setOnClickListener {
            try { videoView.stopPlayback() } catch (_: Exception) {}
            dialog.dismiss()
        }
        dialog.setOnDismissListener {
            try { videoView.stopPlayback() } catch (_: Exception) {}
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
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setDataSource(this@MainActivity, uri)
                setOnPreparedListener {
                    it.start()
                    updateStatus("Playing music: ${item.title}")
                }
                setOnCompletionListener {
                    currentPlayingTitle = null
                    updateStatus("Finished playing: ${item.title}")
                }
                setOnErrorListener { _, _, _ ->
                    updateStatus("Audio error while playing ${item.title}")
                    true
                }
                prepareAsync() // doesn't block the main thread
            }
            audioPlayer = mp
            currentPlayingTitle = item.title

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
                } catch (_: IllegalStateException) {
                    // Not prepared yet — ignore the tap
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
        val pending = pendingInstallItem
        if (pending != null && (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())) {
            pendingInstallItem = null
            installApkItem(pending)
        }
    }

    private fun highlightActiveTab(tabMap: Map<String, Button>, activeKey: String) {
        tabMap.forEach { (key, btn) ->
            btn.setBackgroundColor(Color.parseColor(if (key == activeKey) "#10B981" else "#0A5936"))
        }
    }

    private fun toggleConnectionPanel(show: Boolean) {
        connectionPanel.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun showSendReceiveChooserDialog() {
        val summary = "Sent: ${sentCount.get()} | Received: ${receivedCount.get()} | " +
            "Total: ${formatSize(totalTransferredBytes.get())}"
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
                        if (audioPlayer != null) stopAudioPlayer() else promptDirectIpOrConnect()
                    }
                }
            }
            .show()
    }

    private fun toggleItemSelection(item: ShareItem) {
        val key = itemKey(item)
        if (selectedItems.containsKey(key)) selectedItems.remove(key) else selectedItems[key] = item
        btnSend.text = "SEND (${selectedItems.size})"
        itemAdapter.notifyDataSetChanged()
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

    // ---------------------------------------------------------------- storage / listing

    private fun freeBytes(): Long = try {
        val stat = StatFs(Environment.getExternalStorageDirectory().path)
        stat.availableBlocksLong * stat.blockSizeLong
    } catch (_: Exception) {
        Long.MAX_VALUE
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

    private fun queryNameAndSize(uri: Uri): Pair<String, Long> {
        var name = "File_${System.currentTimeMillis()}"
        var size = 0L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val n = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val s = c.getColumnIndex(OpenableColumns.SIZE)
                    if (n >= 0) c.getString(n)?.let { name = it }
                    if (s >= 0 && !c.isNull(s)) size = c.getLong(s)
                }
            }
        } catch (_: Exception) {
        }
        return Pair(name, size)
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
            ?.use { if (it.moveToFirst()) it.getString(0) else null }
    } catch (_: Exception) {
        null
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
                    "FILES" -> {
                        loaded.addAll(pickedItems)
                        loadMediaItems(MediaStore.Files.getContentUri("external"), "*/*", loaded)
                    }
                }
            } catch (ex: Exception) {
                runOnUiThread { updateStatus("Load info ($tab): ${ex.message}") }
            }

            runOnUiThread {
                allTabItems.clear()
                allTabItems.addAll(loaded)
                btnSelectAllToggle.text = "Select All"
                filterItems(etSearch.text?.toString().orEmpty())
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
            val label = pm.getApplicationLabel(appInfo).toString()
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

    private fun loadReceivedItems(out: MutableList<ShareItem>) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Files we saved through MediaStore are listed through MediaStore too
            val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
            contentResolver.query(
                collection,
                arrayOf(
                    MediaStore.MediaColumns._ID,
                    MediaStore.MediaColumns.DISPLAY_NAME,
                    MediaStore.MediaColumns.SIZE,
                    MediaStore.MediaColumns.MIME_TYPE
                ),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("${Environment.DIRECTORY_DOWNLOADS}/ZenderX%"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC"
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    val name = c.getString(1) ?: "File_$id"
                    val mime = c.getString(3) ?: realMimeType(name)
                    out.add(
                        ShareItem(
                            title = name,
                            sizeBytes = c.getLong(2),
                            mimeType = mime,
                            uri = ContentUris.withAppendedId(collection, id),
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
                        val mime = realMimeType(file.name)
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

    private fun realMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase(Locale.US)
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun filterItems(query: String) {
        val q = query.trim().lowercase(Locale.US)
        filteredItems.clear()
        if (q.isEmpty()) {
            filteredItems.addAll(allTabItems)
        } else {
            filteredItems.addAll(allTabItems.filter { it.title.lowercase(Locale.US).contains(q) })
        }
        itemAdapter.notifyDataSetChanged()
    }

    // ---------------------------------------------------------------- QR

    /** Generates a real, scannable QR code (needs com.google.zxing:core). */
    private fun generateSimpleDeviceQr() {
        val deviceName = Build.MODEL ?: "ZenderX-Device"
        val ipHint = connectedPeerIp ?: "192.168.49.1"
        val payload = "ZENDERX_P2P|$deviceName|$ipHint|$transferPort"
        tvQrInfo.text = "Device: $deviceName (Port $transferPort)"

        try {
            val matrix = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, 512, 512)
            val w = matrix.width
            val h = matrix.height
            val pixels = IntArray(w * h) { i ->
                if (matrix.get(i % w, i / w)) Color.BLACK else Color.WHITE
            }
            ivQrCode.setImageBitmap(Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888))
        } catch (ex: Exception) {
            updateStatus("QR error: ${ex.message}")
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
        val ipRegex = Regex("\\d+\\.\\d+\\.\\d+\\.\\d+")
        val parts = raw.split("|")
        if (parts.size >= 2 && parts[0] == "ZENDERX_P2P") {
            tvConnectionHeader.text = "Connected: ${parts[1]}"
            if (parts.size >= 3 && parts[2].matches(ipRegex)) {
                connectedPeerIp = parts[2]
            }
        } else if (raw.trim().matches(ipRegex)) {
            connectedPeerIp = raw.trim()
        }
        discoverPeers()
    }

    // ---------------------------------------------------------------- Wi-Fi Direct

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
                                }
                                generateSimpleDeviceQr()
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
            // Wi-Fi P2P broadcasts are system broadcasts, so the receiver doesn't need to be exported
            registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(p2pReceiver, filter)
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

    @SuppressLint("MissingPermission")
    private fun connectToPeer(device: WifiP2pDevice) {
        if (!hasWifiDirectPermissions()) {
            requestNeededPermissions()
            return
        }
        val config = WifiP2pConfig().apply { deviceAddress = device.deviceAddress }
        wifiP2pManager?.connect(p2pChannel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                updateStatus("Connecting to ${device.deviceName}...")
            }

            override fun onFailure(reason: Int) {
                updateStatus("Connection failed (code $reason). Try again.")
            }
        })
    }

    // ---------------------------------------------------------------- receiving

    /**
     * Continuous receive server. One bad client never kills the server:
     * every client is handled inside its own try/catch.
     */
    private fun startReceiveServerIfNeeded() {
        if (serverRunning) return
        serverRunning = true
        ioExecutor.execute {
            var ss: ServerSocket? = null
            try {
                ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(transferPort))
                }
                serverSocket = ss
                while (!isFinishing && !ss.isClosed) {
                    val client = try {
                        ss.accept()
                    } catch (ex: Exception) {
                        if (ss.isClosed) break
                        continue
                    }
                    handleClient(client)
                }
            } catch (ex: Exception) {
                if (!isFinishing) updateStatus("Receiver socket note: ${ex.message}")
            } finally {
                try { ss?.close() } catch (_: Exception) {}
                serverSocket = null
                serverRunning = false
            }
        }
    }

    /** Asks the user to accept or decline an incoming batch. Blocks the IO thread (max 30 s). */
    private fun askAcceptIncoming(senderName: String, count: Int): Boolean {
        val latch = CountDownLatch(1)
        val accepted = AtomicBoolean(false)
        val dialogHolder = arrayOfNulls<AlertDialog>(1)

        runOnUiThread {
            if (isFinishing) {
                latch.countDown()
                return@runOnUiThread
            }
            dialogHolder[0] = AlertDialog.Builder(this)
                .setTitle("Incoming files")
                .setMessage("$senderName wants to send you $count file(s). Accept?")
                .setCancelable(false)
                .setPositiveButton("Accept") { _, _ ->
                    accepted.set(true)
                    latch.countDown()
                }
                .setNegativeButton("Decline") { _, _ -> latch.countDown() }
                .show()
        }

        val answered = latch.await(30, TimeUnit.SECONDS)
        if (!answered) runOnUiThread { dialogHolder[0]?.dismiss() }
        return accepted.get()
    }

    private fun handleClient(client: Socket) {
        try {
            client.use {
                client.soTimeout = 30_000
                val remoteIp = client.inetAddress?.hostAddress
                val input = DataInputStream(BufferedInputStream(client.getInputStream(), streamBufferSize))
                val output = DataOutputStream(BufferedOutputStream(client.getOutputStream()))

                // Handshake
                if (input.readUTF() != PROTOCOL_MAGIC) throw IOException("Unknown sender")
                val senderName = input.readUTF().take(60)
                val fileCount = input.readInt()
                if (fileCount !in 1..MAX_FILES_PER_BATCH) throw IOException("Invalid file count")

                val accepted = askAcceptIncoming(senderName, fileCount)
                output.writeBoolean(accepted)
                output.flush()
                if (!accepted) {
                    updateStatus("Declined transfer from $senderName")
                    return
                }

                if (!remoteIp.isNullOrBlank() && remoteIp != "127.0.0.1") {
                    connectedPeerIp = remoteIp
                }

                runOnUiThread {
                    showBigSpeedDashboard("RECEIVING $fileCount FILE(S)", "Incoming transfer...", 0.0, 0)
                }

                for (i in 0 until fileCount) {
                    val fileName = sanitizeFileName(input.readUTF())
                    val fileSize = input.readLong()
                    if (fileSize < 0L) throw IOException("Invalid file size")
                    if (fileSize > freeBytes()) throw IOException("Not enough storage space")

                    val savedName = saveIncomingFile(fileName, fileSize, input, i, fileCount)
                    receivedCount.incrementAndGet()
                    totalTransferredBytes.addAndGet(fileSize)
                    runOnUiThread {
                        updateStatus("Received (${i + 1}/$fileCount): $savedName")
                        updateStorageInfo()
                        if (currentTab == "RECEIVED") loadItemsForTab("RECEIVED")
                    }
                }

                runOnUiThread {
                    tvBigTransferDirection.text = "RECEIVED COMPLETE ✓"
                    tvBigProgressPercent.text = "100%"
                    bigProgressBar.progress = 100
                    speedDashboardCard.removeCallbacks(hideDashboardRunnable)
                    speedDashboardCard.postDelayed(hideDashboardRunnable, 3500L)
                }
            }
        } catch (ex: Exception) {
            runOnUiThread {
                speedDashboardCard.visibility = View.GONE
                updateStatus("Receive failed: ${ex.message}")
            }
        }
    }

    /** Saves ONE copy of the incoming file. Returns the final saved name. */
    private fun saveIncomingFile(
        fileName: String,
        fileSize: Long,
        input: DataInputStream,
        itemIndex: Int,
        totalItems: Int
    ): String {
        val progress = progressReporter("RECEIVING", fileName, fileSize, itemIndex, totalItems, false)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = contentResolver
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, realMimeType(fileName))
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ZenderX")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Cannot create file")
            try {
                val os = resolver.openOutputStream(uri) ?: throw IOException("Cannot open file for writing")
                BufferedOutputStream(os, streamBufferSize).use { copyExactly(input, it, fileSize, progress) }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (e: Exception) {
                // Never leave a half-written file behind
                try { resolver.delete(uri, null, null) } catch (_: Exception) {}
                throw e
            }
            return queryDisplayName(uri) ?: fileName
        } else {
            val outDir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                "ZenderX"
            )
            if (!outDir.exists()) outDir.mkdirs()
            val outFile = uniqueFile(outDir, fileName)
            try {
                BufferedOutputStream(FileOutputStream(outFile), streamBufferSize).use {
                    copyExactly(input, it, fileSize, progress)
                }
            } catch (e: Exception) {
                outFile.delete()
                throw e
            }
            return outFile.name
        }
    }

    /** Copies exactly [fileSize] bytes; throws if the connection ends early. */
    private fun copyExactly(
        input: DataInputStream,
        out: OutputStream,
        fileSize: Long,
        onProgress: (Long) -> Unit
    ) {
        val buffer = ByteArray(streamBufferSize)
        var remaining = fileSize
        var done = 0L
        while (remaining > 0) {
            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
            val read = input.read(buffer, 0, toRead)
            if (read == -1) throw IOException("Connection lost — file incomplete")
            out.write(buffer, 0, read)
            remaining -= read.toLong()
            done += read.toLong()
            onProgress(done)
        }
        out.flush()
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var i = 1
        while (true) {
            f = File(dir, if (ext.isEmpty()) "$base ($i)" else "$base ($i).$ext")
            if (!f.exists()) return f
            i++
        }
    }

    /** Keeps Amharic and other Unicode names; only removes characters that are illegal in file names. */
    private fun sanitizeFileName(raw: String): String {
        var n = raw.replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), "_").trim().trimStart('.')
        if (n.isEmpty()) n = "file_${System.currentTimeMillis()}"
        if (n.length > 120) {
            val ext = n.substringAfterLast('.', "").take(10)
            n = n.take(100) + if (ext.isNotEmpty()) ".$ext" else ""
        }
        return n
    }

    // ---------------------------------------------------------------- sending

    private fun sendSelectedFilesToPeer(hostIp: String) {
        val toSend = selectedItems.values.toList()
        if (toSend.isEmpty()) return

        ioExecutor.execute {
            runOnUiThread {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = 0
                showBigSpeedDashboard("SENDING ${toSend.size} FILE(S)", "Connecting to $hostIp...", 0.0, 0)
                updateStatus("Sending ${toSend.size} item(s) to $hostIp...")
            }

            try {
                Socket().use { socket ->
                    socket.sendBufferSize = streamBufferSize
                    socket.connect(InetSocketAddress(hostIp, transferPort), 8000)
                    socket.soTimeout = 60_000
                    val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), streamBufferSize))
                    val reply = DataInputStream(socket.getInputStream())

                    // Handshake: the receiver must accept first
                    out.writeUTF(PROTOCOL_MAGIC)
                    out.writeUTF(Build.MODEL ?: "Android")
                    out.writeInt(toSend.size)
                    out.flush()
                    runOnUiThread { tvBigFileName.text = "Waiting for receiver to accept..." }
                    if (!reply.readBoolean()) throw IOException("Receiver declined the transfer")

                    val buffer = ByteArray(streamBufferSize)

                    toSend.forEachIndexed { idx, item ->
                        val cleanName = transferFileName(item)
                        val (stream, totalBytes) = openItemStreamAndSize(item)

                        out.writeUTF(cleanName)
                        out.writeLong(totalBytes)

                        val progress = progressReporter("SENDING", cleanName, totalBytes, idx, toSend.size, true)
                        var sentForItem = 0L
                        stream.use { raw ->
                            BufferedInputStream(raw, streamBufferSize).use { bis ->
                                while (true) {
                                    val read = bis.read(buffer)
                                    if (read == -1) break
                                    out.write(buffer, 0, read)
                                    sentForItem += read.toLong()
                                    progress(sentForItem)
                                }
                            }
                        }
                        if (sentForItem != totalBytes) {
                            throw IOException("File changed while sending: $cleanName")
                        }
                        out.flush()
                        sentCount.incrementAndGet()
                        totalTransferredBytes.addAndGet(sentForItem)
                    }
                    out.flush()
                }

                runOnUiThread {
                    selectedItems.clear()
                    btnSend.text = "SEND (0)"
                    btnSelectAllToggle.text = "Select All"
                    itemAdapter.notifyDataSetChanged()
                    progressBar.visibility = View.GONE
                    tvBigTransferDirection.text = "SENT COMPLETE ✓"
                    tvBigProgressPercent.text = "100%"
                    bigProgressBar.progress = 100
                    updateStatus("All ${toSend.size} item(s) sent! (${formatSize(totalTransferredBytes.get())} total)")
                    speedDashboardCard.removeCallbacks(hideDashboardRunnable)
                    speedDashboardCard.postDelayed(hideDashboardRunnable, 3500L)
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    speedDashboardCard.visibility = View.GONE
                    updateStatus("Send failed: ${ex.message}")
                }
            }
        }
    }

    /** Returns a throttled callback (max ~5 UI updates per second) that reports speed and percent. */
    private fun progressReporter(
        verb: String,
        fileName: String,
        fileSize: Long,
        idx: Int,
        total: Int,
        updateMainBar: Boolean
    ): (Long) -> Unit {
        val startTime = System.nanoTime()
        var lastUiUpdate = startTime
        return { done ->
            val now = System.nanoTime()
            if (now - lastUiUpdate >= 200_000_000L) {
                lastUiUpdate = now
                val elapsedSec = ((now - startTime) / 1_000_000_000.0).coerceAtLeast(0.05)
                val speedMb = (done / (1024.0 * 1024.0)) / elapsedSec
                val fraction = if (fileSize > 0L) done.toFloat() / fileSize.toFloat() else 1f
                val pct = (((idx + fraction) * 100f) / total).toInt().coerceIn(0, 100)
                runOnUiThread {
                    if (updateMainBar) progressBar.progress = pct
                    showBigSpeedDashboard("$verb (${idx + 1}/$total)", fileName, speedMb, pct)
                }
            }
        }
    }

    private fun showBigSpeedDashboard(
        direction: String,
        fileName: String,
        speedMb: Double,
        percent: Int
    ) {
        speedDashboardCard.removeCallbacks(hideDashboardRunnable)
        speedDashboardCard.visibility = View.VISIBLE
        tvBigTransferDirection.text = direction
        tvBigSpeedValue.text = String.format(Locale.US, "%.1f MB/s", speedMb)
        tvBigProgressPercent.text = "$percent%"
        tvBigFileName.text = fileName
        bigProgressBar.progress = percent
    }

    private fun transferFileName(item: ShareItem): String {
        // Installed apps are titled "Label (package)"; real files keep their full name
        val base = if (item.isApp && item.packageName != null) {
            item.title.substringBeforeLast(" (")
        } else {
            item.title
        }
        val clean = sanitizeFileName(base)
        return if (item.isApp && !clean.endsWith(".apk", ignoreCase = true)) "$clean.apk" else clean
    }

    private fun openItemStreamAndSize(item: ShareItem): Pair<InputStream, Long> {
        if (!item.filePath.isNullOrBlank()) {
            val f = File(item.filePath)
            if (f.exists()) {
                return Pair(FileInputStream(f), f.length())
            }
        }
        val uri = item.uri ?: throw IllegalStateException("No readable source for ${item.title}")
        val stream = contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("Unable to open stream for ${item.title}")
        val size = if (item.sizeBytes > 0L) {
            item.sizeBytes
        } else {
            try {
                contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L
            } catch (_: Exception) {
                -1L
            }
        }
        if (size < 0L) {
            stream.close()
            throw IllegalStateException("Unknown file size for ${item.title}")
        }
        return Pair(stream, size)
    }

    // ---------------------------------------------------------------- permissions

    /** Wi-Fi Direct only needs its own permission; media permissions are separate. */
    private fun wifiPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    private fun mediaPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(
                Manifest.permission.READ_MEDIA_IMAGES,
                Manifest.permission.READ_MEDIA_VIDEO,
                Manifest.permission.READ_MEDIA_AUDIO
            )
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        } else {
            // Android 9 and below also need WRITE to save received files
            arrayOf(
                Manifest.permission.READ_EXTERNAL_STORAGE,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            )
        }

    private fun hasWifiDirectPermissions(): Boolean = wifiPermissions().all {
        ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
    }

    private fun requestNeededPermissions() {
        val missing = (wifiPermissions() + mediaPermissions()).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    // ---------------------------------------------------------------- misc

    /** Safe to call from any thread. */
    private fun updateStatus(msg: String) {
        runOnUiThread { tvStatus.text = "Status: $msg" }
    }

    override fun onDestroy() {
        stopAudioPlayer()
        p2pReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        // Close the server socket so the port is free next time the app starts
        try { serverSocket?.close() } catch (_: Exception) {}
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private inner class ShareItemAdapter(
        ctx: Context,
        private val items: List<ShareItem>
    ) : ArrayAdapter<ShareItem>(ctx, 0, items) {

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = convertView ?: layoutInflater.inflate(
                android.R.layout.simple_list_item_2,
                parent,
                false
            )

            val item = items[position]
            val titleView = row.findViewById<TextView>(android.R.id.text1)
            val subView = row.findViewById<TextView>(android.R.id.text2)

            val isSelected = selectedItems.containsKey(itemKey(item))

            row.setBackgroundColor(Color.parseColor(if (isSelected) "#0F2E24" else "#121619"))

            val prefix = if (isSelected) "☑ " else "☐ "
            titleView.text = "$prefix${item.title}"
            titleView.setTextColor(Color.parseColor(if (isSelected) "#34D399" else "#F8FAFC"))
            titleView.textSize = 14f

            subView.text = "${formatSize(item.sizeBytes)} • Tap to select • Hold for Play/Install"
            subView.setTextColor(Color.parseColor("#94A3B8"))
            subView.textSize = 12f

            return row
        }
    }
}
