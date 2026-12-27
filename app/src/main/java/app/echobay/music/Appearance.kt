package app.echobay.music

import android.os.Build
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

internal data class Palette(val title: String, val accent: Color, val glow: Color, val night: Color, val sheet: Color) {
    val scheme = darkColorScheme(primary = accent, onPrimary = Color(0xFF13101C), background = night,
        surface = night, surfaceContainer = sheet, onSurface = White, onBackground = White,
        secondary = glow, secondaryContainer = accent.copy(.18f), onSecondaryContainer = accent)
}

internal val palettes = listOf(
    Palette("绯霞",Color(0xFFFF687E),Color(0xFF9974FE),Color(0xFF100E19),Color(0xFF221D2E)),
    Palette("湛蓝",Color(0xFF6AB7FF),Color(0xFF5F62FF),Color(0xFF070F1D),Color(0xFF142338)),
    Palette("青屿",Color(0xFF57E4C4),Color(0xFF359CCB),Color(0xFF061518),Color(0xFF112C30)),
    Palette("暮紫",Color(0xFFC8A3FF),Color(0xFFEC58B3),Color(0xFF130E22),Color(0xFF271B39)),
    Palette("琥珀",Color(0xFFFFBE73),Color(0xFFFF614C),Color(0xFF1A100E),Color(0xFF32211D)),
    Palette("月白",Color(0xFFD2E2EF),Color(0xFF859AB6),Color(0xFF0C1015),Color(0xFF1E252D))
)
internal fun paletteFor(index: Int) = palettes.getOrElse(index) { palettes.first() }

internal fun Modifier.aurora(colors: Palette) = drawWithCache {
    val glow = Brush.radialGradient(listOf(colors.glow.copy(.26f),Color.Transparent),
        Offset(size.width*.97f,size.height*.06f),size.width*.8f)
    val accent = Brush.radialGradient(listOf(colors.accent.copy(.21f),Color.Transparent),
        Offset(size.width*.1f,0f),size.width*.88f)
    val haze = Brush.verticalGradient(listOf(colors.night,colors.night,colors.sheet.copy(.64f)))
    onDrawBehind {
        drawRect(colors.night)
        drawRect(haze)
        drawRect(glow)
        drawRect(accent)
    }
}

@Composable internal fun ThemePicker(model: MusicModel) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp),verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Line("主题颜色",17,bold = true)
        palettes.chunked(3).forEach { group ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                group.forEach { colors ->
                    val active = colors == paletteFor(model.palette)
                    val shape = RoundedCornerShape(16.dp)
                    Box(Modifier.weight(1f).height(70.dp).clip(shape)
                        .background(Brush.linearGradient(listOf(colors.accent,colors.glow,colors.night)))
                        .background(Brush.verticalGradient(listOf(Color.Transparent,colors.night.copy(.77f))))
                        .border(if (active) 2.dp else .7.dp,if (active) White else White.copy(.16f),shape)
                        .clickable { model.setColors(palettes.indexOf(colors)) }.padding(10.dp)) {
                        if (active) Icon(Icons.Rounded.CheckCircle,"已选择",Modifier.size(19.dp).align(Alignment.TopEnd),tint = White)
                        Line(colors.title,14,bold = true,modifier = Modifier.align(Alignment.BottomStart))
                    }
                }
            }
        }
        NavigationLightSetting(model,androidx.compose.ui.platform.LocalView.current.isHardwareAccelerated)
    }
}

@Composable internal fun NavigationLightSetting(model: MusicModel, accelerated: Boolean) {
    val supported = Build.VERSION.SDK_INT >= 33 && accelerated
    val checked = supported && model.navigationLight
    val hint = when {
        Build.VERSION.SDK_INT < 33 -> "需要 Android 13 或更高版本，当前使用渐变效果。"
        !accelerated -> "当前窗口没有硬件加速，已使用渐变效果。"
        else -> "切换页面时，高光沿底部选中项移动。"
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .toggleable(value = checked,enabled = supported,role = Role.Switch,onValueChange = model::enableNavigationLight),
        verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Line("导航高光",16,bold = true)
            Text(hint,color = Soft,fontSize = 12.sp,lineHeight = 17.sp)
        }
        Switch(checked,onCheckedChange = null,enabled = supported)
    }
}
