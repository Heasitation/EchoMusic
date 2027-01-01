@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package app.echobay.music

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

private val categories = listOf(Kind.ALL to Icons.Rounded.MusicNote, Kind.PLAYLISTS to Icons.AutoMirrored.Rounded.QueueMusic,
    Kind.ALBUMS to Icons.Rounded.Album, Kind.ARTISTS to Icons.Rounded.Mic)
internal val tabs = listOf("首页" to Icons.Rounded.Home, "音乐库" to Icons.Rounded.LibraryMusic, "我的" to Icons.Rounded.Person)

private data class Detail(val query: Query? = null, val entry: Entry? = null, val chart: String? = null)
private enum class SettingsPage { SERVICES, PREFERENCES }

@Composable fun Browse(model: MusicModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var search by rememberSaveable { mutableStateOf("") }
    var settings by remember { mutableStateOf<SettingsPage?>(null) }
    val focus = LocalFocusManager.current
    val paths = remember { List(tabs.size) { mutableStateListOf<Detail>() } }
    val stack = paths[tab]
    var direction by remember { mutableIntStateOf(1) }
    fun push(detail: Detail) {
        val current = paths[tab]
        if (current.lastOrNull() == detail) return
        focus.clearFocus()
        direction = 1
        current.add(detail)
    }
    fun open(kind: Kind, entry: Entry?) = push(Detail(Query(kind,entry?.id.orEmpty()),entry))
    fun select(next: Int) {
        focus.clearFocus()
        direction = if (next <= tab) -1 else 1
        if (next == tab) {
            paths[tab].clear()
            if (tab == 1) search = ""
        } else {
            tab = next
            if (next == 0 && paths[0].isEmpty()) model.revisitHome()
        }
    }
    val mode = model.api?.account?.mode
    val localVisible = mode == SourceMode.ALL || mode == SourceMode.PHONE
    val sections = if (localVisible) categories.take(1) + (Kind.LOCAL to Icons.Rounded.PhoneAndroid) + categories.drop(1) else categories
    val permission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { allowed ->
        if (allowed) model.includePhone() else model.toast("请在系统设置中允许潮音读取音乐和音频")
    }
    LaunchedEffect(model.showPhoneLibrary) {
        if (model.showPhoneLibrary && localVisible) {
            model.showPhoneLibrary = false
            select(1)
            paths[1].clear()
            paths[1].add(Detail(Query(Kind.LOCAL)))
        }
    }
    val top = stack.lastOrNull()
    fun back() {
        focus.clearFocus()
        direction = -1
        when {
            stack.isNotEmpty() -> stack.removeAt(stack.lastIndex)
            tab == 1 && search.isNotEmpty() -> search = ""
            tab != 0 -> select(0)
        }
    }
    BackHandler((top != null || tab != 0) && settings == null && !model.expanded && !model.adding) { back() }

    @Composable fun Header(root: Int, detail: Detail? = null) {
        Row(Modifier.fillMaxWidth().padding(start = if (detail == null) 20.dp else 4.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (detail != null) Glyph(Icons.AutoMirrored.Rounded.ArrowBack,"返回",Accent) { back() }
            val title = if (detail?.chart != null) "榜单热歌" else detail?.query?.kind?.label
                ?: if (root == 0) "潮音" else tabs[root].first
            Line(title,if (detail == null) 32 else 22,bold = true,modifier = Modifier.weight(1f))
            if (root == 2 && detail == null) {
                if (model.browsingCurrentId != null) Glyph(Icons.Rounded.MyLocation,"定位当前收藏",Accent,22) {
                    model.page(Query(Kind.FAVORITES)).locateRequest++
                }
                Glyph(Icons.Rounded.Settings,"设置",White,23) { settings = SettingsPage.PREFERENCES }
            }
            ServiceButton(model) { focus.clearFocus(); settings = SettingsPage.SERVICES }
        }
    }

    Column(Modifier.fillMaxSize().aurora(paletteFor(model.palette)).statusBarsPadding().navigationBarsPadding().imePadding()) {
        Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
            PreparedPage(tab == 0 && top == null,direction) {
                Column {
                    Header(0)
                    Songs(model,Query(Kind.RECENT),null,tab == 0 && top == null,
                        showChart = { push(Detail(chart = it)) },open = ::open)
                }
            }
            PreparedPage(tab == 1 && top == null,direction) {
                Column {
                    Header(1)
                    TextField(search, { search = it }, Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 10.dp),
                        singleLine = true, shape = Round, placeholder = { Text("搜索歌曲") },
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() }),
                        leadingIcon = { Icon(Icons.Rounded.Search, null) },
                        trailingIcon = { if (search.isNotEmpty()) Glyph(Icons.Rounded.Cancel, "清除", Soft, 20) { search = "" } },
                        colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent,
                            unfocusedIndicatorColor = Color.Transparent, unfocusedContainerColor = Panel, focusedContainerColor = Panel))
                    PageTurn(search.isNotBlank(),0,Modifier.fillMaxSize()) { searching ->
                        if (searching) {
                            val term = search.trim()
                            if (term.isNotEmpty()) Column(Modifier.fillMaxSize()) {
                                SongSearch(model,term) { open(Kind.ALBUM,it) }
                            }
                        } else {
                            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                items(sections) { (kind, icon) ->
                                    Row(Modifier.fillMaxWidth().glass(Round).clickable {
                                        if (kind == Kind.LOCAL && model.api?.leaves?.none { it.local != null } == true)
                                            permission.launch(audioPermission)
                                        else open(kind,null)
                                    }
                                        .padding(17.dp), verticalAlignment = Alignment.CenterVertically) {
                                        Icon(icon, null, Modifier.size(27.dp), tint = Accent)
                                        Line(kind.label, 17, bold = true, modifier = Modifier.weight(1f).padding(start = 18.dp))
                                        Icon(Icons.Rounded.ChevronRight, null, tint = Soft)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            PreparedPage(tab == 2 && top == null,direction) {
                Column {
                    Header(2)
                    Songs(model,Query(Kind.FAVORITES),null,tab == 2 && top == null,open = ::open)
                }
            }
            PageTurn(top,stack.size,Modifier.fillMaxSize().zIndex(2f)) { detail ->
                if (detail != null) Column(Modifier.fillMaxSize()) {
                    Header(tab,detail)
                    detail.chart?.let { ChartScreen(model,it) }
                    detail.query?.let { query ->
                        if (query.kind == Kind.ALL) ScanBar(model,model.page(query))
                        Songs(model,query,detail.entry,visible = detail == top,open = ::open)
                    }
                }
            }
        }
        model.current?.let { MiniPlayer(model,it) }
        GlassNav(tab,::select)
    }
    if (LocalLayerActive.current) {
        settings?.let { Settings(model,it == SettingsPage.PREFERENCES) { settings = null } }
            ?: model.missed?.let { ChangeChartSource(model,it) }
    }
}

// All header controls share the same full-width frame, independent of the song index.
@Composable private fun FavoritesHeader(
    model: MusicModel,
    rows: List<Entry>,
    open: (Kind) -> Unit,
    showLists: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            listOf(Kind.HISTORY to Icons.Rounded.History, Kind.SAVED_PLAYLISTS to Icons.Rounded.Favorite)
                .forEach { (kind, icon) ->
                    Column(Modifier.weight(1f).glass(Round,Accent.copy(.085f))
                        .clickable { open(kind) }.padding(15.dp)) {
                        Icon(icon, null, Modifier.size(27.dp), tint = Accent)
                        Spacer(Modifier.height(14.dp))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Line(kind.label,16,bold = true,modifier = Modifier.weight(1f))
                            Icon(Icons.Rounded.ChevronRight,null,Modifier.size(20.dp),tint = Soft)
                        }
                    }
                }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)
            .glass(Round, Accent.copy(.07f)).clickable { showLists() }
            .padding(start = 15.dp, end = 5.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.AutoMirrored.Rounded.QueueMusic, null, tint = Accent)
            Line("自建歌单",16,bold = true,modifier = Modifier.padding(start = 10.dp).weight(1f))
            Line("${model.userLists.lists.size} 个",13,Soft)
            Glyph(Icons.Rounded.ChevronRight,"查看自建歌单",Soft,21) { showLists() }
        }
        val pending = model.api?.let(model.favorites::pending) ?: 0
        if (pending > 0) PulseTextButton(model::syncFavorites) {
            Icon(Icons.Rounded.CloudUpload,null,Modifier.size(17.dp))
            val error = model.api?.let(model.favorites::lastError)
            Text("  $pending 项待同步" + (error?.let { " · $it" } ?: "") + " · 立即重试")
        }
        Row(Modifier.fillMaxWidth().padding(top = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Line("我喜欢的音乐",21,bold = true,modifier = Modifier.weight(1f))
            if (rows.isNotEmpty()) {
                Glyph(Icons.Rounded.Shuffle,"随机播放收藏",Accent,21) { model.play(rows,rows.indices.random(),true) }
                Glyph(Icons.Rounded.PlayArrow,"播放收藏",Accent,30) { model.play(rows,0) }
            }
        }
    }
}

@Composable internal fun Songs(model: MusicModel, query: Query, header: Entry?, visible: Boolean = true, showChart: (String) -> Unit = {}, open: (Kind, Entry?) -> Unit) {
    val page = remember(model.api, query) { model.page(query) }
    val scope = rememberCoroutineScope()
    val grid = query.kind.grid
    val indexed = query.kind.indexable
    val indexData = page.letters ?: if (indexed && visible && !page.scanning) rememberLetters(page.items,grid) else null
    val rows = indexData?.songs ?: page.items
    val groups = indexData?.groups.orEmpty()
    val latestRows by rememberUpdatedState(rows)
    val latestGroups by rememberUpdatedState(groups)
    val rail = groups.size >= 2
    val personal = query.kind == Kind.FAVORITES
    val itemInset = if (rail) 27.dp else 0.dp
    val leading = (if (header != null) 1 else 0) + (if (!grid) 1 else 0)
    val showOrigin = query.kind != Kind.LOCAL && model.api?.sources?.isNotEmpty() == true
    val home = query.kind == Kind.RECENT
    var refreshing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Entry?>(null) }
    var sources by remember { mutableStateOf<List<Entry>?>(null) }
    var lists by remember { mutableStateOf<List<Entry>?>(null) }
    var highlighted by remember { mutableStateOf<String?>(null) }
    val highlight = remember { Animatable(0f) }
    if (personal) LaunchedEffect(page.locateRequest, visible, model.browsingCurrentId) {
        val request = page.locateRequest
        if (!visible || request == 0) return@LaunchedEffect
        try {
            val id = model.browsingCurrentId ?: return@LaunchedEffect
            if (page.busy) snapshotFlow { page.busy }.first { !it }
            val index = latestRows.indexOfFirst { it.id == id }
            if (index < 0) {
                model.toast("当前歌曲不在我喜欢的音乐中")
                return@LaunchedEffect
            }
            val sections = latestGroups
            val headers = if (sections.size > 1) sections.count { it.start <= index } else 0
            val row = 1 + headers + index
            val centerOffset = -(page.scroll.layoutInfo.viewportSize.height * .38f).toInt()
            val layout = page.scroll.layoutInfo
            if (layout.visibleItemsInfo.none { it.index == row && it.offset >= layout.viewportStartOffset &&
                    it.offset + it.size <= layout.viewportEndOffset })
                page.scroll.animateScrollToItem(row, centerOffset)
            highlighted = id
            highlight.snapTo(0f)
            highlight.animateTo(.32f, tween(180))
            delay(500)
            highlight.animateTo(0f, tween(850))
        } finally {
            highlighted = null
            if (page.locateRequest == request) page.locateRequest = 0
        }
    }
    LaunchedEffect(model.revision,visible,page.publication(model)) {
        if (!visible && page.letters != null) return@LaunchedEffect
        model.ensurePage(page, indexed && visible)
    }
    PullToRefreshBox(refreshing, {
        if (page.hasFailedSources && !page.showingSaved) scope.launch {
            refreshing = true
            try { page.retrySources(model) } finally { refreshing = false }
        } else if (query.kind == Kind.ALL) model.rescanLibrary()
        else scope.launch {
            if (home) model.refreshCharts(true)
            refreshing = true
            try { page.load(model, manual = true, indexed = indexed) } finally { refreshing = false }
        }
    }) {
        LazyColumn(Modifier.fillMaxSize(), state = page.scroll,
            contentPadding = PaddingValues(bottom = 18.dp)) {
            if (personal) item("personal") {
                FavoritesHeader(model, rows, open = { open(it, null) }, showLists = { lists = emptyList() })
            }
            // A stable first item keeps a fast chart response from anchoring
            // the viewport below the daily recommendations as they arrive.
            if (home) item("home-shelves") {
                Column {
                    if (page.hasFailedSources && !page.showingSaved) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp,vertical = 6.dp)
                            .glass(RoundedCornerShape(16.dp),White.copy(.055f)).padding(start = 12.dp,end = 4.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(page.notice.orEmpty(),modifier = Modifier.weight(1f).padding(vertical = 10.dp),
                                color = Soft,fontSize = 13.sp,lineHeight = 18.sp)
                            if (page.busy) CircularProgressIndicator(Modifier.padding(12.dp).size(20.dp),strokeWidth = 2.dp)
                            else PulseTextButton({ scope.launch { page.retrySources(model) } }) { Text("重试") }
                        }
                    }
                    if (page.showingSaved) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),verticalAlignment = Alignment.CenterVertically) {
                            Text(if (page.busy) "正在更新 · 显示上次内容" else listOfNotNull(page.error,"显示上次内容").joinToString(" · "),
                                Modifier.weight(1f).padding(vertical = 10.dp),color = Soft,fontSize = 13.sp)
                            if (!page.busy) PulseTextButton({ scope.launch { page.load(model,manual = true) } }) { Text("重试") }
                        }
                    }
                    val data = model.discovery
                    if (rows.isNotEmpty()) {
                        Daily(model, data.daily.ifEmpty { rows.take(12) })
                        Picks(model, data) { selected = it }
                    }
                    ChartShelf(model,showChart)
                }
            }
            if (home && model.discovery.history.isNotEmpty()) item("history") {
                MusicShelf(model, model.discovery.history, "最近播放", "")
            }
            if (home && page.albums.isNotEmpty()) {
                item {
                    Row(Modifier.padding(start = 20.dp).clickable { open(Kind.ALBUMS, null) }.padding(vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Line("新入库专辑", 21, bold = true)
                        Icon(Icons.Rounded.ChevronRight, "全部专辑", tint = Soft)
                    }
                    LazyRow(contentPadding = PaddingValues(horizontal = 20.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(page.albums,key = { it.id },contentType = { "album" }) { album -> Tile(album, Modifier.width(152.dp), false) { open(Kind.ALBUM, album) } }
                    }
                    Spacer(Modifier.height(14.dp))
                }
            }
            if (header != null) item {
                Column(Modifier.fillMaxWidth().padding(end = itemInset).padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Cover(header, Modifier.size(190.dp), 16, query.kind == Kind.ARTIST)
                    Spacer(Modifier.height(12.dp))
                    Line(header.title, 22, bold = true)
                    if (header.artist.isNotBlank()) Line(header.artist, 16, Accent)
                    if (query.kind == Kind.PLAYLIST) {
                        val saved = model.favorite(header)
                        PulseTextButton({ model.toggleFavorite(header) }) {
                            Icon(if (saved) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,null,Modifier.size(19.dp))
                            Text(if (saved) "  取消收藏歌单" else "  收藏歌单")
                        }
                    }
                }
            }
            if (rows.isNotEmpty() && !grid && query.kind != Kind.FAVORITES) item {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp + itemInset, top = 4.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (home) Line("最近添加", 21, bold = true)
                    else PulseTextButton({ model.play(rows, 0) }) {
                        Icon(Icons.Rounded.PlayArrow, null)
                        Text("从头播放")
                    }
                    Spacer(Modifier.weight(1f))
                    PulseTextButton({ model.play(rows, rows.indices.random(), true) }) {
                        Icon(Icons.Rounded.Shuffle, null, Modifier.size(19.dp))
                        Text("  随机播放")
                    }
                }
            }
            val ranges = if (rail) groups else listOf(Section("",0,rows.size,0))
            for (group in ranges) {
                if (rail) item("letter-" + group.letter,contentType = "letter") {
                    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 13.dp + itemInset, top = 9.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Line(group.letter,18,Accent,true)
                        HorizontalDivider(Modifier.weight(1f).padding(horizontal = 12.dp),color = White.copy(.10f))
                        Line(group.count.toString(),12,Soft)
                    }
                }
                if (grid) {
                    // Rows are re-paired when indexing adds section headers. Don't
                    // pin the first preview card halfway down the sorted grid.
                    items((group.count + 1) / 2,key = { "grid-" + group.letter + "-" + rows[group.start + 2*it].id },
                        contentType = { "grid" }) { row ->
                        Row(Modifier.fillMaxWidth().padding(end = itemInset).padding(horizontal = 20.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            repeat(2) { col ->
                                val n = row * 2 + col
                                val item = if (n < group.count) rows.getOrNull(group.start + n) else null
                                if (item == null) Spacer(Modifier.weight(1f))
                                else Box(Modifier.weight(1f)) {
                                    val playlist = query.kind in listOf(Kind.PLAYLISTS,Kind.SAVED_PLAYLISTS)
                                    Tile(item, Modifier.fillMaxWidth(), query.kind == Kind.ARTISTS, if (showOrigin) model.api?.label(item.id) else null) {
                                        open(when (query.kind) {
                                            Kind.ARTISTS -> Kind.ARTIST
                                            Kind.PLAYLISTS, Kind.SAVED_PLAYLISTS -> Kind.PLAYLIST
                                            else -> Kind.ALBUM
                                        }, item)
                                    }
                                    if (playlist) {
                                        val saved = model.favorite(item)
                                        PulseIconButton({ model.toggleFavorite(item) }, Modifier.align(Alignment.TopEnd)) {
                                            Icon(if (saved) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                                                if (saved) "取消收藏歌单" else "收藏歌单",
                                                Modifier.size(34.dp).glass(base = Color.Black.copy(.46f)).padding(7.dp),
                                                tint = if (saved) Accent else White)
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else items(group.count,key = {
                    val position = group.start + it
                    // Emby playlists may contain the same track multiple times.
                    if (query.kind == Kind.PLAYLIST) "playlist-$position-${rows[position].id}"
                    else "track-" + rows[position].id
                },contentType = { "track" }) { n ->
                    val index = group.start + n
                    val song = rows[index]
                    val versions = page.variants[song.id]
                    val active = model.browsingCurrentId == song.id || versions?.any { it.id == model.browsingCurrentId } == true
                    SongRow(song, active, { model.play(rows, index); model.expanded = true },
                        if (showOrigin) model.api?.label(song.id) else null, moving = model.audible && !model.expanded && visible, endInset = itemInset,
                        flash = if (highlighted == song.id) highlight.value else 0f) {
                        if (versions != null) Glyph(Icons.Rounded.Layers, "选择歌曲来源", Accent, 19) { sources = versions }
                        Glyph(Icons.Rounded.MoreHoriz, "歌曲菜单", Soft) { selected = song }
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!indexed && page.more && page.error == null) {
                        LaunchedEffect(rows.size) { page.load(model, append = true) }
                        if (!page.busy) PulseTextButton({ scope.launch { page.load(model, true) } }) { Text("加载更多") }
                    }
                    if (page.busy && !refreshing && rows.isEmpty()) CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 3.dp)
                    else if (page.error != null && !page.showingSaved) {
                        Text(page.error.orEmpty(), color = Soft)
                        PulseTextButton({
                            if (query.kind == Kind.ALL) model.rescanLibrary()
                            else scope.launch { page.load(model, manual = true, indexed = indexed) }
                        }) { Text("重试") }
                    } else if (rows.isEmpty() && !refreshing && !page.hasFailedSources) {
                        Spacer(Modifier.height(40.dp))
                        Icon(Icons.Rounded.LibraryMusic, null, Modifier.size(48.dp), tint = Soft)
                        Text(page.notice ?: when(query.kind) {
                            Kind.FAVORITES -> "收藏的音乐会出现在这里"
                            Kind.HISTORY -> "还没有播放记录"
                            Kind.SAVED_PLAYLISTS -> "在音乐库的歌单封面上点爱心即可收藏"
                            else -> "没有找到音乐"
                        },
                            Modifier.padding(12.dp), color = Soft, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        if (page.notice != null) PulseTextButton({ scope.launch { page.load(model, manual = true, indexed = indexed) } }) {
                            Text("重新检查")
                        }
                        if (query.kind == Kind.ALL) model.api?.takeIf {
                            it.sources.isEmpty() && it.local == null
                        }?.let { CatalogDiagnosis(it) }
                    }
                }
            }
        }
        if (rail) {
            // Reserve the index only alongside songs, including on small screens.
            Box(Modifier.matchParentSize().then(if (!personal) Modifier else Modifier.layout { child, constraints ->
                val header = page.scroll.layoutInfo.visibleItemsInfo.firstOrNull()?.takeIf { it.key == "personal" }
                val top = (header?.let { it.offset + it.size } ?: 0).coerceIn(0,constraints.maxHeight)
                val body = child.measure(constraints.offset(vertical = -top))
                layout(constraints.maxWidth,constraints.maxHeight) { body.placeRelative(0,top) }
            })) { LetterRail(groups,page.scroll,leading) }
        }
        if (!page.scanning && page.indexedCount > 0 && page.total > page.indexedCount) {
            LinearProgressIndicator(progress = { page.indexedCount.toFloat() / page.total.coerceAtLeast(1) },
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().height(2.dp),color = Accent)
        }
        if (rows.isNotEmpty() && page.notice != null && !page.hasFailedSources) {
            Line(page.notice.orEmpty(),12,Soft,modifier = Modifier.align(Alignment.BottomCenter)
                .glass(base = Panel).padding(horizontal = 13.dp,vertical = 6.dp))
        }
    }
    if (!LocalLayerActive.current) return
    lists?.let { UserListSheet(model,it,{ lists = null }) }
    sources?.let { versions ->
        VersionDialog(model,versions,{ sources = null }) { choice ->
            val index = rows.indexOfFirst { it.id == versions.first().id }
            if (index >= 0) {
                model.play(rows.toMutableList().apply { set(index, choice) },index)
                model.expanded = true
            }
            sources = null
        }
    }
    selected?.let { song ->
        SongMenuSheet(model,page.variants[song.id] ?: listOf(song),{ selected = null }) { dismiss,add ->
            SongRow(song,false,dismiss) {}
            SongSize(model,song)
            val liked = model.favorite(song)
            SheetAction(if (liked) "取消收藏" else "收藏", if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder) {
                model.toggleFavorite(song); dismiss()
            }
            SheetAction("下一首播放", Icons.AutoMirrored.Rounded.PlaylistPlay) { model.playNext(song); dismiss() }
            SheetAction("添加到歌单", Icons.AutoMirrored.Rounded.PlaylistAdd) {
                add()
            }
            model.api?.let { DownloadAction(model,it,song) }
            if (song.albumId.isNotBlank() && query.kind != Kind.ALBUM) {
                SheetAction("查看专辑", Icons.Rounded.Album) {
                    selected = null
                    open(Kind.ALBUM, song.copy(id = song.albumId, title = song.album))
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable fun SheetAction(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, action: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = action).padding(horizontal = 24.dp, vertical = 15.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Accent)
        Line(label, 17, modifier = Modifier.padding(start = 20.dp))
    }
}

@Composable private fun Tile(item: Entry, modifier: Modifier, circle: Boolean, origin: String? = null, action: () -> Unit) {
    Column(modifier.clickable(onClick = action)) {
        Cover(item, Modifier.fillMaxWidth().aspectRatio(1f), 14, circle)
        Spacer(Modifier.height(8.dp))
        Line(item.title, 15, bold = true)
        if (item.artist.isNotEmpty()) Line(item.artist, 13, Soft)
        if (origin != null) Line(origin, 11, Accent)
    }
}

@Composable private fun SourceGrade(song: Entry, owner: Emby?) {
    val source = owner?.let { if (it.sources.isEmpty()) it else it.routes[song.id.substringBefore(':')] }
    val phone = source?.local?.takeIf { song.type == "Audio" }
    val id = if (source?.local != null) song.id.removePrefix("${source.tag}:") else song.id
    val headers = phone?.headers
    // Lazy list disposal must not downgrade a known header to the MediaStore
    // MIME type for another 300 ms on every pass through the viewport.
    val cached = remember(headers,id) { headers?.get(id) }
    var header by remember(headers,id) { mutableStateOf(cached) }
    if (phone != null && cached == null) {
        LaunchedEffect(headers,id) {
            delay(300) // Skip file reads while flinging.
            header = phone.inspect(id)
        }
    }
    val grade = remember(header,song.signal,phone) {
        val detail = header
        if (detail != null) detail.fillFrom(song.signal).grade
        else song.signal.grade?.takeUnless { phone != null && it == AudioGrade.LOSSLESS }
    }
    grade?.let { QualityMark(it, Modifier.padding(end = 6.dp)) }
}

@Composable internal fun QualityMark(grade: AudioGrade, modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.onSurface
    Text(grade.badge, modifier.background(ink.copy(alpha = .085f), RoundedCornerShape(5.dp))
        .padding(horizontal = 5.dp, vertical = 1.dp),
        color = ink.copy(alpha = .74f), fontSize = 11.sp, lineHeight = 14.sp,
        fontWeight = FontWeight.Medium, letterSpacing = .1.sp, maxLines = 1, softWrap = false)
}

@Composable fun SongRow(song: Entry, active: Boolean, play: () -> Unit, origin: String? = null, moving: Boolean = false, endInset: Dp = 0.dp, flash: Float = 0f,
    owner: Emby? = (androidx.compose.ui.platform.LocalContext.current.applicationContext as? TideApp)?.api,
    trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(end = endInset)
        .then(if (flash > 0f) Modifier.background(Brush.horizontalGradient(listOf(Accent.copy(flash),Accent.copy(flash*.25f))), Round) else Modifier)
        .clickable(onClick = play).padding(start = 20.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Cover(song, Modifier.size(52.dp), 9,thumbnail = true)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Line(song.title, 16, if (active) Accent else White, true)
            Spacer(Modifier.height(5.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                SourceGrade(song,owner)
                if (origin != null) Line(origin,10,Accent,true,Modifier.padding(end = 6.dp).widthIn(max = 80.dp)
                    .background(Accent.copy(.105f), RoundedCornerShape(5.dp)).padding(horizontal = 4.dp,vertical = 1.dp))
                Line(song.artist.ifBlank { song.album.ifBlank { "未知艺人" } }, 13, Soft)
            }
        }
        if (active) PlayingBars(moving,Modifier.size(20.dp))
        else if (song.duration > 0) Line(durationString(song.duration), 12, Soft)
        trailing()
    }
}

@Composable fun QualityOptions(model: MusicModel, close: () -> Unit) {
    if (!model.supportsQuality()) return
    val song = model.current
    val transcode = model.canTranscode()
    val selected = if (model.quality > 0 && !transcode) AUTO_QUALITY else model.quality
    @Composable fun option(value: Int, label: String) {
        SheetAction(label, if (selected == value) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked) {
            model.changeQuality(value)
            close()
        }
    }
    option(AUTO_QUALITY,"自动 · 原音优先")
    option(DIRECT_QUALITY,directLabel(song,song?.let(model::infoFor)))
    if (transcode) for ((rate,name) in aacRates) option(rate,"$name · AAC ${rate / 1000} kbps")
    Text(if (transcode) "AAC 为目标码率，需服务端支持转码。实际音频流可在播放队列查看。"
        else "此账号未开放音频转码。", Modifier.padding(horizontal = 24.dp), color = Soft, fontSize = 12.sp)
}

@Composable fun Settings(model: MusicModel, direct: Boolean = false, close: () -> Unit) {
    var prefs by remember { mutableStateOf(direct) }
    val serviceScroll = rememberScrollState()
    val preferencesScroll = rememberScrollState()
    NavigationSheet(close) { dismiss ->
        val back: () -> Unit = { if (direct) dismiss() else prefs = false }
        LayerBack(prefs,back)
        PageTurn(prefs,if (prefs) 1 else 0,resize = true) { preferences ->
            if (preferences) Column(Modifier.verticalScroll(preferencesScroll).padding(bottom = 24.dp)) {
                Preferences(model,if (direct) "返回我的" else "返回我的唱片",back)
            } else Services(model,close,serviceScroll) { prefs = true }
        }
    }
}
