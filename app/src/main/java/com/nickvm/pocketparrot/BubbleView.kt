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
 * The floating character. One Handler-driven frame scheduler swaps bitmaps per state
 * (see HANDOFF_v0.2-bubble.md), plus code-drawn badges:
 *  - language badge (EN / PT), always visible, bottom-left
 *  - mic badge while listening, bottom-right, gentle alpha pulse
 *  - a ring that fills while the user holds the bubble to switch language
 */
class BubbleView(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val frames: Map<String, Bitmap> = mapOf(
        "idle" to R.drawable.bubble_idle_01,
        "blink" to R.drawable.bubble_blink_01,
        "listen1" to R.drawable.bubble_listen_01,
        "listen2" to R.drawable.bubble_listen_02,
        "speak2" to R.drawable.bubble_speak_02,
        "speak3" to R.drawable.bubble_speak_03,
        "think" to R.drawable.bubble_think_01,
        "done" to R.drawable.bubble_done_01,
        "error" to R.drawable.bubble_error_01,
    ).mapValues { BitmapFactory.decodeResource(resources, it.value) }

    private var current: Bitmap = frames.getValue("idle")
    private val frameHandler = Handler(Looper.getMainLooper())

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()

    var state = BubbleState.IDLE
        private set

    // ---- language badge
    private var language = "EN"
    private var badgeScale = 1f
    private val badgeFill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val badgeText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
        textSize = dp(11f)
    }
    private val badgeRect = RectF()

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

    // ---- hold-to-switch ring
    private var holdProgress = 0f
    private val holdTrack = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4f)
        color = 0x55000000
    }
    private val holdArc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(4f)
        strokeCap = Paint.Cap.ROUND
        color = 0xFFFFFFFF.toInt()
    }
    private val holdRect = RectF()
    private var holdAnim: ValueAnimator? = null

    // ------------------------------------------------------------ public API

    fun setState(s: BubbleState) {
        if (isPoofing) return
        if (s == state && s != BubbleState.IDLE) return
        state = s
        frameHandler.removeCallbacksAndMessages(null)
        if (s == BubbleState.LISTENING) {
            if (!micAnim.isStarted) micAnim.start()
        } else {
            micAnim.cancel()
            micAlpha = 1f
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
        contentDescription = "Pocket Parrot: " + s.name.lowercase() + ", input " + language
    }

    fun setLanguage(code: String, flash: Boolean) {
        language = code
        if (flash) {
            ValueAnimator.ofFloat(1f, 1.6f, 1f).apply {
                duration = 450
                addUpdateListener { badgeScale = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        invalidate()
    }

    /** Starts the fill ring; it only becomes visible after a short delay so normal taps don't flicker. */
    fun startHold(totalMs: Long) {
        cancelHold()
        val delay = 300L
        holdAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            startDelay = delay
            duration = totalMs - delay
            addUpdateListener { holdProgress = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    fun cancelHold() {
        holdAnim?.cancel()
        holdAnim = null
        holdProgress = 0f
        invalidate()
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
        cancelHold()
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
        cancelHold()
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
        canvas.drawBitmap(current, null, dst, bitmapPaint)

        // Language badge (bottom-left)
        val bw = dp(28f)
        val bh = dp(18f)
        canvas.save()
        canvas.scale(badgeScale, badgeScale, dp(2f) + bw / 2, h - dp(2f) - bh / 2)
        badgeRect.set(dp(2f), h - dp(2f) - bh, dp(2f) + bw, h - dp(2f))
        badgeFill.color = if (language == "PT") 0xF02E7D32.toInt() else 0xF01565C0.toInt()
        canvas.drawRoundRect(badgeRect, bh / 2, bh / 2, badgeFill)
        canvas.drawText(
            language, badgeRect.centerX(),
            badgeRect.centerY() - (badgeText.descent() + badgeText.ascent()) / 2, badgeText
        )
        canvas.restore()

        // Mic badge (bottom-right) while listening
        if (state == BubbleState.LISTENING) {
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

        // Hold-to-switch ring
        if (holdProgress > 0f) {
            val inset = dp(4f)
            holdRect.set(inset, inset, w - inset, h - inset)
            canvas.drawOval(holdRect, holdTrack)
            canvas.drawArc(holdRect, -90f, 360f * holdProgress, false, holdArc)
        }
    }
}
