package app.echobay.music

import android.app.KeyguardManager
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.PowerManager
import android.provider.Settings
import android.view.*
import android.widget.*
import androidx.compose.ui.graphics.toArgb
import kotlin.math.roundToInt

internal const val OVERLAY_LYRICS = "lyrics.overlay"
internal const val MEDIA_LYRICS = "lyrics.notification"

internal fun TideApp.canOverlay() = runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)

internal fun TideApp.overlayEnabled() = prefs.getBoolean(OVERLAY_LYRICS,false) && canOverlay()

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
    private val windows: WindowManager? = app.getSystemService(WindowManager::class.java)
) {
    private val keyguard = app.getSystemService(KeyguardManager::class.java)
    private val power = app.getSystemService(PowerManager::class.java)
    private var view: LinearLayout? = null
    private var shown: DesktopLine? = null
    private fun dp(value: Int) = (value * app.resources.displayMetrics.density).roundToInt()
    private var mode = -1
    private var width = 0

    var blocked = false
        private set

    fun hide() {
        blocked = false
        view?.let { runCatching { windows?.removeViewImmediate(it) } }
        view = null
        shown = null
    }

    fun show(line: DesktopLine?) {
        if (line == null || keyguard.isKeyguardLocked || !power.isInteractive ||
            !app.overlayEnabled()) {
            if (view != null) hide()
            return
        }
        if (blocked) return
        val current = app.prefs.getInt("colors",0)
        val available = app.resources.displayMetrics.widthPixels
        if (mode != current || available != width) hide()
        if (shown == line) return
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
        row.background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
            intArrayOf(colors.sheet.toArgb(),colors.night.toArgb())).apply {
            cornerRadius = dp(22).toFloat()
            setStroke(dp(1),0x34FFFFFF)
            alpha = 232
        }
        row.findViewById<TextView>(R.id.floating_current).setTextColor(colors.accent.toArgb())
        row.findViewById<View>(R.id.floating_close).setOnClickListener {
            app.prefs.edit().putBoolean(OVERLAY_LYRICS,false).apply()
            hide()
        }
        var start = 0f
        var origin = 0
        row.setOnTouchListener { v,event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { start = event.rawY; origin = params.y }
                MotionEvent.ACTION_MOVE -> {
                    params.y = (origin + event.rawY - start).roundToInt()
                        .coerceIn(0,(app.resources.displayMetrics.heightPixels - v.height).coerceAtLeast(0))
                    if (v.isAttachedToWindow) runCatching { windows?.updateViewLayout(v,params) }
                }
                MotionEvent.ACTION_UP -> {
                    app.prefs.edit().putInt("lyrics.y",params.y).apply()
                    v.performClick()
                }
            }
            true
        }
        return try {
            checkNotNull(windows).addView(row,params)
            view = row
            row
        } catch (_: RuntimeException) {
            // Permission or display availability may change between the check and addView.
            // Suppress retries until the service resets the display, preserving user intent.
            blocked = true
            null
        }
    }
}
