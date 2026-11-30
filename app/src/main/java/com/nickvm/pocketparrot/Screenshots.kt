package com.nickvm.pocketparrot

import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject
import java.util.concurrent.Executors

/**
 * The Screenshots companion (hatless kid, chestnut hair, boxy camera on a neck strap).
 * Captures screenshots as references for other projects and art, then files each batch from a
 * short description on its review page ([ShotsActivity]).
 *
 * v0.10.1 fast capture: tap him → a slim column under the bubble with **📷 Capture** (one tap)
 * and **Done** (two taps → review page). Each Capture hides every overlay, saves one shot straight
 * to the queue (no preview), buzzes and bumps the count on the button ("📷 3"). One shot per
 * second: the button dims, and a tap during that second fires as soon as it's allowed (at most
 * one waits). The bubble is locked while the column is up; ✕ or 7 taps close it, nothing is lost.
 * If capture isn't turned on yet, a SETUP card shows instead.
 * Spec: HANDOFF_v0.10.md (next build). Art: ART_screenshots-frames_v0.1.md.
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
    private const val GAP_MS = 1_000L
    private const val COLUMN_DP = 112

    /** The capture column (or the setup card) on screen. */
    private class Panel(val root: View, val setup: Boolean, val twoTap: CardKit.TwoTap) {
        var capture: TextView? = null
        var status: TextView? = null
    }

    private var panel: Panel? = null
    private var capturing = false
    /** A Capture tap that arrived during the 1 s gap (or mid-capture): fires when allowed. */
    private var pending = false
    private var lastShotAt = 0L
    /** Set by the review page's "Capture more": open the column next time the bubble is idle with him. */
    @Volatile private var openWhenIdle = false
    private var lastHost: CompanionHost? = null

    private fun sessionUp() = panel != null || capturing

    override fun onSpeech(host: CompanionHost, text: String, endedEarly: Boolean) {
        host.setBubbleState(BubbleState.IDLE) // not reached: onTapInstead handles the tap
    }

    override fun onTapInstead(host: CompanionHost): Boolean {
        lastHost = host
        if (sessionUp()) return true
        runCatching { ShotsStore.promotePreviews(host.context) } // small file; v0.10 leftovers join the queue
        open(host)
        return true
    }

    override fun canStartListening(host: CompanionHost) = !sessionUp()

    override fun onBlocked(host: CompanionHost) {
        lastHost = host
        host.haptic(confirm = false)
        val p = panel ?: return
        if (!p.setup) setStatus(p, "Done or ✕ first", CardKit.AMBER)
        p.root.announceForAccessibility("Use Capture or Done first, or close")
    }

    override fun onIdle(host: CompanionHost) {
        lastHost = host
        if (openWhenIdle && !sessionUp()) {
            openWhenIdle = false
            open(host)
        }
    }

    override fun onInterrupt(host: CompanionHost) {
        pending = false
        close(host)
    }

    override fun badge(c: Context): Int = ShotsStore.queuedFast(c)

    /** Review page → "Capture more": show the capture column on the bubble. */
    fun requestCaptureCard(c: Context) {
        val host = lastHost
        if (BubbleService.running && host != null && host.isAlive() && Crew.active(c).id == id) {
            if (!sessionUp()) open(host)
            return
        }
        openWhenIdle = true
        if (Crew.active(c).id != id) Prefs.setActiveCompanion(c, id) // the bubble swaps to him, then calls onIdle
        if (!BubbleService.running) {
            c.startForegroundService(Intent(c, BubbleService::class.java))
        }
    }

    // ------------------------------------------------------------------ column / setup card

    private fun open(host: CompanionHost) {
        if (!CaptureService.enabled(host.context)) showSetup(host) else showColumn(host)
    }

    private fun showColumn(host: CompanionHost) {
        val c = host.context
        close(host, dismiss = false)
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(CardKit.dp(c, 6), CardKit.dp(c, 2), CardKit.dp(c, 6), CardKit.dp(c, 8))
            background = GradientDrawable().apply {
                cornerRadius = CardKit.dp(c, 16).toFloat()
                setColor(0xEE202124.toInt())
            }
        }
        val p = Panel(col, setup = false, twoTap = CardKit.TwoTap(c) { host.haptic(false) })
        panel = p
        col.addView(TextView(c).apply {
            text = "✕"
            contentDescription = "Close"
            setTextColor(0xFFE8EAED.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener { endSession(host) }
        }, LinearLayout.LayoutParams(CardKit.dp(c, 48), CardKit.dp(c, 40)).apply { gravity = Gravity.END })
        val full = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
        val cap = CardKit.pill(c, "", "Capture the screen", primary = true)
        cap.setOnClickListener { onCaptureTap(host) }
        col.addView(cap, LinearLayout.LayoutParams(full))
        p.capture = cap
        val done = CardKit.pill(c, "Done", "Done: review the screenshots", primary = false)
        p.twoTap.bind(done, { panel === p && !capturing }) { openReview(host) }
        col.addView(done, LinearLayout.LayoutParams(full).apply { topMargin = CardKit.dp(c, 8) })
        p.status = CardKit.text(c, 11f, CardKit.DIM).apply {
            gravity = Gravity.CENTER
            setPadding(0, CardKit.dp(c, 6), 0, 0)
            visibility = View.GONE
        }
        col.addView(p.status)
        refreshCapture(p, c)
        host.setBubbleState(BubbleState.IDLE)
        host.showCompanionCard(col, COLUMN_DP)
        col.announceForAccessibility("Capture column. Capture takes a screenshot; Done opens the review page.")
    }

    private fun showSetup(host: CompanionHost) {
        val c = host.context
        close(host, dismiss = false)
        val shell = CardKit.shell(c, onClose = { endSession(host) })
        val p = Panel(shell.frame, setup = true, twoTap = CardKit.TwoTap(c) { host.haptic(false) })
        panel = p
        val col = shell.col
        col.addView(CardKit.text(c, 16f, CardKit.WHITE, bold = true).apply { text = "Turn on screenshot capture" })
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
        col.addView(CardKit.row(c).apply { setPadding(0, CardKit.dp(c, 8), 0, 0); addView(open) })
        host.setBubbleState(BubbleState.IDLE)
        host.showCompanionCard(shell.frame)
        shell.frame.announceForAccessibility("Turn on screenshot capture")
    }

    /** "📷 Capture" with nothing waiting, else "📷 N"; dimmed during the 1 s gap. */
    private fun refreshCapture(p: Panel, c: Context) {
        val btn = p.capture ?: return
        val n = ShotsStore.queuedFast(c)
        btn.text = if (n > 0) "📷 $n" else "📷 Capture"
        btn.contentDescription = if (n > 0) "Capture the screen. $n waiting" else "Capture the screen"
        val cooling = capturing || SystemClock.elapsedRealtime() - lastShotAt < GAP_MS
        btn.alpha = if (cooling) 0.45f else 1f
    }

    private fun setStatus(p: Panel, s: String, color: Int = CardKit.DIM) {
        val t = p.status ?: return
        t.text = s
        t.setTextColor(color)
        t.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun close(host: CompanionHost, dismiss: Boolean = true) {
        val p = panel ?: return
        panel = null
        p.twoTap.disarm()
        if (dismiss) host.dismissCompanionCard()
    }

    /** ✕: the bubble is free again. Shots already taken stay in the queue. */
    private fun endSession(host: CompanionHost) {
        pending = false
        close(host)
        host.setBubbleState(BubbleState.IDLE)
    }

    // ------------------------------------------------------------------ capture

    private fun onCaptureTap(host: CompanionHost) {
        val p = panel ?: return
        if (p.setup) return
        val wait = lastShotAt + GAP_MS - SystemClock.elapsedRealtime()
        if (capturing || wait > 0) {
            // At most one tap waits; it fires when the gap is over (or right after the current shot).
            if (!pending) {
                pending = true
                if (!capturing) main.postDelayed({ firePending(host) }, wait)
            }
            return
        }
        capture(host)
    }

    private fun firePending(host: CompanionHost) {
        if (!pending) return
        if (panel == null || !host.isAlive()) { pending = false; return }
        if (capturing) return // fires again when this shot finishes
        val wait = lastShotAt + GAP_MS - SystemClock.elapsedRealtime()
        if (wait > 0) { main.postDelayed({ firePending(host) }, wait); return }
        pending = false
        capture(host)
    }

    private fun capture(host: CompanionHost) {
        if (capturing || !host.isAlive()) return
        val c = host.context
        val svc = CaptureService.instance
        if (svc == null) {
            pending = false
            showSetup(host)
            return
        }
        capturing = true
        lastShotAt = SystemClock.elapsedRealtime()
        panel?.let { setStatus(it, ""); refreshCapture(it, c) }
        host.setOverlaysHidden(true)
        // Give the hidden windows ~2 frames to clear before the screenshot.
        main.postDelayed({
            svc.capture { result ->
                host.setOverlaysHidden(false)
                result.onSuccess { bmp ->
                    host.haptic(confirm = true)
                    io.execute {
                        val saved = runCatching { ShotsStore.addCapture(c, bmp) }
                        bmp.recycle()
                        main.post {
                            capturing = false
                            if (!host.isAlive()) return@post
                            saved.onSuccess { afterShot(host) }
                                .onFailure { e -> captureFailed(host, "Couldn't save it (${e.javaClass.simpleName}).") }
                        }
                    }
                }.onFailure { e ->
                    capturing = false
                    captureFailed(host, e.message ?: "Couldn't take the screenshot.")
                }
            }
        }, HIDE_SETTLE_MS)
    }

    private fun afterShot(host: CompanionHost) {
        val c = host.context
        val p = panel ?: return
        refreshCapture(p, c)
        p.capture?.announceForAccessibility("Saved. ${ShotsStore.queuedFast(c)} waiting")
        // Un-dim when the gap is over, and fire a waiting tap.
        val wait = (lastShotAt + GAP_MS - SystemClock.elapsedRealtime()).coerceAtLeast(0)
        main.postDelayed({ panel?.let { refreshCapture(it, c) } }, wait + 10)
        if (pending) main.postDelayed({ firePending(host) }, wait)
    }

    private fun captureFailed(host: CompanionHost, message: String) {
        pending = false
        if (!host.isAlive()) return
        val p = panel ?: return
        refreshCapture(p, host.context)
        setStatus(p, message, CardKit.RED)
        host.setBubbleState(BubbleState.ERROR)
    }

    private fun openReview(host: CompanionHost) {
        val c = host.context
        endSession(host)
        c.startActivity(
            Intent(c, ShotsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
    }

    /** For the review page: the shot list as JSON objects (main thread safe: small files). */
    fun queue(c: Context): List<JSONObject> = ShotsStore.queue(c)
}
