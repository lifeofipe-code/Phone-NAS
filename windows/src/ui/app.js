// Phone NAS for Windows - window logic.
const $ = id => document.getElementById(id);
const show = (el, on = true) => (typeof el === 'string' ? $(el) : el).classList.toggle('hidden', !on);
const esc = s => String(s).replace(/[&<>"']/g, c => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' }[c]));

let toastTimer = null;
function toast(msg, ms = 3200) {
  const t = $('toast'); t.textContent = msg; show(t);
  clearTimeout(toastTimer); toastTimer = setTimeout(() => show(t, false), ms);
}
function human(b) {
  if (b == null || b < 0) return '';
  const u = ['B', 'KB', 'MB', 'GB', 'TB']; let i = 0; let v = b;
  while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
  return (i === 0 ? v : v.toFixed(v < 10 ? 1 : 0)) + ' ' + u[i];
}
const fmtDate = ms => ms ? new Date(ms).toLocaleString(undefined, { year: 'numeric', month: 'short', day: 'numeric', hour: '2-digit', minute: '2-digit' }) : '';
const joinP = (dir, name) => (dir === '/' ? '' : dir) + '/' + name;
const parentOf = p => p.substring(0, p.lastIndexOf('/')) || '/';
const collator = new Intl.Collator(undefined, { numeric: true, sensitivity: 'base' });
const isImage = e => !e.dir && e.mime.startsWith('image/');
const isVideo = e => !e.dir && (e.mime.startsWith('video/') || e.mime.startsWith('audio/'));
function iconFor(e) {
  if (e.dir) return '📁';
  const m = e.mime;
  if (m.startsWith('image/')) return '🖼️';
  if (m.startsWith('video/')) return '🎬';
  if (m.startsWith('audio/')) return '🎵';
  if (m.includes('pdf')) return '📕';
  if (m.includes('zip') || m.includes('compressed') || /\.(rar|7z|tar|gz)$/i.test(e.name)) return '🗜️';
  if (m.startsWith('text/')) return '📄';
  return '📄';
}

// ================================================================ home / connect
let connInfo = null; // { base, route, info }

async function refreshSaved() {
  const list = await nas.saved();
  const box = $('savedList');
  if (!list.length) { box.innerHTML = '<p class="hint">Nothing saved yet - connect once and the NAS appears here.</p>'; return; }
  box.innerHTML = '';
  for (const s of list) {
    const row = document.createElement('div'); row.className = 'row';
    const how = [s.lan.length ? 'Wi-Fi' : null, s.ssid ? (s.bridge ? 'Bridge' : 'Hotspot') : null, s.relay ? 'Internet' : null].filter(Boolean).join(' · ');
    row.innerHTML = `<span style="font-size:26px">🗄️</span><div class="grow"><b>${esc(s.name)}</b><small>${esc(how)}</small></div>`;
    const c = document.createElement('button'); c.className = 'primary'; c.textContent = 'Connect'; c.onclick = () => doConnect(s);
    const f = document.createElement('button'); f.className = 'link'; f.textContent = 'Forget';
    f.onclick = async () => { await nas.forget(s.id); refreshSaved(); };
    row.append(c, f); box.append(row);
  }
}

async function fromText(text) {
  const info = await nas.parseQr(text);
  if (!info) { toast('That is not a Phone NAS code (it should contain #nas=).'); return; }
  doConnect(info);
}
$('btnPaste').onclick = () => fromText($('pasteLink').value.trim());
$('pasteLink').onkeydown = e => { if (e.key === 'Enter') fromText($('pasteLink').value.trim()); };
$('btnQrImage').onclick = () => {
  const inp = document.createElement('input'); inp.type = 'file'; inp.accept = 'image/*';
  inp.onchange = () => { if (inp.files[0]) decodeImageFile(inp.files[0]); };
  inp.click();
};
async function decodeImageFile(file) {
  const img = new Image();
  img.onload = () => {
    const c = document.createElement('canvas');
    // big screenshots decode faster (and more reliably) a bit smaller
    const scale = Math.min(1, 1600 / Math.max(img.width, img.height));
    c.width = img.width * scale; c.height = img.height * scale;
    const g = c.getContext('2d'); g.drawImage(img, 0, 0, c.width, c.height);
    const d = g.getImageData(0, 0, c.width, c.height);
    const code = jsQR(d.data, c.width, c.height, { inversionAttempts: 'attemptBoth' });
    URL.revokeObjectURL(img.src);
    if (!code) { toast('No QR code found in that picture.'); return; }
    fromText(code.data);
  };
  img.src = URL.createObjectURL(file);
}

// ---- webcam scanner
let camStream = null, scanning = false;
$('btnScan').onclick = openScanner;
async function openScanner(deviceId) {
  show('scanner');
  try {
    const devices = (await navigator.mediaDevices.enumerateDevices()).filter(d => d.kind === 'videoinput');
    const sel = $('camSelect');
    sel.innerHTML = devices.map((d, i) => `<option value="${esc(d.deviceId)}">${esc(d.label || 'Camera ' + (i + 1))}</option>`).join('');
    if (typeof deviceId === 'string') sel.value = deviceId;
    sel.onchange = () => { stopCam(); openScanner(sel.value); };
    camStream = await navigator.mediaDevices.getUserMedia({ video: deviceId && typeof deviceId === 'string' ? { deviceId: { exact: deviceId } } : { width: 1280, height: 720 } });
    $('cam').srcObject = camStream;
    scanning = true; scanLoop();
  } catch (e) {
    $('scanHint').textContent = 'No camera available (' + e.message + '). Use "Open a QR picture" or paste the link instead.';
  }
}
function scanLoop() {
  if (!scanning) return;
  const v = $('cam');
  if (v.readyState >= 2) {
    const c = $('camCanvas'); c.width = v.videoWidth; c.height = v.videoHeight;
    const g = c.getContext('2d', { willReadFrequently: true }); g.drawImage(v, 0, 0);
    const code = jsQR(g.getImageData(0, 0, c.width, c.height).data, c.width, c.height, { inversionAttempts: 'dontInvert' });
    if (code && code.data.includes('#nas=')) { closeScanner(); fromText(code.data); return; }
  }
  setTimeout(scanLoop, 200);
}
function stopCam() { scanning = false; if (camStream) camStream.getTracks().forEach(t => t.stop()); camStream = null; }
function closeScanner() { stopCam(); show('scanner', false); }
$('scanClose').onclick = closeScanner;

// ---- connecting
nas.onStep(s => { const li = document.createElement('li'); li.textContent = s; $('connSteps').append(li); });
async function doConnect(info, only) {
  $('connSteps').innerHTML = ''; $('connTitle').textContent = 'Connecting to ' + info.name + '…';
  show('connecting'); show($('connecting').querySelector('.spinner'));
  try {
    const r = await nas.connect(info, only);
    connInfo = await nas.conn();
    show('connecting', false);
    if (!r.signedIn) {
      const ok = await signInDialog(info);
      if (!ok) { await nas.disconnect(); return; }
      connInfo = await nas.conn();
    }
    openBrowser();
  } catch (e) {
    show($('connecting').querySelector('.spinner'), false);
    $('connTitle').textContent = 'Couldn\'t connect';
    const li = document.createElement('li'); li.className = 'err'; li.textContent = e.message.replace(/^Error invoking remote method '[^']+': (Error: )?/, ''); $('connSteps').append(li);
  }
}
$('connCancel').onclick = () => show('connecting', false);

function signInDialog(info) {
  return new Promise(resolve => {
    modal(`<h2>Sign in to ${esc(info.name)}</h2>
      <label>Username</label><input id="siUser" value="${esc(info.user || '')}" autocomplete="username">
      <label>Password</label><input id="siPass" type="password" autocomplete="current-password">
      <p class="hint" id="siErr"></p>
      <div class="actions"><button id="siCancel">Cancel</button><button class="primary" id="siOk">Sign in</button></div>`);
    const go = async () => {
      $('siOk').disabled = true;
      try { await nas.signIn($('siUser').value.trim(), $('siPass').value); closeModal(); resolve(true); }
      catch (e) { $('siErr').textContent = e.message.replace(/^Error invoking remote method '[^']+': (Error: )?/, ''); $('siOk').disabled = false; }
    };
    $('siOk').onclick = go;
    $('siPass').onkeydown = e => { if (e.key === 'Enter') go(); };
    $('siCancel').onclick = () => { closeModal(); resolve(false); };
    setTimeout(() => (info.user ? $('siPass') : $('siUser')).focus(), 50);
  });
}

// ================================================================ modal helpers
function modal(html) { $('modalBox').innerHTML = html; show('modal'); }
function closeModal() { show('modal', false); $('modalBox').innerHTML = ''; }
function prompt2(title, value, okLabel = 'OK') {
  return new Promise(resolve => {
    modal(`<h2>${esc(title)}</h2><input id="pIn" value="${esc(value)}" spellcheck="false">
      <div class="actions"><button id="pCancel">Cancel</button><button class="primary" id="pOk">${esc(okLabel)}</button></div>`);
    const inp = $('pIn');
    setTimeout(() => { inp.focus(); const dot = value.lastIndexOf('.'); inp.setSelectionRange(0, dot > 0 ? dot : value.length); }, 30);
    const ok = () => { const v = inp.value.trim(); closeModal(); resolve(v || null); };
    $('pOk').onclick = ok; inp.onkeydown = e => { if (e.key === 'Enter') ok(); if (e.key === 'Escape') { closeModal(); resolve(null); } };
    $('pCancel').onclick = () => { closeModal(); resolve(null); };
  });
}
function confirm2(title, text, okLabel = 'OK', danger = false) {
  return new Promise(resolve => {
    modal(`<h2>${esc(title)}</h2><p>${esc(text)}</p>
      <div class="actions"><button id="cCancel">Cancel</button><button class="${danger ? 'primary danger' : 'primary'}" id="cOk">${esc(okLabel)}</button></div>`);
    $('cOk').onclick = () => { closeModal(); resolve(true); };
    $('cCancel').onclick = () => { closeModal(); resolve(false); };
  });
}

// ================================================================ browser
const prefs = JSON.parse(localStorage.getItem('prefs') || '{"sort":"name","desc":false,"grid":false}');
const savePrefs = () => localStorage.setItem('prefs', JSON.stringify(prefs));
const FILTERS = [['all', 'All'], ['media', 'Photos & videos'], ['photos', 'Photos'], ['videos', 'Videos'], ['music', 'Music'], ['docs', 'Documents']];
let path = '/', items = [], visible = [], selected = new Set(), anchor = null, filter = 'all', fromGallery = null;
let override = null; // gallery album: newest first without touching saved prefs
let clip = null;       // { nasId, fromDir, entries, cut }
const cache = new Map();

function matches(e) {
  switch (filter) {
    case 'media': return !e.dir && (e.mime.startsWith('image/') || e.mime.startsWith('video/'));
    case 'photos': return isImage(e);
    case 'videos': return !e.dir && e.mime.startsWith('video/');
    case 'music': return !e.dir && e.mime.startsWith('audio/');
    case 'docs': return !e.dir && !/^(image|video|audio)\//.test(e.mime);
    default: return true;
  }
}
function sortList(l) {
  const by = override ? override.sort : prefs.sort, desc = override ? override.desc : prefs.desc;
  const cmp = {
    name: (a, b) => collator.compare(a.name, b.name),
    date: (a, b) => a.mtime - b.mtime || collator.compare(a.name, b.name),
    size: (a, b) => a.size - b.size || collator.compare(a.name, b.name),
    type: (a, b) => collator.compare(a.name.split('.').pop(), b.name.split('.').pop()) || collator.compare(a.name, b.name),
  }[by];
  const dirs = l.filter(e => e.dir).sort(cmp), files = l.filter(e => !e.dir).sort(cmp);
  if (desc) { dirs.reverse(); files.reverse(); }
  return [...dirs, ...files];
}

async function openBrowser() {
  show('home', false); show('gallery', false); show('browser');
  const i = connInfo.info;
  $('nasName').textContent = i.name;
  path = '/'; selected.clear(); cache.clear();
  await showRoute();
  renderChips();
  $('sort').value = prefs.sort; $('btnDir').textContent = prefs.desc ? '↓' : '↑'; $('btnView').textContent = prefs.grid ? '☰' : '▦';
  await load();
}

function routeLabel() {
  const i = connInfo.info;
  if (connInfo.route === 'hotspot') return i.bridge ? 'Bridge hotspot' : `NAS hotspot${/5 GHz|6 GHz/.test(i.band || '') ? ' (5 GHz, direct)' : ''}`;
  return { lan: 'home Wi-Fi / network', relay: 'Internet' }[connInfo.route] || connInfo.route;
}
async function showRoute() {
  connInfo = await nas.conn();
  const inf = await nas.api('GET', 'info');
  $('nasSub').textContent = `via ${routeLabel()} ▾` + (inf.ok ? ` · ${human(inf.data.free)} free` : '');
  $('nasSub').title = connInfo.route === 'hotspot' && !connInfo.info.bridge
    ? 'This PC is connected straight to the NAS phone - it has no internet until you disconnect or switch back.' : 'Change how this PC reaches the NAS';
}
// Route switcher: home network (keeps internet) or straight to the NAS's own Wi-Fi (fastest when the NAS is on 2.4 GHz).
$('nasSub').style.cursor = 'pointer';
$('nasSub').onclick = ev => {
  const i = connInfo.info;
  const opts = [
    i.lan.length && { icon: '🏠', label: 'Home Wi-Fi / network (keeps internet)', run: () => switchRoute('lan') },
    i.ssid && { icon: '📶', label: i.bridge ? 'Bridge hotspot' : `NAS hotspot${/5 GHz|6 GHz/.test(i.band || '') ? ' - 5 GHz direct (fastest, PC offline)' : ' (PC offline while connected)'}`, run: () => switchRoute('hotspot') },
    i.relay && { icon: '🌐', label: 'Internet relay', run: () => switchRoute('relay') },
  ].filter(Boolean).map(o => ({ ...o, label: o.label + (connInfo.route === ({ '🏠': 'lan', '📶': 'hotspot', '🌐': 'relay' }[o.icon]) ? '  ✓' : '') }));
  const r = ev.target.getBoundingClientRect();
  menu(r.left, r.bottom + 4, opts);
};
async function switchRoute(route) {
  $('connSteps').innerHTML = ''; $('connTitle').textContent = 'Switching connection…';
  show('connecting'); show($('connecting').querySelector('.spinner'));
  try { await nas.switchRoute(route); show('connecting', false); cache.clear(); await showRoute(); await load(); }
  catch (e) {
    show($('connecting').querySelector('.spinner'), false); $('connTitle').textContent = "Couldn't switch";
    const li = document.createElement('li'); li.className = 'err'; li.textContent = e.message.replace(/^Error invoking remote method '[^']+': (Error: )?/, ''); $('connSteps').append(li);
  }
}

function renderChips() {
  $('chips').innerHTML = '';
  for (const [k, label] of FILTERS) {
    const b = document.createElement('button'); b.className = 'chip' + (filter === k ? ' on' : ''); b.textContent = label;
    b.onclick = () => { filter = k; renderChips(); render(); };
    $('chips').append(b);
  }
}

async function load(keepSel = false) {
  const key = path;
  if (cache.has(key)) { items = cache.get(key); render(); }
  else { $('list').innerHTML = '<div class="empty">Loading…</div>'; }
  const r = await nas.api('GET', 'list', { path });
  if (key !== path) return;
  if (!r.ok) {
    if (r.status === 401) { const ok = await signInDialog(connInfo.info); if (ok) { connInfo = await nas.conn(); return load(); } }
    $('list').innerHTML = `<div class="empty">${esc(r.error)}<br><br><button id="retry">Try again</button></div>`;
    $('retry').onclick = () => load();
    return;
  }
  items = r.data.items; cache.set(key, items);
  if (!keepSel) selected = new Set([...selected].filter(n => items.some(e => e.name === n)));
  render();
}

function crumbs() {
  const c = $('crumbs'); c.innerHTML = '';
  const parts = path.split('/').filter(Boolean);
  const mk = (label, p) => {
    const b = document.createElement('button'); b.textContent = label; b.onclick = () => go(p);
    // drop files onto a breadcrumb = move them there
    b.ondragover = e => { if (dragNames) { e.preventDefault(); b.classList.add('drop'); } };
    b.ondragleave = () => b.classList.remove('drop');
    b.ondrop = e => { b.classList.remove('drop'); if (dragNames) { e.preventDefault(); e.stopPropagation(); moveNamesTo(dragNames, p); } };
    return b;
  };
  c.append(mk('🏠 Home', '/'));
  let acc = '';
  for (const p of parts) { acc += '/' + p; const s = document.createElement('span'); s.textContent = '›'; c.append(s, mk(p, acc)); }
}

function render() {
  crumbs();
  const q = $('search').value.trim().toLowerCase();
  visible = sortList(items.filter(e => (e.dir && filter === 'all' || matches(e)) && (!q || e.name.toLowerCase().includes(q))));
  const list = $('list');
  list.innerHTML = '';
  if (!visible.length) { list.innerHTML = `<div class="empty">${items.length ? 'Nothing matches' : 'This folder is empty - drag files here to upload'}</div>`; updateStatus(); updatePasteBar(); return; }
  const base = connInfo.base;
  const cutNames = clip && clip.cut && clip.fromDir === path && clip.nasId === connInfo.info.id ? new Set(clip.entries.map(e => e.name)) : null;
  if (prefs.grid) {
    const g = document.createElement('div'); g.className = 'grid';
    for (const e of visible) {
      const t = document.createElement('div'); t.className = 'tile' + (selected.has(e.name) ? ' sel' : '') + (cutNames && cutNames.has(e.name) ? ' cut' : '');
      const thumbable = !e.dir && (e.mime.startsWith('image/') || e.mime.startsWith('video/')) && e.mime !== 'image/tiff';
      t.innerHTML = (thumbable ? `<img class="th" loading="lazy" src="${thumbSrc(e, 320)}">`
        : `<div class="th">${iconFor(e)}</div>`) + `<div class="nm" title="${esc(e.name)}">${esc(e.name)}</div>`;
      thumbFallback(t, e);
      wire(t, e); g.append(t);
    }
    list.append(g);
  } else {
    const h = document.createElement('div'); h.className = 'listhead'; h.innerHTML = '<span></span><span>Name</span><span>Modified</span><span>Size</span>';
    list.append(h);
    for (const e of visible) {
      const r = document.createElement('div'); r.className = 'row item' + (selected.has(e.name) ? ' sel' : '') + (cutNames && cutNames.has(e.name) ? ' cut' : '');
      const thumbable = !e.dir && (e.mime.startsWith('image/') || e.mime.startsWith('video/')) && e.mime !== 'image/tiff';
      r.innerHTML = (thumbable ? `<img class="th" loading="lazy" src="${thumbSrc(e, 96)}">`
        : `<div class="th">${iconFor(e)}</div>`) +
        `<div class="nm" title="${esc(e.name)}">${esc(e.name)}</div><div class="meta">${fmtDate(e.mtime)}</div><div class="meta">${e.dir ? '' : human(e.size)}</div>`;
      thumbFallback(r, e); wire(r, e); list.append(r);
    }
  }
  updateStatus(); updatePasteBar();
}

function thumbSrc(e, size) {
  const p = encodeURIComponent(joinP(path, e.name));
  return e.mime === 'image/svg+xml' ? `${connInfo.base}/api/file?path=${p}` : `${connInfo.base}/api/thumb?path=${p}&s=${size}`;
}

/** A thumbnail that fails to load becomes the file-type icon. */
function thumbFallback(el, e) {
  const img = el.querySelector('img.th');
  if (img) img.onerror = () => { const d = document.createElement('div'); d.className = 'th'; d.textContent = iconFor(e); img.replaceWith(d); };
}

function updateStatus() {
  const n = visible.length, s = selected.size;
  const selSize = items.filter(e => selected.has(e.name) && !e.dir).reduce((a, e) => a + e.size, 0);
  $('statusText').textContent = `${n} item${n === 1 ? '' : 's'}` + (s ? ` · ${s} selected${selSize ? ' (' + human(selSize) + ')' : ''}` : '');
}

// ---- selection & mouse
function wire(el, e) {
  el.onclick = ev => {
    if (ev.ctrlKey) { selected.has(e.name) ? selected.delete(e.name) : selected.add(e.name); anchor = e.name; }
    else if (ev.shiftKey && anchor) {
      const a = visible.findIndex(x => x.name === anchor), b = visible.findIndex(x => x.name === e.name);
      selected = new Set(visible.slice(Math.min(a, b), Math.max(a, b) + 1).map(x => x.name));
    } else { selected = new Set([e.name]); anchor = e.name; }
    render();
  };
  el.ondblclick = () => open(e);
  el.oncontextmenu = ev => {
    ev.preventDefault();
    if (!selected.has(e.name)) { selected = new Set([e.name]); anchor = e.name; render(); }
    itemMenu(ev.clientX, ev.clientY);
  };
  // drag items: onto a folder = move; out of the window is not supported
  el.draggable = true;
  el.ondragstart = ev => {
    if (!selected.has(e.name)) { selected = new Set([e.name]); render(); }
    dragNames = [...selected];
    ev.dataTransfer.effectAllowed = 'move';
    ev.dataTransfer.setData('text/phonenas', '1');
  };
  el.ondragend = () => { dragNames = null; };
  if (e.dir) {
    el.ondragover = ev => { if (dragNames && !dragNames.includes(e.name)) { ev.preventDefault(); el.classList.add('drop'); } };
    el.ondragleave = () => el.classList.remove('drop');
    el.ondrop = ev => {
      el.classList.remove('drop');
      if (dragNames) { ev.preventDefault(); ev.stopPropagation(); moveNamesTo(dragNames, joinP(path, e.name)); }
    };
  }
}
let dragNames = null;

$('list').onclick = ev => { if (ev.target === $('list') || ev.target.classList.contains('grid') || ev.target.classList.contains('empty')) { selected.clear(); render(); } };
$('list').oncontextmenu = ev => {
  if (ev.target.closest('.item, .tile')) return;
  ev.preventDefault(); selected.clear(); render(); folderMenu(ev.clientX, ev.clientY);
};

function go(p) { override = null; if (fromGallery && p !== fromGallery) fromGallery = null; path = p; selected.clear(); $('search').value = ''; load(); }
function open(e) {
  const p = joinP(path, e.name);
  if (e.dir) return go(p);
  if (isImage(e) || isVideo(e)) return openViewer(e);
  // anything else: download it and open with the Windows default app
  nas.download(path, [e], false); showTransfers(true); toast('Downloading ' + e.name + ' - it opens from the Transfers panel');
}

// ---- context menus
function menu(x, y, entries) {
  const m = $('ctx'); m.innerHTML = '';
  for (const it of entries) {
    if (it === '-') { m.append(document.createElement('hr')); continue; }
    const b = document.createElement('button'); b.innerHTML = `<span>${it.icon || ''}</span><span>${esc(it.label)}</span>${it.key ? '<kbd>' + it.key + '</kbd>' : ''}`;
    if (it.danger) b.classList.add('danger');
    b.disabled = !!it.disabled;
    b.onclick = () => { show(m, false); it.run(); };
    m.append(b);
  }
  show(m); const r = m.getBoundingClientRect();
  m.style.left = Math.min(x, innerWidth - r.width - 6) + 'px'; m.style.top = Math.min(y, innerHeight - r.height - 6) + 'px';
}
document.addEventListener('mousedown', ev => { if (!ev.target.closest('#ctx')) show('ctx', false); });
const selEntries = () => items.filter(e => selected.has(e.name));
function itemMenu(x, y) {
  const sel = selEntries(), one = sel.length === 1 ? sel[0] : null;
  menu(x, y, [
    one && { icon: one.dir ? '📂' : '▶', label: one.dir ? 'Open' : 'Open', key: 'Enter', run: () => open(one) },
    one && isVideo(one) && { icon: '🎞️', label: 'Play in VLC / other player', run: () => playExternal(one) },
    { icon: '⬇', label: 'Download to this PC', run: () => downloadSel(false) },
    { icon: '📥', label: 'Move to this PC', run: () => downloadSel(true) },
    '-',
    { icon: '✂', label: 'Cut', key: 'Ctrl+X', run: () => cutCopy(true) },
    { icon: '⧉', label: 'Copy', key: 'Ctrl+C', run: () => cutCopy(false) },
    { icon: '📋', label: 'Paste here', key: 'Ctrl+V', disabled: !canPaste(), run: paste },
    { icon: '➜', label: 'Move to another folder…', run: () => moveDialog(false) },
    { icon: '⧉', label: 'Copy to another folder…', run: () => moveDialog(true) },
    '-',
    one && { icon: '✏️', label: 'Rename', key: 'F2', run: () => rename(one) },
    { icon: '🗑️', label: 'Delete', key: 'Del', danger: true, run: deleteSel },
  ].filter(Boolean));
}
function folderMenu(x, y) {
  menu(x, y, [
    { icon: '📋', label: 'Paste here', key: 'Ctrl+V', disabled: !canPaste(), run: paste },
    { icon: '＋', label: 'New folder', run: newFolder },
    { icon: '⬆', label: 'Upload files…', run: () => pickUpload(false) },
    { icon: '📁', label: 'Upload folders…', run: () => pickUpload(true) },
    '-',
    { icon: '⟳', label: 'Refresh', key: 'F5', run: () => load() },
  ]);
}

// ---- actions
async function run(label, fn) {
  try { await fn(); } catch (e) { toast(label + ' failed: ' + e.message); }
  cache.delete(path); await load();
}
async function apiOrThrow(method, ep, params, opts) {
  const r = await nas.api(method, ep, params, opts);
  if (!r.ok) throw new Error(r.error);
  return r.data;
}
async function newFolder() {
  const n = await prompt2('New folder', 'New folder', 'Create');
  if (n) run('Create folder', () => apiOrThrow('POST', 'mkdir', { path: joinP(path, n) }));
}
async function rename(e) {
  const n = await prompt2('Rename', e.name, 'Rename');
  if (n && n !== e.name) run('Rename', () => apiOrThrow('POST', 'rename', { path: joinP(path, e.name), name: n }));
}
async function deleteSel() {
  const sel = selEntries(); if (!sel.length) return;
  const what = sel.length === 1 ? `"${sel[0].name}"` : `${sel.length} items`;
  if (!await confirm2('Delete ' + what + '?', 'They are deleted from the NAS' + (sel.some(e => e.dir) ? ', including everything inside the folders.' : '.'), 'Delete', true)) return;
  run('Delete', async () => { for (const e of sel) await apiOrThrow('POST', 'delete', { path: joinP(path, e.name) }); });
}
function downloadSel(move) {
  const sel = selEntries(); if (!sel.length) return;
  nas.download(path, sel, move); showTransfers(true);
  toast((move ? 'Moving ' : 'Downloading ') + (sel.length === 1 ? sel[0].name : sel.length + ' items') + ' to this PC');
}
async function pickUpload(folders, move = false) {
  const paths = await nas.pickUpload(folders);
  if (paths.length) { nas.upload(path, paths, move); showTransfers(true); }
}

// ---- cut / copy / paste
function cutCopy(cut) {
  const sel = selEntries(); if (!sel.length) return;
  clip = { nasId: connInfo.info.id, fromDir: path, entries: sel, cut };
  toast((cut ? 'Cut ' : 'Copied ') + (sel.length === 1 ? sel[0].name : sel.length + ' items') + ' - open a folder and paste (Ctrl+V)');
  render();
}
function pasteBlock() {
  if (!clip || clip.nasId !== connInfo.info.id) return 'none';
  const moving = clip.entries.filter(e => e.dir).map(e => joinP(clip.fromDir, e.name));
  if (clip.cut && moving.some(m => path === m || path.startsWith(m + '/'))) return "Can't paste a folder into itself";
  if (clip.cut && path === clip.fromDir) return 'Open the folder to move it to';
  return null;
}
const canPaste = () => !pasteBlock();
function updatePasteBar() {
  const b = pasteBlock();
  show('pastebar', b !== 'none');
  if (b === 'none') return;
  $('pasteIcon').textContent = clip.cut ? '✂' : '⧉';
  $('pasteWhat').textContent = (clip.entries.length === 1 ? clip.entries[0].name : clip.entries.length + ' items') + (clip.cut ? ' cut' : ' copied');
  $('pasteHint').textContent = b || 'Paste into this folder';
  $('pasteHere').disabled = !!b;
}
$('pasteCancel').onclick = () => { clip = null; render(); };
$('pasteHere').onclick = paste;
async function paste() {
  if (!canPaste()) return;
  const c = clip, dest = path;
  $('statusText').textContent = (c.cut ? 'Moving' : 'Copying') + '…';
  await run(c.cut ? 'Move' : 'Copy', async () => {
    for (const e of c.entries) await apiOrThrow('POST', c.cut ? 'move' : 'copy', { path: joinP(c.fromDir, e.name), to: joinP(dest, e.name), conflict: 'rename' }, { timeout: 7200000 });
    if (c.cut) { clip = null; cache.delete(c.fromDir); }
    toast((c.cut ? 'Moved ' : 'Copied ') + (c.entries.length === 1 ? c.entries[0].name : c.entries.length + ' items') + ' here');
  });
}
async function moveNamesTo(names, destDir) {
  if (destDir === path) return;
  const ents = items.filter(e => names.includes(e.name));
  const bad = ents.some(e => e.dir && (destDir === joinP(path, e.name) || destDir.startsWith(joinP(path, e.name) + '/')));
  if (bad) { toast("Can't move a folder into itself"); return; }
  await run('Move', async () => {
    for (const e of ents) await apiOrThrow('POST', 'move', { path: joinP(path, e.name), to: joinP(destDir, e.name), conflict: 'rename' }, { timeout: 7200000 });
    cache.delete(destDir);
    toast('Moved ' + (ents.length === 1 ? ents[0].name : ents.length + ' items') + ' to ' + (destDir.split('/').pop() || 'Home'));
  });
}

// ---- "Move / copy to another folder" picker
async function moveDialog(copy) {
  const sel = selEntries(); if (!sel.length) return;
  const from = path;
  const moving = sel.filter(e => e.dir).map(e => joinP(from, e.name));
  const blocked = p => !copy && moving.some(m => p === m || p.startsWith(m + '/'));
  let at = from;
  const draw = async () => {
    const r = await nas.api('GET', 'list', { path: at });
    const dirs = r.ok ? r.data.items.filter(e => e.dir && !e.name.startsWith('.')).sort((a, b) => collator.compare(a.name, b.name)) : [];
    modal(`<h2>${copy ? 'Copy' : 'Move'} ${sel.length === 1 ? '"' + esc(sel[0].name) + '"' : sel.length + ' items'} to…</h2>
      <div class="pickhead"><button class="icon" id="mUp" ${at === '/' ? 'disabled' : ''}>↑</button><b>${esc(at === '/' ? 'Home' : at.slice(1).split('/').join(' › '))}</b><button class="icon" id="mNew" title="New folder">＋</button></div>
      <div class="picker" id="mList">${r.ok ? (dirs.length ? '' : '<div class="off">No folders here</div>') : '<div class="off">' + esc(r.error) + '</div>'}</div>
      ${!copy && at === from ? '<p class="hint">Open the folder you want to move to.</p>' : ''}
      <div class="actions"><button id="mCancel">Cancel</button><button class="primary" id="mOk" ${(!copy && at === from) || blocked(at) ? 'disabled' : ''}>${copy ? 'Copy here' : 'Move here'}</button></div>`);
    for (const d of dirs) {
      const p = joinP(at, d.name), off = blocked(p);
      const div = document.createElement('div'); if (off) div.className = 'off';
      div.innerHTML = `📁 <span>${esc(d.name)}${off ? ' (being moved)' : ''}</span>`;
      if (!off) div.onclick = () => { at = p; draw(); };
      $('mList').append(div);
    }
    $('mUp').onclick = () => { at = parentOf(at); draw(); };
    $('mNew').onclick = async () => {
      const n = await prompt2('New folder', 'New folder', 'Create');
      if (n) { const x = await nas.api('POST', 'mkdir', { path: joinP(at, n) }); if (x.ok) at = joinP(at, n); else toast(x.error); }
      draw();
    };
    $('mCancel').onclick = closeModal;
    $('mOk').onclick = async () => {
      closeModal();
      await run(copy ? 'Copy' : 'Move', async () => {
        for (const e of sel) await apiOrThrow('POST', copy ? 'copy' : 'move', { path: joinP(from, e.name), to: joinP(at, e.name), conflict: 'rename' }, { timeout: 7200000 });
        cache.delete(at);
        toast((copy ? 'Copied ' : 'Moved ') + (sel.length === 1 ? sel[0].name : sel.length + ' items') + ' to ' + (at.split('/').pop() || 'Home'));
      });
    };
  };
  draw();
}

// ---- toolbar
$('btnUp').onclick = () => { if (path !== '/') go(parentOf(path)); };
$('btnRefresh').onclick = () => { cache.delete(path); load(); };
$('btnNewFolder').onclick = newFolder;
$('btnUpload').onclick = () => pickUpload(false);
$('btnUploadFolder').onclick = () => pickUpload(true);
$('search').oninput = render;
$('sort').onchange = () => { override = null; prefs.sort = $('sort').value; prefs.desc = prefs.sort === 'date' || prefs.sort === 'size'; $('btnDir').textContent = prefs.desc ? '↓' : '↑'; savePrefs(); render(); };
$('btnDir').onclick = () => { override = null; prefs.desc = !prefs.desc; $('btnDir').textContent = prefs.desc ? '↓' : '↑'; savePrefs(); render(); };
$('btnView').onclick = () => { prefs.grid = !prefs.grid; $('btnView').textContent = prefs.grid ? '☰' : '▦'; savePrefs(); render(); };
$('btnDisconnect').onclick = async () => { await nas.disconnect(); connInfo = null; show('browser', false); show('home'); refreshSaved(); };
$('btnSettings').onclick = async () => {
  const d = await nas.downloadDir();
  const direct = (await nas.getPref('preferDirect')) === true;
  const inet = (await nas.getPref('internetViaNas')) !== false;
  modal(`<h2>Settings</h2><p>Files from the NAS are saved to:</p><p><b>${esc(d)}</b></p>
    <div class="actions" style="justify-content:flex-start;margin-top:0"><button id="sOpen">Open folder</button><button id="sChange">Change…</button></div>
    <label style="display:flex;gap:10px;align-items:flex-start;margin-top:18px;color:var(--text)"><input type="checkbox" id="sDirect" style="width:auto;margin-top:3px" ${direct ? 'checked' : ''}>
      <span><b>Leave the home Wi-Fi for the NAS's 5 GHz hotspot when it's faster</b><br><small>If the NAS phone is on your router's slow 2.4 GHz band, this PC connects straight to the phone's 5 GHz hotspot instead. The PC has no internet while connected that way and goes back to your Wi-Fi when you disconnect or close the app.</small></span></label>
    <label style="display:flex;gap:10px;align-items:flex-start;margin-top:14px;color:var(--text)"><input type="checkbox" id="sInet" style="width:auto;margin-top:3px" ${inet ? 'checked' : ''}>
      <span><b>Use the NAS phone's internet on its hotspot</b><br><small>The NAS's own Wi-Fi has no internet, so while this PC is on it, web traffic goes through the NAS phone (its mobile data or the Wi-Fi it's on). Your normal settings come back when you disconnect.</small></span></label>
    <div class="actions"><button class="primary" id="sOk">Done</button></div>`);
  $('sDirect').onchange = () => nas.setPref('preferDirect', $('sDirect').checked);
  $('sInet').onchange = () => nas.setPref('internetViaNas', $('sInet').checked);
  $('sOpen').onclick = () => nas.openDownloads();
  $('sChange').onclick = async () => { const n = await nas.chooseDownloadDir(); if (n) { closeModal(); toast('Downloads now go to ' + n); } };
  $('sOk').onclick = closeModal;
};

// ---- keyboard
document.addEventListener('keydown', ev => {
  if (!$('viewer').classList.contains('hidden')) return viewerKey(ev);
  if ($('browser').classList.contains('hidden') || !$('modal').classList.contains('hidden')) return;
  const typing = ev.target.tagName === 'INPUT';
  if (ev.key === 'F5') { ev.preventDefault(); cache.delete(path); load(); return; }
  if (typing) return;
  const k = ev.key.toLowerCase();
  if (ev.ctrlKey && k === 'a') { ev.preventDefault(); selected = new Set(visible.map(e => e.name)); render(); }
  else if (ev.ctrlKey && k === 'x') cutCopy(true);
  else if (ev.ctrlKey && k === 'c') cutCopy(false);
  else if (ev.ctrlKey && k === 'v') paste();
  else if (ev.ctrlKey && k === 'f') { ev.preventDefault(); $('search').focus(); }
  else if (ev.key === 'Delete') deleteSel();
  else if (ev.key === 'F2') { const s = selEntries(); if (s.length === 1) rename(s[0]); }
  else if (ev.key === 'Enter') { const s = selEntries(); if (s.length === 1) open(s[0]); }
  else if (ev.key === 'Backspace' || (ev.altKey && ev.key === 'ArrowLeft')) {
    if (fromGallery && path === fromGallery) { fromGallery = null; openGallery(); }
    else if (path !== '/') go(parentOf(path));
  } else if (ev.key === 'Escape') { if (selected.size) { selected.clear(); render(); } }
  else if (ev.key === 'ArrowDown' || ev.key === 'ArrowUp') {
    ev.preventDefault();
    const i = visible.findIndex(e => e.name === anchor);
    const n = Math.max(0, Math.min(visible.length - 1, i + (ev.key === 'ArrowDown' ? 1 : -1)));
    if (visible[n]) { anchor = visible[n].name; selected = new Set([anchor]); render(); }
  }
});

// ---- drag & drop from Explorer = upload into the open folder
let dragDepth = 0;
const fromExplorer = ev => [...(ev.dataTransfer?.types || [])].includes('Files');
document.addEventListener('dragenter', ev => { if (connInfo && fromExplorer(ev)) { dragDepth++; $('dropWhere').textContent = path === '/' ? 'Home' : path.split('/').pop(); show('dropZone'); } });
document.addEventListener('dragleave', ev => { if (fromExplorer(ev) && --dragDepth <= 0) { dragDepth = 0; show('dropZone', false); } });
document.addEventListener('dragover', ev => { if (fromExplorer(ev)) ev.preventDefault(); });
document.addEventListener('drop', ev => {
  if (!fromExplorer(ev)) return;
  ev.preventDefault(); dragDepth = 0; show('dropZone', false);
  if (!connInfo || $('browser').classList.contains('hidden')) return;
  const paths = [...ev.dataTransfer.files].map(f => nas.pathOf(f)).filter(Boolean);
  if (paths.length) { nas.upload(path, paths, false); showTransfers(true); toast('Uploading ' + (paths.length === 1 ? paths[0].split('\\').pop() : paths.length + ' items')); }
});

// ================================================================ viewer (photos + videos)
let vList = [], vIndex = 0, zoom = 1, pan = { x: 0, y: 0 };
function openViewer(e) {
  vList = visible.filter(x => isImage(x) || isVideo(x));
  vIndex = Math.max(0, vList.findIndex(x => x.name === e.name));
  show('viewer'); showV();
}
function showV() {
  const e = vList[vIndex]; if (!e) return closeViewer();
  $('vName').textContent = e.name; $('vCount').textContent = `${vIndex + 1} of ${vList.length} · ${human(e.size)}`;
  const url = `${connInfo.base}/api/file?path=${encodeURIComponent(joinP(path, e.name))}`;
  const img = $('vImg'), vid = $('vVideo');
  show('vError', false);
  zoom = 1; pan = { x: 0, y: 0 }; applyZoom();
  if (isImage(e)) {
    vid.pause(); vid.removeAttribute('src'); vid.load(); show(vid, false); show(img);
    img.src = url;
    img.onerror = () => { show(img, false); show('vError'); $('vError').querySelector('p').textContent = "Can't show this picture here."; $('vErrOpen').textContent = 'Download it'; };
  } else {
    show(img, false); img.removeAttribute('src'); show(vid);
    vid.src = url; vid.play().catch(() => {});
    vid.onerror = () => { show(vid, false); show('vError'); $('vError').querySelector('p').textContent = "This video format can't play here."; $('vErrOpen').textContent = 'Play in VLC / other player'; };
  }
  $('vPrev').style.visibility = vIndex > 0 ? 'visible' : 'hidden';
  $('vNext').style.visibility = vIndex < vList.length - 1 ? 'visible' : 'hidden';
}
function closeViewer() { const v = $('vVideo'); v.pause(); v.removeAttribute('src'); v.load(); $('vImg').removeAttribute('src'); show('viewer', false); }
function applyZoom() { $('vImg').style.transform = `translate(${pan.x}px, ${pan.y}px) scale(${zoom})`; }
function playExternal(e) { nas.openExternal(joinP(path, e.name), e.mime).then(how => toast(how === 'vlc' ? 'Opening in VLC…' : 'Opening in your browser - install VLC for the best playback')); }
$('vClose').onclick = closeViewer;
$('vPrev').onclick = () => { if (vIndex > 0) { vIndex--; showV(); } };
$('vNext').onclick = () => { if (vIndex < vList.length - 1) { vIndex++; showV(); } };
$('vDownload').onclick = () => { const e = vList[vIndex]; nas.download(path, [e], false); toast('Downloading ' + e.name); };
$('vExternal').onclick = () => playExternal(vList[vIndex]);
$('vErrOpen').onclick = () => { const e = vList[vIndex]; if (isVideo(e)) playExternal(e); else { nas.download(path, [e], false); toast('Downloading ' + e.name); } };
function viewerKey(ev) {
  if (ev.key === 'Escape') closeViewer();
  else if (ev.key === 'ArrowRight' && ev.target.tagName !== 'VIDEO') $('vNext').click();
  else if (ev.key === 'ArrowLeft' && ev.target.tagName !== 'VIDEO') $('vPrev').click();
}
$('vStage').addEventListener('wheel', ev => {
  if ($('vImg').classList.contains('hidden')) return;
  ev.preventDefault();
  zoom = Math.min(8, Math.max(1, zoom * (ev.deltaY < 0 ? 1.2 : 1 / 1.2)));
  if (zoom === 1) pan = { x: 0, y: 0 };
  applyZoom();
}, { passive: false });
$('vImg').ondblclick = () => { zoom = zoom > 1 ? 1 : 2.5; pan = { x: 0, y: 0 }; applyZoom(); };
let panStart = null;
$('vImg').onmousedown = ev => { if (zoom > 1) { panStart = { x: ev.clientX - pan.x, y: ev.clientY - pan.y }; ev.preventDefault(); } };
document.addEventListener('mousemove', ev => { if (panStart) { pan = { x: ev.clientX - panStart.x, y: ev.clientY - panStart.y }; applyZoom(); } });
document.addEventListener('mouseup', () => { panStart = null; });

// ================================================================ gallery
let albums = null;
$('btnGallery').onclick = () => openGallery();
$('gBack').onclick = () => { show('gallery', false); show('browser'); };
$('gRefresh').onclick = () => loadAlbums(true);
$('gSearch').oninput = drawAlbums;
$('gSort').onchange = drawAlbums;
function openGallery() {
  show('browser', false); show('gallery');
  if (!albums) loadAlbums(false); else drawAlbums();
}
async function loadAlbums(refresh) {
  show('gProgress'); $('gSub').textContent = 'Looking through every folder for photos and videos…';
  const r = await nas.api('GET', 'albums', { path: '/', refresh: refresh ? 1 : 0 }, { timeout: 120000 });
  show('gProgress', false);
  if (!r.ok) { $('gSub').textContent = r.error; return; }
  albums = r.data.albums; drawAlbums();
}
function drawAlbums() {
  const q = $('gSearch').value.trim().toLowerCase();
  let l = (albums || []).filter(a => !q || a.name.toLowerCase().includes(q) || a.path.toLowerCase().includes(q));
  const s = $('gSort').value;
  l = s === 'name' ? l.sort((a, b) => collator.compare(a.name, b.name)) : s === 'size' ? l.sort((a, b) => b.count - a.count) : l.sort((a, b) => b.mtime - a.mtime);
  $('gSub').textContent = `${(albums || []).length} albums · ${(albums || []).reduce((x, a) => x + a.count, 0)} photos & videos`;
  const box = $('albums'); box.innerHTML = '';
  if (!l.length) { box.innerHTML = '<div class="empty">No photos or videos found</div>'; return; }
  for (const a of l) {
    const d = document.createElement('div'); d.className = 'album';
    const cover = `${connInfo.base}/api/thumb?path=${encodeURIComponent(joinP(a.path, a.cover))}&s=400`;
    const where = a.path.slice(1).split('/').slice(0, -1).join(' › ') || 'Home';
    d.innerHTML = `<div class="cw"><img class="cover" loading="lazy" src="${cover}" alt="">${a.videos ? `<span class="vids">▶ ${a.videos}</span>` : ''}</div>
      <b title="${esc(a.path)}">${esc(a.name)}</b><small>${a.count} · ${esc(where)}</small>`;
    const ci = d.querySelector('img.cover');
    ci.onerror = () => { ci.style.visibility = 'hidden'; };
    d.onclick = () => {
      show('gallery', false); show('browser');
      filter = 'media'; renderChips();
      if (!prefs.grid) { prefs.grid = true; $('btnView').textContent = '☰'; }
      path = a.path; fromGallery = a.path; selected.clear(); $('search').value = '';
      override = { sort: 'date', desc: true };
      load();
    };
    box.append(d);
  }
}

// ================================================================ transfers
let tState = [], tOpen = {};
function showTransfers(on) { show('transfers', on); }
$('tToggle').onclick = () => showTransfers($('transfers').classList.contains('hidden'));
$('tClose').onclick = () => showTransfers(false);
$('tClear').onclick = () => nas.clearFinished();
$('tOpenDir').onclick = () => nas.openDownloads();
nas.onRefresh(() => { cache.clear(); if (connInfo) load(true); });
nas.onTransfers(list => {
  tState = list;
  const active = list.filter(j => ['queued', 'running', 'waiting'].includes(j.state)).length;
  $('tToggle').textContent = active ? `Transfers (${active} active)` : list.length ? 'Transfers' : 'Transfers';
  drawTransfers();
});
function drawTransfers() {
  const box = $('tList');
  if (!tState.length) { box.innerHTML = '<p class="hint" style="padding:8px">No transfers yet. Drag files into the window, or use Upload.</p>'; return; }
  box.innerHTML = '';
  for (const j of [...tState].reverse()) {
    const pct = j.total ? Math.round(j.done * 100 / j.total) : (j.state === 'done' ? 100 : 0);
    const stateText = {
      queued: 'Waiting to start', running: `${j.doneCount}/${j.fileCount} files · ${human(j.done)} / ${human(j.total)}` + (j.speed ? ` · ${human(j.speed)}/s` : ''),
      waiting: 'Waiting for the NAS to come back…', paused: 'Paused', done: `Done · ${j.fileCount} file${j.fileCount === 1 ? '' : 's'} · ${human(j.total)}`,
      failed: j.error || 'Failed', cancelled: 'Cancelled',
    }[j.state];
    const d = document.createElement('div'); d.className = 'tjob ' + j.state;
    d.innerHTML = `<div class="top"><span>${j.upload ? '⬆' : '⬇'}</span><div class="grow"><b>${esc((j.move ? (j.upload ? 'Move to NAS: ' : 'Move to PC: ') : '') + j.title)}</b><small>${esc(stateText)}</small></div></div>
      <div class="bar"><i style="width:${pct}%"></i></div>`;
    const top = d.querySelector('.top');
    const btn = (label, fn, cls = 'link') => { const b = document.createElement('button'); b.className = cls; b.textContent = label; b.onclick = fn; top.append(b); };
    if (['queued', 'running', 'waiting'].includes(j.state)) btn('Pause', () => nas.pause(j.id));
    if (['paused', 'failed'].includes(j.state)) btn('Resume', () => nas.resume(j.id));
    if (!['done', 'cancelled'].includes(j.state)) btn('✕', () => nas.cancel(j.id), 'icon small');
    btn(tOpen[j.id] ? '▴' : '▾', () => { tOpen[j.id] = !tOpen[j.id]; drawTransfers(); }, 'icon small');
    if (tOpen[j.id]) {
      const fl = document.createElement('div'); fl.className = 'tfiles';
      for (const f of j.files) {
        const row = document.createElement('div');
        const mark = { done: '✔', active: '⟳', failed: '⚠', skipped: '⦸', pending: '•' }[f.state];
        row.innerHTML = `<i>${mark}</i><span title="${esc(f.name)}">${esc(f.name)}${f.state === 'active' && f.size > 0 ? ' ' + Math.round(f.done * 100 / f.size) + '%' : ''}${f.state === 'skipped' ? ' (cancelled)' : ''}${f.error ? ' - ' + esc(f.error) : ''}</span>`;
        if (['pending', 'active'].includes(f.state) && j.state !== 'cancelled') { const b = document.createElement('button'); b.className = 'icon small'; b.textContent = '✕'; b.title = 'Cancel this file'; b.onclick = () => nas.skip(j.id, f.key); row.append(b); }
        if (f.state === 'skipped' || (f.state === 'failed' && !['running', 'waiting'].includes(j.state))) { const b = document.createElement('button'); b.className = 'link'; b.textContent = f.state === 'skipped' ? 'Restore' : 'Retry'; b.onclick = () => nas.restore(j.id, f.key); row.append(b); }
        fl.append(row);
      }
      if (j.fileCount > j.files.length) { const m = document.createElement('div'); m.textContent = `…and ${j.fileCount - j.files.length} more`; fl.append(m); }
      d.append(fl);
    }
    box.append(d);
  }
}

// ================================================================ start
refreshSaved();
drawTransfers();


// ================================================================ NAS mode: this PC is the NAS
let nmState = null;
const fmtDisk = d => `${d.label ? d.label + ' ' : ''}(${d.letter}:) · ${human(d.size)}${d.free != null ? ' · ' + human(d.free) + ' free' : ''}`;
async function nmRefresh() {
  let st;
  try { st = await nas.nasState(); } catch (e) { toast(e.message); return; }
  nmState = st;
  $('nmSub').textContent = st.running ? `On · ${st.devices} device(s) connected · ${human(st.free)} free of ${human(st.total)}` : 'Off';
  $('nmSub').className = st.running ? 'ok' : '';
  $('nmPower').textContent = st.running ? 'Turn off' : 'Turn on';
  $('nmPower').classList.toggle('primary', !st.running);
  show('nmQrBox', !!st.qr); if (st.qr) $('nmQr').src = st.qr;
  $('nmConnHint').innerHTML = st.running
    ? 'On the phone open <b>Phone NAS → Connect Mode → Scan</b> and point it at this code. Phones on the same Wi-Fi can also use <b>Find a NAS nearby</b>.'
    : 'Turn the NAS on to show its QR code.';
  $('nmAddr').textContent = st.running ? `Addresses: ${st.ips.map(i => i + ':' + st.port).join(', ')}  ·  Any browser: ${st.browser}` : '';
  // shares
  $('nmShares').innerHTML = st.shares.length ? st.shares.map(s => `<div class="nm-item"><span>📁</span><div class="grow"><b>${esc(s.name)}</b><small>${esc(s.dir)}</small></div>
      <button class="icon small" data-unshare="${esc(s.name)}" title="Stop sharing">✕</button></div>`).join('')
    : '<p class="hint">Nothing shared yet - add a folder, or a whole drive.</p>';
  $('nmShares').querySelectorAll('[data-unshare]').forEach(b => b.onclick = async () => { await nas.nasRemoveShare(b.dataset.unshare); nmRefresh(); });
  // mirror
  if (st.mirror) {
    $('nmMirror').innerHTML = `<p class="hint">Files in the <b>Mirror</b> folder are kept on every disk below.</p>` + st.mirror.map(m => {
      const s = m.rebuilding ? `<span class="warn">⟳ catching up ${m.progress ? m.progress.done + ' files' : ''}…</span>`
        : !m.present ? '<span class="bad">⚠ not connected - plug it back in; it catches up by itself</span>'
        : m.inSync ? '<span class="ok">✓ up to date</span>' : '<span class="warn">waiting to catch up</span>';
      return `<div class="nm-item"><span>💽</span><div class="grow"><b>${esc(m.dir)}</b><small>${s}</small></div></div>`;
    }).join('') + `<div class="nm-row"><button id="nmMirrorOff">Turn off mirror</button></div>`;
    $('nmMirrorOff').onclick = async () => {
      if (!confirm('Turn off the mirror? The files stay in the PhoneNAS-Mirror folder on each disk.')) return;
      await nas.nasRemoveMirror(); nmRefresh();
    };
  } else {
    $('nmMirror').innerHTML = `<p class="hint">Keep every file on two (or more) hard disks at once, so a failed disk loses nothing.
      It appears to phones as a <b>Mirror</b> folder.</p><div class="nm-row"><button class="primary" id="nmMirrorSetup">Set up a mirror…</button></div>`;
    $('nmMirrorSetup').onclick = nmMirrorDialog;
  }
  // account
  if (st.account) {
    $('nmAccount').innerHTML = `<p>Phones and browsers sign in as <b>${esc(st.account)}</b> with the NAS password.</p>
      <details><summary>Change username or password</summary>${accountForm()}</details>`;
  } else {
    $('nmAccount').innerHTML = `<p class="warn">No password: anyone with the QR code (or on this network with the link) can open the shared files.</p>${accountForm()}`;
  }
  $('nmAccSave').onclick = async () => {
    try { await nas.nasSetAccount($('nmAccUser').value.trim(), $('nmAccPass').value); toast('Saved - devices sign in with this username and password'); nmRefresh(); }
    catch (e) { toast(e.message.replace(/^Error invoking remote method '[^']+': (Error: )?/, '')); }
  };
  if (document.activeElement !== $('nmName')) $('nmName').value = st.name;
  $('nmAutostart').checked = st.autostart;
  $('nmLog').textContent = st.log.join('\n') || 'Nothing yet.';
}
function accountForm() {
  return `<div class="nm-row"><input id="nmAccUser" placeholder="Username" value="${esc((nmState && nmState.account) || 'admin')}" spellcheck="false"></div>
    <div class="nm-row"><input id="nmAccPass" type="password" placeholder="Password (8+ characters)"><button class="primary" id="nmAccSave">Save</button></div>`;
}
async function nmQuickDisks() {
  const disks = await nas.nasDisks().catch(() => []);
  const shared = new Set(((nmState && nmState.shares) || []).map(s => s.dir.toUpperCase()));
  $('nmDiskQuick').innerHTML = disks.filter(d => !shared.has(d.dir.toUpperCase())).map(d =>
    `<button data-disk="${esc(d.dir)}">＋ ${esc(fmtDisk(d))}</button>`).join('');
  $('nmDiskQuick').querySelectorAll('[data-disk]').forEach(b => b.onclick = async () => { await nas.nasAddShare(b.dataset.disk); await nmRefresh(); nmQuickDisks(); });
}
async function nmMirrorDialog() {
  const disks = await nas.nasDisks().catch(() => []);
  $('mirrorDisks').innerHTML = disks.length ? disks.map(d => `<label class="disk"><input type="checkbox" value="${esc(d.dir)}"> 💽 <span>${esc(fmtDisk(d))}</span></label>`).join('')
    : '<p class="hint">No disks found.</p>';
  show('mirrorDlg');
}
$('mirrorCancel').onclick = () => show('mirrorDlg', false);
$('mirrorOk').onclick = async () => {
  const dirs = [...$('mirrorDisks').querySelectorAll('input:checked')].map(i => i.value);
  try { await nas.nasCreateMirror(dirs); show('mirrorDlg', false); toast('Mirror created - add files to the Mirror folder'); nmRefresh(); }
  catch (e) { toast(e.message.replace(/^Error invoking remote method '[^']+': (Error: )?/, '')); }
};
$('btnNasMode').onclick = () => { show('home', false); show('nasmode'); nmRefresh().then(nmQuickDisks); };
$('nmBack').onclick = () => { show('nasmode', false); show('home'); };
$('nmPower').onclick = async () => {
  $('nmPower').disabled = true;
  try { if (nmState && nmState.running) await nas.nasStop(); else await nas.nasStart(); }
  catch (e) { toast(e.message.replace(/^Error invoking remote method '[^']+': (Error: )?/, ''), 5000); }
  $('nmPower').disabled = false; nmRefresh();
};
$('nmAddShare').onclick = async () => { await nas.nasAddShare(); await nmRefresh(); nmQuickDisks(); };
$('nmNameSave').onclick = async () => { await nas.nasSetName($('nmName').value); toast('Saved'); nmRefresh(); };
$('nmAutostart').onchange = e => nas.nasSetAutostart(e.target.checked);
$('nmCopyLink').onclick = () => { if (nmState) { navigator.clipboard.writeText(nmState.link); toast('Connection link copied - paste it in Phone NAS on another device'); } };
$('nmCopyWeb').onclick = () => { if (nmState) { navigator.clipboard.writeText(nmState.browser); toast('Browser address copied'); } };
nas.onNasChanged(() => { if (!$('nasmode').classList.contains('hidden')) nmRefresh(); });
nas.onNasLog(() => { if (!$('nasmode').classList.contains('hidden')) nmRefresh(); });
setInterval(() => { if (!$('nasmode').classList.contains('hidden')) nmRefresh(); }, 5000);
