package app.echobay.music

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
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
import androidx.compose.ui.layout.layout
import kotlinx.coroutines.flow.collectLatest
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
    var shift by model.getApplication<TideApp>().songLyrics::offset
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
    Box(Modifier.fillMaxWidth().height(height).clipToBounds()
        .graphicsLayer { compositingStrategy = CompositingStrategy.Offscreen }
        .drawWithCache {
            val fade = Brush.verticalGradient(0f to Color.Transparent,.15f to White,.74f to White,1f to Color.Transparent)
            onDrawWithContent {
                drawContent()
                drawRect(fade,blendMode = BlendMode.DstIn)
            }
        }.clickable(onClickLabel = "展开完整歌词", onClick = open),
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
                            !lyrics.timed -> .57f
                            current -> .90f
                            slot <= 0 -> .29f
                            else -> .64f - .085f * slot
                        }
                        SungLine(line,state.clock,end,17.sp,current,opacity,TextAlign.Center,single = true, past = lyrics.timed && index < active)
                    }
                }
            }
        }
    }
}

@Composable fun LyricPanel(model: MusicModel, song: Entry, state: LyricState, modifier: Modifier, back: () -> Unit) {
    var adjust by remember { mutableStateOf(false) }
    var locate by remember { mutableIntStateOf(0) }
    var shift by state::shift
    val lyrics = model.lyricsFor(song)
    Column(modifier) {
        PulseIconButton(back,Modifier.padding(start = 12.dp,top = 5.dp)) {
            Icon(Icons.AutoMirrored.Rounded.ArrowBack,"返回播放界面",tint = White)
        }
        if (lyrics != null && !lyrics.instrumental && lyrics.rows.isNotEmpty()) {
            LyricLines(lyrics, state.clock, song.duration, Modifier.fillMaxWidth().weight(1f).padding(horizontal = 27.dp),
                model.lyricAlign,locate) { ms ->
                val target = (ms - shift).coerceAtLeast(0)
                model.player?.seekTo(target)
                state.position.longValue = target
            }
            Column(Modifier.padding(horizontal = 22.dp)) {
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
                    PulseTextButton({ shift = (shift - 500).coerceAtLeast(-15000) }) { Line("慢 0.5 秒",13) }
                    PulseTextButton({ shift = 0 }) { Line("%+.1f 秒".format(shift/1000f),13) }
                    PulseTextButton({ shift = (shift + 500).coerceAtMost(15000) }) { Line("快 0.5 秒",13) }
                }
            }
            }
            Row(Modifier.fillMaxWidth().padding(end = 16.dp,bottom = 10.dp),
                horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                if (lyrics.timed) Glyph(Icons.Rounded.MyLocation,"定位当前歌词",White.copy(.82f),21) { locate++ }
                Glyph(Icons.Rounded.Tune,"歌词同步调整",if (adjust) Accent else White.copy(.82f),22) { adjust = !adjust }
            }
        } else Box(Modifier.fillMaxSize(),contentAlignment = Alignment.Center) {
            if (model.fetchingLyrics) CircularProgressIndicator(color = White, modifier = Modifier.size(28.dp))
            else Line(if (lyrics?.instrumental == true) "纯音乐" else "暂未找到歌词",17,White.copy(.58f))
        }
    }
}

@Composable fun LyricLines(lyrics: Lyrics, clock: State<Long>, duration: Long, modifier: Modifier, alignment: Int, locate: Int, seek: (Long) -> Unit) {
    val align = when(alignment) { 1 -> TextAlign.Center; 2 -> TextAlign.Right; else -> TextAlign.Left }
    val state = rememberLazyListState()
    val active by remember(lyrics, clock) { derivedStateOf { lyrics.active(clock.value) } }
    val dragged by state.interactionSource.collectIsDraggedAsState()
    var manual by remember { mutableStateOf(false) }
    LaunchedEffect(dragged) {
        if (dragged) manual = true else if (manual) { delay(3800); manual = false }
    }
    LaunchedEffect(locate) { if (locate > 0) manual = false }
    var measured by remember(lyrics,active) { mutableStateOf<TextLayoutResult?>(null) }
    LaunchedEffect(active, manual, lyrics, locate) {
        if (!manual && lyrics.timed) {
            state.animateScrollToItem(active.coerceAtLeast(0))
            val line = lyrics.rows.getOrNull(active) ?: return@LaunchedEffect
            val end = lyrics.rows.getOrNull(active+1)?.start ?: max(duration,line.start+3500)
            snapshotFlow {
                val result = measured ?: return@snapshotFlow 0
                val limit = state.layoutInfo.viewportSize.height * .45f
                if (result.size.height <= limit) return@snapshotFlow 0
                val index = line.fill(clock.value,end).toInt().coerceIn(0,line.text.lastIndex.coerceAtLeast(0))
                val row = result.getLineForOffset(index)
                (result.getLineBottom(row)-limit).roundToInt().coerceAtLeast(0)
            }.collectLatest { offset ->
                if (offset > 0 || state.firstVisibleItemScrollOffset > 0) state.animateScrollToItem(active,offset)
            }
        }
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
                    index < active -> .23f
                    else -> .41f
                }
                val end = lyrics.rows.getOrNull(index + 1)?.start ?: max(duration, line.start + 3500)
                Box(Modifier.fillMaxWidth().clickable(enabled = lyrics.timed) {
                    manual = false
                    seek(line.start)
                }.padding(vertical = 12.dp)) {
                    SungLine(line,clock,end,if (lyrics.timed) 27.sp else 22.sp,selected,opacity,align) { if (selected) measured = it }
                }
            }
        }

    }
}


// The layout is shared by the dim text, timed fill and the soft moving light.
// Only the active layer reads the clock. No per-frame remeasure or bitmap blur.
@Composable private fun SungLine(line: LyricLine, clock: State<Long>, end: Long, font: TextUnit,
                                 active: Boolean, opacity: Float, align: TextAlign, single: Boolean = false,
                                 past: Boolean = false, measured: (TextLayoutResult) -> Unit = {}) {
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
    LaunchedEffect(active,layout) { if (active) layout?.let(measured) }
    // Lay out the entire line once. Move the viewport with the actual glyph
    // bounds, so proportional fonts and timed syllables stay in sync.
    var previewWidth by remember { mutableIntStateOf(Int.MAX_VALUE) }
    val scroll = remember(line,active,past,clock,end) {
        derivedStateOf {
            val result = layout
            val extra = ((result?.size?.width ?: 0) - previewWidth).coerceAtLeast(0).toFloat()
            when {
                extra == 0f || result == null || text.isEmpty() -> 0f
                past -> extra
                !active -> 0f
                else -> {
                    val fill = line.fill(clock.value,end).coerceIn(0f,text.length.toFloat())
                    val index = fill.toInt().coerceAtMost(text.lastIndex)
                    val box = result.getBoundingBox(index)
                    val x = box.left + box.width * (fill - index)
                    (x - previewWidth * .5f).coerceIn(0f,extra)
                }
            }
        }
    }
    val viewport = if (!single) Modifier else Modifier.graphicsLayer {
        clip = true
        if ((layout?.size?.width ?: 0) > previewWidth) compositingStrategy = CompositingStrategy.Offscreen
    }.drawWithCache {
        val left = Brush.horizontalGradient(listOf(Color.Transparent,White),endX = 22.dp.toPx())
        val right = Brush.horizontalGradient(listOf(White,Color.Transparent),startX = size.width-22.dp.toPx())
        onDrawWithContent {
            drawContent()
            val width = layout?.size?.width ?: 0
            if (width > previewWidth) {
                val remaining = width * scale.value - size.width
                if (scroll.value > 0f && remaining > .5f) drawRect(left,blendMode = BlendMode.DstIn)
                if (!past && remaining > scroll.value+.5f) drawRect(right,blendMode = BlendMode.DstIn)
            }
        }
    }.layout { child, constraints ->
        val width = constraints.maxWidth
        previewWidth = width
        val placeable = child.measure(constraints.copy(minWidth = width,maxWidth = Constraints.Infinity))
        layout(width,placeable.height) {
            placeable.placeWithLayer(0,0) { translationX = -scroll.value }
        }
    }
    val tint = androidx.compose.ui.graphics.lerp(Accent,White,.65f)
    Text(text, color = if (active) White.copy(if (single) .71f else .58f) else White,
        fontSize = font, fontWeight = FontWeight.Bold, textAlign = align,
        lineHeight = if (single) TextUnit.Unspecified else font * 1.35f,
        maxLines = if (single) 1 else Int.MAX_VALUE, softWrap = !single,
        onTextLayout = { layout = it },
        modifier = Modifier.fillMaxWidth().then(viewport).graphicsLayer {
            transformOrigin = TransformOrigin(if (single && !active && (layout?.size?.width ?: 0) > previewWidth) { if (past) 1f else 0f } else origin,.5f)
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
                if (fill >= text.length) {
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
