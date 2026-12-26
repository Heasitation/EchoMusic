package app.echobay.music

import android.icu.text.AlphabeticIndex
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val Kind.indexable get() = this in setOf(Kind.LOCAL,Kind.ALL,Kind.ALBUMS,Kind.ARTISTS,Kind.PLAYLISTS,
    Kind.SAVED_PLAYLISTS, Kind.FAVORITES, Kind.SEARCH, Kind.ARTIST)
internal val Kind.grid get() = this in setOf(Kind.ALBUMS,Kind.ARTISTS,Kind.PLAYLISTS,Kind.SAVED_PLAYLISTS)

internal data class Section(val letter: String, val start: Int, val count: Int, val row: Int)
internal data class LetterIndex(val songs: List<Entry>, val groups: List<Section>)

// Android's Chinese ICU collation buckets group Han and Latin titles together.
// Only build these on the worker dispatcher, never during a drag or recomposition.
internal fun letterIndex(entries: List<Entry>, grid: Boolean, job: Job? = null): LetterIndex {
    job?.ensureActive()
    if (entries.isEmpty()) return LetterIndex(emptyList(),emptyList())
    val buckets by lazy(LazyThreadSafetyMode.NONE) {
        AlphabeticIndex<Unit>(Locale.SIMPLIFIED_CHINESE).addLabels(Locale.ENGLISH).buildImmutableIndex()
    }
    val collator = java.text.Collator.getInstance(Locale.SIMPLIFIED_CHINESE)
    // A..Z followed by #. Only the private buckets are ever sorted in place.
    val groups = Array(27) { ArrayList<Entry>() }
    entries.forEachIndexed { i,song ->
        if (i % 256 == 0) job?.ensureActive()
        val title = song.title.trimStart { !it.isLetterOrDigit() }
        val first = title.firstOrNull()?.uppercaseChar()
        val label = when {
            first == null || first.isDigit() -> '#'
            first in 'A'..'Z' -> first
            else -> buckets.getBucket(buckets.getBucketIndex(title))?.label?.uppercase()
                ?.singleOrNull()?.takeIf { it in 'A'..'Z' } ?: '#'
        }
        groups[if (label == '#') 26 else label - 'A'].add(song)
    }
    val sorted = ArrayList<Entry>(entries.size)
    val sections = ArrayList<Section>()
    var row = 0
    for ((slot,songs) in groups.withIndex()) {
        if (songs.isEmpty()) continue
        job?.ensureActive()
        val label = if (slot == 26) "#" else ('A' + slot).toString()
        sections.add(Section(label,sorted.size,songs.size,row))
        row += 1 + if (grid) (songs.size+1)/2 else songs.size
        if (songs.size < 128) {
            songs.sortWith { a,b -> collator.compare(a.title,b.title) }
            sorted.addAll(songs)
        } else {
            val keyed = Array(songs.size) { i ->
                if (i % 256 == 0) job?.ensureActive()
                val song = songs[i]
                collator.getCollationKey(song.title) to song
            }
            var comparisons = 0
            keyed.sortWith { a,b ->
                if (++comparisons % 2048 == 0) job?.ensureActive()
                a.first.compareTo(b.first)
            }
            job?.ensureActive()
            keyed.mapTo(sorted) { it.second }
        }
    }
    return LetterIndex(sorted,sections)
}

// Index just the visible snapshot while a larger library is loading or a local edit is pending.
// Do not reuse offsets from a previous list after a filter or a favorite changes.
@Composable internal fun rememberLetters(entries: List<Entry>, grid: Boolean = false): LetterIndex? {
    if (entries.size < 2) return null
    var index by remember(entries,grid) { mutableStateOf<LetterIndex?>(null) }
    LaunchedEffect(entries,grid) {
        index = withContext(Dispatchers.Default) { letterIndex(entries,grid,coroutineContext[Job]) }
    }
    return index
}

@Composable internal fun IndexedSongList(entries: List<Entry>, index: LetterIndex?,
                                         empty: String?, row: @Composable (Entry) -> Unit) {
    val state = rememberLazyListState()
    val groups = index?.groups.orEmpty()
    val rail = groups.size > 1
    val songs = index?.songs ?: entries
    Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(),state = state,
            contentPadding = PaddingValues(end = if (rail) 28.dp else 0.dp,bottom = 18.dp)) {
            if (songs.isEmpty() && empty != null) item { Text(empty,Modifier.padding(24.dp),color = Soft) }
            for (section in if (rail) groups else listOf(Section("",0,songs.size,0))) {
                if (rail) item("section-" + section.letter) {
                    Line(section.letter,16,Accent,true,Modifier.padding(start = 20.dp,top = 8.dp,bottom = 4.dp))
                }
                items(section.count,key = { "track-" + songs[section.start + it].id },contentType = { "track" }) {
                    row(songs[section.start + it])
                }
            }
        }
        if (rail) LetterRail(groups,state,0)
    }
}

@Composable internal fun BoxScope.LetterRail(sections: List<Section>, state: LazyListState, leading: Int) {
    if (sections.size < 2) return
    val touch = LocalHapticFeedback.current
    val labels = remember(sections) { sections.map { it.letter } }
    val current by remember(sections,state,leading) { derivedStateOf {
        sections.indexOfLast { it.row + leading <= state.firstVisibleItemIndex }.coerceAtLeast(0)
    } }
    var down by remember(sections) { mutableIntStateOf(-1) }
    var last by remember(sections) { mutableIntStateOf(0) }
    val focus = if (down >= 0) down else current
    val scale by animateFloatAsState(if (down >= 0) 1f else 0f, spring(.76f,500f),label = "触摸放大")
    val position by animateFloatAsState(focus.toFloat(),spring(.85f,1050f),label = "首字母滑动")
    val bubble by animateFloatAsState(last.toFloat(),spring(.78f,830f),label = "水滴跟随")
    fun jump(i: Int) {
        state.requestScrollToItem(sections[i].row + leading)
    }
    BoxWithConstraints(Modifier.align(Alignment.CenterEnd).padding(end = 2.dp,top = 6.dp,bottom = 6.dp)
        .width(104.dp).heightIn(max = (sections.size * 25).dp).fillMaxHeight()) {
        val cell = maxHeight / sections.size
        Box(Modifier.align(Alignment.CenterEnd).width(32.dp).fillMaxHeight()
            .semantics {
                contentDescription = "首字母索引"
                stateDescription = labels[focus]
                customActions = labels.mapIndexed { i,label -> CustomAccessibilityAction("跳到 $label") { jump(i); true } }
            }
            .pointerInput(sections,leading) {
                awaitEachGesture {
                    val first = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    fun select(change: PointerInputChange) {
                        val slot = (change.position.y * sections.size / size.height.coerceAtLeast(1))
                            .toInt().coerceIn(sections.indices)
                        change.consume()
                        if (slot != down) {
                            last = slot
                            down = slot
                            touch.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            jump(slot)
                        }
                    }
                    try {
                        select(first)
                        while (true) {
                            val pointer = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == first.id } ?: break
                            if (!pointer.pressed) break
                            select(pointer)
                        }
                    } finally { down = -1 }
                }
            }, contentAlignment = Alignment.Center) {
            Box(Modifier.width((21 + 7 * scale).dp).fillMaxHeight().glass(base = Panel.copy(.56f),light = .065f))
            Box(Modifier.align(Alignment.TopCenter).offset { IntOffset(0,(cell.toPx()*(position+.5f) - 10.dp.toPx()).roundToInt()) }
                .size(20.dp).graphicsLayer { scaleX = 1 + scale*.23f; scaleY = scaleX }
                .background(Accent,CircleShape))
            Column(Modifier.fillMaxSize().clearAndSetSemantics {}) {
                labels.forEachIndexed { i,label ->
                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Text(label, color = if (focus == i) CanvasColor else White.copy(.84f),
                            fontSize = minOf(11f,cell.value*.72f).sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    }
                }
            }
        }
        androidx.compose.animation.AnimatedVisibility(down >= 0,
            Modifier.offset { IntOffset(0, (cell.toPx()*(bubble+.5f) - 30.dp.toPx()).roundToInt()
                .coerceIn(0,(maxHeight.toPx() - 60.dp.toPx()).roundToInt().coerceAtLeast(0))) },
            enter = fadeIn(tween(85)) + scaleIn(spring(.68f,540f),.54f,TransformOrigin(1f,.5f)),
            exit = fadeOut(tween(160)) + scaleOut(tween(165),.6f,TransformOrigin(1f,.5f))) {
            val shape = RoundedCornerShape(30.dp,30.dp,10.dp,30.dp)
            Box(Modifier.size(60.dp).shadow(10.dp,shape).glass(shape,Panel.copy(.96f))
                .background(Brush.linearGradient(listOf(Accent.copy(.47f),Accent.copy(.13f)))),
                contentAlignment = Alignment.Center) {
                Text(labels[last],color = White,fontSize = 30.sp,fontWeight = FontWeight.Bold)
            }
        }
    }
}
