package com.nickvm.pocketparrot

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityManager
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * The Claude note taker (v0.6): say an idea for one of Nicholas's projects; Haiku picks the
 * project; after Confirm (or the 6 s auto-confirm) it's filed under "## Pending" in that
 * project's file in nickvmprojects/ideas. Notes are saved locally first and never lost
 * (see [Notes], [Uploader]). Spec: HANDOFF_v0.6-claude-note-taker.md.
 */
object NoteTakerCompanion : CompanionModule {
    override val id = "claude_note_taker"
    override val label = "Claude note taker"
    override val inputLanguage = "en" // en-CA first

    override val frames: Map<String, Int> = mapOf(
        "idle" to R.drawable.bubble_cnt_idle_01,
        "blink" to R.drawable.bubble_cnt_blink_01,
        "listen1" to R.drawable.bubble_cnt_listen_01,
        "listen2" to R.drawable.bubble_cnt_listen_02,
        "speak2" to R.drawable.bubble_cnt_speak_02,
        "speak3" to R.drawable.bubble_cnt_speak_03,
        "think" to R.drawable.bubble_cnt_think_01,
        "done" to R.drawable.bubble_cnt_done_01,
        "error" to R.drawable.bubble_cnt_error_01,
        "listenSpin2" to R.drawable.bubble_cnt_listen_spin_02,
        "listenSpin3" to R.drawable.bubble_cnt_listen_spin_03,
        "listenSpin4" to R.drawable.bubble_cnt_listen_spin_04,
        "thinkSpin2" to R.drawable.bubble_cnt_think_spin_02,
        "thinkSpin3" to R.drawable.bubble_cnt_think_spin_03,
        "thinkSpin4" to R.drawable.bubble_cnt_think_spin_04,
    )

    override val loops: Map<BubbleState, List<String>> = mapOf(
        BubbleState.LISTENING to listOf("listen1", "listenSpin2", "listenSpin3", "listenSpin4"),
        BubbleState.THINKING to listOf("think", "thinkSpin2", "thinkSpin3", "thinkSpin4"),
    )

    private const val AUTO_CONFIRM_MS = 6_000L
    private const val FILED_VISIBLE_MS = 2_500L
    private const val SAVED_VISIBLE_MS = 4_000L
    private const val PROBLEM_VISIBLE_MS = 6_000L
    private const val DISCARDED_VISIBLE_MS = 1_000L

    private val main = Handler(Looper.getMainLooper())

    /**
     * The note the bubble is handling right now (classifying, card showing, or pushing). The
     * background job leaves it alone. If the app is killed this resets, and the job takes over.
     */
    @Volatile
    var handlingId: String? = null
        private set

    // ------------------------------------------------------------------ speech -> note

    override fun onSpeech(host: CompanionHost, text: String, endedEarly: Boolean) {
        val c = host.context
        // Saved before any network call: never lose a note.
        val note = runCatching { Notes.add(c, text, live = true) }.getOrElse {
            host.showError("Couldn't save the idea on the phone (${it.javaClass.simpleName}).", english = text)
            return
        }
        handlingId = note.id
        Uploader.schedule(c, 90_000) // safety net if the app dies before this note is filed
        if (!Ideas.online(c)) {
            handlingId = null
            Notes.update(c, note.id) { it.live = false } // the background job classifies and files it
            Uploader.schedule(c)
            host.setBubbleState(BubbleState.DONE)
            showMessageCard(host, text, "Saved — will file when online", SAVED_VISIBLE_MS, problem = false)
            return
        }
        host.setBubbleState(BubbleState.THINKING) // spirals spin
        Thread {
            val list = Ideas.projects(c)
            val (cls, haiku) = Uploader.classifyOrFallback(c, text, list)
            main.post {
                val updated = Notes.update(c, note.id) {
                    it.project = cls.project
                    it.summary = cls.summary
                    it.confidence = if (haiku) cls.confidence else 1.0 // fallback: no guess to offer
                    it.second = cls.second
                    it.unclassified = !haiku
                    it.status = Notes.Status.CLASSIFIED
                    it.live = host.isAlive()
                } ?: return@post
                if (!host.isAlive()) {
                    if (handlingId == note.id) handlingId = null
                    Uploader.schedule(c)
                    return@post
                }
                showDecisionCard(host, updated, list)
            }
        }.start()
    }

    // ------------------------------------------------------------------ the card

    /** The card currently shown (null = none). Callbacks check it's still theirs before touching UI. */
    private var card: NoteCard? = null

    private class NoteCard(val root: CardLayout, val noteId: String?) {
        var deciding = false        // Confirm/Change/Undo still possible
        var lowConfidence = false
        var defaultProject = ""     // what the timeout files to
        var timeout: Runnable? = null
        var fade: Runnable? = null
        var bar: View? = null
        var buttons: View? = null
        var chips: View? = null
        var picker: View? = null
        lateinit var line1: TextView
        lateinit var status: TextView
    }

    /** Card root that pauses the auto-confirm countdown as soon as it's touched. */
    private class CardLayout(context: Context) : LinearLayout(context) {
        var onFirstTouch: (() -> Unit)? = null
        override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
            if (ev.actionMasked == MotionEvent.ACTION_DOWN) onFirstTouch?.invoke()
            return super.dispatchTouchEvent(ev)
        }
    }

    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).roundToInt()

    private fun talkBackOn(c: Context): Boolean =
        c.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

    private fun newCardRoot(c: Context) = CardLayout(c).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 10))
        background = GradientDrawable().apply {
            cornerRadius = dp(c, 16).toFloat()
            setColor(0xEE202124.toInt())
        }
    }

    private fun text(c: Context, sp: Float, color: Int, bold: Boolean = false) = TextView(c).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun pill(c: Context, label: String, description: String, primary: Boolean, onClick: () -> Unit) =
        TextView(c).apply {
            text = label
            contentDescription = description
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(if (primary) 0xFF202124.toInt() else 0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(c, 44)
            minWidth = dp(c, 48)
            setPadding(dp(c, 14), 0, dp(c, 14), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(c, 22).toFloat()
                if (primary) setColor(0xFFFFB74D.toInt()) else {
                    setColor(0x33FFFFFF)
                    setStroke(dp(c, 1), 0x66FFFFFF)
                }
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun row(c: Context) = LinearLayout(c).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    private fun spaced(v: View, c: Context): View {
        v.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(c, 8) }
        return v
    }

    private fun quote(text: String) = "“" + text.trim() + "”"

    private fun destination(name: String, summary: String): CharSequence {
        val sb = SpannableStringBuilder("→ $name")
        sb.setSpan(StyleSpan(Typeface.BOLD), 0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (summary.isNotBlank()) sb.append(" · ").append(summary)
        return sb
    }

    /** Card with Confirm · Change · Undo (or guess chips when Haiku isn't sure). */
    private fun showDecisionCard(host: CompanionHost, note: Notes.Note, list: Ideas.ProjectList) {
        val c = host.context
        closeCard(host, dismiss = false)
        val root = newCardRoot(c)
        val nc = NoteCard(root, note.id)
        nc.deciding = true
        nc.lowConfidence = !note.unclassified && note.confidence < Ideas.LOW_CONFIDENCE
        nc.defaultProject = if (nc.lowConfidence) list.fallback else note.project
        card = nc

        nc.line1 = text(c, 17f, 0xFFFFFFFF.toInt())
        if (nc.lowConfidence) {
            nc.line1.text = "Which project? · " + note.summary
            val chipRow = row(c)
            val guesses = listOfNotNull(note.project.takeIf { it != list.fallback }, note.second)
                .distinct().take(2)
            guesses.forEach { g ->
                val name = list.name(g)
                chipRow.addView(spaced(pill(c, name, "File to $name", primary = false) { confirm(host, nc, g) }, c))
            }
            chipRow.addView(pill(c, "Unsorted", "File to Unsorted", primary = false) { confirm(host, nc, list.fallback) })
            val scroller = HorizontalScrollView(c).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, dp(c, 6), 0, 0)
                addView(chipRow)
            }
            nc.chips = scroller
        } else {
            nc.line1.text = destination(list.name(note.project), note.summary)
        }
        root.addView(nc.line1)
        nc.chips?.let { root.addView(it) }

        root.addView(text(c, 13f, 0xFFBDC1C6.toInt()).apply {
            text = quote(note.text)
            setPadding(0, dp(c, 4), 0, 0)
        })
        nc.status = text(c, 12f, 0xFF9AA0A6.toInt()).apply { setPadding(0, dp(c, 4), 0, 0) }
        val notes = listOf(
            if (note.unclassified) "Unclassified: Claude couldn't sort it (offline, budget or error)." else "",
            Spend.warningLine(c),
        ).filter { it.isNotEmpty() }
        nc.status.text = notes.joinToString("\n")
        nc.status.visibility = if (notes.isEmpty()) View.GONE else View.VISIBLE
        root.addView(nc.status)

        val buttons = row(c).apply { setPadding(0, dp(c, 8), 0, 0) }
        val destName = list.name(note.project)
        if (!nc.lowConfidence) {
            buttons.addView(spaced(pill(c, "Confirm", "Confirm: file to $destName", primary = true) {
                confirm(host, nc, note.project)
            }, c))
        }
        buttons.addView(spaced(pill(c, "Change", "Change project", primary = false) { openPicker(host, nc, list) }, c))
        buttons.addView(pill(c, "Undo", "Undo: discard this idea", primary = false) { undo(host, nc) })
        nc.buttons = buttons
        root.addView(buttons)

        val talkBack = talkBackOn(c)
        if (!talkBack) {
            // Thin countdown bar (decorative, not announced).
            val bar = View(c).apply {
                setBackgroundColor(0xFFFFB74D.toInt())
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(c, 3)).apply {
                    topMargin = dp(c, 8)
                }
                pivotX = 0f
            }
            nc.bar = bar
            root.addView(bar)
            val t = Runnable { if (card === nc && nc.deciding) confirm(host, nc, nc.defaultProject) }
            nc.timeout = t
            main.postDelayed(t, AUTO_CONFIRM_MS)
            bar.animate().scaleX(0f).setDuration(AUTO_CONFIRM_MS).setInterpolator(android.view.animation.LinearInterpolator()).start()
            root.onFirstTouch = { pauseCountdown(nc) }
        }

        host.setBubbleState(BubbleState.DONE)
        host.showCompanionCard(root)
        val spoken = if (nc.lowConfidence) "Idea: ${note.summary}. Not sure which project. Pick one, or Unsorted."
        else "Idea for $destName: ${note.summary}. Confirm, Change or Undo."
        root.announceForAccessibility(spoken)
    }

    private fun pauseCountdown(nc: NoteCard) {
        nc.timeout?.let { main.removeCallbacks(it) }
        nc.timeout = null
        nc.bar?.animate()?.cancel()
        nc.bar?.visibility = View.GONE
    }

    private fun openPicker(host: CompanionHost, nc: NoteCard, list: Ideas.ProjectList) {
        if (card !== nc || !nc.deciding) return
        val c = host.context
        pauseCountdown(nc)
        if (nc.picker != null) return
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val choices = list.pickable.map { it.id to it.name } + (list.fallback to list.unsorted.name)
        choices.forEach { (pid, name) ->
            col.addView(TextView(c).apply {
                text = name
                contentDescription = "File to $name"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(0xFFFFFFFF.toInt())
                minHeight = dp(c, 44)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(c, 8), 0, dp(c, 8), 0)
                isClickable = true
                isFocusable = true
                setOnClickListener { confirm(host, nc, pid) }
            })
        }
        val scroll = object : ScrollView(c) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                super.onMeasure(
                    widthMeasureSpec,
                    View.MeasureSpec.makeMeasureSpec(dp(c, 220), View.MeasureSpec.AT_MOST),
                )
            }
        }.apply {
            setPadding(0, dp(c, 6), 0, 0)
            addView(col)
        }
        nc.picker = scroll
        nc.root.addView(scroll)
        host.showCompanionCard(nc.root) // re-layout
        col.getChildAt(0)?.post { col.getChildAt(0)?.sendAccessibilityEvent(android.view.accessibility.AccessibilityEvent.TYPE_VIEW_FOCUSED) }
    }

    private fun endDeciding(nc: NoteCard) {
        nc.deciding = false
        pauseCountdown(nc)
        nc.root.onFirstTouch = null
        nc.buttons?.visibility = View.GONE
        nc.chips?.visibility = View.GONE
        nc.picker?.visibility = View.GONE
    }

    private fun setStatus(nc: NoteCard, s: String, color: Int = 0xFF9AA0A6.toInt()) {
        nc.status.text = s
        nc.status.setTextColor(color)
        nc.status.visibility = View.VISIBLE
    }

    /** Confirm (tap, chip, picker or timeout): mark it CONFIRMED, then push. */
    private fun confirm(host: CompanionHost, nc: NoteCard, projectId: String) {
        if (card !== nc || !nc.deciding) return
        val c = host.context
        val id = nc.noteId ?: return
        endDeciding(nc)
        val list = Ideas.cachedProjects(c)
        val name = list.name(projectId)
        val note = Notes.update(c, id) {
            it.project = projectId
            it.status = Notes.Status.CONFIRMED
            it.live = true
        }
        nc.line1.text = destination(name, note?.summary.orEmpty())
        if (note == null) { closeCard(host, dismiss = true); return }
        if (!Ideas.online(c)) {
            Notes.update(c, id) { it.live = false }
            Uploader.schedule(c)
            setStatus(nc, "Saved — will file when online")
            fadeLater(host, nc, SAVED_VISIBLE_MS)
            return
        }
        setStatus(nc, "Filing…")
        host.setBubbleState(BubbleState.THINKING)
        Uploader.run(c, { Uploader.pushNow(it, id) }) { r ->
            if (card !== nc) return@run // card replaced or closed: the push still happened (or is queued)
            r.onSuccess {
                host.haptic(confirm = true)
                host.setBubbleState(BubbleState.DONE)
                setStatus(nc, "Filed ✓", 0xFF81C995.toInt())
                nc.root.announceForAccessibility("Filed to $name")
                fadeLater(host, nc, FILED_VISIBLE_MS)
            }.onFailure { e ->
                val auth = (e as? Ideas.GitHubException)?.authProblem == true
                host.setBubbleState(if (auth) BubbleState.ERROR else BubbleState.DONE)
                setStatus(nc, (e.message ?: "Couldn't file it.") + "\nSaved on the phone; it'll be filed automatically.",
                    if (auth) 0xFFFF8A80.toInt() else 0xFF9AA0A6.toInt())
                nc.root.announceForAccessibility("Saved, not filed yet. " + (e.message ?: ""))
                fadeLater(host, nc, PROBLEM_VISIBLE_MS)
            }
        }
    }

    private fun undo(host: CompanionHost, nc: NoteCard) {
        if (card !== nc || !nc.deciding) return
        val id = nc.noteId ?: return
        endDeciding(nc)
        Notes.update(host.context, id) { it.status = Notes.Status.UNDONE; it.live = false }
        nc.line1.text = "Discarded"
        nc.root.announceForAccessibility("Discarded")
        host.setBubbleState(BubbleState.IDLE)
        fadeLater(host, nc, DISCARDED_VISIBLE_MS)
    }

    /** Simple card: one status line plus the words (offline save, etc.). */
    private fun showMessageCard(host: CompanionHost, words: String, message: String, visibleMs: Long, problem: Boolean) {
        val c = host.context
        closeCard(host, dismiss = false)
        val root = newCardRoot(c)
        val nc = NoteCard(root, null)
        card = nc
        nc.line1 = text(c, 16f, if (problem) 0xFFFF8A80.toInt() else 0xFFFFFFFF.toInt(), bold = true).apply { text = message }
        root.addView(nc.line1)
        root.addView(text(c, 13f, 0xFFBDC1C6.toInt()).apply {
            text = quote(words)
            setPadding(0, dp(c, 4), 0, 0)
        })
        nc.status = text(c, 12f, 0xFF9AA0A6.toInt()).apply { visibility = View.GONE }
        root.addView(nc.status)
        host.showCompanionCard(root)
        root.announceForAccessibility(message)
        fadeLater(host, nc, visibleMs)
    }

    private fun fadeLater(host: CompanionHost, nc: NoteCard, ms: Long) {
        nc.fade?.let { main.removeCallbacks(it) }
        val f = Runnable {
            if (card !== nc) return@Runnable
            nc.root.animate().alpha(0f).setDuration(400).withEndAction {
                if (card === nc) closeCard(host, dismiss = true)
            }.start()
        }
        nc.fade = f
        main.postDelayed(f, ms)
    }

    private fun closeCard(host: CompanionHost, dismiss: Boolean) {
        val nc = card ?: return
        card = null
        if (nc.noteId != null && handlingId == nc.noteId) handlingId = null
        nc.timeout?.let { main.removeCallbacks(it) }
        nc.fade?.let { main.removeCallbacks(it) }
        nc.root.animate().cancel()
        if (dismiss) host.dismissCompanionCard()
    }

    /**
     * The bubble is about to listen again, open the fan or close. A card still waiting for a
     * choice gets its timeout choice (low confidence → Unsorted) and is filed in the background.
     */
    override fun onInterrupt(host: CompanionHost) {
        val nc = card ?: return
        if (nc.deciding && nc.noteId != null) {
            val c = host.context
            val id = nc.noteId
            val project = nc.defaultProject
            Notes.update(c, id) { it.project = project; it.status = Notes.Status.CONFIRMED; it.live = true }
            if (Ideas.online(c)) {
                Uploader.run(c, { runCatching { Uploader.pushNow(it, id) } }) { }
            } else {
                Notes.update(c, id) { it.live = false }
                Uploader.schedule(c)
            }
        }
        closeCard(host, dismiss = true)
    }
}
