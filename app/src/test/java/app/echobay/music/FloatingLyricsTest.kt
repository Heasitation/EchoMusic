package app.echobay.music

import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30,35], qualifiers = "zh-rCN-w384dp-h832dp-xhdpi")
class FloatingLyricsTest {
    @Test fun controlsStayOutOfTheWayUntilTapOrHoldAndOnlyCompletedDragsPersist() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val windows = Shadow.extract<ShadowWindowManagerImpl>(app.getSystemService(WindowManager::class.java))
        val overlay = FloatingLyrics(app)
        val clock = shadowOf(Looper.getMainLooper())
        val before = windows.views.size
        val line = DesktopLine("第一行", "第二行")
        try {
            ShadowSettings.setCanDrawOverlays(true)
            app.prefs.edit().putBoolean(OVERLAY_LYRICS,true).putInt("lyrics.y",96).apply()
            overlay.show(line)
            clock.idle()
            val row = windows.views.last()
            val close = row.findViewById<View>(R.id.floating_close)
            val handle = row.findViewById<View>(R.id.floating_handle)
            fun controls(visible: Boolean) {
                assertEquals(visible, row.background != null)
                assertEquals(visible, close.visibility == View.VISIBLE)
                assertEquals(visible, handle.visibility == View.VISIBLE)
            }
            controls(false)
            for (id in listOf(R.id.floating_current, R.id.floating_next)) {
                assertTrue(row.findViewById<TextView>(id).shadowRadius > 0f)
            }
            assertTrue(row.performClick())
            controls(true)
            overlay.show(DesktopLine("第二行",null))
            assertSame(row, windows.views.last())
            controls(true)
            clock.idleFor(5,TimeUnit.SECONDS)
            controls(false)

            var down = 0L
            fun touch(action: Int, delta: Float = 0f) {
                val now = SystemClock.uptimeMillis()
                if (action == MotionEvent.ACTION_DOWN) down = now
                val event = MotionEvent.obtain(down,now,action,row.width / 2f,20f + delta,0)
                try { assertTrue(row.dispatchTouchEvent(event)) } finally { event.recycle() }
            }
            touch(MotionEvent.ACTION_DOWN)
            touch(MotionEvent.ACTION_UP)
            controls(true)
            clock.idleFor(5,TimeUnit.SECONDS)
            controls(false)
            touch(MotionEvent.ACTION_DOWN)
            touch(MotionEvent.ACTION_MOVE,80f)
            controls(true)
            assertEquals(176,(row.layoutParams as WindowManager.LayoutParams).y)
            touch(MotionEvent.ACTION_CANCEL,80f)
            controls(false)
            assertEquals(96,(row.layoutParams as WindowManager.LayoutParams).y)
            fun drag() {
                touch(MotionEvent.ACTION_DOWN)
                clock.idleFor(ViewConfiguration.getLongPressTimeout().toLong() + 1,TimeUnit.MILLISECONDS)
                controls(true)
                touch(MotionEvent.ACTION_MOVE,80f)
                assertEquals(176,(row.layoutParams as WindowManager.LayoutParams).y)
            }
            drag()
            touch(MotionEvent.ACTION_CANCEL,80f)
            controls(false)
            assertEquals(96,app.prefs.getInt("lyrics.y",-1))
            assertEquals(96,(row.layoutParams as WindowManager.LayoutParams).y)
            drag()
            touch(MotionEvent.ACTION_UP,80f)
            controls(false)
            assertEquals(176,app.prefs.getInt("lyrics.y",-1))
            row.performClick()
            overlay.hide()
            overlay.show(line)
            val restored = windows.views.last()
            assertNotSame(row,restored)
            assertEquals(176,(restored.layoutParams as WindowManager.LayoutParams).y)
            assertNull(restored.background)
            restored.performClick()
            restored.findViewById<View>(R.id.floating_close).performClick()
            assertEquals(before, windows.views.size)
            assertFalse(app.prefs.getBoolean(OVERLAY_LYRICS,true))
        } finally {
            overlay.hide()
            app.prefs.edit().remove(OVERLAY_LYRICS).remove("lyrics.y").apply()
            ShadowSettings.setCanDrawOverlays(false)
        }
    }

    @Test fun deniedWindowWaitsForReactivationAndRevocationRemovesControls() {
        val app = ApplicationProvider.getApplicationContext<TideApp>()
        val manager = requireNotNull(app.getSystemService(WindowManager::class.java))
        val windows = Shadow.extract<ShadowWindowManagerImpl>(manager)
        val before = windows.views.size
        var attempts = 0
        val overlay = FloatingLyrics(app, object : WindowManager by manager {
            override fun addView(view: View, params: android.view.ViewGroup.LayoutParams) {
                if (++attempts == 1) throw WindowManager.BadTokenException("test")
                manager.addView(view,params)
            }
        })
        val line = DesktopLine("下一行",null)
        try {
            ShadowSettings.setCanDrawOverlays(true)
            app.prefs.edit().putBoolean(OVERLAY_LYRICS,true).apply()
            repeat(6) { overlay.show(DesktopLine("测试行 $it",null)) }
            assertEquals(1,attempts)
            assertEquals(before,windows.views.size)
            assertTrue(app.prefs.getBoolean(OVERLAY_LYRICS,false))
            overlay.hide()
            overlay.show(line)
            assertEquals(2,attempts)
            assertEquals(before + 1,windows.views.size)
            windows.views.last().performClick()
            ShadowSettings.setCanDrawOverlays(false)
            overlay.show(line)
            assertEquals(before,windows.views.size)
            ShadowSettings.setCanDrawOverlays(true)
            overlay.show(line)
            assertEquals(before + 1,windows.views.size)
            assertNull(windows.views.last().background)
            val lock = shadowOf(requireNotNull(app.getSystemService(android.app.KeyguardManager::class.java)))
            lock.setKeyguardLocked(true)
            try {
                overlay.show(line)
                assertEquals(before,windows.views.size)
            } finally {
                lock.setKeyguardLocked(false)
            }
            overlay.show(line)
            assertEquals(before + 1,windows.views.size)
            overlay.show(null)
            assertEquals(before,windows.views.size)
        } finally {
            overlay.hide()
            app.prefs.edit().remove(OVERLAY_LYRICS).apply()
            ShadowSettings.setCanDrawOverlays(false)
        }
    }
}
