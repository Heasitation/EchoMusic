package app.echobay.music

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import android.os.Build
import android.graphics.RuntimeShader
import androidx.annotation.RequiresApi
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import kotlin.math.*
import kotlin.random.Random

fun Modifier.glass(shape: Shape = CircleShape, base: Color = Color(0xB5272532), light: Float = .13f) =
    clip(shape).background(base)
        .background(Brush.linearGradient(listOf(White.copy(light), White.copy(.015f), White.copy(.055f))))
        .border(.8.dp, Brush.linearGradient(listOf(White.copy(.34f), White.copy(.04f), White.copy(.17f))), shape)

@Composable fun GlassNav(tab: Int, navigationLight: Boolean = true, change: (Int) -> Unit) {
    val haptic = LocalHapticFeedback.current
    val accelerated = androidx.compose.ui.platform.LocalView.current.isHardwareAccelerated
    val position by animateFloatAsState(tab.toFloat(), spring(.72f, 360f), label = "导航滑动")
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 15.dp, vertical = 7.dp)
        .height(62.dp).glass(base = Panel.copy(.94f)).padding(5.dp)) {
        val cell = maxWidth / tabs.size
        Box(Modifier.offset { IntOffset((cell.toPx() * position).roundToInt(), 0) }.width(cell).fillMaxHeight()
            .graphicsLayer {
                val stretch = abs(tab - position).coerceAtMost(1f)
                scaleX = 1f + stretch * .14f
                scaleY = 1f - stretch * .2f
            }.glass(base = Accent.copy(.34f), light = .17f)
            .then(if (navigationLight && accelerated && Build.VERSION.SDK_INT >= 33) Modifier.lens { position - tab } else Modifier))
        // Preserve the full label on narrow displays with enlarged text.
        val showIcons = cell >= 32.dp + with(LocalDensity.current) { 39.sp.toDp() }
        Row(Modifier.fillMaxSize().selectableGroup()) {
            tabs.forEachIndexed { index, (label, icon) ->
                val ink = if (index == tab) White else Soft
                Row(Modifier.weight(1f).fillMaxHeight().clip(CircleShape).selectable(index == tab,role = Role.Tab) {
                    if (tab != index) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    change(index)
                }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.Center) {
                    if (showIcons) {
                        Icon(icon, null, Modifier.size(21.dp), tint = ink)
                        Spacer(Modifier.width(5.dp))
                    }
                    Line(label, 13, ink, index == tab)
                }
            }
        }
    }
}

// Landscape geometry is drawn at the device's own pixel resolution, including QHD+ panels.
@Composable fun Sunrise(modifier: Modifier = Modifier, phase: Float = 1f) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val unit = min(w, h)
        val rng = Random(413)
        val sky = Brush.verticalGradient(0f to Color(0xFF211C48), .25f to Color(0xFF733865),
            .46f to Color(0xFFE96978), .58f to Color(0xFFFFB47D), .8f to Color(0xFF452659), 1f to Color(0xFF120F28))
        drawRect(sky)
        val center = Offset(w * .56f, h * (.506f - .053f * phase))
        val radius = unit * .213f
        drawCircle(Brush.radialGradient(listOf(Color(0xAAFF955E), Color.Transparent), center, radius * 2.55f),
            radius * 2.55f, center)
        repeat(115) {
            drawCircle(White.copy(.12f + rng.nextFloat() * .5f), unit * (.0005f + .0013f * rng.nextFloat()),
                Offset(w*rng.nextFloat(), h*rng.nextFloat()*.39f))
        }
        drawCircle(Brush.verticalGradient(listOf(Color(0xFFFFE6AA),Color(0xFFFFAD74)),
            center.y-radius, center.y+radius), radius, center)
        val colors = listOf(0xFFAD4A69,0xFF863D63,0xFF693360,0xFF502959,0xFF392054,0xFF251944,0xFF18122C)
        for (layer in colors.indices) {
            val path = Path()
            path.moveTo(0f, h)
            for (i in 0..180) {
                val x = i / 180f
                val wave = sin(x * 5.8f + layer*.65f + phase*.23f) * .046f +
                    sin(x*11.3f + layer*.50f + .52f)*.016f
                path.lineTo(x*w, (0.52f + layer*.048f + wave)*h)
            }
            path.lineTo(w,h)
            path.close()
            drawPath(path, Brush.verticalGradient(listOf(Color(colors[layer]),Color(0xFF100F23)),
                startY = h*(.46f + layer*.048f), endY = h * (1.04f + layer*.015f)))
        }
        repeat(14) { j ->
            val path = Path()
            for (i in 0..180) {
                val x = i/180f
                val y = h*(.72f + .008f*j + sin(6.1f*x+.08f*j+phase)*.056f + .014f*sin(x*12f))
                if (i == 0) path.moveTo(0f,y) else path.lineTo(w*x,y)
            }
            drawPath(path, Brush.horizontalGradient(listOf(Color.Transparent,Color(0x66F97892),Color(0x559671FF),
                Color.Transparent)), alpha = 1f - j/16f, style = Stroke(unit * .00165f))
        }
    }
}

@Composable fun LaunchScene(progress: Float = 1f) {
    Box(Modifier.fillMaxSize().background(CanvasColor)) {
        Sunrise(Modifier.fillMaxSize(), progress)
        Column(Modifier.align(Alignment.TopCenter).fillMaxHeight(.43f),
            verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("潮音", color = White, fontSize = 44.sp, letterSpacing = 5.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(8.dp))
            Text("E C H O B A Y", color = White.copy(.76f), fontSize = 12.sp, letterSpacing = 3.sp)
        }
    }
}

// A pill-shaped distance field makes the edge catch light as the selection travels.
@RequiresApi(33)
private fun Modifier.lens(distance: () -> Float): Modifier = drawWithCache {
    val shader = runCatching {
        RuntimeShader("""
            uniform float2 dims;
            uniform float tilt;
            half4 main(float2 pixel) {
                float2 p = pixel - dims * 0.5;
                float r = dims.y * 0.5;
                float2 v = float2(p.x - clamp(p.x, -dims.x*0.5+r, dims.x*0.5-r), p.y);
                float edge = clamp(length(v)/r, 0.0, 1.0);
                float light = clamp(-v.y/r - p.x/dims.x*0.45 + tilt*0.23, 0.0, 1.0);
                float shine = pow(edge, 10.0) * (0.1 + 0.4 * light);
                float gleam = max(0.0, 1.0 - abs(p.x/dims.x - tilt*0.35)) * 0.06;
                float a = shine + gleam;
                return half4(a, a*0.88, a*0.98, a);
            }
        """).apply { setFloatUniform("dims", size.width, size.height) }
    }.getOrNull()
    val brush = shader?.let { ShaderBrush(it) }
    onDrawWithContent {
        if (brush != null && drawContext.canvas.nativeCanvas.isHardwareAccelerated) {
            shader.setFloatUniform("tilt", distance().coerceIn(-1f,1f))
            drawRect(brush)
        }
        drawContent()
    }
}
