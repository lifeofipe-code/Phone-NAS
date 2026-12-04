// PhoneNAS relay: lets clients reach a phone NAS from anywhere without port forwarding.
//
//   phone  --wss-->  /nas/<id>/ws   (outbound, kept open; X-Nas-Secret proves ownership of <id>)
//   client --https-> /n/<id>/...    (browser web UI, WebDAV, or the app's Connect mode)
//
// Each NAS id maps to one Durable Object that multiplexes client requests over the phone's socket.
// The relay never checks the NAS access key: the phone does, so the relay can't grant access.
// Protocol is documented in app/src/main/java/app/phonenas/relay/RelayClient.kt.

import { DurableObject } from "cloudflare:workers";

const CHUNK = 256 * 1024;
const WINDOW = 4 * 1024 * 1024;
const RESPONSE_TIMEOUT_MS = 60_000;
const ID_RE = /^[A-Za-z0-9_-]{16,64}$/;
const HOP_HEADERS = new Set([
  "connection", "keep-alive", "transfer-encoding", "upgrade", "host", "cf-ray", "cf-visitor",
  "cf-ew-via", "cdn-loop", "x-forwarded-proto", "x-real-ip",
]);

export default {
  async fetch(req, env) {
    const url = new URL(req.url);
    const parts = url.pathname.split("/");
    const kind = parts[1];
    const id = parts[2] || "";
    if ((kind !== "nas" && kind !== "n") || !ID_RE.test(id)) {
      return new Response("PhoneNAS relay is running.\n", { headers: { "content-type": "text/plain" } });
    }
    if (kind === "n" && parts.length === 3) {
      return Response.redirect(`${url.origin}/n/${id}/${url.search}${url.hash}`, 301);
    }
    const stub = env.NAS.get(env.NAS.idFromName(id));
    return stub.fetch(req);
  },
};

async function sha256hex(s) {
  const d = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return [...new Uint8Array(d)].map((b) => b.toString(16).padStart(2, "0")).join("");
}

function frame(id, data) {
  const out = new Uint8Array(4 + data.length);
  new DataView(out.buffer).setUint32(0, id);
  out.set(data, 4);
  return out;
}

const OFFLINE_HTML = `<!doctype html><meta name=viewport content="width=device-width,initial-scale=1">
<title>NAS offline</title><body style="font-family:system-ui;background:#0f1115;color:#e8eaed;display:grid;place-items:center;height:100vh;margin:0;text-align:center">
<div><h2>This NAS is offline</h2><p style="color:#9aa0a6">The phone isn't connected to the internet relay right now.<br>
Check that NAS Mode is running and the phone has internet.</p></div>`;

export class NasRelay extends DurableObject {
  constructor(ctx, env) {
    super(ctx, env);
    this.pending = new Map();
    this.nextId = 1;
  }

  async fetch(req) {
    const url = new URL(req.url);
    const [, kind, id] = url.pathname.split("/");
    if (kind === "nas") return this.acceptNas(req);
    return this.proxy(req, url, id);
  }

  async acceptNas(req) {
    if (req.headers.get("Upgrade") !== "websocket") return new Response("Expected WebSocket", { status: 426 });
    const secret = req.headers.get("X-Nas-Secret") || "";
    if (secret.length < 32) return new Response("Bad secret", { status: 403 });
    const hash = await sha256hex(secret);
    const stored = await this.ctx.storage.get("secretHash");
    if (stored && stored !== hash) return new Response("Forbidden", { status: 403 });
    if (!stored) await this.ctx.storage.put("secretHash", hash);

    for (const old of this.ctx.getWebSockets()) {
      try { old.close(4000, "replaced"); } catch {}
    }
    this.failAll();
    const [client, server] = Object.values(new WebSocketPair());
    this.ctx.acceptWebSocket(server);
    return new Response(null, { status: 101, webSocket: client });
  }

  async proxy(req, url, id) {
    const ws = this.ctx.getWebSockets().filter((s) => s.readyState === WebSocket.OPEN).pop();
    if (!ws) return new Response(OFFLINE_HTML, { status: 503, headers: { "content-type": "text/html; charset=utf-8" } });

    const rid = this.nextId++;
    const prefix = `/n/${id}`;
    const path = url.pathname.slice(prefix.length) || "/";
    const headers = {};
    for (const [k, v] of req.headers) if (!HOP_HEADERS.has(k)) headers[k] = v;
    headers["x-nas-prefix"] = prefix;

    const st = {
      ws, method: req.method, credit: WINDOW, waiters: [], done: false,
      writer: null, chain: Promise.resolve(), resolve: null, timer: null,
    };
    const responded = new Promise((resolve) => { st.resolve = resolve; });
    st.timer = setTimeout(() => {
      if (!st.writer) this.finish(rid, st, new Response("NAS did not respond in time", { status: 504 }));
    }, RESPONSE_TIMEOUT_MS);
    this.pending.set(rid, st);

    try {
      ws.send(JSON.stringify({ t: "req", id: rid, m: req.method, p: path + url.search, h: headers }));
    } catch {
      this.pending.delete(rid);
      return new Response(OFFLINE_HTML, { status: 503, headers: { "content-type": "text/html; charset=utf-8" } });
    }
    this.pumpBody(rid, st, req.body);
    return responded;
  }

  /** Forward the client's request body to the phone, respecting its flow-control window. */
  async pumpBody(rid, st, body) {
    try {
      if (body) {
        const reader = body.getReader();
        for (;;) {
          const { done, value } = await reader.read();
          if (done) break;
          for (let off = 0; off < value.length; off += CHUNK) {
            const piece = value.subarray(off, Math.min(off + CHUNK, value.length));
            while (st.credit <= 0 && !st.done) await new Promise((r) => st.waiters.push(r));
            if (st.done) { reader.cancel().catch(() => {}); return; }
            st.credit -= piece.length;
            st.ws.send(frame(rid, piece));
          }
        }
      }
      if (!st.done) st.ws.send(JSON.stringify({ t: "end", id: rid }));
    } catch {
      this.cancel(rid, st);
    }
  }

  wake(st) {
    const w = st.waiters; st.waiters = [];
    for (const r of w) r();
  }

  finish(rid, st, errorResponse) {
    if (st.done) return;
    st.done = true;
    clearTimeout(st.timer);
    this.pending.delete(rid);
    this.wake(st);
    if (errorResponse) st.resolve(errorResponse);
  }

  cancel(rid, st) {
    if (st.done) return;
    try { st.ws.send(JSON.stringify({ t: "cancel", id: rid })); } catch {}
    if (st.writer) st.writer.abort().catch(() => {});
    this.finish(rid, st, new Response("Cancelled", { status: 502 }));
  }

  failAll(ws) {
    for (const [rid, st] of this.pending) {
      if (ws && st.ws !== ws) continue;
      if (st.writer) st.writer.abort().catch(() => {});
      this.finish(rid, st, new Response(OFFLINE_HTML, { status: 503, headers: { "content-type": "text/html; charset=utf-8" } }));
    }
  }

  async webSocketMessage(ws, msg) {
    if (typeof msg === "string") {
      let o;
      try { o = JSON.parse(msg); } catch { return; }
      const st = this.pending.get(o.id);
      if (!st) return;
      if (o.t === "res") this.onResponseHead(o, st);
      else if (o.t === "ack") { st.credit += o.n; this.wake(st); }
      else if (o.t === "end") {
        const id = o.id;
        if (!st.writer) { // no body expected
          this.finish(id, st);
          return;
        }
        st.chain = st.chain.then(() => st.writer.close()).catch(() => {}).then(() => this.finish(id, st));
      }
      return;
    }
    const buf = new Uint8Array(msg);
    if (buf.length < 4) return;
    const id = new DataView(buf.buffer, buf.byteOffset).getUint32(0);
    const st = this.pending.get(id);
    if (!st || !st.writer) return;
    const data = buf.slice(4);
    st.chain = st.chain
      .then(() => st.writer.write(data))
      .then(() => { try { ws.send(`{"t":"ack","id":${id},"n":${data.length}}`); } catch {} })
      .catch(() => this.cancel(id, st));
  }

  onResponseHead(o, st) {
    clearTimeout(st.timer);
    const headers = new Headers();
    for (const [k, v] of Object.entries(o.h || {})) {
      if (k.toLowerCase() === "connection") continue;
      try { headers.set(k, v); } catch {}
    }
    const noBody = st.method === "HEAD" || [101, 204, 205, 304].includes(o.s);
    if (noBody) {
      st.writer = null;
      st.resolve(new Response(null, { status: o.s, headers }));
      return;
    }
    const len = Number(headers.get("content-length"));
    // FixedLengthStream keeps Content-Length, so browsers show progress and video can seek.
    const { readable, writable } = Number.isFinite(len) && len >= 0 && headers.has("content-length")
      ? new FixedLengthStream(len)
      : new TransformStream();
    st.writer = writable.getWriter();
    st.resolve(new Response(readable, { status: o.s, headers }));
  }

  async webSocketClose(ws) { this.failAll(ws); }
  async webSocketError(ws) { this.failAll(ws); }
}
