package app.echobay.music

import androidx.compose.foundation.*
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

@Composable fun Daily(model: MusicModel, songs: List<Entry>) {
    if (songs.isEmpty()) return
    val pager = rememberPagerState { songs.size.coerceAtMost(6) }
    val date = LocalDate.now()
    HorizontalPager(state = pager, pageSpacing = 10.dp, contentPadding = PaddingValues(horizontal = 18.dp),
        modifier = Modifier.fillMaxWidth()) { i ->
        val song = songs[i]
        val shape = RoundedCornerShape(29.dp)
        Box(Modifier.fillMaxWidth().height(218.dp)
            .graphicsLayer {
                val distance = abs(pager.currentPage - i + pager.currentPageOffsetFraction).coerceAtMost(1f)
                scaleY = 1 - .08f*distance
            }
            .clip(shape).background(Panel)
            .border(.85.dp, Brush.linearGradient(listOf(White.copy(.34f), White.copy(.06f), White.copy(.2f))), shape)
            .clickable { model.play(songs, i); model.expanded = true }) {
            Sunrise(Modifier.fillMaxSize())
            AlbumImage(song.artwork)
            Box(Modifier.fillMaxSize().background(Brush.verticalGradient(0f to Color.Black.copy(.28f),
                .37f to Color.Transparent, 1f to Color(0xEB100E1E))))
            Row(Modifier.align(Alignment.TopStart).padding(16.dp).glass(base = Color.Black.copy(.27f))
                .padding(horizontal = 12.dp, vertical = 7.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.AutoAwesome, null, Modifier.size(16.dp), tint = White)
                Line("今日推荐", 13, bold = true, modifier = Modifier.padding(start = 6.dp))
            }
            val day = "%02d / %02d".format(date.monthValue, date.dayOfMonth)
            Line(day, 13, White.copy(.94f), true, Modifier.align(Alignment.TopEnd).padding(end = 22.dp, top = 23.dp))
            Row(Modifier.align(Alignment.BottomStart).padding(start = 20.dp, end = 16.dp, bottom = 17.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = 10.dp)) {
                    Line(song.title, 24, bold = true)
                    Line(song.artist.ifBlank { "未知艺人" }, 14, White.copy(.8f))
                    Spacer(Modifier.height(13.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        repeat(pager.pageCount) { dot ->
                            Box(Modifier.height(4.dp).width(if (dot == i) 16.dp else 4.dp)
                                .background(White.copy(if (dot == i) .96f else .35f), CircleShape))
                        }
                    }
                }
                Box(Modifier.size(54.dp).glass(base = White.copy(.26f), light = .35f),
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.PlayArrow, "播放今日推荐", tint = White, modifier = Modifier.size(36.dp))
                }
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
        if (play != null) IconButton(play) {
            Icon(Icons.Rounded.PlayArrow, "播放$title", tint = Pink,
                modifier = Modifier.size(35.dp).glass(base = Pink.copy(.12f)).padding(6.dp))
        }
    }
}

@Composable fun Picks(model: MusicModel, data: Discovery, menu: (Entry) -> Unit) {
    val songs = data.picks
    if (songs.isEmpty()) return
    ShelfTitle("猜你喜欢", data.reason) { model.play(songs, 0) }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items((songs.size + 2) / 3) { col ->
            Column(Modifier.fillParentMaxWidth(if (songs.size > 3) .92f else 1f)) {
                repeat(3) { row ->
                    val index = col*3 + row
                    val song = songs.getOrNull(index)
                    if (song != null) {
                        SongRow(song, model.current?.id == song.id,
                            { model.play(songs,index); model.expanded = true }) {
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
                    if (title == "大家都在听") {
                        Box(Modifier.padding(9.dp).size(28.dp).glass(base = Color.Black.copy(.4f)),
                            contentAlignment = Alignment.Center) { Line("${index+1}", 13, bold = true) }
                    }
                }
                Spacer(Modifier.height(7.dp))
                Line(song.title, 15, bold = true)
                Line(song.artist, 13, Soft)
            }
        }
    }
}

@Composable fun Services(model: MusicModel, close: () -> Unit) {
    var removing by remember { mutableStateOf<Account?>(null) }
    LaunchedEffect(model.profiles) { model.refreshCounts() }
    Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Line("我的服务", 22, bold = true, modifier = Modifier.weight(1f))
        if (model.counting.isNotEmpty()) {
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(18.dp), color = Soft, strokeWidth = 2.dp)
            }
        } else Glyph(Icons.Rounded.Refresh, "刷新资源数量", Soft, 22) { model.refreshCounts(true) }
    }
    model.profiles.saved.forEach { account ->
        val active = account.keyId == model.api?.account?.keyId
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp)
            .glass(Round, if (active) Pink.copy(.11f) else White.copy(.015f), .065f)
            .clickable { close(); model.select(account) }.padding(start = 14.dp, end = 4.dp, top = 9.dp, bottom = 14.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                ProviderIcon(account)
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (active) Icon(Icons.Rounded.CheckCircle, "当前服务",
                            Modifier.padding(end = 5.dp).size(16.dp), tint = Pink)
                        Line(account.name, 16, bold = true)
                    }
                    Text(account.base, color = Soft, fontSize = 12.sp, maxLines = 2)
                }
                Glyph(Icons.Rounded.RemoveCircleOutline, "移除服务", Soft, 20) { removing = account }
            }
            val stats = model.resources[account.keyId]
            val error = model.countErrors[account.keyId]
            Spacer(Modifier.height(8.dp))
            if (stats != null) {
                Row(Modifier.fillMaxWidth().padding(end = 10.dp)) {
                    stats.musicTotals().forEach { (label, number) ->
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Line(number, 16, if (active) Pink else White, true)
                            Line(label, 12, Soft)
                        }
                    }
                }
            } else if (error == null) Text("正在统计…", color = Soft, fontSize = 12.sp)
            if (error != null) Text(error, color = Pink, fontSize = 12.sp)
        }
    }
    if (model.resources.values.any { it.songs == null || it.albums == null || it.artists == null })
        Text("— 表示服务商未返回该项统计", color = Soft, fontSize = 12.sp, modifier = Modifier.padding(start = 24.dp, top = 4.dp))
    SheetAction("添加服务", Icons.Rounded.AddCircleOutline) {
        close(); model.loginError = null; model.adding = true
    }
    removing?.let { account ->
        AlertDialog({ removing = null }, title = { Text("移除服务？") },
            text = { Text("退出 ${account.shortName} 的 ${account.name} 账号，并移除本机保存的登录会话。") },
            confirmButton = { TextButton({ removing = null; close(); model.remove(account) }) { Text("移除") } },
            dismissButton = { TextButton({ removing = null }) { Text("取消") } })
    }
}
