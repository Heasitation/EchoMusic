package app.echobay.music

import androidx.compose.foundation.*
import androidx.compose.animation.core.spring
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.pager.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import coil.compose.AsyncImage
import java.time.LocalDate
import kotlin.math.abs

@Composable private fun ShelfPlay(title: String, play: () -> Unit) {
    PulseIconButton(play) {
        Icon(Icons.Rounded.PlayArrow,"播放$title",tint = Accent,
            modifier = Modifier.size(36.dp).glass(base = Accent.copy(.12f)).padding(6.dp))
    }
}

@Composable fun Daily(model: MusicModel, songs: List<Entry>) {
    if (songs.isEmpty()) return
    val date = LocalDate.now()
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 14.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Line("今日推荐", 21, bold = true)
        Spacer(Modifier.width(10.dp))
        Line("${date.monthValue} 月 ${date.dayOfMonth} 日", 12, Soft, modifier = Modifier.weight(1f))
        ShelfPlay("今日推荐") { model.play(songs,0) }
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp),
        contentPadding = PaddingValues(horizontal = 20.dp)) {
        itemsIndexed(songs) { index, song ->
            Column(Modifier.width(152.dp).clickable { model.play(songs,index); model.expanded = true }) {
                Box(Modifier.size(152.dp).clip(RoundedCornerShape(16.dp)).background(Panel)) {
                    Sunrise(Modifier.fillMaxSize())
                    AlbumImage(song.artwork)
                    Box(Modifier.fillMaxSize().border(.8.dp,White.copy(.12f),RoundedCornerShape(16.dp)))
                    Box(Modifier.align(Alignment.BottomEnd).padding(9.dp).size(32.dp)
                        .glass(base = Color.Black.copy(.29f), light = .3f), contentAlignment = Alignment.Center) {
                        if (model.browsingCurrentId == song.id) PlayingBars(model.audible && !model.expanded,Modifier.size(15.dp),White)
                        else Icon(Icons.Rounded.PlayArrow, null, tint = White, modifier = Modifier.size(21.dp))
                    }
                }
                Spacer(Modifier.height(7.dp))
                Line(song.title, 15, bold = true)
                Line(song.artist.ifBlank { "未知艺人" }, 13, Soft)
            }
        }
    }
}

@Composable fun ShelfTitle(title: String, note: String, play: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 14.dp, top = 20.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Line(title, 21, bold = true)
            if (note.isNotEmpty()) Line(note, 12, Soft, modifier = Modifier.padding(top = 2.dp))
        }
        if (play != null) ShelfPlay(title,play)
    }
}

@Composable fun Picks(model: MusicModel, data: Discovery, menu: (Entry) -> Unit) {
    val songs = data.picks
    if (songs.isEmpty()) return
    ShelfTitle("猜你喜欢", "") { model.play(songs, 0) }
    val pages = rememberPagerState { (songs.size + 2) / 3 }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        HorizontalPager(state = pages, contentPadding = PaddingValues(end = maxWidth * .145f),
            pageSpacing = 3.dp, verticalAlignment = Alignment.Top,
            flingBehavior = PagerDefaults.flingBehavior(state = pages,
                pagerSnapDistance = PagerSnapDistance.atMost(1), snapPositionalThreshold = .30f,
                snapAnimationSpec = spring(dampingRatio = .84f, stiffness = 325f))) { col ->
            Column(Modifier.fillMaxWidth().graphicsLayer {
                val distance = abs(pages.currentPage - col + pages.currentPageOffsetFraction).coerceAtMost(1f)
                alpha = 1f - .36f * distance
                scaleY = 1f - .035f * distance
            }) {
                repeat(3) { row ->
                    val index = col*3 + row
                    val song = songs.getOrNull(index)
                    if (song != null) {
                        SongRow(song, model.browsingCurrentId == song.id,
                            { model.play(songs,index); model.expanded = true }, moving = model.audible && !model.expanded) {
                            Glyph(Icons.Rounded.MoreHoriz, "歌曲菜单", Soft) { menu(song) }
                        }
                    }
                }
            }
        }
    }
}

@Composable fun MusicShelf(model: MusicModel, songs: List<Entry>, title: String, caption: String) {
    ShelfTitle(title, caption, if (songs.isEmpty()) null else { { model.play(songs, 0) } })
    if (songs.isEmpty()) return
    LazyRow(horizontalArrangement = Arrangement.spacedBy(13.dp), contentPadding = PaddingValues(horizontal = 20.dp)) {
        itemsIndexed(songs) { index, song ->
            Column(Modifier.width(135.dp).clickable { model.play(songs, index); model.expanded = true }) {
                Box {
                    Cover(song, Modifier.size(135.dp), 18)
                    if (model.browsingCurrentId == song.id) Box(Modifier.align(Alignment.BottomEnd).padding(8.dp)
                        .size(28.dp).glass(base = Color.Black.copy(.48f)),contentAlignment = Alignment.Center) {
                        PlayingBars(model.audible && !model.expanded,Modifier.size(15.dp),White)
                    }
                }
                Spacer(Modifier.height(7.dp))
                Line(song.title, 15, bold = true)
                Line(song.artist, 13, Soft)
            }
        }
    }
}

private data class ServicePage(val id: String, val alias: Boolean, val line: ServerLine? = null)

@Composable fun Services(model: MusicModel, close: () -> Unit, scroll: ScrollState = rememberScrollState(),
                         preferences: () -> Unit = {}) {
    var page by remember { mutableStateOf<ServicePage?>(null) }
    LaunchedEffect(model.profiles.saved) { model.refreshCounts() }
    LayerBack(page != null) { page = null }
    PageTurn(page,if (page == null) 0 else 1,resize = true) { target ->
        val account = model.profiles.saved.firstOrNull { it.keyId == target?.id }
        if (target != null && account != null) {
            if (target.alias) Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                Row(Modifier.padding(start = 6.dp),verticalAlignment = Alignment.CenterVertically) {
                    Glyph(Icons.Rounded.ChevronLeft,"返回我的唱片",Accent) { page = null }
                    Line("编辑服务备注",20,bold = true)
                }
                ServiceAliasEditor(account,model.profiles.alias(account),{ page = null }) { text ->
                    if (model.renameService(account,text)) page = null
                }
            } else LineSettings(model,account,target.line) { page = null }
        } else Column(Modifier.verticalScroll(scroll).padding(bottom = 24.dp)) {
            ServiceRows(model,close,preferences) { page = it }
        }
    }
}

@Composable private fun ServiceRows(model: MusicModel, close: () -> Unit, preferences: () -> Unit,
                                    open: (ServicePage) -> Unit) {
    var removing by remember { mutableStateOf<Account?>(null) }
    Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Line("我的唱片", 22, bold = true, modifier = Modifier.weight(1f))
        Glyph(Icons.Rounded.Settings,"设置",White,23) { preferences() }
        if (model.counting.isNotEmpty()) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Soft, strokeWidth = 2.dp)
            }
        } else Glyph(Icons.Rounded.Refresh, "刷新资源数量", Soft, 22) { model.refreshCounts(true) }
    }
    SourcePicker(model, close)
    model.profiles.saved.forEach { account ->
        val active = account.keyId == model.api?.account?.keyId
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp)
            .glass(Round, if (active) Accent.copy(.11f) else White.copy(.015f), .065f)
            .clickable { close(); model.select(account) }.padding(start = 14.dp, end = 4.dp, top = 9.dp, bottom = 14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ProviderIcon(account)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (active) Icon(Icons.Rounded.CheckCircle, "当前服务",
                            Modifier.padding(end = 5.dp).size(16.dp), tint = Accent)
                        Line(model.profiles.title(account), 16, bold = true)
                    }
                    Text("${account.name} · ${account.base}", color = Soft, fontSize = 12.sp, maxLines = 2,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                Glyph(Icons.Rounded.Edit, "编辑服务备注", Soft, 19) { open(ServicePage(account.keyId,true)) }
                Glyph(Icons.Rounded.RemoveCircleOutline, "移除服务", Soft, 20) { removing = account }
            }
            val stats = model.resources[account.keyId]
            val error = model.countErrors[account.keyId]
            Row(Modifier.fillMaxWidth().padding(end = 10.dp,top = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1.4f)) {
                    LineMenu(model,account) { line -> open(ServicePage(account.keyId,false,line)) }
                }
                if (stats != null) {
                    stats.musicTotals().forEach { (label, number) ->
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Line(number, 16, if (active) Accent else White, true)
                            Line(label, 12, Soft)
                        }
                    }
                } else if (error == null) Text("正在统计…", color = Soft, fontSize = 12.sp)
            }
            val key = account.keyId
            val phase = model.resourceScans.status[key]
            val stopped = model.resourceScans.stopped[key] == true
            if (error != null) Text(error, color = Accent, fontSize = 12.sp)
            if (phase != null || stopped || error != null || stats?.songs == null && stats?.scannedSongs == null ||
                stats != null && !stats.portal && stats.albums == null) {
                Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                    val hint = phase ?: when {
                        stopped -> "统计已停止"
                        model.counting[key] == true -> "正在查询数量"
                        error != null -> "可切换线路后重试"
                        else -> "服务未返回精确数量"
                    }
                    Text(hint,Modifier.weight(1f),color = Soft,fontSize = 12.sp)
                    if (phase != null) PulseTextButton({ model.resourceScans.stop(key) }) { Text("停止统计") }
                    else if (model.counting[key] != true) PulseTextButton({ model.refreshCounts(true,key) }) {
                        Text(if (stopped) "继续统计" else "重试统计")
                    }
                }
            }
        }
    }
    SheetAction("添加服务", Icons.Rounded.AddCircleOutline) {
        close(); model.loginError = null; model.adding = true
    }
    removing?.let { account ->
        AlertDialog({ removing = null }, title = { Text("移除服务？") },
            text = { Text("退出「${model.profiles.title(account)}」的 ${account.name} 账号，并移除本机保存的登录会话。\n${account.base}") },
            confirmButton = { PulseTextButton({ removing = null; close(); model.remove(account) }) { Text("移除") } },
            dismissButton = { PulseTextButton({ removing = null }) { Text("取消") } })
    }
}

@Composable private fun ServiceAliasEditor(account: Account, initial: String, close: () -> Unit, save: (String) -> Unit) {
    var text by remember(account.keyId) { mutableStateOf(initial) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 22.dp,vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text("${account.name} · ${account.base}", color = Soft, fontSize = 13.sp)
        TextField(text, { text = it }, Modifier.fillMaxWidth(), singleLine = true,shape = Round,
            label = { Text("服务备注") }, placeholder = { Text(account.shortName) },
            trailingIcon = { if (text.isNotEmpty()) Glyph(Icons.Rounded.Cancel, "清空备注", Soft, 19) { text = "" } })
        Text("仅保存在本机，留空显示域名",fontSize = 12.sp,color = Soft)
        Row(Modifier.fillMaxWidth(),horizontalArrangement = Arrangement.End) {
            PulseTextButton(close) { Text("取消") }
            Button({ save(text) }) { Text("保存") }
        }
    }
}
