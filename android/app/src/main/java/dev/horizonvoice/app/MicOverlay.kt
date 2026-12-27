package dev.horizonvoice.app

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.WindowManager
import android.widget.ImageView

/**
 * Small floating microphone icon shown over the game while a call is active (needs the "display over
 * other apps" permission). Green = live, red = muted, grey = not in a call. Tap to mute or unmute.
 * Does nothing when the permission was not granted.
 */
class MicOverlay(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var view: ImageView? = null
    private var wm: WindowManager? = null
    private val poll = object : Runnable {
        override fun run() {
            update()
            main.postDelayed(this, 500)
        }
    }

    @Suppress("DEPRECATION")
    fun show() {
        main.post {
            if (view != null || !Settings.canDrawOverlays(context)) return@post
            try {
                val manager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                val size = (context.resources.displayMetrics.density * 44).toInt()
                val v = ImageView(context).apply {
                    setImageResource(R.drawable.ic_stat_voice)
                    setColorFilter(Color.WHITE)
                    val pad = size / 4
                    setPadding(pad, pad, pad, pad)
                    setOnClickListener { VoiceHub.setMuted(!VoiceHub.muted.value); update() }
                }
                val type = if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
                else WindowManager.LayoutParams.TYPE_PHONE
                val lp = WindowManager.LayoutParams(
                    size, size, type,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    gravity = Gravity.TOP or Gravity.END
                    x = size / 3
                    y = size * 2
                }
                manager.addView(v, lp)
                wm = manager
                view = v
                VoiceHub.diag.value = VoiceHub.diag.value.copy(overlayShown = true)
                update()
                main.postDelayed(poll, 500)
            } catch (_: Throwable) {
                view = null // permission revoked or window refused: voice still works without the icon
            }
        }
    }

    private fun update() {
        val v = view ?: return
        val inCall = VoiceHub.state.value.call?.state == "active"
        val color = when {
            !inCall -> 0xAA6B7280.toInt()
            VoiceHub.muted.value -> 0xFFDC2626.toInt()
            VoiceHub.stats.value.speaking -> 0xFF22C55E.toInt()
            else -> 0xFF15803D.toInt()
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
