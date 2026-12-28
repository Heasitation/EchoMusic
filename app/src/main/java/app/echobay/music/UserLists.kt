package app.echobay.music

import androidx.compose.runtime.*
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

// Persist stable source tags, never a controller, session URL or login token.
internal fun Emby.forList(song: Entry) = if (sources.isEmpty()) scoped(song) else song
internal fun Emby.forPlayback(song: Entry): Entry? {
    val owner = song.id.substringBefore(':')
    if (sources.isNotEmpty()) return song.takeIf { owner in routes }
    if (tag != owner) return null
    return song.copy(id = song.id.substringAfter(':'), albumId = song.albumId.substringAfter(':'),
        artwork = if (local != null) song.artwork else song.artwork?.toHttpUrlOrNull()?.newBuilder()
            ?.removeAllQueryParameters(ROUTE)?.build()?.toString())
}

internal class UserList(val id: String, val name: String, val entries: List<Entry>) {
    val grouped = recordings(entries)
    fun adding(rows: List<Entry>) = UserList(id, name, (entries + rows.filter { it.type == "Audio" }).distinctBy { it.id })
    fun removing(song: Entry): UserList {
        val removed = grouped.versions(song).mapTo(hashSetOf()) { it.id }
        return UserList(id, name, entries.filterNot { it.id in removed })
    }
}

internal class UserLists(private val file: File, private val key: () -> SecretKey) {
    private val lock = Mutex()
    var lists by mutableStateOf<List<UserList>>(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set

    suspend fun load() = lock.withLock {
        if (loaded) return@withLock
        try {
            lists = withContext(Dispatchers.IO) {
                if (!file.exists()) return@withContext emptyList()
                val data = file.readBytes()
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128,data.copyOfRange(0,12)))
                cipher.updateAAD("user-playlists-v1".toByteArray())
                val rows = JSONArray(String(cipher.doFinal(data,12,data.size-12)))
                List(rows.length()) { i ->
                    val row = rows.getJSONObject(i)
                    UserList(row.getString("id"),row.getString("name"),unpackEntries(row.getJSONArray("songs")))
                }
            }
            loaded = true
            failed = false
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { failed = true } // Never replace an unreadable library with an empty one.
    }

    private suspend fun edit(change: (List<UserList>) -> List<UserList>) {
        load()
        lock.withLock {
            check(loaded) { "无法读取歌单，请解锁手机后重试" }
            withContext(NonCancellable) {
                lists = withContext(Dispatchers.IO) {
                    val next = change(lists)
                    val data = JSONArray()
                    next.forEach { p -> data.put(JSONObject().put("id",p.id).put("name",p.name)
                        .put("songs",packEntries(p.entries))) }
                    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                    cipher.init(Cipher.ENCRYPT_MODE,key())
                    cipher.updateAAD("user-playlists-v1".toByteArray())
                    file.parentFile?.mkdirs()
                    val tmp = File(file.parentFile, file.name + ".tmp")
                    tmp.outputStream().use { it.write(cipher.iv); it.write(cipher.doFinal(data.toString().toByteArray())); it.fd.sync() }
                    Files.move(tmp.toPath(),file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    next
                }
            }
        }
    }

    suspend fun name(id: String?, value: String, rows: List<Entry> = emptyList()): String {
        val key = id ?: UUID.randomUUID().toString()
        val title = value.trim()
        edit { all ->
            requireInput(title.isNotBlank()) { "请输入歌单名称" }
            requireInput(all.none { it.id != key && it.name.equals(title,true) }) { "已有同名歌单" }
            if (id == null) listOf(UserList(key,title,emptyList()).adding(rows)) + all
            else all.map { if (it.id == key) UserList(key,title,it.entries) else it }
        }
        return key
    }
    suspend fun delete(id: String) = edit { all -> all.filterNot { it.id == id } }
    suspend fun remove(id: String, song: Entry) = edit { all -> all.map { if (it.id == id) it.removing(song) else it } }
    suspend fun add(id: String, songs: List<Entry>): String {
        var result = ""
        edit { all ->
            requireInput(all.any { it.id == id }) { "歌单已移除" }
            all.map { list ->
                if (list.id != id) list else list.adding(songs).also { updated ->
                    val count = updated.grouped.songs.size - list.grouped.songs.size
                    val extra = updated.entries.size - list.entries.size - count
                    result = listOfNotNull(if (count > 0) "已添加 $count 首" else null,
                        if (extra > 0) "合并 $extra 个同曲来源" else null).joinToString("，").ifEmpty { "已在歌单中" }
                }
            }
        }
        return result
    }
}

internal fun Emby.canPlayListAlone(profiles: Profiles, start: Entry, rows: List<Entry>): Boolean {
    if (forPlayback(start) == null) return false
    // Never change to a mix that would skip the track the user just selected.
    if (account.mode == SourceMode.SERVER && profiles.aggregate.none { it.keyId == account.keyId }) return true
    return rows.all { forPlayback(it) != null }
}

internal fun MusicModel.playList(list: UserList, start: Entry, shuffle: Boolean = false,
                                rows: List<Entry> = list.grouped.songs) {
    val current = api ?: return
    val requested = rows.indexOfFirst { row -> list.grouped.versions(row).any { it.id == start.id } }
    if (requested < 0) return
    val activeOnly = current.canPlayListAlone(profiles,start,rows)
    val target = if (activeOnly) current else getApplication<TideApp>().source(profiles,SourceMode.ALL) ?: current
    val playable = mutableListOf<Entry>()
    var index = -1
    for ((i,row) in rows.withIndex()) {
        val chosen = if (i == requested) start else row
        val item = target.forPlayback(chosen) ?: list.grouped.versions(row).firstNotNullOfOrNull(target::forPlayback)
        if (i == requested) index = playable.size
        if (item != null) playable.add(item)
    }
    if (playable.isEmpty()) { toast("S01 · 请检查歌单对应的服务、聚合范围或本地音乐权限"); return }
    if (target !== current && current.account != target.account) {
        selectMode(SourceMode.ALL)
        if (api?.account != target.account) return
        toast("已切换到聚合播放")
    }
    if (playable.size < rows.size) toast("已跳过 " + (rows.size - playable.size) + " 首来源不可用的歌曲")
    play(playable, if (shuffle) playable.indices.random() else index % playable.size, shuffle)
    expanded = true
}
