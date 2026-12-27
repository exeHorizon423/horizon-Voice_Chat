package dev.horizonvoice.app

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.ImageView
import kotlin.math.abs

/**
 * Small floating microphone icon over the game (needs "display over other apps").
 *
 * Colour: green = connected to the voice server, red = not connected, amber = connecting,
 * grey = you are muted during a call. Drag it anywhere on the screen; it remembers the spot.
 * A tap toggles mute. Does nothing when the permission was not granted.
 */
class MicOverlay(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val prefs = Prefs(context)
    private var view: ImageView? = null
    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var sizePx = 0
    private val poll = object : Runnable {
        override fun run() {
            update()
            main.postDelayed(this, 500)
        }
    }

    @Suppress("DEPRECATION")
    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        main.post {
            if (view != null || !Settings.canDrawOverlays(context)) return@post
            try {
                val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val dm = context.resources.displayMetrics
                sizePx = (dm.density * 48).toInt()
                val v = ImageView(context).apply {
                    setImageResource(R.drawable.ic_stat_voice)
                    setColorFilter(Color.WHITE)
                    val pad = sizePx / 4
                    setPadding(pad, pad, pad, pad)
                }
                val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else WindowManager.LayoutParams.TYPE_PHONE
                val lp = WindowManager.LayoutParams(
                    sizePx, sizePx, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    // Absolute position from the top-left corner, so dragging maps 1:1 to the finger.
                    gravity = Gravity.TOP or Gravity.START
                    val savedX = prefs.overlayX
                    val savedY = prefs.overlayY
                    x = if (savedX >= 0) savedX.coerceIn(0, maxX()) else maxX() - sizePx / 3
                    y = if (savedY >= 0) savedY.coerceIn(0, maxY()) else sizePx * 2
                }
                v.setOnTouchListener(dragListener())
                manager.addView(v, lp)
                wm = manager
                params = lp
                view = v
                VoiceHub.diag.value = VoiceHub.diag.value.copy(overlayShown = true)
                update()
                main.postDelayed(poll, 500)
            } catch (_: Throwable) {
                view = null // permission revoked or window refused: voice still works without the icon
            }
        }
    }

    private fun maxX() = (context.resources.displayMetrics.widthPixels - sizePx).coerceAtLeast(0)
    private fun maxY() = (context.resources.displayMetrics.heightPixels - sizePx).coerceAtLeast(0)

    private fun dragListener() = object : View.OnTouchListener {
        private val slop = ViewConfiguration.get(context).scaledTouchSlop
        private var startX = 0
        private var startY = 0
        private var downRawX = 0f
        private var downRawY = 0f
        private var moved = false

        override fun onTouch(v: View, e: MotionEvent): Boolean {
            val p = params ?: return false
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = p.x
                    startY = p.y
                    downRawX = e.rawX
                    downRawY = e.rawY
                    moved = false
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downRawX).toInt()
                    val dy = (e.rawY - downRawY).toInt()
                    if (!moved && (abs(dx) > slop || abs(dy) > slop)) moved = true
                    if (moved) {
                        p.x = (startX + dx).coerceIn(0, maxX())
                        p.y = (startY + dy).coerceIn(0, maxY())
                        try { wm?.updateViewLayout(v, p) } catch (_: Throwable) {}
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        prefs.overlayX = p.x
                        prefs.overlayY = p.y
                    } else {
                        // A tap, not a drag.
                        VoiceHub.setMuted(!VoiceHub.muted.value)
                        update()
                    }
                    return true
                }
            }
            return false
        }
    }

    private fun update() {
        val v = view ?: return
        val st = VoiceHub.state.value
        val inCall = st.call?.state == "active"
        val color = when {
            st.link == Link.CONNECTED && inCall && VoiceHub.muted.value -> 0xFF6B7280.toInt() // muted: grey
            st.link == Link.CONNECTED && VoiceHub.stats.value.speaking -> 0xFF4ADE80.toInt() // you are talking: bright green
            st.link == Link.CONNECTED -> 0xFF16A34A.toInt() // connected: green
            st.link == Link.CONNECTING -> 0xFFF59E0B.toInt() // connecting: amber
            else -> 0xFFDC2626.toInt() // not connected: red
        }
        v.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    fun hide() {
        main.post {
            main.removeCallbacks(poll)
            try { view?.let { wm?.removeView(it) } } catch (_: Throwable) {}
            view = null
            VoiceHub.diag.value = VoiceHub.diag.value.copy(overlayShown = false)
        }
    }
}
