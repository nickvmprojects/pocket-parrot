package com.nickvm.pocketparrot

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.random.Random

/**
 * v0.13: the auto-clicker (silver-haired kid, charcoal cap with a big red crosshair).
 * Tap him → the screen dims, tap a spot → he taps it over and over → touch him to stop.
 * He also stops at the click or time limit, when the app changes, when the screen locks or turns.
 *
 * Taps go through [CaptureService] (accessibility `dispatchGesture`). Android cancels any touch in
 * progress when a gesture is dispatched, so he stops on finger DOWN ([onTouchDown]), not on release.
 * The aiming screen and the marker are accessibility overlays: trusted windows, so Android doesn't
 * block taps that pass through the marker. No API calls. Spec: HANDOFF_v0.13-auto-clicker.md.
 */
object ClickerCompanion : CompanionModule {
    override val id = "clicker"
    override val label = "Auto-clicker"
    override val inputLanguage = "en" // never listens

    override val frames: Map<String, Int> = mapOf(
        "idle" to R.drawable.bubble_clk_idle_01,
        "blink" to R.drawable.bubble_clk_blink_01,
        "listen1" to R.drawable.bubble_clk_listen_01,
        "listen2" to R.drawable.bubble_clk_listen_02,
        "speak2" to R.drawable.bubble_clk_speak_02,
        "speak3" to R.drawable.bubble_clk_speak_03,
        "think" to R.drawable.bubble_clk_think_01,
        "done" to R.drawable.bubble_clk_done_01,
        "error" to R.drawable.bubble_clk_error_01,
        "fire" to R.drawable.bubble_clk_fire_01,
    )

    private const val AIM_TIMEOUT_MS = 30_000L
    private const val START_DELAY_MS = 400L // let the aiming screen clear before the first tap
    private const val FIRE_MS = 110L
    private const val VARY = 0.2
    private const val RESULT_MS = 3_000L

    private val main = Handler(Looper.getMainLooper())

    /** One clicking session. */
    private class Run(val host: CompanionHost, val x: Float, val y: Float, val bounds: Rect) {
        val interval = ClickerStore.intervalMs(host.context).toLong()
        val vary = ClickerStore.vary(host.context)
        val maxClicks = ClickerStore.maxClicks(host.context)
        val maxMs = ClickerStore.maxMinutes(host.context) * 60_000L
        val startedAt = SystemClock.uptimeMillis() + START_DELAY_MS
        var next = startedAt
        var clicks = 0
        var inFlight = false
        var marker: View? = null
        var screenOff: BroadcastReceiver? = null
    }

    private var aim: AimView? = null
    private var card: View? = null
    private var run: Run? = null

    private fun busy() = aim != null || card != null || run != null

    // ------------------------------------------------------------------ CompanionModule

    override fun onSpeech(host: CompanionHost, text: String, endedEarly: Boolean) {
        host.setBubbleState(BubbleState.IDLE) // not reached: he never listens
    }

    override fun onTapInstead(host: CompanionHost): Boolean {
        val svc = CaptureService.instance
        if (svc == null || !svc.canTap()) showSetup(host) else startAim(host, svc)
        return true
    }

    override fun canStartListening(host: CompanionHost) = !busy()

    /** A tap while busy that didn't come through [onTouchDown] (settings card up, or TalkBack). */
    override fun onBlocked(host: CompanionHost) {
        host.haptic(confirm = false)
        if (run != null) stop("Stopped") else reset(host)
    }

    override fun onTouchDown(host: CompanionHost): Boolean {
        if (run == null) return false
        host.haptic(confirm = true)
        stop("Stopped")
        return true
    }

    override fun onInterrupt(host: CompanionHost) {
        stop(null)
        reset(host)
        main.removeCallbacks(clearResult)
        host.setCaption(null)
    }

    /** Closes the aiming screen and the card. */
    private fun reset(host: CompanionHost) {
        closeAim()
        if (card != null) {
            card = null
            host.dismissCompanionCard()
        }
    }

    // ------------------------------------------------------------------ aiming

    private val aimTimeout = Runnable { closeAim() }

    private fun startAim(host: CompanionHost, svc: CaptureService) {
        reset(host)
        main.removeCallbacks(clearResult)
        host.setCaption(null)
        host.setBubbleState(BubbleState.IDLE)
        val bubble = host.bubbleBounds() ?: return
        val v = AimView(
            svc, bubble,
            onPick = { x, y -> closeAim(); start(host, x, y) },
            onBubble = { closeAim(); host.haptic(confirm = false); host.countBubbleTap() },
            onSettings = { closeAim(); showSettings(host) },
        )
        val wm = svc.getSystemService(WindowManager::class.java)
        val p = overlay(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, touchable = true)
        if (runCatching { wm.addView(v, p) }.isFailure) {
            // Posted: the host hides its own card right after onTapInstead returns.
            main.post { host.showError("Couldn't show the aiming screen. Turn the accessibility service off and on.") }
            return
        }
        aim = v
        host.haptic(confirm = true)
        v.announceForAccessibility("Pick a spot")
        main.postDelayed(aimTimeout, AIM_TIMEOUT_MS)
    }

    private fun closeAim() {
        main.removeCallbacks(aimTimeout)
        val v = aim ?: return
        aim = null
        remove(v)
    }

    private fun remove(v: View) {
        runCatching { v.context.getSystemService(WindowManager::class.java).removeView(v) }
    }

    private fun overlay(w: Int, h: Int, touchable: Boolean) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            (if (touchable) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        fitInsetsTypes = 0 // the whole screen: x/y are screen coordinates, same as the gesture's
    }

    // ------------------------------------------------------------------ clicking

    private fun screen(c: Context): Rect = c.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds

    private fun start(host: CompanionHost, x: Float, y: Float) {
        val svc = CaptureService.instance ?: return showSetup(host)
        stop(null)
        val r = Run(host, x, y, Rect(screen(svc)))
        run = r
        val size = CardKit.dp(svc, 40)
        val m = MarkerView(svc)
        val p = overlay(size, size, touchable = false).apply {
            this.x = (x - size / 2f).toInt()
            this.y = (y - size / 2f).toInt()
        }
        if (runCatching { svc.getSystemService(WindowManager::class.java).addView(m, p) }.isSuccess) r.marker = m
        svc.onAppChanged = { if (run === r) stop("App changed") }
        val rec = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) { if (run === r) stop("Screen off") }
        }
        // Only the system can send SCREEN_OFF.
        if (runCatching {
                host.context.registerReceiver(rec, IntentFilter(Intent.ACTION_SCREEN_OFF), Context.RECEIVER_NOT_EXPORTED)
            }.isSuccess) r.screenOff = rec
        host.haptic(confirm = true)
        refreshCaption(r)
        main.postAtTime(clickTick, r.next)
        main.postDelayed(captionTick, 1_000)
        if (r.maxMs > 0) main.postAtTime(timeUp, r.startedAt + r.maxMs)
    }

    private val timeUp = Runnable { stop("Time's up", limit = true) }

    private val clickTick = object : Runnable {
        override fun run() {
            val r = run ?: return
            val svc = CaptureService.instance
            if (!r.host.isAlive() || svc == null) return stop("Stopped")
            if (screen(svc) != r.bounds) return stop("Screen turned")
            // Exact pace: each click is timed from the previous target, so small delays don't add up.
            val gap = if (r.vary) (r.interval * (1 + Random.nextDouble(-VARY, VARY))).toLong() else r.interval
            r.next = maxOf(r.next + gap, SystemClock.uptimeMillis() + 50)
            main.postAtTime(this, r.next)
            if (r.inFlight) return
            r.inFlight = true
            val sent = svc.tap(r.x, r.y) { completed ->
                r.inFlight = false
                if (run !== r || !completed) return@tap // cancelled = Nicholas was touching the screen
                r.clicks++
                refreshCaption(r)
                if (r.maxClicks > 0 && r.clicks >= r.maxClicks) stop("Done", limit = true)
            }
            if (sent) r.host.flashFrame("fire", FIRE_MS) else stop("Couldn't tap")
        }
    }

    private val captionTick = object : Runnable {
        override fun run() {
            val r = run ?: return
            refreshCaption(r)
            main.postDelayed(this, 1_000)
        }
    }

    private fun refreshCaption(r: Run) {
        val n = if (r.maxClicks > 0) "${r.clicks}/${r.maxClicks}" else "${r.clicks}"
        val t = if (r.maxMs > 0) {
            val left = ((r.startedAt + r.maxMs - SystemClock.uptimeMillis()).coerceIn(0, r.maxMs) + 999) / 1000
            String.format(Locale.US, " · %d:%02d", left / 60, left % 60)
        } else ""
        r.host.setCaption(n + t)
    }

    /** Ends the session. [reason] shows under him for a moment; null = silently. */
    private fun stop(reason: String?, limit: Boolean = false) {
        val r = run ?: return
        run = null
        main.removeCallbacks(clickTick)
        main.removeCallbacks(captionTick)
        main.removeCallbacks(timeUp)
        CaptureService.instance?.onAppChanged = null
        r.marker?.let { remove(it) }
        r.screenOff?.let { rec -> runCatching { r.host.context.unregisterReceiver(rec) } }
        if (!r.host.isAlive()) return
        if (reason == null) {
            r.host.setCaption(null)
            return
        }
        r.host.setCaption("$reason · ${r.clicks}")
        r.host.setBubbleState(if (limit) BubbleState.DONE else BubbleState.IDLE)
        if (limit) r.host.haptic(confirm = true)
        resultHost = r.host
        main.removeCallbacks(clearResult)
        main.postDelayed(clearResult, RESULT_MS)
    }

    private var resultHost: CompanionHost? = null
    private val clearResult = Runnable {
        val h = resultHost ?: return@Runnable
        resultHost = null
        if (!h.isAlive() || run != null || Crew.active(h.context).id != id) return@Runnable
        h.setCaption(null)
        if (!busy()) h.setBubbleState(BubbleState.IDLE)
    }

    // ------------------------------------------------------------------ cards

    private fun showSetup(host: CompanionHost) {
        val c = host.context
        val on = CaptureService.enabled(c)
        val shell = CardKit.shell(c, onClose = { reset(host) })
        val col = shell.col
        col.addView(CardKit.text(c, 16f, CardKit.WHITE, bold = true).apply {
            text = if (on) "Turn the service off and on" else "Let me tap the screen"
        })
        col.addView(CardKit.text(c, 13f, CardKit.SOFT).apply {
            text = if (on) "Tapping is new in this version. Settings → Accessibility → Pocket Parrot screenshot capture: " +
                "switch it off, then on again, so Android gives it the new permission."
            else "Settings → Accessibility → Pocket Parrot screenshot capture → On. " +
                "If the switch is greyed out: App info → ⋮ → Allow restricted settings, then try again."
            setPadding(0, CardKit.dp(c, 4), 0, CardKit.dp(c, 8))
        })
        col.addView(CardKit.pill(c, "Open Accessibility", "Open Accessibility settings", primary = true).apply {
            setOnClickListener {
                reset(host)
                runCatching {
                    c.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
            }
        })
        card = shell.frame
        host.showCompanionCard(shell.frame)
    }

    private fun showSettings(host: CompanionHost) {
        val c = host.context
        val shell = CardKit.shell(c, onClose = { reset(host) })
        val col = shell.col
        col.addView(CardKit.text(c, 16f, CardKit.WHITE, bold = true).apply { text = "Auto-clicker" })
        val list = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        list.addView(setting(c, "Every", listOf(500, 1_000, 5_000, 30_000), ::seconds,
            { ClickerStore.intervalMs(c) }, { ClickerStore.setIntervalMs(c, it) }) { v, up ->
            val at = if (up) v else v - 1
            v + (if (up) 1 else -1) * (if (at < 2_000) 100 else if (at < 10_000) 500 else 1_000)
        })
        list.addView(setting(c, "Click limit", listOf(10, 50, 100, 0), { if (it == 0) "None" else "$it" },
            { ClickerStore.maxClicks(c) }, { ClickerStore.setMaxClicks(c, it) }) { v, up ->
            val at = if (up) v else v - 1
            v + (if (up) 1 else -1) * (if (at < 20) 1 else if (at < 100) 5 else if (at < 1_000) 10 else 100)
        })
        list.addView(setting(c, "Time limit", listOf(1, 5, 15, 0), { if (it == 0) "None" else "$it min" },
            { ClickerStore.maxMinutes(c) }, { ClickerStore.setMaxMinutes(c, it) }) { v, up -> v + (if (up) 1 else -1) })
        val vary = CardKit.pill(c, "", "Vary timing", primary = false)
        fun showVary() {
            val on = ClickerStore.vary(c)
            vary.text = if (on) "Vary timing: on (±20%)" else "Vary timing: off (exact)"
            vary.contentDescription = vary.text
            vary.background = CardKit.pillBg(c, primary = false, selected = on)
        }
        showVary()
        vary.setOnClickListener { ClickerStore.setVary(c, !ClickerStore.vary(c)); showVary() }
        list.addView(vary, LinearLayout.LayoutParams(-1, -2).apply { topMargin = CardKit.dp(c, 12) })
        col.addView(CardKit.capped(c, 330, list))
        col.addView(CardKit.pill(c, "Pick a spot", "Pick a spot to click", primary = true).apply {
            setOnClickListener {
                reset(host)
                val svc = CaptureService.instance
                if (svc != null && svc.canTap()) startAim(host, svc) else showSetup(host)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = CardKit.dp(c, 10) })
        card = shell.frame
        host.showCompanionCard(shell.frame)
    }

    private fun seconds(ms: Int): String =
        if (ms % 1_000 == 0) "${ms / 1_000} s" else String.format(Locale.US, "%.1f s", ms / 1_000f)

    /** Label, − value + (hold to keep going) and a row of quick choices. */
    private fun setting(
        c: Context, name: String, presets: List<Int>, show: (Int) -> String,
        get: () -> Int, set: (Int) -> Unit, step: (Int, Boolean) -> Int,
    ): View {
        val box = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL; setPadding(0, CardKit.dp(c, 10), 0, 0) }
        val value = CardKit.text(c, 16f, CardKit.WHITE, bold = true).apply { gravity = Gravity.CENTER }
        val chips = mutableListOf<Pair<TextView, Int>>()
        fun refresh() {
            val v = get()
            value.text = show(v)
            chips.forEach { (chip, n) -> chip.background = CardKit.pillBg(c, primary = false, selected = n == v) }
        }
        fun change(up: Boolean) { set(step(get(), up)); refresh() }
        fun stepper(sign: String, up: Boolean) =
            CardKit.pill(c, sign, "$name ${if (up) "more" else "less"}", primary = false).apply {
                setOnClickListener { change(up) }
                setOnLongClickListener { v ->
                    val again = object : Runnable {
                        override fun run() {
                            if (!v.isPressed || !v.isAttachedToWindow) return
                            change(up)
                            v.postDelayed(this, 80)
                        }
                    }
                    again.run()
                    true
                }
            }
        val top = CardKit.row(c)
        top.addView(CardKit.text(c, 14f, CardKit.SOFT).apply { text = name }, LinearLayout.LayoutParams(0, -2, 1f))
        top.addView(stepper("−", false))
        top.addView(value, LinearLayout.LayoutParams(CardKit.dp(c, 76), -2))
        top.addView(stepper("+", true))
        box.addView(top)
        val row = CardKit.row(c)
        presets.forEachIndexed { i, n ->
            val chip = CardKit.pill(c, show(n), "$name ${show(n)}", primary = false).apply {
                textSize = 13f
                setPadding(0, 0, 0, 0)
                setOnClickListener { set(n); refresh() }
            }
            chips += chip to n
            row.addView(chip, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) marginStart = CardKit.dp(c, 6) })
        }
        box.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = CardKit.dp(c, 6) })
        refresh()
        return box
    }

    // ------------------------------------------------------------------ views

    private fun drawCrosshair(canvas: Canvas, cx: Float, cy: Float, r: Float, paint: Paint) {
        // Red over a white edge, so it shows on any background. The centre stays open.
        for (pass in 0..1) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = r * (if (pass == 0) 0.34f else 0.18f)
            paint.color = if (pass == 0) 0xCCFFFFFF.toInt() else 0xFFE8302C.toInt()
            canvas.drawCircle(cx, cy, r * 0.62f, paint)
            for ((dx, dy) in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                canvas.drawLine(cx + dx * r * 0.36f, cy + dy * r * 0.36f, cx + dx * r * 0.9f, cy + dy * r * 0.9f, paint)
            }
        }
    }

    private class MarkerView(c: Context) : View(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        override fun onDraw(canvas: Canvas) = drawCrosshair(canvas, width / 2f, height / 2f, width / 2f, paint)
    }

    /** Full-screen dimmed layer. It takes the aiming tap, so the app underneath never gets it. */
    @SuppressLint("ViewConstructor")
    private class AimView(
        c: Context, private val bubble: Rect,
        private val onPick: (Float, Float) -> Unit,
        private val onBubble: () -> Unit,
        onSettings: () -> Unit,
    ) : FrameLayout(c) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val hole = RectF()
        private val origin = IntArray(2)
        private val panel = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        private var fx = -1f
        private var fy = -1f
        private var finished = false

        init {
            setWillNotDraw(false)
            contentDescription = "Pick a spot to click"
            panel.addView(CardKit.text(c, 17f, CardKit.WHITE, bold = true).apply { text = "Pick a spot" })
            panel.addView(CardKit.text(c, 13f, CardKit.SOFT).apply { text = "Tap me to cancel" })
            panel.addView(CardKit.pill(c, "⚙ Settings", "Auto-clicker settings", primary = false).apply {
                background = CardKit.shell(c, null).frame.background
                setOnClickListener { if (!finished) { finished = true; onSettings() } }
            }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = CardKit.dp(c, 6) })
            addView(panel, LayoutParams(-2, -2))
        }

        override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
            super.onLayout(changed, l, t, r, b)
            getLocationOnScreen(origin)
            hole.set(bubble)
            hole.offset(-origin[0].toFloat(), -origin[1].toFloat())
            // Beside him, on the side with room.
            val gap = CardKit.dp(context, 12)
            val x = if (hole.centerX() > width / 2f) hole.left - gap - panel.width else hole.right + gap
            panel.x = x.coerceIn(0f, maxOf(0f, (width - panel.width).toFloat()))
            panel.y = (hole.centerY() - panel.height / 2f).coerceIn(0f, maxOf(0f, (height - panel.height).toFloat()))
        }

        override fun onDraw(canvas: Canvas) {
            canvas.save()
            canvas.clipOutRect(hole)
            canvas.drawColor(0x73000000)
            canvas.restore()
            if (fx >= 0) drawCrosshair(canvas, fx, fy, CardKit.dp(context, 28).toFloat(), paint)
        }

        @SuppressLint("ClickableViewAccessibility")
        override fun onTouchEvent(ev: MotionEvent): Boolean {
            if (finished) return true
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val on = hole.contains(ev.x, ev.y)
                    fx = if (on) -1f else ev.x
                    fy = ev.y
                    invalidate()
                }
                MotionEvent.ACTION_CANCEL -> { fx = -1f; invalidate() }
                MotionEvent.ACTION_UP -> {
                    finished = true
                    if (hole.contains(ev.x, ev.y)) onBubble()
                    else onPick(maxOf(0f, ev.x + origin[0]), maxOf(0f, ev.y + origin[1]))
                }
            }
            return true
        }
    }
}
