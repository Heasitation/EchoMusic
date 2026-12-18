package app.echobay.music

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material.icons.automirrored.rounded.FormatAlignLeft
import androidx.compose.material.icons.automirrored.rounded.FormatAlignRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.foundation.shape.RoundedCornerShape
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
    val start = if (lyrics?.timed == true) active - 1 else 0
    val rowHeight = height / 5
    // Carry unchanged rows across a line break. Animate their layer positions,
    // including the outgoing line, without replacing the five text layouts.
    val top = remember(lyrics) { Animatable(start.toFloat()) }
    LaunchedEffect(start,lyrics) {
        if (abs(top.value-start) > 1.6f) top.snapTo(start.toFloat())
        else top.animateTo(start.toFloat(), tween(345, easing = FastOutSlowInEasing))
    }
    Box(Modifier.fillMaxWidth().height(height).clipToBounds().clickable(onClickLabel = "展开完整歌词", onClick = open),
        contentAlignment = Alignment.Center) {
        if (lyrics == null || lyrics.instrumental || lyrics.rows.isEmpty()) {
            if (!loading) Line(if (lyrics?.instrumental == true) "纯音乐" else "暂未找到歌词", 15, White.copy(.62f))
        } else {
            for (slot in -1..4) {
                val index = start + slot
                val line = lyrics.rows.getOrNull(index) ?: continue
                key(index) {
                    val current = index == active && lyrics.timed
                    val end = lyrics.rows.getOrNull(index+1)?.start ?: max(duration,line.start+3500)
                    Box(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(rowHeight)
                        .graphicsLayer { translationY = (index - top.value) * rowHeight.toPx() }
                        .then(if (slot < 0) Modifier.clearAndSetSemantics {} else Modifier),
                        contentAlignment = Alignment.Center) {
                        val opacity = when {
                            !lyrics.timed -> .75f
                            current -> 1f
                            slot <= 0 -> .43f
                            else -> .82f - .095f * slot
                        }
                        SungLine(line,state.clock,end,19.sp,current,opacity,TextAlign.Center,single = true)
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
            LyricLines(lyrics, clock, song.duration, Modifier.fillMaxWidth().weight(1f),model.lyricAlign) { ms ->
                val target = (ms - shift).coerceAtLeast(0)
                model.player?.seekTo(target)
                position.longValue = target
            }
            if (adjust) {
                Row(Modifier.fillMaxWidth().glass(RoundedCornerShape(17.dp),White.copy(.055f)).padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(3.dp),verticalAlignment = Alignment.CenterVertically) {
                    listOf("左对齐","居中","右对齐").forEachIndexed { index,label ->
                        val checked = model.lyricAlign == index
                        Row(Modifier.weight(1f).height(40.dp).clip(RoundedCornerShape(13.dp))
                            .background(if (checked) White.copy(.19f) else Color.Transparent)
                            .clickable { model.alignLyrics(index) },horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(when(index) {
                                1 -> Icons.Rounded.FormatAlignCenter
                                2 -> Icons.AutoMirrored.Rounded.FormatAlignRight
                                else -> Icons.AutoMirrored.Rounded.FormatAlignLeft
                            },null,Modifier.size(16.dp),tint = if (checked) White else Soft)
                            Spacer(Modifier.width(5.dp))
                            Line(label,13,if (checked) White else Soft,checked)
                        }
                    }
                }
                if (lyrics.timed) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                    TextButton({ shift = (shift - 500).coerceAtLeast(-15000) }) { Line("慢 0.5 秒",13) }
                    TextButton({ shift = 0 }) { Line("%+.1f 秒".format(shift/1000f),13) }
                    TextButton({ shift = (shift + 500).coerceAtMost(15000) }) { Line("快 0.5 秒",13) }
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                Glyph(Icons.Rounded.Tune, "歌词同步调整", White.copy(.76f), 18) { adjust = !adjust }
                if (!lyrics.timed && !online) TextButton({ permission = true }) { Line("在线匹配", 12) }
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

@Composable fun LyricLines(lyrics: Lyrics, clock: State<Long>, duration: Long, modifier: Modifier, alignment: Int, seek: (Long) -> Unit) {
    val align = when(alignment) { 1 -> TextAlign.Center; 2 -> TextAlign.Right; else -> TextAlign.Left }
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
                val selected = lyrics.timed && index == active
                val opacity = when {
                    !lyrics.timed -> .84f
                    selected -> 1f
                    manual -> .72f
                    else -> .39f
                }
                val end = lyrics.rows.getOrNull(index + 1)?.start ?: max(duration, line.start + 3500)
                Box(Modifier.fillMaxWidth().clickable(enabled = lyrics.timed) {
                    manual = false
                    seek(line.start)
                }.padding(vertical = 12.dp)) {
                    SungLine(line,clock,end,if (lyrics.timed) 27.sp else 22.sp,selected,opacity,align)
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


// The layout is shared by the dim text, timed fill and the soft moving light.
// Only the active layer reads the clock. No per-frame remeasure or bitmap blur.
@Composable private fun SungLine(line: LyricLine, clock: State<Long>, end: Long, font: TextUnit,
                                 active: Boolean, opacity: Float, align: TextAlign, single: Boolean = false) {
    val scale = animateFloatAsState(if (active) 1f else if (single) .845f else .94f,
        spring(.8f,340f),label = "歌词缩放")
    val alpha = animateFloatAsState(opacity,tween(255),label = "歌词渐变")
    val origin = when (align) {
        TextAlign.Center -> .5f
        TextAlign.Right -> 1f
        else -> 0f
    }
    val text = remember(line,single) { if (single) line.text.replace('\n',' ') else line.text }
    var layout by remember(line) { mutableStateOf<TextLayoutResult?>(null) }
    val tint = androidx.compose.ui.graphics.lerp(Accent,White,.65f)
    Text(text, color = if (active) White.copy(if (single) .71f else .58f) else White,
        fontSize = font, fontWeight = FontWeight.Bold, textAlign = align,
        lineHeight = if (single) TextUnit.Unspecified else font * 1.35f,
        maxLines = if (single) 1 else Int.MAX_VALUE, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
        onTextLayout = { layout = it },
        modifier = Modifier.fillMaxWidth().graphicsLayer {
            transformOrigin = TransformOrigin(origin,.5f)
            val t = if (active) ((clock.value-line.start)/480f).coerceIn(0f,1f) else 0f
            val bounce = sin(t * PI.toFloat())
            translationY = -bounce * (if (single) 1.4.dp else 2.7.dp).toPx()
            val factor = scale.value * (1f + bounce * .014f)
            scaleX = factor
            scaleY = factor
            this.alpha = alpha.value
        }.drawWithCache {
            val result = layout
            val radius = font.toPx() * (if (single) 1.1f else 1.28f)
            val glow = Brush.radialGradient(listOf(tint.copy(.40f),tint.copy(.16f),Color.Transparent),
                center = Offset.Zero,radius = radius)
            val halo = Shadow(tint.copy(.86f),Offset.Zero,font.toPx()*.32f)
            onDrawWithContent {
                if (!active || result == null || text.isEmpty()) {
                    drawContent()
                    return@onDrawWithContent
                }
                val fill = line.fill(clock.value,end).coerceIn(0f,text.length.toFloat())
                if (fill <= 0f) { drawContent(); return@onDrawWithContent }
                val visible = if (single) result.getLineEnd(0,visibleEnd = true) else text.length
                if (fill >= visible) {
                    drawText(result,color = White,shadow = halo)
                    return@onDrawWithContent
                }
                val idx = fill.toInt()
                val fraction = fill - idx
                val row = result.getLineForOffset(idx)
                val bounds = result.getBoundingBox(idx)
                val edge = (bounds.left + bounds.width * fraction).coerceIn(0f,size.width)
                val rowTop = result.getLineTop(row)
                val bottom = result.getLineBottom(row)
                val pulse = sin(PI.toFloat()*fraction)
                // Lift just the current Han glyph. Keep ligatures, surrogate pairs
                // and combining scripts together and sweep them without splitting.
                val lift = if (text[idx] in '\u4e00'..'\u9fff' && bounds.width > 0f)
                    pulse * font.toPx() * if (single) .074f else .105f else 0f
                if (lift > 0f) {
                    clipRect(bounds.left,rowTop,bounds.right,bottom,ClipOp.Difference) {
                        this@onDrawWithContent.drawContent()
                    }
                } else drawContent()
                translate(edge,bounds.center.y-lift) {
                    drawCircle(glow,radius,Offset.Zero,alpha = .63f+.37f*pulse)
                }
                if (rowTop > 0f) clipRect(bottom = rowTop) { drawText(result,color = White,shadow = halo) }
                val sung = if (lift > 0f) bounds.left else edge
                clipRect(top = rowTop,right = sung.coerceAtLeast(0f),bottom = bottom) {
                    drawText(result,color = White,shadow = halo)
                }
                if (lift > 0f) translate(top = -lift) {
                    clipRect(bounds.left,rowTop,bounds.right,bottom) {
                        drawText(result,color = White.copy(.75f+.25f*pulse),shadow = halo)
                    }
                }
            }
        })
}
