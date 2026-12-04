// Phone NAS for Windows - the NAS server. Speaks exactly the phone NAS's language (same /api, same sign-in,
// same QR code), so Phone NAS on Android, other PCs and any web browser connect to it unchanged.
const http = require('http');
const fs = require('fs');
const fsp = fs.promises;
const path = require('path');
const os = require('os');
const crypto = require('crypto');
const zlib = require('zlib');
const { pipeline } = require('stream/promises');
const { Store, NasError, split, join, PARTIAL } = require('./store');

const sha = s => crypto.createHash('sha256').update(s).digest('hex');
// Names Windows (and Android shared storage) refuse: control characters (line breaks, tabs) and ? : * " < > | \
// New files/folders get safe names instead: control characters -> space, the others -> "_".
// Valid names are left exactly as they are (Windows also refuses a trailing dot or space).
const safeName = n => (String(n).replace(/[\x00-\x1f\x7f]+/g, ' ').replace(/[?:*"<>|\\]/g, '_').replace(/[. ]+$/, '')) || '_';
const safePath = p => '/' + split(p).map(safeName).join('/');
const rand = n => crypto.randomBytes(n).toString('base64url');

class NasServer {
  /** opts: { dataDir, version, thumb(realPath, size) -> Promise<Buffer|null>, log(msg) } */
  constructor(opts) {
    this.o = opts;
    this.cfgFile = path.join(opts.dataDir, 'nas-server.json');
    this.cfg = this.load();
    this.store = new Store(() => this.cfg);
    this.server = null;
    this.bonjour = null;
    this.clients = new Map(); // ip -> last seen
    this.failures = new Map(); // ip -> { n, until }
    this.bytesIn = 0; this.bytesOut = 0;
    this.logLines = [];
    this.albumCache = new Map();
    this.thumbDir = path.join(opts.dataDir, 'thumbs');
    fs.mkdirSync(this.thumbDir, { recursive: true });
    this.webHtml = fs.readFileSync(path.join(__dirname, 'web.html'));
  }

  // ------------------------------------------------------------ settings
  load() {
    let c = {};
    try { c = JSON.parse(fs.readFileSync(this.cfgFile, 'utf8')); } catch {}
    c.id = c.id || rand(16);
    c.name = c.name || (os.hostname() || 'Windows PC');
    c.port = c.port || 8080;
    c.shares = c.shares || [];
    c.token = c.token || rand(24); // access key when there's no account
    c.sessions = c.sessions || [];
    if (c.loginSkipped === undefined) c.loginSkipped = !c.account;
    return c;
  }
  save() { fs.mkdirSync(path.dirname(this.cfgFile), { recursive: true }); fs.writeFileSync(this.cfgFile, JSON.stringify(this.cfg, null, 1)); }
  log(msg) {
    const line = new Date().toLocaleTimeString() + '  ' + msg;
    this.logLines.unshift(line); this.logLines.length = Math.min(this.logLines.length, 200);
    this.o.log && this.o.log(line);
  }

  hasAccount() { return !!(this.cfg.account && this.cfg.account.hash); }
  setAccount(user, pass) {
    const salt = crypto.randomBytes(16).toString('hex');
    this.cfg.account = { user: user.trim(), salt, hash: crypto.pbkdf2Sync(pass, salt, 120000, 32, 'sha256').toString('hex') };
    this.cfg.loginSkipped = false; this.cfg.sessions = []; this.save();
  }
  checkPassword(user, pass) {
    const a = this.cfg.account; if (!a) return false;
    if (String(user).trim().toLowerCase() !== a.user.toLowerCase()) return false;
    const h = crypto.pbkdf2Sync(String(pass), a.salt, 120000, 32, 'sha256');
    return crypto.timingSafeEqual(h, Buffer.from(a.hash, 'hex'));
  }
  newSession() { const t = rand(24); this.cfg.sessions.push(sha(t)); this.cfg.sessions = this.cfg.sessions.slice(-200); this.save(); return t; }
  validSession(t) { return !!t && this.cfg.sessions.includes(sha(t)); }
  keyOk(k) { return this.cfg.loginSkipped && !!k && k.length === this.cfg.token.length && crypto.timingSafeEqual(Buffer.from(k), Buffer.from(this.cfg.token)); }

  // ------------------------------------------------------------ addresses / QR
  lanIps() {
    const out = [];
    for (const [name, list] of Object.entries(os.networkInterfaces())) {
      if (/vEthernet|VirtualBox|VMware|Hyper-V|WSL|Loopback|Bluetooth/i.test(name)) continue;
      for (const a of list || []) if (a.family === 'IPv4' && !a.internal && !a.address.startsWith('169.254.')) out.push(a.address);
    }
    // home-network style addresses first
    return out.sort((a, b) => (/^192\.168\./.test(b) ? 1 : 0) - (/^192\.168\./.test(a) ? 1 : 0));
  }
  connectInfo(withKey) {
    const o = { v: 2, n: this.cfg.name, id: this.cfg.id, p: this.cfg.port, l: this.lanIps() };
    if (this.hasAccount()) o.u = this.cfg.account.user;
    if (withKey && !this.hasAccount() && this.cfg.loginSkipped) o.k = this.cfg.token;
    return o;
  }
  qrText() {
    const o = this.connectInfo(true);
    return `http://${o.l[0] || '0.0.0.0'}:${o.p}/#nas=` + Buffer.from(JSON.stringify(o)).toString('base64url');
  }

  // ------------------------------------------------------------ start / stop
  running() { return !!this.server; }
  start() {
    if (this.server) return Promise.resolve();
    return new Promise((resolve, reject) => {
      const srv = http.createServer((req, res) => this.handle(req, res).catch(e => this.fail(res, e)));
      srv.keepAliveTimeout = 65_000;
      srv.requestTimeout = 0; // big uploads
      srv.on('error', e => { this.server = null; reject(e.code === 'EADDRINUSE' ? new Error(`Port ${this.cfg.port} is already used by another program`) : e); });
      srv.listen(this.cfg.port, '0.0.0.0', () => {
        this.server = srv;
        this.log(`NAS started on port ${this.cfg.port} - ${this.store.label()}`);
        try {
          const { Bonjour } = require('bonjour-service');
          this.bonjour = new Bonjour();
          this.bonjour.publish({ name: this.cfg.name.slice(0, 60), type: 'phonenas', protocol: 'tcp', port: this.cfg.port, txt: { id: this.cfg.id, v: this.o.version } });
        } catch (e) { this.log('Network announcement unavailable: ' + e.message); }
        resolve();
      });
    });
  }
  async stop() {
    const b = this.bonjour; this.bonjour = null;
    try { b && b.unpublishAll(() => { try { b.destroy(); } catch {} }); } catch {}
    if (this.server) { const s = this.server; this.server = null; await new Promise(r => s.close(() => r())); s.closeAllConnections && s.closeAllConnections(); this.log('NAS stopped'); }
  }

  // ------------------------------------------------------------ HTTP plumbing
  send(res, status, body, type = 'application/json', extra = {}) {
    const buf = Buffer.isBuffer(body) ? body : Buffer.from(typeof body === 'string' ? body : JSON.stringify(body));
    res.writeHead(status, { 'Content-Type': type, 'Content-Length': buf.length, ...extra });
    res.end(buf);
  }
  json(res, obj, status = 200, req = null) {
    let buf = Buffer.from(JSON.stringify(obj));
    const h = {};
    if (req && buf.length > 16384 && /gzip/.test(req.headers['accept-encoding'] || '')) { buf = zlib.gzipSync(buf); h['Content-Encoding'] = 'gzip'; h['Vary'] = 'Accept-Encoding'; }
    this.send(res, status, buf, 'application/json', h);
  }
  fail(res, e) {
    if (res.headersSent) { try { res.destroy(); } catch {} return; }
    const status = e instanceof NasError ? e.status : (e.code === 'ENOENT' ? 404 : e.code === 'EACCES' || e.code === 'EPERM' ? 403 : e.code === 'ENOSPC' ? 507 : 500);
    this.json(res, { error: e.code === 'ENOSPC' ? 'Not enough space on the NAS' : (e.message || 'Error') }, status);
  }
  async body(req, max = 65536) {
    const chunks = []; let n = 0;
    for await (const c of req) { n += c.length; if (n > max) throw new NasError(413, 'Too big'); chunks.push(c); }
    try { return JSON.parse(Buffer.concat(chunks).toString('utf8') || '{}'); } catch { return {}; }
  }
  remote(req) { return (req.socket.remoteAddress || '?').replace(/^::ffff:/, ''); }
  sessionOf(req) {
    const a = req.headers.authorization || '';
    if (/^Bearer /i.test(a)) return a.slice(7).trim();
    const u = new URL(req.url, 'http://x'); if (u.searchParams.get('k')) return u.searchParams.get('k');
    const m = /(?:^|;\s*)nask=([^;]+)/.exec(req.headers.cookie || ''); return m ? m[1] : null;
  }
  basic(req) {
    const a = req.headers.authorization || ''; if (!/^Basic /i.test(a)) return null;
    const d = Buffer.from(a.slice(6).trim(), 'base64').toString('utf8'); const i = d.indexOf(':');
    return i < 0 ? null : [d.slice(0, i), d.slice(i + 1)];
  }
  lockedOut(ip) { const f = this.failures.get(ip); return !!(f && f.until > Date.now()); }
  passwordOk(req, u, p) {
    const ip = this.remote(req);
    if (this.lockedOut(ip)) return false;
    if (this.checkPassword(u, p)) { this.failures.delete(ip); return true; }
    const f = this.failures.get(ip) || { n: 0, until: 0 }; f.n++;
    if (f.n >= 5) { f.until = Date.now() + Math.min(30000 * 2 ** Math.min(f.n - 5, 5), 900000); if (f.n === 5) this.log(`Too many wrong passwords from ${ip} - locked for a while`); }
    this.failures.set(ip, f);
    return false;
  }
  authed(req) {
    if (!this.hasAccount()) {
      if (!this.cfg.loginSkipped) return false;
      const b = this.basic(req); if (b) return this.keyOk(b[1]);
      return this.keyOk(this.sessionOf(req));
    }
    const b = this.basic(req); if (b) return this.passwordOk(req, b[0], b[1]);
    return this.validSession(this.sessionOf(req));
  }

  // ------------------------------------------------------------ routes
  async handle(req, res) {
    const u = new URL(req.url, 'http://x');
    const p = decodeURIComponent(u.pathname);
    const ip = this.remote(req);
    if (p.startsWith('/api/')) this.clients.set(ip, Date.now());
    if ((p === '/' || p === '/index.html') && (req.method === 'GET' || req.method === 'HEAD'))
      return this.send(res, 200, this.webHtml, 'text/html; charset=utf-8', { 'Cache-Control': 'no-cache' });
    if (p === '/favicon.ico') return this.send(res, 404, '');
    if (p === '/api/ping') return this.json(res, { ok: true, app: 'PhoneNAS', id: this.cfg.id, name: this.cfg.name,
      auth: this.hasAccount() ? 'account' : 'key', platform: 'windows', wifiBand: '', hotspotBand: '', vpn: false });
    if (p === '/api/login' && req.method === 'POST') return this.login(req, res);
    if (p === '/api/hotspotkey') return this.json(res, { error: 'Sign in required' }, 401);
    // Player-friendly stream links: /s/<session>/<path>
    if (p.startsWith('/s/') && (req.method === 'GET' || req.method === 'HEAD')) {
      const rest = p.slice(3); const tok = rest.split('/')[0];
      if (!(this.hasAccount() ? this.validSession(tok) : this.keyOk(tok))) return this.json(res, { error: 'Sign in required' }, 401);
      return this.serveFile(req, res, join(split(rest.slice(tok.length))), false);
    }
    if (!p.startsWith('/api/')) return this.send(res, 404, 'Not found', 'text/plain');
    if (!this.authed(req)) return this.json(res, { error: 'Sign in required' }, 401);
    const q = Object.fromEntries(u.searchParams);
    const path0 = join(split(q.path || '/'));
    const route = `${req.method} ${p.slice(5)}`;
    switch (route) {
      case 'POST logout': {
        const s = this.sessionOf(req); if (s) { this.cfg.sessions = this.cfg.sessions.filter(h => h !== sha(s)); this.save(); }
        return this.send(res, 200, '{"ok":true}', 'application/json', { 'Set-Cookie': 'nask=; Path=/; Max-Age=0' });
      }
      case 'GET info': {
        const [free, total] = this.store.space();
        return this.json(res, { name: this.cfg.name, id: this.cfg.id, version: this.o.version, label: this.store.label(), free, total });
      }
      case 'GET connectinfo': return this.json(res, this.connectInfo(false));
      case 'GET nassettings': {
        const [free, total] = this.store.space();
        return this.json(res, { name: this.cfg.name, version: this.o.version, user: this.hasAccount() ? this.cfg.account.user : '', hasAccount: this.hasAccount(),
          free, total, devices: this.activeClients(), platform: 'windows', lan: this.lanIps(), hotspot: false, bridge: false, battery: -1 });
      }
      case 'GET specs': return this.json(res, { platform: 'windows', os: `${os.type()} ${os.release()}`, cpu: (os.cpus()[0] || {}).model, cores: os.cpus().length,
        ramGB: Math.round(os.totalmem() / 1e9), shares: this.store.tops().map(t => t.name), mirror: this.store.mirrorStatus() });
      case 'POST account': {
        const b = await this.body(req);
        const newUser = String(b.user || '').trim() || (this.cfg.account && this.cfg.account.user) || 'admin';
        if (this.hasAccount() && !this.checkPassword(this.cfg.account.user, b.current || '')) throw new NasError(403, 'The current password is wrong');
        const pass = String(b.pass || '');
        if (!this.hasAccount() && !pass) throw new NasError(400, 'Choose a password');
        if (pass && pass.length < 8) throw new NasError(400, 'The password must be at least 8 characters');
        if (pass) this.setAccount(newUser, pass); else { this.cfg.account.user = newUser; this.cfg.sessions = []; this.save(); }
        this.log(`Changed the NAS account (user ${newUser})  (${ip})`);
        return this.json(res, { ok: true, token: this.newSession(), user: newUser });
      }
      case 'POST nassetting': {
        const b = await this.body(req);
        if (b.key === 'name') { this.cfg.name = String(b.value || '').trim() || this.cfg.name; this.save(); return this.json(res, { ok: true, restarting: false }); }
        throw new NasError(400, 'Not available on a Windows NAS');
      }
      case 'GET list': {
        const items = (await this.store.list(path0)).filter(e => !e.name.endsWith(PARTIAL))
          .sort((a, b) => (b.dir - a.dir) || a.name.localeCompare(b.name, undefined, { numeric: true, sensitivity: 'base' }));
        return this.json(res, { path: path0, items }, 200, req);
      }
      case 'GET albums': return this.albums(req, res, path0, q.refresh === '1');
      case 'GET file': case 'HEAD file': return this.serveFile(req, res, path0, q.dl === '1');
      case 'PUT file': case 'POST file':
        return q.total != null ? this.uploadChunk(req, res, safePath(path0), q) : this.upload(req, res, safePath(path0), q.overwrite !== '0');
      case 'GET partial': {
        const st = await this.store.stat(this.partialOf(safePath(path0), q.total));
        return this.json(res, { size: st ? st.size : 0 });
      }
      case 'GET thumb': return this.thumb(res, path0, parseInt(q.s || '256', 10));
      case 'POST mkdir': await this.store.mkdir(safePath(path0)); this.log(`Created folder ${path0}  (${ip})`); return this.json(res, { ok: true });
      case 'POST delete': await this.store.delete(path0); this.log(`Deleted ${path0}  (${ip})`); return this.json(res, { ok: true });
      case 'POST rename': {
        const np = await this.store.rename(path0, safeName(q.name || '')); this.log(`Renamed ${path0} → ${np}  (${ip})`);
        return this.json(res, { ok: true, path: np });
      }
      case 'POST move': case 'POST copy': {
        const copy = route.endsWith('copy');
        let to = safePath(join(split(q.to || '')));
        if (!q.to) throw new NasError(400, 'to missing');
        if (to === path0) throw new NasError(409, "It's already there");
        if (q.conflict === 'rename' && await this.store.stat(to)) to = await this.freeName(to);
        if (copy) await this.store.copy(path0, to, q.overwrite === '1'); else await this.store.move(path0, to, q.overwrite === '1');
        this.log(`${copy ? 'Copied' : 'Moved'} ${path0} → ${to}  (${ip})`);
        return this.json(res, { ok: true, path: to });
      }
      default: return this.json(res, { error: 'Unknown endpoint' }, 404);
    }
  }

  async login(req, res) {
    const ip = this.remote(req);
    if (!this.hasAccount()) {
      const b = await this.body(req);
      if (!this.keyOk(b.key)) return this.json(res, { error: 'Wrong access key' }, 401);
      return this.send(res, 200, JSON.stringify({ ok: true, token: b.key }), 'application/json',
        { 'Set-Cookie': `nask=${b.key}; Path=/; Max-Age=31536000; HttpOnly; SameSite=Lax` });
    }
    if (this.lockedOut(ip)) return this.json(res, { error: 'Too many wrong passwords. Try again in a few minutes.' }, 429);
    let c = this.basic(req);
    if (!c) { const b = await this.body(req); c = [b.user || '', b.pass || '']; }
    if (!this.passwordOk(req, c[0], c[1])) return this.json(res, { error: 'Wrong username or password' }, 401);
    const t = this.newSession();
    this.log(`Signed in: ${c[0]}  (${ip})`);
    return this.send(res, 200, JSON.stringify({ ok: true, token: t, name: this.cfg.name }), 'application/json',
      { 'Set-Cookie': `nask=${t}; Path=/; Max-Age=31536000; HttpOnly; SameSite=Lax` });
  }

  activeClients() { const now = Date.now(); let n = 0; for (const t of this.clients.values()) if (now - t < 120000) n++; return n; }

  async freeName(p) {
    const parts = split(p); const dir = join(parts.slice(0, -1)); const name = parts[parts.length - 1];
    const names = new Set((await this.store.list(dir)).map(e => e.name));
    const st = await this.store.stat(p);
    const dot = st && st.dir ? name.length : (name.lastIndexOf('.') > 0 ? name.lastIndexOf('.') : name.length);
    let i = 1; while (names.has(`${name.slice(0, dot)} (${i})${name.slice(dot)}`)) i++;
    return join([...parts.slice(0, -1), `${name.slice(0, dot)} (${i})${name.slice(dot)}`]);
  }

  // ------------------------------------------------------------ files
  async serveFile(req, res, p, attachment) {
    const e = await this.store.stat(p);
    if (!e) throw new NasError(404, 'Not found');
    if (e.dir) throw new NasError(400, 'Is a folder');
    const etag = `"${e.mtime.toString(16)}-${e.size.toString(16)}"`;
    if (req.headers['if-none-match'] === etag) { res.writeHead(304, { ETag: etag }); return res.end(); }
    const h = { 'Content-Type': e.mime, 'Accept-Ranges': 'bytes', ETag: etag, 'Last-Modified': new Date(e.mtime).toUTCString() };
    if (attachment) h['Content-Disposition'] = "attachment; filename*=UTF-8''" + encodeURIComponent(e.name);
    let start = 0, end = e.size - 1, status = 200;
    const range = req.headers.range;
    const ifRange = req.headers['if-range'];
    const rangeOk = !ifRange || (ifRange.startsWith('"') || ifRange.startsWith('W/') ? ifRange.replace(/^W\//, '') === etag : true);
    if (range && range.startsWith('bytes=') && !range.includes(',') && rangeOk && e.size > 0) {
      const [a, b] = range.slice(6).split('-');
      if (a === '') start = Math.max(0, e.size - parseInt(b || '0', 10));
      else { start = parseInt(a, 10) || 0; if (b) end = Math.min(end, parseInt(b, 10)); }
      if (start >= e.size || start > end) { res.writeHead(416, { 'Content-Range': `bytes */${e.size}` }); return res.end(); }
      status = 206; h['Content-Range'] = `bytes ${start}-${end}/${e.size}`;
    }
    h['Content-Length'] = e.size === 0 ? 0 : end - start + 1;
    res.writeHead(status, h);
    if (req.method === 'HEAD' || e.size === 0) return res.end();
    if (start === 0 && !range) this.log(`Download ${e.name}  (${this.remote(req)})`);
    const rs = fs.createReadStream(this.store.realPath(p), { start, end, highWaterMark: 1 << 20 });
    rs.on('data', c => { this.bytesOut += c.length; });
    await pipeline(rs, res).catch(() => {});
  }

  // Short, fixed-length name for the half-uploaded file: the real name plus a suffix could pass the 255-character
  // file-name limit for long titles.
  partialOf(p, total) { const parts = split(p); return join([...parts.slice(0, -1), `.${sha(parts[parts.length - 1] + '|' + total).slice(0, 24)}${PARTIAL}`]); }

  async ensureSpace(p, need) {
    const [free] = this.store.space(p);
    if (free > 0 && free < need + 16 * 1024 * 1024) throw new NasError(507, 'Not enough space on the NAS');
  }

  async writeBody(req, ws) {
    let got = 0;
    req.on('data', c => { got += c.length; this.bytesIn += c.length; });
    await pipeline(req, ws);
    return got;
  }

  async uploadChunk(req, res, p, q) {
    const total = parseInt(q.total, 10), offset = parseInt(q.offset || '0', 10);
    if (!(total >= 0)) throw new NasError(400, 'total missing');
    const parts = split(p); if (parts.length < 2) throw new NasError(400, 'Choose a folder inside a share');
    const partial = this.partialOf(p, total);
    const st = await this.store.stat(partial); const have = st ? st.size : 0;
    if (offset !== have) return this.json(res, { error: 'offset mismatch', size: have }, 409);
    if (offset === 0) await this.ensureSpace(p, total);
    try { await this.writeBody(req, this.store.createWrite(partial, offset > 0)); } catch {} // an interrupted piece keeps what arrived
    const size = ((await this.store.stat(partial)) || { size: 0 }).size;
    if (size < total) return this.json(res, { ok: true, complete: false, size });
    if (size > total) { await this.store.delete(partial); throw new NasError(400, 'Received more data than expected - upload again'); }
    let name = parts[parts.length - 1];
    if (await this.store.stat(p)) {
      if (q.overwrite !== '0') await this.store.delete(p);
      else name = split(await this.freeName(p)).pop();
    }
    const finalPath = await this.store.rename(partial, name);
    this.log(`Upload ${name}  (${this.remote(req)})`);
    return this.json(res, { ok: true, complete: true, size, path: finalPath }, 201);
  }

  async upload(req, res, p, overwrite) {
    const len = parseInt(req.headers['content-length'] || '-1', 10);
    if (len > 0) await this.ensureSpace(p, len);
    const existed = !!(await this.store.stat(p));
    let target = p;
    if (existed && !overwrite) target = await this.freeName(p);
    let got;
    try { got = await this.writeBody(req, this.store.createWrite(target)); }
    catch (e) { await this.store.delete(target).catch(() => {}); throw e; }
    if (len >= 0 && got !== len) { await this.store.delete(target).catch(() => {}); throw new NasError(400, 'Upload interrupted'); }
    this.log(`Upload ${split(target).pop()}  (${this.remote(req)})`);
    return this.json(res, { ok: true, path: target }, existed && overwrite ? 200 : 201);
  }

  async thumb(res, p, s) {
    const size = Math.max(64, Math.min(1024, s || 256));
    const e = await this.store.stat(p);
    if (!e || e.dir) return this.send(res, 404, '');
    const key = sha(`${p}|${e.size}|${e.mtime}|${size}`);
    const cached = path.join(this.thumbDir, key + '.jpg');
    let data = null;
    try { data = await fsp.readFile(cached); } catch {
      data = await this.o.thumb(this.store.realPath(p), size).catch(() => null);
      if (data) fsp.writeFile(cached, data).catch(() => {});
    }
    if (!data) return this.send(res, 404, '');
    return this.send(res, 200, data, 'image/jpeg', { 'Cache-Control': 'private, max-age=86400' });
  }

  /** Gallery: every folder that directly holds photos/videos = one album. Cached a few minutes. */
  async albums(req, res, root, refresh) {
    const c = this.albumCache.get(root);
    if (c && !refresh && Date.now() - c.at < 180000) return this.json(res, c.json, 200, req);
    const albums = []; const queue = [root]; const started = Date.now(); let dirs = 0, partial = false;
    while (queue.length) {
      if (dirs++ > 40000 || Date.now() - started > 45000) { partial = true; break; }
      const dir = queue.shift();
      let items; try { items = await this.store.list(dir); } catch { continue; }
      let count = 0, videos = 0, cover = null;
      for (const e of items) {
        if (e.name.startsWith('.')) continue;
        if (e.dir) { if (e.name !== 'Windows' && e.name !== 'Program Files' && e.name !== 'Program Files (x86)' && e.name !== 'ProgramData' && e.name !== 'AppData') queue.push(dir === '/' ? '/' + e.name : dir + '/' + e.name); }
        else if (/^(image|video)\//.test(e.mime) && !e.name.endsWith(PARTIAL)) {
          count++; if (e.mime.startsWith('video/')) videos++;
          const better = !cover || (cover.mime.startsWith('video/') && e.mime.startsWith('image/')) ||
            (cover.mime.startsWith('image/') === e.mime.startsWith('image/') && e.mtime > cover.mtime);
          if (better) cover = e;
        }
      }
      if (count && cover) albums.push({ path: dir, name: split(dir).pop() || 'Home', count, videos, mtime: cover.mtime, cover: cover.name, coverSize: cover.size, coverMime: cover.mime });
    }
    const json = { albums, partial };
    this.albumCache.set(root, { at: Date.now(), json });
    return this.json(res, json, 200, req);
  }
}

module.exports = { NasServer };
