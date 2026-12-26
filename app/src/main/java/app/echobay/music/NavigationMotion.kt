package app.echobay.music

import androidx.compose.animation.*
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
        Box(Modifier.activeLayer(frame == target)) { content(frame.page) }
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
    Layout(content = { Box(Modifier.fillMaxSize()) { content() } },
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
