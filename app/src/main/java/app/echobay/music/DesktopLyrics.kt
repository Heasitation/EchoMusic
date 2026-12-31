package app.echobay.music

import android.app.KeyguardManager
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.PowerManager
import android.provider.Settings
import android.view.*
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.*
import androidx.compose.ui.graphics.toArgb
import kotlin.math.abs
import kotlin.math.roundToInt

internal const val OVERLAY_LYRICS = "lyrics.overlay"
internal const val MEDIA_LYRICS = "lyrics.notification"

internal fun TideApp.canOverlay() = runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)

internal data class DesktopLine(val text: String, val following: String?)

internal fun Lyrics.desktopLine(at: Long): DesktopLine? {
    if (instrumental || !timed) return null
    val index = active(at)
    val current = rows.getOrNull(index)?.text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val next = rows.getOrNull(index + 1)?.text?.trim()?.takeIf { it.isNotEmpty() }
    return DesktopLine(current,next)
}

// The playback service owns the window. Never display lyrics over the lock
// screen. This path is opt-in and independent of the permission-free widget.
internal class FloatingLyrics(
    private val app: TideApp,
    private val windows: WindowManager = requireNotNull(app.getSystemService(WindowManager::class.java))
) {
    private var blocked = false
    private val keyguard = app.getSystemService(KeyguardManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private var view: LinearLayout? = null
    private var shown: DesktopLine? = null
    private var clearTimers: (() -> Unit)? = null
    private fun dp(value: Int) = (value * app.resources.displayMetrics.density).roundToInt()
    private var mode = -1
    private var width = 0

    fun hide() {
        blocked = false
        clearTimers?.invoke()
        clearTimers = null
        view?.let { runCatching { windows.removeViewImmediate(it) } }
        view = null
        shown = null
    }

    fun show(line: DesktopLine?) {
        if (line == null || keyguard.isKeyguardLocked || !power.isInteractive ||
            !app.canOverlay() || !app.prefs.getBoolean(OVERLAY_LYRICS,false)) {
            if (view != null || blocked) hide()
            return
        }
        val current = app.prefs.getInt("colors",0)
        val available = app.resources.displayMetrics.widthPixels
        if (mode != current || available != width) hide()
        if (blocked || shown == line) return
        mode = current
        width = available
        val block = view ?: create() ?: return
        block.findViewById<TextView>(R.id.floating_current).text = line.text
        block.findViewById<TextView>(R.id.floating_next).apply {
            text = line.following
            visibility = if (line.following == null) View.GONE else View.VISIBLE
        }
        shown = line
    }

    private fun create(): LinearLayout? {
        val colors = paletteFor(mode)
        val params = WindowManager.LayoutParams(
            (width - dp(24)).coerceIn(dp(160),dp(450)),WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_SECURE,PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = app.prefs.getInt("lyrics.y",dp(96))
                .coerceIn(0,(app.resources.displayMetrics.heightPixels-dp(90)).coerceAtLeast(0))
        }
        val row = LayoutInflater.from(app).inflate(R.layout.floating_lyrics,null) as LinearLayout
        val frame = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(colors.sheet.toArgb(),colors.night.toArgb())).apply {
            cornerRadius = dp(22).toFloat()
            setStroke(dp(1),0x34FFFFFF)
            alpha = 232
        }
        row.findViewById<TextView>(R.id.floating_current).setTextColor(colors.accent.toArgb())
        val density = app.resources.displayMetrics.density
        for (id in listOf(R.id.floating_current, R.id.floating_next)) {
            row.findViewById<TextView>(id).setShadowLayer(1.5f*density,0f,.5f*density,0xE6000000.toInt())
        }
        val handle = row.findViewById<View>(R.id.floating_handle)
        val close = row.findViewById<View>(R.id.floating_close)
        close.setOnClickListener {
            app.prefs.edit().putBoolean(OVERLAY_LYRICS,false).apply()
            hide()
        }

        // Keep the two side slots in the layout so the text never reflows on a tap.
        fun controls(show: Boolean) {
            if ((handle.visibility == View.VISIBLE) == show) return
            row.background = if (show) frame else null
            handle.visibility = if (show) View.VISIBLE else View.INVISIBLE
            close.visibility = handle.visibility
        }
        val reveal = Runnable { controls(true) }
        val conceal = Runnable { controls(false) }
        fun cancel() {
            row.removeCallbacks(reveal)
            row.removeCallbacks(conceal)
        }
        row.setOnClickListener {
            cancel()
            controls(true)
            val delay = app.getSystemService(AccessibilityManager::class.java)
                .getRecommendedTimeoutMillis(3000, AccessibilityManager.FLAG_CONTENT_CONTROLS)
            row.postDelayed(conceal,delay.toLong())
        }
        row.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host,info)
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(AccessibilityNodeInfo.ACTION_CLICK,"显示歌词控件"))
            }
        }

        val slop = ViewConfiguration.get(app).scaledTouchSlop
        var start = 0f
        var origin = 0
        var moved = false
        fun move(y: Int) {
            val next = y.coerceIn(0,(app.resources.displayMetrics.heightPixels - row.height).coerceAtLeast(0))
            if (params.y == next || !row.isAttachedToWindow) return
            params.y = next
            runCatching { windows.updateViewLayout(row,params) }
        }
        row.setOnTouchListener { v,event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancel()
                    start = event.rawY
                    origin = params.y
                    moved = false
                    if (handle.visibility != View.VISIBLE)
                        row.postDelayed(reveal,ViewConfiguration.getLongPressTimeout().toLong())
                }
                MotionEvent.ACTION_MOVE -> {
                    val delta = event.rawY - start
                    if (!moved && abs(delta) > slop) {
                        moved = true
                        row.removeCallbacks(reveal)
                        controls(true)
                    }
                    if (moved) move(origin + delta.roundToInt())
                }
                MotionEvent.ACTION_UP -> {
                    cancel()
                    if (!moved) v.performClick() else {
                        if (params.y != origin) app.prefs.edit().putInt("lyrics.y",params.y).apply()
                        controls(false)
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancel()
                    move(origin)
                    controls(false)
                }
            }
            true
        }
        return try {
            windows.addView(row,params)
            clearTimers = ::cancel
            view = row
            row
        } catch (_: RuntimeException) {
            // Do not retry a denied window on every lyric tick. A new activation
            // or permission cycle can retry without changing the user's choice.
            blocked = true
            null
        }
    }
}
