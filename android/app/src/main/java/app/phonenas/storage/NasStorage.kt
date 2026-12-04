package app.phonenas.storage

import android.content.Context
import android.graphics.Bitmap
import android.media.ThumbnailUtils
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.os.storage.StorageManager
import android.os.storage.StorageVolume
import android.util.Size
import app.phonenas.NasConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream

/** What the NAS server needs from a storage backend. Paths are "/"-rooted. */
interface NasStorage {
    val label: String
    fun isAccessible(): Boolean
    fun stat(path: String): Entry?
    fun list(path: String): List<Entry>
    fun openRead(path: String): ParcelFileDescriptor
    fun openInputStream(path: String): InputStream
    /** Returns the final path (may differ if renamed to avoid a clash) and a stream to write. */
    fun openWrite(path: String, overwrite: Boolean = true): Pair<String, OutputStream>
    /** Append to an existing file (resumable uploads). */
    fun openAppend(path: String): OutputStream
    fun mkdir(path: String): Entry
    fun delete(path: String)
    fun rename(path: String, newName: String): String
    fun move(from: String, to: String, overwrite: Boolean)
    fun copy(from: String, to: String, overwrite: Boolean)
    fun thumbnail(path: String, size: Int): ByteArray?
    /** (free, total) across everything shared. */
    fun space(): Pair<Long, Long>
    /** (free, total) of the drive holding [path]. */
    fun spaceFor(path: String): Pair<Long, Long> = space()
}

/** A plain directory, used with "All files access" (much faster than the Storage Access Framework). */
class FileStorage(private val root: File, override val label: String, private val ctx: Context? = null) : NasStorage {
    fun fileOf(path: String): File = f(path)

    private fun f(path: String): File {
        val parts = SafStorage.split(path)
        return if (parts.isEmpty()) root else File(root, parts.joinToString(File.separator))
    }

    private fun entry(file: File, name: String = file.name): Entry {
        val dir = file.isDirectory
        return Entry(name, file.path, dir, if (dir) 0 else file.length(), file.lastModified(),
            if (dir) android.provider.DocumentsContract.Document.MIME_TYPE_DIR else SafStorage.mimeOf(file.name))
    }

    override fun isAccessible() = root.isDirectory && root.canRead()

    override fun stat(path: String): Entry? {
        val file = f(path)
        if (!file.exists()) return null
        return entry(file, if (SafStorage.split(path).isEmpty()) "" else file.name)
    }

    override fun list(path: String): List<Entry> {
        val d = f(path)
        if (!d.exists()) throw StorageException(404, "Not found")
        if (!d.isDirectory) throw StorageException(400, "Not a folder")
        val out = ArrayList<Entry>()
        if (Build.VERSION.SDK_INT < 26) {
            // Android 7: no java.nio.file - plain File listing
            val kids = d.listFiles() ?: throw StorageException(403, "Can't read this folder")
            for (k in kids) out.add(Entry(k.name, k.path, k.isDirectory, if (k.isDirectory) 0 else k.length(), k.lastModified(),
                if (k.isDirectory) android.provider.DocumentsContract.Document.MIME_TYPE_DIR else SafStorage.mimeOf(k.name)))
            return out
        }
        try {
            java.nio.file.Files.newDirectoryStream(d.toPath()).use { ds ->
                for (p in ds) {
                    val a = try {
                        java.nio.file.Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes::class.java)
                    } catch (_: Exception) { continue }
                    val name = p.fileName.toString()
                    out.add(Entry(name, p.toString(), a.isDirectory, if (a.isDirectory) 0 else a.size(), a.lastModifiedTime().toMillis(),
                        if (a.isDirectory) android.provider.DocumentsContract.Document.MIME_TYPE_DIR else SafStorage.mimeOf(name)))
                }
            }
        } catch (e: java.nio.file.AccessDeniedException) {
            throw StorageException(403, "Can't read this folder")
        }
        return out
    }

    override fun openRead(path: String): ParcelFileDescriptor {
        val file = f(path)
        if (!file.isFile) throw StorageException(404, "Not found")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun openInputStream(path: String): InputStream {
        val file = f(path)
        if (!file.isFile) throw StorageException(404, "Not found")
        return FileInputStream(file)
    }

    override fun openWrite(path: String, overwrite: Boolean): Pair<String, OutputStream> {
        val parts = SafStorage.split(path)
        if (parts.isEmpty()) throw StorageException(400, "Bad path")
        val parent = f("/" + parts.dropLast(1).joinToString("/"))
        if (!parent.isDirectory) throw StorageException(409, "Parent folder missing")
        var file = File(parent, parts.last())
        if (file.isDirectory) throw StorageException(409, "A folder with that name exists")
        if (file.exists() && !overwrite) {
            val name = parts.last()
            val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
            var i = 1
            while (file.exists()) { file = File(parent, "${name.substring(0, dot)} ($i)${name.substring(dot)}"); i++ }
        }
        val os = try { FileOutputStream(file) } catch (e: Exception) { throw StorageException(403, "Can't write here: ${e.message}") }
        return ("/" + (parts.dropLast(1) + file.name).joinToString("/")) to os
    }

    override fun openAppend(path: String): OutputStream {
        val file = f(path)
        if (!file.isFile) throw StorageException(404, "Not found")
        return FileOutputStream(file, true)
    }

    override fun mkdir(path: String): Entry {
        val d = f(path)
        if (d.exists()) throw StorageException(405, "Already exists")
        if (!d.parentFile!!.isDirectory) throw StorageException(409, "Parent folder missing")
        if (!d.mkdir()) throw StorageException(403, "Can't create folder here")
        return entry(d)
    }

    override fun delete(path: String) {
        if (SafStorage.split(path).isEmpty()) throw StorageException(403, "Cannot delete the root")
        val file = f(path)
        if (!file.exists()) throw StorageException(404, "Not found")
        if (!file.deleteRecursively()) throw StorageException(403, "Delete failed")
    }

    override fun rename(path: String, newName: String): String {
        SafStorage.validName(newName)
        val parts = SafStorage.split(path)
        if (parts.isEmpty()) throw StorageException(403, "Cannot rename the root")
        val src = f(path)
        val dst = File(src.parentFile, newName)
        if (dst.exists()) throw StorageException(409, "That name is taken")
        if (!src.renameTo(dst)) throw StorageException(500, "Rename failed")
        return "/" + (parts.dropLast(1) + newName).joinToString("/")
    }

    override fun move(from: String, to: String, overwrite: Boolean) {
        val f = SafStorage.split(from); val t = SafStorage.split(to)
        if (f.isEmpty() || t.isEmpty()) throw StorageException(403, "Cannot move the root")
        if (t.size > f.size && t.subList(0, f.size) == f) throw StorageException(409, "Cannot move into itself")
        val src = f(from); val dst = f(to)
        if (!src.exists()) throw StorageException(404, "Not found")
        if (dst.exists()) { if (!overwrite) throw StorageException(412, "Destination exists"); dst.deleteRecursively() }
        if (!dst.parentFile!!.isDirectory) throw StorageException(409, "Destination folder missing")
        if (!src.renameTo(dst)) { src.copyRecursively(dst, true); src.deleteRecursively() }
    }

    override fun copy(from: String, to: String, overwrite: Boolean) {
        val src = f(from); val dst = f(to)
        if (!src.exists()) throw StorageException(404, "Not found")
        if (dst.exists() && !overwrite) throw StorageException(412, "Destination exists")
        src.copyRecursively(dst, overwrite)
    }

    /** Android 7-9: decode a small copy of the photo (no ThumbnailUtils file API there). */
    private fun oldImageThumb(file: java.io.File, size: Int): Bitmap? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.path, o)
        var sample = 1
        while (o.outWidth / (sample * 2) >= size && o.outHeight / (sample * 2) >= size) sample *= 2
        return android.graphics.BitmapFactory.decodeFile(file.path, android.graphics.BitmapFactory.Options().apply { inSampleSize = sample })
    }

    override fun thumbnail(path: String, size: Int): ByteArray? {
        val file = f(path)
        val mime = SafStorage.mimeOf(file.name)
        // Photos/videos the phone's gallery already indexed have a ready-made thumbnail: ~instant.
        ctx?.let { c -> galleryThumb(c, file, size)?.let { return it } }
        val bmp: Bitmap = try {
            when {
                mime.startsWith("image/") ->
                    if (Build.VERSION.SDK_INT >= 29) ThumbnailUtils.createImageThumbnail(file, Size(size, size), null)
                    else oldImageThumb(file, size) ?: return null
                mime.startsWith("video/") ->
                    if (Build.VERSION.SDK_INT >= 29) ThumbnailUtils.createVideoThumbnail(file, Size(size, size), null)
                    else @Suppress("DEPRECATION") ThumbnailUtils.createVideoThumbnail(file.path, android.provider.MediaStore.Images.Thumbnails.MINI_KIND) ?: return null
                else -> return null
            }
        } catch (_: Exception) {
            // Camera RAW (CR2/NEF/ARW...) and others Android can't decode: use the JPEG preview stored inside.
            return try { androidx.exifinterface.media.ExifInterface(file).thumbnailBytes } catch (_: Exception) { null }
        }
        return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
    }

    override fun space(): Pair<Long, Long> = try {
        StatFs(root.path).let { it.availableBytes to it.totalBytes }
    } catch (_: Exception) { 0L to 0L }

    private fun galleryThumb(c: Context, file: File, size: Int): ByteArray? {
        val t0 = System.nanoTime()
        val r = galleryThumb0(c, file, size)
        if (app.phonenas.BuildConfig.DEBUG) android.util.Log.d("NasThumb", "gallery ${if (r != null) "HIT" else "miss"} ${(System.nanoTime() - t0) / 1_000_000} ms ${file.name}")
        return r
    }

    private fun galleryThumb0(c: Context, file: File, size: Int): ByteArray? = try {
        val filesUri = android.provider.MediaStore.Files.getContentUri("external")
        @Suppress("DEPRECATION")
        val id = c.contentResolver.query(
            filesUri, arrayOf(android.provider.MediaStore.MediaColumns._ID),
            "${android.provider.MediaStore.MediaColumns.DATA}=?", arrayOf(file.absolutePath), null,
        )?.use { cur -> if (cur.moveToFirst()) cur.getLong(0) else null }
        id?.let {
            // Thumbnails are served for image/video item URIs (not the generic "files" URI).
            val mediaUri = if (SafStorage.mimeOf(file.name).startsWith("video/")) android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                else android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            if (Build.VERSION.SDK_INT < 29) return null
            val bmp = c.contentResolver.loadThumbnail(android.content.ContentUris.withAppendedId(mediaUri, it), Size(size, size), null)
            ByteArrayOutputStream().also { o -> bmp.compress(Bitmap.CompressFormat.JPEG, 80, o) }.toByteArray()
        }
    } catch (e: Exception) {
        if (app.phonenas.BuildConfig.DEBUG) android.util.Log.d("NasThumb", "gallery error ${e}")
        null
    }
}

/** A mounted drive: internal storage, microSD card or USB SSD/HDD. */
data class Drive(val id: String, val name: String, val kind: String, val dir: File, val free: Long, val total: Long)

object Drives {
    @Volatile private var cached: List<Drive> = emptyList()
    @Volatile private var cachedAt = 0L

    /** Every mounted, readable storage volume (cached for 2 s - it's asked on every file operation). */
    fun list(ctx: Context): List<Drive> {
        val now = System.currentTimeMillis()
        if (now - cachedAt < 2000) return cached
        return scan(ctx).also { cached = it; cachedAt = now }
    }

    private fun scan(ctx: Context): List<Drive> {
        if (Build.VERSION.SDK_INT < 30) return scanOld(ctx)
        val sm = ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val used = HashMap<String, Int>()
        return sm.storageVolumes.mapNotNull { v: StorageVolume ->
            if (v.state != Environment.MEDIA_MOUNTED) return@mapNotNull null
            val dir = v.directory ?: return@mapNotNull null
            val kind = when {
                v.isPrimary -> "internal"
                isUsb(dir, v, ctx) -> "usb"
                else -> "sd"
            }
            var name = when (kind) {
                "internal" -> "Internal storage"
                "sd" -> "SD card"
                else -> v.getDescription(ctx).takeIf { it.isNotBlank() } ?: "USB drive"
            }.replace('/', '-')
            val n = (used[name] ?: 0) + 1; used[name] = n
            if (n > 1) name = "$name $n"
            val (free, total) = try { StatFs(dir.path).let { it.availableBytes to it.totalBytes } } catch (_: Exception) { 0L to 0L }
            Drive(v.uuid ?: "primary", name, kind, dir, free, total)
        }
    }

    /** Android 7-10: the volume roots come from the app's own folders on each volume. */
    private fun scanOld(ctx: Context): List<Drive> {
        val sm = ctx.getSystemService(Context.STORAGE_SERVICE) as StorageManager
        val used = HashMap<String, Int>()
        return ctx.getExternalFilesDirs(null).filterNotNull().mapNotNull { appDir ->
            val dir = java.io.File(appDir.path.substringBefore("/Android/data/"))
            if (!dir.canRead()) return@mapNotNull null
            val v = try { sm.getStorageVolume(dir) } catch (_: Exception) { null }
            val primary = v?.isPrimary ?: (dir.path == Environment.getExternalStorageDirectory().path)
            val kind = when { primary -> "internal"; v != null && isUsb(dir, v, ctx) -> "usb"; else -> "sd" }
            var name = when (kind) {
                "internal" -> "Internal storage"
                "sd" -> "SD card"
                else -> v?.getDescription(ctx)?.takeIf { it.isNotBlank() } ?: "USB drive"
            }.replace('/', '-')
            val n = (used[name] ?: 0) + 1; used[name] = n
            if (n > 1) name = "$name $n"
            val (free, total) = try { StatFs(dir.path).let { it.availableBytes to it.totalBytes } } catch (_: Exception) { 0L to 0L }
            Drive(v?.uuid ?: if (primary) "primary" else dir.name, name, kind, dir, free, total)
        }
    }

    // Android labels microSD cards "SD card" (sometimes with the brand); anything else removable is USB.
    /**
     * SD card or USB drive? Android names volumes differently per brand ("SD card", "SanDisk", "disk"...), so we
     * use the block device instead: /proc/self/mounts shows "/dev/block/vold/public:MAJOR,MINOR /mnt/media_rw/UUID".
     * Major 179 = MMC/SD slot, 8/65-71/128-135 = USB (SCSI) disks. Unknown -> fall back to the name.
     */
    private fun isUsb(dir: File, v: StorageVolume, ctx: Context): Boolean {
        val uuid = v.uuid
        if (uuid != null) try {
            File("/proc/self/mounts").readLines().firstOrNull { it.contains("/mnt/media_rw/$uuid ") && it.contains("/dev/block/vold/public:") }?.let { line ->
                val major = line.substringAfter("public:").substringBefore(',').toIntOrNull()
                when (major) {
                    179 -> return false
                    8, in 65..71, in 128..135 -> return true
                }
            }
        } catch (_: Exception) {}
        val d = v.getDescription(ctx).lowercase()
        return !(d.contains("sd") || d.contains("card") || d.contains("disk") && !d.contains("usb"))
    }
}

/**
 * "All files access" mode: the NAS root lists each shared drive as a folder, e.g.
 * /Internal storage, /SD card, /Samsung T7 - and a drive plugged in later appears automatically.
 * Drives that belong to a RAID mirror are hidden and shown together as one "/Mirror" drive.
 */
/**
 * How fast each drive takes new files, so phones can be told when a folder is on a slow one (an SD card can be
 * 15x slower than internal storage: measured 22 vs 320 MB/s on a TECNO). A 32 MB test file is written, forced onto
 * the card, timed and deleted - once a week per drive, in the background.
 */
object DriveSpeed {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("drivespeed", Context.MODE_PRIVATE)
    fun get(ctx: Context, d: Drive): Int? = prefs(ctx).getInt("mbs_${d.id}", -1).takeIf { it > 0 }
    fun measureAll(ctx: Context) {
        val app = ctx.applicationContext
        Thread({
            val p = prefs(app)
            for (d in try { Drives.list(app) } catch (_: Exception) { emptyList() }) {
                val now = System.currentTimeMillis()
                if (now - p.getLong("at_${d.id}", 0) < 7L * 24 * 3600_000 && p.getInt("mbs_${d.id}", -1) > 0) continue
                if (d.free in 1 until 200L * 1024 * 1024) continue // nearly full: don't take the space
                val f = File(d.dir, ".phonenas-speedtest")
                try {
                    val buf = ByteArray(1 shl 20)
                    val t0 = System.nanoTime()
                    java.io.FileOutputStream(f).use { o -> repeat(32) { o.write(buf) }; o.fd.sync() }
                    val ms = ((System.nanoTime() - t0) / 1_000_000).coerceAtLeast(1)
                    p.edit().putInt("mbs_${d.id}", (32_000L / ms).toInt().coerceAtLeast(1)).putLong("at_${d.id}", now).apply()
                } catch (_: Exception) {
                } finally { f.delete() }
            }
        }, "drive-speed").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }
}

class VolumesStorage(private val ctx: Context, private val excluded: Set<String>) : NasStorage {
    @Volatile private var cache: List<Drive> = emptyList()
    @Volatile private var cacheAt = 0L
    private val mirror = MirrorStorage(ctx)

    private fun mirrorOn() = Raid.members(ctx).isNotEmpty()

    /** Individually shared drives (not excluded, not part of the mirror). */
    fun drives(): List<Drive> {
        val now = System.currentTimeMillis()
        if (now - cacheAt > 3000) {
            val members = Raid.members(ctx).toSet()
            cache = Drives.list(ctx).filter { it.id !in excluded && it.id !in members }
            cacheAt = now
        }
        return cache
    }

    /** Top-level folders: the mirror (if any) followed by each drive. */
    fun topNames(): List<String> = (if (mirrorOn()) listOf(Raid.POOL_NAME) else emptyList()) + drives().map { it.name }

    override val label: String
        get() = topNames().joinToString(" + ").ifEmpty { "No drives" }

    override fun isAccessible() = StorageFactory.hasAllFilesAccess() && topNames().isNotEmpty()

    /** Split "/Drive name/rest" into that drive's storage and the rest of the path. */
    private fun at(path: String): Pair<NasStorage, String>? {
        val parts = SafStorage.split(path)
        if (parts.isEmpty()) return null
        val rest = "/" + parts.drop(1).joinToString("/")
        if (parts[0] == Raid.POOL_NAME && mirrorOn()) return mirror to rest
        val d = drives().firstOrNull { it.name == parts[0] } ?: throw StorageException(404, "Drive not connected: ${parts[0]}")
        return FileStorage(d.dir, d.name, ctx) to rest
    }

    private fun isDriveRoot(path: String) = SafStorage.split(path).size == 1

    override fun stat(path: String): Entry? {
        val a = at(path) ?: return Entry("", "/", true, 0, System.currentTimeMillis(), android.provider.DocumentsContract.Document.MIME_TYPE_DIR)
        return try { a.first.stat(a.second)?.let { if (isDriveRoot(path)) it.copy(name = SafStorage.split(path)[0]) else it } } catch (_: StorageException) { null }
    }

    override fun list(path: String): List<Entry> {
        val a = at(path) ?: return topNames().map {
            Entry(it, "/$it", true, 0, System.currentTimeMillis(), android.provider.DocumentsContract.Document.MIME_TYPE_DIR)
        }
        return a.first.list(a.second)
    }

    private fun need(path: String, what: String): Pair<NasStorage, String> =
        at(path) ?: throw StorageException(403, "Pick a drive folder first ($what)")

    override fun openRead(path: String) = need(path, "read").let { it.first.openRead(it.second) }
    override fun openInputStream(path: String) = need(path, "read").let { it.first.openInputStream(it.second) }
    override fun openWrite(path: String, overwrite: Boolean): Pair<String, OutputStream> {
        if (SafStorage.split(path).size < 2) throw StorageException(403, "Open a drive, then upload into it")
        val (fs, rest) = need(path, "upload")
        val drive = SafStorage.split(path)[0]
        val (p, os) = fs.openWrite(rest, overwrite)
        return "/$drive$p" to os
    }

    override fun openAppend(path: String): OutputStream = need(path, "upload").let { it.first.openAppend(it.second) }

    override fun mkdir(path: String): Entry {
        if (SafStorage.split(path).size < 2) throw StorageException(403, "Drives can't be created here - open a drive first")
        return need(path, "mkdir").let { it.first.mkdir(it.second) }
    }

    override fun delete(path: String) {
        if (SafStorage.split(path).size < 2) throw StorageException(403, "Drives can't be deleted")
        need(path, "delete").let { it.first.delete(it.second) }
    }

    override fun rename(path: String, newName: String): String {
        if (SafStorage.split(path).size < 2) throw StorageException(403, "Drives can't be renamed")
        val drive = SafStorage.split(path)[0]
        return "/$drive" + need(path, "rename").let { it.first.rename(it.second, newName) }
    }

    override fun move(from: String, to: String, overwrite: Boolean) {
        if (SafStorage.split(from).size < 2) throw StorageException(403, "Drives can't be moved")
        if (SafStorage.split(to).size < 2) throw StorageException(403, "Choose a folder inside a drive (e.g. Internal storage)")
        val (fa, fr) = need(from, "move"); val (_, tr) = need(to, "move")
        if (SafStorage.split(from)[0] == SafStorage.split(to)[0]) fa.move(fr, tr, overwrite)
        else { copy(from, to, overwrite); delete(from) } // across drives
    }

    override fun copy(from: String, to: String, overwrite: Boolean) {
        if (SafStorage.split(to).size < 2) throw StorageException(403, "Choose a folder inside a drive (e.g. Internal storage)")
        val (fa, fr) = need(from, "copy"); val (ta, tr) = need(to, "copy")
        val src = fa.stat(fr) ?: throw StorageException(404, "Not found")
        if (src.isDir) {
            if (ta.stat(tr) == null) ta.mkdir(tr)
            for (c in fa.list(fr)) copy("$from/${c.name}", "$to/${c.name}", overwrite)
        } else {
            fa.openInputStream(fr).use { i -> ta.openWrite(tr, overwrite).second.use { o -> i.copyTo(o, 256 * 1024) } }
        }
    }

    override fun thumbnail(path: String, size: Int) = need(path, "thumb").let { it.first.thumbnail(it.second, size) }

    override fun space(): Pair<Long, Long> {
        val m = if (mirrorOn()) mirror.space() else 0L to 0L
        return drives().fold(m) { acc, d -> (acc.first + d.free) to (acc.second + d.total) }
    }

    override fun spaceFor(path: String): Pair<Long, Long> {
        val parts = SafStorage.split(path)
        if (parts.isEmpty()) return space()
        if (parts[0] == Raid.POOL_NAME && mirrorOn()) return mirror.space()
        val d = drives().firstOrNull { it.name == parts[0] } ?: return space()
        return d.free to d.total
    }
}

object StorageFactory {
    /** Set once at start-up (old Android checks a runtime permission, which needs a context). */
    @Volatile var appContext: Context? = null

    fun hasAllFilesAccess(): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> Environment.isExternalStorageManager()
        // Android 9 and older: the storage permission gives access to every file
        Build.VERSION.SDK_INT < 29 -> appContext?.let {
            androidx.core.content.ContextCompat.checkSelfPermission(it, android.Manifest.permission.WRITE_EXTERNAL_STORAGE) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
        } == true
        else -> false
    }

    /** The storage NAS Mode should serve, based on settings and granted permissions. */
    fun build(ctx: Context, cfg: NasConfig = NasConfig(ctx)): NasStorage? {
        if (cfg.storageMode == "all" && hasAllFilesAccess()) return VolumesStorage(ctx.applicationContext, cfg.excludedDrives)
        val root = cfg.rootUri ?: return null
        return try { SafStorage(ctx, Uri.parse(root)) } catch (_: Exception) { null }
    }
}
