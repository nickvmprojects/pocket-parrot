package com.nickvm.pocketparrot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import kotlin.math.min

enum class BubbleState { IDLE, LISTENING, THINKING, SPEAKING, ERROR }

/** The round floating bubble. Colour + icon show the state; it pulses while listening. */
class BubbleView(context: Context) : View(context) {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val halo = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = 2.5f * resources.displayMetrics.density
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    var state = BubbleState.IDLE
        private set
    private var pulse = 0f

    private val pulseAnim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 700
        repeatCount = ValueAnimator.INFINITE
        repeatMode = ValueAnimator.REVERSE
        addUpdateListener {
            pulse = it.animatedValue as Float
            invalidate()
        }
    }

    fun setState(s: BubbleState) {
        state = s
        if (s == BubbleState.LISTENING) {
            if (!pulseAnim.isStarted) pulseAnim.start()
        } else {
            pulseAnim.cancel()
            pulse = 0f
        }
        contentDescription = "Pocket Parrot: " + s.name.lowercase()
        invalidate()
    }

    override fun onDetachedFromWindow() {
        pulseAnim.cancel()
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f
        val color = when (state) {
            BubbleState.IDLE -> 0xFF0F9D58.toInt()
            BubbleState.LISTENING -> 0xFFE53935.toInt()
            BubbleState.THINKING -> 0xFFF9A825.toInt()
            BubbleState.SPEAKING -> 0xFF1E88E5.toInt()
            BubbleState.ERROR -> 0xFF616161.toInt()
        }
        val core = if (state == BubbleState.LISTENING) r * (0.74f + 0.08f * pulse) else r * 0.80f
        if (state == BubbleState.LISTENING) {
            halo.color = color
            halo.alpha = (70 + 60 * pulse).toInt()
            canvas.drawCircle(cx, cy, r * (0.86f + 0.14f * pulse), halo)
        }
        fill.color = color
        canvas.drawCircle(cx, cy, core, fill)
        canvas.drawCircle(cx, cy, core, border)

        val text = when (state) {
            BubbleState.IDLE -> "FR"
            BubbleState.LISTENING -> "●"
            BubbleState.THINKING -> "…"
            BubbleState.SPEAKING -> "♪"
            BubbleState.ERROR -> "!"
        }
        label.textSize = core * 0.75f
        canvas.drawText(text, cx, cy - (label.descent() + label.ascent()) / 2f, label)
    }
}
