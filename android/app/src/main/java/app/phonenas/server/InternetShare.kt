package app.phonenas.server

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import kotlin.concurrent.thread

/**
 * "Internet through the NAS": the NAS hotspot itself has no internet (Android doesn't let apps share it there),
 * so the NAS runs a small web proxy. A computer on the hotspot sends its web traffic here and it goes out over
 * the NAS phone's own connection (mobile data or Wi-Fi). Only devices on the local network may use it.
 */
class InternetShare(val port: Int) {
    @Volatile private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()

    fun start() {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port), 64)
        server = ss
        thread(isDaemon = true, name = "internet-share") {
            while (!ss.isClosed) {
                val c = try { ss.accept() } catch (_: Exception) { break }
                pool.execute { try { handle(c) } catch (_: Exception) {} finally { try { c.close() } catch (_: Exception) {} } }
            }
        }
    }

    fun stop() {
        try { server?.close() } catch (_: Exception) {}
        pool.shutdownNow()
    }

    private fun local(a: InetAddress) = a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress

    /** The request head, up to the empty line (nothing after it is consumed). */
    private fun readHead(inp: InputStream): String? {
        val b = ByteArrayOutputStream()
        var last4 = 0
        while (b.size() < 32 * 1024) {
            val c = inp.read()
            if (c < 0) return null
            b.write(c)
            last4 = (last4 shl 8) or c
            if (last4 == 0x0D0A0D0A) return b.toString("ISO-8859-1")
        }
        return null
    }

    private fun handle(c: Socket) {
        if (!local(c.inetAddress)) return // never an open proxy for the outside world
        c.soTimeout = 120_000
        val inp = BufferedInputStream(c.getInputStream())
        val out = c.getOutputStream()
        val head = readHead(inp) ?: return
        val lines = head.split("\r\n")
        val parts = lines[0].split(' ')
        if (parts.size < 3) return
        val (method, target) = parts[0] to parts[1]
        val up = Socket()
        if (method.equals("CONNECT", true)) {
            // HTTPS: open a tunnel to host:port
            val host = target.substringBeforeLast(':'); val port = target.substringAfterLast(':', "443").toIntOrNull() ?: 443
            try { up.connect(InetSocketAddress(host, port), 15_000) } catch (_: Exception) {
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray()); return
            }
            out.write("HTTP/1.1 200 Connection established\r\n\r\n".toByteArray()); out.flush()
            pipe(inp, out, up)
        } else {
            // plain HTTP: "GET http://host/path HTTP/1.1" -> "GET /path" to that host
            val url = try { java.net.URL(target) } catch (_: Exception) { return }
            val port = if (url.port > 0) url.port else 80
            try { up.connect(InetSocketAddress(url.host, port), 15_000) } catch (_: Exception) {
                out.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\n\r\n".toByteArray()); return
            }
            val sb = StringBuilder("$method ${url.file.ifEmpty { "/" }} ${parts[2]}\r\n")
            for (h in lines.drop(1)) {
                if (h.isEmpty()) continue
                val k = h.substringBefore(':').trim().lowercase()
                if (k == "proxy-connection" || k == "connection" || k == "proxy-authorization") continue
                sb.append(h).append("\r\n")
            }
            sb.append("Connection: close\r\n\r\n") // one request per connection keeps this simple and correct
            up.getOutputStream().write(sb.toString().toByteArray(Charsets.ISO_8859_1))
            pipe(inp, out, up)
        }
    }

    /** Copy both ways until either side closes. */
    private fun pipe(cin: InputStream, cout: OutputStream, up: Socket) {
        up.soTimeout = 120_000
        val upIn = up.getInputStream(); val upOut = up.getOutputStream()
        val t = thread(isDaemon = true) {
            try { copy(cin, upOut) } catch (_: Exception) {}
            try { up.shutdownOutput() } catch (_: Exception) {}
        }
        try { copy(upIn, cout) } catch (_: Exception) {}
        try { up.close() } catch (_: Exception) {}
        t.join(2000)
    }

    private fun copy(i: InputStream, o: OutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = i.read(buf)
            if (n < 0) break
            o.write(buf, 0, n)
            o.flush()
        }
    }

    companion object {
        @Suppress("unused") private fun isV4(a: InetAddress) = a is Inet4Address
    }
}
