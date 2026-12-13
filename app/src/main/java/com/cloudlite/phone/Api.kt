package com.cloudlite.phone

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.MediaMetadataRetriever
import android.media.MediaScannerConnection
import android.provider.MediaStore
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.webkit.MimeTypeMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.Inet4Address
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

fun localIp(): String? {
    try {
        val list = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
        val sorted = list.sortedBy { if (it.name.startsWith("wlan") || it.name.startsWith("ap")) 0 else 1 }
        for (ni in sorted) {
            for (a in ni.inetAddresses.toList()) {
                if (a is Inet4Address && a.isSiteLocalAddress) return a.hostAddress
            }
        }
    } catch (e: Exception) {
    }
    return null
}

private val IMG = setOf("jpg", "jpeg", "png", "gif", "webp", "bmp", "heic", "heif")
private val VID = setOf("mp4", "mkv", "webm", "3gp", "avi", "mov", "m4v", "ts", "mpg", "mpeg", "flv", "wmv")
private val AUD = setOf("mp3", "m4a", "aac", "wav", "ogg", "flac", "opus", "amr", "wma")

private fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

fun kindOf(name: String): String {
    val e = extOf(name)
    return when {
        e in IMG -> "image"
        e in VID -> "video"
        e in AUD -> "audio"
        else -> "other"
    }
}

fun mimeOf(name: String): String {
    val e = extOf(name)
    return when (e) {
        "" -> "application/octet-stream"
        "mkv" -> "video/x-matroska"
        "mp4", "m4v" -> "video/mp4"
        "3gp" -> "video/3gpp"
        "heic", "heif" -> "image/heic"
        "m4a" -> "audio/mp4"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(e) ?: "application/octet-stream"
    }
}

class Api(private val ctx: Context) {
    private val root: File = Environment.getExternalStorageDirectory()
    private val rootCanon: String = try { root.canonicalPath } catch (e: Exception) { root.path }
    private val sem = Semaphore(3)

    @Volatile
    private var indexCache: ByteArray? = null

    fun handle(q: Request, r: Responder) {
        try {
            route(q, r)
        } catch (e: SecurityException) {
            r.keepAlive = false
            r.json(404, JSONObject().put("error", "path"))
        } catch (e: IOException) {
            r.keepAlive = false
        } catch (e: Exception) {
            r.keepAlive = false
            try { r.json(500, JSONObject().put("error", e.message ?: "error")) } catch (x: Exception) { }
        }
    }

    private fun route(q: Request, r: Responder) {
        if (q.method == "OPTIONS") {
            r.send(204, "text/plain", ByteArray(0)); return
        }
        val p = q.path
        if (p == "/" || p == "/index.html") {
            val b = indexCache ?: ctx.assets.open("index.html").use { it.readBytes() }.also { indexCache = it }
            r.send(200, "text/html; charset=utf-8", b, mapOf("Cache-Control" to "no-cache")); return
        }
        if (p == "/api/info") {
            r.json(200, info()); return
        }
        if (p == "/api/login") {
            login(q, r); return
        }
        val tok = q.query["t"] ?: q.headers["x-token"] ?: ""
        if (!Store.hasPassword(ctx) || !MessageDigest.isEqual(tok.toByteArray(), Store.token(ctx).toByteArray())) {
            r.keepAlive = false
            r.json(401, JSONObject().put("error", "auth")); return
        }
        val rel = (q.query["path"] ?: "").trim()
        when (p) {
            "/api/list" -> {
                val dir = resolve(rel)
                if (!dir.isDirectory) {
                    r.json(404, JSONObject().put("error", "not a folder")); return
                }
                val arr = JSONArray()
                dir.listFiles()?.forEach { f ->
                    if (!f.name.startsWith(".")) arr.put(item(f))
                }
                r.json(200, JSONObject().put("path", rel).put("items", arr))
            }
            "/api/file" -> {
                serveFile(q, r, resolve(rel), q.query["dl"] == "1", false, null)
            }
            "/api/thumb" -> {
                val f = resolve(rel)
                val s = (q.query["s"]?.toIntOrNull() ?: 320).coerceIn(96, 2000)
                val t = thumb(f, s)
                if (t == null) r.json(404, JSONObject().put("error", "no thumb"))
                else serveFile(q, r, t, false, true, "image/jpeg")
            }
            "/api/upload" -> upload(q, r, rel)
            "/api/mkdir" -> {
                val d = File(resolve(rel), safeName(q.query["name"]))
                d.mkdirs()
                r.json(200, JSONObject().put("ok", true))
            }
            "/api/delete" -> {
                val f = resolve(rel)
                if (f.canonicalPath == rootCanon) throw SecurityException("root")
                val isFile = f.isFile
                val ok = if (f.isDirectory) f.deleteRecursively() else f.delete()
                if (isFile) MediaScannerConnection.scanFile(ctx, arrayOf(f.path), null, null)
                r.json(if (ok) 200 else 400, JSONObject().put("ok", ok))
            }
            "/api/rename" -> {
                val f = resolve(rel)
                if (f.canonicalPath == rootCanon) throw SecurityException("root")
                val t = File(f.parentFile, safeName(q.query["name"]))
                val ok = !t.exists() && f.renameTo(t)
                if (ok) MediaScannerConnection.scanFile(ctx, arrayOf(f.path, t.path), null, null)
                r.json(if (ok) 200 else 400, JSONObject().put("ok", ok))
            }
            "/api/search" -> search(q, r)
            "/api/media" -> media(q, r)
            "/api/counts" -> counts(r)
            "/api/stat" -> {
                val f = resolve(rel)
                if (!f.exists()) r.json(404, JSONObject().put("error", "not found"))
                else r.json(200, item(f))
            }
            "/api/pull" -> pull(q, r, rel)
            "/api/peers" -> r.json(200, JSONObject().put("peers", Store.peers(ctx)))
            "/api/peers/add" -> {
                val host = (q.query["host"] ?: "").trim()
                val port = q.query["port"]?.toIntOrNull() ?: Store.PORT
                val j = if (host.isEmpty()) null else probe(host, port)
                if (j == null) {
                    r.json(400, JSONObject().put("error", "unreachable"))
                } else {
                    upsertPeer(host, j)
                    r.json(200, JSONObject().put("peers", Store.peers(ctx)))
                }
            }
            "/api/peers/remove" -> {
                val id = q.query["id"] ?: ""
                val old = Store.peers(ctx)
                val n = JSONArray()
                for (i in 0 until old.length()) {
                    val o = old.getJSONObject(i)
                    if (o.getString("id") != id) n.put(o)
                }
                Store.setPeers(ctx, n)
                r.json(200, JSONObject().put("peers", n))
            }
            "/api/scan" -> {
                val found = scan()
                r.json(200, JSONObject().put("found", found).put("peers", Store.peers(ctx)))
            }
            else -> r.json(404, JSONObject().put("error", "unknown"))
        }
    }

    private fun info(): JSONObject {
        var total = 0L
        var free = 0L
        try {
            val st = StatFs(root.path)
            total = st.totalBytes
            free = st.availableBytes
        } catch (e: Exception) {
        }
        return JSONObject()
            .put("app", "cloudlite")
            .put("id", Store.id(ctx))
            .put("name", Store.name(ctx))
            .put("total", total)
            .put("free", free)
            .put("ip", localIp() ?: "")
            .put("port", Store.PORT)
    }

    private fun readBody(q: Request, max: Int): String {
        val n = minOf(q.bodyLen, max.toLong()).toInt()
        val buf = ByteArray(n)
        var o = 0
        while (o < n) {
            val k = q.body.read(buf, o, n - o)
            if (k < 0) break
            o += k
        }
        return String(buf, 0, o, Charsets.UTF_8)
    }

    private fun login(q: Request, r: Responder) {
        val body = readBody(q, 4096)
        val pw = try { JSONObject(body).optString("password") } catch (e: Exception) { "" }
        if (Store.hasPassword(ctx) && pw == Store.password(ctx)) {
            r.json(200, JSONObject().put("token", Store.token(ctx)))
        } else {
            Thread.sleep(700)
            r.json(401, JSONObject().put("error", "auth"))
        }
    }

    private fun resolve(rel: String): File {
        val f = File(root, rel).canonicalFile
        if (f.path != rootCanon && !f.path.startsWith("$rootCanon/")) throw SecurityException("path")
        return f
    }

    private fun relOf(f: File): String = f.path.removePrefix(root.path).trimStart('/')

    private fun safeName(n: String?): String {
        var s = (n ?: "").replace('\\', '/').substringAfterLast('/').trim()
        if (s == "." || s == "..") s = ""
        return if (s.isEmpty()) "file" else s
    }

    private fun item(f: File): JSONObject = JSONObject()
        .put("name", f.name)
        .put("path", relOf(f))
        .put("dir", f.isDirectory)
        .put("size", if (f.isDirectory) 0L else f.length())
        .put("mtime", f.lastModified())
        .put("type", if (f.isDirectory) "dir" else kindOf(f.name))

    private fun search(q: Request, r: Responder) {
        val term = (q.query["q"] ?: "").lowercase()
        val res = JSONArray()
        if (term.length >= 2) {
            val deadline = System.currentTimeMillis() + 8000
            fun walk(d: File, depth: Int) {
                if (res.length() >= 300 || depth > 12 || System.currentTimeMillis() > deadline) return
                val fs = d.listFiles() ?: return
                for (f in fs) {
                    if (f.name.startsWith(".")) continue
                    if (f.name.lowercase().contains(term)) res.put(item(f))
                    if (f.isDirectory && !(depth == 0 && f.name == "Android")) walk(f, depth + 1)
                }
            }
            walk(root, 0)
        }
        r.json(200, JSONObject().put("items", res))
    }

    private fun serveFile(q: Request, r: Responder, f: File, download: Boolean, cache: Boolean, ctype: String?) {
        if (!f.isFile) {
            r.json(404, JSONObject().put("error", "not found")); return
        }
        val len = f.length()
        var start = 0L
        var end = len - 1
        var code = 200
        val rg = q.headers["range"]
        if (rg != null && rg.startsWith("bytes=")) {
            val spec = rg.substring(6).split(",")[0].trim()
            val dash = spec.indexOf('-')
            if (dash >= 0) {
                val a = spec.substring(0, dash)
                val b = spec.substring(dash + 1)
                if (a.isEmpty()) {
                    val n = b.toLongOrNull() ?: 0L
                    start = maxOf(0L, len - n)
                } else {
                    start = a.toLongOrNull() ?: 0L
                    if (b.isNotEmpty()) end = minOf(end, b.toLongOrNull() ?: end)
                }
                if (start > end || start >= len) {
                    r.send(416, "text/plain", ByteArray(0), mapOf("Content-Range" to "bytes */$len")); return
                }
                code = 206
            }
        }
        val h = LinkedHashMap<String, String>()
        h["Accept-Ranges"] = "bytes"
        if (code == 206) h["Content-Range"] = "bytes $start-$end/$len"
        h["Cache-Control"] = if (cache) "max-age=86400" else "no-cache"
        if (download) {
            val ascii = f.name.replace(Regex("[^A-Za-z0-9._ -]"), "_")
            val utf = URLEncoder.encode(f.name, "UTF-8").replace("+", "%20")
            h["Content-Disposition"] = "attachment; filename=\"$ascii\"; filename*=UTF-8''$utf"
        }
        val count = if (len == 0L) 0L else end - start + 1
        r.stream(code, ctype ?: mimeOf(f.name), count, h) { out: OutputStream ->
            if (count > 0) {
                FileInputStream(f).use { fis ->
                    fis.channel.position(start)
                    val buf = ByteArray(256 * 1024)
                    var left = count
                    while (left > 0) {
                        val n = fis.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n < 0) break
                        out.write(buf, 0, n)
                        left -= n
                    }
                }
            }
        }
    }

    private fun upload(q: Request, r: Responder, rel: String) {
        val dir = resolve(rel)
        dir.mkdirs()
        var dest = File(dir, safeName(q.query["name"]))
        if (dest.exists()) {
            val base = dest.name.substringBeforeLast('.', dest.name)
            val ext = if (dest.name.contains('.')) "." + dest.name.substringAfterLast('.') else ""
            var i = 1
            while (dest.exists()) {
                dest = File(dir, "$base ($i)$ext"); i++
            }
        }
        val tmp = File(dir, dest.name + ".part")
        var got = 0L
        FileOutputStream(tmp).use { os ->
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = q.body.read(buf, 0, buf.size)
                if (n < 0) break
                os.write(buf, 0, n)
                got += n
            }
        }
        if (got != q.bodyLen) {
            tmp.delete()
            r.keepAlive = false
            r.json(400, JSONObject().put("error", "incomplete")); return
        }
        tmp.renameTo(dest)
        MediaScannerConnection.scanFile(ctx, arrayOf(dest.path), null, null)
        r.json(200, JSONObject().put("ok", true).put("name", dest.name))
    }

    // ---------- categories (Photos / Videos / Music / Documents) ----------
    private val DOC_EXT = listOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "odt", "ods", "rtf", "epub")

    private fun mediaQuery(type: String): Triple<Uri, String, Array<String>> {
        var sel = "_data LIKE ? AND _data NOT LIKE ? AND _data NOT LIKE ?"
        val args = mutableListOf(root.path + "/%", "%/.%", root.path + "/Android/%")
        return when (type) {
            "image" -> Triple(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, sel, args.toTypedArray())
            "video" -> Triple(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, sel, args.toTypedArray())
            "audio" -> {
                sel += " AND _data NOT LIKE ? AND _data NOT LIKE ? AND _data NOT LIKE ?"
                args.add(root.path + "/Notifications/%")
                args.add(root.path + "/Ringtones/%")
                args.add(root.path + "/Alarms/%")
                Triple(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, sel, args.toTypedArray())
            }
            else -> {
                sel += " AND (" + DOC_EXT.joinToString(" OR ") { "_data LIKE ?" } + ")"
                DOC_EXT.forEach { args.add("%.$it") }
                Triple(MediaStore.Files.getContentUri("external"), sel, args.toTypedArray())
            }
        }
    }

    private fun media(q: Request, r: Responder) {
        val type = q.query["type"] ?: "image"
        val offset = q.query["offset"]?.toIntOrNull() ?: 0
        val limit = (q.query["limit"]?.toIntOrNull() ?: 120).coerceIn(1, 500)
        val (uri, sel, args) = mediaQuery(type)
        val arr = JSONArray()
        var total = 0
        var scanned = 0
        val c = ctx.contentResolver.query(uri, arrayOf("_data", "_size", "date_modified"), sel, args, "date_modified DESC")
        if (c != null) {
            c.use {
                total = it.count
                if (it.moveToPosition(offset)) {
                    do {
                        scanned++
                        val path = it.getString(0)
                        if (path != null) {
                            val f = File(path)
                            if (f.isFile) {
                                arr.put(
                                    JSONObject()
                                        .put("name", f.name)
                                        .put("path", relOf(f))
                                        .put("dir", false)
                                        .put("size", it.getLong(1))
                                        .put("mtime", it.getLong(2) * 1000)
                                        .put("type", if (type == "doc") "doc" else type)
                                )
                            }
                        }
                        if (arr.length() >= limit) break
                    } while (it.moveToNext())
                }
            }
        }
        r.json(200, JSONObject().put("items", arr).put("total", total).put("next", offset + scanned))
    }

    private fun counts(r: Responder) {
        val o = JSONObject()
        for (t in listOf("image", "video", "audio", "doc")) {
            var n = 0
            try {
                val (u, s, a) = mediaQuery(t)
                val c = ctx.contentResolver.query(u, arrayOf("_id"), s, a, null)
                if (c != null) c.use { n = it.count }
            } catch (e: Exception) {
            }
            o.put(t, n)
        }
        r.json(200, o)
    }

    // ---------- copy / move from another phone ----------
    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun httpGet(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 30000
        c.useCaches = false
        try {
            if (c.responseCode != 200) throw IOException("other phone answered " + c.responseCode)
            return c.inputStream.bufferedReader().readText()
        } finally {
            c.disconnect()
        }
    }

    private fun pullEntry(base: String, tok: String, srcRel: String, destDir: File): Int {
        val meta = JSONObject(httpGet("$base/api/stat?path=${enc(srcRel)}&t=$tok"))
        val name = safeName(meta.getString("name"))
        if (meta.getBoolean("dir")) {
            val d = File(destDir, name)
            d.mkdirs()
            val list = JSONObject(httpGet("$base/api/list?path=${enc(srcRel)}&t=$tok")).getJSONArray("items")
            var n = 0
            for (i in 0 until list.length()) {
                n += pullEntry(base, tok, list.getJSONObject(i).getString("path"), d)
            }
            return n
        }
        destDir.mkdirs()
        var dest = File(destDir, name)
        if (dest.exists()) {
            val b = name.substringBeforeLast('.', name)
            val ext = if (name.contains('.')) "." + name.substringAfterLast('.') else ""
            var i = 1
            while (dest.exists()) {
                dest = File(destDir, "$b ($i)$ext"); i++
            }
        }
        val tmp = File(destDir, dest.name + ".part")
        val c = URL("$base/api/file?path=${enc(srcRel)}&t=$tok").openConnection() as HttpURLConnection
        c.connectTimeout = 4000
        c.readTimeout = 30000
        try {
            if (c.responseCode != 200) throw IOException("other phone answered " + c.responseCode)
            c.inputStream.use { ins -> FileOutputStream(tmp).use { os -> ins.copyTo(os, 256 * 1024) } }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        } finally {
            c.disconnect()
        }
        tmp.renameTo(dest)
        MediaScannerConnection.scanFile(ctx, arrayOf(dest.path), null, null)
        return 1
    }

    private fun pull(q: Request, r: Responder, srcRel: String) {
        val host = (q.query["host"] ?: "").trim()
        val port = q.query["port"]?.toIntOrNull() ?: Store.PORT
        if (host.isEmpty()) {
            r.json(400, JSONObject().put("error", "no source")); return
        }
        val destDir = resolve(q.query["dest"] ?: "")
        val base = "http://$host:$port"
        val tok = Store.token(ctx)
        val n = pullEntry(base, tok, srcRel, destDir)
        if (q.query["move"] == "1") httpGet("$base/api/delete?path=${enc(srcRel)}&t=$tok")
        r.json(200, JSONObject().put("ok", true).put("files", n))
    }

    // ---------- thumbnails ----------
    private fun md5(s: String): String =
        MessageDigest.getInstance("MD5").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun thumb(f: File, s: Int): File? {
        if (!f.isFile) return null
        val kind = kindOf(f.name)
        if (kind != "image" && kind != "video") return null
        val dir = File(ctx.cacheDir, "thumbs")
        dir.mkdirs()
        val out = File(dir, md5(f.path + f.lastModified() + f.length() + s) + ".jpg")
        if (out.exists()) return out
        sem.acquire()
        try {
            if (out.exists()) return out
            var made: Bitmap? = null
            try {
                made = if (kind == "image") decodeImage(f, s) else videoFrame(f, s)
            } catch (t: Throwable) {
                made = null
            }
            val bmp: Bitmap = made ?: return null
            val tmp = File(dir, out.name + ".tmp")
            FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }
            bmp.recycle()
            tmp.renameTo(out)
            return if (out.exists()) out else null
        } finally {
            sem.release()
        }
    }

    private fun fit(b: Bitmap, s: Int, rot: Int): Bitmap {
        val m = Matrix()
        val sc = s.toFloat() / maxOf(b.width, b.height)
        if (sc < 1f) m.postScale(sc, sc)
        if (rot != 0) m.postRotate(rot.toFloat())
        return if (m.isIdentity) b else Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
    }

    private fun decodeImage(f: File, s: Int): Bitmap? {
        val o = BitmapFactory.Options()
        o.inJustDecodeBounds = true
        BitmapFactory.decodeFile(f.path, o)
        var ss = 1
        while (o.outWidth / ss / 2 >= s && o.outHeight / ss / 2 >= s) ss *= 2
        val o2 = BitmapFactory.Options()
        o2.inSampleSize = ss
        val b = BitmapFactory.decodeFile(f.path, o2) ?: return null
        val rot = try {
            when (ExifInterface(f.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                6 -> 90
                3 -> 180
                8 -> 270
                else -> 0
            }
        } catch (e: Exception) {
            0
        }
        return fit(b, s, rot)
    }

    private fun videoFrame(f: File, s: Int): Bitmap? {
        val m = MediaMetadataRetriever()
        try {
            m.setDataSource(f.path)
            val b = m.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: m.getFrameAtTime(0) ?: return null
            return fit(b, s, 0)
        } finally {
            try { m.release() } catch (e: Exception) { }
        }
    }

    // ---------- peers ----------
    private fun probe(host: String, port: Int): JSONObject? {
        return try {
            val c = URL("http://$host:$port/api/info").openConnection() as HttpURLConnection
            c.connectTimeout = 400
            c.readTimeout = 900
            c.useCaches = false
            val s = c.inputStream.bufferedReader().readText()
            c.disconnect()
            val j = JSONObject(s)
            if (j.optString("app") == "cloudlite") j else null
        } catch (e: Exception) {
            null
        }
    }

    @Synchronized
    private fun upsertPeer(host: String, j: JSONObject) {
        val id = j.getString("id")
        if (id == Store.id(ctx)) return
        val arr = Store.peers(ctx)
        val port = j.optInt("port", Store.PORT)
        var found = false
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (o.getString("id") == id) {
                o.put("host", host).put("port", port).put("name", j.optString("name"))
                found = true
            }
        }
        if (!found) {
            arr.put(JSONObject().put("id", id).put("name", j.optString("name")).put("host", host).put("port", port))
        }
        Store.setPeers(ctx, arr)
    }

    private fun scan(): Int {
        val ip = localIp() ?: return 0
        val prefix = ip.substringBeforeLast('.') + "."
        val pool = Executors.newFixedThreadPool(48)
        val found = ConcurrentLinkedQueue<Pair<String, JSONObject>>()
        val tasks = (1..254).map { i ->
            Callable<Unit> {
                val h = prefix + i
                if (h != ip) {
                    val j = probe(h, Store.PORT)
                    if (j != null) found.add(Pair(h, j))
                }
                Unit
            }
        }
        pool.invokeAll(tasks, 20, TimeUnit.SECONDS)
        pool.shutdownNow()
        var n = 0
        for ((h, j) in found) {
            if (j.optString("id") != Store.id(ctx)) {
                upsertPeer(h, j); n++
            }
        }
        return n
    }
}
