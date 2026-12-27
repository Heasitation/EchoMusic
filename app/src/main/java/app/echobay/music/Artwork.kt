package app.echobay.music

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.drawable.BitmapDrawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.ImageRequest
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import okhttp3.Request
import java.util.concurrent.TimeUnit

internal const val COVER_THUMB_PX = 192

class Artwork(private val app: TideApp) {
    val blurred = mutableStateMapOf<String,ImageBitmap>()
    private val order = ArrayDeque<String>()
    private val loading = mutableMapOf<String,Job>()
    private val permits = Semaphore(3)
    private val icons = android.util.LruCache<String,ImageBitmap>(20)
    private val http = Network.base.newBuilder().callTimeout(3,TimeUnit.SECONDS).build()

    fun clear() {
        val jobs = loading.values.toList()
        loading.clear()
        jobs.forEach { it.cancel() }
        blurred.clear()
        order.clear()
    }

    fun request(url: String, thumbnail: Boolean = false): ImageRequest {
        val key = (app.api?.account?.keyId.orEmpty() + "|" + url)
        return ImageRequest.Builder(app).data(url).allowHardware(false)
            .diskCacheKey(key).memoryCacheKey(if (thumbnail) "thumb|$key" else key)
            .size(if (thumbnail) COVER_THUMB_PX else 820).build()
    }

    fun warm(url: String?, bitmap: Bitmap? = null) {
        if (url == null || blurred.containsKey(url) || loading.containsKey(url)) return
        val job = app.work.launch(start = CoroutineStart.LAZY) {
            try {
                if (bitmap == null) app.awaitPlaybackHeadroom()
                permits.withPermit {
                    val cover = bitmap ?: (app.imageLoader.execute(request(url)).drawable as? BitmapDrawable)?.bitmap
                    if (cover != null) {
                        val ready = withContext(Dispatchers.Default) { blur(cover) }
                        if (order.size >= 36) blurred.remove(order.removeFirst())
                        order.addLast(url)
                        blurred[url] = ready
                    }
                }
            } finally { if (loading[url] === coroutineContext[Job]) loading.remove(url) }
        }
        loading[url] = job
        job.start()
    }

    // Repeated small box filters keep the same backdrop across supported Android versions.
    private fun blur(source: Bitmap): ImageBitmap {
        val n = 48
        val small = Bitmap.createScaledBitmap(source,n,n,true)
        var pixels = IntArray(n*n)
        small.getPixels(pixels,0,n,0,0,n,n)
        repeat(3) {
            val input = pixels
            pixels = IntArray(n*n) { i ->
                var r = 0; var g = 0; var b = 0
                for (dy in -5..5) for (dx in -5..5) {
                    val c = input[(i/n+dy).coerceIn(0,n-1)*n + (i%n+dx).coerceIn(0,n-1)]
                    r += c shr 16 and 255
                    g += c shr 8 and 255
                    b += c and 255
                }
                android.graphics.Color.rgb(r/121,g/121,b/121)
            }
        }
        return Bitmap.createBitmap(pixels,n,n,Bitmap.Config.ARGB_8888).asImageBitmap()
    }

    fun icon(base: String) = icons.get(base)
    private val missing = mutableMapOf<String, Long>()
    suspend fun loadIcon(base: String): ImageBitmap? {
        icons.get(base)?.let { return it }
        if ((missing[base] ?: 0) > System.currentTimeMillis()) return null
        for (name in listOf("apple-touch-icon.png","favicon.ico","web/favicon.png")) {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    http.newCall(Request.Builder().url("$base/$name").build()).execute().use {
                        val body = it.body ?: return@use null
                        if (!it.isSuccessful || body.contentLength() > 512000 || body.source().request(512001)) return@use null
                        val bytes = body.bytes()
                        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        BitmapFactory.decodeByteArray(bytes,0,bytes.size,opts)
                        if (opts.outWidth !in 12..1024 || opts.outHeight !in 12..1024) return@use null
                        BitmapFactory.decodeByteArray(bytes,0,bytes.size)?.asImageBitmap()
                    }
                }.getOrNull()
            }
            if (result != null) {
                icons.put(base,result)
                return result
            }
        }
        missing[base] = System.currentTimeMillis() + 3600_000L
        return null
    }
}

@Composable fun ProviderIcon(account: Account, label: String? = null) {
    if (account.mode != SourceMode.SERVER) {
        androidx.compose.material3.Icon(account.mode.icon, label, Modifier.size(28.dp), tint = Accent)
        return
    }
    val art = (LocalContext.current.applicationContext as TideApp).art
    val base = account.endpoint
    var icon by remember(base) { mutableStateOf(art.icon(base)) }
    LaunchedEffect(base) { icon = art.loadIcon(base) }
    val modifier = Modifier.size(32.dp).clip(CircleShape)
    icon?.let { Image(it, label, modifier) } ?: Image(painterResource(R.drawable.emby), label, modifier)
}

// produceState restarts its producer on a key change but retains the previous
// value. Reset the state itself before a reused row can submit another request.
@Composable internal fun thumbnailReady(app: TideApp, owner: Emby?, url: String): Boolean =
    key(owner,url) {
        produceState(false) {
            delay(60)
            app.awaitPlaybackHeadroom()
            value = true
        }.value
    }

@Composable fun AlbumImage(url: String?, thumbnail: Boolean = false) {
    if (url == null) return
    val app = LocalContext.current.applicationContext as TideApp
    val owner = app.api
    if (thumbnail && !thumbnailReady(app,owner,url)) return
    val request = remember(owner,url,thumbnail) { app.art.request(url,thumbnail) }
    AsyncImage(request,null,Modifier.fillMaxSize(),contentScale = ContentScale.Crop,
        onSuccess = { state ->
            if (!thumbnail && app.api === owner) (state.result.drawable as? BitmapDrawable)?.let { app.art.warm(url,it.bitmap) }
        })
}
