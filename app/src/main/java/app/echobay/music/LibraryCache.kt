package app.echobay.music

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal fun digest(value: String) = MessageDigest.getInstance("SHA-256")
    .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

data class ShelfSnapshot(val items: List<Entry>, val albums: List<Entry>, val total: Int,
                         val discovery: Discovery? = null, val chartTime: Long = 0,
                         val cursor: Int = 0, val positionMs: Long = 0, val mode: String = "",
                         val queueStamp: String = "", val queueCursor: Int = 0,
                         val shuffleOrder: List<Int> = emptyList())

internal fun packEntries(items: List<Entry>) = JSONArray().also { rows ->
    items.forEach { s ->
        rows.put(JSONArray().put(s.id).put(s.title).put(s.artist).put(s.album).put(s.artwork ?: "")
            .put(s.duration).put(s.favorite).put(s.format).put(s.type).put(s.number).put(s.albumId)
            .put(JSONArray(s.genres)).put(s.plays).put(s.rating).put(s.signal.pack()).put(s.portalRoutes.packRoutes()))
    }
}
// Empty metadata is common in queue snapshots. Share only immutable defaults,
// never pool server-supplied text, track identifiers or nonempty routes.
private val emptySignal = TrackSignal()

internal fun unpackEntries(rows: JSONArray) = List(rows.length()) { index ->
    val r = rows.getJSONArray(index)
    Entry(r.getString(0),r.getString(1),r.getString(2),r.getString(3),r.getString(4).ifEmpty { null },
        r.getLong(5),r.getBoolean(6),r.getString(7),r.getString(8),r.getInt(9),r.getString(10),
        r.getJSONArray(11).let { g -> if (g.length() == 0) emptyList() else List(g.length()) { g.getString(it) } },
        r.getInt(12),r.getDouble(13),
        TrackSignal.unpack(r.optJSONArray(14)).let { if (it == emptySignal) emptySignal else it },
        r.optJSONArray(15)?.takeIf { it.length() > 0 }?.let(::unpackRoutes) ?: emptyList())
}

private const val MAX_INDEX_CHUNK = 8 * 1024 * 1024
private const val SHELF_LIMIT = 36
private fun shelfName(query: Query) = digest("music-v2:${query.kind}:${query.key}")
private val queueFiles by lazy { setOf(shelfName(resumeQuery),shelfName(orderQuery)) }

class LibraryCache(private val root: File, private val indexes: File = root, private val key: () -> SecretKey) {
    private val mutex = Mutex()
    private fun folder(owner: String) = File(root, digest(owner))
    private fun file(owner: String, query: Query) = File(folder(owner),shelfName(query))
    suspend fun write(owner: String, query: Query, snapshot: ShelfSnapshot) = withContext(Dispatchers.IO) {
        if (query.kind == Kind.SEARCH) return@withContext
        mutex.withLock {
            runCatching {
                val f = file(owner,query)
                val dir = folder(owner).apply { mkdirs() }
                val obj = JSONObject().put("items",packEntries(snapshot.items.take(50))).put("albums",packEntries(snapshot.albums))
                    .put("total",snapshot.total).put("time",snapshot.chartTime)
                    .put("cursor",snapshot.cursor).put("positionMs",snapshot.positionMs).put("mode",snapshot.mode)
                    .put("queueStamp",snapshot.queueStamp).put("queueCursor",snapshot.queueCursor)
                if (snapshot.shuffleOrder.isNotEmpty()) obj.put("shuffleOrder",JSONArray(snapshot.shuffleOrder))
                snapshot.discovery?.let { d ->
                    obj.put("daily",packEntries(d.daily)).put("picks",packEntries(d.picks)).put("live",packEntries(d.live))
                        .put("history",packEntries(d.history)).put("source",d.liveLabel).put("reason",d.reason)
                }
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key())
                cipher.updateAAD((owner+f.name).toByteArray())
                val tmp = File(dir, f.name+".tmp")
                try {
                    tmp.writeBytes(cipher.iv + cipher.doFinal(obj.toString().toByteArray()))
                    ensureActive()
                    check(tmp.renameTo(f))
                } catch (e: Exception) {
                    tmp.delete()
                    throw e
                }
                // Keep the queue cursor and shuffle order inside the same budget.
                // Only committed shelves compete for space, never a partial write.
                val shelves = dir.listFiles { entry -> entry.name.length == 64 }.orEmpty()
                if (shelves.size > SHELF_LIMIT) {
                    shelves.filterNot { it == f || it.name in queueFiles }
                        .sortedBy { it.lastModified() }.take(shelves.size - SHELF_LIMIT).forEach { it.delete() }
                }
            }
        }
        Unit
    }

    suspend fun read(owner: String, query: Query): ShelfSnapshot? = withContext(Dispatchers.IO) {
        if (query.kind == Kind.SEARCH) return@withContext null
        mutex.withLock {
            runCatching {
                val f = file(owner,query)
                if (!f.exists() || System.currentTimeMillis() - f.lastModified() > 7 * 86400000L) return@runCatching null
                val bytes = f.readBytes()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128,bytes.copyOfRange(0,12)))
                cipher.updateAAD((owner+f.name).toByteArray())
                val data = JSONObject(String(cipher.doFinal(bytes,12,bytes.size-12)))
                fun items(k: String) = unpackEntries(data.getJSONArray(k))
                val discovery = if (data.has("daily")) Discovery(items("daily"),items("picks"),
                    items("history"),items("live"),data.getString("source"),data.getString("reason")) else null
                ShelfSnapshot(items("items"),items("albums"),data.getInt("total"),discovery,data.optLong("time"),
                    data.optInt("cursor"),data.optLong("positionMs"),data.optString("mode"),
                    data.optString("queueStamp"),data.optInt("queueCursor"),
                    data.optJSONArray("shuffleOrder")?.let { order ->
                        List(order.length()) { order.optInt(it,-1) }
                    }.orEmpty())
            }.getOrNull()
        }
    }
    // Full-library snapshots are independent of the 50-row previews. Each chunk
    // is authenticated and bound to its account, snapshot and position.
    private fun indexDir(owner: String) = File(indexes,digest(owner))
    private fun indexFile(owner: String) = File(indexDir(owner),"songs-v1.idx")
    internal fun journal(owner: String) = ScanJournal(File(indexDir(owner),"in-progress"),owner,key,mutex)
    internal suspend fun indexTime(owner: String) = withContext(Dispatchers.IO) {
        mutex.withLock { indexFile(owner).lastModified() }
    }

    // Before per-provider indexes, the mixed list was stored with scoped
    // IDs. Split it once; never overwrite a newer provider snapshot.
    internal suspend fun migrateMixed(api: Emby) = withContext(Dispatchers.IO) {
        if (api.sources.isEmpty()) return@withContext
        val owner = api.libraryCacheKey
        val rows = readIndex(owner) ?: return@withContext
        val time = indexTime(owner)
        val grouped = rows.groupBy { it.id.substringBefore(':') }
        for (source in api.sources) {
            if (source.local != null) continue
            val id = source.libraryCacheKey
            val prior = maxOf(indexTime(id), File(folder(id),"songs-v1.idx").lastModified())
            if (prior >= time) continue
            val songs = grouped[source.tag].orEmpty().mapNotNull(source::forPlayback)
            if (!writeIndex(id,songs,time)) return@withContext
        }
        mutex.withLock { indexFile(owner).delete() }
    }

    internal suspend fun writeIndex(owner: String, rows: List<Entry>, time: Long? = null,
                                    stamp: String? = null): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = indexFile(owner)
            val tmp = File(file.parentFile, file.name + ".tmp")
            try {
                file.parentFile?.mkdirs()
                val secret = key()
                val id = stamp ?: java.util.UUID.randomUUID().toString()
                java.io.DataOutputStream(tmp.outputStream().buffered()).use { out ->
                    out.writeUTF(id)
                    out.writeInt(rows.size)
                    var start = 0
                    do {
                        ensureActive()
                        val end = minOf(start + 300,rows.size)
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.ENCRYPT_MODE,secret)
                        cipher.updateAAD("songs-v1:$owner:$id:${rows.size}:$start".toByteArray())
                        val bytes = cipher.doFinal(packEntries(rows.subList(start,end)).toString().toByteArray())
                        // Never replace a readable index with a chunk the reader rejects.
                        require(bytes.size in 16..MAX_INDEX_CHUNK)
                        out.writeInt(bytes.size)
                        out.write(cipher.iv)
                        out.write(bytes)
                        start = end
                    } while (start < rows.size)
                }
                ensureActive()
                if (time != null) tmp.setLastModified(time)
                tmp.renameTo(file)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { false }
            finally { tmp.delete() }
        }
    }

    internal suspend fun readIndex(owner: String, stamp: String? = null): List<Entry>? {
        val rows = ArrayList<Entry>()
        readIndexInto(owner,stamp,rows) ?: return null
        return rows
    }

    // Counts must validate the same chunks and EOF as a full restore, but the
    // service screen need not retain every decoded song just to get the size.
    internal suspend fun readIndexCount(owner: String): Int? = readIndexInto(owner,null,null)

    private suspend fun readIndexInto(owner: String, stamp: String?,
                                      rows: MutableList<Entry>?): Int? = withContext(Dispatchers.IO) {
        mutex.withLock {
            val file = indexFile(owner)
            // Migrate the original encrypted snapshot without changing its timestamp.
            if (!file.isFile && indexes != root) {
                val legacy = File(folder(owner),file.name)
                if (legacy.isFile) {
                    file.parentFile?.mkdirs()
                    legacy.renameTo(file)
                }
            }
            if (!file.isFile) return@withLock null
            try {
                val secret = key()
                java.io.DataInputStream(file.inputStream().buffered()).use { input ->
                    val id = input.readUTF()
                    if (stamp != null && stamp != id) return@withLock null
                    val count = input.readInt()
                    require(count >= 0)
                    var decoded = 0
                    do {
                        ensureActive()
                        val size = input.readInt()
                        require(size in 16..MAX_INDEX_CHUNK)
                        val iv = ByteArray(12).also(input::readFully)
                        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                        cipher.init(Cipher.DECRYPT_MODE,secret,GCMParameterSpec(128,iv))
                        cipher.updateAAD("songs-v1:$owner:$id:$count:$decoded".toByteArray())
                        val bytes = cipher.doFinal(ByteArray(size).also(input::readFully))
                        val chunk = unpackEntries(JSONArray(String(bytes,Charsets.UTF_8)))
                        require(chunk.size == minOf(300,count - decoded))
                        rows?.addAll(chunk)
                        decoded += chunk.size
                    } while (decoded < count)
                    require(input.read() == -1)
                    decoded
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
    }

    suspend fun discard(owner: String, stillRemoved: () -> Boolean = { true }) = withContext(Dispatchers.IO) {
        mutex.withLock {
            // Recheck after waiting for IO and the lock shared with cache writers.
            if (!stillRemoved()) return@withLock
            indexDir(resumeOwner(owner)).deleteRecursively()
            folder(owner).deleteRecursively()
            if (indexes != root) indexDir(owner).deleteRecursively()
        }
    }
}
