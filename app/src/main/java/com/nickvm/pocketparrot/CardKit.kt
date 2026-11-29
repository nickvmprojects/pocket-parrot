package com.nickvm.pocketparrot

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/** v0.9: card building blocks shared by the Journal and Quick questions companions (same look as the note taker). */
object CardKit {
    const val WHITE = 0xFFFFFFFF.toInt()
    const val SOFT = 0xFFBDC1C6.toInt()
    const val DIM = 0xFF9AA0A6.toInt()
    const val GREEN = 0xFF81C995.toInt()
    const val RED = 0xFFFF8A80.toInt()
    const val AMBER = 0xFFFFB74D.toInt()
    private const val ARM_MS = 3_000L

    private val main = Handler(Looper.getMainLooper())

    fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).roundToInt()

    fun talkBackOn(c: Context): Boolean =
        c.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

    class Shell(val frame: FrameLayout, val col: LinearLayout)

    /** Rounded dark card; [onClose] != null adds a ✕ (top-right, 48 dp touch area). */
    fun shell(c: Context, onClose: (() -> Unit)?): Shell {
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 14), dp(c, 10), dp(c, if (onClose != null) 44 else 14), dp(c, 10))
        }
        val frame = FrameLayout(c).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(c, 16).toFloat()
                setColor(0xEE202124.toInt())
            }
            addView(col)
        }
        if (onClose != null) {
            val x = TextView(c).apply {
                text = "✕"
                contentDescription = "Close"
                setTextColor(0xFFE8EAED.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                setOnClickListener { onClose() }
            }
            frame.addView(x, FrameLayout.LayoutParams(dp(c, 48), dp(c, 48), Gravity.TOP or Gravity.END))
        }
        return Shell(frame, col)
    }

    fun text(c: Context, sp: Float, color: Int, bold: Boolean = false) = TextView(c).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    fun pill(c: Context, label: String, description: String, primary: Boolean) = TextView(c).apply {
        text = label
        contentDescription = description
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setTextColor(if (primary) 0xFF202124.toInt() else WHITE)
        typeface = Typeface.DEFAULT_BOLD
        gravity = Gravity.CENTER
        minHeight = dp(c, 44)
        minWidth = dp(c, 48)
        setPadding(dp(c, 12), 0, dp(c, 12), 0)
        background = pillBg(c, primary)
        isClickable = true
        isFocusable = true
    }

    fun pillBg(c: Context, primary: Boolean, selected: Boolean = false) = GradientDrawable().apply {
        cornerRadius = dp(c, 22).toFloat()
        when {
            primary -> setColor(GREEN)
            selected -> { setColor(0x6681C995); setStroke(dp(c, 2), GREEN) }
            else -> { setColor(0x33FFFFFF); setStroke(dp(c, 1), 0x66FFFFFF) }
        }
    }

    fun row(c: Context) = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun spaced(v: View, c: Context, end: Int = 8): View {
        v.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(c, end) }
        return v
    }

    /** A ScrollView that never grows past [maxDp] (long entries and answers scroll inside the card). */
    fun capped(c: Context, maxDp: Int, child: View) = object : ScrollView(c) {
        override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
            super.onMeasure(widthMeasureSpec, View.MeasureSpec.makeMeasureSpec(dp(c, maxDp), View.MeasureSpec.AT_MOST))
        }
    }.apply {
        isVerticalScrollBarEnabled = true
        addView(child)
    }

    /**
     * Two taps to act (same rule as the note taker): the first highlights the button ("Tap again"),
     * the second does it; the highlight clears after 3 s. With TalkBack, one activation is enough.
     */
    class TwoTap(private val c: Context, private val haptic: () -> Unit) {
        private var armed: TextView? = null
        private var armedText: CharSequence = ""
        private var armedBg: Drawable? = null
        private var armedColor = 0
        private val disarmRunnable = Runnable { disarm() }

        fun disarm() {
            val v = armed ?: return
            armed = null
            main.removeCallbacks(disarmRunnable)
            v.text = armedText
            v.background = armedBg
            v.setTextColor(armedColor)
        }

        fun bind(v: TextView, enabled: () -> Boolean, action: () -> Unit) {
            v.setOnClickListener {
                if (!enabled()) return@setOnClickListener
                if (talkBackOn(c) || armed === v) {
                    disarm()
                    action()
                    return@setOnClickListener
                }
                disarm()
                armed = v
                armedText = v.text
                armedBg = v.background
                armedColor = v.currentTextColor
                v.text = "Tap again"
                v.setTextColor(0xFF202124.toInt())
                v.background = GradientDrawable().apply {
                    cornerRadius = dp(c, 22).toFloat()
                    setColor(AMBER)
                    setStroke(dp(c, 2), WHITE)
                }
                haptic()
                main.postDelayed(disarmRunnable, ARM_MS)
            }
        }
    }
}
