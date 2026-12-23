package com.zenderx.fileshare

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import fi.iki.elonen.NanoHTTPD
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Collections
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

// MainActivity ለ WebShareActivity የተመረጡትን ፋይሎች የሚያስተላልፍበት ቦታ
object WebShareHolder {
    @Volatile
    var items: List<ShareItem> = emptyList()
}

// ስልኩ ላይ የሚነሳ ትንሽ ድር አገልጋይ፦ PC / iPhone / ማንኛውም browser ፋይል ያወርዳል ወይም ይልካል
class WebShareServer(
    private val ctx: Context,
    port: Int,
    private val items: List<ShareItem>,
    val pin: String,
    private val amharic: Boolean,
    private val onEvent: (String) -> Unit,
    private val onText: (String) -> Unit
) : NanoHTTPD(port) {

    // ስልኩ ለሌላኛው መሣሪያ የሚያጋራው ጽሑፍ
    @Volatile
    var sharedText: String = ""

    private val tokens: MutableSet<String> = Collections.synchronizedSet(HashSet<String>())
    private val lock = Any()
    private var failures = 0
    private var lockedUntil = 0L
    private val random = SecureRandom()

    override fun serve(session: IHTTPSession): Response {
        return try {
            route(session)
        } catch (e: Exception) {
            text(Response.Status.INTERNAL_ERROR, "Error: " + (e.message ?: "unknown"))
        }
    }

    private fun route(session: IHTTPSession): Response {
        val uri = session.uri

        // የመግቢያ ገጽ (ራሱ ምንም ፋይል አይይዝም)
        if (uri == "/" || uri == "/index.html") {
            return noStore(
                newFixedLengthResponse(
                    Response.Status.OK,
                    "text/html; charset=utf-8",
                    PAGE.replace("__AM__", if (amharic) "true" else "false")
                )
            )
        }
        if (uri == "/api/login" && session.method == Method.POST) {
            return login(session)
        }

        // ከዚህ በታች ያሉት ሁሉ PIN ያስገባ ሰው ብቻ ነው የሚደርሳቸው
        if (!isAuthed(session)) {
            return json(Response.Status.UNAUTHORIZED, "{\"error\":\"auth\"}")
        }

        if (uri == "/api/list") {
            val arr = JSONArray()
            items.forEachIndexed { i, item ->
                val size = sizeOf(item)
                if (size > 0L) {
                    val o = JSONObject()
                    o.put("i", i)
                    o.put("name", fileNameOf(item))
                    o.put("size", size)
                    arr.put(o)
                }
            }
            return json(Response.Status.OK, arr.toString())
        }
        if (uri == "/api/text") {
            if (session.method == Method.POST) {
                val files = HashMap<String, String>()
                try {
                    session.parseBody(files)
                    val t = (session.parms["text"] ?: "").take(100_000)
                    onText(t)
                    return json(Response.Status.OK, "{\"ok\":true}")
                } catch (e: Exception) {
                    return json(Response.Status.BAD_REQUEST, "{\"error\":\"bad\"}")
                } finally {
                    cleanupTempFiles(files)
                }
            }
            val o = JSONObject()
            o.put("text", sharedText)
            return json(Response.Status.OK, o.toString())
        }
        if (uri == "/dl/zip") {
            return downloadAllZip()
        }
        if (uri.startsWith("/dl/")) {
            val idx = uri.substring(4).toIntOrNull() ?: return text(Response.Status.NOT_FOUND, "Not found")
            return download(session, idx)
        }
        if (uri == "/api/upload" && session.method == Method.POST) {
            return upload(session)
        }
        return text(Response.Status.NOT_FOUND, "Not found")
    }

    // ===== PIN መግቢያ =====

    private fun login(session: IHTTPSession): Response {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (now < lockedUntil) {
                return text(Response.Status.FORBIDDEN, "Too many attempts")
            }
        }
        val files = HashMap<String, String>()
        try {
            session.parseBody(files)
            val given = session.parms["pin"] ?: ""
            val ok = MessageDigest.isEqual(given.toByteArray(), pin.toByteArray())
            if (!ok) {
                synchronized(lock) {
                    failures++
                    if (failures >= 5) {
                        failures = 0
                        lockedUntil = System.currentTimeMillis() + 60_000L
                    }
                }
                return json(Response.Status.UNAUTHORIZED, "{\"error\":\"pin\"}")
            }
            synchronized(lock) { failures = 0 }

            val bytes = ByteArray(16)
            random.nextBytes(bytes)
            val token = bytes.joinToString("") { "%02x".format(it) }
            tokens.add(token)
            onEvent("A device connected")

            val resp = json(Response.Status.OK, "{\"ok\":true}")
            resp.addHeader("Set-Cookie", "zx=$token; Path=/; HttpOnly; SameSite=Strict")
            return resp
        } catch (e: Exception) {
            return text(Response.Status.BAD_REQUEST, "Bad request")
        } finally {
            cleanupTempFiles(files)
        }
    }

    private fun isAuthed(session: IHTTPSession): Boolean {
        val cookie = session.headers["cookie"] ?: return false
        for (part in cookie.split(";")) {
            val kv = part.trim()
            if (kv.startsWith("zx=")) {
                return tokens.contains(kv.substring(3))
            }
        }
        return false
    }

    // ===== ማውረድ (Range ድጋፍ ስላለው ማውረድ ሲቋረጥ ይቀጥላል) =====

    private fun download(session: IHTTPSession, idx: Int): Response {
        val item = items.getOrNull(idx) ?: return text(Response.Status.NOT_FOUND, "Not found")
        val total = sizeOf(item)
        if (total <= 0L) return text(Response.Status.NOT_FOUND, "Not found")
        val name = fileNameOf(item)

        var start = 0L
        var end = total - 1
        var partial = false
        val range = session.headers["range"]
        if (range != null && range.startsWith("bytes=")) {
            val spec = range.substring(6).split(",")[0].trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val a = spec.substring(0, dash)
                val b = spec.substring(dash + 1)
                if (a.isEmpty()) {
                    val n = b.toLongOrNull() ?: return rangeError(total)
                    start = (total - n).coerceAtLeast(0L)
                } else {
                    start = a.toLongOrNull() ?: return rangeError(total)
                    if (b.isNotEmpty()) {
                        end = (b.toLongOrNull() ?: return rangeError(total)).coerceAtMost(total - 1)
                    }
                }
                if (start > end || start >= total) return rangeError(total)
                partial = true
            }
        }

        val len = end - start + 1
        val stream = openStream(item)
        try {
            skipFully(stream, start)
        } catch (e: Exception) {
            try {
                stream.close()
            } catch (_: Exception) {
            }
            return text(Response.Status.INTERNAL_ERROR, "Cannot read file")
        }
        if (start == 0L) onEvent("Sending: $name")

        // ሁሉንም በ octet-stream እንልካለን (NanoHTTPD text/* ፋይልን gzip እንዳያደርግ)
        val resp = newFixedLengthResponse(
            if (partial) Response.Status.PARTIAL_CONTENT else Response.Status.OK,
            "application/octet-stream",
            LimitedInputStream(stream, len),
            len
        )
        resp.addHeader("Accept-Ranges", "bytes")
        if (partial) {
            resp.addHeader("Content-Range", "bytes $start-$end/$total")
        }
        resp.addHeader("Content-Disposition", contentDisposition(name))
        return noStore(resp)
    }

    // ሁሉንም የተመረጡ ፋይሎች በአንድ ZIP ማውረድ (በተለይ ለ PC / iPhone ቀላል ነው)
    private fun downloadAllZip(): Response {
        val validItems = items.filter { sizeOf(it) > 0L }
        if (validItems.isEmpty()) return text(Response.Status.NOT_FOUND, "No files")
        val zipFile = File(ctx.cacheDir, "webshare_bundle.zip")
        try {
            val usedNames = HashSet<String>()
            ZipOutputStream(FileOutputStream(zipFile)).use { zos ->
                zos.setLevel(Deflater.BEST_SPEED)
                for (item in validItems) {
                    val base = fileNameOf(item)
                    val dot = base.lastIndexOf('.')
                    val stem = if (dot > 0) base.substring(0, dot) else base
                    val ext = if (dot > 0) base.substring(dot) else ""
                    var entryName = base
                    var n = 1
                    while (!usedNames.add(entryName)) {
                        entryName = "${stem}_($n)$ext"
                        n++
                    }
                    zos.putNextEntry(ZipEntry(entryName))
                    openStream(item).use { input -> input.copyTo(zos, 256 * 1024) }
                    zos.closeEntry()
                }
            }
            onEvent("Sending ZIP (${validItems.size} files)")
            val fis = FileInputStream(zipFile)
            val resp = newFixedLengthResponse(
                Response.Status.OK,
                "application/zip",
                fis,
                zipFile.length()
            )
            resp.addHeader("Content-Disposition", contentDisposition("ZenderX_Files.zip"))
            return noStore(resp)
        } catch (e: Exception) {
            return text(Response.Status.INTERNAL_ERROR, "ZIP failed")
        }
    }

    private fun rangeError(total: Long): Response {
        val r = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, "text/plain", "Bad range")
        r.addHeader("Content-Range", "bytes */$total")
        return r
    }

    private fun contentDisposition(name: String): String {
        val ascii = name.map { if (it.code in 32..126 && it != '"' && it != '\\') it else '_' }.joinToString("")
        val encoded = java.net.URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        return "attachment; filename=\"$ascii\"; filename*=UTF-8''$encoded"
    }

    // ===== ወደ ስልኩ መላክ (Upload) =====

    private fun upload(session: IHTTPSession): Response {
        val files = HashMap<String, String>()
        try {
            session.parseBody(files)
            val tmpPath = files["file"] ?: return json(Response.Status.BAD_REQUEST, "{\"error\":\"nofile\"}")
            val rawName = session.parms["file"] ?: ("upload_" + System.currentTimeMillis())
            val name = sanitizeName(rawName)
            saveToDownloads(File(tmpPath), name)
            onEvent("Received: $name")
            return json(Response.Status.OK, "{\"ok\":true}")
        } catch (e: IOException) {
            return json(Response.Status.BAD_REQUEST, "{\"error\":\"upload\"}")
        } catch (e: Exception) {
            return json(Response.Status.INTERNAL_ERROR, "{\"error\":\"save\"}")
        } finally {
            cleanupTempFiles(files)
        }
    }

    private fun cleanupTempFiles(files: Map<String, String>) {
        for (path in files.values) {
            try {
                val f = File(path)
                if (f.exists()) f.delete()
            } catch (_: Exception) {
            }
        }
    }

    private fun saveToDownloads(src: File, name: String) {
        val mime = guessMime(name)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/ZenderX")
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Cannot create file")
            try {
                val out = resolver.openOutputStream(uri) ?: throw IOException("Cannot open output")
                out.use { o -> FileInputStream(src).use { it.copyTo(o, 256 * 1024) } }
                val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                resolver.update(uri, done, null, null)
            } catch (e: Exception) {
                try {
                    resolver.delete(uri, null, null)
                } catch (_: Exception) {
                }
                throw e
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "ZenderX")
            if (!dir.exists()) dir.mkdirs()
            var target = File(dir, name)
            if (target.exists()) {
                val dot = name.lastIndexOf('.')
                val base = if (dot > 0) name.substring(0, dot) else name
                val ext = if (dot > 0) name.substring(dot) else ""
                var n = 1
                while (target.exists()) {
                    target = File(dir, "${base}_($n)$ext")
                    n++
                }
            }
            FileInputStream(src).use { input ->
                FileOutputStream(target).use { out -> input.copyTo(out, 256 * 1024) }
            }
        }
    }

    // ===== ረዳት ተግባራት =====

    private fun sizeOf(item: ShareItem): Long {
        item.filePath?.let { p ->
            val f = File(p)
            if (f.exists()) return f.length()
        }
        if (item.sizeBytes > 0L) return item.sizeBytes
        val uri = item.uri ?: return 0L
        return try {
            ctx.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
        } catch (_: Exception) {
            0L
        }
    }

    private fun openStream(item: ShareItem): InputStream {
        val path = item.filePath
        if (!path.isNullOrBlank()) {
            val f = File(path)
            if (f.exists() && f.canRead()) return FileInputStream(f)
        }
        val uri = item.uri ?: throw IOException("No source")
        return ctx.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open stream")
    }

    private fun skipFully(s: InputStream, n: Long) {
        var left = n
        while (left > 0) {
            val k = s.skip(left)
            if (k > 0) {
                left -= k
            } else {
                if (s.read() == -1) throw IOException("Cannot skip")
                left--
            }
        }
    }

    private fun fileNameOf(item: ShareItem): String {
        val raw = if (item.isApp) item.title.substringBefore(" (") else item.title
        val s = sanitizeName(raw)
        return if (item.isApp && !s.endsWith(".apk", ignoreCase = true)) "$s.apk" else s
    }

    private fun sanitizeName(raw: String): String {
        val cleaned = raw
            .replace('/', '_')
            .replace('\\', '_')
            .filter { it.code >= 32 }
            .trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            "file_" + System.currentTimeMillis()
        } else {
            cleaned
        }
    }

    private fun guessMime(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isNotEmpty()) {
            val m = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
            if (m != null) return m
        }
        return "application/octet-stream"
    }

    private fun json(status: Response.Status, body: String): Response =
        noStore(newFixedLengthResponse(status, "application/json; charset=utf-8", body))

    private fun text(status: Response.Status, body: String): Response =
        noStore(newFixedLengthResponse(status, "text/plain; charset=utf-8", body))

    private fun noStore(r: Response): Response {
        r.addHeader("Cache-Control", "no-store")
        return r
    }

    // የተወሰነ ባይት ብቻ የሚያነብ ዥረት (Range ጥያቄ ለመመለስ)
    private class LimitedInputStream(src: InputStream, private var remaining: Long) : FilterInputStream(src) {
        override fun read(): Int {
            if (remaining <= 0L) return -1
            val r = super.read()
            if (r >= 0) remaining--
            return r
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0L) return -1
            val n = super.read(b, off, minOf(len.toLong(), remaining).toInt())
            if (n > 0) remaining -= n.toLong()
            return n
        }
    }

    companion object {
        private val PAGE = """<!DOCTYPE html>
<html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>ZenderX Web Share</title>
<style>
body{margin:0;background:#0F172A;color:#F8FAFC;font-family:system-ui,Arial,sans-serif}
.wrap{max-width:640px;margin:0 auto;padding:20px}
h1{color:#34D399;font-size:22px}
h2{font-size:16px;color:#A7F3D0;margin-top:28px}
input[type=password]{font-size:28px;letter-spacing:8px;text-align:center;width:160px;padding:10px;border-radius:10px;border:1px solid #334155;background:#1E293B;color:#fff}
textarea{width:100%;box-sizing:border-box;min-height:90px;border-radius:10px;border:1px solid #334155;background:#1E293B;color:#fff;padding:10px;font-size:15px}
button{background:#10B981;color:#fff;border:0;border-radius:10px;padding:12px 20px;font-size:16px;margin:8px 8px 0 0}
.row{display:flex;justify-content:space-between;gap:12px;background:#1E293B;border-radius:10px;padding:12px;margin:8px 0;color:#F8FAFC;text-decoration:none;word-break:break-all}
.row small{color:#94A3B8;white-space:nowrap}
.err{color:#F87171}
.box{background:#16211D;border-radius:12px;padding:14px}
</style></head><body><div class="wrap">
<h1>ZenderX Web Share</h1>
<div id="login" class="box">
<p data-k="pin_prompt"></p>
<input id="pin" type="password" inputmode="numeric" maxlength="4" autocomplete="off">
<button id="go" data-k="connect"></button>
<p id="lerr" class="err"></p>
</div>
<div id="main" style="display:none">
<h2 data-k="dl_h"></h2>
<div id="dl_zip_wrap" style="display:none;margin-bottom:10px"><a id="dl_zip" class="row" href="/dl/zip" style="background:#064E3B;border:1px solid #10B981"><span>📦 Download all as ZIP</span><small>ZIP</small></a></div>
<div id="files"></div>
<h2 data-k="up_h"></h2>
<div class="box"><input id="fi" type="file" multiple><button id="up" data-k="upload"></button></div>
<div id="ups"></div>
<h2 data-k="txt_h"></h2>
<div class="box">
<textarea id="tout"></textarea>
<button id="tsend" data-k="send_text"></button>
<p data-k="phone_text"></p>
<textarea id="tin" readonly></textarea>
<button id="tref" data-k="refresh"></button>
<span id="tmsg"></span>
</div>
</div>
</div>
<script>
var AM=__AM__;
var TX={
pin_prompt:['Enter the 4-digit PIN shown on the phone.','በስልኩ ላይ የሚታየውን ባለ 4 አኃዝ PIN ያስገቡ።'],
connect:['Connect','ግባ'],
dl_h:['Download from phone','ከስልኩ አውርድ'],
up_h:['Send to phone','ወደ ስልኩ ላክ'],
upload:['Upload','ላክ'],
txt_h:['Text','ጽሑፍ'],
send_text:['Send text to phone','ጽሑፍ ወደ ስልኩ ላክ'],
phone_text:['Text shared by the phone','ስልኩ ያጋራው ጽሑፍ'],
refresh:['Refresh','አድስ'],
wrong:['Wrong PIN','PIN ትክክል አይደለም'],
many:['Too many attempts. Wait 1 minute.','ብዙ ሙከራ። 1 ደቂቃ ጠብቅ።'],
unreach:['Cannot reach the phone','ስልኩን ማግኘት አልተቻለም'],
nofiles:['No files selected on the phone. Select files in ZenderX first.','በስልኩ ላይ ፋይል አልተመረጠም። መጀመሪያ በ ZenderX ፋይል ምረጥ።'],
done:['Done','ተጠናቋል'],
failed:['Failed','አልተሳካም'],
sent:['Sent','ተልኳል']
};
function T(k){return TX[k][AM?1:0];}
function g(id){return document.getElementById(id);}
var ks=document.querySelectorAll('[data-k]');
for(var i=0;i<ks.length;i++){ks[i].textContent=T(ks[i].getAttribute('data-k'));}
function fmt(n){
  if(n>=1073741824)return (n/1073741824).toFixed(2)+' GB';
  if(n>=1048576)return (n/1048576).toFixed(1)+' MB';
  if(n>=1024)return Math.round(n/1024)+' KB';
  return n+' B';
}
function showMain(){g('login').style.display='none';g('main').style.display='block';}
function loadText(){
  var x=new XMLHttpRequest();x.open('GET','/api/text');
  x.onload=function(){if(x.status===200){g('tin').value=JSON.parse(x.responseText).text;}};
  x.send();
}
function loadList(onAuthFail){
  var x=new XMLHttpRequest();
  x.open('GET','/api/list');
  x.onload=function(){
    if(x.status!==200){if(onAuthFail)onAuthFail();return;}
    showMain();
    var list=JSON.parse(x.responseText);
    var box=g('files');box.textContent='';
    if(!list.length){g('dl_zip_wrap').style.display='none';box.textContent=T('nofiles');}
    else{g('dl_zip_wrap').style.display='block';}
    list.forEach(function(f){
      var a=document.createElement('a');a.className='row';a.href='/dl/'+f.i;
      var s=document.createElement('span');s.textContent=f.name;
      var z=document.createElement('small');z.textContent=fmt(f.size);
      a.appendChild(s);a.appendChild(z);box.appendChild(a);
    });
    loadText();
  };
  x.onerror=function(){g('lerr').textContent=T('unreach');};
  x.send();
}
function login(){
  var x=new XMLHttpRequest();
  x.open('POST','/api/login');
  x.setRequestHeader('Content-Type','application/x-www-form-urlencoded');
  x.onload=function(){
    if(x.status===200){g('lerr').textContent='';loadList(null);}
    else if(x.status===403){g('lerr').textContent=T('many');}
    else{g('lerr').textContent=T('wrong');}
  };
  x.onerror=function(){g('lerr').textContent=T('unreach');};
  x.send('pin='+encodeURIComponent(g('pin').value));
}
function sendText(){
  var x=new XMLHttpRequest();
  x.open('POST','/api/text');
  x.setRequestHeader('Content-Type','application/x-www-form-urlencoded');
  x.onload=function(){g('tmsg').textContent=(x.status===200)?T('sent'):T('failed');};
  x.onerror=function(){g('tmsg').textContent=T('failed');};
  x.send('text='+encodeURIComponent(g('tout').value));
}
function nextUpload(fs,i){
  if(i>=fs.length)return;
  var f=fs[i];
  var row=document.createElement('div');row.className='row';
  var t=document.createElement('span');t.textContent=f.name;
  var st=document.createElement('small');st.textContent='0%';
  row.appendChild(t);row.appendChild(st);g('ups').appendChild(row);
  var fd=new FormData();fd.append('file',f,f.name);
  var x=new XMLHttpRequest();
  x.open('POST','/api/upload');
  x.upload.onprogress=function(e){if(e.lengthComputable)st.textContent=Math.round(e.loaded*100/e.total)+'%';};
  x.onload=function(){st.textContent=(x.status===200)?T('done'):T('failed');nextUpload(fs,i+1);};
  x.onerror=function(){st.textContent=T('failed');nextUpload(fs,i+1);};
  x.send(fd);
}
function upload(){
  var fs=Array.prototype.slice.call(g('fi').files);
  if(!fs.length)return;
  g('fi').value='';
  nextUpload(fs,0);
}
g('go').onclick=login;
g('pin').onkeydown=function(e){if(e.key==='Enter')login();};
g('up').onclick=upload;
g('tsend').onclick=sendText;
g('tref').onclick=loadText;
loadList(function(){});
</script></body></html>"""
    }
}
