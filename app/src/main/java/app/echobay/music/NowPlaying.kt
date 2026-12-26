@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
package app.echobay.music

import android.content.Context
import android.media.AudioManager
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.input.nestedscroll.*
import androidx.compose.ui.input.pointer.PointerEventPass
import kotlinx.coroutines.launch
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
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlin.math.*

@Composable fun MiniPlayer(model: MusicModel, song: Entry) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp).glass(RoundedCornerShape(23.dp))
        .clickable { model.expanded = true }) {
        MiniControls(model, song)
        if (!model.expanded) MiniProgress(model, song, Modifier.align(Alignment.BottomCenter)
            .padding(horizontal = 21.dp, vertical = 4.dp).fillMaxWidth().height(2.dp))
    }
}

@Composable private fun SongChange(model: MusicModel, song: Entry, modifier: Modifier = Modifier,
                                    artwork: Boolean = false, content: @Composable (Entry) -> Unit) {
    AnimatedContent(song to model.trackIndex, modifier.clipToBounds(), contentKey = { it.first.id },
        transitionSpec = {
            val direction = if (targetState.second < initialState.second) -1 else 1
            val travel = if (artwork) 5 else 9
            val enter = slideInHorizontally(tween(285,easing = LinearOutSlowInEasing)) { direction * it / travel } +
                fadeIn(tween(215,35)) + scaleIn(tween(280),initialScale = if (artwork) .94f else .99f)
            val exit = slideOutHorizontally(tween(170)) { -direction * it / travel } + fadeOut(tween(155))
            (enter togetherWith exit).using(null)
        },label = "切换曲目") { (row,_) -> content(row) }
}

@Composable private fun MiniControls(model: MusicModel, song: Entry) {
    Row(Modifier.fillMaxWidth().padding(9.dp), verticalAlignment = Alignment.CenterVertically) {
        SongChange(model,song,Modifier.weight(1f).trackSwipe(model,song.id)) { row ->
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Cover(row, Modifier.size(45.dp), 9)
                Column(Modifier.weight(1f).padding(start = 10.dp,end = 3.dp)) {
                    Line(row.title, 15, bold = true)
                    Line(row.artist, 12, Soft)
                }
            }
        }
        Glyph(Icons.Rounded.FastRewind,"上一首",size = 27) { model.skipTrack(false) }
        PlayToggle(model.playing,true,model::toggle)
        Glyph(Icons.Rounded.FastForward,"下一首",size = 27) { model.skipTrack(true) }
    }
}

@Composable private fun Backdrop(song: Entry) {
    val art = (LocalContext.current.applicationContext as TideApp).art
    LaunchedEffect(song.artwork) { art.warm(song.artwork) }
    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color(0xFF704660), Color(0xFF231D2A))))) {
        Crossfade(art.blurred[song.artwork],animationSpec = tween(420),label = "封面背景") { image ->
            if (image != null) Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds)
        }
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Black.copy(.22f),
            Color.Black.copy(.46f), Color.Black.copy(.64f)))))
    }
}

private enum class PlayerPanel(val title: String) {
    MORE("更多"), QUEUE("播放队列"), PATH("音频路径"), DETAILS("歌曲与歌手信息"),
    ROUTES("本次播放线路"), QUALITY("播放音质"), TIMER("定时停止"), LISTS("添加到歌单")
}

@Composable fun FullPlayer(model: MusicModel, song: Entry, active: Boolean = true) {
    val panels = remember { mutableStateListOf<PlayerPanel>() }
    fun open(panel: PlayerPanel) {
        if (panels.lastOrNull() != panel) panels.add(panel)
    }
    fun up() { if (panels.isNotEmpty()) panels.removeAt(panels.lastIndex) }
    var drag by remember { mutableFloatStateOf(0f) }
    val offset by animateFloatAsState(drag, spring(stiffness = Spring.StiffnessMedium), label = "下滑")
    val density = LocalDensity.current
    val threshold = with(density) { 64.dp.toPx() }
    val canChooseQuality = model.supportsQuality(song)
    LaunchedEffect(song.id,canChooseQuality,active) {
        if (!active) panels.clear()
        if (!canChooseQuality && panels.lastOrNull() == PlayerPanel.QUALITY) up()
        if (song.portalRoutes.size < 2 && panels.lastOrNull() == PlayerPanel.ROUTES) up()
    }
    val state = remember(song.id) { LyricState(model) }
    val embedded by model.embedded.collectAsState()
    LaunchedEffect(song.id, embedded, model.onlineLyrics) { model.prepareSong(song) }
    LaunchedEffect(song.id, model.player, model.audible) {
        val player = model.player ?: return@LaunchedEffect
        while (true) {
            val position = player.currentPosition
            val advanced = position != state.position.longValue
            state.position.longValue = position
            when {
                !player.isPlaying -> delay(180L)
                !advanced -> delay(16L)
                else -> withFrameNanos { }
            }
        }
    }
    var words by remember { mutableStateOf(false) }
    PredictiveBackHandler(active && panels.isEmpty()) { progress ->
        try {
            progress.collect { if (!words) drag = it.progress * threshold * 2.8f }
            if (words) words = false else model.expanded = false
        } catch (_: CancellationException) {
            // Predictive back can be cancelled before the finger is released.
        } finally { drag = 0f }
    }
    Box(Modifier.fillMaxSize().graphicsLayer {
            translationY = if (offset < 0) offset * .26f else offset
            val radius = 26.dp * (offset / threshold).coerceIn(0f,1f)
            clip = offset > 0f
            shape = if (clip) RoundedCornerShape(topStart = radius,topEnd = radius) else RectangleShape
        }.background(CanvasColor)
        .semantics { if (!words) customActions = listOf(CustomAccessibilityAction("打开播放队列") { open(PlayerPanel.QUEUE); true }) }
        .pointerInput(words,active,panels.isEmpty()) {
            if (words || !active || panels.isNotEmpty()) return@pointerInput
            detectVerticalDragGestures(onDragCancel = { drag = 0f },
                onDragEnd = { if (drag > threshold) model.expanded = false
                    if (drag < -threshold) open(PlayerPanel.QUEUE)
                    drag = 0f }) { change, amount ->
                change.consume()
                drag = (drag + amount).coerceAtLeast(-threshold * 1.2f)
            }
        }) {
        Backdrop(song)
        PageTurn(words,if (words) 1 else 0,Modifier.fillMaxSize()) { showLyrics ->
            if (showLyrics) {
                key(song.id) {
                    LyricPanel(model, song, state, Modifier.fillMaxSize().systemBarsPadding()) { words = false }
                }
                return@PageTurn
            }
            BoxWithConstraints(Modifier.fillMaxSize().systemBarsPadding().padding(horizontal = 28.dp)) {
                val compact = maxHeight < 690.dp
                val landscape = maxHeight < 460.dp
                val lyricHeight = if (compact) 120.dp else 146.dp
                val side = minOf(maxWidth, (maxHeight - lyricHeight - if (compact) 294.dp else 338.dp)
                    .coerceAtLeast(76.dp), 425.dp)
                val scroll = if (landscape) Modifier.verticalScroll(rememberScrollState()) else Modifier
                Column(Modifier.fillMaxWidth().then(scroll).height(if (landscape) 580.dp else maxHeight),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceEvenly) {
                    Box(Modifier.fillMaxWidth().height(30.dp).clickable { model.expanded = false }
                        .semantics { contentDescription = "收起播放页" }, contentAlignment = Alignment.Center) {
                        Box(Modifier.size(42.dp, 5.dp).background(White.copy(.42f), CircleShape))
                    }
                    val scale by animateFloatAsState(if (model.playing) 1f else .91f, spring(stiffness = 240f), label = "封面")
                    Box(Modifier.size(side).trackSwipe(model,song.id)
                        .graphicsLayer { scaleX = scale; scaleY = scale }
                        .shadow(28.dp, RoundedCornerShape(18.dp))) {
                        SongChange(model,song,Modifier.fillMaxSize(),artwork = true) {
                            Cover(it, Modifier.fillMaxSize(), 18)
                        }
                    }
                    Spacer(Modifier.height(if (compact) 2.dp else 9.dp))
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        SongChange(model,song,Modifier.weight(1f).trackSwipe(model,song.id)) { row ->
                            Column(Modifier.fillMaxWidth()) {
                                Line(row.title, 23, bold = true)
                                Line(row.artist.ifBlank { "未知艺人" }, 18, White.copy(.70f))
                            }
                        }
                        val liked = model.favorite(song)
                        Glyph(if (liked) Icons.Rounded.Star else Icons.Rounded.StarOutline,
                            if (liked) "取消收藏" else "收藏", if (liked) Accent else White, 28) { model.toggleFavorite(song) }
                        PulseIconButton({ open(PlayerPanel.MORE) }, Modifier.size(40.dp)) {
                            Icon(Icons.Rounded.MoreHoriz, "更多", Modifier.size(29.dp).glass(base = White.copy(.11f))
                                .padding(4.dp), tint = White)
                        }
                    }
                    model.failure?.let {
                        Text(it, color = Color(0xFFFFD6BA), fontSize = 13.sp, modifier = Modifier.clickable {
                            if (canChooseQuality) open(PlayerPanel.QUALITY) else model.toggle()
                        })
                    }
                    LyricPreview(model.lyricsFor(song), state, song.duration, lyricHeight, model.fetchingLyrics) { words = true }
                    Progress(model, song)
                    Row(Modifier.fillMaxWidth(.90f).height(if (compact) 62.dp else 84.dp),
                        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Transport(Icons.Rounded.FastRewind, "上一首", 48) { model.skipTrack(false) }
                        PlayToggle(model.playing,false,model::toggle)
                        Transport(Icons.Rounded.FastForward, "下一首", 48) { model.skipTrack(true) }
                    }
                    Volume()
                    Icon(Icons.Rounded.KeyboardArrowUp, null, Modifier.size(22.dp), tint = White.copy(.5f))
                    Spacer(Modifier.height(2.dp))
                }
            }
        }
    }
    if (panels.isNotEmpty() && active) {
        val queueState = rememberLazyListState(initialFirstVisibleItemIndex = model.trackIndex.coerceAtLeast(0))
        val moreScroll = rememberScrollState()
        NavigationSheet({ panels.clear() }) { close ->
            val back: () -> Unit = { if (panels.size > 1) up() else close() }
            LayerBack(panels.size > 1,back)
            PageTurn(panels.toList(),panels.size,resize = true) { path ->
                val page = path.last()
                Column(Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    if (page !in listOf(PlayerPanel.PATH,PlayerPanel.MORE,PlayerPanel.LISTS,PlayerPanel.QUEUE)) {
                        Row(Modifier.padding(start = 6.dp),verticalAlignment = Alignment.CenterVertically) {
                            val parent = path.dropLast(1).lastOrNull()?.title ?: "播放页"
                            Glyph(Icons.AutoMirrored.Rounded.ArrowBack,"返回$parent",Accent,action = back)
                            Line(page.title,20,bold = true)
                        }
                    }
                    when (page) {
                        PlayerPanel.LISTS -> ListPages(model,remember { listOf(song) },close,up = back)
                        PlayerPanel.QUEUE -> Queue(model,queueState,canChooseQuality,if (path.size > 1) back else null,{ open(PlayerPanel.PATH) }) { open(PlayerPanel.QUALITY) }
                        PlayerPanel.PATH -> {
                            val info = outputSnapshot(model)
                            val source = model.infoFor(song)
                            AudioPath(info,source.rows(song,null)["原曲音频"],source.sizeLabel(song)) { back() }
                        }
                        PlayerPanel.DETAILS -> SongDetails(model, song)
                        PlayerPanel.ROUTES -> Column(Modifier.verticalScroll(rememberScrollState())) {
                            val extras = model.player?.currentMediaItem?.mediaMetadata?.extras
                            val pinned = extras?.getString("ccPinned").orEmpty()
                            val active = extras?.getString("session")?.let(PortalRouting::active)
                            SheetAction(if (pinned.isEmpty()) "自动切换 · 已选择" else "自动切换",Icons.Rounded.Refresh) {
                                model.selectPortalRoute("")
                                back()
                            }
                            song.portalRoutes.forEach { route ->
                                val label = route.label + when (route.id) {
                                    pinned -> " · 已指定"
                                    active -> " · 当前使用"
                                    else -> ""
                                }
                                SheetAction(label,Icons.AutoMirrored.Rounded.AltRoute) {
                                    model.selectPortalRoute(route.id)
                                    back()
                                }
                            }
                        }
                        PlayerPanel.QUALITY -> if (canChooseQuality) Column(Modifier.verticalScroll(rememberScrollState())) {
                            QualityOptions(model,back)
                        }
                        PlayerPanel.TIMER -> Column(Modifier.verticalScroll(rememberScrollState())) {
                            if (model.sleepUntil > 0) {
                                val at = android.text.format.DateFormat.format("HH:mm", model.sleepUntil)
                                SheetAction("取消定时（$at 停止）", Icons.Rounded.TimerOff) { model.sleep(0); back() }
                            }
                            listOf(15, 30, 45, 60).forEach { minutes ->
                                SheetAction("$minutes 分钟后停止", Icons.Rounded.Bedtime) {
                                    model.sleep(minutes); model.toast("将在 $minutes 分钟后停止"); back()
                                }
                            }
                        }
                        PlayerPanel.MORE -> Column(Modifier.verticalScroll(moreScroll)) {
                            SongRow(song, false, close) {}
                            SongSize(model,song)
                            if (song.album.isNotEmpty()) Line(song.album, 14, Soft, modifier = Modifier.padding(horizontal = 24.dp))
                            model.api?.let { DownloadAction(model,it,song) }
                            if (song.portalRoutes.size > 1)
                                SheetAction("播放线路",Icons.AutoMirrored.Rounded.AltRoute) { open(PlayerPanel.ROUTES) }
                            SheetAction("歌曲与歌手信息", Icons.Rounded.Info) { open(PlayerPanel.DETAILS) }
                            SheetAction("添加到歌单", Icons.AutoMirrored.Rounded.PlaylistAdd) { open(PlayerPanel.LISTS) }
                            if (model.onlineLyrics && !model.fetchingLyrics && model.lyricsFor(song)?.timed != true) {
                                SheetAction("重新匹配歌词", Icons.Rounded.Refresh) {
                                    close()
                                    model.prepareSong(song,retry = true)
                                }
                            }
                            if (canChooseQuality) SheetAction("播放音质", Icons.Rounded.GraphicEq) { open(PlayerPanel.QUALITY) }
                            SheetAction(if (model.sleepUntil > 0) "定时停止 · " + android.text.format.DateFormat.format("HH:mm", model.sleepUntil) else "定时停止", Icons.Rounded.Bedtime) { open(PlayerPanel.TIMER) }
                            SheetAction("播放队列", Icons.AutoMirrored.Rounded.QueueMusic) { open(PlayerPanel.QUEUE) }
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun Transport(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String,
                                  size: Int, action: () -> Unit) {
    Box(Modifier.size(size.dp).clip(CircleShape).clickable(onClick = action), contentAlignment = Alignment.Center) {
        Icon(icon, label, Modifier.fillMaxSize(), tint = White)
    }
}

private data class Timeline(val position: Long, val duration: Long, val buffered: Long = 0, val waiting: Boolean = false) {
    fun fraction(ms: Long) = if (duration > 0) (ms.toFloat() / duration).coerceIn(0f, 1f) else 0f
}

private fun Player?.readTimeline(song: Entry): Timeline {
    val fallback = song.duration.coerceAtLeast(0)
    val item = this?.currentMediaItem?.takeIf { it.mediaId == song.id } ?: return Timeline(0, fallback)
    val position = currentPosition.coerceAtLeast(0)
    val length = duration.takeIf { it > 0 }
    // Local decoder read-ahead is unrelated to network progress.
    val waiting = playbackState == Player.STATE_BUFFERING
    if (!item.isNetworkAudio || (!waiting && playbackState != Player.STATE_READY))
        return Timeline(position, length ?: fallback)
    val end = if (length != null) bufferedPosition.takeIf { it > position && it <= length } else null
    return Timeline(position, length ?: fallback, end ?: 0, waiting && playWhenReady)
}

@Composable private fun rememberTimeline(model: MusicModel, song: Entry): MutableState<Timeline> {
    val player = model.player
    val timeline = remember(player, song.id, song.duration, model.trackIndex, model.quality, model.api) {
        mutableStateOf(player.readTimeline(song))
    }
    LaunchedEffect(timeline, model.audible, model.playing) {
        if (player == null) return@LaunchedEffect
        while (true) {
            timeline.value = player.readTimeline(song)
            delay(if (timeline.value.waiting) 150L else 350L)
        }
    }
    return timeline
}

@Composable private fun MiniProgress(model: MusicModel, song: Entry, modifier: Modifier) {
    val time by rememberTimeline(model, song)
    val waiting = time.waiting
    Canvas(modifier.semantics { if (waiting) stateDescription = "缓冲中" }) {
        drawTrack(size.height, time.fraction(time.position), time.fraction(time.buffered))
    }
}

@Composable private fun Progress(model: MusicModel, song: Entry) {
    var time by rememberTimeline(model, song)
    var pending by remember(song.id, model.trackIndex) { mutableStateOf<Float?>(null) }
    val duration = time.duration
    val value = pending ?: time.fraction(time.position)
    val shown = pending?.let { (it * duration).toLong() } ?: time.position
    Column {
        Track("播放进度", value, Modifier.fillMaxWidth(), { if (duration > 0) pending = it }, {
            if (duration > 0) {
                val position = (it * duration).toLong()
                val player = model.player
                if (player?.currentMediaItem?.mediaId == song.id) player.seekTo(position)
                time = player.readTimeline(song)
            }
            pending = null
        }, buffered = time.fraction(time.buffered), waiting = time.waiting)
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Line(durationString(shown), 12, White.copy(.65f))
            Line(if (duration > 0) "−" + durationString(duration - shown) else "−:−−", 12, White.copy(.65f))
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

private fun DrawScope.drawTrack(h: Float, played: Float, buffered: Float, held: Boolean = false) {
    val origin = Offset(0f, center.y - h / 2)
    val radius = CornerRadius(h / 2)
    drawRoundRect(White.copy(.22f), origin, Size(size.width, h), radius)
    if (buffered > played) drawRoundRect(White.copy(.30f), origin, Size(size.width * buffered, h), radius)
    if (played > 0f) drawRoundRect(White.copy(if (held) 1f else .78f), origin, Size(size.width * played, h), radius)
}

@Composable private fun Track(label: String, value: Float, modifier: Modifier,
                              move: (Float) -> Unit, commit: (Float) -> Unit,
                              buffered: Float = 0f, waiting: Boolean = false) {
    var held by remember { mutableStateOf(false) }
    val height by animateDpAsState(if (held) 10.dp else 6.dp, label = "拖动")
    val latestMove by rememberUpdatedState(move)
    val latestCommit by rememberUpdatedState(commit)
    Canvas(modifier.height(38.dp).semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
        if (waiting || buffered > value) stateDescription = listOfNotNull(
            if (waiting) "缓冲中" else null, "已播放 ${(value * 100).toInt()}%",
            if (buffered > value) "已缓冲至 ${(buffered * 100).toInt()}%" else null
        ).joinToString("，")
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
        drawTrack(height.toPx(), value, buffered, held)
    }
}

@Composable internal fun QueueOutput(info: OutputInfo, sizeLabel: String = "未知", quality: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 6.dp)
        .glass(RoundedCornerShape(18.dp), White.copy(.045f), .09f)
        .clickable(onClickLabel = "查看音频路径", onClick = quality)
        .padding(horizontal = 15.dp, vertical = 11.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.GraphicEq, null, Modifier.size(18.dp), tint = Accent)
            Line("输出参数", 14, bold = true, modifier = Modifier.weight(1f).padding(start = 6.dp))
            if (info.device.isNotEmpty()) Line(info.device, 13, Accent)
            Icon(Icons.Rounded.ChevronRight,null,Modifier.size(18.dp),tint = Soft)
        }
        if (info.engine.isNotBlank()) Line("引擎　　" + info.engine,13,White)
        Line("原文件大小　$sizeLabel",13,Soft)
        if (info.stream.isNotBlank()) Text("音频流　" + info.stream, fontSize = 13.sp, color = Soft)
        if (info.output.isNotBlank()) Text("输出　　" + info.output, fontSize = 13.sp, color = White)
        else Line("等待音频输出", 13, Soft)
        Line("重采样　" + info.conversion,13,Accent)
    }
}

// Once a drag starts partway down the queue, even an overshooting fling belongs
// to the list. A new downward drag at the top can dismiss the sheet normally.
private class QueueGesture : NestedScrollConnection {
    var startedInside = false
    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource) =
        if (startedInside && available.y > 0f) Offset(0f, available.y) else Offset.Zero
    override suspend fun onPostFling(consumed: Velocity, available: Velocity) =
        if (startedInside && available.y > 0f) Velocity(0f, available.y) else Velocity.Zero
}

@Composable private fun Queue(model: MusicModel, list: LazyListState, canChooseQuality: Boolean,
                              back: (() -> Unit)?, path: () -> Unit, quality: () -> Unit) {
    val gesture = remember(list) { QueueGesture() }
    val scope = rememberCoroutineScope()
    val cache by model.buffer.state.collectAsState()
    Column(Modifier.fillMaxWidth().fillMaxHeight(.9f)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            if (back != null) Glyph(Icons.AutoMirrored.Rounded.ArrowBack,"返回更多",Accent,action = back)
            Line("播放队列 · ${model.queue.size}", 20, bold = true, modifier = Modifier.weight(1f))
            if (model.trackIndex in model.queue.indices) Glyph(Icons.Rounded.MyLocation,"定位当前歌曲",Accent,21) {
                scope.launch { list.animateScrollToItem(model.trackIndex) }
            }
            if (canChooseQuality) Glyph(Icons.Rounded.GraphicEq, "播放音质", White) { quality() }
        }
        val active = QueueMode.current(model.shuffled, model.repeat)
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)
            .glass(RoundedCornerShape(18.dp), White.copy(.045f)).padding(3.dp).selectableGroup()) {
            for (mode in QueueMode.entries) {
                val selected = mode == active
                val tint by animateColorAsState(if (selected) Accent else Soft,tween(180),label = "模式颜色")
                val icon = when (mode) {
                    QueueMode.ORDER -> Icons.AutoMirrored.Rounded.PlaylistPlay
                    QueueMode.LOOP -> Icons.Rounded.Repeat
                    QueueMode.ONE -> Icons.Rounded.RepeatOne
                    QueueMode.RANDOM -> Icons.Rounded.Shuffle
                }
                Column(Modifier.weight(1f).clip(RoundedCornerShape(15.dp))
                    .background(if (selected) Accent.copy(.15f) else Color.Transparent)
                    .selectable(selected,role = Role.RadioButton) { model.player?.useMode(mode) }
                    .padding(vertical = 7.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(icon,null,Modifier.size(22.dp),tint = tint)
                    Line(mode.title,12,tint,selected)
                }
            }
        }
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.fillMaxSize()) {
                if (this@BoxWithConstraints.maxHeight > 290.dp) QueueOutput(outputSnapshot(model),
                    model.current?.let { model.infoFor(it).sizeLabel(it) } ?: "未知",path)
                else SheetAction("输出参数", Icons.Rounded.GraphicEq, path)
                LazyColumn(Modifier.fillMaxWidth().weight(1f).nestedScroll(gesture)
                    .pointerInput(list) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            gesture.startedInside = list.canScrollBackward
                        }
                    }, state = list) {
                    itemsIndexed(model.queue) { index, song ->
                        SongRow(song, index == model.trackIndex, { model.choose(index) },
                            model.api?.takeIf { it.sources.isNotEmpty() }?.label(song.id),moving = model.audible) {
                            val session = model.player?.let { if (index < it.mediaItemCount)
                                it.getMediaItemAt(index).takeIf { item -> item.mediaId == song.id && item.isNetworkAudio }
                                    ?.mediaMetadata?.extras?.getString("session") else null }
                            if (session != null && index != model.trackIndex) {
                                if (session == cache.loading) LinearProgressIndicator(Modifier.padding(start = 6.dp)
                                    .size(28.dp, 3.dp).semantics { contentDescription = "正在预缓存" },
                                    color = Accent, trackColor = White.copy(.18f))
                                else if (session in cache.ready) Icon(Icons.Rounded.OfflineBolt, "已预缓存",
                                    Modifier.padding(start = 6.dp).size(17.dp), tint = Accent)
                            }
                            if (index != model.trackIndex) Glyph(Icons.Rounded.RemoveCircleOutline, "移出队列", Soft, 20) {
                                model.player?.removeMediaItem(index)
                            } else Spacer(Modifier.width(48.dp))
                        }
                    }
                }
            }
        }
    }
}

@Composable private fun outputSnapshot(model: MusicModel): OutputInfo {
    val monitor = (LocalContext.current.applicationContext as TideApp).output
    val info by produceState(monitor.snapshot(), model.current?.id, model.quality) {
        while (true) {
            value = monitor.snapshot()
            delay(800)
        }
    }
    return info
}

@Composable internal fun AudioPath(info: OutputInfo, original: String?, sizeLabel: String = "未知", back: () -> Unit) {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Glyph(Icons.AutoMirrored.Rounded.KeyboardArrowLeft,"返回播放队列",Accent) { back() }
            Line("音频路径",22,bold = true,modifier = Modifier.weight(1f))
            Line(info.device,13,Accent)
        }
        val steps = listOf(
            Triple("音频输入",info.stream.ifBlank { "等待音频流" },
                listOfNotNull("原文件大小　$sizeLabel",original?.let { "原曲　$it" },if (info.bitrate.isBlank()) "流比特率未提供" else null)),
            Triple("解码",info.decoded.ifBlank { "格式未提供" },listOf(info.decoder)),
            Triple("Android 输出",info.output.ifBlank { "等待音频输出" },
                listOfNotNull(info.engine.takeIf { it.isNotBlank() }?.let { "生效引擎　$it" },
                    info.fallback.takeIf { it.isNotBlank() }?.let { "已回退　$it" },
                    info.profileName.takeIf { it.isNotBlank() }?.let { "输出配置　$it · ${info.levelDb} dB" },
                    "重采样　" + info.conversion,
                    info.pcmBitrate.takeIf { it.isNotBlank() }?.let { "PCM 数据率　$it" },
                    info.buffer.takeIf { it.isNotBlank() }?.let { "缓冲区　$it" },
                    info.underruns?.let { "缓冲欠载　$it 次" })),
            Triple("输出设备",info.product.ifBlank { info.device.ifBlank { "等待设备连接" } },emptyList())
        )
        steps.forEachIndexed { i,(title,value,notes) ->
            Row(Modifier.fillMaxWidth().glass(Round,if (i == 2) Accent.copy(.11f) else White.copy(.025f))
                .padding(14.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.size(28.dp).background(Accent.copy(.16f),CircleShape),contentAlignment = Alignment.Center) {
                    Line("0${i+1}",12,Accent,true)
                }
                Column(Modifier.weight(1f),verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Line(title,13,Accent,true)
                    Text(value,color = White,fontSize = 15.sp,lineHeight = 20.sp)
                    for (note in notes) if (note.isNotBlank()) Text(note,color = Soft,fontSize = 12.sp,lineHeight = 17.sp)
                }
            }
        }
        Text("重采样仅比较收到的音频流、解码和输出引擎的采样率。后续系统混音、蓝牙编码及硬件转换无法确认。",
            color = Soft,fontSize = 12.sp,lineHeight = 18.sp,modifier = Modifier.padding(horizontal = 5.dp))
    }
}
