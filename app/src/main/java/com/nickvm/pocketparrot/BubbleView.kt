package com.nickvm.pocketparrot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.view.View
import kotlin.random.Random

enum class BubbleState { IDLE, LISTENING, THINKING, SPEAKING, DONE, ERROR }

/**
 * The floating character for the active [CompanionModule]. One Handler-driven frame scheduler swaps
 * bitmaps per state (see HANDOFF_v0.2-bubble.md), plus a code-drawn mic badge while listening.
 * The language now comes from which companion is shown, so there's no EN/PT badge (v0.5).
 */
class BubbleView(context: Context, companion: CompanionModule) : View(context) {

    companion object {
        /** Decoded frames, shared across views and companion swaps. */
        private val cache = HashMap<Int, Bitmap>()

        fun bitmap(context: Context, res: Int): Bitmap =
            cache.getOrPut(res) { BitmapFactory.decodeResource(context.resources, res) }

        private val badgeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE53935.toInt() }
        private val badgeRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE
        }
        private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFFFFFFF.toInt(); textAlign = Paint.Align.CENTER; isFakeBoldText = true
        }

        /** Red count badge (top-right), e.g. ideas waiting for the Idea reviewer. */
        fun drawBadge(canvas: Canvas, w: Float, count: Int, r: Float) {
            if (count <= 0) return
            val cx = w - r - r * 0.15f
            val cy = r + r * 0.15f
            badgeRing.strokeWidth = r * 0.16f
            canvas.drawCircle(cx, cy, r, badgeFill)
            canvas.drawCircle(cx, cy, r, badgeRing)
            badgeText.textSize = r * (if (count > 9) 1.0f else 1.25f)
            val label = if (count > 99) "99+" else count.toString()
            canvas.drawText(label, cx, cy - (badgeText.descent() + badgeText.ascent()) / 2, badgeText)
        }

        /** Copy of [src] with a count badge (for fan members). */
        fun withBadge(src: Bitmap, count: Int): Bitmap {
            if (count <= 0) return src
            val out = src.copy(Bitmap.Config.ARGB_8888, true)
            drawBadge(Canvas(out), out.width.toFloat(), count, out.width * 0.17f)
            return out
        }
    }

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    var companion: CompanionModule = companion
        private set

    private var frames: Map<String, Bitmap> = load(companion)

    private fun load(c: CompanionModule) = c.frames.mapValues { bitmap(context, it.value) }

    private var current: Bitmap = frames.getValue("idle")
    private val frameHandler = Handler(Looper.getMainLooper())

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()

    var state = BubbleState.IDLE
        private set

    // ---- mic badge
    private var micAlpha = 1f
    private val micFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE53935.toInt() }
    private val micStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = dp(1.6f)
        strokeCap = Paint.Cap.ROUND
    }
    private val micAnim = ValueAnimator.ofFloat(1f, 0.6f).apply {
        duration = 800
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        addUpdateListener { micAlpha = it.animatedValue as Float; invalidate() }
    }

    /** Listening, but nothing heard for a few seconds (v0.7): grey mic badge with "…", dimmed character. */
    var notHearing = false
        set(v) {
            if (field == v) return
            field = v
            updateDescription()
            invalidate()
        }
    private val micGrey = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF757575.toInt() }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt() }

    init {
        updateDescription()
    }

    // ------------------------------------------------------------ public API

    fun setState(s: BubbleState) {
        if (isPoofing) return
        if (s == state && s != BubbleState.IDLE) return
        state = s
        notHearing = false
        frameHandler.removeCallbacksAndMessages(null)
        if (s == BubbleState.LISTENING) {
            if (!micAnim.isStarted) micAnim.start()
        } else {
            micAnim.cancel()
            micAlpha = 1f
        }
        val loop = companion.loops[s]
        if (loop != null && loop.isNotEmpty()) {
            playLoop(loop, 0)
            updateDescription()
            return
        }
        when (s) {
            BubbleState.IDLE -> { show("idle"); scheduleBlink() }
            BubbleState.LISTENING -> {
                show("listen1")
                frameHandler.postDelayed({ alternateListening(true) }, 6_000)
            }
            BubbleState.THINKING -> show("think")
            BubbleState.SPEAKING -> chatter(0)
            BubbleState.DONE -> show("done")
            BubbleState.ERROR -> show("error")
        }
        updateDescription()
    }

    /** v0.13: small text pill at the bottom, e.g. the auto-clicker's count and time left. */
    var caption: String? = null
        set(v) {
            if (field == v) return
            field = v
            invalidate()
        }
    private val captionBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6202124.toInt() }
    private val captionText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }

    private fun drawCaption(canvas: Canvas, w: Float, h: Float, s: String) {
        captionText.textSize = dp(12f)
        val maxW = w - dp(10f)
        val tw = captionText.measureText(s)
        if (tw > maxW) captionText.textSize *= maxW / tw
        val half = minOf(tw, maxW) / 2 + dp(5f)
        val top = h - dp(17f)
        canvas.drawRoundRect(w / 2 - half, top, w / 2 + half, h, dp(8f), dp(8f), captionBg)
        canvas.drawText(s, w / 2, (top + h) / 2 - (captionText.descent() + captionText.ascent()) / 2, captionText)
    }

    /** v0.13: one frame for [ms], then idle again (only while idle). */
    fun flash(name: String, ms: Long) {
        if (isPoofing || state != BubbleState.IDLE || name !in frames) return
        show(name)
        frameHandler.postDelayed({ if (state == BubbleState.IDLE) show("idle") }, ms)
    }

    private fun updateDescription() {
        contentDescription = "Pocket Parrot, " + companion.label + ": " +
            (if (notHearing && state == BubbleState.LISTENING) "listening, can't hear you" else state.name.lowercase())
    }

    /** Switches character instantly (frames for the current state). */
    fun setCompanion(c: CompanionModule) {
        companion = c
        frames = load(c)
        val s = state
        state = BubbleState.ERROR.takeIf { s == BubbleState.IDLE } ?: BubbleState.IDLE // force a refresh
        setState(s)
    }

    /** ~200 ms swap: shrink, change character, grow back. */
    fun swapTo(c: CompanionModule) {
        animate().cancel()
        animate().scaleX(0.4f).scaleY(0.4f).alpha(0.3f).setDuration(100).withEndAction {
            setCompanion(c)
            animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(100).start()
        }.start()
    }

    // ---- poof (fast close)
    private var poofProgress = -1f // -1 = not poofing
    private val puffFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF5F5F5.toInt() }
    private val puffStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.5f)
        color = 0xFF9E9E9E.toInt()
    }

    val isPoofing: Boolean get() = poofProgress >= 0f

    /** Quick "poof": the character shrinks and fades while puffs burst outward. Then [onEnd]. */
    fun poof(onEnd: () -> Unit) {
        frameHandler.removeCallbacksAndMessages(null)
        micAnim.cancel()
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 350
            addUpdateListener { poofProgress = it.animatedValue as Float; invalidate() }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: android.animation.Animator) = onEnd()
            })
            start()
        }
    }

    // ------------------------------------------------------------ frame scheduler

    private fun show(name: String) {
        current = frames.getValue(name)
        invalidate()
    }

    private fun scheduleBlink() {
        frameHandler.postDelayed({
            show("blink")
            frameHandler.postDelayed({
                show("idle")
                scheduleBlink()
            }, 120)
        }, Random.nextLong(3_000, 6_001))
    }

    /** Companion-defined loop (e.g. the note taker's spinning spirals). */
    private fun playLoop(names: List<String>, i: Int) {
        show(names[i % names.size])
        frameHandler.postDelayed({ playLoop(names, i + 1) }, CompanionModule.LOOP_FRAME_MS)
    }

    private fun alternateListening(second: Boolean) {
        show(if (second) "listen2" else "listen1")
        frameHandler.postDelayed({ alternateListening(!second) }, 1_000)
    }

    private val chatterLoop = listOf("listen2", "speak2", "speak3", "speak2")

    private fun chatter(i: Int) {
        show(chatterLoop[i % chatterLoop.size])
        frameHandler.postDelayed({ chatter(i + 1) }, 130L + Random.nextLong(-30, 31))
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        setState(state) // restart timers for the current state
    }

    override fun onDetachedFromWindow() {
        frameHandler.removeCallbacksAndMessages(null)
        micAnim.cancel()
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------ drawing

    private fun drawPoof(canvas: Canvas, w: Float, h: Float, p: Float) {
        val cx = w / 2f
        val cy = h / 2f
        // character shrinks and fades
        val scale = 1f - 0.85f * p
        bitmapPaint.alpha = (255 * (1f - p)).toInt()
        dst.set(cx - w / 2 * scale, cy - h / 2 * scale, cx + w / 2 * scale, cy + h / 2 * scale)
        canvas.drawBitmap(current, null, dst, bitmapPaint)
        bitmapPaint.alpha = 255
        // puffs burst outward
        val alpha = (255 * (1f - p * p)).toInt()
        puffFill.alpha = alpha
        puffStroke.alpha = alpha
        val maxR = minOf(w, h) / 2f
        for (i in 0 until 8) {
            val angle = Math.toRadians(i * 45.0 + 22.5)
            val dist = maxR * (0.15f + 0.6f * p)
            val r = dp(5f) + dp(6f) * p * (if (i % 2 == 0) 1f else 0.7f)
            val x = cx + (dist * Math.cos(angle)).toFloat()
            val y = cy + (dist * Math.sin(angle)).toFloat()
            canvas.drawCircle(x, y, r, puffFill)
            canvas.drawCircle(x, y, r, puffStroke)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (isPoofing) {
            drawPoof(canvas, w, h, poofProgress)
            return
        }
        dst.set(0f, 0f, w, h)
        val dim = state == BubbleState.LISTENING && notHearing
        if (dim) bitmapPaint.alpha = 150
        canvas.drawBitmap(current, null, dst, bitmapPaint)
        bitmapPaint.alpha = 255

        if (state == BubbleState.IDLE || state == BubbleState.DONE) {
            drawBadge(canvas, w, companion.badge(context), dp(11f))
        }
        if (dim) {
            // Grey badge with "…": listening, but not hearing anything.
            val r = dp(12f)
            val cx = w - r - dp(2f)
            val cy = h - r - dp(2f)
            canvas.drawCircle(cx, cy, r, micGrey)
            for (i in -1..1) canvas.drawCircle(cx + i * r * 0.45f, cy, r * 0.13f, dotPaint)
        } else if (state == BubbleState.LISTENING) {
            // Mic badge (bottom-right) while listening
            val r = dp(12f)
            val cx = w - r - dp(2f)
            val cy = h - r - dp(2f)
            micFill.alpha = (255 * micAlpha).toInt()
            micStroke.alpha = (255 * micAlpha).toInt()
            canvas.drawCircle(cx, cy, r, micFill)
            // mic glyph: capsule, cradle arc, stem
            val capW = r * 0.36f
            canvas.drawRoundRect(cx - capW, cy - r * 0.6f, cx + capW, cy + r * 0.1f, capW, capW, micStroke)
            canvas.drawArc(cx - r * 0.55f, cy - r * 0.45f, cx + r * 0.55f, cy + r * 0.35f, 20f, 140f, false, micStroke)
            canvas.drawLine(cx, cy + r * 0.35f, cx, cy + r * 0.6f, micStroke)
        }
        caption?.let { drawCaption(canvas, w, h, it) }

    }
}
