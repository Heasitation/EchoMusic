package app.echobay.music

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.*
import android.graphics.*
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.view.View
import android.widget.RemoteViews
import androidx.compose.ui.graphics.toArgb
import androidx.media3.common.Player
import coil.imageLoader
import kotlinx.coroutines.*
import kotlin.math.max

private val Context.tide get() = applicationContext as TideApp

abstract class MusicWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = redraw(context)
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager,
                                           id: Int, options: Bundle) = redraw(context)
    override fun onDisabled(context: Context) = redraw(context)

    private fun redraw(context: Context) {
        val app = context.tide
        val result = goAsync()
        app.work.launch {
            try { withTimeoutOrNull(7500) { app.widgets.refresh().join() } }
            finally { result?.finish() }
        }
    }
}

class StripWidget : MusicWidget()
class SquareWidget : MusicWidget()
class QueueWidget : MusicWidget()
class LyricWidget : MusicWidget()

class WidgetCommand : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = PlaybackAction.from(intent.action) ?: return
        val result = goAsync()
        val app = context.tide
        app.work.launch {
            try {
                if (!app.controls.execute(action)) app.actionFailed(action)
            } finally {
                app.widgets.refresh()
                result?.finish()
            }
        }
    }
}

internal data class WidgetTrack(
    val song: Entry?, val playing: Boolean = false, val previous: Boolean = false,
    val next: String? = null, val shuffle: Boolean = false, val live: Boolean = false
)

internal fun Player.widgetTrack(): WidgetTrack {
    val next = nextMediaItemIndex.takeIf { it in 0 until mediaItemCount }
    return WidgetTrack(currentMediaItem?.entry(),wantsPlayback,hasPreviousMediaItem(),
        next?.let { getMediaItemAt(it).mediaMetadata.title?.toString().orEmpty() },shuffleModeEnabled,true)
}


internal class MusicWidgets(private val app: TideApp) {
    private val manager by lazy { AppWidgetManager.getInstance(app) }
    private val providers = mapOf(StripWidget::class.java to R.layout.widget_strip,
        SquareWidget::class.java to R.layout.widget_square,QueueWidget::class.java to R.layout.widget_large,
        LyricWidget::class.java to R.layout.widget_lyrics)
    private var update: Job? = null
    private var coverKey: Pair<String,String>? = null
    private var cover: Bitmap? = null
    private val open by lazy {
        PendingIntent.getActivity(app,11,Intent(app,MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }
    private fun command(action: PlaybackAction) = PendingIntent.getBroadcast(app,0,
        Intent(app,WidgetCommand::class.java).setAction(action.id),PendingIntent.FLAG_IMMUTABLE)

    var lyricPresenceChanged: (() -> Unit)? = null
    private var lyricIds = intArrayOf()
    val hasLyrics get() = lyricIds.isNotEmpty()
    private var line: DesktopLine? = null
    private var lyricSong: Entry? = null

    fun showLyrics(value: DesktopLine?) {
        if (line == value) return
        line = value
        if (!hasLyrics) return
        // Avoid resending artwork and PendingIntents at every line change.
        val patch = RemoteViews(app.packageName,R.layout.widget_lyrics)
        lyricText(patch,lyricSong,value)
        manager.partiallyUpdateAppWidget(lyricIds,patch)
    }

    private fun lyricText(views: RemoteViews,song: Entry?,value: DesktopLine?) {
        views.setTextViewText(R.id.widget_info,if (value == null) "潮音 · 同步歌词"
            else listOfNotNull(song?.title,song?.artist).filter { it.isNotBlank() }.joinToString(" · "))
        views.setTextViewText(R.id.widget_current_line,value?.text ?: song?.title ?: "打开潮音")
        views.setTextViewText(R.id.widget_next_line,if (value == null) song?.artist.orEmpty() else value.following.orEmpty())
    }

    fun refresh(): Job {
        update?.cancel()
        val next = app.work.launch {
            delay(60) // Collapse Media3 timeline/state events into one launcher update.
            val targets = providers.flatMap { (provider,layout) ->
                manager.getAppWidgetIds(ComponentName(app,provider)).map { id -> id to layout }
            }
            val before = hasLyrics
            lyricIds = targets.filter { it.second == R.layout.widget_lyrics }.map { it.first }.toIntArray()
            if (before != hasLyrics) lyricPresenceChanged?.invoke()
            if (targets.isEmpty()) {
                cover = null
                coverKey = null
                lyricSong = null
                return@launch
            }
            val api = app.playbackApi
            val live = app.controls.player?.takeIf { api != null && it.currentMediaItem != null }
            val state = live?.widgetTrack() ?: run {
                val saved = api?.let { app.library.read(it.account.keyId,resumeQuery) }
                WidgetTrack(saved?.items?.getOrNull(saved.cursor))
            }
            lyricSong = state.song.takeIf { hasLyrics }
            val key = state.song?.artwork?.let { api?.account?.keyId?.to(it) }
            if (key != coverKey) {
                cover = null
                coverKey = key
            }
            fun publish() {
                if (api !== app.playbackApi) return
                for ((id,layout) in targets) {
                    val opts = manager.getAppWidgetOptions(id)
                    val width = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH,
                        if (layout == R.layout.widget_square) 144 else 290)
                    val height = opts.getInt(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT,
                        if (layout == R.layout.widget_strip) 64 else 156)
                    val view = render(layout,state,cover,width,height)
                    try { manager.updateAppWidget(id,view) }
                    catch (_: IllegalArgumentException) {
                        // Some launchers enforce a smaller bitmap budget.
                        manager.updateAppWidget(id,render(layout,state,null,width,height))
                    }
                }
            }
            publish()
            if (key != null && cover == null && targets.any { it.second != R.layout.widget_lyrics }) {
                val result = app.imageLoader.execute(app.art.request(key.second))
                ensureActive()
                if (key != coverKey || api !== app.playbackApi) return@launch
                cover = (result.drawable as? BitmapDrawable)?.bitmap ?: return@launch
                publish()
            }
        }
        update = next
        return next
    }

    internal fun render(layout: Int, state: WidgetTrack, art: Bitmap?, width: Int, height: Int): RemoteViews {
        val palette = paletteFor(app.prefs.getInt("colors",0))
        val tint = palette.accent.toArgb()
        val large = layout == R.layout.widget_large
        val square = layout == R.layout.widget_square
        val song = state.song
        val v = RemoteViews(app.packageName,layout)
        v.setImageViewBitmap(R.id.widget_backdrop,background(palette,if (square) art else null,width,height))
        v.setOnClickPendingIntent(android.R.id.background,open)
        v.setOnClickPendingIntent(R.id.widget_info,open)
        val lyrics = layout == R.layout.widget_lyrics
        if (lyrics) {
            lyricText(v,song,line)
        } else {
            v.setTextViewText(R.id.widget_title,song?.title?.ifBlank { "未知歌曲" } ?: "潮音")
            v.setTextViewText(R.id.widget_artist,when {
                song == null -> "打开音乐库"
                !state.live -> "上次播放"
                else -> song.artist.ifBlank { song.album }
            })
            if (!square) {
                if (art == null) v.setImageViewResource(R.id.widget_cover,R.drawable.ic_tide)
                else v.setImageViewBitmap(R.id.widget_cover,cropCover(art))
                v.setOnClickPendingIntent(R.id.widget_cover,open)
            }
        }
        fun button(id: Int, action: PlaybackAction, enabled: Boolean = true) {
            v.setBoolean(id,"setEnabled",enabled)
            v.setInt(id,"setImageAlpha",if (enabled) 255 else 74)
            v.setOnClickPendingIntent(id,if (enabled) command(action) else null)
        }
        if (!lyrics) button(R.id.widget_previous,PlaybackAction.PREVIOUS,state.previous)
        button(R.id.widget_next,PlaybackAction.NEXT,state.next != null)
        val pause = state.playing
        v.setImageViewBitmap(R.id.widget_transport,transportIcon(tint,pause))
        v.setContentDescription(R.id.widget_transport,when {
            song == null -> "打开潮音"
            pause -> "暂停"
            else -> "继续播放"
        })
        v.setOnClickPendingIntent(R.id.widget_transport,if (song == null) open
            else command(if (pause) PlaybackAction.PAUSE else PlaybackAction.PLAY))
        if (large) {
            val label = state.next?.takeIf(String::isNotBlank)?.let { "下一首 · $it" }.orEmpty()
            v.setTextViewText(R.id.widget_up_next,label)
            v.setViewVisibility(R.id.widget_up_next,if (label.isEmpty() || height < 124) View.GONE else View.VISIBLE)
            button(R.id.widget_favorites,PlaybackAction.FAVORITES,app.api != null)
            button(R.id.widget_shuffle,if (state.shuffle) PlaybackAction.ORDER else PlaybackAction.SHUFFLE,state.live)
            v.setInt(R.id.widget_shuffle,"setColorFilter",if (state.shuffle) tint else Color.WHITE)
            v.setContentDescription(R.id.widget_shuffle,if (state.shuffle) "切换到顺序播放" else "随机播放")
        } else if (!square && !lyrics) {
            v.setViewVisibility(R.id.widget_previous,if (width < 245) View.GONE else View.VISIBLE)
        }
        return v
    }

    private fun transportIcon(tint: Int, pause: Boolean): Bitmap {
        val image = Bitmap.createBitmap(120,120,Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val brush = Paint(Paint.ANTI_ALIAS_FLAG)
        brush.shader = LinearGradient(20f,0f,100f,120f,mix(tint,Color.WHITE,.45f),tint,Shader.TileMode.CLAMP)
        canvas.drawCircle(60f,60f,58f,brush)
        val icon = app.getDrawable(if (pause) R.drawable.control_pause else R.drawable.control_play)!!.mutate()
        icon.setTint(Color.rgb(23,19,32))
        icon.setBounds(24,24,96,96)
        icon.draw(canvas)
        return image
    }
}

private fun mix(a: Int,b: Int,weight: Float) = androidx.core.graphics.ColorUtils.blendARGB(a,b,weight)

private fun Paint.cover(bitmap: Bitmap,w: Int,h: Int) {
    val scale = max(w.toFloat()/bitmap.width,h.toFloat()/bitmap.height)
    shader = BitmapShader(bitmap,Shader.TileMode.CLAMP,Shader.TileMode.CLAMP).apply {
        setLocalMatrix(Matrix().apply {
            setScale(scale,scale)
            postTranslate((w - bitmap.width*scale)/2,(h - bitmap.height*scale)/2)
        })
    }
}

private fun cropCover(source: Bitmap): Bitmap {
    val image = Bitmap.createBitmap(192,192,Bitmap.Config.ARGB_8888)
    val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    brush.cover(source,192,192)
    Canvas(image).drawRoundRect(0f,0f,192f,192f,38f,38f,brush)
    return image
}

private fun background(palette: Palette, art: Bitmap?, width: Int, height: Int): Bitmap {
    val w = width.coerceIn(100,480)
    val h = height.coerceIn(48,360)
    val bounds = RectF(1f,1f,w-1f,h-1f)
    val radius = minOf(h*.42f,24f)
    val image = Bitmap.createBitmap(w,h,Bitmap.Config.ARGB_8888)
    val canvas = Canvas(image)
    val brush = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    val night = palette.night.toArgb()
    if (art != null) {
        brush.cover(art,w,h)
        canvas.drawRoundRect(bounds,radius,radius,brush)
        brush.shader = LinearGradient(0f,0f,0f,h.toFloat(),intArrayOf(0x08000000,
            0xC5090B16.toInt(),0xFA090B16.toInt()),floatArrayOf(0f,.64f,1f),Shader.TileMode.CLAMP)
    } else {
        brush.shader = LinearGradient(0f,0f,w.toFloat(),h.toFloat(),intArrayOf(
            mix(night,palette.accent.toArgb(),.39f),palette.sheet.toArgb(),
            mix(night,palette.glow.toArgb(),.32f)),null,Shader.TileMode.CLAMP)
    }
    canvas.drawRoundRect(bounds,radius,radius,brush)
    brush.shader = null
    brush.style = Paint.Style.STROKE
    brush.strokeWidth = 1f
    brush.color = 0x38FFFFFF
    canvas.drawRoundRect(bounds,radius,radius,brush)
    return image
}
