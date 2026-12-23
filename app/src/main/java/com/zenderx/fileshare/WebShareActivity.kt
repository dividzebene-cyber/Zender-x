package com.zenderx.fileshare

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import fi.iki.elonen.NanoHTTPD
import java.io.IOException
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale

// PC / iPhone ያለ አፕ እንዲገናኙ ስልኩ ድር አገልጋይ የሚያነሳበት ማያ ገጽ
class WebShareActivity : AppCompatActivity() {

    private var server: WebShareServer? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private lateinit var tvStatus: TextView
    private lateinit var tvUrl: TextView
    private lateinit var tvPin: TextView
    private lateinit var ivQr: ImageView
    private lateinit var btnToggle: Button
    private lateinit var etSharedText: EditText
    private lateinit var tvIncoming: TextView

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        Lang.init(this)
        buildUi()
        startServer()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(24), dp(20), dp(24))
            setBackgroundColor(Color.parseColor("#0F172A"))
        }

        val title = TextView(this).apply {
            text = "🌐 " + tr("Web Share")
            textSize = 24f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#34D399"))
        }
        val hint = TextView(this).apply {
            text = tr("Open the address below in any browser (PC, iPhone, Android). Both devices must be on the same Wi-Fi, or connected to this phone's Hotspot. Keep this screen open.")
            textSize = 13f
            setTextColor(Color.parseColor("#CBD5E1"))
            setPadding(0, dp(8), 0, dp(12))
        }

        ivQr = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(220), dp(220))
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }

        tvUrl = TextView(this).apply {
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setTextIsSelectable(true)
            setPadding(0, dp(12), 0, dp(4))
        }

        val pinLabel = TextView(this).apply {
            text = "PIN"
            textSize = 12f
            setTextColor(Color.parseColor("#94A3B8"))
        }
        tvPin = TextView(this).apply {
            textSize = 40f
            letterSpacing = 0.3f
            setTypeface(null, Typeface.BOLD)
            setTextColor(Color.parseColor("#6EE7B7"))
        }

        tvStatus = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#E2E8F0"))
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(12))
        }

        btnToggle = Button(this).apply {
            text = tr("Stop")
            setBackgroundColor(Color.parseColor("#B91C1C"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                if (server != null) {
                    stopServer()
                    tvStatus.text = tr("Stopped")
                    text = tr("Start")
                    setBackgroundColor(Color.parseColor("#10B981"))
                } else {
                    startServer()
                }
            }
        }
        val btnClose = Button(this).apply {
            text = tr("Close")
            setBackgroundColor(Color.parseColor("#334155"))
            setTextColor(Color.WHITE)
            setOnClickListener { finish() }
        }

        root.addView(title)
        root.addView(hint)
        root.addView(ivQr)
        root.addView(tvUrl)
        root.addView(pinLabel)
        root.addView(tvPin)
        root.addView(tvStatus)

        // ጽሑፍ ማጋራት (clipboard)
        etSharedText = EditText(this).apply {
            this.hint = tr("Text to share with the other device")
            setTextColor(Color.WHITE)
            setHintTextColor(Color.parseColor("#64748B"))
            setBackgroundColor(Color.parseColor("#1E293B"))
            minLines = 2
            maxLines = 5
            setPadding(dp(10), dp(8), dp(10), dp(8))
        }
        val btnPaste = Button(this).apply {
            text = tr("Paste from clipboard")
            setBackgroundColor(Color.parseColor("#334155"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                if (clip != null && clip.itemCount > 0) {
                    etSharedText.setText(clip.getItemAt(0).coerceToText(this@WebShareActivity))
                }
            }
        }
        val btnShareText = Button(this).apply {
            text = tr("Share this text")
            setBackgroundColor(Color.parseColor("#10B981"))
            setTextColor(Color.WHITE)
            setOnClickListener {
                server?.sharedText = etSharedText.text.toString()
                tvStatus.text = tr("Text shared")
            }
        }
        tvIncoming = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.parseColor("#A7F3D0"))
            setTextIsSelectable(true)
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(etSharedText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(btnPaste, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(btnShareText, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(tvIncoming)
        root.addView(
            btnToggle,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        )
        root.addView(
            btnClose,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(8) }
        )

        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0F172A"))
            addView(root)
        }
        setContentView(scroll)
    }

    private fun startServer() {
        val ip = findLocalIp()
        if (ip == null) {
            tvUrl.text = ""
            tvPin.text = ""
            ivQr.setImageDrawable(null)
            tvStatus.text = tr("No Wi-Fi found. Connect to Wi-Fi or turn on your Hotspot, then tap Start.")
            btnToggle.text = tr("Start")
            btnToggle.setBackgroundColor(Color.parseColor("#10B981"))
            return
        }

        // ትላልቅ ፋይሎች ሲላኩ ጊዜያዊ ፋይል በ cache ውስጥ እንዲሆን
        System.setProperty("java.io.tmpdir", cacheDir.absolutePath)

        val pin = String.format(Locale.US, "%04d", SecureRandom().nextInt(10000))
        val sharedItems = WebShareHolder.items.toList()
        var started: WebShareServer? = null
        var usedPort = 0
        for (port in 8080..8090) {
            val s = WebShareServer(
                applicationContext, port, sharedItems, pin, Lang.amharic,
                { msg -> runOnUiThread { if (!isFinishing && !isDestroyed) tvStatus.text = msg } },
                { text -> onTextFromWeb(text) }
            )
            try {
                s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                started = s
                usedPort = port
                break
            } catch (_: IOException) {
            }
        }
        if (started == null) {
            tvStatus.text = tr("Could not start the server (ports are busy).")
            return
        }
        server = started
        started.sharedText = etSharedText.text.toString()
        acquireWifiLock()

        val url = "http://$ip:$usedPort"
        tvUrl.text = url
        tvPin.text = pin
        showQr(url)
        val shared = sharedItems.size
        tvStatus.text = if (shared > 0) {
            trf("Ready • %d file(s) available to download", shared)
        } else {
            tr("Ready • No files selected (the other device can still send files to this phone)")
        }
        btnToggle.text = tr("Stop")
        btnToggle.setBackgroundColor(Color.parseColor("#B91C1C"))
    }

    // ከ PC/iPhone የመጣ ጽሑፍ፦ ያሳያል እና ወደ clipboard ይገለብጣል
    private fun onTextFromWeb(text: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            tvIncoming.text = tr("Received text:") + "\n" + text
            try {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("ZenderX", text))
            } catch (_: Exception) {
            }
            tvStatus.text = tr("Text received and copied")
        }
    }

    private fun stopServer() {
        try {
            server?.stop()
        } catch (_: Exception) {
        }
        server = null
        releaseWifiLock()
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        try {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm?.createWifiLock(mode, "ZenderX:webshare")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWifiLock() {
        try {
            wifiLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        }
        wifiLock = null
    }

    private fun showQr(text: String) {
        try {
            val size = 520
            val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size)
            val pixels = IntArray(size * size)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    pixels[y * size + x] = if (matrix[x, y]) Color.BLACK else Color.WHITE
                }
            }
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            bmp.setPixels(pixels, 0, size, 0, 0, size, size)
            ivQr.setImageBitmap(bmp)
        } catch (_: Exception) {
        }
    }

    // የስልኩ Wi-Fi ወይም Hotspot IP (የሞባይል ዳታ ይዘለላል፤ Wi-Fi Direct / Hotspot ይደገፋል)
    private fun findLocalIp(): String? {
        var p2pOrHotspotFallback: String? = null
        var privateFallback: String? = null
        try {
            val ifs = NetworkInterface.getNetworkInterfaces() ?: return null
            for (nif in Collections.list(ifs)) {
                if (!nif.isUp || nif.isLoopback) continue
                val n = nif.name.lowercase(Locale.US)
                if (n.startsWith("rmnet") || n.startsWith("ccmni") ||
                    n.startsWith("dummy") || n.startsWith("tun")
                ) {
                    continue
                }
                for (a in Collections.list(nif.inetAddresses)) {
                    if (a !is Inet4Address || a.isLoopbackAddress) continue
                    val ip = a.hostAddress ?: continue
                    if (n.startsWith("wlan") || n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("eth")) {
                        return ip
                    }
                    if (n.startsWith("p2p") || ip.startsWith("192.168.49.")) {
                        if (p2pOrHotspotFallback == null) p2pOrHotspotFallback = ip
                    } else if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                        if (privateFallback == null) privateFallback = ip
                    }
                }
            }
        } catch (_: Exception) {
        }
        return p2pOrHotspotFallback ?: privateFallback
    }

    override fun onDestroy() {
        stopServer()
        super.onDestroy()
    }
}
