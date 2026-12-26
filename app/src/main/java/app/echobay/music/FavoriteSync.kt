package app.echobay.music

import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateMapOf
import kotlinx.coroutines.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray

// Persist only the last desired state for each (server,user,item). The account
// tag is stable across single-source and aggregate mode, and contains no token.
internal class FavoriteSync(private val prefs: SharedPreferences) {
    internal class Edit(val owner: String, val entry: Entry)
    private val changes = mutableStateMapOf<String,Edit>()
    private val errors = mutableStateMapOf<String,String>()
    private val sent = mutableStateMapOf<String,Edit>()

    init {
        prefs.all.forEach { (key,value) ->
            runCatching {
                val edit = Edit(key.substringBefore(':'),unpackEntries(JSONArray(value as String)).single())
                if (key == edit.owner + ":" + edit.entry.id) changes[key] = edit
            }
        }
    }

    private fun key(api: Emby, id: String) = api.origin(id).tag + ":" + api.raw(id)
    fun value(api: Emby, song: Entry): Boolean? {
        val id = key(api,song.id)
        return (changes[id] ?: sent[id])?.entry?.favorite
    }

    fun put(api: Emby, song: Entry, enabled: Boolean) {
        val src = api.origin(song.id)
        val id = key(api,song.id)
        val row = song.copy(id = api.raw(song.id), favorite = enabled,
            albumId = api.raw(song.albumId),
            artwork = if (api.sources.isEmpty() || src.local != null) song.artwork
                else song.artwork?.toHttpUrlOrNull()?.newBuilder()?.removeAllQueryParameters(ROUTE)?.build()?.toString())
        val change = Edit(src.tag,row)
        if (src.local != null) {
            src.local.favorite(row.id, enabled)
            sent[id] = change
            return
        }
        errors.remove(id)
        sent.remove(id)
        changes[id] = change
        prefs.edit().putString(id,packEntries(listOf(row)).toString()).apply()
    }

    fun lastError(api: Emby): String? = errors.entries.firstOrNull { (id,_) ->
        api.leaves.any { id.startsWith(it.tag + ":") }
    }?.value

    fun pending(api: Emby): Int = changes.values.count { change -> api.leaves.any { it.tag == change.owner } }

    fun drop(source: Emby) {
        val edit = prefs.edit()
        changes.keys.filter { it.startsWith(source.tag+":") }.forEach { key -> changes.remove(key); errors.remove(key); edit.remove(key) }
        sent.keys.filter { it.startsWith(source.tag+":") }.forEach { sent.remove(it) }
        edit.apply()
    }

    // Each upload pass uses the live profile, never credentials from the journal.
    // An in-flight response must not erase a newer toggle, even when values repeat.
    suspend fun flush(sources: List<Emby>, current: (Account) -> Boolean = { true }): Int {
        var completed = 0
        for ((key,change) in changes.toMap()) {
            val api = sources.firstOrNull { it.tag == change.owner && it.local == null } ?: continue
            if (changes[key] !== change || !current(api.account)) continue
            try {
                api.favorite(change.entry.id,change.entry.favorite)
                currentCoroutineContext().ensureActive()
                if (changes[key] === change && current(api.account)) {
                    errors.remove(key)
                    changes.remove(key)
                    sent[key] = change
                    prefs.edit().remove(key).apply()
                    completed++
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                if (changes[key] === change && current(api.account)) errors[key] = e.issue(Issue("S04","收藏同步失败")).code
            }
        }
        return completed
    }

    fun overlay(api: Emby, kind: Kind, rows: List<Entry>, confirm: Boolean = false): List<Entry> {
        if (kind != Kind.FAVORITES && kind != Kind.SAVED_PLAYLISTS) return rows
        val edits = (sent.toMap() + changes.toMap()).filterValues { change ->
            (change.entry.type == "Playlist") == (kind == Kind.SAVED_PLAYLISTS) &&
                api.leaves.any { it.tag == change.owner }
        }
        if (edits.isEmpty()) return rows
        val visible = rows.associateByTo(linkedMapOf()) { it.id }
        for ((id,change) in edits) {
            val src = api.leaves.first { it.tag == change.owner }
            val item = if (api.sources.isEmpty()) change.entry else src.scoped(change.entry)
            if (confirm && sent[id] === change && (item.id in visible) == item.favorite) sent.remove(id)
            if (item.favorite) visible.putIfAbsent(item.id,item) else visible.remove(item.id)
        }
        return visible.values.toList()
    }
}
