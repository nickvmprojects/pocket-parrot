package com.nickvm.pocketparrot

import android.Manifest
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.ImageView
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.widget.Magnifier
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Foreground service (types: microphone + mediaPlayback) that owns the floating bubble.
 *
 * It is only ever started from the visible MainActivity, so it gets "while-in-use" mic and
 * audio rights and keeps them while it runs. Bubble taps never start a new service; they only
 * drive speech recognition inside this one.
 *
 * All overlay windows use FLAG_NOT_FOCUSABLE so they never steal focus or the keyboard.
 */
class BubbleService : Service(), SpeechInput.Callback, Speaker.Listener, CompanionHost {

    companion object {
        @Volatile
        var running = false
            private set

        const val ACTION_STOP = "com.nickvm.pocketparrot.STOP"
        private const val CHANNEL_ID = "bubble"
        private const val NOTIFICATION_ID = 1
        private const val CARD_VISIBLE_MS = 8_000L
        private const val CARD_EXPLORE_MS = 15_000L
        private const val SLOW_RATE = 0.6f     // a word tapped after a try
        private const val MAX_TRY_WORDS = 60   // the scorer takes at most 30 s of audio
        private const val SELECTED_BG = 0xE6F9A825.toInt()
        private const val RELATED_BG = 0x99F9A825.toInt()
        private const val RECOGNIZER_WATCHDOG_MS = 6_000L
        private const val FAN_HOLD_MS = 400L           // hold the bubble this long to fan out the crew
        private const val FAN_A11Y_TIMEOUT_MS = 10_000L // fan opened from TalkBack closes on its own
        private const val FAST_CLOSE_TAPS = 7          // "more than 6 taps…
        private const val FAST_CLOSE_WINDOW_MS = 2_500L // …within 2.5 s" closes the bubble
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var wm: WindowManager

    private var bubble: BubbleView? = null
    private lateinit var bubbleParams: WindowManager.LayoutParams
    private var bubbleSize = 0

    private var closeTarget: TextView? = null
    private var closeShown = false

    private var card: FrameLayout? = null
    private lateinit var cardColumn: LinearLayout
    private lateinit var cardClose: TextView
    private lateinit var cardParams: WindowManager.LayoutParams
    private var cardShown = false
    private lateinit var cardEnglish: TextView
    private lateinit var cardFrench: TextView
    private lateinit var cardTimings: TextView

    private var speech: SpeechInput? = null
    private var speaker: Speaker? = null
    private var state = BubbleState.IDLE
    private var started = false
    private var closing = false // fast-close poof in progress

    private var lastEnglish = ""
    private var lastFrench: String? = null

    /** The translation shown on the card, with its tappable words and (once fetched) word links. */
    private class WordCard(val source: String, val french: String, val language: String) {
        val sourceTokens = Words.source(source)
        val frenchTokens = Words.french(french)
        var links: Map<Int, List<Int>>? = null
        var aligning = false
        var selFrench: IntRange? = null   // continuous run of French tokens
        var selSource: IntRange? = null   // continuous run of source tokens
        var baseTimings = ""

        // v0.12: the last try at saying it
        var grades: Map<Int, Grade> = emptyMap() // French token -> colour
        var verdict = ""
        var verdictColor = CardKit.SOFT
        var recording: ByteArray? = null         // in memory only, gone with the card
        var weakest = ""                         // the word Tip explains
        var tip = ""
        var tipLoading = false
    }

    /** v0.12: a try in progress. [recorder] is null when the phone's recognizer does the check. */
    private class PhraseTry(val wc: WordCard, val recorder: PhraseRecorder?)

    private var phraseTry: PhraseTry? = null
    private var thenSayIt = false // "Hear me": after the recording, play the correct version
    private lateinit var cardVerdict: TextView
    private lateinit var cardTip: TextView
    private lateinit var cardActions: LinearLayout

    private var wordCard: WordCard? = null
    private var awaitingRecognition = false

    // Timings (ms, from SystemClock.elapsedRealtime)
    private var tStopTap = 0L
    private var recognitionMs = 0L
    private var translationMs = 0L

    /** The companion currently shown as the bubble. */
    private lateinit var active: CompanionModule

    // Changed from the settings screen while the bubble runs.
    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == "active_companion") {
            val c = Crew.active(this)
            if (c.id != active.id && state != BubbleState.LISTENING && state != BubbleState.THINKING) {
                active.onInterrupt(this)
                active = c
                bubble?.swapTo(c)
                notifyIdleSoon()
            }
        }
    }

    // ---------------------------------------------------------------- CompanionHost

    override val context: Context get() = this
    override fun isAlive() = running && !closing
    override fun setBubbleState(s: BubbleState) = setState(s)

    override fun haptic(confirm: Boolean) {
        bubble?.performHapticFeedback(
            if (confirm) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.CLOCK_TICK
        )
    }

    // ---------------------------------------------------------------- companion card (v0.6)

    private var companionCard: View? = null
    private var companionCardParams: WindowManager.LayoutParams? = null
    /** v0.10.1: 0 = normal card width; > 0 = a slim column that many dp wide. */
    private var companionCardWidthDp = 0

    override fun showCompanionCard(content: View, widthDp: Int) {
        if (closing || !running) return
        companionCardWidthDp = widthDp
        hideCard() // the translator card and a companion card never show together
        val old = companionCard
        val p = companionCardParams ?: overlayParams(dp(300), WindowManager.LayoutParams.WRAP_CONTENT).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        }.also { companionCardParams = it }
        positionCard(p, content.height, companionCardWidthDp)
        if (old === content) {
            runCatching { wm.updateViewLayout(content, p) }
            return
        }
        if (old != null) runCatching { wm.removeView(old) }
        companionCard = null
        runCatching { wm.addView(content, p); companionCard = content }
    }

    /** v0.9: the companion card moves with the bubble while it's dragged and snapped. */
    private fun followCompanionCard() {
        val v = companionCard ?: return
        val p = companionCardParams ?: return
        positionCard(p, v.height, companionCardWidthDp)
        runCatching { wm.updateViewLayout(v, p) }
    }

    override fun dismissCompanionCard() {
        val v = companionCard ?: return
        companionCard = null
        runCatching { wm.removeView(v) }
        if (state == BubbleState.DONE || state == BubbleState.ERROR) setState(BubbleState.IDLE)
        notifyIdleSoon()
    }

    // ---------------------------------------------------------------- companion speech (v0.11)

    /** Set while a companion's own audio plays (the French instructor); called once when it ends. */
    private var companionSpeakDone: ((String?) -> Unit)? = null

    override fun speakFrench(text: String, france: Boolean, rate: Float, done: (String?) -> Unit) {
        if (closing || !running) return done("Stopped")
        speaker?.stop()
        companionSpeakDone = done
        setState(BubbleState.THINKING) // until the audio actually starts (onSpeechStart)
        val sp = speaker
        val err = if (sp == null) "No speaker" else sp.speak(text, france, rate)
        if (err != null && companionSpeakDone === done) {
            companionSpeakDone = null
            setState(BubbleState.IDLE)
            done(err)
        }
    }

    override fun stopSpeaking() {
        speaker?.stop()
    }

    private fun finishCompanionSpeech(error: String?): Boolean {
        val cb = companionSpeakDone ?: return false
        companionSpeakDone = null
        if (state == BubbleState.SPEAKING || state == BubbleState.THINKING) setState(BubbleState.IDLE)
        cb(error)
        return true
    }

    // v0.13: small bubble hooks for the auto-clicker
    override fun bubbleBounds(): Rect? {
        val b = bubble ?: return null
        val at = IntArray(2)
        b.getLocationOnScreen(at)
        return Rect(at[0], at[1], at[0] + bubbleSize, at[1] + bubbleSize)
    }

    override fun setCaption(text: String?) { bubble?.caption = text }
    override fun flashFrame(name: String, ms: Long) { bubble?.flash(name, ms) }
    override fun countBubbleTap() { registerTapAndCheckFastClose() }

    override fun isIdleWith(c: CompanionModule): Boolean =
        isAlive() && ::active.isInitialized && active.id == c.id && state == BubbleState.IDLE &&
            companionCard == null && !cardShown && !fanOpen()

    /** Lets the active companion know the bubble is idle (the note taker shows waiting ideas). */
    private fun notifyIdleSoon() {
        main.postDelayed({ if (::active.isInitialized && isIdleWith(active)) active.onIdle(this) }, 300)
    }

    /** Small ✕ with a full-size (48 dp) touch area, read by TalkBack as "Close". */
    fun closeButton(onClose: () -> Unit) = TextView(this).apply {
        text = "✕"
        contentDescription = "Close"
        setTextColor(0xFFE8EAED.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        gravity = Gravity.CENTER
        isClickable = true
        isFocusable = true
        setOnClickListener { onClose() }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (started) return START_NOT_STICKY
        started = true
        Uploader.scheduleDaily(this) // v0.9: weekly usage file + retries

        try {
            startForeground(
                NOTIFICATION_ID,
                buildNotification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            )
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't start bubble: ${e.javaClass.simpleName}", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }

        wm = getSystemService(WindowManager::class.java)
        active = Crew.active(this)
        try {
            createOverlays()
        } catch (e: Exception) {
            Toast.makeText(this, "Couldn't show bubble: allow Display over other apps", Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        speech = SpeechInput(this, this)
        speaker = Speaker(this, this)
        Prefs.registerListener(this, prefsListener)
        running = true
        notifyIdleSoon()
        // Not sticky: after the process dies the user reopens the app (we'd have no mic rights otherwise).
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (::active.isInitialized) runCatching { active.onInterrupt(this) } // note taker: file its pending card
        running = false
        Prefs.unregisterListener(this, prefsListener)
        main.removeCallbacksAndMessages(null)
        closeFan()
        speech?.cancel()
        speaker?.shutdown()
        removeCard()
        hideCloseTarget()
        companionCard?.let { runCatching { wm.removeView(it) } }
        companionCard = null
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null
        super.onDestroy()
    }

    // ---------------------------------------------------------------- notification

    private fun buildNotification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Floating bubble", NotificationManager.IMPORTANCE_LOW)
        )
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, BubbleService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val openIntent = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Pocket Parrot is on")
            .setContentText("Tap the bubble, speak, tap again. Hold it to switch companion.")
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(
                Notification.Action.Builder(
                    Icon.createWithResource(this, R.drawable.ic_notification), "Stop", stopIntent
                ).build()
            )
            .build()
    }

    // ---------------------------------------------------------------- overlay windows

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).roundToInt()

    private fun screen(): Rect = wm.currentWindowMetrics.bounds

    private fun overlayParams(w: Int, h: Int) = WindowManager.LayoutParams(
        w, h,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply { gravity = Gravity.TOP or Gravity.START }

    private fun createOverlays() {
        bubbleSize = dp(84)
        val s = screen()
        bubbleParams = overlayParams(bubbleSize, bubbleSize).apply {
            x = if (Prefs.bubbleRight(this@BubbleService)) s.width() - bubbleSize else 0
            val saved = Prefs.bubbleY(this@BubbleService)
            y = if (saved >= 0) saved.coerceAtMost(s.height() - bubbleSize - dp(48)) else s.height() / 3
        }
        val b = BubbleView(this, active)
        b.setOnTouchListener(BubbleTouch())
        b.accessibilityDelegate = BubbleAccessibility()
        wm.addView(b, bubbleParams)
        bubble = b

        closeTarget = TextView(this).apply {
            text = "✕"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xCC202124.toInt())
                setStroke(dp(2), 0xFFFFFFFF.toInt())
            }
        }

        cardEnglish = TextView(this).apply {
            setTextColor(0xFFBDC1C6.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        cardFrench = TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, dp(4), 0, 0)
        }
        cardTimings = TextView(this).apply {
            setTextColor(0xFF9AA0A6.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(4), 0, 0)
        }
        cardVerdict = CardKit.text(this, 15f, CardKit.SOFT, bold = true).apply { setPadding(0, dp(6), 0, 0) }
        cardTip = CardKit.text(this, 14f, CardKit.SOFT).apply { setPadding(0, dp(4), 0, 0) }
        cardActions = CardKit.row(this).apply { setPadding(0, dp(8), 0, 0) }
        cardColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            addView(cardEnglish)
            addView(cardFrench)
            addView(cardVerdict)
            addView(cardTimings)
            addView(cardTip)
            addView(cardActions)
        }
        // v0.7: ✕ to close an error card right away (single tap: closing can't do harm).
        cardClose = closeButton { hideCard() }
        card = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(16).toFloat()
                setColor(0xEE202124.toInt())
            }
            addView(cardColumn)
            addView(cardClose, FrameLayout.LayoutParams(dp(48), dp(48), Gravity.TOP or Gravity.END))
            setOnClickListener { replay() }
        }
        cardFrench.setOnTouchListener(WordTouch(french = true))
        cardEnglish.setOnTouchListener(WordTouch(french = false))
        cardParams = overlayParams(dp(300), WindowManager.LayoutParams.WRAP_CONTENT).apply {
            flags = flags or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        }
    }

    /**
     * Tap: start/stop listening. Drag: move (a drag that starts before the hold fires is a move).
     * Hold ~400 ms: the crew fans out; slide onto one and release to switch, release elsewhere
     * to cancel. 7 fast taps: poof and close.
     */
    private inner class BubbleTouch : View.OnTouchListener {
        private val slop = ViewConfiguration.get(this@BubbleService).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false
        private var holdFired = false
        private var downHandled = false // v0.13: the companion acted on contact (auto-clicker stop)
        private var swallow = false // this gesture only closed an open fan

        private val holdRunnable = Runnable {
            holdFired = true
            bubble?.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK)
            openFan(fromAccessibility = false)
        }

        override fun onTouch(v: View, ev: MotionEvent): Boolean {
            if (bubble?.isPoofing == true) return true
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swallow = false
                    if (fanOpen()) { // fan left open from TalkBack: a touch on the bubble closes it
                        closeFan()
                        swallow = true
                        return true
                    }
                    downX = ev.rawX; downY = ev.rawY
                    startX = bubbleParams.x; startY = bubbleParams.y
                    dragging = false
                    holdFired = false
                    downHandled = active.onTouchDown(this@BubbleService)
                    if (!downHandled && canSwitchCompanion()) main.postDelayed(holdRunnable, FAN_HOLD_MS)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (swallow) return true
                    if (holdFired) {
                        hoverFan(ev)
                        return true
                    }
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!dragging && hypot(dx, dy) > slop) {
                        dragging = true
                        main.removeCallbacks(holdRunnable)
                        hideCard()
                        showCloseTarget()
                    }
                    if (dragging) {
                        bubbleParams.x = startX + dx.roundToInt()
                        bubbleParams.y = startY + dy.roundToInt()
                        wm.updateViewLayout(v, bubbleParams)
                        followCompanionCard()
                        val near = isOverCloseTarget(ev)
                        closeTarget?.scaleX = if (near) 1.25f else 1f
                        closeTarget?.scaleY = if (near) 1.25f else 1f
                    }
                }
                MotionEvent.ACTION_UP -> {
                    main.removeCallbacks(holdRunnable)
                    if (swallow) return true
                    if (holdFired) {
                        val pick = fanMemberAt(ev)
                        closeFan()
                        if (pick != null) selectCompanion(pick) // released on nothing / the bubble: cancel
                    } else if (dragging) {
                        val close = isOverCloseTarget(ev)
                        hideCloseTarget()
                        if (close) stopSelf() else snapToEdge()
                    } else {
                        v.performClick()
                        if (!registerTapAndCheckFastClose() && !downHandled) onBubbleTap()
                    }
                }
                MotionEvent.ACTION_CANCEL -> {
                    main.removeCallbacks(holdRunnable)
                    if (holdFired) closeFan()
                    if (dragging) {
                        hideCloseTarget()
                        snapToEdge()
                    }
                }
            }
            return true
        }
    }

    /** TalkBack: double-tap acts like a tap; a custom action opens the crew fan. */
    private inner class BubbleAccessibility : View.AccessibilityDelegate() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
            if (Crew.members.size > 1) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction(R.id.pp_action_crew, "Switch companion"))
            }
        }

        override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
            when (action) {
                R.id.pp_action_crew -> {
                    if (canSwitchCompanion()) openFan(fromAccessibility = true)
                    return true
                }
                AccessibilityNodeInfo.ACTION_CLICK -> {
                    if (bubble?.isPoofing != true) {
                        if (fanOpen()) closeFan() else onBubbleTap()
                    }
                    return true
                }
            }
            return super.performAccessibilityAction(host, action, args)
        }
    }

    // ---------------------------------------------------------------- crew fan (v0.5)

    private class FanMember(val companion: CompanionModule, val view: ImageView)

    private val fanMembers = mutableListOf<FanMember>()
    private var fanHover: FanMember? = null
    private val fanTimeout = Runnable { closeFan() }

    private fun fanOpen() = fanMembers.isNotEmpty()

    private fun canSwitchCompanion() = !closing && Crew.members.size > 1 && active.canStartListening(this) &&
        (state == BubbleState.IDLE || state == BubbleState.DONE || state == BubbleState.ERROR ||
            state == BubbleState.SPEAKING)

    /** The other companions fan out in an arc beside the bubble, on the side away from the edge. */
    private fun openFan(fromAccessibility: Boolean) {
        closeFan()
        val others = Crew.members.filter { it.id != active.id }
        if (others.isEmpty()) return
        active.onInterrupt(this)
        hideCard()
        val size = dp(60)
        val s = screen()
        val bcx = bubbleParams.x + bubbleSize / 2
        val bcy = bubbleParams.y + bubbleSize / 2
        val towardLeft = bcx > s.width() / 2
        val many = others.size > 5
        // v0.13: eight others. Half a circle only (past ±95° they fall off the screen edge and pile up),
        // with the ring just big enough that neighbours don't touch.
        val step = if (many) 190.0 / (others.size - 1) else 50.0
        val radius = if (many) maxOf(
            bubbleSize / 2 + dp(26) + size / 2,
            ((size + dp(4)) / (2 * sin(Math.toRadians(step / 2)))).roundToInt()
        ) else bubbleSize / 2 + dp(12) + size / 2
        others.forEachIndexed { i, c ->
            // 0° points away from the edge; members spread above and below that line.
            val offset = Math.toRadians((i - (others.size - 1) / 2.0) * step)
            val dirX = if (towardLeft) -1 else 1
            val cx = (bcx + dirX * radius * cos(offset)).roundToInt().coerceIn(size / 2, s.width() - size / 2)
            val cy = (bcy + radius * sin(offset)).roundToInt().coerceIn(size / 2, s.height() - size / 2)
            val v = ImageView(this).apply {
                setImageBitmap(BubbleView.withBadge(BubbleView.bitmap(this@BubbleService, c.frames.getValue("idle")), c.badge(this@BubbleService)))
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(0xAA202124.toInt())
                    setStroke(dp(2), 0xCCFFFFFF.toInt())
                }
                setPadding(dp(2), dp(2), dp(2), dp(2))
                contentDescription = c.label
                setOnClickListener { closeFan(); selectCompanion(c) } // TalkBack (or a later tap)
                alpha = 0f; scaleX = 0.5f; scaleY = 0.5f
                animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(140).start()
            }
            val p = overlayParams(size, size).apply {
                x = cx - size / 2
                y = cy - size / 2
            }
            runCatching { wm.addView(v, p); fanMembers += FanMember(c, v) }
        }
        if (fromAccessibility) {
            main.postDelayed(fanTimeout, FAN_A11Y_TIMEOUT_MS)
            bubble?.announceForAccessibility("Companions: " + others.joinToString(", ") { it.label })
            fanMembers.firstOrNull()?.view?.post {
                fanMembers.firstOrNull()?.view?.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED)
            }
        }
    }

    private fun closeFan() {
        main.removeCallbacks(fanTimeout)
        fanMembers.forEach { m -> runCatching { wm.removeView(m.view) } }
        fanMembers.clear()
        fanHover = null
    }

    private fun centerOnScreen(v: View): Pair<Float, Float>? {
        if (v.width == 0) return null
        val loc = IntArray(2)
        v.getLocationOnScreen(loc)
        return Pair(loc[0] + v.width / 2f, loc[1] + v.height / 2f)
    }

    /** The fan member under the finger, or null (nothing, or back on the bubble). */
    private fun fanMemberAt(ev: MotionEvent): CompanionModule? {
        val b = bubble
        if (b != null) {
            val c = centerOnScreen(b)
            if (c != null && hypot(ev.rawX - c.first, ev.rawY - c.second) < bubbleSize / 2f) return null
        }
        var best: FanMember? = null
        var bestD = dp(48).toFloat() // generous hit radius around each 60 dp member
        for (m in fanMembers) {
            val c = centerOnScreen(m.view) ?: continue
            val d = hypot(ev.rawX - c.first, ev.rawY - c.second)
            if (d < bestD) { best = m; bestD = d }
        }
        return best?.companion
    }

    private fun hoverFan(ev: MotionEvent) {
        val id = fanMemberAt(ev)?.id
        val now = fanMembers.firstOrNull { it.companion.id == id }
        if (now === fanHover) return
        fanHover?.view?.animate()?.scaleX(1f)?.scaleY(1f)?.setDuration(90)?.start()
        fanHover = now
        if (now != null) {
            now.view.animate().scaleX(1.2f).scaleY(1.2f).setDuration(90).start()
            now.view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    /**
     * Makes [c] the bubble (~200 ms swap) and remembers it. v0.10: it does NOT start listening; it
     * waits for a tap (ideas repo, confirmed by Nicholas 2026-11-29). The Idea reviewer still opens
     * his page right away ([CompanionModule.selectOpensTap]).
     */
    private fun selectCompanion(c: CompanionModule) {
        if (closing || !canSwitchCompanion()) return
        speaker?.stop()
        hideCard()
        if (c.id != active.id) {
            active.onInterrupt(this)
            active = c
            Prefs.setActiveCompanion(this, c.id) // prefsListener sees the same id and does nothing
            bubble?.swapTo(c)
        }
        bubble?.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        if (active.selectOpensTap && active.onTapInstead(this)) return
        setState(BubbleState.IDLE)
        bubble?.announceForAccessibility("${c.label}. Tap to talk.")
        notifyIdleSoon() // e.g. Sage brings back an entry still waiting for Save/Discard
    }

    /** v0.10: the Screenshots companion hides everything for the moment a screenshot is taken. */
    override fun setOverlaysHidden(hidden: Boolean) {
        val v = if (hidden) View.INVISIBLE else View.VISIBLE
        bubble?.visibility = v
        companionCard?.visibility = v
        if (cardShown) card?.visibility = v
        if (hidden) closeFan()
    }

    private fun showCloseTarget() {
        val t = closeTarget ?: return
        if (closeShown) return
        val size = dp(72)
        val p = overlayParams(size, size).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(64)
        }
        t.scaleX = 1f; t.scaleY = 1f
        runCatching { wm.addView(t, p); closeShown = true }
    }

    private fun hideCloseTarget() {
        val t = closeTarget ?: return
        if (!closeShown) return
        runCatching { wm.removeView(t) }
        closeShown = false
    }

    private fun isOverCloseTarget(ev: MotionEvent): Boolean {
        val t = closeTarget ?: return false
        if (!closeShown || t.width == 0) return false
        val loc = IntArray(2)
        t.getLocationOnScreen(loc)
        val cx = loc[0] + t.width / 2f
        val cy = loc[1] + t.height / 2f
        return hypot(ev.rawX - cx, ev.rawY - cy) < dp(70)
    }

    private fun snapToEdge() {
        val b = bubble ?: return
        val s = screen()
        val right = bubbleParams.x + bubbleSize / 2 > s.width() / 2
        val targetX = if (right) s.width() - bubbleSize else 0
        bubbleParams.y = bubbleParams.y.coerceIn(0, s.height() - bubbleSize - dp(48))
        ValueAnimator.ofInt(bubbleParams.x, targetX).apply {
            duration = 180
            addUpdateListener {
                bubbleParams.x = it.animatedValue as Int
                if (bubble != null) runCatching { wm.updateViewLayout(b, bubbleParams) }
                followCompanionCard()
            }
            start()
        }
        Prefs.saveBubble(this, right, bubbleParams.y)
    }

    // ---------------------------------------------------------------- the main flow

    private fun setState(s: BubbleState) {
        if (closing) return
        state = s
        bubble?.setState(s)
    }

    private val recentTaps = ArrayDeque<Long>()

    /** Fast close: 7+ taps within 2.5 s → poof and stop. Returns true if closing. */
    private fun registerTapAndCheckFastClose(): Boolean {
        val now = SystemClock.elapsedRealtime()
        recentTaps.addLast(now)
        while (recentTaps.isNotEmpty() && now - recentTaps.first() > FAST_CLOSE_WINDOW_MS) recentTaps.removeFirst()
        if (recentTaps.size < FAST_CLOSE_TAPS) return false
        recentTaps.clear()
        active.onInterrupt(this)
        closing = true
        main.removeCallbacks(recognizerWatchdog)
        speech?.cancel()
        speaker?.stop()
        hideCard()
        bubble?.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
        val b = bubble
        if (b == null) stopSelf() else b.poof { stopSelf() }
        return true
    }

    private fun onBubbleTap() {
        when (state) {
            BubbleState.IDLE, BubbleState.DONE, BubbleState.ERROR -> startListening()
            BubbleState.LISTENING -> {
                phraseTry?.recorder?.let { r -> // v0.12: tap = done saying the phrase
                    setState(BubbleState.THINKING)
                    r.stop()
                    return
                }
                // Second tap: stop and translate.
                tStopTap = SystemClock.elapsedRealtime()
                awaitingRecognition = true
                setState(BubbleState.THINKING)
                speech?.stop()
                main.postDelayed(recognizerWatchdog, RECOGNIZER_WATCHDOG_MS)
            }
            BubbleState.THINKING -> Unit // busy; ignore
            BubbleState.SPEAKING -> { thenSayIt = false; speaker?.stop() }
        }
    }

    private fun startListening() {
        if (!active.canStartListening(this)) { // e.g. the note taker's card still needs a choice
            active.onBlocked(this)
            return
        }
        if (active.onTapInstead(this)) { // e.g. the Idea reviewer opens his page
            hideCard()
            setState(BubbleState.IDLE)
            return
        }
        active.onInterrupt(this)
        hideCard()
        beginListening()
    }

    /** The mic part of [startListening]. Returns false (with an error shown) if it couldn't start. */
    private fun beginListening(): Boolean {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            showError("Microphone permission is off. Open Pocket Parrot to grant it.")
            return false
        }
        val mode = getSystemService(AudioManager::class.java).mode
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
            showError("Mic is busy (call in progress)")
            return false
        }
        speaker?.stop()
        lastFrench = null
        awaitingRecognition = false
        tStopTap = 0L
        setState(BubbleState.LISTENING)
        speech?.start(active.inputLanguage)
        return true
    }

    /** v0.9: Quick questions "Ask more": listen while its card stays up. */
    override fun listenForFollowUp(): Boolean {
        if (closing || !running || speech == null) return false
        if (state == BubbleState.LISTENING || state == BubbleState.THINKING) return false
        hideCard()
        return beginListening()
    }

    private val recognizerWatchdog = Runnable {
        if (awaitingRecognition) {
            awaitingRecognition = false
            speech?.cancel()
            if (phraseTry != null) tryFailed("The speech recognizer didn't answer. Try again.")
            else showError("The speech recognizer didn't answer. Try again.")
        }
    }

    override fun onListeningReady() = Unit

    /** v0.7: nothing heard for a few seconds → "can't hear you" look (and back when it hears you). */
    override fun onHearing(hearing: Boolean) {
        if (state == BubbleState.LISTENING) bubble?.notHearing = !hearing
    }

    /** 15 s of silence and nothing heard at all: stop quietly, no Claude call. */
    override fun onNothingHeard() {
        main.removeCallbacks(recognizerWatchdog)
        awaitingRecognition = false
        if (phraseTry != null) return tryFailed("Didn't hear anything. Try again, a bit louder.")
        if (state == BubbleState.LISTENING) setState(BubbleState.IDLE)
        bubble?.announceForAccessibility("Stopped listening: didn't hear anything")
        if (companionCard != null) active.onListeningEnded(this)
        notifyIdleSoon()
    }

    override fun onFinalText(text: String, endedEarly: Boolean) {
        main.removeCallbacks(recognizerWatchdog)
        awaitingRecognition = false
        if (state != BubbleState.LISTENING && state != BubbleState.THINKING) return
        phraseTry?.let { return phoneChecked(it, text) }
        val now = SystemClock.elapsedRealtime()
        if (endedEarly || tStopTap == 0L) tStopTap = now // recognizer stopped on its own
        recognitionMs = now - tStopTap
        lastEnglish = text
        // What happens next belongs to the active companion (translators call presentTranslation).
        active.onSpeech(this, text, endedEarly)
    }

    override fun presentTranslation(
        source: String, french: String, language: String, endedEarly: Boolean, translationMs: Long,
    ) {
        this.translationMs = translationMs
        lastFrench = french
        runCatching { TranslationLog.add(this, source, french, language) } // v0.11: for the instructor's Review
        val lines = listOf(
            if (endedEarly) "(stopped on silence)" else "",
            Spend.warningLine(this),
            wordHint(),
            timingLine(null),
        ).filter { it.isNotEmpty() }
        showCard(source, french, lines.joinToString("\n"), error = false, words = WordCard(source, french, language))
        if (Prefs.textOnly(this)) {
            setState(BubbleState.DONE)
        } else {
            // Stay on the thinking face until audio actually starts (onSpeechStart).
            speaker?.speak(french)?.let { err ->
                setState(BubbleState.DONE)
                showCard(source, "$french\n⚠ $err", timingLine(null), error = false, words = wordCard)
            }
        }
    }

    override fun onSpeechError(code: Int, message: String) {
        main.removeCallbacks(recognizerWatchdog)
        awaitingRecognition = false
        if (phraseTry != null) return tryFailed(message)
        if (companionCard != null) { // v0.9: a follow-up listen; the companion card stays, no translator card on top
            setState(BubbleState.DONE)
            bubble?.announceForAccessibility(message)
            active.onListeningEnded(this)
            return
        }
        showError(message)
    }

    override fun onSpeechStart() {
        setState(BubbleState.SPEAKING)
        if (tStopTap > 0 && Prefs.showTimings(this) && cardShown) {
            cardTimings.text = timingLine(SystemClock.elapsedRealtime() - tStopTap)
        }
    }

    override fun onSpeechDone() {
        if (finishCompanionSpeech(null)) return
        if (thenSayIt) { // v0.12 "Hear me": your recording ended, now the correct version
            thenSayIt = false
            val wc = wordCard
            main.postDelayed({
                if (wordCard === wc && cardShown && state == BubbleState.DONE) replay()
            }, 350)
        }
        if (state == BubbleState.SPEAKING || state == BubbleState.THINKING) {
            setState(if (cardShown) BubbleState.DONE else BubbleState.IDLE)
        }
    }

    override fun onSpeechFailed(message: String) {
        if (finishCompanionSpeech(message)) return
        thenSayIt = false
        if (state == BubbleState.SPEAKING || state == BubbleState.THINKING) setState(BubbleState.DONE)
        val french = lastFrench ?: return
        showCard(lastEnglish, "$french\n⚠ $message", timingLine(null), error = false, words = wordCard)
    }

    private fun timingLine(speechStartMs: Long?): String {
        if (!Prefs.showTimings(this)) return ""
        val speechPart = when {
            speechStartMs != null -> " · speech starts $speechStartMs ms after tap"
            Prefs.textOnly(this) -> ""
            else -> " · speech …"
        }
        return "recognition $recognitionMs ms · translation $translationMs ms$speechPart"
    }

    private fun replay() {
        val french = lastFrench ?: return
        if (state == BubbleState.LISTENING || state == BubbleState.THINKING) return
        thenSayIt = false
        speaker?.stop()
        tStopTap = 0L
        speaker?.speak(french) // onSpeechStart switches the face to speaking
        scheduleCardFade()
    }

    override fun showError(message: String, english: String) {
        setState(BubbleState.ERROR)
        showCard(english, message, "", error = true) // angry face stays until the card fades
    }

    // ---------------------------------------------------------------- card

    private fun showCard(english: String, french: String, timings: String, error: Boolean, words: WordCard? = null) {
        val c = card ?: return
        wordCard = words
        words?.baseTimings = timings
        cardEnglish.text = english
        cardEnglish.visibility = if (english.isEmpty()) View.GONE else View.VISIBLE
        cardFrench.text = french
        cardFrench.setTextColor(if (error) 0xFFFF8A80.toInt() else 0xFFFFFFFF.toInt())
        cardFrench.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (error) 15f else 19f)
        cardTimings.text = timings
        cardTimings.visibility = if (timings.isEmpty()) View.GONE else View.VISIBLE
        if (words != null) renderHighlights()
        renderTry()
        // v0.11: translation cards stay until their ✕ (idea 2026-12-01); errors still fade.
        cardSticky = !error
        cardClose.visibility = View.VISIBLE
        cardColumn.setPadding(dp(14), dp(10), dp(44), dp(10))

        positionCard()
        c.animate().cancel()
        c.alpha = 1f
        if (cardShown) {
            runCatching { wm.updateViewLayout(c, cardParams) }
        } else {
            runCatching { wm.addView(c, cardParams); cardShown = true }
        }
        scheduleCardFade()
    }

    // ---------------------------------------------------------------- try to say it (v0.12)

    /** Verdict, tip and buttons under the translation. Nothing on error cards. */
    private fun renderTry() {
        val wc = wordCard
        cardActions.removeAllViews()
        cardVerdict.text = wc?.verdict.orEmpty()
        cardVerdict.setTextColor(wc?.verdictColor ?: CardKit.SOFT)
        cardVerdict.visibility = if (cardVerdict.text.isEmpty()) View.GONE else View.VISIBLE
        cardTip.text = if (wc?.tipLoading == true) "…" else wc?.tip.orEmpty()
        cardTip.visibility = if (cardTip.text.isEmpty()) View.GONE else View.VISIBLE
        if (wc == null || wc.frenchTokens.isEmpty() || wc.frenchTokens.size > MAX_TRY_WORDS) {
            cardActions.visibility = View.GONE
            return
        }
        cardActions.visibility = View.VISIBLE
        val running = phraseTry?.wc === wc
        fun add(label: String, description: String, primary: Boolean, action: () -> Unit) {
            val v = CardKit.pill(this, label, description, primary)
            v.setOnClickListener { if (wordCard === wc && cardShown) action() }
            cardActions.addView(CardKit.spaced(v, this, 6))
        }
        if (running) {
            if (state == BubbleState.LISTENING) add("Done", "Done speaking", true) { onBubbleTap() }
            else cardActions.visibility = View.GONE
            return
        }
        if (wc.grades.isEmpty()) {
            add("🎤 Try it", "Try saying it in French", true) { startTry(wc) }
        } else {
            add("Try again", "Try saying it again", true) { startTry(wc) }
            if (wc.recording != null) add("Hear me", "Hear your recording, then the correct version", false) { hearMe(wc) }
            if (wc.weakest.isNotEmpty() && wc.tip.isEmpty() && !wc.tipLoading) {
                add("Tip", "How to say ${wc.weakest}", false) { fetchTip(wc) }
            }
        }
    }

    /** Redraws the card in place and keeps it clear of the screen edge as it grows. */
    private fun refreshTryCard() {
        val c = card ?: return
        if (!cardShown) return
        renderHighlights()
        renderTry()
        c.post {
            if (!cardShown) return@post
            positionCard(cardParams, c.height)
            runCatching { wm.updateViewLayout(c, cardParams) }
        }
    }

    private fun startTry(wc: WordCard) {
        if (closing || phraseTry != null) return
        if (state == BubbleState.LISTENING || state == BubbleState.THINKING) return
        thenSayIt = false
        speaker?.stop()
        val mode = getSystemService(AudioManager::class.java).mode
        val blocked = when {
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED ->
                "Microphone permission is off. Open Pocket Parrot to grant it."
            mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION -> "Mic is busy (call in progress)"
            else -> null
        }
        if (blocked != null) {
            wc.verdict = blocked
            wc.verdictColor = CardKit.RED
            return refreshTryCard()
        }
        wc.grades = emptyMap()
        wc.recording = null
        wc.weakest = ""
        wc.tip = ""
        wc.tipLoading = false
        wc.selFrench = null
        wc.selSource = null
        wc.verdict = "Listening… say the French"
        wc.verdictColor = CardKit.GREEN
        awaitingRecognition = false
        tStopTap = 0L
        // Azure when it's set up and reachable; otherwise the phone's own recognizer.
        val azure = AzureSpeech.configured(this) && !AzureSpeech.freeUsedUp(this) && Ideas.online(this)
        if (azure) {
            lateinit var t: PhraseTry
            val recorder = PhraseRecorder(this) { r -> if (phraseTry === t) recorded(t, r) }
            t = PhraseTry(wc, recorder)
            phraseTry = t
            setState(BubbleState.LISTENING)
            recorder.start()
        } else {
            phraseTry = PhraseTry(wc, null)
            setState(BubbleState.LISTENING)
            speech?.start("fr", oneShot = true)
        }
        refreshTryCard()
    }

    private fun recorded(t: PhraseTry, r: PhraseRecorder.Result) {
        val wav = r.wav ?: return tryFailed(r.problem)
        setState(BubbleState.THINKING)
        t.wc.verdict = "Checking…"
        t.wc.verdictColor = CardKit.SOFT
        refreshTryCard()
        val app = applicationContext
        Thread {
            val result = runCatching { AzureSpeech.assess(app, wav, r.seconds, t.wc.french) }
            main.post {
                if (phraseTry !== t || closing || !running) return@post // card closed meanwhile
                result.onSuccess { words ->
                    t.wc.recording = wav
                    tryScored(t, PronounceScore.fromScored(t.wc.frenchTokens, words), byPhone = false)
                }.onFailure { tryFailed(it.message ?: "Couldn't check that. Try again.") }
            }
        }.start()
    }

    private fun phoneChecked(t: PhraseTry, text: String) =
        tryScored(t, PronounceScore.fromTranscript(t.wc.frenchTokens, Words.french(text)), byPhone = true)

    private fun tryScored(t: PhraseTry, scores: Map<Int, Double>, byPhone: Boolean) {
        val wc = t.wc
        if (scores.isEmpty()) return tryFailed("Didn't catch that. Try again.")
        phraseTry = null
        wc.grades = scores.mapValues { PronounceScore.gradeOf(it.value) }
        val overall = PronounceScore.verdict(wc.grades.values)
        wc.verdict = when (overall) {
            Grade.GOOD -> "Clear ✓"
            Grade.ALMOST -> "Almost"
            Grade.MISS -> "Try again"
        } + if (byPhone) " · checked by the phone (words, not accent)" else ""
        wc.verdictColor = colorOf(overall)
        scores.minByOrNull { it.value }?.let { (i, _) ->
            wc.weakest = if (wc.grades[i] == Grade.GOOD) "" else PronounceScore.spokenWord(wc.frenchTokens, i)
        }
        // The phone often drops tiny words ("ne", "le") by itself: don't count those as misses.
        val minLetters = if (byPhone) 4 else 2
        wc.grades.filterValues { it == Grade.MISS }.keys
            .map { PronounceScore.spokenWord(wc.frenchTokens, it) }.distinct()
            .filter { PronounceScore.letters(it).length >= minLetters }
            .forEach { w -> runCatching { WeakWords.miss(this, w, wc.french) } }
        setState(BubbleState.DONE)
        haptic(confirm = overall == Grade.GOOD)
        bubble?.announceForAccessibility(
            wc.verdict + wc.grades.filterValues { it != Grade.GOOD }.keys
                .map { wc.frenchTokens[it].text }.let { if (it.isEmpty()) "" else ". Practise: " + it.joinToString(", ") }
        )
        refreshTryCard()
    }

    /** The try didn't work: say so on the card and keep the translation. */
    private fun tryFailed(message: String) {
        val t = phraseTry ?: return
        phraseTry = null
        t.wc.verdict = message
        t.wc.verdictColor = CardKit.AMBER
        setState(BubbleState.DONE)
        bubble?.announceForAccessibility(message)
        refreshTryCard()
    }

    /** The card is going away: stop the mic and forget the recording. */
    private fun cancelTry() {
        thenSayIt = false
        wordCard?.recording = null
        val t = phraseTry ?: return
        phraseTry = null
        main.removeCallbacks(recognizerWatchdog)
        awaitingRecognition = false
        if (t.recorder != null) t.recorder.cancel() else speech?.cancel()
        if (state == BubbleState.LISTENING || state == BubbleState.THINKING) setState(BubbleState.IDLE)
    }

    /** Your recording, then the correct version. */
    private fun hearMe(wc: WordCard) {
        val wav = wc.recording ?: return
        if (state == BubbleState.LISTENING || state == BubbleState.THINKING) return
        thenSayIt = false
        speaker?.stop()
        tStopTap = 0L
        thenSayIt = true
        speaker?.playRecording(wav)?.let { err ->
            thenSayIt = false
            wc.baseTimings = "⚠ $err"
            refreshTryCard()
        }
    }

    /** After a try, tapping a French word says it slowly. */
    private fun sayWord(wc: WordCard, index: Int) {
        if (state == BubbleState.LISTENING || state == BubbleState.THINKING) return
        thenSayIt = false
        speaker?.stop()
        tStopTap = 0L
        speaker?.speak(PronounceScore.spokenWord(wc.frenchTokens, index), rate = SLOW_RATE)
    }

    private fun fetchTip(wc: WordCard) {
        val word = wc.weakest
        if (word.isEmpty() || wc.tipLoading) return
        wc.tipLoading = true
        refreshTryCard()
        Translator.tipAsync(this, word, wc.french, wc.language) { r ->
            if (wc.weakest != word || !wc.tipLoading) return@tipAsync // a new try started meanwhile
            wc.tipLoading = false
            r.onSuccess { wc.tip = "« $word »: $it" }.onFailure { wc.baseTimings = "Couldn't get a tip: ${it.message}" }
            if (wordCard === wc && cardShown) refreshTryCard()
        }
    }

    private fun colorOf(g: Grade) = when (g) {
        Grade.GOOD -> CardKit.GREEN
        Grade.ALMOST -> CardKit.AMBER
        Grade.MISS -> CardKit.RED
    }

    // ---------------------------------------------------------------- tap a word (v0.3)

    private fun wordHint(): String {
        val shown = Prefs.wordHintCount(this)
        if (shown >= 3) return ""
        Prefs.setWordHintCount(this, shown + 1)
        return "Tip: tap a word to see what it matches"
    }

    /**
     * Tap a word: select it (tap it again to clear). Press and drag: select the continuous run of
     * words from where you pressed to under your finger, with a magnifier above the finger.
     * Taps outside words replay the audio.
     */
    private inner class WordTouch(private val french: Boolean) : View.OnTouchListener {
        private val slop = ViewConfiguration.get(this@BubbleService).scaledTouchSlop
        private var downX = 0f
        private var downY = 0f
        private var anchor = -1
        private var dragging = false
        private var magnifier: Magnifier? = null

        private fun tokenAt(v: View, ev: MotionEvent, nearest: Boolean): Int {
            val wc = wordCard ?: return -1
            val tokens = if (french) wc.frenchTokens else wc.sourceTokens
            val offset = (v as TextView).getOffsetForPosition(ev.x, ev.y)
            return if (nearest) Words.nearest(tokens, offset) else Words.at(tokens, offset)
        }

        override fun onTouch(v: View, ev: MotionEvent): Boolean {
            val wc = wordCard
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.x; downY = ev.y
                    dragging = false
                    anchor = if (wc != null) tokenAt(v, ev, nearest = false) else -1
                    main.removeCallbacks(fadeCard) // don't fade while the finger is down
                }
                MotionEvent.ACTION_MOVE -> {
                    if (wc == null || anchor < 0) return true
                    if (!dragging && hypot(ev.x - downX, ev.y - downY) > slop) {
                        dragging = true
                        magnifier = runCatching {
                            Magnifier.Builder(v)
                                .setSize(dp(150), dp(44))
                                .setInitialZoom(1.5f)
                                .setDefaultSourceToMagnifierOffset(0, -dp(46))
                                .setClippingEnabled(false)
                                .build()
                        }.getOrNull()
                    }
                    if (dragging) {
                        val cur = tokenAt(v, ev, nearest = true)
                        if (cur >= 0) select(wc, minOf(anchor, cur)..maxOf(anchor, cur))
                        runCatching { magnifier?.show(ev.x, ev.y) }
                    }
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    runCatching { magnifier?.dismiss() }
                    magnifier = null
                    if (ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                        dragging = false
                        scheduleExploreFade()
                        return true
                    }
                    v.performClick()
                    when {
                        dragging && wc != null -> onSelectionDone(wc)
                        wc == null || anchor < 0 -> replay()
                        else -> {
                            val same = (if (french) wc.selFrench else wc.selSource) == anchor..anchor
                            if (french && wc.grades.isNotEmpty()) { // v0.12: after a try, hear the word
                                select(wc, anchor..anchor)
                                sayWord(wc, anchor)
                            } else {
                                select(wc, if (same) null else anchor..anchor)
                                onSelectionDone(wc)
                            }
                        }
                    }
                    dragging = false
                }
            }
            return true
        }

        private fun select(wc: WordCard, range: IntRange?) {
            if (french) {
                wc.selFrench = range; wc.selSource = null
            } else {
                wc.selSource = range; wc.selFrench = null
            }
            renderHighlights()
        }
    }

    /** v0.11: true while a translation card is up (it stays until ✕, a new tap or a switch). */
    private var cardSticky = false

    private fun scheduleExploreFade() {
        main.removeCallbacks(fadeCard)
        if (cardSticky) return
        main.postDelayed(fadeCard, CARD_EXPLORE_MS)
    }

    private fun onSelectionDone(wc: WordCard) {
        scheduleExploreFade() // keep the card up while exploring
        if (wc.links == null && !wc.aligning && (wc.selFrench != null || wc.selSource != null)) fetchLinks(wc)
        renderHighlights()
    }

    /** One extra API call per card, only when the user first taps a word. Cached on the card. */
    private fun fetchLinks(wc: WordCard) {
        wc.aligning = true
        Translator.alignAsync(
            this, wc.sourceTokens.map { it.text }, wc.frenchTokens.map { it.text }, wc.language
        ) { result ->
            wc.aligning = false
            result.onSuccess { wc.links = it }
                .onFailure { wc.baseTimings = "Couldn't link words: ${it.message}" }
            if (wordCard === wc && cardShown) renderHighlights()
        }
    }

    private fun renderHighlights() {
        val wc = wordCard ?: return
        val links = wc.links
        val frenchSel = wc.selFrench?.toSet().orEmpty()
        val sourceSel = wc.selSource?.toSet().orEmpty()
        // Union of matches for every selected word.
        val sourceRel = frenchSel.flatMap { links?.get(it).orEmpty() }.toSet()
        val frenchRel = links?.filterValues { srcs -> srcs.any { it in sourceSel } }?.keys.orEmpty()

        cardFrench.text = highlight(cardFrench.text.toString(), wc.frenchTokens, frenchSel, frenchRel, wc.grades)
        cardEnglish.text = highlight(cardEnglish.text.toString(), wc.sourceTokens, sourceSel, sourceRel)

        val anySel = wc.selFrench != null || wc.selSource != null
        val status = when {
            !anySel -> wc.baseTimings
            wc.aligning -> "Linking words…"
            links == null -> wc.baseTimings
            sourceRel.isEmpty() && frenchRel.isEmpty() ->
                if (frenchSel.size + sourceSel.size > 1) "No direct match for these words" else "No direct match for this word"
            else -> ""
        }
        cardTimings.text = status
        cardTimings.visibility = if (status.isEmpty()) View.GONE else View.VISIBLE
    }

    private fun highlight(
        text: String, tokens: List<Token>, selected: Set<Int>, related: Set<Int>, grades: Map<Int, Grade> = emptyMap(),
    ): CharSequence {
        if (selected.isEmpty() && related.isEmpty() && grades.isEmpty()) return text
        val sp = SpannableString(text)
        fun mark(i: Int, color: Int) {
            val t = tokens.getOrNull(i) ?: return
            if (t.end <= text.length) sp.setSpan(BackgroundColorSpan(color), t.start, t.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        grades.forEach { (i, g) ->
            val t = tokens.getOrNull(i)
            // A selected word keeps white text: its colour wouldn't show on the highlight.
            if (t == null || t.end > text.length || i in selected) return@forEach
            sp.setSpan(ForegroundColorSpan(colorOf(g)), t.start, t.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            // Red words are underlined too, so they don't rely on colour alone.
            if (g == Grade.MISS) sp.setSpan(UnderlineSpan(), t.start, t.end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
        related.forEach { mark(it, RELATED_BG) }
        selected.forEach { mark(it, SELECTED_BG) }
        return sp
    }

    private fun positionCard(cardParams: WindowManager.LayoutParams = this.cardParams, cardH: Int = 0, widthDp: Int = 0) {
        val s = screen()
        val cardW = if (widthDp > 0) min(s.width() - dp(24), dp(widthDp)) else min(s.width() - dp(24), dp(340))
        cardParams.width = cardW
        val onRight = bubbleParams.x + bubbleSize / 2 > s.width() / 2
        // A slim column sits centred under the bubble; a full card hugs the screen edge.
        val slimX = (bubbleParams.x + bubbleSize / 2 - cardW / 2).coerceIn(dp(4), s.width() - cardW - dp(4))
        cardParams.x = if (widthDp > 0) slimX else if (onRight) s.width() - cardW - dp(8) else dp(8)
        val below = bubbleParams.y + bubbleSize + maxOf(cardH, if (widthDp > 0) dp(120) else dp(200)) < s.height()
        if (below) {
            cardParams.gravity = Gravity.TOP or Gravity.START
            cardParams.y = bubbleParams.y + bubbleSize + dp(6)
        } else {
            cardParams.gravity = Gravity.BOTTOM or Gravity.START
            cardParams.y = s.height() - bubbleParams.y + dp(6)
        }
    }

    private val fadeCard = object : Runnable {
        override fun run() {
            val c = card ?: return
            if (speaker?.isSpeaking == true) {
                main.postDelayed(this, 1_500)
                return
            }
            c.animate().alpha(0f).setDuration(400).withEndAction { removeCard() }.start()
        }
    }

    private fun scheduleCardFade() {
        main.removeCallbacks(fadeCard)
        if (cardSticky) return
        main.postDelayed(fadeCard, CARD_VISIBLE_MS)
    }

    private fun hideCard() {
        main.removeCallbacks(fadeCard)
        card?.animate()?.cancel()
        removeCard()
    }

    private fun removeCard() {
        cancelTry()
        val c = card ?: return
        if (!cardShown) return
        runCatching { wm.removeView(c) }
        cardShown = false
        if (state == BubbleState.DONE || state == BubbleState.ERROR) setState(BubbleState.IDLE)
        notifyIdleSoon()
    }
}
