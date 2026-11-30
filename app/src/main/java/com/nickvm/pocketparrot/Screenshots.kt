package com.nickvm.pocketparrot

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * v0.10: the Screenshots companion (hatless kid, chestnut hair, boxy camera on a neck strap).
 * Captures screenshots as references for other projects and art, then files each batch from a
 * short description on its review page ([ShotsActivity]).
 *
 * On the bubble: tap → card with Capture (and Review (N) if shots wait). Capture hides every
 * overlay, takes the screenshot ([CaptureService]) and shows a preview with Ok / Discard (two taps
 * each). After Ok: Done (opens the review page) or More (the card hides; only a small floating
 * camera button stays for the next captures). While any of this is up the bubble is locked (no
 * listening, no fan); 7 taps still close, and nothing kept is lost.
 * Spec: HANDOFF_v0.10-screenshot-companion.md. Art: ART_screenshots-frames_v0.1.md.
 */
object ScreenshotsCompanion : CompanionModule {
    override val id = "screenshots"
    override val label = "Screenshots"
    override val inputLanguage = "en" // the bubble doesn't listen for him; the review page has its own mic

    override val frames: Map<String, Int> = mapOf(
        "idle" to R.drawable.bubble_shot_idle_01,
        "blink" to R.drawable.bubble_shot_blink_01,
        "listen1" to R.drawable.bubble_shot_listen_01,
        "listen2" to R.drawable.bubble_shot_listen_02,
        "speak2" to R.drawable.bubble_shot_speak_02,
        "speak3" to R.drawable.bubble_shot_speak_03,
        "think" to R.drawable.bubble_shot_think_01,
        "done" to R.drawable.bubble_shot_done_01,
        "error" to R.drawable.bubble_shot_error_01,
    )

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "shots-io") }
    private const val HIDE_SETTLE_MS = 120L

    private enum class Mode { MENU, PREVIEW, NEXT, SETUP }

    private class Card(val shell: CardKit.Shell, val twoTap: CardKit.TwoTap, val mode: Mode) {
        lateinit var status: TextView
    }

    private var card: Card? = null
    private var floating: View? = null
    private var floatingParams: WindowManager.LayoutParams? = null
    private var capturing = false
    /** The shot shown in the preview (status PREVIEW). */
    private var previewId: String? = null
    /** Set by the review page's "Capture more": open the card next time the bubble is idle with him. */
    @Volatile private var openCardWhenIdle = false
    private var lastHost: CompanionHost? = null

    private fun sessionUp() = card != null || floating != null || capturing

    override fun onSpeech(host: CompanionHost, text: String, endedEarly: Boolean) {
        host.setBubbleState(BubbleState.IDLE) // not reached: onTapInstead handles the tap
    }

    override fun onTapInstead(host: CompanionHost): Boolean {
        lastHost = host
        if (sessionUp()) return true
        // A preview left open when the app was closed: keep it in the queue (nothing is lost).
        if (previewId == null) ShotsStore.previews(host.context).forEach { ShotsStore.setStatus(host.context, it.getString("id"), ShotsStore.QUEUED) }
        openCard(host, Mode.MENU)
        return true
    }

    override fun canStartListening(host: CompanionHost) = !sessionUp()

    override fun onBlocked(host: CompanionHost) {
        lastHost = host
        host.haptic(confirm = false)
        if (capturing) return
        if (floating != null && card == null) {
            // In "More" mode a bubble tap brings back Done / More.
            hideFloating()
            openCard(host, if (previewId != null) Mode.PREVIEW else Mode.NEXT)
            return
        }
        card?.let {
            setStatus(it, "Use the card first, or ✕ to close it", CardKit.AMBER)
            it.shell.frame.announceForAccessibility("Use the card first, or close it")
        }
    }

    override fun onIdle(host: CompanionHost) {
        lastHost = host
        if (openCardWhenIdle && !sessionUp()) {
            openCardWhenIdle = false
            openCard(host, Mode.MENU)
        }
    }

    override fun onInterrupt(host: CompanionHost) {
        // A shot still in preview is kept (it waits on the review page); nothing is lost.
        previewId?.let { id -> io.execute { runCatching { ShotsStore.setStatus(host.context, id, ShotsStore.QUEUED) } } }
        previewId = null
        hideFloating()
        closeCard(host, dismiss = true)
    }

    override fun badge(c: Context): Int = ShotsStore.queuedFast(c)

    /** Review page → "Capture more": show the capture card on the bubble. */
    fun requestCaptureCard(c: Context) {
        val host = lastHost
        if (BubbleService.running && host != null && host.isAlive() && Crew.active(c).id == id) {
            if (!sessionUp()) openCard(host, Mode.MENU)
            return
        }
        openCardWhenIdle = true
        if (Crew.active(c).id != id) Prefs.setActiveCompanion(c, id) // the bubble swaps to him, then calls onIdle
        if (!BubbleService.running) {
            c.startForegroundService(Intent(c, BubbleService::class.java))
        }
    }

    // ------------------------------------------------------------------ card

    private fun openCard(host: CompanionHost, mode: Mode) {
        val c = host.context
        closeCard(host, dismiss = false)
        if (mode != Mode.SETUP && !CaptureService.enabled(c)) return openCard(host, Mode.SETUP)
        val closeAction: (() -> Unit)? = if (mode == Mode.PREVIEW) null else ({ endSession(host) })
        val jc = Card(CardKit.shell(c, onClose = closeAction), CardKit.TwoTap(c) { host.haptic(false) }, mode)
        card = jc
        val col = jc.shell.col
        val title = CardKit.text(c, 16f, CardKit.WHITE, bold = true)
        col.addView(title)
        jc.status = CardKit.text(c, 12f, CardKit.DIM).apply {
            setPadding(0, CardKit.dp(c, 6), 0, 0)
            visibility = View.GONE
        }
        val buttons = CardKit.row(c).apply { setPadding(0, CardKit.dp(c, 8), 0, 0) }
        val waiting = ShotsStore.queuedFast(c)
        when (mode) {
            Mode.MENU -> {
                title.text = "Screenshots"
                col.addView(CardKit.text(c, 13f, CardKit.SOFT).apply {
                    text = "Tap Capture to grab what's on screen. The bubble and this card hide for the shot."
                    setPadding(0, CardKit.dp(c, 4), 0, 0)
                })
                val cap = CardKit.pill(c, "📷 Capture", "Capture the screen", primary = true)
                cap.setOnClickListener { capture(host) }
                buttons.addView(CardKit.spaced(cap, c))
                if (waiting > 0) {
                    val rev = CardKit.pill(c, "Review ($waiting)", "Review $waiting waiting screenshots", primary = false)
                    rev.setOnClickListener { openReview(host) }
                    buttons.addView(rev)
                }
            }
            Mode.PREVIEW -> {
                title.text = "Keep this one?"
                val shot = previewId?.let { pid -> ShotsStore.previews(c).firstOrNull { it.optString("id") == pid } }
                val img = ImageView(c).apply {
                    adjustViewBounds = true
                    scaleType = ImageView.ScaleType.FIT_CENTER
                    contentDescription = "Screenshot preview"
                    setPadding(0, CardKit.dp(c, 6), 0, 0)
                }
                col.addView(img, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, CardKit.dp(c, 200)))
                if (shot != null) io.execute {
                    val bmp = ShotsStore.thumbnail(c, shot, 720)
                    main.post { if (card === jc) img.setImageBitmap(bmp) }
                }
                val ok = CardKit.pill(c, "Ok", "Keep this screenshot", primary = true)
                jc.twoTap.bind(ok, { card === jc }) { keep(host) }
                buttons.addView(CardKit.spaced(ok, c))
                val discard = CardKit.pill(c, "Discard", "Discard this screenshot", primary = false)
                jc.twoTap.bind(discard, { card === jc }) { discardPreview(host) }
                buttons.addView(discard)
                setStatus(jc, if (CardKit.talkBackOn(c)) "" else "Tap Ok or Discard twice.")
            }
            Mode.NEXT -> {
                title.text = "Saved ✓ · $waiting waiting"
                col.addView(CardKit.text(c, 13f, CardKit.SOFT).apply {
                    text = "Done opens the review page. More hides this card and leaves a small camera button for the next shots."
                    setPadding(0, CardKit.dp(c, 4), 0, 0)
                })
                val done = CardKit.pill(c, "Done", "Done: review the screenshots", primary = true)
                jc.twoTap.bind(done, { card === jc }) { openReview(host) }
                buttons.addView(CardKit.spaced(done, c))
                val more = CardKit.pill(c, "More", "Capture more screenshots", primary = false)
                jc.twoTap.bind(more, { card === jc }) { moreMode(host) }
                buttons.addView(more)
            }
            Mode.SETUP -> {
                title.text = "Turn on screenshot capture"
                col.addView(CardKit.text(c, 13f, CardKit.SOFT).apply {
                    text = "Settings → Accessibility → Pocket Parrot screenshot capture → On. " +
                        "If the switch is greyed out: App info → ⋮ → Allow restricted settings, then try again."
                    setPadding(0, CardKit.dp(c, 4), 0, 0)
                })
                val open = CardKit.pill(c, "Open Accessibility", "Open Accessibility settings", primary = true)
                open.setOnClickListener {
                    endSession(host)
                    runCatching {
                        c.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                }
                buttons.addView(open)
            }
        }
        col.addView(jc.status)
        col.addView(buttons)
        host.setBubbleState(if (mode == Mode.PREVIEW || mode == Mode.NEXT) BubbleState.DONE else BubbleState.IDLE)
        host.showCompanionCard(jc.shell.frame)
        jc.shell.frame.announceForAccessibility(title.text)
    }

    private fun setStatus(jc: Card, s: String, color: Int = CardKit.DIM) {
        jc.status.text = s
        jc.status.setTextColor(color)
        jc.status.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun closeCard(host: CompanionHost, dismiss: Boolean) {
        val jc = card ?: return
        card = null
        jc.twoTap.disarm()
        if (dismiss) host.dismissCompanionCard()
    }

    /** Close everything (✕): the bubble is free again. A preview can't be open here (no ✕ on it). */
    private fun endSession(host: CompanionHost) {
        hideFloating()
        closeCard(host, dismiss = true)
        host.setBubbleState(BubbleState.IDLE)
    }

    // ------------------------------------------------------------------ capture

    private fun capture(host: CompanionHost) {
        if (capturing || !host.isAlive()) return
        val c = host.context
        val svc = CaptureService.instance
        if (svc == null) {
            openCard(host, Mode.SETUP)
            return
        }
        capturing = true
        val jc = card
        host.setOverlaysHidden(true)
        floating?.visibility = View.INVISIBLE
        // Give the hidden windows ~2 frames to clear before the screenshot.
        main.postDelayed({
            svc.capture { result ->
                host.setOverlaysHidden(false)
                floating?.visibility = View.VISIBLE
                result.onSuccess { bmp ->
                    host.haptic(confirm = false)
                    io.execute {
                        val saved = runCatching { ShotsStore.addCapture(c, bmp) }
                        bmp.recycle()
                        main.post {
                            capturing = false
                            if (!host.isAlive()) return@post
                            saved.onSuccess { shot ->
                                previewId = shot.getString("id")
                                hideFloating()
                                openCard(host, Mode.PREVIEW)
                            }.onFailure { e -> captureFailed(host, jc, "Couldn't save the screenshot (${e.javaClass.simpleName}).") }
                        }
                    }
                }.onFailure { e ->
                    capturing = false
                    captureFailed(host, jc, e.message ?: "Couldn't take the screenshot.")
                }
            }
        }, HIDE_SETTLE_MS)
    }

    private fun captureFailed(host: CompanionHost, jc: Card?, message: String) {
        if (!host.isAlive()) return
        if (floating != null) hideFloating()
        val cur = card
        if (cur == null || cur !== jc) openCard(host, Mode.MENU)
        card?.let { setStatus(it, message, CardKit.RED) }
        host.setBubbleState(BubbleState.ERROR)
    }

    private fun keep(host: CompanionHost) {
        val c = host.context
        val id = previewId ?: return
        previewId = null
        host.haptic(confirm = true)
        io.execute {
            ShotsStore.setStatus(c, id, ShotsStore.QUEUED)
            main.post { if (host.isAlive()) openCard(host, Mode.NEXT) }
        }
    }

    private fun discardPreview(host: CompanionHost) {
        val c = host.context
        val id = previewId ?: return
        previewId = null
        io.execute {
            ShotsStore.setStatus(c, id, ShotsStore.DISCARDED)
            main.post { if (host.isAlive()) openCard(host, Mode.MENU) }
        }
    }

    private fun openReview(host: CompanionHost) {
        val c = host.context
        endSession(host)
        c.startActivity(
            Intent(c, ShotsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
    }

    // ------------------------------------------------------------------ "More": floating camera button

    private fun moreMode(host: CompanionHost) {
        closeCard(host, dismiss = true)
        host.setBubbleState(BubbleState.IDLE)
        showFloating(host)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun showFloating(host: CompanionHost) {
        val c = host.context
        hideFloating()
        val wm = c.getSystemService(WindowManager::class.java) ?: return
        val size = CardKit.dp(c, 56)
        val v = TextView(c).apply {
            text = "📷"
            contentDescription = "Capture the screen"
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xEE202124.toInt())
                setStroke(CardKit.dp(c, 2), CardKit.GREEN)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { capture(host) }
        }
        val screen = wm.currentWindowMetrics.bounds
        val p = WindowManager.LayoutParams(
            size, size, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val right = Prefs.bubbleRight(c)
            x = if (right) screen.width() - size - CardKit.dp(c, 12) else CardKit.dp(c, 12)
            val by = Prefs.bubbleY(c).let { if (it < 0) screen.height() / 3 else it }
            y = (by + CardKit.dp(c, 110)).coerceIn(0, screen.height() - size - CardKit.dp(c, 64))
        }
        // Drag to move; a short touch is a tap (Capture).
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var moved = false
        v.setOnTouchListener { view, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { downX = ev.rawX; downY = ev.rawY; startX = p.x; startY = p.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX; val dy = ev.rawY - downY
                    if (moved || abs(dx) > CardKit.dp(c, 8) || abs(dy) > CardKit.dp(c, 8)) {
                        moved = true
                        p.x = (startX + dx).toInt().coerceIn(0, screen.width() - size)
                        p.y = (startY + dy).toInt().coerceIn(0, screen.height() - size)
                        runCatching { wm.updateViewLayout(view, p) }
                    }
                }
                MotionEvent.ACTION_UP -> if (!moved) view.performClick()
            }
            true
        }
        runCatching { wm.addView(v, p); floating = v; floatingParams = p }
        v.announceForAccessibility("Camera button. Tap it to capture. Tap the bubble when you're done.")
    }

    private fun hideFloating() {
        val v = floating ?: return
        floating = null
        floatingParams = null
        runCatching { v.context.getSystemService(WindowManager::class.java)?.removeView(v) }
    }

    /** For the review page: the shot list as JSON objects (main thread safe: small files). */
    fun queue(c: Context): List<JSONObject> = ShotsStore.queue(c)
}
