// Phone NAS for Windows - main process: connection, sign-in, Wi-Fi hotspot join, transfers.
const { app, BrowserWindow, ipcMain, dialog, shell, session, Menu, Tray, nativeImage, powerSaveBlocker } = require('electron');
const path = require('path');
const fs = require('fs');
const http = require('http');
const https = require('https');
const os = require('os');
const { execFile } = require('child_process');

let win = null;
/** The NAS we're connected to: { info, base, route } - requests to base get the sign-in header added. */
let conn = null;

// ---------------------------------------------------------------- saved NASes & settings
const dataFile = () => path.join(app.getPath('userData'), 'phonenas.json');
function loadData() {
  try { return JSON.parse(fs.readFileSync(dataFile(), 'utf8')); } catch { return { saved: [], downloadDir: '' }; }
}
function saveData(d) { fs.mkdirSync(path.dirname(dataFile()), { recursive: true }); fs.writeFileSync(dataFile(), JSON.stringify(d, null, 1)); }
function downloadDir() {
  const d = loadData().downloadDir || path.join(app.getPath('downloads'), 'PhoneNAS');
  fs.mkdirSync(d, { recursive: true });
  return d;
}
function remember(info) {
  const d = loadData();
  d.saved = (d.saved || []).filter(s => s.id !== info.id);
  d.saved.unshift(info);
  saveData(d);
}

// ---------------------------------------------------------------- HTTP helpers
function request(url, { method = 'GET', headers = {}, body = null, timeout = 30000, auth = true } = {}) {
  return new Promise((resolve, reject) => {
    const u = new URL(url);
    const h = { ...headers };
    if (auth && conn && conn.info.token && url.startsWith(conn.base)) h['Authorization'] = 'Bearer ' + conn.info.token;
    if (body != null && !h['Content-Type']) h['Content-Type'] = 'application/json';
    if (body != null) h['Content-Length'] = Buffer.byteLength(body);
    const lib = u.protocol === 'https:' ? https : http;
    const req = lib.request(u, { method, headers: h, timeout }, res => {
      const chunks = [];
      res.on('data', c => chunks.push(c));
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, text: Buffer.concat(chunks).toString('utf8') }));
    });
    req.on('timeout', () => req.destroy(new Error('Timed out')));
    req.on('error', reject);
    if (body != null) req.write(body);
    req.end();
  });
}
const json = t => { try { return JSON.parse(t); } catch { return {}; } };

class NasError extends Error { constructor(status, msg) { super(msg); this.status = status; } }

async function api(method, endpoint, params = {}, opts = {}) {
  if (!conn) throw new NasError(0, 'Not connected');
  const u = new URL(conn.base + '/api/' + endpoint);
  for (const [k, v] of Object.entries(params)) if (v != null) u.searchParams.set(k, String(v));
  let r;
  try { r = await request(u.toString(), { method, timeout: opts.timeout || 30000 }); }
  catch (e) { throw new NasError(0, 'The NAS is not answering (' + e.message + ')'); }
  const o = json(r.text);
  if (r.status === 401) throw new NasError(401, o.error || 'Sign in required');
  if (r.status >= 400) throw new NasError(r.status, o.error || 'HTTP ' + r.status);
  return o;
}

async function probe(base, id, timeout = 2500) {
  try {
    const r = await request(base + '/api/ping', { timeout, auth: false });
    return r.status === 200 && json(r.text).id === id;
  } catch { return false; }
}
/** Probe all at once, return the first in priority order that answered. */
async function bestReachable(bases, id, timeout = 2500) {
  const ok = await Promise.all(bases.map(b => probe(b, id, timeout)));
  return bases.find((b, i) => ok[i]) || null;
}

// ---------------------------------------------------------------- QR payload
function parseQr(text) {
  const i = (text || '').indexOf('#nas=');
  if (i < 0) return null;
  try {
    let b = text.substring(i + 5).trim().replace(/-/g, '+').replace(/_/g, '/');
    while (b.length % 4) b += '=';
    const o = JSON.parse(Buffer.from(b, 'base64').toString('utf8'));
    const w = o.w || null;
    return {
      name: o.n || 'NAS', id: o.id, token: o.k || '', port: o.p || 8080, lan: o.l || [], relay: o.r || null,
      ssid: w ? w.s : null, pass: w ? (w.p || '') : null, sec: w ? (w.t ?? 1) : 1, hotspotIp: w ? (w.i || null) : null,
      bridge: w ? !!w.b : false, user: o.u || '', band: w ? (w.f || '') : '',
    };
  } catch { return null; }
}

// ---------------------------------------------------------------- Windows Wi-Fi (join the NAS hotspot)
function run(cmd, args, timeout = 20000) {
  return new Promise(resolve => execFile(cmd, args, { timeout, windowsHide: true }, (err, stdout, stderr) =>
    resolve({ ok: !err, out: (stdout || '') + (stderr || '') })));
}
const xmlEsc = s => String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&apos;');

async function currentSsid() {
  const r = await run('netsh', ['wlan', 'show', 'interfaces']);
  const m = r.out.match(/^\s*SSID\s*:\s*(.+)$/m);
  return m ? m[1].trim() : null;
}
async function wifiGateways() {
  const r = await run('powershell', ['-NoProfile', '-Command',
    "Get-NetIPConfiguration | Where-Object { $_.IPv4DefaultGateway -ne $null } | ForEach-Object { $_.IPv4DefaultGateway.NextHop }"]);
  return r.out.split(/\r?\n/).map(s => s.trim()).filter(s => /^\d+\.\d+\.\d+\.\d+$/.test(s));
}

/** Put this PC back on the Wi-Fi it was using before it joined the NAS hotspot. */
async function rejoin(ssid, step) {
  if (!ssid) return;
  step && step('Reconnecting this PC to "' + ssid + '"…');
  await run('netsh', ['wlan', 'connect', 'name=' + ssid]);
  for (let i = 0; i < 12; i++) { await new Promise(r => setTimeout(r, 1000)); if ((await currentSsid()) === ssid) return; }
}
async function leaveHotspot() {
  await restoreProxy();
  if (conn && conn.route === 'hotspot' && conn.prevSsid && conn.prevSsid !== conn.info.ssid) await rejoin(conn.prevSsid);
}

// ---------------------------------------------------------------- internet through the NAS
// The NAS hotspot has no internet of its own, so the NAS runs a small web proxy that goes out over the NAS
// phone's connection (its mobile data or the home Wi-Fi it's on). While this PC is on the NAS hotspot, Windows
// is pointed at it; the previous proxy settings are saved and put back when we leave (even after a crash).
const INET = 'HKCU:/Software/Microsoft/Windows/CurrentVersion/Internet Settings'; // forward slashes survive the trip into PowerShell
const REFRESH = `$sig='[DllImport("wininet.dll")] public static extern bool InternetSetOption(IntPtr h,int o,IntPtr b,int l);';` +
  `$t=Add-Type -MemberDefinition $sig -Name WinInet -Namespace PhoneNas -PassThru;` +
  `[void]$t::InternetSetOption([IntPtr]::Zero,39,[IntPtr]::Zero,0);[void]$t::InternetSetOption([IntPtr]::Zero,37,[IntPtr]::Zero,0)`;
const psq = v => "'" + String(v).replace(/'/g, "''") + "'";
async function setProxy(server) {
  const d = loadData();
  if (!d.proxyBackup) {
    const r = await run('powershell', ['-NoProfile', '-Command',
      `$p=Get-ItemProperty ${psq(INET)}; @{e=$p.ProxyEnable;s=$p.ProxyServer;o=$p.ProxyOverride} | ConvertTo-Json -Compress`]);
    try { d.proxyBackup = JSON.parse(r.out.trim().split(/\r?\n/).pop()); } catch { d.proxyBackup = { e: 0, s: null, o: null }; }
    saveData(d);
  }
  await run('powershell', ['-NoProfile', '-Command',
    `Set-ItemProperty ${psq(INET)} ProxyEnable 1; Set-ItemProperty ${psq(INET)} ProxyServer ${psq(server)};` +
    `Set-ItemProperty ${psq(INET)} ProxyOverride ${psq('<local>;192.168.*;10.*;172.16.*;127.0.0.1')}; ${REFRESH}`]);
}
async function restoreProxy() {
  const d = loadData();
  const b = d.proxyBackup;
  if (!b) return;
  const cmds = [`Set-ItemProperty ${psq(INET)} ProxyEnable ${b.e ? 1 : 0}`];
  cmds.push(b.s ? `Set-ItemProperty ${psq(INET)} ProxyServer ${psq(b.s)}` : `Remove-ItemProperty ${psq(INET)} ProxyServer -ErrorAction SilentlyContinue`);
  cmds.push(b.o ? `Set-ItemProperty ${psq(INET)} ProxyOverride ${psq(b.o)}` : `Remove-ItemProperty ${psq(INET)} ProxyOverride -ErrorAction SilentlyContinue`);
  await run('powershell', ['-NoProfile', '-Command', cmds.join('; ') + '; ' + REFRESH]);
  delete d.proxyBackup; saveData(d);
}
/** On the NAS hotspot: use the NAS phone's internet (if the NAS offers it and the user didn't turn it off). */
async function applyInternet(step) {
  if (!conn) return;
  if (conn.route !== 'hotspot' || loadData().internetViaNas === false) { await restoreProxy(); return; }
  let ping = {};
  try { ping = json((await request(conn.base + '/api/ping', { auth: false, timeout: 3000 })).text); } catch {}
  if (!ping.proxy) { await restoreProxy(); return; }
  const host = new URL(conn.base).hostname;
  step && step('Using the NAS phone\'s internet while connected to its Wi-Fi');
  await setProxy(`${host}:${ping.proxy}`);
}

async function joinHotspot(info, step) {
  const auth = info.sec === 0 ? ['open', 'none'] : info.sec === 2 ? ['WPA3SAE', 'AES'] : ['WPA2PSK', 'AES'];
  const key = info.sec === 0 ? '' :
    `<sharedKey><keyType>passPhrase</keyType><protected>false</protected><keyMaterial>${xmlEsc(info.pass)}</keyMaterial></sharedKey>`;
  const xml = `<?xml version="1.0"?>
<WLANProfile xmlns="http://www.microsoft.com/networking/WLAN/profile/v1">
 <name>${xmlEsc(info.ssid)}</name>
 <SSIDConfig><SSID><name>${xmlEsc(info.ssid)}</name></SSID></SSIDConfig>
 <connectionType>ESS</connectionType><connectionMode>manual</connectionMode>
 <MSM><security><authEncryption><authentication>${auth[0]}</authentication><encryption>${auth[1]}</encryption><useOneX>false</useOneX></authEncryption>${key}</security></MSM>
</WLANProfile>`;
  const f = path.join(os.tmpdir(), 'phonenas-wifi.xml');
  fs.writeFileSync(f, xml);
  step(`Joining the NAS Wi-Fi "${info.ssid}"…`);
  const add = await run('netsh', ['wlan', 'add', 'profile', 'filename=' + f, 'user=current']);
  try { fs.unlinkSync(f); } catch {}
  if (!add.ok) return { error: 'Windows could not add the Wi-Fi profile: ' + add.out.trim() };
  const c = await run('netsh', ['wlan', 'connect', 'name=' + info.ssid, 'ssid=' + info.ssid]);
  if (!c.ok) {
    const hint = /location/i.test(c.out) ? ' (turn on Location in Windows Settings → Privacy → Location, then try again)' : '';
    return { error: 'Windows could not join "' + info.ssid + '": ' + c.out.trim() + hint };
  }
  // Wait for the connection and look for the NAS (the hotspot's gateway is the NAS).
  for (let i = 0; i < 20; i++) {
    await new Promise(r => setTimeout(r, 1500));
    const targets = [...new Set([...(await wifiGateways()), info.hotspotIp, ...info.lan].filter(Boolean))];
    const found = await bestReachable(targets.map(t => `http://${t}:${info.port}`), info.id, 2000);
    if (found) return { base: found };
    if (i === 4) step('Connected to the Wi-Fi - looking for the NAS…');
  }
  return { error: `Joined "${info.ssid}" but the NAS didn't answer` };
}

// ---------------------------------------------------------------- connect
const fast = b => /5 GHz|6 GHz/.test(b || '');
const preferDirect = () => loadData().preferDirect === true;

async function connect(info, only, step) {
  const problems = [];
  const want = r => !only || only === r;
  if (want('lan') && info.lan.length) {
    step('Looking for the NAS on this network…');
    const ips = info.bridge && info.hotspotIp ? [info.hotspotIp, ...info.lan.filter(x => x !== info.hotspotIp)] : info.lan;
    const found = await bestReachable(ips.map(ip => `http://${ip}:${info.port}`), info.id);
    if (found) {
      // Same Wi-Fi - but if the NAS phone sits on the router's slow 2.4 GHz band while its own hotspot runs on
      // 5 GHz, going straight to that hotspot is several times faster.
      if (!only && preferDirect() && info.ssid && !info.bridge) {
        let ping = {};
        try { ping = json((await request(found + '/api/ping', { auth: false, timeout: 3000 })).text); } catch {}
        if (ping.wifiBand === '2.4 GHz' && fast(ping.hotspotBand || info.band)) {
          step("The NAS is on the router's slow 2.4 GHz band - switching this PC to the NAS's own 5 GHz hotspot…");
          const prev = await currentSsid();
          const r = await joinHotspot(info, step);
          if (r.base) return { base: r.base, route: 'hotspot', prevSsid: prev };
          step("The 5 GHz hotspot didn't work (" + r.error + ") - using the home network");
          if (prev) await rejoin(prev, step);
          const back = await bestReachable(ips.map(ip => `http://${ip}:${info.port}`), info.id, 5000);
          if (back) return { base: back, route: 'lan' };
        }
      }
      return { base: found, route: 'lan' };
    }
    problems.push('Not on the same network as the NAS');
  }
  const tryHotspot = async () => {
    const r = await joinHotspot(info, step);
    if (r.base) return { base: r.base, route: 'hotspot' };
    problems.push(r.error);
    return null;
  };
  const tryHotspot2 = async () => { const prev = await currentSsid(); const r = await tryHotspot(); if (r) r.prevSsid = prev; return r; };
  if (info.bridge && info.ssid && want('hotspot')) { const r = await tryHotspot2(); if (r) return r; }
  if (info.relay && want('relay')) {
    step('Trying the internet relay…');
    const rb = `${info.relay}/n/${info.id}`;
    if (await probe(rb, info.id, 12000)) return { base: rb, route: 'relay' };
    problems.push('Internet relay unreachable');
  }
  if (!info.bridge && info.ssid && want('hotspot')) { const r = await tryHotspot2(); if (r) return r; }
  throw new Error('Couldn\'t reach ' + info.name + ':\n• ' + problems.join('\n• '));
}

ipcMain.handle('parseQr', (_e, text) => parseQr(text));
ipcMain.handle('saved', () => loadData().saved || []);
ipcMain.handle('forget', (_e, id) => { const d = loadData(); d.saved = (d.saved || []).filter(s => s.id !== id); saveData(d); });
ipcMain.handle('connect', async (e, info, only) => {
  const step = s => e.sender.send('connect-step', s);
  const prevConn = conn;
  const r = await connect(info, only, step);
  // switching routes while on the hotspot: remember the original home Wi-Fi
  const prevSsid = r.prevSsid && r.prevSsid !== info.ssid ? r.prevSsid : (prevConn && prevConn.info.id === info.id ? prevConn.prevSsid : null);
  conn = { info, base: r.base, route: r.route, prevSsid };
  remember(info);
  await applyInternet(step);
  // Is the saved token still good?
  let signedIn = !!info.token;
  if (signedIn) { try { await api('GET', 'info'); } catch (err) { if (err.status === 401) signedIn = false; else throw err; } }
  return { base: r.base, route: r.route, signedIn, prevSsid: conn.prevSsid };
});
ipcMain.handle('signIn', async (_e, user, pass) => {
  const r = await request(conn.base + '/api/login', { method: 'POST', body: JSON.stringify({ user, pass }), auth: false });
  const o = json(r.text);
  if (r.status !== 200) throw new Error(o.error || 'Sign-in failed');
  conn.info.token = o.token; conn.info.user = user;
  remember(conn.info);
  return true;
});
ipcMain.handle('disconnect', async () => { await leaveHotspot(); conn = null; });
/** Route switcher: 'lan' = home network (keeps internet), 'hotspot' = straight to the NAS's own Wi-Fi. */
ipcMain.handle('switchRoute', async (e, route) => {
  if (!conn) return null;
  const step = s => e.sender.send('connect-step', s);
  const info = conn.info;
  if (route === 'lan' && conn.route === 'hotspot' && conn.prevSsid) { await rejoin(conn.prevSsid, step); conn.prevSsid = null; }
  const prevSsid = conn.prevSsid || (route === 'hotspot' ? await currentSsid() : null);
  const r = await connect(info, route, step);
  conn = { info, base: r.base, route: r.route, prevSsid: r.route === 'hotspot' ? (prevSsid !== info.ssid ? prevSsid : null) : null };
  await applyInternet(step);
  return { base: r.base, route: r.route, prevSsid: conn.prevSsid };
});
ipcMain.handle('getPref', (_e, k) => loadData()[k]);
ipcMain.handle('setPref', (_e, k, v) => { const d = loadData(); d[k] = v; saveData(d); });
ipcMain.handle('api', async (_e, method, endpoint, params, opts) => {
  try { return { ok: true, data: await api(method, endpoint, params, opts) }; }
  catch (err) { return { ok: false, status: err.status || 0, error: err.message }; }
});
ipcMain.handle('conn', () => conn && { base: conn.base, route: conn.route, info: conn.info });
ipcMain.handle('fileUrl', (_e, p) => conn && `${conn.base}/api/file?path=${encodeURIComponent(p)}`);
ipcMain.handle('thumbUrl', (_e, p, s) => conn && `${conn.base}/api/thumb?path=${encodeURIComponent(p)}&s=${s || 256}`);
/** Link other apps (VLC...) can play; the sign-in rides in the path like on the phone. */
function streamUrl(p) {
  const parts = p.split('/').filter(Boolean).map(encodeURIComponent).join('/');
  return `${conn.base}/s/${encodeURIComponent(conn.info.token)}/${parts}`;
}
ipcMain.handle('openExternal', async (_e, p, mime) => {
  const url = streamUrl(p);
  // Videos: VLC if it's installed (plays everything and seeks instantly), otherwise the default browser.
  if (mime && (mime.startsWith('video/') || mime.startsWith('audio/'))) {
    const vlc = ['C:\\Program Files\\VideoLAN\\VLC\\vlc.exe', 'C:\\Program Files (x86)\\VideoLAN\\VLC\\vlc.exe'].find(f => fs.existsSync(f));
    if (vlc) { execFile(vlc, [url], { windowsHide: false }); return 'vlc'; }
  }
  await shell.openExternal(url);
  return 'browser';
});
ipcMain.handle('downloadDir', () => downloadDir());
ipcMain.handle('chooseDownloadDir', async () => {
  const r = await dialog.showOpenDialog(win, { properties: ['openDirectory', 'createDirectory'], defaultPath: downloadDir() });
  if (r.canceled || !r.filePaths[0]) return null;
  const d = loadData(); d.downloadDir = r.filePaths[0]; saveData(d);
  return r.filePaths[0];
});
ipcMain.handle('openDownloads', () => shell.openPath(downloadDir()));
ipcMain.handle('pickUpload', async (_e, folders) => {
  const r = await dialog.showOpenDialog(win, { properties: folders ? ['openDirectory', 'multiSelections'] : ['openFile', 'multiSelections'] });
  return r.canceled ? [] : r.filePaths;
});

// ---------------------------------------------------------------- transfers (one job at a time, resumable)
const CHUNK = 8 * 1024 * 1024;
let jobs = [];
let nextId = 1;
let working = false;

function publish() {
  if (!win) return;
  win.webContents.send('transfers', jobs.map(j => ({
    id: j.id, upload: j.upload, move: j.move, title: j.title, state: j.state, error: j.error, detail: j.detail,
    total: j.files.reduce((a, f) => a + Math.max(f.size, 0), 0),
    done: j.files.reduce((a, f) => a + (f.state === 'done' || f.state === 'skipped' ? Math.max(f.size, 0) : f.done), 0),
    speed: j.speed || 0,
    files: j.files.slice(0, 300).map(f => ({ key: f.key, name: f.name, size: f.size, done: f.done, state: f.state, error: f.error })),
    fileCount: j.files.length, doneCount: j.files.filter(f => f.state === 'done').length,
  })));
}
let lastPub = 0;
function tick(j, bytes) {
  const now = Date.now();
  j._b = (j._b || 0) + bytes;
  if (!j._t) j._t = now;
  if (now - j._t >= 1000) { j.speed = Math.round(j._b * 1000 / (now - j._t)); j._b = 0; j._t = now; }
  if (now - lastPub > 250) { lastPub = now; publish(); }
}

class Stop extends Error {}
const joinPath = (dir, name) => (dir === '/' ? '' : dir) + '/' + name;

function kick() {
  if (working) return;
  working = true;
  (async () => {
    try {
      for (;;) {
        const j = jobs.find(x => x.state === 'queued');
        if (!j) break;
        await runJob(j);
        publish();
      }
    } finally { working = false; publish(); }
  })();
}

async function waitForNas(j) {
  j.state = 'waiting'; publish();
  while (!j.paused && !j.cancelled) {
    if (conn && await probe(conn.base, conn.info.id, 3000)) { j.state = 'running'; publish(); return true; }
    await new Promise(r => setTimeout(r, 3000));
  }
  return false;
}

async function runJob(j) {
  j.state = 'running'; j.error = null; publish();
  if (j.prepare) {
    try { await j.prepare(j); j.prepare = null; }
    catch (e) { if (j.cancelled) { j.state = 'cancelled'; return; } j.state = 'failed'; j.error = e.message; return; }
  }
  for (;;) {
    const f = j.files.find(x => x.state === 'active') || j.files.find(x => x.state === 'pending');
    if (!f) break;
    for (;;) {
      if (j.cancelled) { j.state = 'cancelled'; return; }
      if (j.paused) { j.state = 'paused'; return; }
      if (f.state === 'skipped') break;
      f.state = 'active'; f.skip = false; j.detail = f.name; publish();
      try {
        if (j.upload) await uploadFile(j, f); else await downloadFile(j, f);
        f.state = 'done';
        if (j.move) await removeOriginal(j, f);
        break;
      } catch (e) {
        if (e instanceof Stop) { if (f.skip) { f.state = 'skipped'; break; } continue; }
        if (e.status && e.status >= 400 && e.status !== 409) { f.state = 'failed'; f.error = e.message; break; }
        if (!(await waitForNas(j))) { j.state = j.cancelled ? 'cancelled' : 'paused'; return; }
      }
    }
  }
  const failed = j.files.filter(f => f.state === 'failed').length;
  j.state = failed ? 'failed' : 'done';
  j.error = failed ? `${failed} of ${j.files.length} failed` : null;
  j.detail = '';
  if (j.move && !failed && j.upload) for (const d of (j.emptiedDirs || [])) { try { fs.rmdirSync(d); } catch {} }
  if (j.upload && win) win.webContents.send('refresh');
}

async function removeOriginal(j, f) {
  try {
    if (j.upload) fs.unlinkSync(f.local);
    else await api('POST', 'delete', { path: f.remote });
  } catch (e) { f.error = 'Copied, but couldn\'t delete the original'; }
}

/** Download with resume: data goes into "name.part" next to the target, continued with a Range request. */
function downloadFile(j, f) {
  return new Promise((resolve, reject) => {
    fs.mkdirSync(path.dirname(f.local), { recursive: true });
    const part = f.local + '.part';
    let have = 0;
    try { have = fs.statSync(part).size; } catch {}
    if (f.size >= 0 && have > f.size) { fs.unlinkSync(part); have = 0; }
    const u = new URL(`${conn.base}/api/file`); u.searchParams.set('path', f.remote);
    const headers = { Authorization: 'Bearer ' + conn.info.token };
    if (have > 0) headers.Range = `bytes=${have}-`;
    const req = (u.protocol === 'https:' ? https : http).get(u, { headers, timeout: 60000 }, res => {
      if (res.statusCode === 401) { res.resume(); const e = new Error('Sign in again'); e.status = 401; return reject(e); }
      if (res.statusCode === 416) { res.resume(); fs.unlinkSync(part); return reject(new Stop()); } // restart cleanly
      if (res.statusCode >= 400) { res.resume(); const e = new Error('HTTP ' + res.statusCode); e.status = res.statusCode; return reject(e); }
      const append = res.statusCode === 206;
      if (!append) have = 0;
      f.done = have;
      const out = fs.createWriteStream(part, { flags: append ? 'a' : 'w' });
      j.abort = () => { req.destroy(new Stop()); };
      res.on('data', c => { f.done += c.length; tick(j, c.length); });
      res.on('error', err => { out.destroy(); reject(err); });
      out.on('error', err => { req.destroy(); reject(err); });
      res.pipe(out);
      out.on('finish', () => {
        j.abort = null;
        if (j.paused || j.cancelled || f.skip) return reject(new Stop());
        const size = fs.statSync(part).size;
        if (f.size >= 0 && size < f.size) return reject(new Error('Connection dropped'));
        let target = f.local;
        if (fs.existsSync(target)) {
          const ext = path.extname(target), base = target.slice(0, target.length - ext.length);
          let i = 1; while (fs.existsSync(`${base} (${i})${ext}`)) i++;
          target = `${base} (${i})${ext}`;
        }
        fs.renameSync(part, target);
        f.local = target;
        resolve();
      });
    });
    req.on('timeout', () => req.destroy(new Error('Timed out')));
    req.on('error', err => {
      j.abort = null;
      if (err instanceof Stop || j.paused || j.cancelled || f.skip) {
        if (j.cancelled || f.skip) { try { fs.unlinkSync(part); } catch {} }
        return reject(new Stop());
      }
      reject(err);
    });
    j.abort = () => req.destroy(new Stop());
  });
}

/** Resumable upload in 8 MB pieces (the NAS keeps a hidden partial file and tells us where to continue). */
async function uploadFile(j, f) {
  const size = f.size;
  let offset = 0;
  const partial = await api('GET', 'partial', { path: f.remote, total: size });
  offset = partial.size || 0;
  f.done = offset;
  if (size === 0) {
    await putPiece(j, f, 0, 0);
    return;
  }
  while (offset < size) {
    if (j.paused || j.cancelled || f.skip) throw new Stop();
    const len = Math.min(CHUNK, size - offset);
    const r = await putPiece(j, f, offset, len);
    if (r.status === 409) { offset = json(r.text).size || 0; f.done = offset; continue; }
    if (r.status >= 400) { const o = json(r.text); const e = new Error(o.error || 'HTTP ' + r.status); e.status = r.status; throw e; }
    const o = json(r.text);
    offset = o.size != null ? o.size : offset + len;
    f.done = offset;
    if (o.complete) break;
  }
}

function putPiece(j, f, offset, len) {
  return new Promise((resolve, reject) => {
    const u = new URL(`${conn.base}/api/file`);
    u.searchParams.set('path', f.remote); u.searchParams.set('total', f.size); u.searchParams.set('offset', offset); u.searchParams.set('overwrite', '0');
    const req = (u.protocol === 'https:' ? https : http).request(u, {
      method: 'PUT', timeout: 120000,
      headers: { Authorization: 'Bearer ' + conn.info.token, 'Content-Length': len, 'Content-Type': 'application/octet-stream' },
    }, res => {
      const chunks = [];
      res.on('data', c => chunks.push(c));
      res.on('end', () => { j.abort = null; resolve({ status: res.statusCode, text: Buffer.concat(chunks).toString('utf8') }); });
    });
    j.abort = () => req.destroy(new Stop());
    req.on('timeout', () => req.destroy(new Error('Timed out')));
    req.on('error', err => { j.abort = null; reject(err instanceof Stop || j.paused || j.cancelled || f.skip ? new Stop() : err); });
    if (len === 0) return req.end();
    const base = f.done;
    const rs = fs.createReadStream(f.local, { start: offset, end: offset + len - 1, highWaterMark: 256 * 1024 });
    rs.on('data', c => { f.done = base + (rs.bytesRead || 0); tick(j, c.length); });
    rs.on('error', err => { req.destroy(); reject(err); });
    rs.pipe(req);
  });
}

function walk(dir, rel, out, dirs) {
  dirs.push({ rel, abs: dir });
  for (const n of fs.readdirSync(dir)) {
    const abs = path.join(dir, n);
    let st; try { st = fs.statSync(abs); } catch { continue; }
    if (st.isDirectory()) walk(abs, rel + '/' + n, out, dirs);
    else out.push({ rel: rel + '/' + n, abs, size: st.size });
  }
}

ipcMain.handle('upload', (_e, dir, paths, move) => {
  paths = (paths || []).filter(p => fs.existsSync(p));
  if (!paths.length) return;
  const folders = paths.filter(p => fs.statSync(p).isDirectory()).length;
  const title = paths.length === 1 ? path.basename(paths[0]) : folders === paths.length ? `${folders} folders` : folders === 0 ? `${paths.length} files` : `${folders} folders, ${paths.length - folders} files`;
  const j = { id: nextId++, upload: true, move: !!move, title, state: 'queued', files: [] };
  j.prepare = async job => {
    job.detail = 'Reading folders…'; publish();
    const files = [], dirs = [];
    for (const p of paths) {
      const st = fs.statSync(p);
      if (st.isDirectory()) walk(p, path.basename(p), files, dirs);
      else files.push({ rel: path.basename(p), abs: p, size: st.size });
    }
    for (const d of dirs) {
      try { await api('POST', 'mkdir', { path: joinPath(dir, d.rel) }); } catch (e) { if (e.status !== 405) throw e; }
    }
    job.files = files.map((f, i) => ({ key: i + 1, name: f.rel, size: f.size, done: 0, state: 'pending', local: f.abs, remote: joinPath(dir, f.rel) }));
    job.emptiedDirs = dirs.map(d => d.abs).sort((a, b) => b.length - a.length);
  };
  jobs.push(j); publish(); kick();
});

ipcMain.handle('download', (_e, dir, entries, move) => {
  if (!entries.length) return;
  const root = downloadDir();
  const j = { id: nextId++, upload: false, move: !!move, title: entries.length === 1 ? entries[0].name : `${entries.length} items`, state: 'queued', files: [] };
  j.prepare = async job => {
    let key = 1;
    const expand = async (remote, local, e) => {
      if (job.cancelled) throw new Stop();
      if (!e.dir) { job.files.push({ key: key++, name: e.name, size: e.size, done: 0, state: 'pending', remote, local: path.join(local, e.name) }); return; }
      job.detail = 'Listing ' + e.name + '…'; publish();
      const r = await api('GET', 'list', { path: remote });
      for (const c of r.items) await expand(remote + '/' + c.name, path.join(local, e.name), c);
    };
    for (const e of entries) await expand(joinPath(dir, e.name), root, e);
  };
  jobs.push(j); publish(); kick();
});

const findJob = id => jobs.find(j => j.id === id);
ipcMain.handle('tPause', (_e, id) => { const j = findJob(id); if (!j) return; j.paused = true; if (j.state === 'queued') j.state = 'paused'; j.abort && j.abort(); publish(); });
ipcMain.handle('tResume', (_e, id) => {
  const j = findJob(id); if (!j) return;
  j.paused = false;
  if (['paused', 'failed'].includes(j.state)) { j.files.filter(f => f.state === 'failed').forEach(f => { f.state = 'pending'; f.error = null; }); j.state = 'queued'; j.error = null; }
  publish(); kick();
});
ipcMain.handle('tCancel', (_e, id) => {
  const j = findJob(id); if (!j) return;
  j.cancelled = true; j.abort && j.abort();
  if (['queued', 'paused', 'failed'].includes(j.state)) j.state = 'cancelled';
  if (!j.upload) j.files.filter(f => f.state !== 'done').forEach(f => { try { fs.unlinkSync(f.local + '.part'); } catch {} });
  publish();
});
ipcMain.handle('tSkip', (_e, id, key) => {
  const j = findJob(id); const f = j && j.files.find(x => x.key === key); if (!f) return;
  if (f.state === 'pending') f.state = 'skipped';
  if (f.state === 'active') { f.skip = true; j.abort && j.abort(); }
  publish();
});
ipcMain.handle('tRestore', (_e, id, key) => {
  const j = findJob(id); const f = j && j.files.find(x => x.key === key); if (!f) return;
  if (!['skipped', 'failed'].includes(f.state)) return;
  if (j.state === 'cancelled') { j.files.filter(x => ['pending', 'active'].includes(x.state)).forEach(x => { x.state = 'skipped'; }); j.cancelled = false; }
  f.state = 'pending'; f.skip = false; f.error = null; f.done = 0;
  if (['done', 'failed', 'cancelled'].includes(j.state)) { j.state = 'queued'; j.error = null; j.paused = false; }
  publish(); kick();
});
ipcMain.handle('tClear', () => { jobs = jobs.filter(j => !['done', 'failed', 'cancelled'].includes(j.state)); publish(); });
ipcMain.handle('showFile', (_e, p) => shell.showItemInFolder(p));

// ---------------------------------------------------------------- NAS mode: this PC is the NAS
const { NasServer } = require('./nas/server');
let nasSrv = null;
let tray = null;
let awake = null; // powerSaveBlocker id while serving
function nasServer() {
  if (!nasSrv) nasSrv = new NasServer({
    dataDir: app.getPath('userData'), version: app.getVersion(),
    // Windows makes thumbnails for pictures AND videos (the same ones Explorer shows)
    thumb: async (file, size) => {
      const img = await nativeImage.createThumbnailFromPath(file, { width: size, height: size });
      return img.isEmpty() ? null : img.toJPEG(80);
    },
    log: line => win && win.webContents.send('nas-log', line),
  });
  return nasSrv;
}
function nasUpdated() {
  const on = nasSrv && nasSrv.running();
  if (on && awake == null) awake = powerSaveBlocker.start('prevent-app-suspension'); // the PC mustn't sleep while serving
  if (!on && awake != null) { powerSaveBlocker.stop(awake); awake = null; }
  if (on && !tray) {
    tray = new Tray(nativeImage.createFromPath(path.join(__dirname, 'ui', 'icon.png')).resize({ width: 16, height: 16 }));
    tray.setToolTip('Phone NAS - this PC is sharing files');
    tray.setContextMenu(Menu.buildFromTemplate([
      { label: 'Open Phone NAS', click: () => { if (win) { win.show(); win.focus(); } else createWindow(); } },
      { label: 'Stop the NAS and quit', click: async () => { await nasSrv.stop(); nasUpdated(); app.quit(); } },
    ]));
    tray.on('click', () => { if (win) { win.show(); win.focus(); } else createWindow(); });
  }
  if (!on && tray) { tray.destroy(); tray = null; }
  win && win.webContents.send('nas-changed');
}
async function listDisks() {
  // Every drive letter with its name and size (USB hard disks included)
  const r = await new Promise(res => execFile('powershell', ['-NoProfile', '-Command',
    'Get-Volume | Where-Object DriveLetter | Select-Object DriveLetter,FileSystemLabel,Size,SizeRemaining,DriveType | ConvertTo-Json -Compress'],
  { windowsHide: true, timeout: 15000 }, (e, out) => res(e ? '' : out)));
  let arr = []; try { arr = JSON.parse(r || '[]'); } catch {}
  if (!Array.isArray(arr)) arr = [arr];
  return arr.map(v => ({ dir: v.DriveLetter + ':\\', letter: v.DriveLetter, label: v.FileSystemLabel || '', size: v.Size, free: v.SizeRemaining, type: v.DriveType }))
    .sort((a, b) => a.letter.localeCompare(b.letter));
}
ipcMain.handle('nasState', async () => {
  const n = nasServer();
  const QR = require('qrcode');
  const [free, total] = n.store.space();
  return {
    running: n.running(), name: n.cfg.name, port: n.cfg.port, shares: n.cfg.shares, label: n.store.label(),
    mirror: n.cfg.mirror ? n.store.mirrorStatus() : null, rebuilding: n.store.rebuilding,
    account: n.hasAccount() ? n.cfg.account.user : null, skipped: n.cfg.loginSkipped, key: n.hasAccount() ? null : n.cfg.token,
    ips: n.lanIps(), devices: n.activeClients(), free, total, log: n.logLines.slice(0, 60),
    qr: n.running() ? await QR.toDataURL(n.qrText(), { margin: 1, width: 480, errorCorrectionLevel: 'Q', color: { dark: '#0A1A3FFF', light: '#FFFFFFFF' } }) : null, link: n.qrText(),
    browser: `http://${n.lanIps()[0] || 'localhost'}:${n.cfg.port}/`,
    autostart: process.windowsStore ? /^Enabled/.test(await storeStartupState()) : !!loadData().nasAutostart,
  };
});
ipcMain.handle('nasStart', async () => {
  const n = nasServer();
  if (!n.cfg.shares.length && !n.cfg.mirror) throw new Error('Add a folder or drive to share first');
  await n.start(); nasUpdated();
});
ipcMain.handle('nasStop', async () => { await nasServer().stop(); nasUpdated(); });
ipcMain.handle('nasAddShare', async (_e, dir) => {
  const n = nasServer();
  if (!dir) {
    const r = await dialog.showOpenDialog(win, { title: 'Share a folder or drive', properties: ['openDirectory'] });
    if (r.canceled || !r.filePaths[0]) return;
    dir = r.filePaths[0];
  }
  let name = path.basename(dir) || dir.replace(/[:\\]/g, '');
  if (path.parse(path.resolve(dir)).root === path.resolve(dir)) { // a whole drive
    const d = (await listDisks()).find(x => x.dir.toUpperCase() === path.resolve(dir).toUpperCase());
    name = (d && d.label ? `${d.label} (${d.letter})` : `Drive ${dir.replace(/[:\\]/g, '')}`);
  }
  name = name.replace(/[\\/]/g, '-');
  let base = name, i = 2;
  while (n.cfg.shares.some(s => s.name === name) || name === 'Mirror') name = `${base} ${i++}`;
  n.cfg.shares.push({ name, dir: path.resolve(dir) }); n.save();
  n.log(`Sharing ${dir} as "${name}"`);
  nasUpdated();
});
ipcMain.handle('nasRemoveShare', (_e, name) => { const n = nasServer(); n.cfg.shares = n.cfg.shares.filter(s => s.name !== name); n.save(); nasUpdated(); });
ipcMain.handle('nasSetName', (_e, name) => { const n = nasServer(); n.cfg.name = String(name || '').trim() || n.cfg.name; n.save(); nasUpdated(); });
ipcMain.handle('nasSetAccount', (_e, user, pass) => {
  if (!user || String(pass || '').length < 8) throw new Error('Use a username and a password of at least 8 characters');
  nasServer().setAccount(user, pass); nasUpdated();
});
ipcMain.handle('nasDisks', () => listDisks());
ipcMain.handle('nasCreateMirror', (_e, dirs) => {
  const n = nasServer();
  if (!dirs || dirs.length < 2) throw new Error('Choose at least two disks');
  const roots = dirs.map(d => path.parse(path.resolve(d)).root.toUpperCase());
  if (new Set(roots).size !== roots.length) throw new Error('Choose different disks - a mirror on one disk protects nothing');
  n.store.createMirror(dirs); n.cfg.mirror = { members: dirs.map(d => path.resolve(d)) }; n.save();
  n.log(`Mirror created on ${dirs.join(' + ')} - every file is kept on all of them`);
  setTimeout(() => n.store.checkMirror().catch(() => {}), 500);
  nasUpdated();
});
ipcMain.handle('nasRemoveMirror', () => { const n = nasServer(); n.cfg.mirror = null; n.save(); n.log('Mirror turned off (the files stay in PhoneNAS-Mirror on each disk)'); nasUpdated(); });
ipcMain.handle('nasSetAutostart', async (_e, on) => {
  const d = loadData(); d.nasAutostart = !!on; saveData(d);
  if (!process.windowsStore) { app.setLoginItemSettings({ openAtLogin: !!on, args: ['--nas-hidden'] }); return; }
  // Microsoft Store version: login items don't work in a Store package; it has its own startup task instead
  const state = await storeStartup(on ? 'enable' : 'disable');
  startupCache = { at: Date.now(), state };
  if (on && !/^Enabled/.test(state)) {
    // Turned off in Task Manager / Settings earlier: only the user can turn it back on there
    shell.openExternal('ms-settings:startupapps');
    throw new Error('Windows needs you to turn on "Phone NAS (share files)" in Settings > Apps > Startup');
  }
});

// The Store package's "PhoneNasStartup" task (see build/appxmanifest.xml): read or switch it through the WinRT
// StartupTask API. PowerShell started by this app runs inside the package, so it sees the task.
function storeStartup(action) {
  const ps = `
Add-Type -AssemblyName System.Runtime.WindowsRuntime
$asTask = [System.WindowsRuntimeSystemExtensions].GetMethods() | Where-Object { $_.Name -eq 'AsTask' -and $_.GetParameters().Count -eq 1 -and $_.GetParameters()[0].ParameterType.Name -eq 'IAsyncOperation\`1' } | Select-Object -First 1
function Await($op, [Type]$t) { $k = $asTask.MakeGenericMethod($t).Invoke($null, @($op)); $k.Wait(-1) | Out-Null; $k.Result }
$null = [Windows.ApplicationModel.StartupTask, Windows.ApplicationModel, ContentType = WindowsRuntime]
$task = Await ([Windows.ApplicationModel.StartupTask]::GetAsync('PhoneNasStartup')) ([Windows.ApplicationModel.StartupTask])
if ('${action}' -eq 'enable') { Await ($task.RequestEnableAsync()) ([Windows.ApplicationModel.StartupTaskState]) }
elseif ('${action}' -eq 'disable') { $task.Disable(); $task.State }
else { $task.State }`;
  return new Promise(res => execFile('powershell', ['-NoProfile', '-NonInteractive', '-Command', ps], { windowsHide: true, timeout: 20000 },
    (e, out) => res(e ? 'Unknown' : String(out).trim())));
}
// nasState is asked often and PowerShell takes ~1 s to start: remember the state for a minute
let startupCache = null;
async function storeStartupState() {
  if (!startupCache || Date.now() - startupCache.at > 60000) startupCache = { at: Date.now(), state: await storeStartup('state') };
  return startupCache.state;
}

// ---------------------------------------------------------------- window
function createWindow() {
  win = new BrowserWindow({
    width: 1280, height: 820, minWidth: 760, minHeight: 520,
    title: 'Phone NAS', backgroundColor: '#101418', autoHideMenuBar: true,
    icon: path.join(__dirname, '..', 'build', 'icon.png'),
    webPreferences: { preload: path.join(__dirname, 'preload.js'), contextIsolation: true, nodeIntegration: false, sandbox: false },
  });
  Menu.setApplicationMenu(null);
  win.loadFile(path.join(__dirname, 'ui', 'index.html'));
  win.on('closed', () => { win = null; });
}

// One copy only: opening the app again (e.g. while it runs in the tray) just shows the window.
if (!app.requestSingleInstanceLock()) app.exit(0);
app.on('second-instance', () => {
  if (!app.isReady()) return;
  if (win) { if (win.isMinimized()) win.restore(); win.show(); win.focus(); } else createWindow();
});

const hiddenStart = process.argv.includes('--nas-hidden');
// Store version: its startup task can't pass --nas-hidden, so a launch within 3 minutes of signing in to Windows
// (Explorer's start time), with "start with Windows" on, counts as started with Windows.
function storeLaunchedAtSignIn() {
  if (!process.windowsStore || !loadData().nasAutostart) return Promise.resolve(false);
  const ps = '$e = Get-Process explorer -ErrorAction SilentlyContinue | Sort-Object StartTime | Select-Object -First 1; if ($e) { [int]((Get-Date) - $e.StartTime).TotalSeconds } else { -1 }';
  return new Promise(res => execFile('powershell', ['-NoProfile', '-NonInteractive', '-Command', ps], { windowsHide: true, timeout: 15000 },
    (e, out) => { const s = parseInt(String(out).trim(), 10); res(!e && s >= 0 && s < 180); }));
}
app.whenReady().then(async () => {
  // Pictures, thumbnails and videos load straight from the NAS: add the sign-in header to those requests.
  session.defaultSession.webRequest.onBeforeSendHeaders((details, cb) => {
    const h = details.requestHeaders;
    if (conn && conn.info.token && details.url.startsWith(conn.base + '/api/')) h['Authorization'] = 'Bearer ' + conn.info.token;
    cb({ requestHeaders: h });
  });
  // Webcam for scanning the QR code.
  session.defaultSession.setPermissionRequestHandler((_wc, perm, cb) => cb(perm === 'media'));
  // Started with Windows: run the NAS quietly in the tray (Store version: the startup task is only on when wanted)
  if ((hiddenStart && loadData().nasAutostart) || await storeLaunchedAtSignIn()) nasServer().start().then(nasUpdated).catch(() => createWindow());
  else createWindow();
  // Left over from a crash while on the NAS hotspot? Put the PC's normal internet settings back.
  if (loadData().proxyBackup) restoreProxy();
});
// Closing the app while on the NAS hotspot: put the PC back on its normal Wi-Fi.
let quitting = false;
app.on('before-quit', ev => {
  if (quitting || !conn || conn.route !== 'hotspot' || (!conn.prevSsid && !loadData().proxyBackup)) return;
  ev.preventDefault(); quitting = true;
  leaveHotspot().finally(() => app.quit());
});
// While this PC is serving as a NAS, closing the window keeps it running in the tray.
app.on('window-all-closed', () => { if (!(nasSrv && nasSrv.running())) app.quit(); });
