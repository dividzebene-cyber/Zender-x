package com.zenderx.fileshare

import android.content.ContentValues
import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.security.crypto.EncryptedFile
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class VaultEntry(
    val id: String,
    val name: String,
    val size: Long,
    val mime: String,
    val time: Long
)

// የግል ካዝና፦ ፋይሎች በ Android Keystore ቁልፍ (AES-256-GCM) ተመስጥረው በአፑ የግል አቃፊ ውስጥ ይቀመጣሉ።
// የፋይሎች ስም ዝርዝርም ተመስጥሮ ነው የሚቀመጠው። PIN በ PBKDF2 hash ብቻ ነው የሚቀመጠው (ራሱ PIN አይቀመጥም)።
object VaultStore {

    @Volatile
    private var cachedMasterKey: MasterKey? = null

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    private fun masterKey(ctx: Context): MasterKey {
        cachedMasterKey?.let { return it }
        synchronized(this) {
            cachedMasterKey?.let { return it }
            val appCtx = ctx.applicationContext
            val key = MasterKey.Builder(appCtx).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build()
            cachedMasterKey = key
            return key
        }
    }

    private fun prefs(ctx: Context): SharedPreferences {
        cachedPrefs?.let { return it }
        synchronized(this) {
            cachedPrefs?.let { return it }
            val appCtx = ctx.applicationContext
            val p = EncryptedSharedPreferences.create(
                appCtx,
                "zenderx_vault_prefs",
                masterKey(appCtx),
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
            cachedPrefs = p
            return p
        }
    }

    private fun dir(ctx: Context): File {
        val d = File(ctx.filesDir, "vault")
        if (!d.exists()) d.mkdirs()
        return d
    }

    private fun encFile(ctx: Context, id: String): EncryptedFile =
        EncryptedFile.Builder(
            ctx.applicationContext,
            File(dir(ctx), "$id.enc"),
            masterKey(ctx),
            EncryptedFile.FileEncryptionScheme.AES256_GCM_HKDF_4KB
        ).build()

    // ===== PIN =====

    fun hasPin(ctx: Context): Boolean = try {
        prefs(ctx).contains("pin_hash")
    } catch (_: Exception) {
        false
    }

    private fun hash(pin: String, salt: ByteArray, algorithm: String = "PBKDF2WithHmacSHA256"): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, 20000, 256)
        return SecretKeyFactory.getInstance(algorithm).generateSecret(spec).encoded
    }

    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    private fun unhex(s: String): ByteArray =
        ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    fun setPin(ctx: Context, pin: String) {
        val salt = ByteArray(16)
        SecureRandom().nextBytes(salt)
        prefs(ctx).edit()
            .putString("pin_salt", hex(salt))
            .putString("pin_hash", hex(hash(pin, salt, "PBKDF2WithHmacSHA256")))
            .putString("pin_kdf", "SHA256")
            .apply()
    }

    fun verifyPin(ctx: Context, pin: String): Boolean {
        val p = prefs(ctx)
        val saltHex = p.getString("pin_salt", null) ?: return false
        val hashHex = p.getString("pin_hash", null) ?: return false
        val salt = unhex(saltHex)
        val expected = unhex(hashHex)
        val kdf = p.getString("pin_kdf", "SHA1")
        val algo = if (kdf == "SHA256") "PBKDF2WithHmacSHA256" else "PBKDF2WithHmacSHA1"
        val actual = hash(pin, salt, algo)
        val ok = MessageDigest.isEqual(expected, actual)
        if (ok && kdf != "SHA256") {
            setPin(ctx, pin)
        }
        return ok
    }

    // ===== ፋይሎች =====

    fun list(ctx: Context): List<VaultEntry> {
        val raw = prefs(ctx).getString("index", "[]") ?: "[]"
        val arr = JSONArray(raw)
        val out = ArrayList<VaultEntry>()
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            out.add(
                VaultEntry(
                    o.getString("id"),
                    o.getString("name"),
                    o.getLong("size"),
                    o.optString("mime", "application/octet-stream"),
                    o.optLong("time")
                )
            )
        }
        return out.sortedByDescending { it.time }
    }

    private fun saveIndex(ctx: Context, list: List<VaultEntry>) {
        val arr = JSONArray()
        for (e in list) {
            val o = JSONObject()
            o.put("id", e.id)
            o.put("name", e.name)
            o.put("size", e.size)
            o.put("mime", e.mime)
            o.put("time", e.time)
            arr.put(o)
        }
        prefs(ctx).edit().putString("index", arr.toString()).apply()
    }

    private fun sanitizeVaultName(raw: String): String {
        val cleaned = raw.replace('/', '_').replace('\\', '_').replace("\u0000", "").trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "vault_file" else cleaned
    }

    @Synchronized
    fun add(ctx: Context, name: String, mime: String, input: InputStream): VaultEntry {
        val id = UUID.randomUUID().toString()
        val safeName = sanitizeVaultName(name)
        val file = File(dir(ctx), "$id.enc")
        var size = 0L
        try {
            encFile(ctx, id).openFileOutput().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    size += n.toLong()
                }
            }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        val entry = VaultEntry(id, safeName, size, mime, System.currentTimeMillis())
        saveIndex(ctx, list(ctx) + entry)
        return entry
    }

    fun openInput(ctx: Context, e: VaultEntry): InputStream = encFile(ctx, e.id).openFileInput()

    @Synchronized
    fun delete(ctx: Context, e: VaultEntry) {
        File(dir(ctx), "${e.id}.enc").delete()
        saveIndex(ctx, list(ctx).filter { it.id != e.id })
    }

    // ፋይሉን ከካዝና አውጥቶ ወደ Downloads/ZenderX ይመልሳል
    fun exportToDownloads(ctx: Context, e: VaultEntry) {
        val safeName = sanitizeVaultName(e.name)
        val safeMime = e.mime.ifBlank { "application/octet-stream" }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, safeMime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ZenderX")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Cannot create file")
            try {
                val out = resolver.openOutputStream(uri) ?: throw IOException("Cannot open output")
                out.use { o -> openInput(ctx, e).use { it.copyTo(o, 256 * 1024) } }
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (ex: Exception) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                throw ex
            }
        } else {
            val d = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ZenderX")
            if (!d.exists()) d.mkdirs()
            var target = File(d, safeName)
            var n = 1
            while (target.exists()) {
                val dot = safeName.lastIndexOf('.')
                val base = if (dot > 0) safeName.substring(0, dot) else safeName
                val ext = if (dot > 0) safeName.substring(dot) else ""
                target = File(d, "${base}_($n)$ext")
                n++
            }
            openInput(ctx, e).use { input ->
                FileOutputStream(target).use { out -> input.copyTo(out, 256 * 1024) }
            }
        }
    }
}
