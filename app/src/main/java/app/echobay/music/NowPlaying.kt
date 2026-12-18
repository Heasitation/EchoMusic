@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package app.echobay.music

import android.content.Context
import android.graphics.drawable.BitmapDrawable
import android.media.AudioManager
import android.os.Build
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.media3.common.Player
import coil.compose.AsyncImage
import coil.request.ImageRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlin.math.*

@Composable fun MiniPlayer(model: MusicModel, song: Entry) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp).glass(RoundedCornerShape(23.dp))
        .clickable { model.expanded = true }.padding(9.dp), verticalAlignment = Alignment.CenterVertically) {
        Cover(song, Modifier.size(45.dp), 9)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Line(song.title, 15, bold = true)
            Line(if (model.loading) "缓冲中…" else song.artist, 12, Soft)
        }
        Glyph(if (model.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            if (model.playing) "暂停" else "播放", size = 30) { model.toggle() }
        Glyph(Icons.Rounded.FastForward, "下一首", size = 30) { next(model) }
    }
}

private fun next(model: MusicModel) {
    val p = model.player ?: return
    if (p.hasNextMediaItem()) p.seekToNextMediaItem() else model.toast("已经是最后一首")
}

@Composable private fun Backdrop(song: Entry) {
    val context = LocalContext.current
    var tone by remember(song.artwork) { mutableStateOf(Color(0xFF704660)) }
    val tint by animateColorAsState(tone, tween(700), label = "封面取色")
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(tint, Color(0xFF231D2A))))) {
        val request = remember(song.artwork) {
            ImageRequest.Builder(context).data(song.artwork).allowHardware(false).size(100).build()
        }
        AsyncImage(request, null, Modifier.fillMaxSize().scale(1.45f).blur(68.dp)
            .alpha(if (Build.VERSION.SDK_INT >= 31) .54f else 0f), contentScale = ContentScale.Crop,
            onSuccess = { state ->
                val bitmap = (state.result.drawable as? BitmapDrawable)?.bitmap
                if (bitmap != null) {
                    var r = 0; var g = 0; var b = 0
                    for (x in 1..7) for (y in 1..7) {
                        val pixel = bitmap.getPixel(bitmap.width * x / 8, bitmap.height * y / 8)
                        r += android.graphics.Color.red(pixel)
                        g += android.graphics.Color.green(pixel)
                        b += android.graphics.Color.blue(pixel)
                    }
                    val hsv = FloatArray(3)
                    android.graphics.Color.RGBToHSV(r/49, g/49, b/49, hsv)
                    tone = Color.hsv(hsv[0], (hsv[1] * 1.4f).coerceIn(.18f,.84f), hsv[2].coerceIn(.34f,.78f))
                }
            })
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Black.copy(.16f),
            Color.Black.copy(.32f), Color.Black.copy(.55f)))))
    }
}

@Composable fun FullPlayer(model: MusicModel, song: Entry) {
    var sheet by remember { mutableStateOf("") }
    var drag by remember { mutableFloatStateOf(0f) }
    val offset by animateFloatAsState(drag, spring(stiffness = Spring.StiffnessMedium), label = "下滑")
    val density = LocalDensity.current
    val threshold = with(density) { 85.dp.toPx() }
    var words by remember { mutableStateOf(false) }
    PredictiveBackHandler(sheet.isEmpty()) { progress ->
        try {
            progress.collect { if (!words) drag = it.progress * threshold * 2.8f }
            if (words) words = false else model.expanded = false
        } catch (_: CancellationException) {
            // Predictive back can be cancelled before the finger is released.
        } finally { drag = 0f }
    }
    Box(Modifier.fillMaxSize().graphicsLayer { translationY = offset }
        .clip(RoundedCornerShape(topStart = 22.dp, topEnd = 22.dp)).background(CanvasColor)
        .pointerInput(Unit) {
            detectVerticalDragGestures(onDragCancel = { drag = 0f },
                onDragEnd = { if (drag > threshold) model.expanded = false; drag = 0f }) { change, amount ->
                change.consume()
                drag = (drag + amount).coerceAtLeast(0f)
            }
        }) {
        Backdrop(song)
        BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 28.dp)) {
            val compact = maxHeight < 690.dp || maxWidth > maxHeight
            val side = minOf(maxWidth, (maxHeight - if (compact) 310.dp else 376.dp).coerceAtLeast(130.dp), 425.dp)
            val scroll = if (compact) Modifier.verticalScroll(rememberScrollState()) else Modifier
            Column(Modifier.fillMaxWidth().then(scroll).heightIn(min = maxHeight),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceEvenly) {
                Box(Modifier.fillMaxWidth().height(32.dp).clickable { model.expanded = false }
                    .semantics { contentDescription = "收起播放页" }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(42.dp, 5.dp).background(White.copy(.42f), CircleShape))
                }
                val scale by animateFloatAsState(if (model.playing) 1f else .91f, spring(stiffness = 240f), label = "封面")
                var swipe by remember { mutableFloatStateOf(0f) }
                val dx by animateFloatAsState(swipe, spring(stiffness = 580f), label = "切歌")
                val lyricHeight = (this@BoxWithConstraints.maxHeight - if (compact) 337.dp else 362.dp).coerceIn(225.dp, 780.dp)
                AnimatedContent(words, transitionSpec = {
                    (fadeIn(tween(310)) + scaleIn(tween(310), initialScale = .94f))
                        .togetherWith(fadeOut(tween(160)))
                }, label = "封面与歌词") { showWords ->
                    if (showWords) key(song.id) {
                        LyricPanel(model, song, Modifier.fillMaxWidth().height(lyricHeight))
                    } else {
                        Box(Modifier.size(side).graphicsLayer { translationX = dx; scaleX = scale; scaleY = scale }
                            .shadow(28.dp, RoundedCornerShape(16.dp)).pointerInput(Unit) {
                                detectHorizontalDragGestures(onDragCancel = { swipe = 0f }, onDragEnd = {
                                    if (swipe < -threshold * .64f) next(model)
                                    if (swipe > threshold * .64f) model.player?.seekToPreviousMediaItem()
                                    swipe = 0f
                                }) { change, amount -> change.consume(); swipe += amount }
                            }) {
                            Crossfade(song, animationSpec = tween(350), label = "专辑封面") {
                                Cover(it, Modifier.fillMaxSize(), 16)
                            }
                            if (model.loading) CircularProgressIndicator(Modifier.align(Alignment.Center).size(34.dp), color = White)
                        }
                    }
                }
                Spacer(Modifier.height(if (compact) 4.dp else 16.dp))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    if (words) {
                        Cover(song, Modifier.size(45.dp).clickable { words = false }, 9)
                        Spacer(Modifier.width(12.dp))
                    }
                    Column(Modifier.weight(1f)) {
                        Line(song.title, if (words) 18 else 23, bold = true)
                        Line(song.artist.ifBlank { "未知艺人" }, if (words) 14 else 18, White.copy(.70f))
                    }
                    val liked = model.favorite(song)
                    Glyph(if (liked) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                        if (liked) "取消收藏" else "收藏", if (liked) Pink else White, 28) { model.toggleFavorite(song) }
                    IconButton({ sheet = "more" }, Modifier.size(40.dp)) {
                        Icon(Icons.Rounded.MoreHoriz, "更多", Modifier.size(29.dp).glass(base = White.copy(.11f))
                            .padding(4.dp), tint = White)
                    }
                }
                model.failure?.let {
                    Text(it, color = Color(0xFFFFD6BA), fontSize = 13.sp, modifier = Modifier.clickable { sheet = "quality" })
                }
                Progress(model, song)
                Row(Modifier.fillMaxWidth(.90f).height(if (compact) 62.dp else 84.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Transport(Icons.Rounded.FastRewind, "上一首", 48) { model.player?.seekToPrevious() }
                    Transport(if (model.playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        if (model.playing) "暂停" else "播放", 72) { model.toggle() }
                    Transport(Icons.Rounded.FastForward, "下一首", 48) { next(model) }
                }
                if (!words) Volume()
                Row(Modifier.fillMaxWidth().glass(base = White.copy(.052f), light = .09f).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween) {
                    Glyph(Icons.Rounded.Lyrics, if (words) "返回封面" else "歌词", if (words) White else White.copy(.78f)) { words = !words }
                    Glyph(Icons.Rounded.Bedtime, "定时停止", if (model.sleepUntil > 0) Pink else White.copy(.75f)) { sheet = "timer" }
                    Row(Modifier.widthIn(max = 108.dp).clip(CircleShape).clickable { sheet = "quality" }.padding(horizontal = 12.dp, vertical = 13.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.GraphicEq, null, Modifier.size(18.dp), tint = White.copy(.85f))
                        val bitrate = model.quality
                        Line(" " + if (bitrate > 0) "${bitrate / 1000} kbps" else song.format.ifBlank { "原音优先" },
                            12, White.copy(.85f), true)
                    }
                    Glyph(Icons.AutoMirrored.Rounded.QueueMusic, "播放队列", White.copy(.8f), 28) { sheet = "queue" }
                }
                Spacer(Modifier.height(4.dp))
            }
        }
    }
    if (sheet.isNotEmpty()) {
        val close = { sheet = "" }
        ModalBottomSheet(close, containerColor = Panel, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
            when (sheet) {
                "queue" -> Queue(model)
                "quality" -> QualityOptions(model, close)
                "timer" -> {
                    if (model.sleepUntil > 0) {
                        val at = android.text.format.DateFormat.format("HH:mm", model.sleepUntil)
                        SheetAction("取消定时（$at 停止）", Icons.Rounded.TimerOff) { model.sleep(0); close() }
                    }
                    listOf(15, 30, 45, 60).forEach { minutes ->
                        SheetAction("$minutes 分钟后停止", Icons.Rounded.Bedtime) {
                            model.sleep(minutes); model.toast("将在 $minutes 分钟后停止"); close()
                        }
                    }
                }
                else -> {
                    SongRow(song, false, close) {}
                    if (song.album.isNotEmpty()) Line(song.album, 14, Soft, modifier = Modifier.padding(horizontal = 24.dp))
                    SheetAction(if (words) "返回封面" else "歌词", Icons.Rounded.Lyrics) { words = !words; close() }
                    SheetAction("播放音质", Icons.Rounded.GraphicEq) { sheet = "quality" }
                    SheetAction("定时停止", Icons.Rounded.Bedtime) { sheet = "timer" }
                    SheetAction("播放队列", Icons.AutoMirrored.Rounded.QueueMusic) { sheet = "queue" }
                }
            }
            Spacer(Modifier.height(20.dp))
        }
    }
}

@Composable private fun Transport(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String,
                                  size: Int, action: () -> Unit) {
    Box(Modifier.size(size.dp).clip(CircleShape).clickable(onClick = action), contentAlignment = Alignment.Center) {
        Icon(icon, label, Modifier.fillMaxSize(), tint = White)
    }
}

@Composable private fun Progress(model: MusicModel, song: Entry) {
    var position by remember(song.id) { mutableLongStateOf(0L) }
    var duration by remember(song.id) { mutableLongStateOf(song.duration) }
    var pending by remember(song.id) { mutableStateOf<Float?>(null) }
    LaunchedEffect(song.id) {
        while (true) {
            model.player?.let {
                position = it.currentPosition.coerceAtLeast(0)
                if (it.duration > 0) duration = it.duration
            }
            delay(350)
        }
    }
    val value = pending ?: (position.toFloat() / duration.coerceAtLeast(1)).coerceIn(0f, 1f)
    val shown = (value * duration).toLong()
    Column {
        Track("播放进度", value, Modifier.fillMaxWidth(), { pending = it }, {
            if (duration > 0) {
                position = (it * duration).toLong()
                model.player?.seekTo(position)
            }
            pending = null
        })
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Line(durationString(shown), 12, White.copy(.65f))
            Line("−" + durationString(duration - shown), 12, White.copy(.65f))
        }
    }
}

@Composable private fun Volume() {
    val context = LocalContext.current
    val audio = remember { context.getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    val stream = AudioManager.STREAM_MUSIC
    val max = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
    var level by remember { mutableFloatStateOf(audio.getStreamVolume(stream).toFloat() / max) }
    LaunchedEffect(Unit) {
        while (true) { delay(500); level = audio.getStreamVolume(stream).toFloat() / max }
    }
    val change: (Float) -> Unit = { level = it; audio.setStreamVolume(stream, (it * max).roundToInt(), 0) }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Icon(Icons.AutoMirrored.Rounded.VolumeMute, null, Modifier.size(21.dp), tint = White.copy(.75f))
        Track("媒体音量", level, Modifier.weight(1f).padding(horizontal = 10.dp), change, change)
        Icon(Icons.AutoMirrored.Rounded.VolumeUp, null, Modifier.size(21.dp), tint = White.copy(.75f))
    }
}

@Composable private fun Track(label: String, value: Float, modifier: Modifier,
                              move: (Float) -> Unit, commit: (Float) -> Unit) {
    var held by remember { mutableStateOf(false) }
    val height by animateDpAsState(if (held) 10.dp else 6.dp, label = "拖动")
    val latestMove by rememberUpdatedState(move)
    val latestCommit by rememberUpdatedState(commit)
    Canvas(modifier.height(38.dp).semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
        setProgress { commit(it.coerceIn(0f, 1f)); true }
    }.pointerInput(Unit) {
        detectTapGestures { latestCommit((it.x / size.width).coerceIn(0f, 1f)) }
    }.pointerInput(Unit) {
        var pos = 0f
        detectHorizontalDragGestures(onDragStart = { held = true; pos = (it.x / size.width).coerceIn(0f,1f) },
            onDragEnd = { held = false; latestCommit(pos) }, onDragCancel = { held = false; latestCommit(pos) }) { change, _ ->
            change.consume()
            pos = (change.position.x / size.width).coerceIn(0f, 1f)
            latestMove(pos)
        }
    }) {
        val h = height.toPx()
        val origin = Offset(0f, center.y - h / 2)
        drawRoundRect(White.copy(.22f), origin, Size(size.width, h), CornerRadius(h))
        drawRoundRect(White.copy(if (held) 1f else .72f), origin, Size(size.width * value, h), CornerRadius(h))
    }
}

@Composable private fun Queue(model: MusicModel) {
    val list = rememberLazyListState(initialFirstVisibleItemIndex = model.trackIndex.coerceAtLeast(0))
    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
        Line("播放队列 · ${model.queue.size}", 20, bold = true, modifier = Modifier.weight(1f))
        Glyph(Icons.Rounded.Shuffle, "随机播放", if (model.shuffled) Pink else Soft) {
            model.player?.shuffleModeEnabled = !model.shuffled
        }
        Glyph(if (model.repeat == Player.REPEAT_MODE_ONE) Icons.Rounded.RepeatOne else Icons.Rounded.Repeat,
            "循环模式", if (model.repeat == Player.REPEAT_MODE_OFF) Soft else Pink) {
            model.player?.repeatMode = when (model.repeat) {
                Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                else -> Player.REPEAT_MODE_OFF
            }
        }
    }
    LazyColumn(Modifier.fillMaxWidth().fillMaxHeight(.7f), state = list) {
        itemsIndexed(model.queue) { index, song ->
            SongRow(song, index == model.trackIndex, { model.choose(index) }) {
                if (index != model.trackIndex) Glyph(Icons.Rounded.RemoveCircleOutline, "移出队列", Soft, 20) {
                    model.player?.removeMediaItem(index)
                } else Spacer(Modifier.width(48.dp))
            }
        }
    }
}
