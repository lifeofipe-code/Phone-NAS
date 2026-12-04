package app.phonenas.storage

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Point
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.StatFs
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.webkit.MimeTypeMap
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap

data class Entry(
    val name: String,
    val docId: String,
    val isDir: Boolean,
    val size: Long,
    val mtime: Long,
    val mime: String,
)

class StorageException(val status: Int, msg: String) : Exception(msg)

/**
 * The shared NAS folder, backed by a Storage Access Framework tree the user picked.
 * All paths are "/"-rooted and relative to that tree, e.g. "/Photos/2026/a.jpg".
 */
class SafStorage(private val ctx: Context, val treeUri: Uri) : NasStorage {
    private val cr: ContentResolver = ctx.contentResolver
    private val rootDocId: String = DocumentsContract.getTreeDocumentId(treeUri)
    private val idCache = ConcurrentHashMap<String, String>()

    private val cols = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED,
    )

    override val label: String
        get() {
            val (vol, rel) = rootDocId.split(":", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            val volName = if (vol == "primary") "Internal storage" else "SD/USB ($vol)"
            return if (rel.isEmpty()) volName else "$volName/$rel"
        }

    override fun isAccessible(): Boolean = try {
        stat("/") != null
    } catch (_: Exception) {
        false
    }

    private fun docUri(docId: String): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)

    private fun Entry(c: android.database.Cursor): Entry {
        val mime = c.getString(2) ?: "application/octet-stream"
        return Entry(
            name = c.getString(1) ?: "",
            docId = c.getString(0),
            isDir = mime == Document.MIME_TYPE_DIR,
            size = if (c.isNull(3)) 0 else c.getLong(3),
            mtime = if (c.isNull(4)) 0 else c.getLong(4),
            mime = mime,
        )
    }

    private fun listDoc(docId: String): List<Entry> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
        val out = ArrayList<Entry>()
        cr.query(uri, cols, null, null, null)?.use { c -> while (c.moveToNext()) out.add(Entry(c)) }
        return out
    }

    private fun statDoc(docId: String): Entry? = try {
        cr.query(docUri(docId), cols, null, null, null)?.use { c -> if (c.moveToFirst()) Entry(c) else null }
    } catch (_: Exception) {
        null
    }

    /** Resolve a path to a document id, or null if it does not exist. */
    private fun resolve(path: String): String? {
        val parts = split(path)
        if (parts.isEmpty()) return rootDocId
        val key = parts.joinToString("/")
        idCache[key]?.let { cached ->
            if (statDoc(cached)?.name == parts.last()) return cached
            idCache.remove(key)
        }
        var cur = rootDocId
        val walked = ArrayList<String>()
        for (p in parts) {
            walked.add(p)
            val k = walked.joinToString("/")
            val known = idCache[k]
            if (known != null) { cur = known; continue }
            val child = listDoc(cur).firstOrNull { it.name == p } ?: return null
            idCache[k] = child.docId
            cur = child.docId
        }
        return cur
    }

    private fun invalidate(path: String) {
        val key = split(path).joinToString("/")
        idCache.keys.removeIf { it == key || it.startsWith("$key/") }
    }

    private fun require(path: String): String =
        resolve(path) ?: throw StorageException(404, "Not found: $path")

    override fun stat(path: String): Entry? {
        val id = resolve(path) ?: return null
        val e = statDoc(id) ?: return null
        return if (split(path).isEmpty()) e.copy(name = "") else e
    }

    override fun list(path: String): List<Entry> {
        val id = require(path)
        val e = statDoc(id) ?: throw StorageException(404, "Not found")
        if (!e.isDir) throw StorageException(400, "Not a folder")
        val parts = split(path)
        return listDoc(id).onEach { idCache[(parts + it.name).joinToString("/")] = it.docId }
    }

    override fun openRead(path: String): ParcelFileDescriptor {
        val id = require(path)
        return cr.openFileDescriptor(docUri(id), "r") ?: throw StorageException(500, "Cannot open")
    }

    override fun openInputStream(path: String): InputStream =
        cr.openInputStream(docUri(require(path))) ?: throw StorageException(500, "Cannot open")

    /** Create (or overwrite) a file and return a stream to write it. */
    override fun openWrite(path: String, overwrite: Boolean): Pair<String, OutputStream> {
        val parts = split(path)
        if (parts.isEmpty()) throw StorageException(400, "Bad path")
        val parentPath = "/" + parts.dropLast(1).joinToString("/")
        val parentId = require(parentPath)
        var name = parts.last()
        val existing = resolve(path)
        if (existing != null) {
            val e = statDoc(existing)
            if (e?.isDir == true) throw StorageException(409, "A folder with that name exists")
            if (overwrite) {
                val os = cr.openOutputStream(docUri(existing), "wt") ?: throw StorageException(500, "Cannot write")
                return path to os
            }
            name = uniqueName(parentId, name)
        }
        val uri = DocumentsContract.createDocument(cr, docUri(parentId), mimeOf(name), name)
            ?: throw StorageException(500, "Cannot create file")
        val newId = DocumentsContract.getDocumentId(uri)
        val realName = statDoc(newId)?.name ?: name
        val finalParts = parts.dropLast(1) + realName
        idCache[finalParts.joinToString("/")] = newId
        val os = cr.openOutputStream(uri, "w") ?: throw StorageException(500, "Cannot write")
        return ("/" + finalParts.joinToString("/")) to os
    }

    private fun uniqueName(parentId: String, name: String): String {
        val names = listDoc(parentId).map { it.name }.toHashSet()
        if (name !in names) return name
        val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
        val base = name.substring(0, dot)
        val ext = name.substring(dot)
        var i = 1
        while ("$base ($i)$ext" in names) i++
        return "$base ($i)$ext"
    }

    override fun openAppend(path: String): OutputStream =
        cr.openOutputStream(docUri(require(path)), "wa") ?: throw StorageException(500, "Cannot write")

    override fun mkdir(path: String): Entry {
        val parts = split(path)
        if (parts.isEmpty()) throw StorageException(405, "Root exists")
        if (resolve(path) != null) throw StorageException(405, "Already exists")
        val parentId = resolve("/" + parts.dropLast(1).joinToString("/"))
            ?: throw StorageException(409, "Parent folder missing")
        val uri = DocumentsContract.createDocument(cr, docUri(parentId), Document.MIME_TYPE_DIR, parts.last())
            ?: throw StorageException(500, "Cannot create folder")
        val id = DocumentsContract.getDocumentId(uri)
        idCache[parts.joinToString("/")] = id
        return statDoc(id)!!
    }

    override fun delete(path: String) {
        if (split(path).isEmpty()) throw StorageException(403, "Cannot delete the root")
        val id = require(path)
        if (!DocumentsContract.deleteDocument(cr, docUri(id))) throw StorageException(500, "Delete failed")
        invalidate(path)
    }

    override fun rename(path: String, newName: String): String {
        validName(newName)
        val parts = split(path)
        if (parts.isEmpty()) throw StorageException(403, "Cannot rename the root")
        val id = require(path)
        val newUri = DocumentsContract.renameDocument(cr, docUri(id), newName)
            ?: throw StorageException(500, "Rename failed")
        invalidate(path)
        val realName = statDoc(DocumentsContract.getDocumentId(newUri))?.name ?: newName
        return "/" + (parts.dropLast(1) + realName).joinToString("/")
    }

    /** Move (and optionally rename) [from] to [to]. */
    override fun move(from: String, to: String, overwrite: Boolean) {
        val f = split(from)
        val t = split(to)
        if (f.isEmpty() || t.isEmpty()) throw StorageException(403, "Cannot move the root")
        if (t.size > f.size && t.subList(0, f.size) == f) throw StorageException(409, "Cannot move into itself")
        val srcId = require(from)
        if (resolve(to) != null) {
            if (!overwrite) throw StorageException(412, "Destination exists")
            delete(to)
        }
        val srcParent = "/" + f.dropLast(1).joinToString("/")
        val dstParent = "/" + t.dropLast(1).joinToString("/")
        if (srcParent == dstParent) {
            rename(from, t.last()); return
        }
        val srcParentId = require(srcParent)
        val dstParentId = resolve(dstParent) ?: throw StorageException(409, "Destination folder missing")
        val moved = try {
            DocumentsContract.moveDocument(cr, docUri(srcId), docUri(srcParentId), docUri(dstParentId))
        } catch (_: Exception) {
            null
        }
        invalidate(from)
        if (moved == null) {
            copy(from, to, false); delete(from); return
        }
        if (f.last() != t.last()) {
            DocumentsContract.renameDocument(cr, moved, t.last())
        }
        invalidate(to)
    }

    override fun copy(from: String, to: String, overwrite: Boolean) {
        val src = stat(from) ?: throw StorageException(404, "Not found")
        if (resolve(to) != null) {
            if (!overwrite) throw StorageException(412, "Destination exists")
            delete(to)
        }
        if (src.isDir) {
            mkdir(to)
            for (c in list(from)) copy("$from/${c.name}".replace("//", "/"), "$to/${c.name}".replace("//", "/"), false)
        } else {
            openInputStream(from).use { i -> openWrite(to, true).second.use { o -> i.copyTo(o, 256 * 1024) } }
        }
    }

    override fun thumbnail(path: String, size: Int): ByteArray? {
        val id = require(path)
        val uri = docUri(id)
        val bmp: Bitmap? = try {
            DocumentsContract.getDocumentThumbnail(cr, uri, Point(size, size), null)
        } catch (_: Exception) {
            null
        } ?: try {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            cr.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            var sample = 1
            while (opts.outWidth / (sample * 2) >= size && opts.outHeight / (sample * 2) >= size) sample *= 2
            cr.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            }
        } catch (_: Exception) {
            null
        }
        bmp ?: return null
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
        return out.toByteArray()
    }

    /** (free, total) bytes of the volume holding the shared folder. */
    override fun space(): Pair<Long, Long> {
        try {
            val authority = treeUri.authority ?: throw Exception()
            val rootsCols = if (Build.VERSION.SDK_INT >= 29)
                arrayOf(DocumentsContract.Root.COLUMN_DOCUMENT_ID, DocumentsContract.Root.COLUMN_AVAILABLE_BYTES, DocumentsContract.Root.COLUMN_CAPACITY_BYTES)
            else arrayOf(DocumentsContract.Root.COLUMN_DOCUMENT_ID, DocumentsContract.Root.COLUMN_AVAILABLE_BYTES)
            cr.query(DocumentsContract.buildRootsUri(authority), rootsCols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val rid = c.getString(0) ?: continue
                    if (rootDocId == rid || rootDocId.startsWith(rid)) {
                        val free = c.getLong(1)
                        val total = if (rootsCols.size > 2 && !c.isNull(2)) c.getLong(2) else 0L
                        if (total > 0) return free to total
                        if (rootDocId.startsWith("primary")) break
                        return free to 0L
                    }
                }
            }
        } catch (_: Exception) {
        }
        val sf = StatFs(Environment.getExternalStorageDirectory().path)
        return sf.availableBytes to sf.totalBytes
    }

    companion object {
        fun split(path: String): List<String> {
            val out = ArrayList<String>()
            for (p in path.split('/')) {
                when (p) {
                    "", "." -> {}
                    ".." -> throw StorageException(400, "Bad path")
                    else -> out.add(p)
                }
            }
            return out
        }

        fun normalize(path: String): String = "/" + split(path).joinToString("/")

        fun validName(n: String) {
            if (n.isBlank() || n == "." || n == ".." || n.contains('/') || n.contains('\u0000'))
                throw StorageException(400, "Bad name")
        }

        private val extra = mapOf(
            // pictures
            "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "jpe" to "image/jpeg", "jfif" to "image/jpeg",
            "png" to "image/png", "gif" to "image/gif", "webp" to "image/webp", "bmp" to "image/bmp", "dib" to "image/bmp",
            "heic" to "image/heic", "heif" to "image/heif", "hif" to "image/heif", "avif" to "image/avif",
            "ico" to "image/x-icon", "svg" to "image/svg+xml", "tif" to "image/tiff", "tiff" to "image/tiff",
            "dng" to "image/x-adobe-dng", "cr2" to "image/x-canon-cr2", "cr3" to "image/x-canon-cr3", "nef" to "image/x-nikon-nef",
            "arw" to "image/x-sony-arw", "orf" to "image/x-olympus-orf", "rw2" to "image/x-panasonic-rw2", "raf" to "image/x-fuji-raf",
            // video / audio
            "mkv" to "video/x-matroska", "mp4" to "video/mp4", "m4v" to "video/mp4", "mov" to "video/quicktime", "webm" to "video/webm",
            "avi" to "video/x-msvideo", "3gp" to "video/3gpp", "ts" to "video/mp2t", "m2ts" to "video/mp2t", "flv" to "video/x-flv", "wmv" to "video/x-ms-wmv",
            "mp3" to "audio/mpeg", "m4a" to "audio/mp4", "aac" to "audio/aac", "flac" to "audio/flac", "ogg" to "audio/ogg", "opus" to "audio/opus", "wav" to "audio/wav",
            // subtitles
            "srt" to "application/x-subrip", "vtt" to "text/vtt", "ass" to "text/x-ssa", "ssa" to "text/x-ssa",
            "md" to "text/markdown",
        )

        fun mimeOf(name: String): String {
            val ext = name.substringAfterLast('.', "").lowercase()
            return extra[ext] ?: MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
        }
    }
}
