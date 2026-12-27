@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package app.echobay.music

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*

@Composable internal fun VersionDialog(model: MusicModel, versions: List<Entry>, close: () -> Unit,
                                       play: (Entry) -> Unit) {
    val library = remember(model.profiles,model.api,model.phoneAllowed) {
        model.getApplication<TideApp>().source(model.profiles,SourceMode.ALL) ?: model.api
    }
    AlertDialog(onDismissRequest = close, containerColor = Panel,
        title = { Text("选择歌曲来源") }, text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Line(versions.first().title,16,White,true)
                Spacer(Modifier.height(8.dp))
                versions.forEachIndexed { index, song ->
                    val owner = library?.leaves?.firstOrNull { it.tag == song.id.substringBefore(':') }
                    Row(Modifier.fillMaxWidth().clickable(enabled = owner != null) { play(song) }.padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Line(owner?.let { model.profiles.label(it.account) } ?: "来源不可用",15,if (index == 0) Accent else White,true)
                            Text(song.audioLabel(), fontSize = 12.sp,color = Soft)
                        }
                        if (owner != null) Icon(Icons.Rounded.PlayArrow,"播放此来源",tint = Accent)
                    }
                }
            }
        },confirmButton = { PulseTextButton(close) { Text("取消") } })
}

@Composable internal fun UserListSheet(model: MusicModel, incoming: List<Entry>, close: () -> Unit, scoped: Boolean = false) {
    NavigationSheet(close) { dismiss -> ListPages(model,incoming,dismiss,scoped) }
}

private enum class ListStep { BROWSE, NAME, PICK, EXTERNAL }
private data class ListDestination(val id: String?,val step: ListStep)
private class ImportSelection {
    var selected by mutableStateOf<Map<String,List<Entry>>>(emptyMap())
    var kind by mutableStateOf(Kind.ALL)
    var text by mutableStateOf("")
}

@Composable internal fun ListPages(model: MusicModel, incoming: List<Entry>, close: () -> Unit,
                                   scoped: Boolean = false, up: (() -> Unit)? = null) {
    val store = model.userLists
    val scope = rememberCoroutineScope()
    val adding = incoming.isNotEmpty()
    val rows = remember(incoming,model.api) { if (scoped) incoming else incoming.mapNotNull { model.api?.forList(it) } }
    var id by remember { mutableStateOf<String?>(null) }
    val list = store.lists.firstOrNull { it.id == id }
    var alphabetic by remember { mutableStateOf(true) }
    val letters = if (list != null && alphabetic) rememberLetters(list.grouped.songs) else null
    val order = letters?.songs ?: list?.grouped?.songs.orEmpty()
    var external by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var naming by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    var versions by remember { mutableStateOf<List<Entry>?>(null) }
    var busy by remember { mutableStateOf(false) }
    fun submit(action: suspend () -> Unit) {
        if (busy) return
        busy = true
        scope.launch(Dispatchers.Main.immediate) {
            try { action() }
            catch (e: CancellationException) { throw e }
            catch (e: IllegalArgumentException) { model.toast("I03 · " + e.inputHint("请检查歌单名称")) }
            catch (_: Exception) { model.toast("F08 · 无法保存歌单，请解锁手机并检查存储空间") }
            finally { busy = false }
        }
    }
    val back: () -> Unit = {
        when {
            busy -> Unit
            external -> external = false
            naming -> naming = false
            importing -> importing = false
            id != null -> id = null
            else -> (up ?: close)()
        }
    }
    val step = when {
        external -> ListStep.EXTERNAL
        naming -> ListStep.NAME
        importing -> ListStep.PICK
        else -> ListStep.BROWSE
    }
    val rootScroll = rememberLazyListState()
    val selection = remember(id,importing) { ImportSelection() }
    val depth = listOf(id != null,external,naming,importing).count { it }
    LayerBack(depth > 0 || up != null,back)
    PageTurn(ListDestination(id,step),depth) { destination ->
        val list = store.lists.firstOrNull { it.id == destination.id }
        val picking = destination.step == ListStep.PICK
        Column(Modifier.fillMaxWidth().fillMaxHeight(if (adding) .62f else .91f).imePadding()) {
            if (destination.step == ListStep.EXTERNAL) {
                ExternalPlaylist(model,list,busy,back) { title,tracks ->
                    submit {
                        if (list == null) {
                            id = store.name(null,title,tracks)
                            model.toast("已导入 ${store.lists.first { it.id == id }.grouped.songs.size} 首")
                        } else model.toast(store.add(list.id,tracks))
                        alphabetic = false
                        external = false
                        importing = false
                    }
                }
                return@Column
            }
            if (destination.step == ListStep.NAME) {
                var text by remember { mutableStateOf(list?.name.orEmpty()) }
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 22.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Line(if (list == null) "新建歌单" else "重命名歌单",21,bold = true)
                    TextField(text,{ text = it },Modifier.fillMaxWidth(),singleLine = true,shape = Round,
                        label = { Text("歌单名称") })
                    Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.End) {
                        PulseTextButton({ naming = false }) { Text("取消") }
                        Button({ submit {
                            val key = store.name(list?.id,text,rows)
                            naming = false
                            if (adding) { model.toast("已添加到「${text.trim()}」"); close() } else id = key
                        } },enabled = text.isNotBlank() && !busy) { Text(if (list == null) "创建" else "保存") }
                    }
                }
                return@Column
            }
            Row(Modifier.fillMaxWidth().padding(start = if (list == null && up == null) 22.dp else 6.dp,end = 9.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (list != null || up != null) Glyph(Icons.AutoMirrored.Rounded.ArrowBack,"返回",Accent) { back() }
                Line(when { picking -> "导入音乐"; list != null -> list.name; adding -> "添加到歌单"; else -> "自建歌单" },
                    21,bold = true,modifier = Modifier.weight(1f))
                if (list == null) PulseTextButton({ naming = true },enabled = store.loaded) {
                    Icon(Icons.Rounded.Add,null); Text("新建歌单")
                } else if (!picking) {
                    Glyph(Icons.Rounded.SortByAlpha, if (alphabetic) "按添加顺序" else "按首字母排序",
                        if (alphabetic) Accent else Soft, 21) { alphabetic = !alphabetic }
                    Glyph(Icons.Rounded.Edit,"重命名歌单",Soft,20) { naming = true }
                    Glyph(Icons.Rounded.DeleteOutline,"删除歌单",Soft,22) { deleting = true }
                }
            }
            if (store.failed) PulseTextButton({ scope.launch { store.load() } }) { Text("F09 · 读取歌单失败，点击重试") }
            if (!store.loaded || busy) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp),color = Accent)
            if (list == null) {
                if (store.loaded && !adding) SheetAction("导入外部歌单",Icons.Rounded.FileOpen) { external = true }
                if (store.loaded && store.lists.isEmpty()) Column(Modifier.fillMaxWidth().padding(top = 64.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.AutoMirrored.Rounded.QueueMusic,null,Modifier.size(54.dp),tint = Accent)
                    Text("创建第一张歌单",Modifier.padding(12.dp),color = White)
                    Line("从音乐库或喜欢的音乐中选择歌曲",14,Soft)
                }
                LazyColumn(state = rootScroll) {
                    items(store.lists,key = { it.id }) { item ->
                        Row(Modifier.fillMaxWidth().clickable {
                            if (!adding) { alphabetic = true; id = item.id } else submit {
                                model.toast(store.add(item.id,rows)); close()
                            }
                        }.padding(horizontal = 20.dp,vertical = 9.dp),verticalAlignment = Alignment.CenterVertically) {
                            val first = item.grouped.songs.firstOrNull()
                            val cover = first?.let { model.api?.forPlayback(it) }
                            if (cover != null) Cover(cover,Modifier.size(58.dp),12,
                                thumbnail = with(LocalDensity.current) { 58.dp.roundToPx() <= COVER_THUMB_PX })
                            else Box(Modifier.size(58.dp).glass(RoundedCornerShape(12.dp),Accent.copy(.16f)),
                                contentAlignment = Alignment.Center) { Icon(Icons.AutoMirrored.Rounded.QueueMusic,null,tint = Accent) }
                            Column(Modifier.weight(1f).padding(horizontal = 13.dp)) {
                                Line(item.name,17,bold = true)
                                Line("${item.grouped.songs.size} 首",13,Soft)
                            }
                            Icon(if (adding) Icons.Rounded.Add else Icons.Rounded.ChevronRight,null,tint = Soft)
                        }
                    }
                }
            } else if (picking) {
                SheetAction("导入外部歌单",Icons.Rounded.FileOpen) { external = true }
                ImportSongs(model,list,selection) { picked -> submit {
                    model.toast(store.add(list.id,picked)); importing = false
                } }
            } else {
                val songs = order
                Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp),verticalAlignment = Alignment.CenterVertically) {
                    PulseTextButton({ importing = true }) {
                        Icon(Icons.Rounded.AddCircleOutline,null)
                        Text("导入音乐",Modifier.padding(start = 5.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    if (songs.isNotEmpty()) {
                        PulseTextButton({ model.playList(list,songs.first(),rows = order); close() }) {
                            Icon(Icons.Rounded.PlayArrow,null); Text("播放全部 · ${songs.size}")
                        }
                        Glyph(Icons.Rounded.Shuffle,"随机播放歌单",Accent,21) { model.playList(list,songs.first(),true,order); close() }
                    }
                }
                val library = remember(model.profiles,model.api,model.phoneAllowed) {
                    model.getApplication<TideApp>().source(model.profiles,SourceMode.ALL) ?: model.api
                }
                IndexedSongList(songs, letters, "点「导入音乐」选择歌曲") { song ->
                    val options = list.grouped.versions(song)
                    val available = options.firstOrNull { library?.forPlayback(it) != null }
                    val display = available ?: song
                    val current = model.api?.let { api -> model.current?.let { api.forList(it).id } }
                    val label = if (available == null) "来源不可用" else library?.label(display.id)
                    SongRow(model.api?.forPlayback(display) ?: display.copy(artwork = null), options.any { it.id == current },
                        { if (available == null) model.toast("请重新添加对应服务或授权本地音乐")
                          else { model.playList(list,display,rows = order); close() } },label,model.audible) {
                        if (options.size > 1) Glyph(Icons.Rounded.Layers,"选择歌曲来源",Accent,19) { versions = options }
                        Glyph(Icons.Rounded.RemoveCircleOutline,"从歌单移除",Soft,20) {
                            submit { store.remove(list.id,song); model.toast("已从歌单移除") }
                        }
                    }
                }
            }
        }
    }
    versions?.let { options -> VersionDialog(model,options,{ versions = null }) { choice ->
        if (list != null) model.playList(list,choice,rows = order)
        close()
    } }
    if (deleting && list != null) AlertDialog({ deleting = false },containerColor = Panel,
        title = { Text("删除「${list.name}」？") },text = { Text("只移除本机歌单，歌曲和收藏都会保留。") },
        confirmButton = { PulseTextButton({ submit { store.delete(list.id); deleting = false; id = null } }) { Text("删除") } },
        dismissButton = { PulseTextButton({ deleting = false }) { Text("取消") } })
}

// A subsequence of an alphabetized list is already in the correct order.
// Rebuild only visible section offsets, retaining the original Entry instances.
internal fun importMatches(rows: List<Entry>, index: LetterIndex?, text: String, job: Job? = null): LetterIndex {
    val term = text.trim()
    if (term.isEmpty()) return index ?: letterIndex(rows,false,job)
    val matches = ArrayList<Entry>()
    val sections = ArrayList<Section>()
    val source = index?.songs ?: rows
    for (section in index?.groups ?: listOf(Section("",0,source.size,0))) {
        val start = matches.size
        for (i in section.start until section.start + section.count) {
            if (i % 256 == 0) job?.ensureActive()
            val song = source[i]
            if (song.title.contains(term,true) || song.artist.contains(term,true) || song.album.contains(term,true))
                matches.add(song)
        }
        if (matches.size > start && index != null)
            sections.add(Section(section.letter,start,matches.size-start,start+sections.size))
    }
    return if (index == null) letterIndex(matches,false,job) else LetterIndex(matches,sections)
}

@Composable private fun ImportSongs(model: MusicModel, list: UserList, selection: ImportSelection, confirm: (List<Entry>) -> Unit) {
    val api = model.api ?: return
    var selected by selection::selected
    val existing = remember(list) { list.entries.mapTo(hashSetOf()) { it.id } }
    var kind by selection::kind
    var text by selection::text
    val page = remember(api,kind) { model.page(Query(kind)) }
    LaunchedEffect(page) { model.ensurePage(page,true) }
    TextField(text,{ text = it },Modifier.fillMaxWidth().padding(horizontal = 20.dp),singleLine = true,
        placeholder = { Text("搜索歌名、艺人、专辑") },leadingIcon = { Icon(Icons.Rounded.Search,null) },shape = Round)
    Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp),horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(Kind.ALL,Kind.FAVORITES,Kind.HISTORY).forEach { tab ->
            FilterChip(kind == tab,{ kind = tab },{ Text(tab.label) })
        }
    }
    val rows = page.items
    val index = page.letters
    val term = text.trim()
    val letters = if (term.isEmpty()) index ?: rememberLetters(rows) else {
        var result by remember(page,rows,index,term) { mutableStateOf<LetterIndex?>(null,referentialEqualityPolicy()) }
        LaunchedEffect(page,rows,index,term) {
            result = withContext(Dispatchers.Default) { importMatches(rows,index,term,coroutineContext[Job]) }
        }
        result
    }
    val filtering = term.isNotEmpty() && letters == null
    val matches = letters?.songs ?: if (filtering) emptyList() else rows
    fun options(song: Entry) = (page.variants[song.id] ?: listOf(song)).map { api.forList(it) }.filterNot { it.id in existing }
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),verticalAlignment = Alignment.CenterVertically) {
        PulseTextButton({ selected = LinkedHashMap(selected).apply {
            matches.forEach { song -> options(song).takeIf { it.isNotEmpty() }?.let { put(song.id,it) } }
        } },
            enabled = !page.busy && matches.isNotEmpty()) { Text("全选") }
        if (selected.isNotEmpty()) PulseTextButton({ selected = emptyMap() }) { Text("清空") }
        Spacer(Modifier.weight(1f))
        Button({ confirm(selected.values.flatten()) },enabled = selected.isNotEmpty()) { Text("导入 ${selected.size} 首") }
    }
    if (page.busy || filtering) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp),color = Accent)
    page.error?.let { PulseTextButton({
        if (kind == Kind.ALL) model.rescanLibrary() else model.ensurePage(page,true)
    }) { Text("$it · 点击重试") } }
    key(kind,text) {
        IndexedSongList(matches, letters, if (page.busy || filtering) null else "没有找到音乐") { song ->
            val choices = options(song)
            val checked = song.id in selected
            val toggle = {
                if (checked) selected = selected - song.id else if (choices.isNotEmpty()) selected = selected + (song.id to choices)
                Unit
            }
            SongRow(song,false,toggle,if (api.sources.isNotEmpty()) api.label(song.id) else null) {
                Checkbox(checked || choices.isEmpty(), { toggle() }, enabled = choices.isNotEmpty())
            }
        }
    }
}

// The add flow is a child of the song menu. Keep one scrim and one sheet
// window, including when the song came from an aggregate search.
@Composable internal fun SongMenuSheet(model: MusicModel, rows: List<Entry>, close: () -> Unit,
                                       scoped: Boolean = false,
                                       menu: @Composable ColumnScope.(dismiss: () -> Unit, add: () -> Unit) -> Unit) {
    var adding by remember { mutableStateOf(false) }
    NavigationSheet(close) { dismiss ->
        PageTurn(adding,if (adding) 1 else 0,resize = true) { showLists ->
            if (showLists) ListPages(model,rows,dismiss,scoped) { adding = false }
            else Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                menu(dismiss) { adding = true }
            }
        }
    }
}
