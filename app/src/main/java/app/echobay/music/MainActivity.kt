package app.echobay.music

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.*
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Label
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import coil.compose.AsyncImage
import kotlin.math.*

val CanvasColor: Color @Composable get() = MaterialTheme.colorScheme.background
val Panel: Color @Composable get() = MaterialTheme.colorScheme.surfaceContainer
val Accent: Color @Composable get() = MaterialTheme.colorScheme.primary
val Soft = Color(0xFFBABAC9)
val White = Color.White
val theme get() = palettes.first().scheme
val Round = RoundedCornerShape(18.dp)

class MainActivity : ComponentActivity() {
    private val model by viewModels<MusicModel>()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val initial = savedInstanceState == null
        setContent {
            Box(Modifier.fillMaxSize()) {
                Tide(model)
                var visible by remember { mutableStateOf(initial) }
                val rise = remember { Animatable(0f) }
                LaunchedEffect(initial) {
                    if (initial) {
                        rise.animateTo(1f, tween(980))
                        visible = false
                    }
                }
                AnimatedVisibility(visible, exit = fadeOut(tween(350))) {
                    Box(Modifier.fillMaxSize().clickable(interactionSource = null, indication = null) { visible = false }) {
                        LaunchScene(rise.value)
                    }
                }
            }
        }
    }
}

@Composable fun Tide(model: MusicModel) {
    MaterialTheme(colorScheme = paletteFor(model.palette).scheme) {
        CompositionLocalProvider(LocalIndication provides TouchPulse) {
            PlayerSurface(model)
        }
    }
}

@Composable private fun PlayerSurface(model: MusicModel) {
        Surface(Modifier.fillMaxSize()) {
            val server = model.api
            if (server == null) Login(model) else key(server) {
                val lifecycle = LocalLifecycleOwner.current.lifecycle
                LaunchedEffect(server) { model.attach(); model.warmPages() }
                LaunchedEffect(lifecycle, server) {
                    lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                        model.revision++
                        model.monitor(server)
                    }
                }
                Box(Modifier.fillMaxSize()) {
                    val player = model.expanded && model.current != null
                    val adding = model.adding
                    Box(Modifier.fillMaxSize().activeLayer(!player && !adding)) {
                        CompositionLocalProvider(LocalLayerActive provides (!player && !adding)) { Browse(model) }
                    }
                    AnimatedVisibility(player,modifier = Modifier.zIndex(1f).activeLayer(player && !adding),
                        enter = slideInVertically(tween(320)) { it } + fadeIn(tween(155)),
                        exit = slideOutVertically(tween(260)) { it } + fadeOut(tween(195))) {
                        CompositionLocalProvider(LocalLayerActive provides (player && !adding)) {
                            model.current?.let { FullPlayer(model,it,active = player && !adding) }
                        }
                    }
                    BackHandler(adding) {
                        if (!model.signingIn) { model.adding = false; model.loginError = null }
                    }
                    AnimatedVisibility(adding,modifier = Modifier.zIndex(2f).activeLayer(adding),
                        enter = slideInHorizontally(tween(255)) { it / 5 } + fadeIn(tween(180)),
                        exit = slideOutHorizontally(tween(205)) { it / 5 } + fadeOut(tween(155))) {
                        Box(Modifier.fillMaxSize().background(CanvasColor)) { Login(model,adding = true) }
                    }
                }
            }
        }
}

@Composable fun Glyph(icon: ImageVector, label: String, color: Color = White, size: Int = 24,
                      action: () -> Unit) {
    PulseIconButton(onClick = action) { Icon(icon, label, tint = color, modifier = Modifier.size(size.dp)) }
}

@Composable fun Line(text: String, size: Int = 15, color: Color = White, bold: Boolean = false,
                     modifier: Modifier = Modifier) {
    Text(text, modifier, color, size.sp, fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable fun Cover(song: Entry, modifier: Modifier, corner: Int = 12, circular: Boolean = false, thumbnail: Boolean = false) {
    val shape = if (circular) CircleShape else RoundedCornerShape(corner.dp)
    Box(modifier.clip(shape).background(Brush.linearGradient(listOf(Color(0xFF773346), Color(0xFF302344),
        Color(0xFF202034)))), contentAlignment = Alignment.Center) {
        Icon(Icons.Rounded.MusicNote, null, Modifier.fillMaxSize(.44f), tint = White.copy(.28f))
        AlbumImage(song.artwork,thumbnail)
    }
}

@Composable fun TideArt(modifier: Modifier) {
    val ink = Accent
    val floor = CanvasColor
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val middle = Offset(w / 2, h * .5f)
        drawCircle(Brush.radialGradient(listOf(ink.copy(.26f), Color.Transparent), middle, h * .84f), h * .84f, middle)
        drawCircle(Brush.verticalGradient(listOf(Color(0xFFFFBF84), ink, Color(0xFFE32470)), 0f, h * .84f),
            h * .38f, middle)
        for (i in 0..15) {
            val path = Path()
            val progress = i / 15f
            for (j in 0..140) {
                val t = j / 140f
                val wave = sin(2 * PI * (t - progress * .28)) * .09 + sin(4 * PI * (t + .11)) * .067
                val y = h * (.51f + progress * .43f + wave.toFloat() * (1 - .6f * progress))
                if (j == 0) path.moveTo(0f, y) else path.lineTo(t * w, y)
            }
            if (i == 0) {
                val fill = Path().apply { addPath(path); lineTo(w, h); lineTo(0f, h); close() }
                drawPath(fill, floor)
            }
            drawPath(path, Brush.horizontalGradient(listOf(Color.Transparent, ink, Color(0xFFBE8CFF), Color.Transparent)),
                style = Stroke((1.35f - progress).dp.toPx()))
        }
    }
}

@Composable fun Login(model: MusicModel, adding: Boolean = model.adding) {
    var server by rememberSaveable { mutableStateOf(if (adding) "" else model.lastAddress) }
    var name by rememberSaveable { mutableStateOf("") }
    var alias by remember { mutableStateOf("") }
    var usePortal by rememberSaveable(server) { mutableStateOf(false) }
    val automaticPortal = knownPortal(if ("://" in server) server.trim() else "https://" + server.trim())
    var password by remember { mutableStateOf("") }
    var visible by remember { mutableStateOf(false) }
    val secure = !server.trim().startsWith("http://", true)
    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 28.dp), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center) {
        TideArt(Modifier.fillMaxWidth().height(156.dp))
        Text("潮音", fontSize = 36.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        Spacer(Modifier.height(6.dp))
        Text(if (adding) "添加 Emby 服务" else "连接你的 Emby 音乐库", color = Soft, fontSize = 15.sp)
        Spacer(Modifier.height(34.dp))
        Column(Modifier.widthIn(max = 480.dp).fillMaxWidth().glass(Round)) {
            val colors = TextFieldDefaults.colors(unfocusedContainerColor = Color.Transparent,
                focusedContainerColor = Color.Transparent, focusedIndicatorColor = Color.Transparent,
                unfocusedIndicatorColor = Color.Transparent, unfocusedLabelColor = Soft)
            TextField(server, { server = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("服务器地址（含端口）") }, placeholder = { Text("https://music.example.com:8920") },
                leadingIcon = { Icon(Icons.Rounded.Dns, null) }, colors = colors,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
            HorizontalDivider(Modifier.padding(start = 52.dp), color = White.copy(.09f))
            TextField(name, { name = it }, Modifier.fillMaxWidth(), singleLine = true, colors = colors,
                label = { Text("用户名") }, leadingIcon = { Icon(Icons.Rounded.PersonOutline, null) })
            HorizontalDivider(Modifier.padding(start = 52.dp), color = White.copy(.09f))
            TextField(password, { password = it }, Modifier.fillMaxWidth(), singleLine = true, colors = colors,
                label = { Text("密码") }, leadingIcon = { Icon(Icons.Rounded.Lock, null) },
                trailingIcon = { Glyph(if (visible) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                    if (visible) "隐藏密码" else "显示密码", Soft, 21) { visible = !visible } },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation())
            HorizontalDivider(Modifier.padding(start = 52.dp), color = White.copy(.09f))
            TextField(alias, { alias = it }, Modifier.fillMaxWidth(), singleLine = true, colors = colors,
                label = { Text("服务备注（选填）") }, placeholder = { Text("留空显示域名") },
                leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Label, null) })
        }
        Spacer(Modifier.height(18.dp))
        Row(Modifier.widthIn(max = 480.dp).fillMaxWidth(),verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = automaticPortal || usePortal, onCheckedChange = { usePortal = it },
                enabled = !automaticPortal && !model.signingIn)
            Text(if (automaticPortal) "已识别 CC Play 音乐目录" else "使用 CC Play 音乐目录（仅兼容服务）",fontSize = 14.sp)
        }
        if (!secure) Text("HTTP 会明文传输账号和密码，建议优先使用服务商的 HTTPS 地址。", color = Color(0xFFFFBA82), fontSize = 13.sp)
        model.loginError?.let { Text(it, color = Accent, fontSize = 14.sp, modifier = Modifier.padding(bottom = 12.dp)) }
        val press = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
        Button({ model.login(server, name, password, alias, usePortal) }, Modifier.widthIn(max = 480.dp).fillMaxWidth().height(54.dp).indication(press,TouchPulse),interactionSource = press,
            enabled = !model.signingIn && server.isNotBlank() && name.isNotBlank()) {
            if (model.signingIn) CircularProgressIndicator(Modifier.size(22.dp), color = White, strokeWidth = 2.dp)
            else Text("连接并登录", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
        }
        Spacer(Modifier.height(17.dp))
        if (adding) PulseTextButton({ model.adding = false; model.loginError = null }, enabled = !model.signingIn) { Text("返回当前服务") }
        if (!adding) PulseTextButton(openPhone(model) {},enabled = !model.signingIn) {
            Icon(Icons.Rounded.PhoneAndroid,null,Modifier.size(18.dp))
            Text("  打开本地音乐")
        }
    }
}

fun durationString(ms: Long): String {
    val sec = ms.coerceAtLeast(0) / 1000
    return "%d:%02d".format(sec / 60, sec % 60)
}
