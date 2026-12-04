package app.phonenas.storage

import android.content.Context
import android.os.ParcelFileDescriptor
import android.util.Log
import app.phonenas.NasConfig
import app.phonenas.NasState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/*
 * RAID-1 style mirroring done at the file level (Android doesn't allow block-level RAID without root).
 * Every member drive holds a complete, ordinary copy of the pool in /PhoneNAS-Mirror, so any single
 * drive can be read on a computer. Writes go to every connected member; reads come from an in-sync one.
 * Each member keeps a generation counter; a member that missed writes (unplugged) is rebuilt from the
 * member with the newest generation when it comes back.
 */

enum class MemberState { OK, MISSING, REBUILDING, FAILED }

data class MemberStatus(val id: String, val name: String, val state: MemberState, val progress: Float = 0f)

data class RaidStatus(
    val active: Boolean = false,
    val members: List<MemberStatus> = emptyList(),
) {
    val copies get() = members.size
    val health: String
        get() = when {
            !active -> "off"
            members.none { it.state == MemberState.OK } -> "failed"
            members.any { it.state == MemberState.REBUILDING } -> "rebuilding"
            members.any { it.state != MemberState.OK } -> "degraded"
            else -> "healthy"
        }
}

object Raid {
    const val DIR = "PhoneNAS-Mirror"
    const val META = ".phonenas-pool.json"
    const val POOL_NAME = "Mirror"

    private val _status = MutableStateFlow(RaidStatus())
    val status: StateFlow<RaidStatus> = _status.asStateFlow()

    @Volatile private var ctx: Context? = null
    private var timer: ScheduledExecutorService? = null
    private val rebuilding = java.util.concurrent.ConcurrentHashMap<String, Float>()
    private val failed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var generation = 0L

    fun members(c: Context): List<String> = NasConfig(c).raidMembers

    fun poolDir(d: Drive) = File(d.dir, DIR)

    // ---------- lifecycle (driven by NasService) ----------

    fun start(c: Context) {
        ctx = c.applicationContext
        failed.clear()
        if (members(c).isEmpty()) { _status.value = RaidStatus(); return }
        timer?.shutdownNow()
        timer = Executors.newSingleThreadScheduledExecutor().also {
            it.scheduleWithFixedDelay({ try { check() } catch (e: Exception) { Log.w("Raid", "check", e) } }, 0, 10, TimeUnit.SECONDS)
        }
    }

    fun stop() {
        timer?.shutdownNow(); timer = null
        _status.value = RaidStatus()
    }

    // ---------- metadata ----------

    private fun readGen(d: Drive): Long = try {
        JSONObject(File(poolDir(d), META).readText()).optLong("gen", -1)
    } catch (_: Exception) { -1 }

    private fun writeGen(d: Drive, gen: Long) {
        try {
            poolDir(d).mkdirs()
            File(poolDir(d), META).writeText(JSONObject().put("gen", gen).put("pool", "PhoneNAS").toString())
        } catch (e: Exception) { Log.w("Raid", "meta", e) }
    }

    /** Present members that hold the newest data (safe to read from). */
    fun inSync(c: Context): List<Drive> {
        val present = present(c)
        return present.filter { !rebuilding.containsKey(it.id) && it.id !in failed && readGen(it) == generation }
            .ifEmpty { present.filter { !rebuilding.containsKey(it.id) && it.id !in failed } }
    }

    fun present(c: Context): List<Drive> {
        val ids = members(c)
        val all = Drives.list(c).associateBy { it.id }
        return ids.mapNotNull { all[it] }
    }

    /** A write changed the pool: every member that received it moves to the new generation. */
    fun bump(c: Context, written: List<Drive>) {
        synchronized(this) {
            generation++
            for (d in written) if (!rebuilding.containsKey(d.id)) writeGen(d, generation)
        }
    }

    fun memberFailed(id: String, e: Exception) {
        if (failed.add(id)) NasState.log("Mirror: a drive stopped responding (${e.message}) - continuing with the other copy")
        refresh()
    }

    // ---------- health check + rebuild ----------

    private fun refresh() {
        val c = ctx ?: return
        val ids = members(c)
        val all = Drives.list(c).associateBy { it.id }
        val names = NasConfig(c).raidNames
        _status.value = RaidStatus(true, ids.map { id ->
            val d = all[id]
            val state = when {
                d == null -> MemberState.MISSING
                id in failed -> MemberState.FAILED
                rebuilding.containsKey(id) -> MemberState.REBUILDING
                else -> MemberState.OK
            }
            MemberStatus(id, d?.name ?: names[id] ?: "Drive", state, rebuilding[id] ?: 0f)
        })
    }

    @Synchronized
    private fun check() {
        val c = ctx ?: return
        val present = present(c)
        // A drive that came back after failing gets another chance.
        failed.removeAll { id -> present.any { it.id == id } && poolDir(present.first { d -> d.id == id }).canWrite() }
        val gens = present.associateWith { readGen(it) }
        val newest = gens.values.maxOrNull() ?: -1
        if (newest > generation) generation = newest
        if (generation < 0) generation = 0
        val source = present.firstOrNull { gens[it] == generation && !rebuilding.containsKey(it.id) }
        for (d in present) {
            if (rebuilding.containsKey(d.id) || gens[d] == generation || source == null || d.id == source.id) continue
            rebuilding[d.id] = 0f
            NasState.log("Mirror: rebuilding ${d.name} from ${source.name}")
            worker.execute { rebuild(source, d) }
        }
        refresh()
    }

    /** Make [dst]'s pool folder an exact copy of [src]'s. */
    private fun rebuild(src: Drive, dst: Drive) {
        val from = poolDir(src); val to = poolDir(dst)
        try {
            to.mkdirs()
            val total = from.walkTopDown().filter { it.isFile }.sumOf { it.length() }.coerceAtLeast(1)
            var done = 0L
            fun sync(a: File, b: File) {
                b.mkdirs()
                val want = (a.listFiles() ?: emptyArray()).filter { it.name != META }
                val wantNames = want.map { it.name }.toSet()
                // Remove what no longer exists in the source (deleted while this drive was away).
                (b.listFiles() ?: emptyArray()).filter { it.name != META && it.name !in wantNames }.forEach { it.deleteRecursively() }
                for (f in want) {
                    val t = File(b, f.name)
                    if (f.isDirectory) {
                        if (t.isFile) t.delete()
                        sync(f, t)
                    } else {
                        if (!(t.isFile && t.length() == f.length() && t.lastModified() / 1000 == f.lastModified() / 1000)) {
                            if (t.isDirectory) t.deleteRecursively()
                            f.inputStream().use { i -> t.outputStream().use { o -> i.copyTo(o, 1024 * 1024) } }
                            t.setLastModified(f.lastModified())
                        }
                        done += f.length()
                        rebuilding[dst.id] = (done.toFloat() / total).coerceIn(0f, 1f)
                        refresh()
                    }
                }
            }
            sync(from, to)
            writeGen(dst, generation)
            NasState.log("Mirror: ${dst.name} is back in sync")
        } catch (e: Exception) {
            Log.w("Raid", "rebuild", e)
            NasState.log("Mirror: rebuilding ${dst.name} failed - ${e.message}")
            failed.add(dst.id)
        } finally {
            rebuilding.remove(dst.id)
            refresh()
        }
    }

    // ---------- setup ----------

    /** Create a mirror. [sourceId] keeps its existing PhoneNAS-Mirror files; the others are rebuilt to match. */
    fun create(c: Context, ids: List<String>, sourceId: String) {
        val cfg = NasConfig(c)
        val drives = Drives.list(c).associateBy { it.id }
        val ordered = listOf(sourceId) + ids.filter { it != sourceId }
        cfg.raidMembers = ordered
        cfg.raidNames = ordered.associateWith { drives[it]?.name ?: "Drive" }
        val src = drives[sourceId]
        if (src != null) {
            poolDir(src).mkdirs()
            val g = maxOf(readGen(src), 0) + 1
            writeGen(src, g); generation = g
            for (id in ordered.drop(1)) drives[id]?.let { writeGen(it, -1) } // force a rebuild
        }
        NasState.log("Mirror created: ${ordered.size} copies (${ordered.joinToString { drives[it]?.name ?: it }})")
    }

    fun remove(c: Context) {
        NasConfig(c).raidMembers = emptyList()
        stop()
        NasState.log("Mirror stopped - each drive keeps its copy in /$DIR")
    }

    fun rebuildingIds(): Set<String> = rebuilding.keys
}

/** The pool as a single storage: reads from an in-sync member, writes to every connected member. */
class MirrorStorage(private val ctx: Context) : NasStorage {
    override val label: String get() = "${Raid.POOL_NAME} (${Raid.members(ctx).size} copies)"

    private fun fs(d: Drive) = FileStorage(Raid.poolDir(d).also { it.mkdirs() }, d.name, ctx)
    private fun readFrom(): FileStorage = Raid.inSync(ctx).firstOrNull()?.let { fs(it) }
        ?: throw StorageException(503, "No mirror drive is connected")
    private fun writeTo(): List<Pair<Drive, FileStorage>> = Raid.present(ctx)
        .filter { it.id !in Raid.status.value.members.filter { m -> m.state == MemberState.FAILED }.map { m -> m.id } }
        .map { it to fs(it) }
        .ifEmpty { throw StorageException(503, "No mirror drive is connected") }

    /** Run on the primary (errors go to the client), then best-effort on the other copies. */
    private fun <T> everywhere(op: (FileStorage) -> T): T {
        val targets = writeTo()
        val primaryId = Raid.inSync(ctx).firstOrNull()?.id
        val (pd, pfs) = targets.firstOrNull { it.first.id == primaryId } ?: targets.first()
        val r = op(pfs)
        val ok = mutableListOf(pd)
        for ((d, f) in targets) {
            if (d.id == pd.id) continue
            try { op(f); ok.add(d) } catch (e: StorageException) { ok.add(d) /* already in that state */ } catch (e: Exception) { Raid.memberFailed(d.id, e) }
        }
        Raid.bump(ctx, ok)
        return r
    }

    override fun isAccessible() = Raid.present(ctx).isNotEmpty()
    override fun stat(path: String) = readFrom().stat(path)
    override fun list(path: String) = readFrom().list(path).filter { it.name != Raid.META }
    override fun openRead(path: String): ParcelFileDescriptor = readFrom().openRead(path)
    override fun openInputStream(path: String): InputStream = readFrom().openInputStream(path)
    override fun thumbnail(path: String, size: Int) = readFrom().thumbnail(path, size)

    override fun openWrite(path: String, overwrite: Boolean): Pair<String, OutputStream> {
        val targets = writeTo()
        val primaryId = Raid.inSync(ctx).firstOrNull()?.id
        val (pd, pfs) = targets.firstOrNull { it.first.id == primaryId } ?: targets.first()
        val (finalPath, first) = pfs.openWrite(path, overwrite)
        val outs = mutableListOf(pd to first)
        for ((d, f) in targets) {
            if (d.id == pd.id) continue
            try {
                f.fileOf(finalPath).parentFile?.mkdirs()
                outs.add(d to f.openWrite(finalPath, true).second)
            } catch (e: Exception) { Raid.memberFailed(d.id, e) }
        }
        return finalPath to TeeOutput(outs) { ok -> Raid.bump(ctx, ok) }
    }

    override fun openAppend(path: String): OutputStream {
        val outs = mutableListOf<Pair<Drive, OutputStream>>()
        for ((d, f) in writeTo()) {
            try { outs.add(d to f.openAppend(path)) } catch (e: Exception) { Raid.memberFailed(d.id, e) }
        }
        if (outs.isEmpty()) throw StorageException(503, "No mirror drive is connected")
        return TeeOutput(outs) { ok -> Raid.bump(ctx, ok) }
    }

    override fun mkdir(path: String): Entry = everywhere { f ->
        f.fileOf(path).parentFile?.mkdirs(); f.mkdir(path)
    }
    override fun delete(path: String) = everywhere { it.delete(path) }
    override fun rename(path: String, newName: String): String = everywhere { it.rename(path, newName) }
    override fun move(from: String, to: String, overwrite: Boolean) = everywhere { it.move(from, to, overwrite) }
    override fun copy(from: String, to: String, overwrite: Boolean) = everywhere { it.copy(from, to, overwrite) }

    /** Usable space is the smallest member's (every file is stored on all of them). */
    override fun space(): Pair<Long, Long> {
        val p = Raid.present(ctx)
        if (p.isEmpty()) return 0L to 0L
        return p.minOf { it.free } to p.minOf { it.total }
    }
}

/** Writes every byte to all member drives; a drive that errors is dropped (the pool becomes degraded). */
private class TeeOutput(
    private val outs: MutableList<Pair<Drive, OutputStream>>,
    private val onClosed: (List<Drive>) -> Unit,
) : OutputStream() {
    private fun each(f: (OutputStream) -> Unit) {
        val it = outs.iterator()
        while (it.hasNext()) {
            val (d, o) = it.next()
            try { f(o) } catch (e: Exception) {
                try { o.close() } catch (_: Exception) {}
                it.remove(); Raid.memberFailed(d.id, e)
            }
        }
        if (outs.isEmpty()) throw java.io.IOException("All mirror drives failed")
    }

    override fun write(b: Int) = each { it.write(b) }
    override fun write(b: ByteArray, off: Int, len: Int) = each { it.write(b, off, len) }
    override fun flush() = each { it.flush() }
    override fun close() {
        each { it.close() }
        onClosed(outs.map { it.first })
    }
}
