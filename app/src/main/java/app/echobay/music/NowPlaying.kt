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
import androidx.compose.ui.input.key.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlin.math.*

@Composable fun MiniPlayer(model: MusicModel, song: Entry) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 14.dp).glass(RoundedCornerShape(23.dp))) {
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

@OptIn(ExperimentalComposeUiApi::class)
@Composable private fun titleMotion(delayMs: Int = 1200): Modifier {
    val scale = rememberCoroutineScope().coroutineContext[MotionDurationScale]?.scaleFactor
    return if (scale == 0f) Modifier else Modifier.basicMarquee(iterations = 2,initialDelayMillis = delayMs)
}

@Composable private fun MiniControls(model: MusicModel, song: Entry) {
    Row(Modifier.fillMaxWidth().padding(9.dp), verticalAlignment = Alignment.CenterVertically) {
        SongChange(model,song,Modifier.weight(1f).heightIn(min = 48.dp).trackSwipe(model,song.id)
            .clickable(onClickLabel = "展开播放页",role = Role.Button) { model.expanded = true }) { row ->
            Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
                Cover(row, Modifier.size(45.dp), 9)
                Column(Modifier.weight(1f).padding(start = 10.dp,end = 3.dp)) {
                    Line(row.title,15,bold = true,modifier = if (model.expanded) Modifier else titleMotion())
                    Line(row.artist.ifBlank { row.album.ifBlank { "未知艺人" } },12,Soft)
                }
            }
        }
        PulseIconButton({ model.skipTrack(false) },Modifier.size(48.dp)) {
            Icon(Icons.Rounded.SkipPrevious,"上一首",Modifier.size(27.dp),tint = White)
        }
        PlayToggle(model.playing,true,model::toggle)
        PulseIconButton({ model.skipTrack(true) },Modifier.size(48.dp)) {
            Icon(Icons.Rounded.SkipNext,"下一首",Modifier.size(27.dp),tint = White)
        }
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
    val output = outputSnapshot(model,song.id)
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
                val needsScroll = maxHeight < 560.dp || LocalDensity.current.fontScale > 1.15f || model.failure != null
                val lyricHeight = if (compact) 120.dp else 146.dp
                val side = minOf(maxWidth, (maxHeight - lyricHeight - if (compact) 350.dp else 394.dp)
                    .coerceAtLeast(76.dp), 425.dp)
                val scroll = if (needsScroll) Modifier.verticalScroll(rememberScrollState()) else Modifier
                Column(Modifier.fillMaxWidth().then(scroll).heightIn(min = if (landscape) 580.dp else maxHeight),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.SpaceEvenly) {
                    Box(Modifier.fillMaxWidth().height(48.dp).clickable(role = Role.Button) { model.expanded = false }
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
                        SongChange(model,song,Modifier.weight(1f).heightIn(min = 48.dp).trackSwipe(model,song.id)
            .clickable(onClickLabel = "展开播放页",role = Role.Button) { model.expanded = true }) { row ->
                            Column(Modifier.fillMaxWidth()) {
                                Line(row.title,23,bold = true,modifier = titleMotion())
                                Line(row.artist.ifBlank { row.album.ifBlank { "未知艺人" } },18,White.copy(.70f),
                                    modifier = titleMotion(2600))
                            }
                        }
                        val liked = model.favorite(song)
                        Glyph(if (liked) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                            if (liked) "取消收藏" else "收藏", if (liked) Accent else White, 28) { model.toggleFavorite(song) }
                        PulseIconButton({ open(PlayerPanel.MORE) }, Modifier.size(48.dp)) {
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
                    key(song.id,model.trackIndex,model.player,model.quality) { Progress(model, song) }
                    Row(Modifier.fillMaxWidth(.90f).height(if (compact) 62.dp else 84.dp),
                        horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Transport(Icons.Rounded.SkipPrevious, "上一首", 48) { model.skipTrack(false) }
                        PlayToggle(model.playing,false,model::toggle)
                        Transport(Icons.Rounded.SkipNext, "下一首", 48) { model.skipTrack(true) }
                    }
                    Volume()
                    PlayerShortcuts(output,{ open(PlayerPanel.PATH) },{ open(PlayerPanel.QUEUE) })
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
                        PlayerPanel.QUEUE -> Queue(model,queueState,output,canChooseQuality,close,if (path.size > 1) back else null,{ open(PlayerPanel.PATH) }) { open(PlayerPanel.QUALITY) }
                        PlayerPanel.PATH -> {
                            val info = output.value
                            val source = model.infoFor(song)
                            val parent = if (path.size > 1) "返回播放队列" else "返回播放页"
                            AudioPath(info,source.original(song),source.sizeLabel(song),parent,back)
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

@Composable private fun PlayerShortcuts(output: State<OutputInfo>, path: () -> Unit, queue: () -> Unit) {
    val info = output.value
    val label = listOfNotNull(info.streamGrade?.badge,
        info.streamCodec.takeIf { it.isNotBlank() && info.streamGrade != AudioGrade.ATMOS },rate(info.streamHz))
        .joinToString(" · ").ifEmpty { "音频详情" }
    Row(Modifier.fillMaxWidth().height(46.dp),verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween) {
        PulseTextButton(path,Modifier.weight(1f,fill = false)) {
            Icon(Icons.Rounded.GraphicEq,"查看音频路径",Modifier.size(19.dp),tint = White)
            Spacer(Modifier.width(6.dp))
            Line(label,13,White.copy(.86f))
        }
        PulseTextButton(queue) {
            Icon(Icons.AutoMirrored.Rounded.QueueMusic,"打开播放队列",Modifier.size(21.dp),tint = White)
            Spacer(Modifier.width(6.dp))
            Line("队列",13,White.copy(.86f))
        }
    }
}

@Composable private fun Transport(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String,
                                  size: Int, action: () -> Unit) {
    Box(Modifier.size(size.dp).clip(CircleShape).clickable(role = Role.Button,onClick = action), contentAlignment = Alignment.Center) {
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
    Canvas(modifier.semantics { if (time.waiting) stateDescription = "缓冲中" }) {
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
        }, buffered = time.fraction(time.buffered), waiting = time.waiting,
            step = 5000f / duration.coerceAtLeast(1), enabled = duration > 0 && model.player != null, cancel = { pending = null })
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
    if (audio.isVolumeFixed) return
    val max = audio.getStreamMaxVolume(stream).coerceAtLeast(1)
    var level by remember { mutableFloatStateOf(audio.getStreamVolume(stream).toFloat() / max) }
    LaunchedEffect(Unit) {
        while (true) { delay(500); level = audio.getStreamVolume(stream).toFloat() / max }
    }
    val change: (Float) -> Unit = {
        val next = (it * max).roundToInt().coerceIn(audio.getStreamMinVolume(stream),max)
        if (next != audio.getStreamVolume(stream)) audio.setStreamVolume(stream,next,0)
        level = audio.getStreamVolume(stream).toFloat() / max
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        PulseIconButton({ change((audio.getStreamVolume(stream)-1f)/max) },Modifier.size(48.dp)) {
            Icon(Icons.AutoMirrored.Rounded.VolumeDown,"降低音量",Modifier.size(22.dp),tint = White.copy(.78f))
        }
        Track("媒体音量",level,Modifier.weight(1f),change,change,step = 1f/max)
        PulseIconButton({ change((audio.getStreamVolume(stream)+1f)/max) },Modifier.size(48.dp)) {
            Icon(Icons.AutoMirrored.Rounded.VolumeUp,"提高音量",Modifier.size(22.dp),tint = White.copy(.78f))
        }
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
                              step: Float, buffered: Float = 0f, waiting: Boolean = false,
                              enabled: Boolean = true, cancel: () -> Unit = {}) {
    var held by remember { mutableStateOf(false) }
    val height by animateDpAsState(if (held) 10.dp else 6.dp, label = "拖动")
    val latestMove by rememberUpdatedState(move)
    val latestCommit by rememberUpdatedState(commit)
    val latestCancel by rememberUpdatedState(cancel)
    Canvas(modifier.height(48.dp).semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(value, 0f..1f)
        if (waiting || buffered > value) stateDescription = listOfNotNull(
            if (waiting) "缓冲中" else null, "已播放 ${(value * 100).toInt()}%",
            if (buffered > value) "已缓冲至 ${(buffered * 100).toInt()}%" else null
        ).joinToString("，")
        if (enabled) setProgress { commit(it.coerceIn(0f, 1f)); true } else disabled()
    }.onKeyEvent { event ->
        if (!enabled || held || event.type != KeyEventType.KeyDown) return@onKeyEvent false
        val delta = when (event.key) {
            Key.DirectionLeft -> -step
            Key.DirectionRight -> step
            else -> return@onKeyEvent false
        }
        latestCommit((value + delta).coerceIn(0f,1f))
        true
    }.focusable(enabled).pointerInput(enabled) {
        if (!enabled) return@pointerInput
        detectTapGestures { latestCommit((it.x / size.width).coerceIn(0f, 1f)) }
    }.pointerInput(enabled) {
        if (!enabled) return@pointerInput
        var pos = 0f
        detectHorizontalDragGestures(onDragStart = { held = true; pos = (it.x / size.width).coerceIn(0f,1f) },
            onDragEnd = { held = false; latestCommit(pos) }, onDragCancel = { held = false; latestCancel() }) { change, _ ->
            change.consume()
            pos = (change.position.x / size.width).coerceIn(0f, 1f)
            latestMove(pos)
        }
    }) {
        drawTrack(height.toPx(), value, buffered, held)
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

@Composable private fun Queue(model: MusicModel, list: LazyListState, output: State<OutputInfo>, canChooseQuality: Boolean,
                              close: () -> Unit, back: (() -> Unit)?, path: () -> Unit, quality: () -> Unit) {
    val gesture = remember(list) { QueueGesture() }
    var removed by remember(model.api,model.player) { mutableStateOf<QueueRemoval?>(null) }
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(removed) {
        if (removed != null) {
            delay(accessibility?.calculateRecommendedTimeoutMillis(5000L,containsText = true,containsControls = true) ?: 5000L)
            removed = null
        }
    }
    val scope = rememberCoroutineScope()
    val cache by model.buffer.state.collectAsState()
    Column(Modifier.fillMaxWidth().fillMaxHeight(.9f)) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp), verticalAlignment = Alignment.CenterVertically) {
            if (back != null) Glyph(Icons.AutoMirrored.Rounded.ArrowBack,"返回更多",Accent,action = back)
            Line("播放队列 · ${model.queue.size}", 20, bold = true, modifier = Modifier.weight(1f))
            if (model.trackIndex in model.queue.indices) Glyph(Icons.Rounded.MyLocation,"定位当前歌曲",Accent,21) {
                scope.launch { list.animateScrollToItem(model.trackIndex) }
            }
            if (canChooseQuality) Glyph(Icons.Rounded.Tune, "播放音质", White) { quality() }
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
                if (this@BoxWithConstraints.maxHeight > 290.dp) {
                    val song = model.current
                    val source = song?.let { model.infoFor(it) }
                    QueueOutput(output.value,if (song != null) source?.sizeLabel(song).orEmpty() else "",
                        song?.let { source?.original(it) },path)
                }
                else SheetAction("输出参数", Icons.Rounded.GraphicEq, path)
                LazyColumn(Modifier.fillMaxWidth().weight(1f).nestedScroll(gesture)
                    .pointerInput(list) {
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            gesture.startedInside = list.canScrollBackward
                        }
                    }, state = list) {
                    val rows = model.queue
                    itemsIndexed(rows,key = { index,_ -> (rows as? QueueRows)?.key(index) ?: "queue-$index" },
                        contentType = { _,_ -> "track" }) { index, song ->
                        SongRow(song, index == model.trackIndex, {
                            if (model.queue.getOrNull(index) === song) {
                                if (index == model.trackIndex && model.playing) close() else model.choose(index)
                            }
                        },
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
                            if (index != model.trackIndex) {
                                if (model.player?.isCommandAvailable(Player.COMMAND_CHANGE_MEDIA_ITEMS) == true) {
                                    Glyph(Icons.Rounded.RemoveCircleOutline,"移出队列",Soft,20) {
                                        model.removeFromQueue(index,song)?.let { removed = it }
                                            ?: model.toast("队列已变化，请重新选择")
                                    }
                                }
                            } else if (song.duration > 0) {
                                Line(durationString(song.duration),12,Soft,modifier = Modifier.padding(horizontal = 10.dp))
                            }
                        }
                    }
                }
                removed?.let { action ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp,vertical = 4.dp)
                        .glass(RoundedCornerShape(16.dp),Accent.copy(.08f)).padding(start = 14.dp,end = 6.dp)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                        verticalAlignment = Alignment.CenterVertically) {
                        Line("已移出「${action.song.title}」",14,modifier = Modifier.weight(1f))
                        PulseTextButton({
                            if (!action.restore(model)) model.toast("播放队列已变化，无法撤销")
                            removed = null
                        }) { Text("撤销") }
                    }
                }
            }
        }
    }
}

@Composable private fun outputSnapshot(model: MusicModel, id: String): State<OutputInfo> {
    val monitor = (LocalContext.current.applicationContext as TideApp).output
    return key(id,model.trackIndex,model.quality,model.api) {
        produceState(remember { monitor.snapshot(id) }) {
            while (true) {
                delay(800)
                value = monitor.snapshot(id)
            }
        }
    }
}
