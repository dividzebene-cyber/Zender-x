package com.zenderx.fileshare

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputFilter
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.text.DateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

// የግል ካዝና ማያ ገጽ፦ PIN (እና የጣት አሻራ) ከፍቶ የተመሰጠሩ ፋይሎችን ያሳያል
class VaultActivity : AppCompatActivity() {

    private lateinit var root: LinearLayout
    private val io = Executors.newSingleThreadExecutor()
    private var keepOpen = false
    private var failCount = 0
    private var lockedUntil = 0L
    private var entries: List<VaultEntry> = emptyList()

    private val picker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        keepOpen = false
        if (!uris.isNullOrEmpty()) importUris(uris)
    }

    private val deleteOriginalsLauncher = registerForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult()
    ) {
        Toast.makeText(this, tr("Original files removed"), Toast.LENGTH_SHORT).show()
    }

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Lang.init(this)
        // ስክሪንሾት እና በቅርብ የተከፈቱ መተግበሪያዎች ቅድመ እይታ እንዳይታይ
        window.setFlags(WindowManager.LayoutParams.FLAG_SECURE, WindowManager.LayoutParams.FLAG_SECURE)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0F172A"))
            setPadding(dp(20), dp(24), dp(20), dp(24))
        }
        setContentView(root)
        if (VaultStore.hasPin(this) || hasPattern()) showLock() else showSetPin()
    }

    private fun vaultPrefs() = getSharedPreferences("zenderx_vault_pattern", MODE_PRIVATE)
    private fun hasPattern(): Boolean = vaultPrefs().contains("pattern_hash")
    private fun savePattern(pattern: String) {
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(pattern.toByteArray())
            .joinToString("") { "%02x".format(it) }
        vaultPrefs().edit().putString("pattern_hash", hash).apply()
    }
    private fun verifyPattern(pattern: String): Boolean {
        val saved = vaultPrefs().getString("pattern_hash", null) ?: return false
        val hash = java.security.MessageDigest.getInstance("SHA-256")
            .digest(pattern.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return saved == hash
    }

    override fun onStart() {
        super.onStart()
        keepOpen = false
    }

    // ከካዝናው ሲወጡ (Home ወይም ሌላ መተግበሪያ) በራስ-ሰር ይቆለፋል
    override fun onStop() {
        super.onStop()
        if (!keepOpen && !isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        try {
            File(cacheDir, "share/vault_tmp").deleteRecursively()
        } catch (_: Exception) {
        }
        io.shutdown()
        super.onDestroy()
    }

    // ===== UI ረዳቶች =====

    private fun title(text: String) = TextView(this).apply {
        this.text = text
        textSize = 22f
        setTypeface(null, Typeface.BOLD)
        setTextColor(Color.parseColor("#34D399"))
        setPadding(0, 0, 0, dp(12))
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(Color.parseColor("#CBD5E1"))
        setPadding(0, dp(8), 0, dp(4))
    }

    private fun pinField(hintText: String) = EditText(this).apply {
        hint = hintText
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        filters = arrayOf(InputFilter.LengthFilter(8))
        textSize = 24f
        gravity = Gravity.CENTER
        setTextColor(Color.WHITE)
        setHintTextColor(Color.parseColor("#64748B"))
        setBackgroundColor(Color.parseColor("#1E293B"))
        setPadding(dp(12), dp(12), dp(12), dp(12))
    }

    private fun button(text: String, bg: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        setBackgroundColor(Color.parseColor(bg))
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(10) }
    }

    // ===== PIN ማዘጋጀት =====

    private fun showSetPin() {
        root.removeAllViews()
        val f1 = pinField(tr("Create a PIN (4–8 digits)"))
        val f2 = pinField(tr("Confirm PIN"))
        val err = TextView(this).apply { setTextColor(Color.parseColor("#F87171")) }
        root.addView(title("🔒 " + tr("Private Vault")))
        root.addView(label(tr("Encrypted and hidden. Only you can open these files with your PIN.")))
        root.addView(f1)
        root.addView(f2)
        root.addView(err)
        root.addView(button(tr("Save PIN"), "#10B981") {
            val a = f1.text.toString()
            val b = f2.text.toString()
            when {
                !Regex("^\\d{4,8}$").matches(a) -> err.text = tr("PIN must be 4–8 digits")
                a != b -> err.text = tr("PINs do not match")
                else -> {
                    VaultStore.setPin(this, a)
                    showList()
                }
            }
        })
    }

    // ===== መቆለፊያ =====

    private fun showLock() {
        root.removeAllViews()
        val f = pinField(tr("Enter PIN"))
        val err = TextView(this).apply { setTextColor(Color.parseColor("#F87171")) }
        root.addView(title("🔒 " + tr("Private Vault")))
        root.addView(f)
        root.addView(err)
        root.addView(button(tr("Unlock"), "#10B981") {
            val now = System.currentTimeMillis()
            if (now < lockedUntil) {
                err.text = tr("Too many attempts. Try again in 30 seconds.")
                return@button
            }
            if (VaultStore.verifyPin(this, f.text.toString())) {
                failCount = 0
                showList()
            } else {
                failCount++
                if (failCount >= 5) {
                    failCount = 0
                    lockedUntil = now + 30_000L
                    err.text = tr("Too many attempts. Try again in 30 seconds.")
                } else {
                    err.text = tr("Wrong PIN")
                }
                f.setText("")
            }
        })
        if (canBiometric()) {
            root.addView(button(tr("Use fingerprint"), "#334155") { promptBiometric() })
        }
        if (hasPattern()) {
            root.addView(button(tr("Use pattern"), "#1E293B") { showPatternLock(err) })
        }
        root.addView(button(tr("Set / Change Pattern"), "#0F766E") { showSetPattern() })
    }

    private fun showSetPattern() {
        root.removeAllViews()
        val status = label(tr("Draw a pattern connecting at least 4 dots"))
        val pad = PatternPadView(this) { pattern ->
            if (pattern.length < 4) {
                status.text = tr("Connect at least 4 dots")
            } else {
                savePattern(pattern)
                Toast.makeText(this, tr("Pattern saved"), Toast.LENGTH_SHORT).show()
                showList()
            }
        }
        root.addView(title("✳ " + tr("Set Pattern")))
        root.addView(status)
        root.addView(pad, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)))
        root.addView(button(tr("Back"), "#334155") { showLock() })
    }

    private fun showPatternLock(errView: TextView) {
        root.removeAllViews()
        val status = label(tr("Draw your pattern to unlock"))
        val pad = PatternPadView(this) { pattern ->
            if (verifyPattern(pattern)) {
                failCount = 0
                showList()
            } else {
                failCount++
                status.text = tr("Wrong pattern")
                errView.text = tr("Wrong pattern")
            }
        }
        root.addView(title("✳ " + tr("Pattern Unlock")))
        root.addView(status)
        root.addView(pad, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)))
        root.addView(button(tr("Use PIN / Fingerprint"), "#334155") { showLock() })
    }

    private class PatternPadView(
        context: android.content.Context,
        private val onComplete: (String) -> Unit
    ) : View(context) {
        private val dots = Array(9) { i ->
            val col = i % 3
            val row = i / 3
            Pair(col, row)
        }
        private val selected = mutableListOf<Int>()
        private var currentX = -1f
        private var currentY = -1f
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#34D399") }
        private val idlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#64748B") }
        private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#10B981")
            strokeWidth = 10f
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        private fun dotCenter(index: Int): Pair<Float, Float> {
            val (col, row) = dots[index]
            val cellW = width / 3f
            val cellH = height / 3f
            return Pair(cellW * (col + 0.5f), cellH * (row + 0.5f))
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            super.onDraw(canvas)
            if (width == 0 || height == 0) return
            if (selected.isNotEmpty()) {
                val path = Path()
                val (sx, sy) = dotCenter(selected.first())
                path.moveTo(sx, sy)
                for (i in 1 until selected.size) {
                    val (px, py) = dotCenter(selected[i])
                    path.lineTo(px, py)
                }
                if (currentX >= 0f && currentY >= 0f) {
                    path.lineTo(currentX, currentY)
                }
                canvas.drawPath(path, linePaint)
            }
            for (i in 0 until 9) {
                val (cx, cy) = dotCenter(i)
                val isSel = selected.contains(i)
                canvas.drawCircle(cx, cy, if (isSel) 26f else 18f, if (isSel) dotPaint else idlePaint)
            }
        }

        @Suppress("ClickableViewAccessibility")
        override fun onTouchEvent(event: MotionEvent): Boolean {
            currentX = event.x
            currentY = event.y
            val radius = (minOf(width, height) / 7f).coerceAtLeast(48f)
            for (i in 0 until 9) {
                val (cx, cy) = dotCenter(i)
                val dx = event.x - cx
                val dy = event.y - cy
                if (dx * dx + dy * dy <= radius * radius && !selected.contains(i)) {
                    selected.add(i)
                }
            }
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    selected.clear()
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> invalidate()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val code = selected.joinToString("-")
                    currentX = -1f
                    currentY = -1f
                    selected.clear()
                    invalidate()
                    if (code.isNotEmpty()) onComplete(code)
                }
            }
            return true
        }
    }

    private fun canBiometric(): Boolean = BiometricManager.from(this)
        .canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_WEAK) == BiometricManager.BIOMETRIC_SUCCESS

    private fun promptBiometric() {
        keepOpen = true
        val prompt = BiometricPrompt(
            this,
            ContextCompat.getMainExecutor(this),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    keepOpen = false
                    showList()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    keepOpen = false
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(tr("Private Vault"))
            .setNegativeButtonText(tr("Use PIN"))
            .setAllowedAuthenticators(BiometricManager.Authenticators.BIOMETRIC_WEAK)
            .build()
        prompt.authenticate(info)
    }

    // ===== ዝርዝር =====

    private fun showList() {
        root.removeAllViews()
        root.addView(title("🔓 " + tr("Private Vault")))

        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        bar.addView(button(tr("Add files"), "#10B981") {
            keepOpen = true
            picker.launch(arrayOf("*/*"))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(button(tr("Lock"), "#334155") { finish() },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(8) })
        root.addView(bar)
        root.addView(button(tr("Change PIN"), "#1E293B") { showChangePin() })

        val empty = label(tr("Vault is empty"))
        val list = ListView(this).apply {
            setBackgroundColor(Color.TRANSPARENT)
            divider = null
        }
        root.addView(empty)
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        entries = try {
            VaultStore.list(this)
        } catch (_: Exception) {
            emptyList()
        }
        empty.visibility = if (entries.isEmpty()) View.VISIBLE else View.GONE

        val df = DateFormat.getDateInstance(DateFormat.MEDIUM)
        val rows = entries.map { "🔐 ${it.name}\n    ${formatSize(it.size)} • ${df.format(Date(it.time))}" }
        list.adapter = object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, rows) {
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val v = super.getView(position, convertView, parent) as TextView
                v.setTextColor(Color.WHITE)
                v.textSize = 14f
                return v
            }
        }
        list.setOnItemClickListener { _, _, pos, _ -> openEntry(entries[pos]) }
        list.setOnItemLongClickListener { _, _, pos, _ ->
            showActions(entries[pos])
            true
        }
    }

    private fun showActions(e: VaultEntry) {
        val labels = arrayOf(tr("Open"), tr("Restore to Downloads"), tr("Delete permanently"))
        AlertDialog.Builder(this)
            .setTitle(e.name)
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> openEntry(e)
                    1 -> restore(e)
                    2 -> confirmDelete(e)
                }
            }
            .show()
    }

    private fun showChangePin() {
        root.removeAllViews()
        val oldPin = pinField(tr("Enter current PIN"))
        val newPin = pinField(tr("Create a PIN (4–8 digits)"))
        val confirmPin = pinField(tr("Confirm PIN"))
        val err = TextView(this).apply { setTextColor(Color.parseColor("#F87171")) }
        root.addView(title("🔑 " + tr("Change PIN")))
        root.addView(oldPin)
        root.addView(newPin)
        root.addView(confirmPin)
        root.addView(err)
        root.addView(button(tr("Save PIN"), "#10B981") {
            val a = newPin.text.toString()
            val b = confirmPin.text.toString()
            when {
                !VaultStore.verifyPin(this, oldPin.text.toString()) -> err.text = tr("Wrong PIN")
                !Regex("^\\d{4,8}$").matches(a) -> err.text = tr("PIN must be 4–8 digits")
                a != b -> err.text = tr("PINs do not match")
                else -> {
                    VaultStore.setPin(this, a)
                    Toast.makeText(this, tr("PIN updated"), Toast.LENGTH_SHORT).show()
                    showList()
                }
            }
        })
        root.addView(button(tr("Cancel"), "#334155") { showList() })
    }

    private fun confirmDelete(e: VaultEntry) {
        AlertDialog.Builder(this)
            .setTitle(tr("Delete permanently?"))
            .setMessage(tr("This cannot be undone."))
            .setPositiveButton(tr("Delete")) { _, _ ->
                io.execute {
                    try {
                        VaultStore.delete(this, e)
                    } catch (_: Exception) {
                    }
                    runOnUiThread { showList() }
                }
            }
            .setNegativeButton(tr("Cancel"), null)
            .show()
    }

    private fun restore(e: VaultEntry) {
        io.execute {
            try {
                VaultStore.exportToDownloads(this, e)
                runOnUiThread {
                    Toast.makeText(this, tr("Restored to Downloads/ZenderX"), Toast.LENGTH_LONG).show()
                }
            } catch (ex: Exception) {
                runOnUiThread {
                    Toast.makeText(this, ex.message ?: tr("Could not open the file"), Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    // ለጊዜው ፈትቶ በሌላ መተግበሪያ ይከፍታል (ካዝናው ሲዘጋ ጊዜያዊ ፋይሉ ይጠፋል)
    private fun openEntry(e: VaultEntry) {
        io.execute {
            try {
                val dir = File(cacheDir, "share/vault_tmp")
                if (!dir.exists()) dir.mkdirs()
                val safe = e.name.replace('/', '_').replace('\\', '_')
                val tmp = File(dir, safe)
                VaultStore.openInput(this, e).use { input ->
                    tmp.outputStream().use { out -> input.copyTo(out, 256 * 1024) }
                }
                val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", tmp)
                runOnUiThread {
                    try {
                        keepOpen = true
                        val intent = Intent(Intent.ACTION_VIEW).apply {
                            setDataAndType(uri, e.mime.ifBlank { "*/*" })
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        startActivity(Intent.createChooser(intent, tr("Open with")))
                    } catch (_: Exception) {
                        keepOpen = false
                        Toast.makeText(this, tr("Could not open the file"), Toast.LENGTH_LONG).show()
                    }
                }
            } catch (_: Exception) {
                runOnUiThread { Toast.makeText(this, tr("Could not open the file"), Toast.LENGTH_LONG).show() }
            }
        }
    }

    // ===== ፋይል መጨመር =====

    private fun importUris(uris: List<Uri>) {
        io.execute {
            var added = 0
            for (uri in uris) {
                try {
                    var name = uri.lastPathSegment ?: "file"
                    contentResolver.query(uri, null, null, null, null)?.use { c ->
                        if (c.moveToFirst()) {
                            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                            if (i >= 0) c.getString(i)?.let { name = it }
                        }
                    }
                    val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                    contentResolver.openInputStream(uri)?.use { VaultStore.add(this, name, mime, it) }
                    added++
                } catch (_: Exception) {
                }
            }
            runOnUiThread {
                showList()
                Toast.makeText(this, trf("Added %d file(s) to the Vault", added), Toast.LENGTH_SHORT).show()
                if (added > 0) askDeleteOriginals(uris)
            }
        }
    }

    private fun askDeleteOriginals(uris: List<Uri>) {
        AlertDialog.Builder(this)
            .setMessage(tr("Delete the original files after adding them?"))
            .setPositiveButton(tr("Yes, delete")) { _, _ ->
                io.execute {
                    val remaining = mutableListOf<Uri>()
                    for (u in uris) {
                        var deleted = false
                        try {
                            deleted = DocumentsContract.deleteDocument(contentResolver, u)
                        } catch (_: Exception) {
                        }
                        if (!deleted) {
                            try {
                                deleted = contentResolver.delete(u, null, null) > 0
                            } catch (_: Exception) {
                            }
                        }
                        if (!deleted) remaining.add(u)
                    }
                    runOnUiThread {
                        if (remaining.isEmpty()) {
                            Toast.makeText(this, tr("Original files removed"), Toast.LENGTH_SHORT).show()
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            try {
                                val pi = MediaStore.createDeleteRequest(contentResolver, remaining)
                                keepOpen = true
                                deleteOriginalsLauncher.launch(
                                    IntentSenderRequest.Builder(pi.intentSender).build()
                                )
                            } catch (_: Exception) {
                                Toast.makeText(
                                    this,
                                    tr("Some original files could not be deleted"),
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }
                }
            }
            .setNegativeButton(tr("No, keep"), null)
            .show()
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
}
