package app.echobay.music

import androidx.activity.compose.BackHandler
import androidx.compose.material3.*
import androidx.compose.animation.*
import kotlinx.coroutines.launch
import androidx.compose.animation.core.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.*
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.*

// An outgoing layer is visual only, even while Compose retains it for the exit.
internal fun Modifier.activeLayer(active: Boolean) = if (active) this else
    clearAndSetSemantics {}.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() }
        }
    }

@Composable internal fun Modifier.disclosure(expanded: Boolean): Modifier {
    val angle by animateFloatAsState(if (expanded) 180f else 0f,tween(185),label = "展开菜单")
    return graphicsLayer { rotationZ = angle }
}

private data class Frame<T>(val page: T, val depth: Int)

// Render from the captured destination so an outgoing page never turns into a
// second copy of the incoming one. State changes within a page don't restart motion.
@Composable internal fun <T> PageTurn(page: T, depth: Int, modifier: Modifier = Modifier.fillMaxWidth(),
                                      resize: Boolean = false, content: @Composable (T) -> Unit) {
    val target = Frame(page,depth)
    AnimatedContent(target,modifier.clipToBounds(),contentAlignment = Alignment.TopStart,
        label = "页面层级",transitionSpec = {
            val direction = targetState.depth.compareTo(initialState.depth)
            val enter = fadeIn(tween(165,35)) + slideInHorizontally(tween(245,easing = LinearOutSlowInEasing)) {
                when (direction) { 1 -> it / 6; -1 -> -it / 12; else -> 0 }
            }
            val exit = fadeOut(tween(115)) + slideOutHorizontally(tween(185,easing = FastOutSlowInEasing)) {
                when (direction) { 1 -> -it / 12; -1 -> it / 6; else -> 0 }
            }
            (enter togetherWith exit).using(if (resize) SizeTransform { _,_ -> tween(230) } else null)
        }) { frame ->
        val active = LocalLayerActive.current && frame == target
        CompositionLocalProvider(LocalLayerActive provides active) {
            Box(Modifier.activeLayer(active)) { content(frame.page) }
        }
    }
}

// Keep the three roots measured. Only the visible root and the briefly
// departing one are placed. The layer reads animation values at draw time.
@Composable internal fun PreparedPage(visible: Boolean, direction: Int, content: @Composable () -> Unit) {
    val transition = updateTransition(visible,label = "底栏页面")
    val opacity = transition.animateFloat(transitionSpec = {
        if (targetState) tween(175,35) else tween(110)
    },label = "底栏淡入") { if (it) 1f else 0f }
    val shift = transition.animateFloat(transitionSpec = {
        tween(235,easing = LinearOutSlowInEasing)
    },label = "底栏移动") { if (it) 0f else 1f }
    val active = LocalLayerActive.current && visible
    Layout(content = { CompositionLocalProvider(LocalLayerActive provides active) {
        Box(Modifier.fillMaxSize()) { content() }
    } },
        modifier = Modifier.zIndex(if (visible) 1f else 0f).activeLayer(visible)) { children,constraints ->
        val child = children.single().measure(constraints)
        layout(child.width,child.height) {
            if (visible || transition.currentState) child.placeRelativeWithLayer(0,0) {
                alpha = opacity.value
                translationX = shift.value * direction * (if (visible) 26.dp else (-16).dp).toPx()
            }
        }
    }
}

internal val LocalLayerActive = compositionLocalOf { true }

@Composable internal fun LayerBack(enabled: Boolean = true, back: () -> Unit) {
    BackHandler(enabled && LocalLayerActive.current,back)
}

// One Material dialog per flow. Child pages handle back first. Only the root
// hides the sheet; a deliberate drag to dismiss still closes the whole flow.
@OptIn(ExperimentalMaterial3Api::class)
@Composable internal fun NavigationSheet(close: () -> Unit,
                                          content: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit) {
    if (!LocalLayerActive.current) return
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val latestClose by rememberUpdatedState(close)
    var closing by remember { mutableStateOf(false) }
    fun dismiss() {
        if (closing) return
        closing = true
        scope.launch {
            try {
                sheet.hide()
                if (!sheet.isVisible) latestClose()
            } finally { closing = false }
        }
    }
    ModalBottomSheet(close,containerColor = Panel,sheetState = sheet,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = false)) {
        BackHandler { dismiss() }
        content(::dismiss)
    }
}
