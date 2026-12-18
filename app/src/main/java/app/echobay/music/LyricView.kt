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

@Stable
class LyricState(model: MusicModel) {
    val position = mutableLongStateOf(model.player?.currentPosition ?: 0)
    var shift by mutableLongStateOf(0L)
    val clock = derivedStateOf { position.longValue + shift }
}

@Composable fun LyricPreview(lyrics: Lyrics?, state: LyricState, duration: Long, height: Dp, loading: Boolean, open: () -> Unit) {
    val active by remember(lyrics, state) { derivedStateOf { lyrics?.active(state.clock.value) ?: -1 } }
    val start = when {
        lyrics?.timed != true -> 0
        else -> active - 1
    }
    val rowHeight = height / 5
    val move = remember(lyrics) { Animatable(0f) }
    LaunchedEffect(start) {
        if (active >= 0) {
            move.snapTo(1f)
            move.animateTo(0f, tween(290, easing = FastOutSlowInEasing))
        }
    }
    Box(Modifier.fillMaxWidth().height(height).clipToBounds().clickable(onClickLabel = "展开完整歌词", onClick = open),
        contentAlignment = Alignment.CenterStart) {
        if (lyrics == null || lyrics.instrumental || lyrics.rows.isEmpty()) {
            if (!loading) Line(if (lyrics?.instrumental == true) "纯音乐" else "暂未找到歌词", 15, White.copy(.62f))
        } else Column(Modifier.graphicsLayer { translationY = move.value * rowHeight.toPx() }) {
            repeat(5) { slot ->
                val index = start + slot
                val line = lyrics.rows.getOrNull(index)
                val current = index == active && lyrics.timed
                Box(Modifier.height(rowHeight).fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                    if (line != null) {
                        val opacity = when {
                            !lyrics.timed -> .74f
                            current -> .72f
                            slot == 0 -> .42f
                            else -> .81f - .10f * slot
                        }
                        val font = if (current) 19.sp else 16.sp
                        val text = line.text.replace('\n',' ')
                        Text(text, color = White.copy(opacity), fontSize = font, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                        if (current) {
                            val end = lyrics.rows.getOrNull(index+1)?.start ?: max(duration, line.start+3500)
                            Highlight(line, state.clock, end, font, true)
                        }
                    }
                }
            }
        }
    }
}

@Composable fun LyricPanel(model: MusicModel, song: Entry, state: LyricState, modifier: Modifier) {
    val online = model.onlineLyrics
    var permission by remember { mutableStateOf(false) }
    var adjust by remember { mutableStateOf(false) }
    var shift by state::shift
    val position = state.position
    Column(modifier) {
        val lyrics = model.lyricsFor(song)
        if (lyrics != null && !lyrics.instrumental && lyrics.rows.isNotEmpty()) {
            val clock = state.clock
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
                Spacer(Modifier.weight(1f))
                if (lyrics.timed) Glyph(Icons.Rounded.Tune, "歌词同步调整", White.copy(.76f), 18) { adjust = !adjust }
                else if (!online) TextButton({ permission = true }) { Line("在线匹配", 12) }
            }
        } else {
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally) {
                if (model.fetchingLyrics) CircularProgressIndicator(color = White, modifier = Modifier.size(28.dp))
                else {
                    Icon(Icons.Rounded.Lyrics, null, Modifier.size(42.dp), tint = White.copy(.64f))
                    Spacer(Modifier.height(14.dp))
                    Line(if (lyrics?.instrumental == true) "纯音乐" else "暂未找到歌词", 17, bold = true)
                    if (!online) TextButton({ permission = true }) { Line("开启在线歌词",15) }
                    else TextButton({ model.prepareSong(song, true) }) { Line("重新匹配", 14) }
                }
            }
        }
    }
    if (permission) AlertDialog({ permission = false }, title = { Text("开启在线歌词？") },
        text = { Text("播放歌曲时，如果本地和音乐服没有同步歌词，将向 LRCLIB 发送歌名、艺人、专辑和时长。可随时在设置关闭。") },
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
        if (!manual && lyrics.timed) state.animateScrollToItem(active.coerceAtLeast(0))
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
                    if (selected) Highlight(line, clock, end, size)
                }
            }
        }
        if (manual && lyrics.timed) {
            IconButton({ manual = false }, Modifier.align(Alignment.BottomEnd)) {
                Icon(Icons.Rounded.MyLocation, "定位当前歌词",
                    Modifier.size(36.dp).glass(CircleShape).padding(8.dp), tint = White)
            }
        }
    }
}


@Composable private fun Highlight(line: LyricLine, clock: State<Long>, end: Long, size: TextUnit, single: Boolean = false) {
    var layout by remember(line) { mutableStateOf<TextLayoutResult?>(null) }
    Text(if (single) line.text.replace('\n',' ') else line.text, color = White, fontSize = size, fontWeight = FontWeight.Bold,
        maxLines = if (single) 1 else Int.MAX_VALUE,
        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        lineHeight = if (single) TextUnit.Unspecified else size * 1.35f, onTextLayout = { layout = it },
        modifier = Modifier.clearAndSetSemantics {}.drawWithContent {
            val result = layout ?: return@drawWithContent
            val fill = line.fill(clock.value, end)
            if (fill >= line.text.length) drawContent()
            else if (fill > 0) {
                val idx = floor(fill).toInt()
                if (single && idx >= result.getLineEnd(0, visibleEnd = true)) {
                    drawContent()
                    return@drawWithContent
                }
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
