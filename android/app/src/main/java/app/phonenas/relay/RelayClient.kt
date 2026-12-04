package app.phonenas.relay

import android.util.Log
import app.phonenas.NasConfig
import app.phonenas.NasState
import app.phonenas.RelayStatus
import app.phonenas.server.Body
import app.phonenas.server.Handler
import app.phonenas.server.HttpRequest
import app.phonenas.server.HttpResponse
import app.phonenas.server.decodePath
import app.phonenas.server.parseQuery
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Keeps an outbound WebSocket to the Cloudflare relay and serves requests that arrive through it,
 * so the NAS is reachable from the internet without port forwarding.
 *
 * Wire protocol (shared with relay-worker/src/index.js):
 *   text   {t:"req",id,m,p,h}  relay→phone  new request (path+query in p)
 *   binary [u32 id][data]      both ways    body chunk
 *   text   {t:"end",id}        both ways    body finished
 *   text   {t:"res",id,s,h}    phone→relay  response head
 *   text   {t:"ack",id,n}      both ways    receiver consumed n bytes (flow control)
 *   text   {t:"cancel",id}     relay→phone  client went away
 */
class RelayClient(private val cfg: NasConfig, private val handler: Handler) {
    private val client = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val pool = Executors.newCachedThreadPool()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private val streams = ConcurrentHashMap<Int, Stream>()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var stopped = true
    private var backoffMs = 2000L

    private class Stream(val id: Int, val socket: WebSocket) {
        val queue = LinkedBlockingQueue<ByteArray>()
        @Volatile var cancelled = false
        private val lock = Object()
        private var credit = WINDOW

        fun addCredit(n: Long) = synchronized(lock) { credit += n; lock.notifyAll() }
        fun cancel() {
            cancelled = true
            queue.offer(EOF)
            synchronized(lock) { lock.notifyAll() }
        }

        /** Blocks until the relay has room for [n] more bytes. */
        fun takeCredit(n: Int) = synchronized(lock) {
            val deadline = System.currentTimeMillis() + 120_000
            while (credit <= 0 && !cancelled) {
                val wait = deadline - System.currentTimeMillis()
                if (wait <= 0) throw IOException("Relay stalled")
                lock.wait(wait)
            }
            if (cancelled) throw IOException("Cancelled")
            credit -= n
        }
    }

    /** Request body fed by relay frames; acknowledges each chunk once the handler has consumed it. */
    private inner class RelayBody(private val st: Stream) : InputStream() {
        private var cur: ByteArray? = null
        private var pos = 0
        private var eof = false

        private fun fill(): Boolean {
            if (eof) return false
            if (cur != null && pos < cur!!.size) return true
            cur?.let { send(st.socket, ack(st.id, it.size)) }
            val next = st.queue.poll(120, TimeUnit.SECONDS) ?: throw IOException("Upload stalled")
            if (next === EOF) { eof = true; cur = null; return false }
            cur = next; pos = 0
            return true
        }

        override fun read(): Int {
            if (!fill()) return -1
            return cur!![pos++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (!fill()) return -1
            val n = minOf(len, cur!!.size - pos)
            System.arraycopy(cur!!, pos, b, off, n)
            pos += n
            return n
        }
    }

    fun start() {
        if (!stopped) return
        stopped = false
        connect()
    }

    fun stop() {
        stopped = true
        ws?.close(1000, "stopped")
        ws = null
        failAll()
        NasState.update { it.copy(relay = RelayStatus.OFF, relayError = null) }
    }

    private fun connect() {
        if (stopped) return
        val base = cfg.relayUrl
        if (!base.startsWith("http")) {
            NasState.update { it.copy(relay = RelayStatus.ERROR, relayError = "Relay URL not set") }
            return
        }
        NasState.update { it.copy(relay = RelayStatus.CONNECTING, relayError = null) }
        val req = Request.Builder()
            .url("$base/nas/${cfg.nasId}/ws")
            .header("X-Nas-Secret", cfg.relaySecret)
            .build()
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                backoffMs = 2000
                NasState.update { it.copy(relay = RelayStatus.ONLINE, relayError = null) }
                NasState.log("Internet relay connected")
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                try {
                    onText(webSocket, JSONObject(text))
                } catch (e: Exception) {
                    Log.w(TAG, "bad frame", e)
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (bytes.size < 4) return
                val id = ((bytes[0].toInt() and 0xff) shl 24) or ((bytes[1].toInt() and 0xff) shl 16) or
                    ((bytes[2].toInt() and 0xff) shl 8) or (bytes[3].toInt() and 0xff)
                streams[id]?.queue?.offer(bytes.substring(4).toByteArray())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (webSocket === ws) lost(if (code == 4000) "Replaced by another connection" else "Disconnected")
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (webSocket !== ws) return
                val msg = when (response?.code) {
                    403 -> "Relay rejected this NAS id (secret mismatch)"
                    null -> t.message ?: "Network error"
                    else -> "Relay HTTP ${response.code}"
                }
                lost(msg)
            }
        })
    }

    private fun lost(msg: String) {
        failAll()
        if (stopped) return
        NasState.update { it.copy(relay = RelayStatus.ERROR, relayError = msg) }
        scheduler.schedule({ connect() }, backoffMs, TimeUnit.MILLISECONDS)
        backoffMs = minOf(backoffMs * 2, 60_000)
    }

    /** Reconnect now (e.g. network came back) instead of waiting for backoff. */
    fun kick() {
        if (stopped) return
        val s = NasState.status.value.relay
        if (s == RelayStatus.ERROR) { backoffMs = 2000; connect() }
    }

    private fun failAll() {
        for (s in streams.values) s.cancel()
        streams.clear()
    }

    private fun onText(socket: WebSocket, o: JSONObject) {
        val id = o.optInt("id")
        when (o.optString("t")) {
            "req" -> {
                val st = Stream(id, socket)
                streams[id] = st
                pool.execute { runRequest(st, o) }
            }
            "end" -> streams[id]?.queue?.offer(EOF)
            "ack" -> streams[id]?.addCredit(o.optLong("n"))
            "cancel" -> streams.remove(id)?.cancel()
        }
    }

    private fun runRequest(st: Stream, o: JSONObject) {
        val socket = st.socket
        var body: Body = Body.None
        try {
            val hj = o.optJSONObject("h") ?: JSONObject()
            val headers = LinkedHashMap<String, String>()
            for (k in hj.keys()) headers[k.lowercase()] = hj.optString(k)
            val target = o.optString("p", "/")
            val q = target.indexOf('?')
            val method = o.optString("m", "GET").uppercase()
            val req = HttpRequest(
                method = method,
                path = decodePath(if (q < 0) target else target.substring(0, q)).ifEmpty { "/" },
                query = parseQuery(if (q < 0) null else target.substring(q + 1)),
                headers = headers,
                body = RelayBody(st),
                contentLength = headers["content-length"]?.toLongOrNull() ?: -1L,
                remote = headers["cf-connecting-ip"] ?: "internet",
                via = "relay",
                prefix = headers["x-nas-prefix"] ?: "",
            )
            val res = try {
                handler.handle(req)
            } catch (e: Exception) {
                Log.w(TAG, "handler error", e)
                HttpResponse.text(500, e.message ?: "error")
            }
            body = res.body
            val h = JSONObject()
            for ((k, v) in res.headers) h.put(k, v)
            if (res.length >= 0) h.put("Content-Length", res.length.toString())
            send(socket, JSONObject().put("t", "res").put("id", st.id).put("s", res.status).put("h", h).toString())
            if (method != "HEAD") when (val b = res.body) {
                Body.None -> {}
                is Body.Bytes -> sendChunks(st, b.data.inputStream())
                is Body.Stream -> sendChunks(st, b.input)
            }
            send(socket, end(st.id))
        } catch (e: Exception) {
            if (!st.cancelled) Log.w(TAG, "relay request failed", e)
            try { send(socket, end(st.id)) } catch (_: Exception) {}
        } finally {
            (body as? Body.Stream)?.input?.close()
            streams.remove(st.id)
        }
    }

    private fun sendChunks(st: Stream, input: InputStream) {
        val buf = ByteArray(CHUNK)
        while (true) {
            var n = 0
            while (n < CHUNK) {
                val r = input.read(buf, n, CHUNK - n)
                if (r < 0) break
                n += r
            }
            if (n == 0) break
            st.takeCredit(n)
            while (st.socket.queueSize() > 8L * 1024 * 1024) {
                if (st.cancelled) throw IOException("Cancelled")
                Thread.sleep(10)
            }
            val frame = ByteArray(4 + n)
            frame[0] = (st.id ushr 24).toByte(); frame[1] = (st.id ushr 16).toByte()
            frame[2] = (st.id ushr 8).toByte(); frame[3] = st.id.toByte()
            System.arraycopy(buf, 0, frame, 4, n)
            if (!st.socket.send(frame.toByteString())) throw IOException("Relay socket closed")
            if (n < CHUNK) break
        }
    }

    private fun send(socket: WebSocket, text: String) {
        if (!socket.send(text)) throw IOException("Relay socket closed")
    }

    private fun ack(id: Int, n: Int) = """{"t":"ack","id":$id,"n":$n}"""
    private fun end(id: Int) = """{"t":"end","id":$id}"""

    companion object {
        private const val TAG = "NasRelay"
        private const val CHUNK = 256 * 1024
        private const val WINDOW = 4L * 1024 * 1024
        private val EOF = ByteArray(0)
    }
}
