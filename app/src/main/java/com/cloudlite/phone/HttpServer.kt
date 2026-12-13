package com.cloudlite.phone

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.Executors

class LimitedInput(private val src: InputStream, var left: Long) : InputStream() {
    override fun read(): Int {
        if (left <= 0) return -1
        val b = src.read()
        if (b >= 0) left--
        return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) return -1
        val n = src.read(b, off, minOf(len.toLong(), left).toInt())
        if (n > 0) left -= n
        return n
    }
}

class Request(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val headers: Map<String, String>,
    val body: LimitedInput,
    val bodyLen: Long
)

class Responder(private val out: OutputStream, private val req: Request) {
    var keepAlive: Boolean = req.headers["connection"]?.lowercase() != "close"

    private fun reason(c: Int): String = when (c) {
        200 -> "OK"
        204 -> "No Content"
        206 -> "Partial Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        404 -> "Not Found"
        416 -> "Range Not Satisfiable"
        else -> "Error"
    }

    private fun head(code: Int, ctype: String, len: Long, extra: Map<String, String>) {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
        sb.append("Content-Type: ").append(ctype).append("\r\n")
        sb.append("Content-Length: ").append(len).append("\r\n")
        sb.append("Access-Control-Allow-Origin: *\r\n")
        sb.append("Access-Control-Allow-Headers: Content-Type, X-Token, Range\r\n")
        sb.append("Access-Control-Allow-Methods: GET, POST, OPTIONS, HEAD\r\n")
        sb.append("Access-Control-Allow-Private-Network: true\r\n")
        sb.append("Access-Control-Expose-Headers: Content-Length, Content-Range\r\n")
        for ((k, v) in extra) sb.append(k).append(": ").append(v).append("\r\n")
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.ISO_8859_1))
    }

    fun send(code: Int, ctype: String, body: ByteArray, extra: Map<String, String> = emptyMap()) {
        head(code, ctype, body.size.toLong(), extra)
        if (req.method != "HEAD") out.write(body)
        out.flush()
    }

    fun json(code: Int, o: Any) {
        send(
            code, "application/json; charset=utf-8",
            o.toString().toByteArray(Charsets.UTF_8),
            mapOf("Cache-Control" to "no-store")
        )
    }

    fun stream(code: Int, ctype: String, len: Long, extra: Map<String, String>, writer: (OutputStream) -> Unit) {
        head(code, ctype, len, extra)
        if (req.method != "HEAD") writer(out)
        out.flush()
    }
}

class HttpServer(private val port: Int, private val handler: (Request, Responder) -> Unit) {
    private var ss: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    fun start() {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        ss = s
        pool.execute {
            while (!s.isClosed) {
                try {
                    val c = s.accept()
                    pool.execute { serve(c) }
                } catch (e: Exception) {
                    if (s.isClosed) break
                }
            }
        }
    }

    fun stop() {
        try { ss?.close() } catch (e: Exception) { }
        pool.shutdownNow()
    }

    private fun dec(s: String): String = try { URLDecoder.decode(s, "UTF-8") } catch (e: Exception) { s }

    private fun parseQuery(s: String): Map<String, String> {
        val m = HashMap<String, String>()
        if (s.isEmpty()) return m
        for (kv in s.split('&')) {
            val i = kv.indexOf('=')
            if (i < 0) m[dec(kv)] = "" else m[dec(kv.substring(0, i))] = dec(kv.substring(i + 1))
        }
        return m
    }

    private fun readLine(i: InputStream): String? {
        val sb = ByteArrayOutputStream()
        while (true) {
            val b = i.read()
            if (b < 0) return if (sb.size() == 0) null else sb.toString("ISO-8859-1")
            if (b == 10) break
            if (b != 13) {
                sb.write(b)
                if (sb.size() > 16384) return null
            }
        }
        return sb.toString("ISO-8859-1")
    }

    private fun serve(s: Socket) {
        try {
            s.tcpNoDelay = true
            s.soTimeout = 20000
            try { s.sendBufferSize = 262144 } catch (e: Exception) { }
            val inp = BufferedInputStream(s.getInputStream(), 65536)
            val out = BufferedOutputStream(s.getOutputStream(), 65536)
            while (true) {
                val line = readLine(inp) ?: break
                if (line.isEmpty()) continue
                val parts = line.split(" ")
                if (parts.size < 2) break
                val headers = HashMap<String, String>()
                while (true) {
                    val h = readLine(inp) ?: return
                    if (h.isEmpty()) break
                    val i = h.indexOf(':')
                    if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
                }
                val raw = parts[1]
                val qi = raw.indexOf('?')
                val path = dec(if (qi < 0) raw else raw.substring(0, qi))
                val query = if (qi < 0) emptyMap<String, String>() else parseQuery(raw.substring(qi + 1))
                val len = headers["content-length"]?.toLongOrNull() ?: 0L
                val body = LimitedInput(inp, len)
                val req = Request(parts[0].uppercase(), path, query, headers, body, len)
                val resp = Responder(out, req)
                handler(req, resp)
                out.flush()
                if (!resp.keepAlive || body.left > 0) break
            }
        } catch (e: Exception) {
        } finally {
            try { s.close() } catch (e: Exception) { }
        }
    }
}
