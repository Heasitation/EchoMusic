package app.echobay.music

import android.graphics.*
import android.view.View
import android.widget.*
import androidx.test.core.app.ApplicationProvider
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35],qualifiers = "zh-rCN-xhdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WidgetTest {
    private val app get() = ApplicationProvider.getApplicationContext<TideApp>()
    private val song = Entry("1","暮色在海面铺开","潮汐乐队","初夏",null,180000,false,"Audio","Audio",1)
    private val track = WidgetTrack(song,true,false,"海岸线",true,true)

    private fun display(layout: Int,w: Int,h: Int,state: WidgetTrack,art: Bitmap? = null): View {
        val remote = app.widgets.render(layout,state,art,w,h)
        val root = remote.apply(app,FrameLayout(app))
        val d = app.resources.displayMetrics.density
        fun measure(dp: Int) = View.MeasureSpec.makeMeasureSpec((d * dp).toInt(),View.MeasureSpec.EXACTLY)
        root.measure(measure(w),measure(h))
        root.layout(0,0,root.measuredWidth,root.measuredHeight)
        return root
    }

    private fun capture(view: View, name: String) {
        if (System.getenv("ECHO_PREVIEW") != "1") return
        val bitmap = Bitmap.createBitmap(view.width,view.height,Bitmap.Config.ARGB_8888)
        view.draw(Canvas(bitmap))
        File("build/widget-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG,100,it) }
    }

    @Test fun nativeLayoutsShowOnlyRealActions() {
        val art = Bitmap.createBitmap(200,240,Bitmap.Config.ARGB_8888)
        val paint = Paint()
        val canvas = Canvas(art)
        paint.shader = LinearGradient(0f,0f,80f,240f,0xff454683.toInt(),0xffec8974.toInt(),Shader.TileMode.CLAMP)
        canvas.drawPaint(paint)
        paint.shader = null
        paint.color = 0xffffd7a9.toInt()
        canvas.drawCircle(136f,86f,39f,paint)
        for ((layout,w,h) in listOf(Triple(R.layout.widget_strip,312,60),
                Triple(R.layout.widget_square,154,154),Triple(R.layout.widget_large,312,154))) {
            val root = display(layout,w,h,track,art)
            assertEquals(song.title,root.findViewById<TextView>(R.id.widget_title).text)
            assertFalse(root.findViewById<ImageView>(R.id.widget_previous).isEnabled)
            assertTrue(root.findViewById<ImageView>(R.id.widget_next).isEnabled)
            assertEquals("暂停",root.findViewById<View>(R.id.widget_transport).contentDescription)
            capture(root,app.resources.getResourceEntryName(layout))
            val empty = display(layout,w,h,WidgetTrack(null))
            assertFalse(empty.findViewById<ImageView>(R.id.widget_next).isEnabled)
            assertEquals("打开潮音",empty.findViewById<View>(R.id.widget_transport).contentDescription)
        }
    }

    @Test fun nextTitleAndShuffleAreTakenFromTheQueue() {
        val large = display(R.layout.widget_large,290,136,track)
        assertEquals("下一首 · 海岸线",large.findViewById<TextView>(R.id.widget_up_next).text)
        assertEquals("切换到顺序播放",large.findViewById<View>(R.id.widget_shuffle).contentDescription)
        val ended = display(R.layout.widget_large,290,136,track.copy(next = null,playing = false))
        assertEquals(View.GONE,ended.findViewById<View>(R.id.widget_up_next).visibility)
        assertEquals("继续播放",ended.findViewById<View>(R.id.widget_transport).contentDescription)
    }

    @Test fun lyricsFollowTimestampsAndFallBackToRealSongInfo() {
        val lyrics = Lyrics(listOf(LyricLine(1000,"听海风的声音"),LyricLine(2300,"在城市的尽头")), "LRC")
        assertNull(lyrics.desktopLine(999))
        assertNull(Lyrics(listOf(LyricLine(-1,"没有时间轴")),"文本").desktopLine(2000))
        assertNull(lyrics.copy(instrumental = true).desktopLine(1200))
        assertNull(lyrics.desktopLine(2300)?.following)
        val current = lyrics.desktopLine(1100)
        assertEquals("听海风的声音",current?.text)
        assertEquals("在城市的尽头",current?.following)
        app.widgets.showLyrics(current)
        val view = display(R.layout.widget_lyrics,312,150,track)
        assertEquals(current?.text,view.findViewById<TextView>(R.id.widget_current_line).text)
        assertEquals(current?.following,view.findViewById<TextView>(R.id.widget_next_line).text)
        capture(view,"lyrics")
        app.widgets.showLyrics(null)
        val paused = display(R.layout.widget_lyrics,312,150,track.copy(playing = false))
        assertEquals(song.title,paused.findViewById<TextView>(R.id.widget_current_line).text)
        assertEquals(song.artist,paused.findViewById<TextView>(R.id.widget_next_line).text)
        assertFalse(app.prefs.getBoolean(OVERLAY_LYRICS,false))
        assertFalse(app.prefs.getBoolean(MEDIA_LYRICS,false))
        val window = FloatingLyrics(app)
        window.show(current)
        window.hide()
    }

    @Test fun floatingLyricsRequireConsentAndCloseDisablesThem() {
        val manager = requireNotNull(app.getSystemService(android.view.WindowManager::class.java))
        val shadow = org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowWindowManagerImpl>(manager)
        val overlay = FloatingLyrics(app)
        val line = DesktopLine("在海边","等晚风")
        val before = shadow.views.size
        try {
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false)
            app.prefs.edit().putBoolean(OVERLAY_LYRICS,true).apply()
            assertFalse(app.overlayEnabled())
            overlay.show(line)
            assertEquals(before,shadow.views.size)
            assertTrue(app.prefs.getBoolean(OVERLAY_LYRICS,false))
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
            assertTrue(app.overlayEnabled())
            overlay.show(line)
            assertEquals(before + 1,shadow.views.size)
            val row = shadow.views.last()
            assertEquals("在海边",row.findViewById<TextView>(R.id.floating_current).text)
            overlay.show(DesktopLine("等晚风",null))
            assertEquals(View.GONE,row.findViewById<View>(R.id.floating_next).visibility)
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false)
            overlay.show(line)
            assertEquals(before,shadow.views.size)
            assertFalse(app.overlayEnabled())
            assertTrue(app.prefs.getBoolean(OVERLAY_LYRICS,false))
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
            overlay.show(line)
            shadow.views.last().findViewById<View>(R.id.floating_close).performClick()
            assertFalse(app.prefs.getBoolean(OVERLAY_LYRICS,true))
            assertEquals(before,shadow.views.size)
        } finally {
            overlay.hide()
            app.prefs.edit().remove(OVERLAY_LYRICS).apply()
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false)
        }
    }

    @Test @Config(sdk = [30,35])
    fun deniedOverlayWindowRetainsPreferenceUntilNextActivation() {
        val manager = requireNotNull(app.getSystemService(android.view.WindowManager::class.java))
        var attempts = 0
        val windows = object : android.view.WindowManager by manager {
            override fun addView(view: View, params: android.view.ViewGroup.LayoutParams) {
                attempts++
                if (attempts == 1) throw android.view.WindowManager.BadTokenException("test")
                manager.addView(view,params)
            }
        }
        val overlay = FloatingLyrics(app,windows)
        val shadow = org.robolectric.shadow.api.Shadow.extract<org.robolectric.shadows.ShadowWindowManagerImpl>(manager)
        val before = shadow.views.size
        try {
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
            app.prefs.edit().putBoolean(OVERLAY_LYRICS,true).apply()
            repeat(6) { overlay.show(DesktopLine("测试行 $it",null)) }
            assertTrue("Temporary window failure changed the preference",app.prefs.getBoolean(OVERLAY_LYRICS,false))
            assertEquals(1,attempts)
            assertTrue(overlay.blocked)
            assertEquals(before,shadow.views.size)
            overlay.hide() // followLyrics() resets the display on activation.
            overlay.show(DesktopLine("恢复",null))
            assertEquals(2,attempts)
            assertFalse(overlay.blocked)
            assertEquals(before + 1,shadow.views.size)
            shadow.views.last().findViewById<View>(R.id.floating_close).performClick()
            assertFalse(app.prefs.getBoolean(OVERLAY_LYRICS,true))
            assertEquals(before,shadow.views.size)
        } finally {
            overlay.hide()
            app.prefs.edit().remove(OVERLAY_LYRICS).apply()
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false)
        }
    }

    @Test fun launcherPreviewsInflateUsingRemoteViews() {
        for (layout in listOf(R.layout.preview_square,R.layout.preview_strip,R.layout.preview_large,R.layout.preview_lyrics)) {
            val root = RemoteViews(app.packageName,layout).apply(app,FrameLayout(app))
            assertNotNull((root as ImageView).drawable)
            assertFalse(root.contentDescription.isNullOrBlank())
        }
    }
}
