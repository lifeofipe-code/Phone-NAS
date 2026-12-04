package app.phonenas.server

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

class HttpRequest(
    val method: String,
    /** Decoded path without query, e.g. "/api/list". */
    val path: String,
    val query: Map<String, String>,
    /** Header names are lower-case. */
    val headers: Map<String, String>,
    val body: InputStream,
    val contentLength: Long,
    val remote: String,
    /** "lan" or "relay". */
    val via: String,
    /** URL prefix the client sees in front of [path] ("" on LAN, "/n/<id>" via relay). */
    val prefix: String,
) {
    fun header(name: String): String? = headers[name.lowercase()]
}

sealed class Body {
    object None : Body()
    class Bytes(val data: ByteArray) : Body()
    /** [length] may be -1 when unknown. */
    class Stream(val input: InputStream, val length: Long) : Body()
}

class HttpResponse(
    var status: Int,
    var body: Body = Body.None,
    val headers: LinkedHashMap<String, String> = linkedMapOf(),
) {
    val length: Long
        get() = when (val b = body) {
            Body.None -> 0
            is Body.Bytes -> b.data.size.toLong()
            is Body.Stream -> b.length
        }

    fun header(k: String, v: String) = apply { headers[k] = v }

    companion object {
        fun text(status: Int, s: String, type: String = "text/plain; charset=utf-8") =
            HttpResponse(status, Body.Bytes(s.toByteArray())).header("Content-Type", type)

        fun json(s: String, status: Int = 200) = text(status, s, "application/json; charset=utf-8")
    }
}

fun interface Handler {
    fun handle(req: HttpRequest): HttpResponse
}

val REASONS = mapOf(
    100 to "Continue", 200 to "OK", 201 to "Created", 204 to "No Content", 206 to "Partial Content",
    207 to "Multi-Status", 301 to "Moved Permanently", 302 to "Found", 304 to "Not Modified",
    400 to "Bad Request", 401 to "Unauthorized", 403 to "Forbidden", 404 to "Not Found",
    405 to "Method Not Allowed", 409 to "Conflict", 412 to "Precondition Failed", 413 to "Payload Too Large",
    416 to "Range Not Satisfiable", 423 to "Locked", 500 to "Internal Server Error", 502 to "Bad Gateway",
    503 to "Service Unavailable", 507 to "Insufficient Storage",
)

fun httpDate(ms: Long): String = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
    .apply { timeZone = TimeZone.getTimeZone("GMT") }.format(ms)

fun parseQuery(q: String?): Map<String, String> {
    if (q.isNullOrEmpty()) return emptyMap()
    val m = LinkedHashMap<String, String>()
    for (pair in q.split('&')) {
        if (pair.isEmpty()) continue
        val i = pair.indexOf('=')
        val k = if (i < 0) pair else pair.substring(0, i)
        val v = if (i < 0) "" else pair.substring(i + 1)
        m[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
    }
    return m
}

/** Percent-decode a path without turning '+' into ' ' (unlike URLDecoder). */
fun decodePath(p: String): String = URLDecoder.decode(p.replace("+", "%2B"), "UTF-8")

/** Reads at most [limit] bytes, then reports EOF. */
class LimitedInputStream(private val src: InputStream, private var left: Long) : InputStream() {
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

    val remaining get() = left
}

class ChunkedInputStream(private val src: InputStream) : InputStream() {
    private var left = 0L
    private var done = false

    private fun nextChunk() {
        if (left == -1L) readLine(src) // CRLF after previous chunk
        val line = readLine(src) ?: throw IOException("Bad chunk")
        left = line.substringBefore(';').trim().toLong(16)
        if (left == 0L) {
            done = true
            while (true) { val t = readLine(src); if (t.isNullOrEmpty()) break }
        }
    }

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (done) return -1
        if (left <= 0) {
            nextChunk()
            if (done) return -1
        }
        val n = src.read(b, off, minOf(len.toLong(), left).toInt())
        if (n < 0) throw IOException("Unexpected EOF")
        left -= n
        if (left == 0L) left = -1L
        return n
    }
}

/** Reads one CRLF/LF-terminated ASCII line (max 16 KB). Returns null at EOF. */
fun readLine(input: InputStream): String? {
    val sb = StringBuilder()
    while (true) {
        val c = input.read()
        if (c < 0) return if (sb.isEmpty()) null else sb.toString()
        if (c == '\n'.code) break
        if (c != '\r'.code) sb.append(c.toChar())
        if (sb.length > 16384) throw IOException("Line too long")
    }
    return sb.toString()
}

/** Plain HTTP/1.1 server (keep-alive, chunked request bodies, 100-continue). */
class HttpServer(private val handler: Handler) {
    private var server: ServerSocket? = null
    private val pool = ThreadPoolExecutor(2, 64, 30, TimeUnit.SECONDS, SynchronousQueue())
    /** Open client connections, so stopping the NAS really stops serving (not just new connections). */
    private val open = java.util.concurrent.ConcurrentHashMap.newKeySet<Socket>()
    @Volatile var port = 0
        private set

    fun start(preferredPort: Int): Int {
        var lastErr: Exception? = null
        for (p in listOf(preferredPort) + (preferredPort + 1..preferredPort + 10)) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                ss.bind(InetSocketAddress(p))
                server = ss
                port = p
                Thread({ acceptLoop(ss) }, "nas-accept").start()
                return p
            } catch (e: Exception) {
                lastErr = e
            }
        }
        throw lastErr ?: IOException("No free port")
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        server = null
        for (s in open) try { s.close() } catch (_: Exception) {}
        open.clear()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (!ss.isClosed) {
            val s = try { ss.accept() } catch (_: Exception) { break }
            try {
                pool.execute { serve(s) }
            } catch (_: Exception) {
                s.close() // too many connections
            }
        }
    }

    private fun serve(s: Socket) {
        open.add(s)
        try { serve0(s) } finally { open.remove(s) }
    }

    private fun serve0(s: Socket) {
        s.use { sock ->
            try {
                sock.soTimeout = 120_000
                sock.tcpNoDelay = true
                val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
                val out = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
                val remote = sock.inetAddress?.hostAddress ?: "?"
                while (true) {
                    if (!serveOne(input, out, remote)) break
                }
            } catch (_: SocketException) {
            } catch (_: java.net.SocketTimeoutException) {
            } catch (e: Exception) {
                Log.w("NasHttp", "connection error", e)
            }
        }
    }

    /** Returns true if the connection can be kept alive. */
    private fun serveOne(input: InputStream, out: OutputStream, remote: String): Boolean {
        var line = readLine(input) ?: return false
        while (line.isEmpty()) line = readLine(input) ?: return false
        val parts = line.split(' ')
        if (parts.size < 3) return false
        val method = parts[0].uppercase()
        val target = parts[1]
        val http11 = parts[2] == "HTTP/1.1"
        val headers = LinkedHashMap<String, String>()
        var count = 0
        while (true) {
            val h = readLine(input) ?: return false
            if (h.isEmpty()) break
            if (++count > 100) return false
            val i = h.indexOf(':')
            if (i > 0) headers[h.substring(0, i).trim().lowercase()] = h.substring(i + 1).trim()
        }
        val chunked = headers["transfer-encoding"]?.contains("chunked", true) == true
        val len = if (chunked) -1L else headers["content-length"]?.toLongOrNull() ?: 0L
        val body: InputStream = if (chunked) ChunkedInputStream(input) else LimitedInputStream(input, len)
        if (headers["expect"]?.equals("100-continue", true) == true) {
            out.write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()); out.flush()
        }
        val q = target.indexOf('?')
        val rawPath = if (q < 0) target else target.substring(0, q)
        val req = HttpRequest(
            method = method,
            path = decodePath(rawPath),
            query = parseQuery(if (q < 0) null else target.substring(q + 1)),
            headers = headers,
            body = body,
            contentLength = len,
            remote = remote,
            via = "lan",
            prefix = "",
        )
        val res = try {
            handler.handle(req)
        } catch (e: Exception) {
            Log.w("NasHttp", "handler error", e)
            HttpResponse.text(500, e.message ?: "error")
        }
        // Drain whatever the handler didn't read so the next request parses cleanly.
        var keepAlive = http11 && headers["connection"]?.equals("close", true) != true
        try {
            if (body is LimitedInputStream && body.remaining > 1024 * 1024) keepAlive = false
            else body.skipAll()
        } catch (_: Exception) {
            keepAlive = false
        }
        val tw = System.nanoTime()
        writeResponse(out, res, method == "HEAD", keepAlive).let { keepAlive = it }
        if (app.phonenas.BuildConfig.DEBUG) Log.d("NasTime", "  write ${res.length} B ${(System.nanoTime() - tw) / 1_000_000} ms")
        return keepAlive
    }

    private fun InputStream.skipAll() {
        val buf = ByteArray(16 * 1024)
        while (read(buf) >= 0) { /* discard */ }
    }

    private fun writeResponse(out: OutputStream, res: HttpResponse, head: Boolean, keepAliveWanted: Boolean): Boolean {
        val len = res.length
        val keepAlive = keepAliveWanted && len >= 0
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(res.status).append(' ').append(REASONS[res.status] ?: "Status").append("\r\n")
        res.headers.putIfAbsent("Date", httpDate(System.currentTimeMillis()))
        res.headers.putIfAbsent("Server", "PhoneNAS")
        for ((k, v) in res.headers) sb.append(k).append(": ").append(v).append("\r\n")
        if (len >= 0 && res.status != 204 && res.status != 304) sb.append("Content-Length: ").append(len).append("\r\n")
        sb.append("Connection: ").append(if (keepAlive) "keep-alive" else "close").append("\r\n\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        try {
            if (!head) when (val b = res.body) {
                Body.None -> {}
                is Body.Bytes -> out.write(b.data)
                is Body.Stream -> b.input.copyTo(out, 64 * 1024)
            }
        } finally {
            (res.body as? Body.Stream)?.input?.close()
        }
        out.flush()
        return keepAlive
    }
}
