package app.echobay.music

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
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

@Composable private fun rememberAggregateEditor(model: MusicModel): () -> Unit {
    val profiles = model.profiles
    var edit by remember { mutableStateOf(false) }
    if (edit && profiles.saved.isNotEmpty()) {
        AggregateServices(profiles,model.api?.account?.mode == SourceMode.ALL && model.queue.isNotEmpty(),
            dismiss = { edit = false }, save = model::saveAggregate)
    }
    return { edit = true }
}

@OptIn(ExperimentalFoundationApi::class)
private fun Modifier.aggregateActions(edit: () -> Unit, open: () -> Unit) = combinedClickable(
    role = Role.Button, onLongClickLabel = "选择聚合服务", onLongClick = edit, onClick = open
)

@Composable internal fun ServiceButton(model: MusicModel, open: () -> Unit) {
    val account = model.api?.account ?: return
    if (account.mode == SourceMode.ALL) {
        Box(Modifier.size(48.dp).clip(CircleShape).aggregateActions(rememberAggregateEditor(model),open),
            contentAlignment = Alignment.Center) { ProviderIcon(account,"切换服务") }
    } else {
        PulseIconButton(open) { ProviderIcon(account,"切换服务") }
    }
}

@Composable internal fun SourcePicker(model: MusicModel, close: () -> Unit) {
    val local = openPhone(model,close)
    val profiles = model.profiles
    val members = profiles.aggregate
    val serviceCount = if (members.size == profiles.saved.size) "${members.size}" else "${members.size}/${profiles.saved.size}"
    val edit = rememberAggregateEditor(model)
    val stats = model.resources[model.phone.account.keyId]
    val totals = (members + if (model.phoneAllowed) listOf(model.phone.account) else emptyList())
        .map { model.resources[it.keyId] }
    val complete = members.isNotEmpty() && totals.all { it?.songs != null && it.albums != null }
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp).height(IntrinsicSize.Max),
        horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        for (mode in listOf(SourceMode.ALL, SourceMode.PHONE)) {
            if (mode == SourceMode.ALL && profiles.saved.isEmpty()) continue
            val active = model.api?.account?.mode == mode
            val all = mode == SourceMode.ALL
            val action = if (all) Modifier.aggregateActions(edit) {
                if (members.isEmpty()) edit()
                else { close(); model.selectMode(mode) }
            } else Modifier.clickable(role = Role.Button,onClick = local)
            Column(Modifier.weight(1f).fillMaxHeight().glass(Round, if (active) Accent.copy(.17f) else White.copy(.035f))
                .then(action).padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(mode.icon,null,Modifier.size(26.dp),tint = Accent)
                    Spacer(Modifier.weight(1f))
                    if (active) Icon(Icons.Rounded.CheckCircle,"当前服务",Modifier.size(19.dp),tint = Accent)
                }
                Spacer(Modifier.height(9.dp))
                Line(when {
                    !all -> "本地音乐"
                    members.size == profiles.saved.size -> "聚合 · 全部来源"
                    else -> "聚合 · 已选来源"
                },16,bold = true)
                Spacer(Modifier.height(3.dp))
                Line(when {
                    all && members.isEmpty() -> "点按选择服务"
                    all -> "$serviceCount 个服务" + if (model.phoneAllowed) " + 本地" else ""
                    !model.phoneAllowed -> "授权并扫描手机"
                    stats != null -> "手机音乐库"
                    else -> "系统音乐库"
                },12, Soft)
                Spacer(Modifier.height(4.dp))
                val caption = when {
                    all && complete -> "${totals.sumOf { it?.songs ?: 0L }} 首 · ${totals.sumOf { it?.albums ?: 0L }} 张专辑"
                    all -> "长按选择服务"
                    !model.phoneAllowed -> "仅访问音乐和音频"
                    stats == null -> "正在统计…"
                    else -> "${stats.songs ?: "—"} 首 · ${stats.albums ?: "—"} 张专辑"
                }
                Line(caption,11,if ((all && complete) || (!all && stats != null)) Accent else Soft)
                if (all && complete) Line("长按选择服务",11,Soft,modifier = Modifier.padding(top = 4.dp))
            }
        }
    }
}

@Composable internal fun AggregateServices(profiles: Profiles, hasQueue: Boolean, dismiss: () -> Unit,
                                           save: (Set<String>) -> Boolean) {
    val original = profiles.aggregate.map { it.keyId }.toSet()
    var selected by remember(profiles.saved.map { it.keyId },original) { mutableStateOf(original) }
    AlertDialog(onDismissRequest = dismiss,containerColor = Panel,
        title = {
            Column {
                Text("选择聚合服务")
                Text("已选 ${selected.size}/${profiles.saved.size} 个服务",color = Accent,fontSize = 14.sp,lineHeight = 20.sp)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("关闭后仍可单独进入该服务。",color = Soft,fontSize = 14.sp)
                if (hasQueue) Text("更改聚合范围会停止播放并清空当前聚合队列。",color = Soft,fontSize = 14.sp)
                Spacer(Modifier.height(8.dp))
                profiles.saved.forEach { account ->
                    val id = account.keyId
                    val checked = id in selected
                    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .toggleable(checked,role = Role.Switch) { selected = if (it) selected + id else selected - id },
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(profiles.label(account),Modifier.weight(1f).padding(end = 12.dp,top = 6.dp,bottom = 6.dp),
                            color = White,fontSize = 16.sp)
                        Switch(checked,onCheckedChange = null)
                    }
                }
                if (selected.isEmpty()) Text("请至少选择一个服务",color = Accent)
            }
        },
        dismissButton = { PulseTextButton(dismiss) { Text("取消") } },
        confirmButton = {
            PulseTextButton({ if (save(selected)) dismiss() },enabled = selected.isNotEmpty()) { Text("完成") }
        })
}
