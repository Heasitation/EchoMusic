package app.echobay.music

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*

@Composable internal fun openPhone(model: MusicModel, close: () -> Unit): () -> Unit {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) { close(); model.selectMode(SourceMode.PHONE) }
        else model.toast("未读取本地音乐，可在系统设置中允许音乐和音频权限")
    }
    return {
        if (context.canReadSongs()) { close(); model.selectMode(SourceMode.PHONE) }
        else launcher.launch(audioPermission)
    }
}

internal val SourceMode.icon get() = if (this == SourceMode.ALL) Icons.Rounded.Layers else Icons.Rounded.PhoneAndroid

@Composable internal fun SourcePicker(model: MusicModel, close: () -> Unit) {
    val local = openPhone(model,close)
    val stats = model.resources[model.phone.account.keyId]
    val totals = (model.profiles.saved + if (model.phoneAllowed) listOf(model.phone.account) else emptyList())
        .map { model.resources[it.keyId] }
    val complete = totals.all { it?.songs != null && it.albums != null }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp).height(IntrinsicSize.Max),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        for (mode in listOf(SourceMode.ALL, SourceMode.PHONE)) {
            if (mode == SourceMode.ALL && model.profiles.saved.isEmpty()) continue
            val active = model.api?.account?.mode == mode
            val all = mode == SourceMode.ALL
            Column(Modifier.weight(1f).fillMaxHeight().glass(Round, if (active) Accent.copy(.17f) else White.copy(.035f))
                .clickable { if (all) { close(); model.selectMode(mode) } else local() }.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(mode.icon,null,Modifier.size(26.dp),tint = Accent)
                    Spacer(Modifier.weight(1f))
                    if (active) Icon(Icons.Rounded.CheckCircle,"当前服务",Modifier.size(19.dp),tint = Accent)
                }
                Spacer(Modifier.height(9.dp))
                Line(if (all) "聚合 · 全部来源" else "本地音乐",16,bold = true)
                Spacer(Modifier.height(3.dp))
                Line(when {
                    all -> "${model.profiles.saved.size} 个服务" + if (model.phoneAllowed) " + 本地" else ""
                    !model.phoneAllowed -> "授权并扫描手机"
                    stats != null -> "手机音乐库"
                    else -> "系统音乐库"
                },12, Soft)
                Spacer(Modifier.height(4.dp))
                val caption = when {
                    all && complete -> "${totals.sumOf { it?.songs ?: 0L }} 首 · ${totals.sumOf { it?.albums ?: 0L }} 张专辑"
                    all -> "汇总歌曲与专辑"
                    !model.phoneAllowed -> "仅访问音乐和音频"
                    stats == null -> "正在统计…"
                    else -> "${stats.songs ?: "—"} 首 · ${stats.albums ?: "—"} 张专辑"
                }
                Line(caption,11,if ((all && complete) || (!all && stats != null)) Accent else Soft)
            }
        }
    }
}
