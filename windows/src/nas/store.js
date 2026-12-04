// Phone NAS for Windows - what the NAS serves: the shared folders/drives, plus an optional RAID 1 "Mirror"
// spread over several disks. Paths look like the phone NAS's: "/<share name>/folder/file".
const fs = require('fs');
const fsp = fs.promises;
const path = require('path');
const { pipeline } = require('stream/promises');

const POOL = 'PhoneNAS-Mirror';      // folder that holds the mirror on each member disk
const META = '.phonenas-mirror.json'; // { gen } - how up to date this member is
const MIRROR = 'Mirror';              // the mirror's name at the top level
const PARTIAL = '.phonenas-partial';

class NasError extends Error { constructor(status, msg) { super(msg); this.status = status; } }

const MIME = {
  jpg: 'image/jpeg', jpeg: 'image/jpeg', png: 'image/png', gif: 'image/gif', webp: 'image/webp', heic: 'image/heic', heif: 'image/heif',
  bmp: 'image/bmp', svg: 'image/svg+xml', dng: 'image/x-adobe-dng', cr2: 'image/x-canon-cr2', nef: 'image/x-nikon-nef', arw: 'image/x-sony-arw',
  mp4: 'video/mp4', m4v: 'video/mp4', mkv: 'video/x-matroska', webm: 'video/webm', mov: 'video/quicktime', avi: 'video/x-msvideo',
  wmv: 'video/x-ms-wmv', ts: 'video/mp2t', '3gp': 'video/3gpp', flv: 'video/x-flv',
  mp3: 'audio/mpeg', m4a: 'audio/mp4', aac: 'audio/aac', flac: 'audio/flac', wav: 'audio/wav', ogg: 'audio/ogg', opus: 'audio/opus',
  pdf: 'application/pdf', txt: 'text/plain', md: 'text/markdown', csv: 'text/csv', json: 'application/json', html: 'text/html',
  zip: 'application/zip', rar: 'application/vnd.rar', '7z': 'application/x-7z-compressed', apk: 'application/vnd.android.package-archive',
  doc: 'application/msword', docx: 'application/vnd.openxmlformats-officedocument.wordprocessingml.document',
  xls: 'application/vnd.ms-excel', xlsx: 'application/vnd.openxmlformats-officedocument.spreadsheetml.sheet',
  ppt: 'application/vnd.ms-powerpoint', pptx: 'application/vnd.openxmlformats-officedocument.presentationml.presentation',
  srt: 'application/x-subrip', vtt: 'text/vtt',
};
const mimeOf = name => MIME[(name.split('.').pop() || '').toLowerCase()] || 'application/octet-stream';

/** "/a/b/../c" -> ["a","c"]; never escapes upwards. */
function split(p) {
  const out = [];
  for (const s of String(p || '/').replace(/\\/g, '/').split('/')) {
    if (!s || s === '.') continue;
    if (s === '..') { out.pop(); continue; }
    out.push(s);
  }
  return out;
}
const join = parts => '/' + parts.join('/');

class Store {
  /** cfg(): { shares: [{name, dir}], mirror: { members: [dir...] } | null } */
  constructor(cfg) {
    this.cfg = cfg;
    this.rebuilding = null; // { from, to, done, total }
    this.timer = setInterval(() => this.checkMirror().catch(() => {}), 60_000);
    setTimeout(() => this.checkMirror().catch(() => {}), 5000);
  }
  stop() { clearInterval(this.timer); }

  // ------------------------------------------------------------ mirror (RAID 1)
  members() { return (this.cfg().mirror && this.cfg().mirror.members) || []; }
  mirrorOn() { return this.members().length > 0; }
  pool(m) { return path.join(m, POOL); }
  present() { return this.members().filter(m => { try { return fs.statSync(m).isDirectory(); } catch { return false; } }); }
  gen(m) { try { return JSON.parse(fs.readFileSync(path.join(this.pool(m), META), 'utf8')).gen || 0; } catch { return 0; } }
  setGen(m, g) { try { fs.mkdirSync(this.pool(m), { recursive: true }); fs.writeFileSync(path.join(this.pool(m), META), JSON.stringify({ gen: g })); } catch {} }
  /** Members that hold the latest data. */
  inSync() {
    const p = this.present(); if (!p.length) return [];
    const max = Math.max(...p.map(m => this.gen(m)));
    return p.filter(m => this.gen(m) === max && !(this.rebuilding && this.rebuilding.to === m));
  }
  /** After a change: everyone present (and not mid-rebuild) is now at the new generation. */
  bump() {
    const p = this.present(); if (!p.length) return;
    const g = Math.max(...p.map(m => this.gen(m))) + 1;
    for (const m of this.inSync()) this.setGen(m, g);
  }
  mirrorStatus() {
    const all = this.members(), present = this.present(), sync = this.inSync();
    return all.map(m => ({ dir: m, present: present.includes(m), inSync: sync.includes(m),
      rebuilding: !!(this.rebuilding && this.rebuilding.to === m), progress: this.rebuilding && this.rebuilding.to === m ? this.rebuilding : null }));
  }

  /** Bring a member that was away (or new) up to date from an in-sync one: copy what differs, drop what's gone. */
  async checkMirror() {
    if (!this.mirrorOn() || this.rebuilding) return;
    const src = this.inSync()[0]; if (!src) return;
    const g = this.gen(src);
    const stale = this.present().find(m => this.gen(m) < g);
    if (!stale) return;
    this.rebuilding = { from: src, to: stale, done: 0, total: 0 };
    try {
      const sync = async (a, b) => {
        await fsp.mkdir(b, { recursive: true });
        const want = await fsp.readdir(a, { withFileTypes: true });
        const have = new Map((await fsp.readdir(b, { withFileTypes: true }).catch(() => [])).map(d => [d.name, d]));
        for (const d of want) {
          if (d.name === META) continue;
          const pa = path.join(a, d.name), pb = path.join(b, d.name);
          have.delete(d.name);
          if (d.isDirectory()) { await sync(pa, pb); continue; }
          const sa = await fsp.stat(pa); const sb = await fsp.stat(pb).catch(() => null);
          this.rebuilding.total++;
          if (!sb || sb.size !== sa.size || Math.abs(sb.mtimeMs - sa.mtimeMs) > 2000) {
            await fsp.copyFile(pa, pb); await fsp.utimes(pb, sa.atime, sa.mtime);
          }
          this.rebuilding.done++;
        }
        for (const [name] of have) if (name !== META) await fsp.rm(path.join(b, name), { recursive: true, force: true });
      };
      await sync(this.pool(src), this.pool(stale));
      this.setGen(stale, this.gen(src));
    } finally { this.rebuilding = null; }
    setTimeout(() => this.checkMirror().catch(() => {}), 1000); // another member waiting?
  }

  /** Make a mirror from these disks. The one with the most data becomes the source; the others catch up. */
  createMirror(members) {
    for (const m of members) fs.mkdirSync(this.pool(m), { recursive: true });
    const size = m => { let n = 0; try { for (const f of fs.readdirSync(this.pool(m))) if (f !== META) n++; } catch {} return n; };
    const src = members.slice().sort((a, b) => size(b) - size(a))[0];
    for (const m of members) this.setGen(m, m === src ? Math.max(1, this.gen(m)) : 0);
  }

  // ------------------------------------------------------------ paths
  tops() {
    const t = (this.cfg().shares || []).map(s => ({ name: s.name, dir: s.dir }));
    if (this.mirrorOn()) t.unshift({ name: MIRROR, dir: null, mirror: true });
    return t;
  }
  /** NAS path -> where it lives: { top, rel(parts), real (for reads), all (for writes) } */
  where(p) {
    const parts = split(p);
    if (!parts.length) return { root: true, parts };
    const top = this.tops().find(t => t.name === parts[0]);
    if (!top) throw new NasError(404, 'Not found');
    const rel = parts.slice(1);
    if (top.mirror) {
      const src = this.inSync()[0];
      if (!src) throw new NasError(503, 'The mirror disks are not connected');
      const real = path.join(this.pool(src), ...rel);
      const writable = this.present().filter(m => !(this.rebuilding && this.rebuilding.to === m)).map(m => path.join(this.pool(m), ...rel));
      return { top, rel, parts, real, all: writable, mirror: true };
    }
    const base = path.resolve(top.dir);
    const real = path.resolve(base, ...rel);
    if (real !== base && !real.startsWith(base.endsWith(path.sep) ? base : base + path.sep)) throw new NasError(403, 'Not allowed');
    return { top, rel, parts, real, all: [real] };
  }

  // ------------------------------------------------------------ reads
  entry(name, st) {
    const dir = st.isDirectory();
    return { name, dir, size: dir ? 0 : st.size, mtime: Math.round(st.mtimeMs), mime: dir ? 'vnd.android.document/directory' : mimeOf(name) };
  }
  async list(p) {
    const w = this.where(p);
    if (w.root) {
      const out = [];
      for (const t of this.tops()) {
        let mtime = Date.now();
        try { mtime = (await fsp.stat(t.mirror ? this.pool(this.inSync()[0]) : t.dir)).mtimeMs; } catch {}
        out.push({ name: t.name, dir: true, size: 0, mtime: Math.round(mtime), mime: 'vnd.android.document/directory' });
      }
      return out;
    }
    let names;
    try { names = await fsp.readdir(w.real); } catch (e) { throw new NasError(e.code === 'ENOENT' ? 404 : 403, e.code === 'ENOENT' ? 'Not found' : "Can't read this folder"); }
    const out = [];
    for (const n of names) {
      if (w.mirror && w.rel.length === 0 && n === META) continue;
      if (n === 'System Volume Information' || n === '$RECYCLE.BIN' || n.toLowerCase() === 'pagefile.sys' || n.toLowerCase() === 'hiberfil.sys') continue;
      if (!w.mirror && w.rel.length === 0 && n === POOL && this.members().some(m => path.resolve(m) === path.resolve(w.real))) continue; // raw mirror copy
      try { out.push(this.entry(n, await fsp.stat(path.join(w.real, n)))); } catch {}
    }
    return out;
  }
  async stat(p) {
    const w = this.where(p);
    if (w.root) return { name: '', dir: true, size: 0, mtime: Date.now(), mime: 'vnd.android.document/directory' };
    try { return this.entry(w.parts[w.parts.length - 1], await fsp.stat(w.real)); } catch { return null; }
  }
  realPath(p) { return this.where(p).real; }

  // ------------------------------------------------------------ writes (mirror: on every disk)
  /** A stream that writes the file everywhere it belongs. */
  createWrite(p, append = false) {
    const w = this.where(p);
    if (w.root || !w.rel.length) throw new NasError(400, 'Choose a folder inside a share');
    const streams = w.all.map(f => { fs.mkdirSync(path.dirname(f), { recursive: true }); return fs.createWriteStream(f, { flags: append ? 'a' : 'w' }); });
    if (streams.length === 1) { if (w.mirror) streams[0].on('finish', () => this.bump()); return streams[0]; }
    const { Writable } = require('stream');
    let finished = 0;
    const tee = new Writable({
      highWaterMark: 1 << 20,
      write(chunk, _enc, cb) {
        let left = streams.length, err = null;
        for (const s of streams) s.write(chunk, e => { err = err || e; if (--left === 0) cb(err); });
      },
      final: cb => { let left = streams.length; for (const s of streams) s.end(() => { if (--left === 0) cb(); }); },
      destroy: (e, cb) => { for (const s of streams) s.destroy(); cb(e); },
    });
    tee.on('finish', () => { if (++finished) this.bump(); });
    return tee;
  }
  async everywhere(p, op) {
    const w = this.where(p);
    if (w.root || !w.rel.length) throw new NasError(400, "Can't change the top level");
    for (const f of w.all) await op(f, w);
    if (w.mirror) this.bump();
    return w;
  }
  async mkdir(p) { await this.everywhere(p, f => fsp.mkdir(f, { recursive: true })); }
  async delete(p) { await this.everywhere(p, f => fsp.rm(f, { recursive: true, force: true })); }
  async rename(p, newName) {
    if (!newName || /[\\/:*?"<>|]/.test(newName)) throw new NasError(400, 'That name has characters Windows does not allow');
    const parts = split(p);
    const to = join([...parts.slice(0, -1), newName]);
    if (await this.stat(to)) throw new NasError(409, 'Something with that name is already there');
    await this.everywhere(p, async (f) => fsp.rename(f, path.join(path.dirname(f), newName)));
    return to;
  }
  async copyTree(a, b) {
    const st = await fsp.stat(a);
    if (st.isDirectory()) {
      await fsp.mkdir(b, { recursive: true });
      for (const n of await fsp.readdir(a)) await this.copyTree(path.join(a, n), path.join(b, n));
    } else { await fsp.mkdir(path.dirname(b), { recursive: true }); await fsp.copyFile(a, b); await fsp.utimes(b, st.atime, st.mtime); }
  }
  async copy(from, to, overwrite) {
    const a = this.where(from), b = this.where(to);
    if (!overwrite && await this.stat(to)) throw new NasError(409, 'Already there');
    if (overwrite) await this.delete(to).catch(() => {});
    for (const dest of b.all) await this.copyTree(a.real, dest);
    if (b.mirror) this.bump();
  }
  async move(from, to, overwrite) {
    const a = this.where(from), b = this.where(to);
    if (!overwrite && await this.stat(to)) throw new NasError(409, 'Already there');
    if (overwrite) await this.delete(to).catch(() => {});
    if (a.mirror === b.mirror && a.top.name === b.top.name) {
      // same share / same mirror: a plain rename on each disk
      for (let i = 0; i < a.all.length; i++) { await fsp.mkdir(path.dirname(b.all[i]), { recursive: true }); await fsp.rename(a.all[i], b.all[i]); }
      if (a.mirror) this.bump();
      return;
    }
    await this.copy(from, to, false);
    await this.delete(from);
  }

  // ------------------------------------------------------------ space
  space(p = '/') {
    const free = dir => { try { const s = fs.statfsSync(dir); return [s.bavail * s.bsize, s.blocks * s.bsize]; } catch { return [0, 0]; } };
    const parts = split(p);
    if (parts.length) {
      try {
        const w = this.where(p);
        if (w.mirror) { const ps = this.present().map(m => free(m)); return ps.length ? [Math.min(...ps.map(x => x[0])), Math.min(...ps.map(x => x[1]))] : [0, 0]; }
        return free(w.top.dir);
      } catch {}
    }
    let f = 0, t = 0;
    const seen = new Set();
    for (const s of this.tops()) {
      const [a, b] = s.mirror ? this.space('/' + MIRROR) : free(s.dir);
      const key = s.mirror ? 'mirror' : path.parse(path.resolve(s.dir)).root;
      if (seen.has(key)) continue; seen.add(key);
      f += a; t += b;
    }
    return [f, t];
  }
  label() { return this.tops().map(t => t.name).join(' + ') || 'Nothing shared yet'; }
}

module.exports = { Store, NasError, mimeOf, split, join, PARTIAL, MIRROR, POOL };
