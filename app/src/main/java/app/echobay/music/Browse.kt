@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package app.echobay.music

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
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
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*

private val categories = listOf(Kind.ALL to Icons.Rounded.MusicNote, Kind.PLAYLISTS to Icons.AutoMirrored.Rounded.QueueMusic,
    Kind.ALBUMS to Icons.Rounded.Album, Kind.ARTISTS to Icons.Rounded.Mic)
internal val tabs = listOf("首页" to Icons.Rounded.Home, "音乐库" to Icons.Rounded.LibraryMusic, "我的" to Icons.Rounded.Person)

// Measure the main destinations ahead of navigation. Only place the active one,
// so hidden lists stay out of drawing, hit testing and accessibility.
@Composable private fun PreparedPage(visible: Boolean, content: @Composable BoxScope.() -> Unit) {
    Layout(modifier = if (visible) Modifier else Modifier.clearAndSetSemantics {},
        content = { Box(Modifier.fillMaxSize(), content = content) }) { children, constraints ->
        val page = children.single().measure(constraints)
        layout(page.width, page.height) { if (visible) page.placeRelative(0,0) }
    }
}

@Composable fun Browse(model: MusicModel) {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var search by rememberSaveable { mutableStateOf("") }
    var settings by remember { mutableStateOf(false) }
    var chart by remember { mutableStateOf<String?>(null) }
    val stack = remember { mutableStateListOf<Pair<Query, Entry?>>() }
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
            tab = 1
            stack.clear()
            stack.add(Query(Kind.LOCAL) to null)
        }
    }
    val top = stack.lastOrNull()
    val query = top?.first ?: when (tab) {
        0 -> Query(Kind.RECENT)
        1 -> if (search.isBlank()) null else Query(Kind.SEARCH, search.trim())
        2 -> Query(Kind.FAVORITES)
        else -> null
    }
    val back = { if (chart != null) chart = null else if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) else if (tab == 1 && search.isNotEmpty()) search = "" else tab = 0; Unit }
    BackHandler((chart != null || stack.isNotEmpty() || tab != 0) && !model.expanded) { back() }
    Column(Modifier.fillMaxSize().aurora(paletteFor(model.palette)).statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = if (top == null && chart == null) 20.dp else 4.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (top != null || chart != null) Glyph(Icons.AutoMirrored.Rounded.ArrowBack, "返回", Accent) { back() }
            val title = if (chart != null) "榜单热歌" else top?.first?.kind?.label ?: if (tab == 0) "潮音" else tabs[tab].first
            Line(title, if (top == null && chart == null) 32 else 22, bold = true, modifier = Modifier.weight(1f))
            model.api?.account?.let { account ->
                PulseIconButton({ settings = true }) { ProviderIcon(account, "切换服务") }
            }
        }
        if (tab == 1 && top == null) {
            TextField(search, { search = it }, Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 10.dp),
                singleLine = true, shape = Round, placeholder = { Text("搜索歌曲") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = { if (search.isNotEmpty()) Glyph(Icons.Rounded.Cancel, "清除", Soft, 20) { search = "" } },
                colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent, unfocusedContainerColor = Panel, focusedContainerColor = Panel))
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            PreparedPage(query?.kind == Kind.RECENT && chart == null) {
                Songs(model, Query(Kind.RECENT), null, showChart = { chart = it }) { kind, entry -> stack.add(Query(kind, entry?.id.orEmpty()) to entry) }
            }
            chart?.let { ChartScreen(model,it) }
            PreparedPage(query == null) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(sections) { (kind, icon) ->
                        Row(Modifier.fillMaxWidth().glass(Round).clickable {
                            if (kind == Kind.LOCAL && model.api?.leaves?.none { it.local != null } == true)
                                permission.launch(audioPermission)
                            else stack.add(Query(kind) to null)
                        }
                            .padding(17.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(icon, null, Modifier.size(27.dp), tint = Accent)
                            Line(kind.label, 17, bold = true, modifier = Modifier.weight(1f).padding(start = 18.dp))
                            Icon(Icons.Rounded.ChevronRight, null, tint = Soft)
                        }
                    }
                }
            }
            PreparedPage(query?.kind == Kind.FAVORITES) {
                Songs(model,Query(Kind.FAVORITES),null, query?.kind == Kind.FAVORITES) { kind, entry -> stack.add(Query(kind,entry?.id.orEmpty()) to entry) }
            }
            if (query != null && query.kind !in listOf(Kind.RECENT, Kind.FAVORITES)) key(query) {
                Songs(model, query, top?.second) { kind, entry -> stack.add(Query(kind, entry?.id.orEmpty()) to entry) }
            }
        }
        model.current?.let { MiniPlayer(model, it) }
        GlassNav(tab) { chart = null; stack.clear(); tab = it }
    }
    model.missed?.let { ChangeChartSource(model,it) }
    if (settings) Settings(model) { settings = false }
}

@Composable private fun Songs(model: MusicModel, query: Query, header: Entry?, visible: Boolean = true, showChart: (String) -> Unit = {}, open: (Kind, Entry?) -> Unit) {
    val page = remember(model.api, query) { model.page(query) }
    val scope = rememberCoroutineScope()
    val grid = query.kind.grid
    val indexed = query.kind.indexable
    val groups = page.letters?.groups.orEmpty()
    val rail = groups.size >= 2
    val leading = (if (header != null) 1 else 0) + (if (!grid) 1 else 0)
    val showOrigin = query.kind != Kind.LOCAL && model.api?.sources?.isNotEmpty() == true
    val home = query.kind == Kind.RECENT
    var refreshing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Entry?>(null) }
    LaunchedEffect(model.revision,visible) {
        if (!visible && page.letters != null) return@LaunchedEffect
        if (query.kind == Kind.SEARCH) delay(300)
        model.ensurePage(page, indexed && visible)
    }
    PullToRefreshBox(refreshing, {
        if (home) model.refreshCharts(true)
        scope.launch { refreshing = true; try { page.load(model, manual = true, indexed = indexed) } finally { refreshing = false } }
    }) {
        LazyColumn(Modifier.fillMaxSize(), state = page.scroll,
            contentPadding = PaddingValues(end = if (rail) 27.dp else 0.dp, bottom = 18.dp)) {
            if (query.kind == Kind.FAVORITES) item("personal") {
                Row(Modifier.fillMaxWidth().padding(horizontal = 19.dp, vertical = 7.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    listOf(Kind.HISTORY to Icons.Rounded.History, Kind.SAVED_PLAYLISTS to Icons.Rounded.Favorite)
                        .forEach { (kind, icon) ->
                            Column(Modifier.weight(1f).glass(Round,Accent.copy(.085f))
                                .clickable { open(kind,null) }.padding(15.dp)) {
                                Icon(icon, null, Modifier.size(27.dp), tint = Accent)
                                Spacer(Modifier.height(14.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Line(kind.label,16,bold = true,modifier = Modifier.weight(1f))
                                    Icon(Icons.Rounded.ChevronRight,null,Modifier.size(20.dp),tint = Soft)
                                }
                            }
                        }
                }
                val pending = model.api?.let(model.favorites::pending) ?: 0
                if (pending > 0) PulseTextButton(model::syncFavorites,Modifier.padding(start = 12.dp)) {
                    Icon(Icons.Rounded.CloudUpload,null,Modifier.size(17.dp))
                    Text("  $pending 项待同步 · 立即重试")
                }
                Row(Modifier.fillMaxWidth().padding(start = 20.dp,end = 12.dp,top = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Line("我喜欢的音乐",21,bold = true,modifier = Modifier.weight(1f))
                    if (page.items.isNotEmpty()) {
                        Glyph(Icons.Rounded.Shuffle,"随机播放收藏",Accent,21) { model.play(page.items,page.items.indices.random(),true) }
                        Glyph(Icons.Rounded.PlayArrow,"播放收藏",Accent,30) { model.play(page.items,0) }
                    }
                }
            }
            // A stable first item keeps a fast chart response from anchoring
            // the viewport below the daily recommendations as they arrive.
            if (home) item("home-shelves") {
                Column {
                    val data = model.discovery
                    if (page.items.isNotEmpty()) {
                        Daily(model, data.daily.ifEmpty { page.items.take(12) })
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
                        items(page.albums) { album -> Tile(album, Modifier.width(152.dp), false) { open(Kind.ALBUM, album) } }
                    }
                    Spacer(Modifier.height(14.dp))
                }
            }
            if (header != null) item {
                Column(Modifier.fillMaxWidth().padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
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
            if (page.items.isNotEmpty() && !grid && query.kind != Kind.FAVORITES) item {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 4.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (home) Line("最近添加", 21, bold = true)
                    else PulseTextButton({ model.play(page.items, 0) }) {
                        Icon(Icons.Rounded.PlayArrow, null)
                        Text("从头播放")
                    }
                    Spacer(Modifier.weight(1f))
                    PulseTextButton({ model.play(page.items, page.items.indices.random(), true) }) {
                        Icon(Icons.Rounded.Shuffle, null, Modifier.size(19.dp))
                        Text("  随机播放")
                    }
                }
            }
            val ranges = if (rail) groups else listOf(Section("",0,page.items.size,0))
            for (group in ranges) {
                if (rail) item("letter-" + group.letter) {
                    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 13.dp, top = 9.dp, bottom = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Line(group.letter,18,Accent,true)
                        HorizontalDivider(Modifier.weight(1f).padding(horizontal = 12.dp),color = White.copy(.10f))
                        Line(group.count.toString(),12,Soft)
                    }
                }
                if (grid) {
                    items((group.count + 1) / 2) { row ->
                        Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                            horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            repeat(2) { col ->
                                val n = row * 2 + col
                                val item = if (n < group.count) page.items.getOrNull(group.start + n) else null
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
                } else items(group.count) { n ->
                    val index = group.start + n
                    val song = page.items[index]
                    SongRow(song, model.current?.id == song.id, { model.play(page.items, index); model.expanded = true },
                        if (showOrigin) model.api?.label(song.id) else null, moving = model.audible && !model.expanded && visible) {
                        Glyph(Icons.Rounded.MoreHoriz, "歌曲菜单", Soft) { selected = song }
                    }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (!indexed && page.more && page.error == null) {
                        LaunchedEffect(page.items.size) { page.load(model, append = true) }
                        if (!page.busy) PulseTextButton({ scope.launch { page.load(model, true) } }) { Text("加载更多") }
                    }
                    if (page.busy && !refreshing && page.items.isEmpty()) CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 3.dp)
                    else if (page.error != null) {
                        Text(page.error.orEmpty(), color = Soft)
                        PulseTextButton({ scope.launch { page.load(model, manual = true, indexed = indexed) } }) { Text("重试") }
                    } else if (page.items.isEmpty() && !refreshing) {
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
                    }
                }
            }
        }
        if (rail) LetterRail(groups,page.scroll,leading)
        if (page.indexedCount > 0 && page.total > page.indexedCount) {
            LinearProgressIndicator(progress = { page.indexedCount.toFloat() / page.total.coerceAtLeast(1) },
                modifier = Modifier.align(Alignment.TopCenter).fillMaxWidth().height(2.dp),color = Accent)
        }
        if (page.items.isNotEmpty() && page.notice != null) {
            Line(page.notice.orEmpty(),12,Soft,modifier = Modifier.align(Alignment.BottomCenter)
                .glass(base = Panel).padding(horizontal = 13.dp,vertical = 6.dp))
        }
    }
    selected?.let { song ->
        ModalBottomSheet({ selected = null }, containerColor = Panel) {
            SongRow(song, false, { selected = null }) {}
            val liked = model.favorite(song)
            SheetAction(if (liked) "取消收藏" else "收藏", if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder) {
                model.toggleFavorite(song); selected = null
            }
            SheetAction("下一首播放", Icons.AutoMirrored.Rounded.PlaylistPlay) { model.playNext(song); selected = null }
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

@Composable fun SongRow(song: Entry, active: Boolean, play: () -> Unit, origin: String? = null, moving: Boolean = false, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = play).padding(start = 20.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Cover(song, Modifier.size(52.dp), 9)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Line(song.title, 16, if (active) Accent else White, true)
            Spacer(Modifier.height(3.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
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

val qualities = listOf(0 to "原音优先", 320000 to "高音质 · 320 kbps", 128000 to "省流量 · 128 kbps")

@Composable fun QualityOptions(model: MusicModel, close: () -> Unit) {
    if (!model.supportsQuality()) return
    qualities.forEach { (rate, label) ->
        SheetAction(label, if (model.quality == rate) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked) {
            model.changeQuality(rate); close()
        }
    }
    Text("切换音质会重新载入当前队列。转码需服务商支持。", Modifier.padding(horizontal = 24.dp), color = Soft, fontSize = 12.sp)
}

@Composable fun Settings(model: MusicModel, close: () -> Unit) {
    var prefs by remember { mutableStateOf(false) }
    ModalBottomSheet(close, containerColor = Panel, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        BackHandler(prefs) { prefs = false }
        key(prefs) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                if (prefs) Preferences(model) { prefs = false }
                else Services(model, close) { prefs = true }
            }
        }
    }
}
