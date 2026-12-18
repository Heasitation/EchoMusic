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

private val categories = listOf(Kind.FAVORITES to Icons.Rounded.Favorite, Kind.PLAYLISTS to Icons.AutoMirrored.Rounded.QueueMusic,
    Kind.ALBUMS to Icons.Rounded.Album, Kind.ARTISTS to Icons.Rounded.Mic, Kind.ALL to Icons.Rounded.MusicNote,
    Kind.HISTORY to Icons.Rounded.History)
internal val tabs = listOf("首页" to Icons.Rounded.Home, "音乐库" to Icons.Rounded.LibraryMusic, "搜索" to Icons.Rounded.Search)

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
    val stack = remember { mutableStateListOf<Pair<Query, Entry?>>() }
    val top = stack.lastOrNull()
    val query = top?.first ?: when (tab) {
        0 -> Query(Kind.RECENT)
        2 -> Query(Kind.SEARCH, search.trim())
        else -> null
    }
    val back = { if (stack.isNotEmpty()) stack.removeAt(stack.lastIndex) else tab = 0; Unit }
    BackHandler((stack.isNotEmpty() || tab != 0) && !model.expanded) { back() }
    Column(Modifier.fillMaxSize().background(Brush.verticalGradient(
        0f to Color(0xFF281C2F), .28f to Color(0xFF171421), .68f to CanvasColor, 1f to Color(0xFF14121E))).statusBarsPadding().navigationBarsPadding().imePadding()) {
        Row(Modifier.fillMaxWidth().padding(start = if (top == null) 20.dp else 4.dp, end = 8.dp, top = 8.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (top != null) Glyph(Icons.AutoMirrored.Rounded.ArrowBack, "返回", Pink) { back() }
            val title = top?.first?.kind?.label ?: if (tab == 0) "潮音" else tabs[tab].first
            Line(title, if (top == null) 32 else 22, bold = true, modifier = Modifier.weight(1f))
            model.api?.account?.let { account ->
                IconButton({ settings = true }) { ProviderIcon(account, "切换服务") }
            }
        }
        if (tab == 2 && top == null) {
            TextField(search, { search = it }, Modifier.fillMaxWidth().padding(horizontal = 18.dp).padding(bottom = 10.dp),
                singleLine = true, shape = Round, placeholder = { Text("搜索歌曲") },
                leadingIcon = { Icon(Icons.Rounded.Search, null) },
                trailingIcon = { if (search.isNotEmpty()) Glyph(Icons.Rounded.Cancel, "清除", Soft, 20) { search = "" } },
                colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent, unfocusedContainerColor = Panel, focusedContainerColor = Panel))
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            PreparedPage(query?.kind == Kind.RECENT) {
                Songs(model, Query(Kind.RECENT), null) { kind, entry -> stack.add(Query(kind, entry?.id.orEmpty()) to entry) }
            }
            PreparedPage(query == null) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(categories) { (kind, icon) ->
                        Row(Modifier.fillMaxWidth().glass(Round).clickable { stack.add(Query(kind) to null) }
                            .padding(17.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(icon, null, Modifier.size(27.dp), tint = Pink)
                            Line(kind.label, 17, bold = true, modifier = Modifier.weight(1f).padding(start = 18.dp))
                            Icon(Icons.Rounded.ChevronRight, null, tint = Soft)
                        }
                    }
                }
            }
            PreparedPage(query?.kind == Kind.SEARCH && query.key.isBlank()) {
                Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Rounded.Search, null, Modifier.size(52.dp), tint = Soft)
                    Text("在 Emby 音乐库中搜索", color = Soft)
                }
            }
            if (query != null && query.kind != Kind.RECENT && (query.kind != Kind.SEARCH || query.key.isNotBlank())) key(query) {
                Songs(model, query, top?.second) { kind, entry -> stack.add(Query(kind, entry?.id.orEmpty()) to entry) }
            }
        }
        model.current?.let { MiniPlayer(model, it) }
        GlassNav(tab) { stack.clear(); tab = it }
    }
    if (settings) Settings(model) { settings = false }
}

@Composable private fun Songs(model: MusicModel, query: Query, header: Entry?, open: (Kind, Entry?) -> Unit) {
    val page = remember(model.api, query) { model.page(query) }
    val scope = rememberCoroutineScope()
    val grid = query.kind in listOf(Kind.ALBUMS, Kind.ARTISTS, Kind.PLAYLISTS)
    val home = query.kind == Kind.RECENT
    var refreshing by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<Entry?>(null) }
    LaunchedEffect(model.revision) {
        if (query.kind == Kind.SEARCH) delay(300)
        model.ensurePage(page)
    }
    PullToRefreshBox(refreshing, {
        scope.launch { refreshing = true; try { page.load(model, manual = true) } finally { refreshing = false } }
    }) {
        LazyColumn(Modifier.fillMaxSize(), state = page.scroll, contentPadding = PaddingValues(bottom = 18.dp)) {
            if (home && page.items.isNotEmpty()) {
                val data = model.discovery
                item("daily") { Daily(model, data.daily.ifEmpty { page.items.take(12) }) }
                item("picks") { Picks(model, data) { selected = it } }
                if (data.daily.isNotEmpty()) item("live") {
                    MusicShelf(model, data.live, "大家都在听", data.liveLabel)
                }
                if (data.history.isNotEmpty()) item("history") { MusicShelf(model, data.history, "最近播放", "") }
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
                    if (header.artist.isNotBlank()) Line(header.artist, 16, Pink)
                }
            }
            if (page.items.isNotEmpty() && !grid) item {
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 10.dp, top = 4.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (home) Line("最近添加", 21, bold = true)
                    else TextButton({ model.play(page.items, 0) }) {
                        Icon(Icons.Rounded.PlayArrow, null)
                        Text("从头播放")
                    }
                    Spacer(Modifier.weight(1f))
                    TextButton({ model.play(page.items, page.items.indices.random(), true) }) {
                        Icon(Icons.Rounded.Shuffle, null, Modifier.size(19.dp))
                        Text("  随机播放")
                    }
                }
            }
            if (grid) {
                items((page.items.size + 1) / 2) { row ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        repeat(2) { col ->
                            val item = page.items.getOrNull(row * 2 + col)
                            if (item == null) Spacer(Modifier.weight(1f))
                            else Tile(item, Modifier.weight(1f), query.kind == Kind.ARTISTS) {
                                open(when (query.kind) {
                                    Kind.ARTISTS -> Kind.ARTIST
                                    Kind.PLAYLISTS -> Kind.PLAYLIST
                                    else -> Kind.ALBUM
                                }, item)
                            }
                        }
                    }
                }
            } else itemsIndexed(page.items) { index, song ->
                SongRow(song, model.current?.id == song.id, { model.play(page.items, index); model.expanded = true }) {
                    Glyph(Icons.Rounded.MoreHoriz, "歌曲菜单", Soft) { selected = song }
                }
            }
            item {
                Column(Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    if (page.more && page.error == null) {
                        LaunchedEffect(page.items.size) { page.load(model, append = true) }
                        if (!page.busy) TextButton({ scope.launch { page.load(model, true) } }) { Text("加载更多") }
                    }
                    if (page.busy && !refreshing && page.items.isEmpty()) CircularProgressIndicator(Modifier.size(26.dp), strokeWidth = 3.dp)
                    else if (page.error != null) {
                        Text(page.error.orEmpty(), color = Soft)
                        TextButton({ scope.launch { page.load(model) } }) { Text("重试") }
                    } else if (page.items.isEmpty() && !refreshing) {
                        Spacer(Modifier.height(40.dp))
                        Icon(Icons.Rounded.LibraryMusic, null, Modifier.size(48.dp), tint = Soft)
                        Text(page.notice ?: if (query.kind == Kind.FAVORITES) "收藏的音乐会出现在这里" else "没有找到音乐",
                            Modifier.padding(12.dp), color = Soft, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        if (page.notice != null) TextButton({ scope.launch { page.load(model, manual = true) } }) {
                            Text("重新检查")
                        }
                    }
                }
            }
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
        Icon(icon, null, tint = Pink)
        Line(label, 17, modifier = Modifier.padding(start = 20.dp))
    }
}

@Composable private fun Tile(item: Entry, modifier: Modifier, circle: Boolean, action: () -> Unit) {
    Column(modifier.clickable(onClick = action)) {
        Cover(item, Modifier.fillMaxWidth().aspectRatio(1f), 14, circle)
        Spacer(Modifier.height(8.dp))
        Line(item.title, 15, bold = true)
        if (item.artist.isNotEmpty()) Line(item.artist, 13, Soft)
    }
}

@Composable fun SongRow(song: Entry, active: Boolean, play: () -> Unit, trailing: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = play).padding(start = 20.dp, end = 6.dp, top = 7.dp, bottom = 7.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Cover(song, Modifier.size(52.dp), 9)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Line(song.title, 16, if (active) Pink else White, true)
            Spacer(Modifier.height(3.dp))
            Line(song.artist.ifBlank { song.album.ifBlank { "未知艺人" } }, 13, Soft)
        }
        if (active) Icon(Icons.Rounded.GraphicEq, null, Modifier.size(20.dp), tint = Pink)
        else if (song.duration > 0) Line(durationString(song.duration), 12, Soft)
        trailing()
    }
}

val qualities = listOf(0 to "原音优先", 320000 to "高音质 · 320 kbps", 128000 to "省流量 · 128 kbps")

@Composable fun QualityOptions(model: MusicModel, close: () -> Unit) {
    qualities.forEach { (rate, label) ->
        SheetAction(label, if (model.quality == rate) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked) {
            model.changeQuality(rate); close()
        }
    }
    Text("切换音质会重新载入当前队列。转码需服务商支持。", Modifier.padding(horizontal = 24.dp), color = Soft, fontSize = 12.sp)
}

@Composable fun Settings(model: MusicModel, close: () -> Unit) {
    ModalBottomSheet(close, containerColor = Panel, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Services(model, close)
            HorizontalDivider(Modifier.padding(18.dp), color = White.copy(.1f))
            Row(Modifier.padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 14.dp)) {
                    Line("在线歌词", 18, bold = true)
                    Text("播放歌曲缺少同步歌词时允许向 LRCLIB 查询歌名、艺人、专辑和时长。", color = Soft, fontSize = 12.sp)
                }
                Switch(model.onlineLyrics, model::allowOnline)
            }
            HorizontalDivider(Modifier.padding(18.dp), color = White.copy(.1f))
            Line("播放音质", 18, bold = true, modifier = Modifier.padding(horizontal = 24.dp))
            QualityOptions(model, close)
            Spacer(Modifier.height(20.dp))

        }
    }
}
