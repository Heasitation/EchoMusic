package app.echobay.music

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*

private fun String?.known() = this?.trim()?.takeUnless { it.isEmpty() || it == "未知" }

private val OutputInfo.resampling: String? get() = when {
    outputHz <= 0 -> null
    streamHz > 0 && decodedHz > 0 && streamHz == decodedHz && decodedHz == outputHz -> "未检测到"
    streamHz > 0 && (streamHz != outputHz || decodedHz > 0 && streamHz != decodedHz) ->
        conversion.substringAfter("有 · ")
    decodedHz > 0 && decodedHz != outputHz -> "${rate(decodedHz)} → ${rate(outputHz)}"
    streamHz == outputHz -> "输入输出同采样率"
    else -> null
}

@Composable internal fun QueueOutput(info: OutputInfo, sizeLabel: String = "未知", original: String? = null,
                                     quality: () -> Unit) {
    val input = info.stream.known() ?: original.known()
    val size = sizeLabel.known()
    val output = info.output.known()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
        .glass(RoundedCornerShape(18.dp), Accent.copy(.055f), .07f)
        .clickable(onClickLabel = "查看音频路径", onClick = quality)
        .padding(horizontal = 14.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.GraphicEq,null,Modifier.size(19.dp),tint = Accent)
            Line("输出参数",15,bold = true,modifier = Modifier.weight(1f).padding(start = 7.dp))
            (info.device.known() ?: info.engine.known())?.let { Line(it,13,Accent,modifier = Modifier.widthIn(max = 112.dp)) }
            Icon(Icons.Rounded.ChevronRight,null,Modifier.size(18.dp),tint = Soft)
        }
        if (output != null) Line(output,14,White)
        if (input != null && input != output) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (info.stream.isNotBlank()) info.streamGrade?.let {
                    QualityMark(it, Modifier.padding(end = 6.dp))
                }
                Line((if (info.stream.isBlank()) "原曲  " else "输入  ") + input,13,Soft)
            }
        }
        val change = info.resampling?.takeIf { '→' in it }
        if (size != null || change != null) Row(Modifier.fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            if (change != null) Line("重采样  $change",12,Accent,modifier = Modifier.weight(1f))
            if (size != null) Line(if (change == null) "原文件  $size" else size,12,Soft)
        }
    }
}

@Composable private fun Spec(label: String, value: String?) {
    val text = value.known() ?: return
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(label,Modifier.width(80.dp),color = Soft,fontSize = 13.sp,lineHeight = 20.sp)
        Text(text,Modifier.weight(1f),color = White,fontSize = 14.sp,lineHeight = 20.sp)
    }
}

@Composable private fun AudioGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 5.dp),verticalArrangement = Arrangement.spacedBy(9.dp)) {
        Line(title,14,Accent,true)
        content()
    }
}

@Composable internal fun AudioPath(info: OutputInfo, original: String?, sizeLabel: String = "未知",
                                   backLabel: String = "返回播放队列", back: () -> Unit) {
    val size = sizeLabel.known()
    val file = original.known()
    val stream = info.stream.known()
    val output = info.output.known()
    val device = listOfNotNull(info.device.known(),info.product.known()).distinct().joinToString(" · ")
    val hasSource = file != null || size != null
    val hasPlayback = stream != null || info.decoded.isNotBlank() || info.decoder.isNotBlank()
    val hasEngine = info.engine.isNotBlank() || info.fallback.isNotBlank() || info.buffer.isNotBlank() ||
        info.pcmBitrate.isNotBlank() || info.underruns != null || info.profileName.isNotBlank()
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        Row(Modifier.padding(bottom = 10.dp),verticalAlignment = Alignment.CenterVertically) {
            Glyph(Icons.AutoMirrored.Rounded.ArrowBack,backLabel,Accent,action = back)
            Line("音频路径",22,bold = true,modifier = Modifier.weight(1f))
        }
        Column(Modifier.weight(1f,fill = false).verticalScroll(rememberScrollState()).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(17.dp)) {
            if (output != null || device.isNotBlank() || info.resampling != null) {
                Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(20.dp),Accent.copy(.105f),.07f)
                    .padding(16.dp),verticalArrangement = Arrangement.spacedBy(9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically,horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val icon = when (info.device) {
                            "蓝牙" -> Icons.Rounded.BluetoothAudio
                            "有线耳机" -> Icons.Rounded.Headphones
                            "USB DAC" -> Icons.Rounded.Usb
                            "扬声器" -> Icons.Rounded.Speaker
                            else -> Icons.Rounded.GraphicEq
                        }
                        Icon(icon,null,Modifier.size(20.dp),tint = Accent)
                        Text(device.ifBlank { "Android 输出" },color = Accent,fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,lineHeight = 19.sp)
                    }
                    if (output != null) Text(output,color = White,fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,lineHeight = 24.sp)
                    Spec("重采样",info.resampling)
                }
            }
            if (hasSource) AudioGroup("原文件") {
                Spec("音频格式",file)
                Spec("文件大小",size)
            }
            if (hasPlayback) AudioGroup("播放与解码") {
                Spec("输入规格",info.streamGrade?.description)
                Spec("实际输入",stream)
                Spec("全景声路径",info.atmosPath)
                Spec("空间音频",info.spatial)
                if (info.streamBytes > 0 && fileSize(info.streamBytes) != size)
                    Spec("流大小",fileSize(info.streamBytes))
                Spec("解码输出",info.decoded)
                Spec("解码器",info.decoder)
            }
            if (hasEngine) AudioGroup("输出引擎") {
                Spec("生效引擎",info.engine)
                Spec("已回退",info.fallback)
                if (info.profileName.isNotBlank()) Spec("设备配置",info.profileName +
                    if (info.levelDb != 0) " · ${info.levelDb} dB" else "")
                Spec("PCM 数据率",info.pcmBitrate)
                Spec("缓冲区",info.buffer)
                info.underruns?.let { Spec("缓冲欠载","$it 次") }
            }
            if (!hasSource && !hasPlayback && !hasEngine && output == null && device.isBlank()) {
                Column(Modifier.fillMaxWidth().padding(vertical = 32.dp),horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Icon(Icons.Rounded.GraphicEq,null,Modifier.size(34.dp),tint = Accent)
                    Line("暂无音频参数",16,bold = true)
                    Line("播放后会显示可读取的音频信息",13,Soft)
                }
            }
            if (output != null || hasEngine) {
                HorizontalDivider(color = White.copy(.09f))
                Text(if (info.device == "蓝牙") "参数截至 Android 输出，不含蓝牙传输编码和耳机端处理。"
                    else "参数截至应用输出，系统混音和设备端处理可能改变采样率。",
                    color = Soft,fontSize = 12.sp,lineHeight = 18.sp,modifier = Modifier.padding(horizontal = 5.dp))
            }
        }
    }
}
