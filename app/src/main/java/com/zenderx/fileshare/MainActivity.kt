package com.zenderx.fileshare

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.NetworkInfo
import android.net.Uri
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pDeviceList
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Log
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity(),
    WifiP2pManager.PeerListListener,
    WifiP2pManager.ConnectionInfoListener {

    private data class OutgoingFileItem(
        val uri: Uri,
        val name: String,
        val size: Long,
        val mimeType: String
    )

    private data class PendingDownload(
        val outputStream: OutputStream,
        val mediaUri: Uri? = null,
        val fallbackFile: File? = null
    )

    private lateinit var manager: WifiP2pManager
    private lateinit var channel: WifiP2pManager.Channel
    private lateinit var intentFilter: IntentFilter
    private var receiver: BroadcastReceiver? = null

    // Wi-Fi Direct በዚህ ስልክ ላይ ዝግጁ ነው?
    private var p2pReady = false

    // ያለፈውን ስህተት እያሳየን ነው?
    private var showingCrash = false

    private val peers = mutableListOf<WifiP2pDevice>()
    private val deviceNames = mutableListOf<String>()
    private lateinit var peersAdapter: ArrayAdapter<String>

    private lateinit var tvStatus: TextView
    private lateinit var tvTransferLog: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var lvPeers: ListView

    // false = ላኪ (Sender), true = ተቀባይ (Receiver)
    private var isReceiverRole = false

    @Volatile
    private var hostAddress: String? = null
    private val port = 8988

    // ፒከሩ ለዚህ ግንኙነት በራስ-ሰር አንድ ጊዜ ብቻ እንዲከፈት
    private var hasLaunchedFilePicker = false

    // ላኪ ሆኖ ተገናኝቷል (ከዚያ በኋላ "ላክ" ሲጫን ፒከሩ በቀጥታ ይከፈታል)
    private var connectedAsSender = false

    @Volatile
    private var isSending = false

    @Volatile
    private var isServerRunning = false
    private var serverSocket: ServerSocket? = null

    private val pickMultipleFilesLauncher =
        registerForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris: List<Uri> ->
            if (uris.isEmpty()) {
                tvTransferLog.text = "ምንም ፋይል አልተመረጠም። ለመላክ 'ላክ' ይጫኑ"
                return@registerForActivityResult
            }

            val validFiles = uris.mapNotNull { uri ->
                val name = sanitizeFileName(getFileName(uri))
                val size = getFileSize(uri)
                val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                if (size > 0L) {
                    OutgoingFileItem(uri, name, size, mime)
                } else {
                    null
                }
            }

            val skippedCount = uris.size - validFiles.size
            if (skippedCount > 0) {
                Toast.makeText(
                    this,
                    "$skippedCount ባዶ ወይም መጠኑ ያልታወቀ ፋይል ተዘሏል",
                    Toast.LENGTH_SHORT
                ).show()
            }

            if (validFiles.isEmpty()) {
                tvTransferLog.text = "መላክ የሚቻል (መጠኑ ከ 0 በላይ የሆነ) ፋይል አልተገኘም"
                return@registerForActivityResult
            }

            sendValidFilesQueue(validFiles)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        // ስህተት መያዣ፦ አፑ ሲከሽፍ ስህተቱን ያስቀምጣል፣ በሚቀጥለው ክፍት ላይ ያሳያል
        val crashPrefs = getSharedPreferences("crash", Context.MODE_PRIVATE)
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            try {
                crashPrefs.edit().putString("trace", Log.getStackTraceString(e)).commit()
            } catch (_: Exception) {
            }
            android.os.Process.killProcess(android.os.Process.myPid())
        }

        super.onCreate(savedInstanceState)

        // ያለፈው ሩጫ ከከሸፈ ስህተቱን አሳይ
        val oldTrace = crashPrefs.getString("trace", null)
        if (oldTrace != null) {
            crashPrefs.edit().remove("trace").commit()
            showingCrash = true
            val tv = TextView(this)
            tv.text = "ZenderX ስህተት፦ ሙሉውን ገልብጠህ ላክ\n\n" +
                "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} " +
                "(API ${Build.VERSION.SDK_INT})\n\n$oldTrace"
            tv.setTextIsSelectable(true)
            tv.setPadding(24, 48, 24, 24)
            setContentView(ScrollView(this).apply { addView(tv) })
            return
        }

        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvTransferLog = findViewById(R.id.tvTransferLog)
        progressBar = findViewById(R.id.progressBar)
        lvPeers = findViewById(R.id.lvPeers)

        peersAdapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, deviceNames)
        lvPeers.adapter = peersAdapter

        // Wi-Fi Direct በጥንቃቄ ማስጀመር (አንዳንድ ስልኮች null ይመልሳሉ)
        val svc = getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        val ch = svc?.initialize(this, mainLooper, null)
        if (svc != null && ch != null) {
            manager = svc
            channel = ch
            p2pReady = true
        } else {
            tvStatus.text = "ይህ ስልክ Wi-Fi Direct አይደግፍም ወይም አልተገኘም"
        }

        setupIntentFilter()
        requestAppPermissions()

        findViewById<Button>(R.id.btnReceive).setOnClickListener {
            if (!p2pReady) {
                Toast.makeText(this, "Wi-Fi Direct አይገኝም", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            isReceiverRole = true
            connectedAsSender = false
            hasLaunchedFilePicker = false
            startRadarDiscovery()
            tvStatus.text = "ለመቀበል ዝግጁ ነው... ላኪው ስልክ እንዲመርጥዎ በመጠበቅ ላይ"
        }

        findViewById<Button>(R.id.btnSend).setOnClickListener {
            if (!p2pReady) {
                Toast.makeText(this, "Wi-Fi Direct አይገኝም", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            isReceiverRole = false
            if (connectedAsSender && hostAddress != null) {
                // አስቀድሞ ተገናኝቷል፤ ተጨማሪ ፋይል ለመላክ ፒከሩን በቀጥታ ክፈት
                pickMultipleFilesLauncher.launch("*/*")
            } else {
                hasLaunchedFilePicker = false
                startRadarDiscovery()
                tvStatus.text = "በአቅራቢያ ያሉ ስልኮችን በመፈለግ ላይ..."
            }
        }

        lvPeers.setOnItemClickListener { _, _, position, _ ->
            if (p2pReady && position in peers.indices) {
                hasLaunchedFilePicker = false
                connectToDevice(peers[position])
            }
        }
    }

    private fun setupIntentFilter() {
        intentFilter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
    }

    private fun hasPeerPermissions(): Boolean {
        val locOk = ContextCompat.checkSelfPermission(
            this, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!locOk) return false

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val nearbyOk = ContextCompat.checkSelfPermission(
                this, Manifest.permission.NEARBY_WIFI_DEVICES
            ) == PackageManager.PERMISSION_GRANTED
            if (!nearbyOk) return false
        }
        return true
    }

    @SuppressLint("MissingPermission")
    private fun startRadarDiscovery() {
        if (!hasPeerPermissions()) {
            requestAppPermissions()
            tvStatus.text = "እባክዎ የሚያስፈልጉ ፈቃዶችን ይፍቀዱ"
            return
        }
        manager.discoverPeers(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                Toast.makeText(this@MainActivity, "ራዳር ተጀምሯል", Toast.LENGTH_SHORT).show()
            }

            override fun onFailure(reason: Int) {
                tvStatus.text = "ዋይፋይ እና ሎኬሽን መብራታቸውን ያረጋግጡ (ኮድ: $reason)"
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun connectToDevice(device: WifiP2pDevice) {
        if (!hasPeerPermissions()) {
            requestAppPermissions()
            return
        }
        val config = WifiP2pConfig().apply {
            deviceAddress = device.deviceAddress
            groupOwnerIntent = if (isReceiverRole) 15 else 0
        }
        tvStatus.text = "ከ ${device.deviceName} ጋር በመገናኘት ላይ..."

        manager.connect(channel, config, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                // onConnectionInfoAvailable ውጤቱን ይመልሳል
            }

            override fun onFailure(reason: Int) {
                Toast.makeText(
                    this@MainActivity,
                    "መገናኘት አልተቻለም (ኮድ: $reason)",
                    Toast.LENGTH_SHORT
                ).show()
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun resetP2pGroupAndRetry(message: String) {
        hasLaunchedFilePicker = false
        connectedAsSender = false
        hostAddress = null
        tvStatus.text = message
        manager.removeGroup(channel, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                startRadarDiscovery()
            }

            override fun onFailure(reason: Int) {
                // ቡድን ባይኖርም ራዳሩን እንደገና መሞከር ይቻላል
            }
        })
    }

    // peerList ባዶ (null) ቢመጣ እንዳይከሽፍ nullable ተደርጓል
    override fun onPeersAvailable(peerList: WifiP2pDeviceList?) {
        if (peerList == null) return

        peers.clear()
        deviceNames.clear()
        peers.addAll(peerList.deviceList)

        for (device in peers) {
            deviceNames.add("${device.deviceName} (${device.deviceAddress})")
        }
        peersAdapter.notifyDataSetChanged()

        if (peers.isEmpty()) {
            tvStatus.text = "ምንም ስልክ አልተገኘም... ሁለቱም ስልኮች ZenderX መክፈታቸውን ያረጋግጡ"
        }
    }

    // info ባዶ (null) ቢመጣ እንዳይከሽፍ nullable ተደርጓል
    override fun onConnectionInfoAvailable(info: WifiP2pInfo?) {
        if (info == null || !info.groupFormed || info.groupOwnerAddress == null) return

        // Group owner ሚና ከተጠቃሚው ሚና ጋር መጣጣሙን ማረጋገጥ
        if (info.isGroupOwner != isReceiverRole) {
            resetP2pGroupAndRetry(
                "የGroup Owner ሚና አልተሳካም (ሚና ተገለባብጧል)። ግንኙነቱ ተቋርጦ እንደገና በመሞከር ላይ..."
            )
            return
        }

        hostAddress = info.groupOwnerAddress.hostAddress
        tvStatus.text = "ተገናኝቷል (Role: ${if (isReceiverRole) "Receiver/Owner" else "Sender/Client"})"

        if (isReceiverRole) {
            connectedAsSender = false
            ensureFileReceiverServerRunning()
        } else {
            connectedAsSender = true
            if (!hasLaunchedFilePicker) {
                hasLaunchedFilePicker = true
                Toast.makeText(this, "ተገናኝቷል! የሚላኩ ፋይሎችን ይምረጡ", Toast.LENGTH_LONG).show()
                pickMultipleFilesLauncher.launch("*/*")
            }
        }
    }

    @Synchronized
    private fun ensureFileReceiverServerRunning() {
        if (isServerRunning) return
        isServerRunning = true

        thread(name = "ZenderX-Receiver") {
            try {
                val ss = ServerSocket().apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                serverSocket = ss
                runOnUiThread {
                    tvTransferLog.text = "ፋይል በመጠበቅ ላይ (Port $port)..."
                }

                while (isServerRunning && !ss.isClosed) {
                    val client = ss.accept()
                    try {
                        handleIncomingClient(client)
                    } catch (e: Exception) {
                        // አንድ ማስተላለፍ ቢከሽፍ ሰርቨሩ መስራቱን ይቀጥላል
                        runOnUiThread {
                            tvTransferLog.text = "የመቀበል ስህተት፦ ${e.message}"
                        }
                    }
                }
            } catch (e: Exception) {
                if (isServerRunning) {
                    runOnUiThread {
                        tvTransferLog.text = "የሰርቨር ስህተት፦ ${e.message}"
                    }
                }
            } finally {
                isServerRunning = false
                try {
                    serverSocket?.close()
                } catch (_: Exception) {
                }
                serverSocket = null
            }
        }
    }

    private fun handleIncomingClient(client: Socket) {
        client.use { socket ->
            val dataInput = DataInputStream(BufferedInputStream(socket.getInputStream()))
            val fileCount = dataInput.readInt().coerceAtLeast(0)

            for (i in 0 until fileCount) {
                val fileName = sanitizeFileName(dataInput.readUTF())
                val fileSize = dataInput.readLong()
                val mimeType = dataInput.readUTF().ifBlank { "application/octet-stream" }

                if (fileSize <= 0L) {
                    runOnUiThread {
                        tvTransferLog.text = "መጠኑ 0 ወይም ያልታወቀ ፋይል ተዘሏል፦ $fileName"
                    }
                    continue
                }

                val targetName = "ZenderX_$fileName"
                val pending = createPendingDownload(targetName, mimeType)
                if (pending == null) {
                    runOnUiThread {
                        tvTransferLog.text = "ፋይል ለመክፈት አልተቻለም፦ $targetName"
                    }
                    return
                }

                runOnUiThread {
                    progressBar.visibility = View.VISIBLE
                    progressBar.progress = 0
                    tvTransferLog.text = "በመቀበል ላይ (${i + 1}/$fileCount)፦ $fileName"
                }

                var remaining = fileSize
                var totalRead = 0L
                var lastPercent = -1
                var ioError: Exception? = null

                try {
                    pending.outputStream.use { out ->
                        val buffer = ByteArray(65536)
                        while (remaining > 0L) {
                            val toRead = minOf(buffer.size.toLong(), remaining).toInt()
                            val bytesRead = dataInput.read(buffer, 0, toRead)
                            if (bytesRead == -1) {
                                break
                            }
                            out.write(buffer, 0, bytesRead)
                            remaining -= bytesRead
                            totalRead += bytesRead

                            val percent = ((totalRead * 100L) / fileSize).toInt().coerceIn(0, 100)
                            if (percent != lastPercent) {
                                lastPercent = percent
                                runOnUiThread { progressBar.progress = percent }
                            }
                        }
                        out.flush()
                    }
                } catch (e: IOException) {
                    ioError = e
                }

                if (ioError != null || remaining > 0L) {
                    discardPendingDownload(pending)
                    runOnUiThread {
                        progressBar.progress = 0
                        tvTransferLog.text =
                            "ማስተላለፉ በግማሽ ተቋርጧል ($fileName)፦ ቀሪ $remaining bytes"
                    }
                    return
                }

                // Stream ሙሉ በሙሉ ከተዘጋ በኋላ ብቻ IS_PENDING = 0 ይደረጋል
                finalizePendingDownload(pending)
                runOnUiThread {
                    progressBar.progress = 100
                    tvTransferLog.text = "ተቀብሏል (Downloads)፦ $targetName"
                }
            }
        }
    }

    private fun createPendingDownload(displayName: String, mimeType: String): PendingDownload? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, displayName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = contentResolver
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            val stream = resolver.openOutputStream(itemUri)
            if (stream == null) {
                resolver.delete(itemUri, null, null)
                return null
            }
            PendingDownload(outputStream = stream, mediaUri = itemUri)
        } else {
            val downloadsDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!downloadsDir.exists() && !downloadsDir.mkdirs()) return null
            val outFile = File(downloadsDir, displayName)
            PendingDownload(outputStream = FileOutputStream(outFile), fallbackFile = outFile)
        }
    }

    private fun finalizePendingDownload(pending: PendingDownload) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            pending.mediaUri?.let { uri ->
                val completedValues = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                }
                contentResolver.update(uri, completedValues, null, null)
            }
        }
    }

    private fun discardPendingDownload(pending: PendingDownload) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            pending.mediaUri?.let { uri ->
                contentResolver.delete(uri, null, null)
            }
        } else {
            pending.fallbackFile?.delete()
        }
    }

    // ተቀባዩ ሰርቨር ገና ካልተከፈተ እንዲጠብቅ ብዙ ጊዜ ይሞክራል
    private fun connectWithRetry(ip: String, attempts: Int = 3): Socket {
        var lastError: IOException? = null
        repeat(attempts) {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(ip, port), 5000)
                return s
            } catch (e: IOException) {
                lastError = e
                try {
                    s.close()
                } catch (_: Exception) {
                }
                Thread.sleep(1500)
            }
        }
        throw lastError ?: IOException("መገናኘት አልተቻለም")
    }

    private fun sendValidFilesQueue(files: List<OutgoingFileItem>) {
        val targetIp = hostAddress
        if (targetIp.isNullOrBlank()) {
            Toast.makeText(this, "የተቀባዩ አድራሻ አልተገኘም", Toast.LENGTH_SHORT).show()
            return
        }
        if (isSending) {
            Toast.makeText(this, "ሌላ ማስተላለፍ በሂደት ላይ ነው", Toast.LENGTH_SHORT).show()
            return
        }
        isSending = true

        thread(name = "ZenderX-Sender") {
            try {
                connectWithRetry(targetIp).use { socket ->
                    val dataOutput = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))

                    dataOutput.writeInt(files.size)

                    files.forEachIndexed { index, item ->
                        dataOutput.writeUTF(item.name)
                        dataOutput.writeLong(item.size)
                        dataOutput.writeUTF(item.mimeType)

                        runOnUiThread {
                            progressBar.visibility = View.VISIBLE
                            progressBar.progress = 0
                            tvTransferLog.text = "በመላክ ላይ (${index + 1}/${files.size})፦ ${item.name}"
                        }

                        val input = contentResolver.openInputStream(item.uri)
                            ?: throw IOException("ፋይሉን መክፈት አልተቻለም፦ ${item.name}")

                        var totalSent = 0L
                        var lastPercent = -1

                        input.use { stream ->
                            val buffer = ByteArray(65536)
                            // ከተነገረው መጠን በላይ አያነብም
                            while (totalSent < item.size) {
                                val toRead = minOf(buffer.size.toLong(), item.size - totalSent).toInt()
                                val bytesRead = stream.read(buffer, 0, toRead)
                                if (bytesRead == -1) break
                                dataOutput.write(buffer, 0, bytesRead)
                                totalSent += bytesRead

                                val percent = ((totalSent * 100L) / item.size).toInt().coerceIn(0, 100)
                                if (percent != lastPercent) {
                                    lastPercent = percent
                                    runOnUiThread { progressBar.progress = percent }
                                }
                            }
                        }

                        if (totalSent < item.size) {
                            throw IOException(
                                "የፋይል ንባብ ተቋርጧል (${item.name})፦ $totalSent / ${item.size} bytes"
                            )
                        }
                    }

                    dataOutput.flush()
                    runOnUiThread {
                        progressBar.progress = 100
                        tvTransferLog.text = "ሁሉም ${files.size} ፋይሎች ተልከዋል። ተጨማሪ ለመላክ 'ላክ' ይጫኑ"
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvTransferLog.text = "የመላክ ስህተት፦ ${e.message}"
                }
            } finally {
                isSending = false
            }
        }
    }

    private fun sanitizeFileName(rawName: String): String {
        return rawName.replace(Regex("[\\\\/:*?\"<>|]"), "_")
    }

    private fun getFileName(uri: Uri): String {
        var name = "file_${System.currentTimeMillis()}"
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (cursor.moveToFirst() && nameIndex >= 0) {
                val value = cursor.getString(nameIndex)
                if (!value.isNullOrBlank()) name = value
            }
        }
        return name
    }

    private fun getFileSize(uri: Uri): Long {
        var size = -1L
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            if (cursor.moveToFirst() && sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                size = cursor.getLong(sizeIndex)
            }
        }
        return size
    }

    private fun requestAppPermissions() {
        val permissions = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.ACCESS_WIFI_STATE,
            Manifest.permission.CHANGE_WIFI_STATE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            permissions.add(Manifest.permission.READ_MEDIA_IMAGES)
            permissions.add(Manifest.permission.READ_MEDIA_VIDEO)
            permissions.add(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            permissions.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        ActivityCompat.requestPermissions(this, permissions.toTypedArray(), 101)
    }

    @SuppressLint("MissingPermission")
    override fun onResume() {
        super.onResume()
        // ስህተት እያሳየን ከሆነ ወይም Wi-Fi Direct ከሌለ ምንም አታድርግ
        if (showingCrash || !p2pReady) return

        val br = object : BroadcastReceiver() {
            @SuppressLint("MissingPermission")
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                        val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                        if (state == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                            tvStatus.text = "Wi-Fi ጠፍቷል፤ እባክዎ ያብሩት"
                        }
                    }

                    WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                        if (hasPeerPermissions()) {
                            manager.requestPeers(channel, this@MainActivity)
                        }
                    }

                    WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                        @Suppress("DEPRECATION")
                        val networkInfo =
                            intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                        if (networkInfo?.isConnected == true) {
                            manager.requestConnectionInfo(channel, this@MainActivity)
                        } else {
                            // ግንኙነት ተቋርጧል፤ ሁኔታውን አጽዳ
                            hostAddress = null
                            connectedAsSender = false
                            hasLaunchedFilePicker = false
                        }
                    }
                }
            }
        }

        try {
            ContextCompat.registerReceiver(
                this, br, intentFilter, ContextCompat.RECEIVER_NOT_EXPORTED
            )
            receiver = br
        } catch (e: Exception) {
            receiver = null
            tvStatus.text = "ራዳር ማዳመጫ መመዝገብ አልተቻለም፦ ${e.message}"
        }

        // broadcast ቢያመልጥ አሁን ያለውን ግንኙነት ራሳችን እንጠይቃለን
        if (hasPeerPermissions()) {
            try {
                manager.requestConnectionInfo(channel, this)
            } catch (_: Exception) {
            }
        }
    }

    override fun onPause() {
        super.onPause()
        receiver?.let {
            try {
                unregisterReceiver(it)
            } catch (_: Exception) {
            }
        }
        receiver = null
    }

    override fun onDestroy() {
        super.onDestroy()
        isServerRunning = false
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
    }
}
