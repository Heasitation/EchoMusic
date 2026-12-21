package app.echobay.music

import java.io.File
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray

// One record per committed server page. IDs include hidden rows: an Emby
// StartIndex and a portal directory position are not song counts.
internal data class ScanChunk(val ids: List<String>, val rows: List<Entry>, val expected: Int, val limit: Int)

internal class ScanJournal(private val dir: File, private val owner: String,
                           private val key: () -> SecretKey, private val mutex: Mutex) {
    private val secret by lazy(key)
    private var writable = true
    suspend fun pending() = withContext(Dispatchers.IO) {
        mutex.withLock { dir.walkTopDown().any { it.extension == "page" } }
    }

    suspend fun includeViews(requested: Boolean): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            val marker = File(dir,"deep")
            if (requested && !marker.exists()) {
                try { dir.mkdirs(); marker.createNewFile() }
                catch (_: java.io.IOException) { writable = false }
            }
            requested || marker.isFile
        }
    }

    private fun stream(scope: String) = File(dir,digest(scope))
    private fun aad(file: File) = "scan-v1:$owner:${file.parentFile!!.name}:${file.name}".toByteArray()

    suspend fun restore(scope: String): List<ScanChunk> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val folder = stream(scope)
            val files = folder.listFiles { f -> f.extension == "page" } ?: return@withLock emptyList()
            try {
                var start = 0
                files.sortedBy { it.nameWithoutExtension.toInt() }.map { file ->
                    ensureActive()
                    require(file.name == "$start.page" && file.length() in 28..MAX_BYTES)
                    val bytes = file.readBytes()
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.DECRYPT_MODE,secret,GCMParameterSpec(128,bytes,0,12))
                    cipher.updateAAD(aad(file))
                    val data = JSONArray(String(cipher.doFinal(bytes,12,bytes.size-12),Charsets.UTF_8))
                    val ids = data.getJSONArray(0).let { a -> List(a.length()) { a.getString(it) } }
                    require(ids.isNotEmpty())
                    start += ids.size
                    ScanChunk(ids,unpackEntries(data.getJSONArray(1)),data.getInt(2),data.getInt(3))
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                folder.deleteRecursively()
                emptyList()
            }
        }
    }

    suspend fun append(scope: String, start: Int, chunk: ScanChunk) = withContext(Dispatchers.IO) {
        if (!writable) return@withContext
        mutex.withLock {
            val folder = stream(scope)
            val file = File(folder,"$start.page")
            val tmp = File(folder,"${UUID.randomUUID()}.tmp")
            try {
                folder.mkdirs()
                val data = JSONArray().put(JSONArray(chunk.ids)).put(packEntries(chunk.rows))
                    .put(chunk.expected).put(chunk.limit)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE,secret)
                cipher.updateAAD(aad(file))
                val bytes = cipher.doFinal(data.toString().toByteArray())
                check(bytes.size + 12 <= MAX_BYTES)
                tmp.outputStream().buffered().use { it.write(cipher.iv); it.write(bytes) }
                ensureActive()
                check(tmp.renameTo(file))
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { writable = false }
            finally { tmp.delete() }
        }
    }

    suspend fun clear(scope: String? = null) = withContext(Dispatchers.IO) {
        mutex.withLock { (scope?.let(::stream) ?: dir).deleteRecursively() }
    }

    private companion object { const val MAX_BYTES = 16L * 1024 * 1024 }
}
