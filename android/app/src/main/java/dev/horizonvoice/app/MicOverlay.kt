package dev.horizonvoice.app

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs

/**
 * Small floating microphone icon over the game (needs "display over other apps").
 *
 * Colour: green = connected to the voice server, red = not connected, amber = connecting,
 * grey = you are muted during a call. Drag it anywhere on the screen; it remembers the spot.
 * Tap it to open a small panel: who you are talking to, mute, hang up, and a shortcut to Groups.
 * Does nothing when the permission was not granted.
 */
class MicOverlay(context: Context) {
    private val ctx: Context = localized(context)
    private val main = Handler(Looper.getMainLooper())
    private val prefs = Prefs(context)
    private var view: ImageView? = null
    private var shownIcon: String? = null
    private var wm: WindowManager? = null
    private var params: WindowManager.LayoutParams? = null
    private var sizePx = 0

    private var panel: FrameLayout? = null
    private var panelSignature = ""
    private var panelClosedAt = 0L

    /**
     * Which page the panel shows: "main", "new" (name, password and people for a new group),
     * "join" (every group on the server) or "pw" (the password of the group being joined).
     */
    private var page = "main"
    private val picked = linkedSetOf<String>()
    private var panelLp: WindowManager.LayoutParams? = null
    private var newName = ""
    private var newPass = ""
    private var joinPass = ""
    private var joinTarget: DirEntry? = null
    private var pending = "" // "create", "enter" or "": what the server's next group answer belongs to
    private var resultBase = 0L // groupResult nonce when the pending action was sent

    private val poll = object : Runnable {
        override fun run() {
            update()
            handleGroupAnswer()
            refreshPanel()
            main.postDelayed(this, 500)
        }
    }

    private fun dp(v: Int) = (ctx.resources.displayMetrics.density * v).toInt()

    @Suppress("DEPRECATION")
    @SuppressLint("ClickableViewAccessibility")
    fun show() {
        main.post {
            if (view != null || !Settings.canDrawOverlays(ctx)) return@post
            try {
                val manager = ctx.getSystemService(Context.WINDOW_SERVICE) as WindowManager
                sizePx = dp(48)
                val v = ImageView(ctx).apply {
                    appLogoCircle(ctx)?.let { setImageBitmap(it) } ?: setImageResource(R.drawable.ic_stat_voice)
                    val ring = dp(3)
                    setPadding(ring, ring, ring, ring)
                }
                val lp = WindowManager.LayoutParams(
                    sizePx, sizePx, overlayType(),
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
                shownIcon = null
                VoiceHub.diag.value = VoiceHub.diag.value.copy(overlayShown = true)
                update()
                main.postDelayed(poll, 500)
            } catch (_: Throwable) {
                view = null // permission revoked or window refused: voice still works without the icon
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun overlayType() =
        if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else WindowManager.LayoutParams.TYPE_PHONE

    private fun screenW() = ctx.resources.displayMetrics.widthPixels
    private fun screenH() = ctx.resources.displayMetrics.heightPixels
    private fun maxX() = (screenW() - sizePx).coerceAtLeast(0)
    private fun maxY() = (screenH() - sizePx).coerceAtLeast(0)

    private fun dragListener() = object : View.OnTouchListener {
        private val slop = ViewConfiguration.get(ctx).scaledTouchSlop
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
                        if (panel != null) hidePanel() // the panel would be left behind
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (moved) {
                        prefs.overlayX = p.x
                        prefs.overlayY = p.y
                    } else if (panel != null) {
                        hidePanel()
                    } else if (SystemClock.uptimeMillis() - panelClosedAt > 300) {
                        // (An outside-tap that just closed the panel also lands here: do not reopen.)
                        showPanel()
                    }
                    return true
                }
            }
            return false
        }
    }

    // ---------------------------------------------------------------- icon colour

    private fun update() {
        val v = view ?: return
        val st = VoiceHub.state.value
        val inCall = st.call?.state == "active" || st.room != null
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
        applyIcon(v)
    }

    /** Default microphone, or the player's own picture inside a ring that shows the status colour. */
    private fun applyIcon(v: ImageView) {
        val path = prefs.iconPath
        if (path == shownIcon) return
        shownIcon = path
        val bmp = loadCircleIcon(path) ?: appLogoCircle(ctx)
        if (bmp != null) {
            v.clearColorFilter()
            v.setImageBitmap(bmp)
            val ring = dp(3)
            v.setPadding(ring, ring, ring, ring)
        } else {
            v.setImageResource(R.drawable.ic_stat_voice)
            v.setColorFilter(Color.WHITE)
            val pad = sizePx / 4
            v.setPadding(pad, pad, pad, pad)
        }
    }

    // ---------------------------------------------------------------- panel

    private fun showPanel() {
        val manager = wm ?: return
        val icon = params ?: return
        if (panel != null) return
        try {
            val container = FrameLayout(ctx)
            val w = minOf(dp(270), screenW() - dp(24))
            val lp = WindowManager.LayoutParams(
                w, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = if (icon.x + sizePx / 2 > screenW() / 2) (icon.x - w - dp(8)).coerceAtLeast(0)
                else (icon.x + sizePx + dp(8)).coerceAtMost((screenW() - w).coerceAtLeast(0))
                y = icon.y.coerceIn(0, (screenH() - dp(260)).coerceAtLeast(0))
            }
            container.setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_OUTSIDE) {
                    hidePanel()
                    true
                } else {
                    false
                }
            }
            panelSignature = signature()
            container.addView(buildPanelContent())
            manager.addView(container, lp)
            panel = container
            panelLp = lp
        } catch (_: Throwable) {
            panel = null
        }
    }

    private fun hidePanel() {
        val p = panel ?: return
        panel = null
        page = "main"
        picked.clear()
        newName = ""
        newPass = ""
        joinPass = ""
        pending = ""
        panelLp = null
        panelClosedAt = SystemClock.uptimeMillis()
        try { wm?.removeView(p) } catch (_: Throwable) {}
    }

    /** Rebuild the panel only when what it shows has changed, so a button is never swapped mid-tap. */
    private fun refreshPanel() {
        val p = panel ?: return
        val sig = signature()
        if (sig != panelSignature) {
            panelSignature = sig
            p.removeAllViews()
            p.addView(buildPanelContent())
        }
    }

    private fun signature(): String {
        val st = VoiceHub.state.value
        // While typing, the page must not be rebuilt under the player's fingers (it would lose the text).
        if (page == "new" || page == "pw") return listOf(page, st.link, picked.toList(), st.groupResult?.nonce).joinToString("|")
        return listOf(st.link, st.call, st.room, st.ring, VoiceHub.muted.value, page, st.groups, st.directory, st.players, picked.toList(), st.groupResult?.nonce).joinToString("|")
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false) = TextView(ctx).apply {
        this.text = text
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

    private fun pill(text: String, bg: Int, onClick: () -> Unit) = TextView(ctx).apply {
        this.text = text
        textSize = 14f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setPadding(dp(10), dp(9), dp(10), dp(9))
        background = GradientDrawable().apply {
            cornerRadius = dp(10).toFloat()
            setColor(bg)
        }
        setOnClickListener { onClick() }
    }

    private fun row(vararg buttons: View) = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        for ((i, b) in buttons.withIndex()) {
            addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (i > 0) leftMargin = dp(6)
            })
        }
    }

    private fun openApp(tab: Int) {
        hidePanel()
        try {
            ctx.startActivity(
                Intent(ctx, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    .putExtra(MainActivity.EXTRA_TAB, tab),
            )
        } catch (_: Throwable) {
        }
    }

    private fun buildPanelContent(): View {
        if (page == "new") return buildNewGroupPage()
        if (page == "join") return buildJoinPage()
        if (page == "pw") return buildPasswordPage()
        val st = VoiceHub.state.value
        val me = prefs.userName
        val client = VoiceHub.client
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xF2102A43.toInt())
                setStroke(dp(1), 0xFF2EC4B6.toInt())
            }
        }
        val white = Color.WHITE
        val muted = 0xFF9FB3C8.toInt()
        val room = st.room
        val call = st.call
        val ring = st.ring
        val inCall = room != null || call?.state == "active"
        val muteLabel = ctx.getString(if (VoiceHub.muted.value) R.string.call_unmute else R.string.call_mute)
        val toggleMute = { VoiceHub.setMuted(!VoiceHub.muted.value); refreshPanelNow() }

        when {
            room != null -> {
                box.addView(label(ctx.getString(R.string.overlay_group, room.name), 15f, muted))
                box.addView(label(ctx.getString(R.string.overlay_with), 12f, muted))
                val others = room.members.filter { !it.equals(me, ignoreCase = true) }
                if (others.isEmpty()) box.addView(label(ctx.getString(R.string.overlay_alone), 17f, white, true))
                for (n in others) box.addView(label(n, 19f, white, true))
            }
            call != null && call.state == "active" -> {
                box.addView(label(ctx.getString(R.string.overlay_with), 12f, muted))
                box.addView(label(call.peer, 19f, white, true))
            }
            call != null -> {
                box.addView(label(call.peer, 19f, white, true))
                box.addView(label(ctx.getString(if (call.state == "ringing_in") R.string.call_incoming else R.string.call_calling), 13f, muted))
            }
            else -> {
                box.addView(label(ctx.getString(R.string.overlay_idle), 16f, white, true))
                if (st.link != Link.CONNECTED) {
                    box.addView(label(ctx.getString(R.string.status_disconnected), 13f, 0xFFDC2626.toInt()))
                }
            }
        }

        if (ring != null && room == null && call == null) {
            box.addView(space(8))
            box.addView(label(ctx.getString(R.string.groups_started, ring.from, ring.name), 14f, white))
            box.addView(space(6))
            box.addView(row(
                pill(ctx.getString(R.string.groups_dismiss), 0xFF334155.toInt()) { VoiceHub.dismissRing() },
                pill(ctx.getString(R.string.groups_join), 0xFF16A34A.toInt()) { client?.groupJoin(ring.id); hidePanel() },
            ))
        }

        box.addView(space(10))
        if (inCall) {
            box.addView(row(
                pill(muteLabel, 0xFF334155.toInt()) { toggleMute() },
                pill(ctx.getString(if (room != null) R.string.room_leave else R.string.call_hangup), 0xFFDC2626.toInt()) {
                    if (room != null) client?.groupCallLeave() else call?.let { client?.callEnd(it.peer) }
                    hidePanel()
                },
            ))
            box.addView(space(6))
        }
        // Groups stay inside this panel; the app opens only when the player presses "Open app".
        if (!inCall) {
            box.addView(row(
                pill(ctx.getString(R.string.overlay_create_group), 0xFF0F766E.toInt()) { picked.clear(); newName = ""; newPass = ""; goTo("new") },
                pill(ctx.getString(R.string.overlay_join_group), 0xFF16A34A.toInt()) { client?.groupList(); goTo("join") },
            ))
            box.addView(space(6))
        }
        box.addView(row(pill(ctx.getString(R.string.overlay_open), 0xFF334155.toInt()) { openApp(0) }))
        return box
    }

    private fun goTo(p: String) {
        page = p
        setTyping(p == "new" || p == "pw")
        refreshPanelNow()
    }

    /** A window that must not take focus (so the game keeps working) cannot show a keyboard, so it takes focus only while typing. */
    private fun setTyping(on: Boolean) {
        val c = panel ?: return
        val lp = panelLp ?: return
        lp.flags = if (on) WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
        @Suppress("DEPRECATION")
        lp.softInputMode = if (on) WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN else 0
        try { wm?.updateViewLayout(c, lp) } catch (_: Throwable) {}
    }

    private fun panelBox() = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            cornerRadius = dp(16).toFloat()
            setColor(0xF2102A43.toInt())
            setStroke(dp(1), 0xFF2EC4B6.toInt())
        }
    }

    private fun field(hint: String, value: String, password: Boolean, onChange: (String) -> Unit) = EditText(ctx).apply {
        this.hint = hint
        setText(value)
        setSelection(value.length)
        textSize = 15f
        setTextColor(Color.WHITE)
        setHintTextColor(0xFF7C8DA0.toInt())
        isSingleLine = true
        inputType = InputType.TYPE_CLASS_TEXT or
            (if (password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_CAP_WORDS)
        setPadding(dp(10), dp(8), dp(10), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(0xFF0B1F33.toInt())
            setStroke(dp(1), 0xFF334155.toInt())
        }
        addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun onTextChanged(a: CharSequence?, b: Int, c: Int, d: Int) {}
            override fun afterTextChanged(e: Editable?) { onChange(e?.toString().orEmpty()) }
        })
    }

    /** The server's last answer to something done on this page (for example "Wrong password"). */
    private fun answerLine(box: LinearLayout) {
        val r = VoiceHub.state.value.groupResult ?: return
        if (r.nonce == resultBase || r.ok) return
        box.addView(space(6))
        box.addView(label(r.msg, 13f, 0xFFF87171.toInt()))
    }

    /** New group: a name and an optional password, and optionally people to add straight away. */
    private fun buildNewGroupPage(): View {
        val st = VoiceHub.state.value
        val client = VoiceHub.client
        val me = prefs.userName
        val box = panelBox()
        val white = Color.WHITE
        val muted = 0xFF9FB3C8.toInt()
        box.addView(label(ctx.getString(R.string.overlay_create_group), 16f, white, true))
        box.addView(space(8))
        box.addView(field(ctx.getString(R.string.groups_name_hint), newName, false) { newName = it })
        box.addView(space(6))
        box.addView(field(ctx.getString(R.string.overlay_password_optional), newPass, true) { newPass = it })
        val others = st.players.filter { !it.name.equals(me, ignoreCase = true) && (it.online || it.inGame) }
        if (others.isNotEmpty()) {
            box.addView(space(8))
            box.addView(label(ctx.getString(R.string.overlay_pick), 12f, muted))
            for (pl in others.take(4)) {
                val on = pl.name in picked
                box.addView(space(4))
                box.addView(pill((if (on) "\u2713  " else "") + pl.name, if (on) 0xFF16A34A.toInt() else 0xFF334155.toInt()) {
                    if (on) picked.remove(pl.name) else picked.add(pl.name)
                    refreshPanelNow()
                })
            }
        }
        answerLine(box)
        box.addView(space(10))
        box.addView(row(
            pill(ctx.getString(R.string.overlay_back), 0xFF334155.toInt()) { goTo("main") },
            pill(ctx.getString(R.string.groups_create), 0xFF16A34A.toInt()) {
                val name = newName.trim().ifEmpty { ctx.getString(R.string.overlay_group_name, me) }
                resultBase = VoiceHub.state.value.groupResult?.nonce ?: 0L
                pending = "create"
                client?.groupCreate(name, picked.toList(), newPass)
            },
        ))
        return box
    }

    /** Every group on the server. Protected ones ask for the password; the others open straight away. */
    private fun buildJoinPage(): View {
        val st = VoiceHub.state.value
        val client = VoiceHub.client
        val box = panelBox()
        val white = Color.WHITE
        val muted = 0xFF9FB3C8.toInt()
        val mine = st.groups.map { it.id }.toSet()
        box.addView(label(ctx.getString(R.string.overlay_join_group), 16f, white, true))
        box.addView(space(4))
        if (st.directory.isEmpty()) box.addView(label(ctx.getString(R.string.groups_all_none), 13f, muted))
        for (d in st.directory.take(6)) {
            box.addView(space(6))
            val tag = ctx.getString(if (d.locked) R.string.overlay_protected else R.string.overlay_not_protected)
            val bg = if (d.locked) 0xFF7C2D12.toInt() else 0xFF14532D.toInt()
            val line = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(bg) }
                addView(label(d.name, 15f, white, true))
                addView(label(tag + "  \u00B7  " + ctx.getString(R.string.groups_count, d.count), 12f, 0xFFD1D5DB.toInt()))
                setOnClickListener {
                    when {
                        d.id in mine -> { client?.groupJoin(d.id); goTo("main") } // already a member: go straight to the voice
                        d.locked -> { joinTarget = d; joinPass = ""; resultBase = st.groupResult?.nonce ?: 0L; goTo("pw") }
                        else -> {
                            resultBase = st.groupResult?.nonce ?: 0L
                            pending = "enter:" + d.id
                            client?.groupEnter(d.id, "")
                        }
                    }
                }
            }
            box.addView(line)
        }
        if (st.directory.size > 6) box.addView(label(ctx.getString(R.string.overlay_more), 12f, muted))
        answerLine(box)
        box.addView(space(10))
        box.addView(row(
            pill(ctx.getString(R.string.overlay_back), 0xFF334155.toInt()) { goTo("main") },
            pill(ctx.getString(R.string.groups_refresh), 0xFF0F766E.toInt()) { client?.groupList() },
        ))
        return box
    }

    private fun buildPasswordPage(): View {
        val client = VoiceHub.client
        val d = joinTarget
        val box = panelBox()
        box.addView(label(d?.name.orEmpty(), 16f, Color.WHITE, true))
        box.addView(label(ctx.getString(R.string.overlay_protected), 12f, 0xFFFDBA74.toInt()))
        box.addView(space(8))
        box.addView(field(ctx.getString(R.string.overlay_password), joinPass, true) { joinPass = it })
        answerLine(box)
        box.addView(space(10))
        box.addView(row(
            pill(ctx.getString(R.string.overlay_back), 0xFF334155.toInt()) { goTo("join") },
            pill(ctx.getString(R.string.groups_enter), 0xFF16A34A.toInt()) {
                if (d != null) {
                    resultBase = VoiceHub.state.value.groupResult?.nonce ?: 0L
                    pending = "enter:" + d.id
                    client?.groupEnter(d.id, joinPass)
                }
            },
        ))
        return box
    }

    /** The server answered a create or a join: on success carry on (join the voice, or show the list), on failure the page shows why. */
    private fun handleGroupAnswer() {
        if (pending.isEmpty()) return
        val r = VoiceHub.state.value.groupResult ?: return
        if (r.nonce == resultBase) return
        val action = pending
        pending = ""
        if (!r.ok) return
        val client = VoiceHub.client
        if (action == "create") {
            picked.clear()
            client?.groupList()
            goTo("join")
        } else if (action.startsWith("enter:")) {
            client?.groupJoin(action.removePrefix("enter:")) // joined as a member: now into the voice room
            goTo("main")
        }
    }

    private fun space(h: Int) = View(ctx).apply { layoutParams = LinearLayout.LayoutParams(1, dp(h)) }

    private fun refreshPanelNow() {
        panelSignature = ""
        refreshPanel()
    }

    fun hide() {
        main.post {
            main.removeCallbacks(poll)
            hidePanel()
            try { view?.let { wm?.removeView(it) } } catch (_: Throwable) {}
            view = null
            VoiceHub.diag.value = VoiceHub.diag.value.copy(overlayShown = false)
        }
    }

    companion object {
        /** A context in the language picked in the app, because the service has no activity locale. */
        private fun localized(base: Context): Context {
            val tag = Prefs(base).languageTag
            if (tag.isBlank()) return base
            val cfg = Configuration(base.resources.configuration)
            cfg.setLocale(Locale.forLanguageTag(tag))
            return base.createConfigurationContext(cfg)
        }
    }
}
