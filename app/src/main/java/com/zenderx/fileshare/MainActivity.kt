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
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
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
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.Locale
import java.util.concurrent.Executors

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
    private val transferPort = 8988
    private val streamBufferSize = 128 * 1024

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
    private var connectedHostAddress: String? = null
    private var isGroupOwner = false
    private var serverRunning = false

    private var sentCount = 0
    private var receivedCount = 0
    private var totalTransferredBytes = 0L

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        try {
            setContentView(R.layout.activity_main)
            bindViews()
            setupAdapters()
            setupListeners()
            setupWifiDirect()
            requestNeededPermissions()
            updateStorageInfo()
            generateSimpleDeviceQr()
            loadItemsForTab("APP")
            updateStatus("Ready — Select items to send or tap any item for actions")
        } catch (ex: Exception) {
            Toast.makeText(this, "Startup error: ${ex.message}", Toast.LENGTH_LONG).show()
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
                Toast.makeText(this, "Select at least one file or app first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val targetIp = connectedHostAddress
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
            updateStatus("Receive mode active — Waiting for sender or QR connection...")
        }

        lvItems.setOnItemClickListener { _, _, position, _ ->
            if (position !in filteredItems.indices) return@setOnItemClickListener
            val item = filteredItems[position]
            showItemActionDialog(item)
        }

        lvItems.setOnItemLongClickListener { _, _, position, _ ->
            if (position !in filteredItems.indices) return@setOnItemLongClickListener true
            toggleItemSelection(filteredItems[position])
            true
        }

        lvPeers.setOnItemClickListener { _, _, position, _ ->
            if (position in peers.indices) {
                connectToPeer(peers[position])
            }
        }
    }

    private fun promptDirectIpOrConnect() {
        val input = EditText(this).apply {
            hint = "Peer IP (e.g. 192.168.49.1) or leave blank for Wi-Fi Direct"
        }
        toggleConnectionPanel(show = true)
        discoverPeers()
        AlertDialog.Builder(this)
            .setTitle("Send (${selectedItems.size} item(s))")
            .setMessage("Pick a discovered Wi-Fi Direct device below, scan QR, or enter peer IP directly:")
            .setView(input)
            .setPositiveButton("Send to IP") { _, _ ->
                val ip = input.text?.toString()?.trim().orEmpty()
                if (ip.isNotEmpty()) {
                    connectedHostAddress = ip
                    sendSelectedFilesToPeer(ip)
                } else {
                    Toast.makeText(this, "Select a device from the list or scan QR", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showItemActionDialog(item: ShareItem) {
        val key = item.filePath ?: item.uri?.toString() ?: item.title
        val isSelected = selectedItems.containsKey(key)
        val selectLabel = if (isSelected) "Deselect for Send" else "Select for Send"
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
        if (!item.isApp && !item.filePath.isNullOrBlank()) {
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
        val uri = resolvePlayableUri(item)
        if (uri == null) {
            Toast.makeText(this, "Cannot open image", Toast.LENGTH_SHORT).show()
            return
        }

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
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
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
            val targetUri = getShareableUri(item)
            if (targetUri == null) {
                Toast.makeText(this, "Cannot share item", Toast.LENGTH_SHORT).show()
                return
            }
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
        val path = item.filePath ?: return
        val file = File(path)
        if (!file.exists()) return

        AlertDialog.Builder(this)
            .setTitle("Delete File")
            .setMessage("Delete ${item.title}?")
            .setPositiveButton("Delete") { _, _ ->
                if (file.delete()) {
                    val key = item.filePath
                    selectedItems.remove(key)
                    btnSend.text = "SEND (${selectedItems.size})"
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
        val uri = resolvePlayableUri(item)
        if (uri == null) {
            Toast.makeText(this, "Cannot locate video source", Toast.LENGTH_SHORT).show()
            return
        }

        val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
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

        videoView.setOnPreparedListener { mp ->
            mp.isLooping = false
            videoView.start()
        }
        videoView.setOnErrorListener { _, _, _ ->
            Toast.makeText(this, "Unable to play video inside app", Toast.LENGTH_SHORT).show()
            false
        }
    }

    private fun playAudioInApp(item: ShareItem) {
        stopAudioPlayer()
        val uri = resolvePlayableUri(item)
        if (uri == null) {
            Toast.makeText(this, "Cannot locate audio source", Toast.LENGTH_SHORT).show()
            return
        }

        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .build()
                )
                setDataSource(this@MainActivity, uri)
                prepare()
                start()
            }
            audioPlayer = mp
            currentPlayingTitle = item.title
            updateStatus("Playing music: ${item.title}")

            val dialog = AlertDialog.Builder(this)
                .setTitle("Now Playing (Continues in background)")
                .setMessage(item.title)
                .setPositiveButton("Pause / Resume", null)
                .setNeutralButton("Stop Music") { _, _ -> stopAudioPlayer() }
                .setNegativeButton("Close Box", null)
                .create()

            dialog.show()
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
                val player = audioPlayer ?: return@setOnClickListener
                if (player.isPlaying) {
                    player.pause()
                    updateStatus("Paused: ${item.title}")
                } else {
                    player.start()
                    updateStatus("Playing music: ${item.title}")
                }
            }

            mp.setOnCompletionListener {
                currentPlayingTitle = null
                updateStatus("Finished playing: ${item.title}")
            }
        } catch (ex: Exception) {
            Toast.makeText(this, "Audio playback error: ${ex.message}", Toast.LENGTH_SHORT).show()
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
        if (!item.filePath.isNullOrBlank()) {
            val f = File(item.filePath)
            if (f.exists()) {
                return Uri.fromFile(f)
            }
        }
        return item.uri
    }

    private fun installApkItem(item: ShareItem) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !packageManager.canRequestPackageInstalls()) {
                pendingInstallItem = item
                Toast.makeText(
                    this,
                    "Allow 'Install unknown apps' for ZenderX, then return to install",
                    Toast.LENGTH_LONG
                ).show()
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
                return
            }

            val apkUri: Uri? = if (!item.filePath.isNullOrBlank()) {
                val f = File(item.filePath)
                if (!f.exists()) null
                else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    FileProvider.getUriForFile(this, "${packageName}.fileprovider", f)
                } else {
                    Uri.fromFile(f)
                }
            } else {
                item.uri
            }

            if (apkUri == null) {
                Toast.makeText(this, "APK file not found", Toast.LENGTH_SHORT).show()
                return
            }

            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(apkUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(installIntent)
        } catch (ex: Exception) {
            Toast.makeText(this, "Install error: ${ex.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun uninstallAppItem(item: ShareItem) {
        val pkg = item.packageName
        if (pkg.isNullOrBlank() || pkg == packageName) {
            Toast.makeText(this, "Cannot uninstall this app", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val intent = Intent(Intent.ACTION_DELETE).apply {
                data = Uri.parse("package:$pkg")
            }
            uninstallLauncher.launch(intent)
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
            btn.setBackgroundColor(
                Color.parseColor(if (key == activeKey) "#10B981" else "#0A5936")
            )
        }
    }

    private fun toggleConnectionPanel(show: Boolean) {
        connectionPanel.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun showSendReceiveChooserDialog() {
        val summary = "Sent: $sentCount | Received: $receivedCount | Shared: ${formatSize(totalTransferredBytes)}"
        val options = arrayOf(
            "Send selected files (${selectedItems.size})",
            "Receive files (Open receiver & QR)",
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
        val key = item.filePath ?: item.uri?.toString() ?: item.title
        if (selectedItems.containsKey(key)) {
            selectedItems.remove(key)
        } else {
            selectedItems[key] = item
        }
        btnSend.text = "SEND (${selectedItems.size})"
        itemAdapter.notifyDataSetChanged()
    }

    private fun openItemExternal(item: ShareItem) {
        try {
            val targetUri = getShareableUri(item)
            if (targetUri == null) {
                Toast.makeText(this, "Cannot open file", Toast.LENGTH_SHORT).show()
                return
            }

            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(targetUri, item.mimeType.ifBlank { "*/*" })
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(Intent.createChooser(intent, "Open with"))
        } catch (ex: Exception) {
            Toast.makeText(this, "No app found to open: ${ex.message}", Toast.LENGTH_SHORT).show()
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
                    "FILES" -> loadMediaItems(MediaStore.Files.getContentUri("external"), "*/*", loaded)
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    updateStatus("Load info ($tab): ${ex.message}")
                }
            }

            runOnUiThread {
                allTabItems.clear()
                allTabItems.addAll(loaded)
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

    private fun loadReceivedItems(out: MutableList<ShareItem>) {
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

    private fun guessMimeType(fileName: String): String {
        val lower = fileName.lowercase(Locale.US)
        return when {
            lower.endsWith(".mp4") || lower.endsWith(".mkv") || lower.endsWith(".avi") || lower.endsWith(".3gp") -> "video/*"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".png") || lower.endsWith(".webp") -> "image/*"
            lower.endsWith(".mp3") || lower.endsWith(".m4a") || lower.endsWith(".wav") || lower.endsWith(".ogg") -> "audio/*"
            lower.endsWith(".apk") -> "application/vnd.android.package-archive"
            lower.endsWith(".pdf") -> "application/pdf"
            else -> "*/*"
        }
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

    private fun generateSimpleDeviceQr() {
        val deviceName = Build.MODEL ?: "ZenderX-Device"
        val ipHint = connectedHostAddress ?: "P2P"
        val payload = "ZENDERX_P2P|$deviceName|$ipHint|$transferPort"
        tvQrInfo.text = "Device: $deviceName (Port $transferPort)"

        val size = 240
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)

        val hash = payload.hashCode()
        val cells = 15
        val cellSize = size / cells
        for (r in 0 until cells) {
            for (c in 0 until cells) {
                val isFinder = (r < 3 && c < 3) || (r < 3 && c >= cells - 3) || (r >= cells - 3 && c < 3)
                val bit = if (isFinder) {
                    (r == 0 || r == 2 || c == 0 || c == 2 || (r == 1 && c == 1))
                } else {
                    (((hash + r * 31 + c * 17) ushr ((r + c) % 16)) and 1) == 1
                }
                if (bit) {
                    for (py in 0 until cellSize) {
                        for (px in 0 until cellSize) {
                            val x = c * cellSize + px
                            val y = r * cellSize + py
                            if (x < size && y < size) bmp.setPixel(x, y, Color.BLACK)
                        }
                    }
                }
            }
        }
        ivQrCode.setImageBitmap(bmp)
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
        updateStatus("QR scanned: $raw")
        val parts = raw.split("|")
        if (parts.size >= 2 && parts[0] == "ZENDERX_P2P") {
            tvConnectionHeader.text = "Target: ${parts[1]}"
            if (parts.size >= 3 && parts[2].matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"))) {
                connectedHostAddress = parts[2]
            }
        } else if (raw.trim().matches(Regex("\\d+\\.\\d+\\.\\d+\\.\\d+"))) {
            connectedHostAddress = raw.trim()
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
                                connectedHostAddress = info.groupOwnerAddress?.hostAddress
                                generateSimpleDeviceQr()
                                startReceiveServerIfNeeded()
                                updateStatus("Connected! Role: ${if (isGroupOwner) "Host" else "Client"}")
                            }
                        }
                    }
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(p2pReceiver, filter, Context.RECEIVER_EXPORTED)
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
                updateStatus("Scanning nearby ZenderX / Wi-Fi Direct devices...")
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
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
        }
        wifiP2pManager?.connect(p2pChannel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                updateStatus("Connecting to ${device.deviceName}...")
            }

            override fun onFailure(reason: Int) {
                updateStatus("Connection failed (code $reason). Try again.")
            }
        })
    }

    private fun startReceiveServerIfNeeded() {
        if (serverRunning) return
        serverRunning = true
        ioExecutor.execute {
            try {
                ServerSocket(transferPort).use { serverSocket ->
                    while (!isFinishing) {
                        serverSocket.accept().use { client ->
                            val input = DataInputStream(BufferedInputStream(client.getInputStream(), streamBufferSize))
                            val fileCount = input.readInt()
                            for (i in 0 until fileCount) {
                                val fileName = input.readUTF().replace("/", "_")
                                val fileSize = input.readLong()
                                val savedFile = saveIncomingFileStream(fileName, fileSize, input)
                                receivedCount += 1
                                totalTransferredBytes += savedFile.length()
                                runOnUiThread {
                                    updateStatus("Received (${i + 1}/$fileCount): ${savedFile.name}")
                                    updateStorageInfo()
                                    if (currentTab == "RECEIVED") {
                                        loadItemsForTab("RECEIVED")
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (ex: Exception) {
                serverRunning = false
                if (!isFinishing) {
                    runOnUiThread {
                        updateStatus("Receiver socket note: ${ex.message}")
                    }
                }
            }
        }
    }

    private fun saveIncomingFileStream(fileName: String, fileSize: Long, input: DataInputStream): File {
        val outDir = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
            "ZenderX"
        )
        if (!outDir.exists()) outDir.mkdirs()
        val outFile = File(outDir, fileName)

        var remaining = fileSize.coerceAtLeast(0L)
        val buffer = ByteArray(streamBufferSize)
        FileOutputStream(outFile).use { fos ->
            BufferedOutputStream(fos, streamBufferSize).use { bos ->
                while (remaining > 0) {
                    val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                    val read = input.read(buffer, 0, toRead)
                    if (read == -1) break
                    bos.write(buffer, 0, read)
                    remaining -= read.toLong()
                }
                bos.flush()
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, guessMimeType(fileName))
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/ZenderX")
                }
                contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                    contentResolver.openOutputStream(uri)?.use { out ->
                        BufferedOutputStream(out, streamBufferSize).use { bos ->
                            FileInputStream(outFile).use { inp ->
                                BufferedInputStream(inp, streamBufferSize).use { bis ->
                                    bis.copyTo(bos, bufferSize = streamBufferSize)
                                }
                            }
                            bos.flush()
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return outFile
    }

    private fun sendSelectedFilesToPeer(hostIp: String) {
        val toSend = selectedItems.values.toList()
        if (toSend.isEmpty()) return

        ioExecutor.execute {
            runOnUiThread {
                progressBar.visibility = View.VISIBLE
                progressBar.progress = 0
                updateStatus("Sending ${toSend.size} item(s) to $hostIp...")
            }

            try {
                Socket().use { socket ->
                    socket.sendBufferSize = streamBufferSize
                    socket.connect(InetSocketAddress(hostIp, transferPort), 8000)
                    val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), streamBufferSize))
                    out.writeInt(toSend.size)

                    val buffer = ByteArray(streamBufferSize)

                    toSend.forEachIndexed { idx, item ->
                        val cleanName = sanitizeTransferFileName(item)
                        val streamInfo = openItemStreamAndSize(item)
                        val totalBytes = streamInfo.second

                        out.writeUTF(cleanName)
                        out.writeLong(totalBytes)

                        var sentForItem = 0L
                        val startTime = System.nanoTime()
                        var lastUiUpdate = startTime

                        streamInfo.first.use { rawStream ->
                            BufferedInputStream(rawStream, streamBufferSize).use { bis ->
                                while (true) {
                                    val read = bis.read(buffer)
                                    if (read == -1) break
                                    out.write(buffer, 0, read)
                                    sentForItem += read.toLong()

                                    val now = System.nanoTime()
                                    if (now - lastUiUpdate >= 250_000_000L) {
                                        lastUiUpdate = now
                                        val elapsedSec = ((now - startTime) / 1_000_000_000.0).coerceAtLeast(0.05)
                                        val speedMb = (sentForItem / (1024.0 * 1024.0)) / elapsedSec
                                        val overallPct = if (totalBytes > 0L) {
                                            (((idx + (sentForItem.toFloat() / totalBytes.toFloat())) * 100f) / toSend.size).toInt()
                                        } else {
                                            (((idx + 1) * 100f) / toSend.size).toInt()
                                        }.coerceIn(0, 100)

                                        runOnUiThread {
                                            progressBar.progress = overallPct
                                            updateStatus(
                                                "Sending ${idx + 1}/${toSend.size}: $cleanName (${String.format(Locale.US, "%.1f", speedMb)} MB/s)"
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        out.flush()
                        sentCount += 1
                        totalTransferredBytes += sentForItem

                        val pct = (((idx + 1) * 100f) / toSend.size).toInt()
                        runOnUiThread {
                            progressBar.progress = pct
                            updateStatus("Sent ${idx + 1}/${toSend.size}: $cleanName")
                        }
                    }
                }

                runOnUiThread {
                    selectedItems.clear()
                    btnSend.text = "SEND (0)"
                    itemAdapter.notifyDataSetChanged()
                    progressBar.visibility = View.GONE
                    updateStatus("Transfer complete! (${formatSize(totalTransferredBytes)} total)")
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    progressBar.visibility = View.GONE
                    updateStatus("Send failed: ${ex.message}")
                }
            }
        }
    }

    private fun sanitizeTransferFileName(item: ShareItem): String {
        val base = item.title.substringBefore(" (").replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return if (item.isApp && !base.endsWith(".apk", ignoreCase = true)) "$base.apk" else base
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
        val size = if (item.sizeBytes > 0L) item.sizeBytes else {
            try {
                contentResolver.openAssetFileDescriptor(uri, "r")?.length ?: 0L
            } catch (_: Exception) {
                0L
            }
        }
        return Pair(stream, size)
    }

    private fun hasWifiDirectPermissions(): Boolean {
        val perms = requiredPermissions()
        return perms.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun requiredPermissions(): Array<String> {
        val list = mutableListOf(
            Manifest.permission.ACCESS_WIFI_STATE,
            Manifest.permission.CHANGE_WIFI_STATE,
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
        return list.toTypedArray()
    }

    private fun requestNeededPermissions() {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            if (ActivityCompat.shouldShowRequestPermissionRationale(this, missing.first())) {
                permissionLauncher.launch(missing.toTypedArray())
            } else {
                permissionLauncher.launch(missing.toTypedArray())
            }
        }
    }

    private fun updateStatus(msg: String) {
        tvStatus.text = "Status: $msg"
    }

    override fun onDestroy() {
        stopAudioPlayer()
        p2pReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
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
            ).apply {
                setBackgroundColor(Color.parseColor("#121619"))
            }

            val item = items[position]
            val titleView = row.findViewById<TextView>(android.R.id.text1)
            val subView = row.findViewById<TextView>(android.R.id.text2)

            val key = item.filePath ?: item.uri?.toString() ?: item.title
            val isSelected = selectedItems.containsKey(key)
            val prefix = if (currentTab == "RECEIVED") "▶ " else if (isSelected) "☑ " else "☐ "

            titleView.text = "$prefix${item.title}"
            titleView.setTextColor(Color.parseColor(if (isSelected) "#34D399" else "#F8FAFC"))
            titleView.textSize = 14f

            subView.text = if (currentTab == "RECEIVED") {
                "${formatSize(item.sizeBytes)} • Tap for Play / View / Install / Share"
            } else {
                "${formatSize(item.sizeBytes)} • ${item.mimeType}"
            }
            subView.setTextColor(Color.parseColor("#94A3B8"))
            subView.textSize = 12f

            return row
        }
    }
}
