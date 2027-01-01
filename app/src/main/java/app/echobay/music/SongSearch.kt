@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package app.echobay.music

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.unit.*
import androidx.compose.ui.platform.LocalFocusManager
import kotlinx.coroutines.*

// A query is sent only to the selected server(s). Reading an enabled phone library is independent of network latency.
private suspend fun searchRows(source: Emby, term: String): List<Entry> {
    val matches = linkedMapOf<String,Entry>()
    var start = 0
    do {
        currentCoroutineContext().ensureActive()
        val page = source.load(Query(Kind.SEARCH,term),start,200)
        val size = matches.size
        page.items.forEach { matches[it.id] = source.scoped(it) }
        if (size == matches.size) break
        start += page.items.size
    } while (start < page.total)
    return matches.values.toList()
}

internal fun searchIndex(songs: List<Entry>, localTag: String?, alphabetic: Boolean = false): Pair<LetterIndex,Map<String,List<Entry>>> {
    if (songs.isEmpty()) return LetterIndex(emptyList(),emptyList()) to emptyMap()
    val tag = songs.first().id.substringBefore(':')
    if (songs.all { it.id.substringBefore(':') == tag }) {
        val unique = songs.distinctBy { it.id }
        return letterIndex(unique,false) to emptyMap()
    }
    val grouped = recordings(songs)
    val versions = mutableMapOf<String,List<Entry>>()
    val preferred = grouped.songs.map { row ->
        val options = grouped.versions(row)
        val first = options.firstOrNull { it.id.substringBefore(':') == localTag } ?: row
        if (options.size > 1) versions[first.id] = options
        first
    }
    val (local,remote) = preferred.partition { it.id.substringBefore(':') == localTag }
    if (remote.isEmpty() || alphabetic) return letterIndex(preferred,false) to versions
    val online = letterIndex(remote,false)
    if (local.isEmpty()) return online to versions
    val sections = listOf(Section("本",0,local.size,0)) + online.groups.map {
        it.copy(start = it.start + local.size,row = it.row + local.size + 1)
    }
    return LetterIndex(local + online.songs,sections) to versions
}

// Owned by one search term. Switching a source only changes the projection
// of these results, not the lifetime of successful pages from other sources.
private class SourceMatches {
    var songs by mutableStateOf<List<Entry>?>(null)
    var error by mutableStateOf<String?>(null)
    var next by mutableIntStateOf(0)
    var request by mutableIntStateOf(0)
    var completed by mutableIntStateOf(-1)
    val loading get() = request != completed

    suspend fun load(source: Emby, term: String) {
        if (!loading) return
        val revision = request
        error = null
        try {
            if (source.local == null && revision == 0) delay(320)
            if (source.account.portalMusic) {
                val page = source.load(Query(Kind.SEARCH,term),next,60)
                currentCoroutineContext().ensureActive()
                val previous = songs.orEmpty()
                val combined = (previous + page.items.map(source::scoped)).distinctBy { it.id }
                val end = next + page.items.size
                next = if (combined.size > previous.size && end < page.total) end else 0
                songs = combined
            } else {
                val result = withContext(Dispatchers.IO) { searchRows(source,term) }
                currentCoroutineContext().ensureActive()
                songs = result
            }
        } catch (cancel: CancellationException) { throw cancel }
        catch (e: Exception) { error = e.issue().code }
        completed = revision
    }
}

private class SearchView {
    val scroll = LazyListState()
    var alphabetic by mutableStateOf(false)
    var indexed by mutableStateOf(emptyList<List<Entry>>())
    var sorted by mutableStateOf(false)
    var data by mutableStateOf(LetterIndex(emptyList(),emptyList()) to emptyMap<String,List<Entry>>())
}

@Composable internal fun SongSearch(model: MusicModel, term: String, openAlbum: (Entry) -> Unit) {
    val active = model.api ?: return
    val profiles = model.profiles
    val mixed = remember(active,profiles,model.phoneAllowed) {
        if (active.sources.isNotEmpty()) active.leaves
        else model.getApplication<TideApp>().source(profiles,SourceMode.ALL)?.leaves.orEmpty()
    }
    val sources = remember(active,mixed) { (active.leaves + mixed).distinctBy { it.tag } }
    val phone = sources.firstOrNull { it.local != null }
    val remote = sources.filter { it.local == null }
    val focus = LocalFocusManager.current
    val initial = when {
        active.sources.isNotEmpty() -> MIX
        mixed.none { it.tag == active.tag } -> active.tag
        phone != null && active.local == null -> if (remote.size == 1) MIX else "current+phone"
        else -> active.tag
    }
    var filter by remember(active,initial,sources) { mutableStateOf(initial) }
    fun select(value: String) {
        focus.clearFocus()
        filter = value
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (initial == "current+phone")
            FilterChip(filter == initial,{ select(initial) },{ Text("当前服务 + 本地") })
        if (mixed.size > 1) FilterChip(filter == MIX,
            { select(MIX) },{ Text("聚合搜索") })
        sources.forEach { src ->
            FilterChip(filter == src.tag,{ select(src.tag) },{ Text(profiles.label(src.account)) })
        }
    }
    val results = remember(term,sources) { sources.associate { it.tag to SourceMatches() } }
    val views = remember(term,sources) { mutableMapOf<String,SearchView>() }
    val mixedKeys = remember(mixed) { mixed.map { it.account.keyId }.toSet() }
    val included = sources.filter {
        (filter == MIX && it.account.keyId in mixedKeys) || filter == it.tag ||
            (filter == "current+phone" && (it === phone || it.tag == active.tag))
    }
    // With a remote service selected, mixed search owns a separate phone cache.
    // Keep its generation across terms, even while the phone filter is hidden.
    var phonePublication by remember(sources) { mutableIntStateOf(model.downloads.publication) }
    for (source in included) key(source.tag) {
        val bucket = results.getValue(source.tag)
        val publication = if (source.local != null) model.downloads.publication else 0
        LaunchedEffect(bucket,bucket.request,publication) {
            if (source.local != null && phonePublication != publication) {
                if (source !in active.leaves) source.local.invalidate()
                phonePublication = publication
                bucket.request++
            } else bucket.load(source,term)
        }
    }
    key(term,sources,filter) {
        val view = views.getOrPut(filter) { SearchView() }
        val state = view.scroll
        var alphabetic by view::alphabetic
        val buckets = included.map { results.getValue(it.tag) }
        val snapshot = buckets.map { it.songs.orEmpty() }
        val indexing = view.indexed != snapshot || view.sorted != alphabetic
        LaunchedEffect(snapshot,alphabetic) {
            if (!indexing) return@LaunchedEffect
            val sort = alphabetic
            val data = withContext(Dispatchers.Default) { searchIndex(snapshot.flatten(),phone?.tag,sort) }
            view.data = data
            view.indexed = snapshot
            view.sorted = sort
        }
        val loading = buckets.any { it.loading } || indexing
        val failed = included.filter { results.getValue(it.tag).let { bucket -> !bucket.loading && bucket.error != null } }
        val nextPortal = buckets.filter { it.next > 0 && it.error == null }
        val (index,variants) = view.data
        val songs = index.songs
        val rail = index.groups.size > 1
        var selected by remember { mutableStateOf<Entry?>(null) }
        var choosing by remember { mutableStateOf<Entry?>(null) }
        fun play(row: Entry, choice: Entry = row, shuffle: Boolean = false) {
            focus.clearFocus()
            model.playSearch(songs,row,choice,shuffle)
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp),color = Accent)
        if (failed.isNotEmpty()) PulseTextButton({
            failed.forEach { results.getValue(it.tag).request++ }
        },Modifier.padding(start = 12.dp)) {
            Text(failed.joinToString("、") { profiles.label(it.account) + "（" + results.getValue(it.tag).error + "）" } +
                " 暂不可用 · 重试")
        }
        Box(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(),state = state,contentPadding = PaddingValues(end = if (rail) 28.dp else 0.dp)) {
                item {
                    if (songs.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(start = 20.dp,end = 5.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Line("找到 ${songs.size} 首",15,Soft,modifier = Modifier.weight(1f))
                        if (phone != null && phone in included && !results.getValue(phone.tag).songs.isNullOrEmpty() &&
                            included.any { it !== phone && !results.getValue(it.tag).songs.isNullOrEmpty() })
                            Glyph(Icons.Rounded.SortByAlpha,if (alphabetic) "本地优先" else "全部按首字母排序",
                                if (alphabetic) Accent else Soft,21) { alphabetic = !alphabetic }
                        Glyph(Icons.Rounded.Shuffle,"随机播放搜索结果",Accent,20) { play(songs.random(),shuffle = true) }
                        Glyph(Icons.Rounded.PlayArrow,"播放搜索结果",Accent,26) { play(songs.first()) }
                    } else if (!loading && failed.isEmpty()) Text("没有找到音乐",Modifier.padding(24.dp),color = Soft)
                }
                for (group in index.groups) {
                    item("section-" + group.letter) {
                        Line(if (group.letter == "本") "手机本地 · ${group.count} 首" else group.letter,
                            16,Accent,true,Modifier.padding(start = 20.dp,top = 8.dp,bottom = 4.dp))
                    }
                    items(group.count,key = { "track-" + songs[group.start + it].id },contentType = { "track" }) { offset ->
                        val song = songs[group.start + offset]
                        val src = sources.first { it.tag == song.id.substringBefore(':') }
                        val options = variants[song.id]
                        val current = model.scopedCurrentId
                        val playing = song.id == current || options?.any { it.id == current } == true
                        val display = active.forPlayback(song) ?: if (src.local != null) song else song.copy(artwork = null)
                        SongRow(display,playing,{ play(song) },profiles.label(src.account),model.audible,owner = src) {
                            if (options != null) Glyph(Icons.Rounded.Layers,"选择歌曲来源",Accent,19) { choosing = song }
                            Glyph(Icons.Rounded.MoreHoriz,"歌曲菜单",Soft) { selected = song }
                        }
                    }
                }
                if (nextPortal.isNotEmpty() && !loading) item("more-portal") {
                    PulseTextButton({ nextPortal.forEach { it.request++ } },Modifier.fillMaxWidth()) { Text("继续搜索音乐目录") }
                }
            }
            if (rail) LetterRail(index.groups,state,1)
        }
        choosing?.let { row -> variants[row.id]?.let { choices ->
            VersionDialog(model,choices,{ choosing = null }) { choice -> choosing = null; play(row,choice) }
        } }
        selected?.let { song ->
            SongMenuSheet(model,variants[song.id] ?: listOf(song),{ selected = null },scoped = true) { dismiss,add ->
                val actual = active.forPlayback(song)
                Line(song.title,18,bold = true,modifier = Modifier.padding(horizontal = 24.dp))
                Line(song.audioLabel(),13,Soft,modifier = Modifier.padding(horizontal = 24.dp,vertical = 6.dp))
                SheetAction("添加到歌单",Icons.AutoMirrored.Rounded.PlaylistAdd) {
                    add()
                }
                sources.firstOrNull { it.tag == song.id.substringBefore(':') }?.let { provider ->
                    provider.forPlayback(song)?.let { DownloadAction(model,provider,it) }
                }
                if (actual != null) {
                    val liked = model.favorite(actual)
                    SheetAction(if (liked) "取消收藏" else "收藏",Icons.Rounded.Favorite) { model.toggleFavorite(actual); dismiss() }
                    SheetAction("下一首播放", Icons.AutoMirrored.Rounded.PlaylistPlay) { model.playNext(actual); dismiss() }
                    if (actual.albumId.isNotBlank()) SheetAction("查看专辑", Icons.Rounded.Album) {
                        selected = null
                        openAlbum(actual.copy(id = actual.albumId,title = actual.album))
                    }
                }
                Spacer(Modifier.height(22.dp))
            }
        }
    }
}
