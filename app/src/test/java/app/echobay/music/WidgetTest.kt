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
}
