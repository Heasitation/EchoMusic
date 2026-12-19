package app.echobay.music

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.node.*
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlin.math.*

// Compose creates this node only when an interaction happens. The animation
// invalidates drawing, leaving layout, scrolling and hit targets untouched.
internal object TouchPulse : IndicationNodeFactory {
    override fun create(interactionSource: InteractionSource): Modifier.Node = PulseNode(interactionSource)
    override fun equals(other: Any?) = this === other
    override fun hashCode() = 71
}

private class PulseNode(private val source: InteractionSource) : Modifier.Node(), DrawModifierNode {
    private val pressure = Animatable(0f)
    private var origin = Offset.Zero
    override fun onAttach() {
        coroutineScope.launch {
            source.interactions.collectLatest { event ->
                when (event) {
                    is PressInteraction.Press -> {
                        origin = event.pressPosition
                        pressure.animateTo(1f,tween(85))
                    }
                    is PressInteraction.Release -> {
                        if (pressure.value < .65f) pressure.snapTo(.65f)
                        pressure.animateTo(0f,spring(.52f,430f))
                    }
                    is PressInteraction.Cancel -> pressure.animateTo(0f,tween(105))
                }
            }
        }
    }
    override fun ContentDrawScope.draw() {
        val t = pressure.value
        if (t == 0f) { drawContent(); return }
        val strength = if (size.width < 90.dp.toPx()) .12f else .036f
        scale(1f - strength * t) {
            this@draw.drawContent()
            if (t > 0f) {
                val point = if (origin.isSpecified) origin else center
                val radius = min(size.maxDimension,118.dp.toPx()) * (1.1f-.26f*t)
                if (radius > 0f) drawRect(Brush.radialGradient(
                    listOf(Color.White.copy(alpha = .18f*t), Color.Transparent),point,radius))
            }
        }
    }
}

@Composable internal fun PulseIconButton(onClick: () -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val press = remember { MutableInteractionSource() }
    IconButton(onClick,modifier.clip(CircleShape).indication(press,TouchPulse),interactionSource = press,content = content)
}

@Composable internal fun PulseTextButton(onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true,
                                         content: @Composable RowScope.() -> Unit) {
    val press = remember { MutableInteractionSource() }
    TextButton(onClick,modifier.clip(CircleShape).indication(press,TouchPulse),enabled = enabled,
        interactionSource = press,content = content)
}

@Composable internal fun PlayingBars(moving: Boolean, modifier: Modifier, ink: Color = Accent) {
    val time = if (moving) rememberInfiniteTransition(label = "正在播放").animateFloat(
        0f,2f*PI.toFloat(),infiniteRepeatable(tween(2100,easing = LinearEasing)),label = "律动") else null
    Canvas(modifier.semantics { contentDescription = if (moving) "正在播放" else "当前曲目" }) {
        val width = size.width/6f
        val phase = time?.value
        for (index in 0..3) {
            val fraction = if (phase == null) .22f else .56f +
                .26f*sin(phase*(index%3+2)+index*1.62f) + .16f*sin(phase*5-index*2f)
            val h = max(width,size.height*fraction)
            drawRoundRect(ink,Offset(index*(size.width-width)/3f,(size.height-h)/2f),
                Size(width,h),CornerRadius(width/2f))
        }
    }
}

@Composable internal fun PlayToggle(playing: Boolean, mini: Boolean, action: () -> Unit) {
    val progress = animateFloatAsState(if (playing) 1f else 0f,tween(225,easing = FastOutSlowInEasing),label = "播放暂停")
    val label = if (playing) "暂停" else "播放"
    Box(Modifier.size(if (mini) 48.dp else 72.dp).clip(CircleShape)
        .clickable(role = Role.Button,onClick = action).semantics { contentDescription = label },
        contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(if (mini) 26.dp else 46.dp)) {
            val p = progress.value
            val d = size.minDimension
            // The two rounded stems rise out of the centre as the play mark folds.
            if (p < 1f) scale(1f - .5f*p) {
                val arrow = Path().apply {
                    moveTo(.22f*d,.14f*d)
                    quadraticTo(.22f*d,.035f*d,.33f*d,.092f*d)
                    lineTo(.916f*d,.425f*d)
                    quadraticTo(1.025f*d,.50f*d,.916f*d,.575f*d)
                    lineTo(.33f*d,.908f*d)
                    quadraticTo(.22f*d,.965f*d,.22f*d,.86f*d)
                    close()
                }
                drawPath(arrow,White,alpha = (1f-1.35f*p).coerceAtLeast(0f))
            }
            if (p > 0f) {
                val w = d*.235f
                val h = d*(.32f+.55f*p)
                for (side in listOf(-1,1)) {
                    val x = center.x + side*d*(.095f+.11f*p)
                    drawRoundRect(White,Offset(x-w/2,center.y-h/2),Size(w,h),CornerRadius(w*.39f),alpha = p)
                }
            }
        }
    }
}

@Composable internal fun Modifier.trackSwipe(model: MusicModel, id: String): Modifier {
    if (!model.swipeTracks) return this
    var distance by remember(id) { mutableFloatStateOf(0f) }
    val slide = animateFloatAsState(distance,spring(.80f,650f),label = "切歌回弹")
    return graphicsLayer { translationX = slide.value * .42f }
        .pointerInput(id) {
            val threshold = min(52.dp.toPx(),size.width*.32f).coerceAtLeast(30.dp.toPx())
            detectHorizontalDragGestures(
                onDragCancel = { distance = 0f },
                onDragEnd = {
                    val delta = distance
                    distance = 0f
                    if (abs(delta) >= threshold) model.skipTrack(forward = delta < 0f)
                }
            ) { change, delta ->
                change.consume()
                distance = (distance+delta).coerceIn(-threshold*1.6f,threshold*1.6f)
            }
        }
}

// Keep premeasured lists mounted. Only animate their graphics layer, never the list layout.
@Composable internal fun Modifier.destinationMotion(tab: Int, depth: Int): Modifier {
    val position = tab * 1000 + depth
    val last = remember { intArrayOf(position) }
    val direction = remember(position) { position.compareTo(last[0]) }
    SideEffect { last[0] = position }
    val progress = remember(position) { Animatable(if (direction == 0) 1f else 0f) }
    LaunchedEffect(progress) {
        if (direction != 0) progress.animateTo(1f,tween(245,easing = LinearOutSlowInEasing))
    }
    return graphicsLayer {
        val remaining = 1f - progress.value
        translationX = direction * 24.dp.toPx() * remaining
        alpha = 1f - .48f * remaining
        scaleX = 1f - .014f * remaining
        scaleY = scaleX
    }
}
