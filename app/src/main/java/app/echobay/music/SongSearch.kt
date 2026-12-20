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

@Composable internal fun SongSearch(model: MusicModel, term: String, openAlbum: (Entry) -> Unit) {
    val active = model.api ?: return
    val profiles = model.profiles
    val sources = remember(active,profiles.saved,model.phoneAllowed) {
        val all = model.getApplication<TideApp>().source(profiles,SourceMode.ALL)
        (active.leaves + all?.leaves.orEmpty()).distinctBy { it.tag }
    }
    val phone = sources.firstOrNull { it.local != null }
    val remote = sources.filter { it.local == null }
    val initial = when {
        active.sources.isNotEmpty() -> MIX
        phone != null && active.local == null -> "current+phone"
        else -> active.tag
    }
    var filter by remember(active,initial) { mutableStateOf(initial) }
    var refresh by remember { mutableIntStateOf(0) }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (initial == "current+phone" && remote.size > 1)
            FilterChip(filter == initial,{ filter = initial },{ Text("当前服务 + 本地") })
        if (sources.size > 1) FilterChip(filter == MIX || (filter == "current+phone" && remote.size == 1),
            { filter = MIX },{ Text("聚合搜索") })
        sources.forEach { src ->
            FilterChip(filter == src.tag,{ filter = src.tag },{ Text(profiles.label(src.account)) })
        }
    }
    key(term,filter,refresh) {
        val state = rememberLazyListState()
        var alphabetic by remember { mutableStateOf(false) }
        val found = remember { mutableStateMapOf<String,List<Entry>>() }
        val errors = remember { mutableStateListOf<String>() }
        var loading by remember { mutableStateOf(true) }
        var data by remember { mutableStateOf(LetterIndex(emptyList(),emptyList()) to emptyMap<String,List<Entry>>()) }
        val nextPortal = remember { mutableStateMapOf<String,Int>() }
        var more by remember { mutableIntStateOf(0) }
        LaunchedEffect(more) {
            loading = true
            suspend fun load(src: Emby) {
                try {
                    if (src.account.portalMusic) {
                        val offset = nextPortal[src.tag] ?: 0
                        val page = src.load(Query(Kind.SEARCH,term),offset,60)
                        val end = offset + page.items.size
                        found[src.tag] = (found[src.tag].orEmpty() + page.items.map(src::scoped)).distinctBy { it.id }
                        if (end > offset && end < page.total) nextPortal[src.tag] = end
                        else nextPortal.remove(src.tag)
                    } else found[src.tag] = withContext(Dispatchers.IO) { searchRows(src,term) }
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { errors.add(profiles.label(src.account) + "（" + e.issue().code + "）") }
            }
            coroutineScope {
                if (more == 0 && phone != null && filter in setOf(MIX,"current+phone",phone.tag)) launch { load(phone) }
                remote.filter {
                    if (more > 0) it.tag in nextPortal else
                        filter == MIX || filter == it.tag || (filter == "current+phone" && it.tag == active.tag)
                }.forEach { server ->
                    launch { delay(320); load(server) }
                }
            }
            loading = false
        }
        val snapshot = found.toMap()
        LaunchedEffect(snapshot,alphabetic) {
            data = withContext(Dispatchers.Default) {
                searchIndex(sources.flatMap { snapshot[it.tag].orEmpty() },phone?.tag,alphabetic)
            }
        }
        val (index,variants) = data
        val songs = index.songs
        val rail = index.groups.size > 1
        var selected by remember { mutableStateOf<Entry?>(null) }
        var adding by remember { mutableStateOf<List<Entry>?>(null) }
        var choosing by remember { mutableStateOf<Entry?>(null) }
        fun play(row: Entry, choice: Entry = row, shuffle: Boolean = false) {
            val i = songs.indexOfFirst { it.id == row.id }
            if (i < 0) return
            val queue = songs.toMutableList().apply { set(i,choice) }
            if (queue.any { active.forPlayback(it) == null }) {
                model.selectMode(SourceMode.ALL)
                if (model.api?.sources.isNullOrEmpty()) return
                model.toast("已切换到聚合播放")
            }
            val server = model.api ?: return
            val resolved = queue.map { server.forPlayback(it) ?: return }
            model.play(resolved,i,shuffle)
            model.expanded = true
        }
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp),color = Accent)
        if (errors.isNotEmpty()) PulseTextButton({ refresh++ },Modifier.padding(start = 12.dp)) {
            Text(errors.joinToString("、") + " 暂不可用 · 重试")
        }
        Box(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(),state = state,contentPadding = PaddingValues(end = if (rail) 28.dp else 0.dp)) {
                item {
                    if (songs.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(start = 20.dp,end = 5.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Line("找到 ${songs.size} 首",15,Soft,modifier = Modifier.weight(1f))
                        if (phone != null && !snapshot[phone.tag].isNullOrEmpty() && snapshot.any { it.key != phone.tag && it.value.isNotEmpty() })
                            Glyph(Icons.Rounded.SortByAlpha,if (alphabetic) "本地优先" else "全部按首字母排序",
                                if (alphabetic) Accent else Soft,21) { alphabetic = !alphabetic }
                        Glyph(Icons.Rounded.Shuffle,"随机播放搜索结果",Accent,20) { play(songs.random(),shuffle = true) }
                        Glyph(Icons.Rounded.PlayArrow,"播放搜索结果",Accent,26) { play(songs.first()) }
                    } else if (!loading && errors.isEmpty()) Text("没有找到音乐",Modifier.padding(24.dp),color = Soft)
                }
                for (group in index.groups) {
                    item("section-" + group.letter) {
                        Line(if (group.letter == "本") "手机本地 · ${group.count} 首" else group.letter,
                            16,Accent,true,Modifier.padding(start = 20.dp,top = 8.dp,bottom = 4.dp))
                    }
                    items(group.count,key = { songs[group.start + it].id }) { offset ->
                        val song = songs[group.start + offset]
                        val src = sources.first { it.tag == song.id.substringBefore(':') }
                        val options = variants[song.id]
                        val current = model.current?.let { active.forList(it).id }
                        val playing = song.id == current || options?.any { it.id == current } == true
                        val display = active.forPlayback(song) ?: if (src.local != null) song else song.copy(artwork = null)
                        SongRow(display,playing,{ play(song) },profiles.label(src.account),model.audible) {
                            if (options != null) Glyph(Icons.Rounded.Layers,"选择歌曲来源",Accent,19) { choosing = song }
                            Glyph(Icons.Rounded.MoreHoriz,"歌曲菜单",Soft) { selected = song }
                        }
                    }
                }
                if (nextPortal.isNotEmpty() && !loading) item("more-portal") {
                    PulseTextButton({ more++ },Modifier.fillMaxWidth()) { Text("继续搜索音乐目录") }
                }
            }
            if (rail) LetterRail(index.groups,state,1)
        }
        choosing?.let { row -> variants[row.id]?.let { choices ->
            VersionDialog(model,choices,{ choosing = null }) { choice -> choosing = null; play(row,choice) }
        } }
        adding?.let { UserListSheet(model,it,{ adding = null },scoped = true) }
        selected?.let { song ->
            ModalBottomSheet({ selected = null },containerColor = Panel) {
                val actual = active.forPlayback(song)
                Line(song.title,18,bold = true,modifier = Modifier.padding(horizontal = 24.dp))
                Line(song.audioLabel(),13,Soft,modifier = Modifier.padding(horizontal = 24.dp,vertical = 6.dp))
                SheetAction("添加到歌单",Icons.AutoMirrored.Rounded.PlaylistAdd) {
                    adding = variants[song.id] ?: listOf(song); selected = null
                }
                sources.firstOrNull { it.tag == song.id.substringBefore(':') }?.let { provider ->
                    provider.forPlayback(song)?.let { DownloadAction(model,provider,it) }
                }
                if (actual != null) {
                    val liked = model.favorite(actual)
                    SheetAction(if (liked) "取消收藏" else "收藏",Icons.Rounded.Favorite) { model.toggleFavorite(actual); selected = null }
                    SheetAction("下一首播放", Icons.AutoMirrored.Rounded.PlaylistPlay) { model.playNext(actual); selected = null }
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
