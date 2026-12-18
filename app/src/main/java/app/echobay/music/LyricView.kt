package app.echobay.music

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import kotlin.math.*

@Composable fun LyricPanel(model: MusicModel, song: Entry, modifier: Modifier) {
    val api = model.api
    val embedded by model.embedded.collectAsState()
    val online = model.onlineLyrics
    val key = "${api?.account?.keyId}|${song.id}"
    var data by remember(key) { mutableStateOf(model.lyricsCache.get(key)) }
    var loading by remember(key) { mutableStateOf(true) }
    var retry by remember(key) { mutableIntStateOf(0) }
    var permission by remember { mutableStateOf(false) }
    val repo = remember { LyricLibrary() }
    LaunchedEffect(key, online, embedded, retry) {
        val server = api ?: return@LaunchedEffect
        val tags = embedded?.takeIf { it.owner == server.account.keyId && it.song == song.id }
        val cache = model.lyricsCache.get(key)
        if (cache != null && retry == 0 && (cache.timed || tags == null)) {
            data = cache
            loading = false
            return@LaunchedEffect
        }
        loading = true
        val result = withContext(Dispatchers.IO) {
            val local = tags?.let { LyricParser.text(it.raw, "音频内嵌") }
            if (local?.timed == true) return@withContext local
            val remote = repo.server(server, song.id)
            if (remote?.timed == true || remote?.instrumental == true) return@withContext remote
            ensureActive()
            val match = if (online) repo.online(song) else null
            match?.takeIf { it.timed } ?: remote ?: local ?: match
        }
        ensureActive()
        if (server === model.api) {
            result?.let { model.lyricsCache.put(key, it) }
            data = result
            loading = false
        }
    }
    val position = remember(key) { mutableLongStateOf(0L) }
    var shift by remember(key) { mutableLongStateOf(0L) }
    var adjust by remember { mutableStateOf(false) }
    LaunchedEffect(key) {
        while (isActive) {
            position.longValue = model.player?.currentPosition ?: 0L
            delay(if (model.player?.isPlaying == true) 32L else 180L)
        }
    }
    Column(modifier) {
        val lyrics = data
        if (lyrics != null && !lyrics.instrumental) {
            val clock = remember(position, shift) { derivedStateOf { position.longValue + shift } }
            LyricLines(lyrics, clock, song.duration, Modifier.fillMaxWidth().weight(1f)) { ms ->
                val target = (ms - shift).coerceAtLeast(0)
                model.player?.seekTo(target)
                position.longValue = target
            }
            if (adjust) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ shift = (shift - 500).coerceAtLeast(-15000) }) { Line("慢 0.5 秒",13) }
                    TextButton({ shift = 0 }) { Line("%+.1f 秒".format(shift/1000f),13) }
                    TextButton({ shift = (shift + 500).coerceAtMost(15000) }) { Line("快 0.5 秒",13) }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Line("${lyrics.source}  ·  ${lyrics.mode}", 11, White.copy(.72f), modifier = Modifier.weight(1f))
                if (lyrics.timed) Glyph(Icons.Rounded.Tune, "歌词同步调整", White.copy(.76f), 18) { adjust = !adjust }
                else if (!online) TextButton({ permission = true }) { Line("在线匹配", 12) }
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (loading) CircularProgressIndicator(color = White, modifier = Modifier.size(28.dp))
                else {
                    Icon(Icons.Rounded.Lyrics, null, Modifier.size(42.dp), tint = White.copy(.64f))
                    Spacer(Modifier.height(14.dp))
                    Line(if (lyrics?.instrumental == true) "纯音乐" else "暂未找到歌词", 17, bold = true)
                    if (!online) TextButton({ permission = true }) { Line("开启在线歌词",15) }
                    else TextButton({ retry++ }) { Line("重新匹配", 14) }
                }
            }
        }
    }
    if (permission) AlertDialog({ permission = false }, title = { Text("开启在线歌词？") },
        text = { Text("打开歌词页时，如果本地和音乐服没有同步歌词，将向 LRCLIB 发送歌名、艺人、专辑和时长。可随时在设置关闭。") },
        confirmButton = { TextButton({ permission = false; model.allowOnline(true) }) { Text("开启") } },
        dismissButton = { TextButton({ permission = false }) { Text("取消") } })
}

@Composable fun LyricLines(lyrics: Lyrics, clock: State<Long>, duration: Long, modifier: Modifier, seek: (Long) -> Unit) {
    val state = rememberLazyListState()
    val active by remember(lyrics, clock) { derivedStateOf { lyrics.active(clock.value) } }
    val dragged by state.interactionSource.collectIsDraggedAsState()
    var manual by remember { mutableStateOf(false) }
    LaunchedEffect(dragged) {
        if (dragged) manual = true else if (manual) { delay(3800); manual = false }
    }
    LaunchedEffect(active, manual, lyrics) {
        if (!manual && active >= 0) state.animateScrollToItem(active)
    }
    BoxWithConstraints(modifier) {
        val top = if (lyrics.timed) maxHeight*.26f else 0.dp
        LazyColumn(state = state, modifier = Modifier.fillMaxSize()
            .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
            .drawWithContent {
                drawContent()
                drawRect(Brush.verticalGradient(0f to Color.Transparent, .12f to White, .85f to White, 1f to Color.Transparent),
                    blendMode = BlendMode.DstIn)
            }, contentPadding = PaddingValues(top = top.coerceAtLeast(24.dp), bottom = maxHeight*.58f)) {
            itemsIndexed(lyrics.rows) { index, line ->
                val selected = index == active
                val scale by animateFloatAsState(if (selected) 1f else .94f, spring(.8f, 280f), label = "歌词缩放")
                val opacity by animateFloatAsState(when {
                    !lyrics.timed -> .84f
                    selected -> .55f
                    manual -> .72f
                    else -> .34f
                }, tween(350), label = "歌词渐变")
                val canSeek = lyrics.timed
                val end = lyrics.rows.getOrNull(index + 1)?.start ?: max(duration, line.start + 3500)
                Box(Modifier.fillMaxWidth().graphicsLayer {
                    transformOrigin = TransformOrigin(0f,.5f)
                    scaleX = scale; scaleY = scale
                }.clickable(enabled = canSeek) { manual = false; seek(line.start) }.padding(vertical = 12.dp)) {
                    val size = if (lyrics.timed) 27.sp else 22.sp
                    Text(line.text, color = White.copy(opacity), fontSize = size, fontWeight = FontWeight.Bold, lineHeight = size * 1.35f)
                    if (selected) {
                        var layout by remember(line) { mutableStateOf<TextLayoutResult?>(null) }
                        Text(line.text, color = White, fontSize = size, fontWeight = FontWeight.Bold,
                            lineHeight = size * 1.35f, onTextLayout = { layout = it },
                            modifier = Modifier.clearAndSetSemantics {}.drawWithContent {
                                val result = layout ?: return@drawWithContent
                                val fill = line.fill(clock.value, end)
                                if (fill >= line.text.length) drawContent()
                                else if (fill > 0) {
                                    val idx = floor(fill).toInt()
                                    val row = result.getLineForOffset(idx)
                                    val bounds = result.getBoundingBox(idx)
                                    val edge = bounds.left + bounds.width * (fill - idx)
                                    val rowTop = result.getLineTop(row)
                                    if (rowTop > 0f) clipRect(bottom = rowTop) { this@drawWithContent.drawContent() }
                                    clipRect(top = rowTop, right = edge.coerceAtLeast(0f), bottom = result.getLineBottom(row)) {
                                        this@drawWithContent.drawContent()
                                    }
                                }
                            })
                    }
                }
            }
        }
        if (manual && lyrics.timed) {
            Box(Modifier.align(Alignment.BottomEnd).glass(CircleShape).clickable { manual = false }.padding(12.dp)) {
                Line("回到当前歌词",12)
            }
        }
    }
}
