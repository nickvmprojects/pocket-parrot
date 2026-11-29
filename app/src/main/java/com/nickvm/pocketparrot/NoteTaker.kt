package com.nickvm.pocketparrot

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * The Claude note taker: say an idea for one of Nicholas's projects; Haiku picks the project;
 * once he confirms it on the card it's filed under "## Pending" in that project's file in
 * nickvmprojects/ideas. Notes are saved locally first and never lost (see [Notes], [Uploader]).
 *
 * v0.7: nothing is filed without his choice (no auto-confirm). Every card button needs two taps
 * (first tap highlights it, second does it; one activation with TalkBack). While a card waits,
 * the bubble won't start a new note.
 * v0.8: Later sends the idea to the review queue (the Idea reviewer companion). Ideas said
 * offline, or left unanswered when the bubble closed, also wait there.
 * Spec: HANDOFF_v0.6-claude-note-taker.md, changes in HANDOFF_v0.7.md.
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

    private const val ARM_MS = 3_000L
    private const val FILED_VISIBLE_MS = 2_500L
    private const val SAVED_VISIBLE_MS = 4_000L
    private const val PROBLEM_VISIBLE_MS = 8_000L
    private const val DISCARDED_VISIBLE_MS = 1_000L
    private const val ARMED_BG = 0xFFFFB74D.toInt()
    private const val ARMED_TEXT = 0xFF202124.toInt()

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
        Uploader.schedule(c, 90_000) // safety net if the app dies before this note is classified
        if (!Ideas.online(c)) {
            handlingId = null
            Notes.update(c, note.id) { it.live = false } // classified when the network is back
            Uploader.schedule(c)
            host.setBubbleState(BubbleState.DONE)
            showMessageCard(host, text, "Saved — it'll wait in the Idea reviewer until you're back online", SAVED_VISIBLE_MS, problem = false)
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
                    return@post // still CLASSIFIED: its card comes back next time
                }
                showDecisionCard(host, updated, list)
            }
        }.start()
    }

    override fun canStartListening(host: CompanionHost): Boolean = card?.deciding != true

    override fun onBlocked(host: CompanionHost) {
        val nc = card ?: return
        host.haptic(confirm = false)
        setStatus(nc, "Choose Confirm, Later, Change or Undo first", 0xFFFFB74D.toInt())
        nc.frame.announceForAccessibility("Choose Confirm, Later, Change or Undo first")
    }

    // ------------------------------------------------------------------ the card

    /** The card currently shown (null = none). Callbacks check it's still theirs before touching UI. */
    private var card: NoteCard? = null

    private class NoteCard(val root: LinearLayout, val frame: FrameLayout, val noteId: String?) {
        var deciding = false        // Confirm/Change/Undo still possible
        var fade: Runnable? = null
        var buttons: View? = null
        var chips: View? = null
        var picker: View? = null
        var close: View? = null
        lateinit var line1: TextView
        lateinit var status: TextView
        // Two-tap buttons: the one currently highlighted, and how to restore it.
        var armed: TextView? = null
        var armedText: CharSequence = ""
        var armedBg: Drawable? = null
        var armedColor = 0
        val disarm = Runnable { NoteTakerCompanion.disarmNow(this) }
    }

    private fun disarmNow(nc: NoteCard) {
        val v = nc.armed ?: return
        nc.armed = null
        main.removeCallbacks(nc.disarm)
        v.text = nc.armedText
        v.background = nc.armedBg
        v.setTextColor(nc.armedColor)
    }

    /**
     * Two taps to act: the first highlights the button ("Tap again"), the second does it. Another
     * button moves the highlight; it clears after 3 s. With TalkBack, one activation is enough
     * (TalkBack already needs select + double-tap).
     */
    private fun twoTap(host: CompanionHost, nc: NoteCard, v: TextView, armedLabel: String, action: () -> Unit) {
        v.setOnClickListener {
            if (card !== nc || !nc.deciding) return@setOnClickListener
            if (talkBackOn(host.context) || nc.armed === v) {
                disarmNow(nc)
                action()
                return@setOnClickListener
            }
            disarmNow(nc)
            nc.armed = v
            nc.armedText = v.text
            nc.armedBg = v.background
            nc.armedColor = v.currentTextColor
            v.text = armedLabel
            v.setTextColor(ARMED_TEXT)
            v.background = GradientDrawable().apply {
                cornerRadius = dp(host.context, 22).toFloat()
                setColor(ARMED_BG)
                setStroke(dp(host.context, 2), 0xFFFFFFFF.toInt())
            }
            host.haptic(confirm = false)
            main.postDelayed(nc.disarm, ARM_MS)
        }
    }

    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).roundToInt()

    private fun talkBackOn(c: Context): Boolean =
        c.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

    /** Card shell: a column inside a rounded frame; error cards also get a ✕ (top-right). */
    private fun newCard(host: CompanionHost, noteId: String?, withClose: Boolean): NoteCard {
        val c = host.context
        val col = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(c, 14), dp(c, 10), dp(c, 14), dp(c, 10))
        }
        val frame = FrameLayout(c).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(c, 16).toFloat()
                setColor(0xEE202124.toInt())
            }
            addView(col)
        }
        val nc = NoteCard(col, frame, noteId)
        if (withClose) addCloseButton(host, nc)
        return nc
    }

    /** Small ✕ with a full-size (48 dp) touch area. Single tap: closing an error can't do harm. */
    private fun addCloseButton(host: CompanionHost, nc: NoteCard) {
        if (nc.close != null) return
        val c = host.context
        nc.root.setPadding(dp(c, 14), dp(c, 10), dp(c, 44), dp(c, 10))
        val x = TextView(c).apply {
            text = "✕"
            contentDescription = "Close"
            setTextColor(0xFFE8EAED.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            setOnClickListener { if (card === nc) closeCard(host, dismiss = true) }
        }
        nc.frame.addView(x, FrameLayout.LayoutParams(dp(c, 48), dp(c, 48), Gravity.TOP or Gravity.END))
        nc.close = x
    }

    private fun text(c: Context, sp: Float, color: Int, bold: Boolean = false) = TextView(c).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    private fun pill(c: Context, label: String, description: String, primary: Boolean) =
        TextView(c).apply {
            text = label
            contentDescription = description
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(if (primary) 0xFF202124.toInt() else 0xFFFFFFFF.toInt())
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(c, 44)
            minWidth = dp(c, 48)
            setPadding(dp(c, 12), 0, dp(c, 12), 0)
            background = GradientDrawable().apply {
                cornerRadius = dp(c, 22).toFloat()
                if (primary) {
                    setColor(0xFF81C995.toInt())
                } else {
                    setColor(0x33FFFFFF)
                    setStroke(dp(c, 1), 0x66FFFFFF)
                }
            }
            isClickable = true
            isFocusable = true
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

    /** Card with Confirm · Change · Undo (or guess chips when Haiku isn't sure). Waits for a choice. */
    private fun showDecisionCard(host: CompanionHost, note: Notes.Note, list: Ideas.ProjectList) {
        val c = host.context
        closeCard(host, dismiss = false)
        val nc = newCard(host, note.id, withClose = false)
        val root = nc.root
        nc.deciding = true
        handlingId = note.id
        card = nc
        val lowConfidence = !note.unclassified && note.confidence < Ideas.LOW_CONFIDENCE

        nc.line1 = text(c, 17f, 0xFFFFFFFF.toInt())
        if (lowConfidence) {
            nc.line1.text = "Which project? · " + note.summary
            val chipRow = row(c)
            val guesses = listOfNotNull(note.project.takeIf { it != list.fallback }, note.second)
                .distinct().take(2)
            guesses.forEach { g ->
                val name = list.name(g)
                val chip = pill(c, name, "File to $name", primary = false)
                twoTap(host, nc, chip, "Tap again") { confirm(host, nc, g) }
                chipRow.addView(spaced(chip, c))
            }
            val unsorted = pill(c, "Unsorted", "File to Unsorted", primary = false)
            twoTap(host, nc, unsorted, "Tap again") { confirm(host, nc, list.fallback) }
            chipRow.addView(unsorted)
            nc.chips = HorizontalScrollView(c).apply {
                isHorizontalScrollBarEnabled = false
                setPadding(0, dp(c, 6), 0, 0)
                addView(chipRow)
            }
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
            if (talkBackOn(c)) "" else "Tap a button twice to choose.",
        ).filter { it.isNotEmpty() }
        nc.status.text = notes.joinToString("\n")
        nc.status.visibility = if (notes.isEmpty()) View.GONE else View.VISIBLE
        root.addView(nc.status)

        val buttons = row(c).apply { setPadding(0, dp(c, 8), 0, 0) }
        val destName = list.name(note.project)
        if (!lowConfidence) {
            val confirmBtn = pill(c, "Confirm", "Confirm: file to $destName", primary = true)
            twoTap(host, nc, confirmBtn, "Tap again") { confirm(host, nc, note.project) }
            buttons.addView(spaced(confirmBtn, c))
        }
        val laterBtn = pill(c, "Later", "Later: keep it for the idea reviewer", primary = false)
        twoTap(host, nc, laterBtn, "Tap again") { sendToLater(host, nc) }
        buttons.addView(spaced(laterBtn, c))
        val change = pill(c, "Change", "Change project", primary = false)
        twoTap(host, nc, change, "Tap again") { openPicker(host, nc, list) }
        buttons.addView(spaced(change, c))
        val undoBtn = pill(c, "Undo", "Undo: discard this idea", primary = false)
        twoTap(host, nc, undoBtn, "Tap again") { undo(host, nc) }
        buttons.addView(undoBtn)
        nc.buttons = HorizontalScrollView(c).apply {
            isHorizontalScrollBarEnabled = false
            addView(buttons)
        }
        root.addView(nc.buttons)

        host.setBubbleState(BubbleState.DONE)
        host.showCompanionCard(nc.frame)
        val spoken = if (lowConfidence) "Idea: ${note.summary}. Not sure which project. Pick one, or Unsorted."
        else "Idea for $destName: ${note.summary}. Confirm, Change or Undo."
        nc.frame.announceForAccessibility(spoken)
    }

    private fun openPicker(host: CompanionHost, nc: NoteCard, list: Ideas.ProjectList) {
        if (card !== nc || !nc.deciding || nc.picker != null) return
        val c = host.context
        val col = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        val choices = list.pickable.map { it.id to it.name } + (list.fallback to list.unsorted.name)
        choices.forEach { (pid, name) ->
            val item = TextView(c).apply {
                text = name
                contentDescription = "File to $name"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTextColor(0xFFFFFFFF.toInt())
                minHeight = dp(c, 44)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(c, 8), 0, dp(c, 8), 0)
                isClickable = true
                isFocusable = true
            }
            twoTap(host, nc, item, "$name · tap again") { confirm(host, nc, pid) }
            col.addView(item)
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
        host.showCompanionCard(nc.frame) // re-layout
        col.getChildAt(0)?.post { col.getChildAt(0)?.sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_FOCUSED) }
    }

    private fun endDeciding(nc: NoteCard) {
        nc.deciding = false
        disarmNow(nc)
        nc.buttons?.visibility = View.GONE
        nc.chips?.visibility = View.GONE
        nc.picker?.visibility = View.GONE
    }

    private fun setStatus(nc: NoteCard, s: String, color: Int = 0xFF9AA0A6.toInt()) {
        nc.status.text = s
        nc.status.setTextColor(color)
        nc.status.visibility = View.VISIBLE
    }

    /** Confirmed by the user (button, chip or picker): mark it CONFIRMED, then push. */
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
        if (note == null) {
            closeCard(host, dismiss = true)
            return
        }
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
                nc.frame.announceForAccessibility("Filed to $name")
                fadeLater(host, nc, FILED_VISIBLE_MS)
            }.onFailure { e ->
                val auth = (e as? Ideas.GitHubException)?.authProblem == true
                host.setBubbleState(if (auth) BubbleState.ERROR else BubbleState.DONE)
                setStatus(
                    nc, (e.message ?: "Couldn't file it.") + "\nSaved on the phone; it'll be filed automatically.",
                    if (auth) 0xFFFF8A80.toInt() else 0xFF9AA0A6.toInt(),
                )
                nc.frame.announceForAccessibility("Saved, not filed yet. " + (e.message ?: ""))
                addCloseButton(host, nc) // it's an error card now
                host.showCompanionCard(nc.frame) // re-layout
                fadeLater(host, nc, PROBLEM_VISIBLE_MS)
            }
        }
    }

    /** Later: the idea waits (CLASSIFIED) in the review queue; nothing is filed. */
    private fun sendToLater(host: CompanionHost, nc: NoteCard) {
        if (card !== nc || !nc.deciding) return
        val id = nc.noteId ?: return
        endDeciding(nc)
        Notes.update(host.context, id) { it.live = false }
        nc.line1.text = "Saved for review ✓"
        setStatus(nc, "It's waiting in the Idea reviewer (purple tuque) in the crew.")
        nc.frame.announceForAccessibility("Saved for review")
        host.setBubbleState(BubbleState.DONE)
        fadeLater(host, nc, SAVED_VISIBLE_MS)
    }

    private fun undo(host: CompanionHost, nc: NoteCard) {
        if (card !== nc || !nc.deciding) return
        val id = nc.noteId ?: return
        endDeciding(nc)
        Notes.update(host.context, id) { it.status = Notes.Status.UNDONE; it.live = false }
        nc.line1.text = "Discarded"
        nc.status.visibility = View.GONE
        nc.frame.announceForAccessibility("Discarded")
        host.setBubbleState(BubbleState.IDLE)
        fadeLater(host, nc, DISCARDED_VISIBLE_MS)
    }

    /** Simple card: one status line plus the words (offline save, errors). Errors get a ✕. */
    private fun showMessageCard(host: CompanionHost, words: String, message: String, visibleMs: Long, problem: Boolean) {
        val c = host.context
        closeCard(host, dismiss = false)
        val nc = newCard(host, null, withClose = problem)
        card = nc
        nc.line1 = text(c, 16f, if (problem) 0xFFFF8A80.toInt() else 0xFFFFFFFF.toInt(), bold = true).apply { text = message }
        nc.root.addView(nc.line1)
        nc.root.addView(text(c, 13f, 0xFFBDC1C6.toInt()).apply {
            text = quote(words)
            setPadding(0, dp(c, 4), 0, 0)
        })
        nc.status = text(c, 12f, 0xFF9AA0A6.toInt()).apply { visibility = View.GONE }
        nc.root.addView(nc.status)
        host.showCompanionCard(nc.frame)
        nc.frame.announceForAccessibility(message)
        fadeLater(host, nc, visibleMs)
    }

    private fun fadeLater(host: CompanionHost, nc: NoteCard, ms: Long) {
        nc.fade?.let { main.removeCallbacks(it) }
        val f = Runnable {
            if (card !== nc) return@Runnable
            nc.frame.animate().alpha(0f).setDuration(400).withEndAction {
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
        disarmNow(nc)
        nc.fade?.let { main.removeCallbacks(it) }
        nc.frame.animate().cancel()
        if (dismiss) host.dismissCompanionCard()
    }

    /**
     * The bubble is closing or switching companion from Settings. A card still waiting for a
     * choice is NOT filed: the idea waits (CLASSIFIED) in the Idea reviewer's queue.
     */
    override fun onInterrupt(host: CompanionHost) {
        val nc = card ?: return
        if (nc.deciding && nc.noteId != null) {
            Notes.update(host.context, nc.noteId) { it.live = false }
        }
        closeCard(host, dismiss = true)
    }
}
