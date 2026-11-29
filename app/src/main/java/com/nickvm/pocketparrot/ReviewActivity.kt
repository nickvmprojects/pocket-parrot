package com.nickvm.pocketparrot

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.accessibility.AccessibilityManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * v0.8: the Idea reviewer's full-screen page. Lists every idea waiting for a decision:
 * - on the phone: Later, unanswered or offline ideas (status CLASSIFIED in [Notes]);
 * - on GitHub: the Pending entries of unsorted.md.
 * Go one by one (Previous / Next) or tap any idea in the list. Per idea: pick the project, edit
 * the summary, fix or complete the words (the original words are always kept; the fix is added
 * as a "Fixed by Nicholas" line), then Confirm (file it) or Discard. Both take two taps
 * (one with TalkBack), like the note taker's card.
 */
class ReviewActivity : Activity() {

    private sealed class Item {
        abstract val title: String
        abstract val words: String
        abstract val fixed: String
        abstract val project: String
        abstract val added: String
        abstract val where: String

        class Local(val note: Notes.Note) : Item() {
            override val title: String get() = note.summary.ifBlank { Ideas.fallbackSummary(note.text) }
            override val words: String get() = note.text
            override val fixed: String get() = note.fixedText
            override val project: String get() = note.project
            override val added: String get() = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
                .format(java.util.Date(note.createdAt)) + if (note.unclassified) " · unclassified" else ""
            override val where: String get() = "on the phone"
        }

        class Remote(val entry: Ideas.Entry, private val fallback: String) : Item() {
            override val title: String get() = entry.title
            override val words: String get() = entry.words
            override val fixed: String get() = entry.fixed
            override val project: String get() = fallback
            override val added: String get() = entry.added
            override val where: String get() = "in Unsorted on GitHub"
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val items = mutableListOf<Item>()
    private var index = 0
    private var remoteLoaded = false
    private var busy = false
    private var projects: Ideas.ProjectList = Ideas.ProjectList(emptyList(), "unsorted")
    private val chosenProject = HashMap<Item, String>()

    private lateinit var status: TextView
    private lateinit var editor: LinearLayout
    private lateinit var listBox: LinearLayout
    private lateinit var scroller: ScrollView

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(16), dp(20), dp(32))
        }
        val scroll = ScrollView(this).apply { addView(col) }
        scroller = scroll
        scroll.setOnApplyWindowInsetsListener { v, insets ->
            val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            v.setPadding(b.left, b.top, b.right, b.bottom)
            insets
        }
        setContentView(scroll)
        col.addView(text("Idea reviewer", 26f, bold = true))
        col.addView(text("Ideas waiting for your decision. Nothing is filed until you confirm.", 13f))
        status = text("", 14f)
        col.addView(status)
        editor = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(12), 0, dp(12))
        }
        col.addView(editor)
        col.addView(text("All waiting ideas", 18f, bold = true).apply { setPadding(0, dp(16), 0, dp(6)) })
        listBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(listBox)
    }

    override fun onResume() {
        super.onResume()
        reload()
    }

    // ------------------------------------------------------------------ loading

    private fun reload() {
        projects = Ideas.cachedProjects(this)
        val keep = items.getOrNull(index)
        val local = Notes.waitingForReview(this).map { Item.Local(it) }
        val remote = items.filterIsInstance<Item.Remote>()
        items.clear(); items += local; items += remote
        index = keep?.let { k -> items.indexOfFirst { same(it, k) }.takeIf { it >= 0 } } ?: index.coerceAtMost((items.size - 1).coerceAtLeast(0))
        render()
        if (!remoteLoaded) loadRemote()
    }

    private fun same(a: Item, b: Item) = when {
        a is Item.Local && b is Item.Local -> a.note.id == b.note.id
        a is Item.Remote && b is Item.Remote -> a.entry.lines == b.entry.lines
        else -> false
    }

    private fun loadRemote() {
        if (!Ideas.online(this) || Ideas.token(this).isEmpty()) {
            setStatus(if (Ideas.token(this).isEmpty()) "Add your GitHub token in Settings to see Unsorted ideas." else "Offline: showing ideas on the phone only.")
            return
        }
        setStatus("Loading Unsorted from GitHub…")
        Uploader.run(this, { c -> Ideas.projects(c); Ideas.unsortedPending(c) }) { r ->
            if (isDestroyed) return@run
            r.onSuccess { entries ->
                remoteLoaded = true
                projects = Ideas.cachedProjects(this)
                items.removeAll { it is Item.Remote }
                items += entries.map { Item.Remote(it, projects.fallback) }
                setStatus("")
                render()
            }.onFailure { setStatus("Couldn't load Unsorted from GitHub: ${it.message}") }
        }
    }

    private fun setStatus(s: String) {
        status.text = s
        status.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
    }

    // ------------------------------------------------------------------ rendering

    private fun render() {
        renderEditor()
        renderList()
    }

    private fun projectOf(item: Item) = chosenProject[item] ?: item.project

    private fun renderEditor() {
        editor.removeAllViews()
        if (items.isEmpty()) {
            editor.addView(text(if (remoteLoaded) "Nothing to review ✓" else "Nothing waiting on the phone ✓", 18f, bold = true))
            return
        }
        index = index.coerceIn(0, items.size - 1)
        val item = items[index]
        editor.addView(text("Idea ${index + 1} of ${items.size} · ${item.where}", 13f))
        if (item.added.isNotEmpty()) editor.addView(text("Added ${item.added}", 13f))

        val projectBtn = button("Project: ${projects.name(projectOf(item))}  ▾") { pickProject(item) }
        projectBtn.contentDescription = "Project: ${projects.name(projectOf(item))}. Tap to change."
        editor.addView(projectBtn)

        editor.addView(text("Summary", 14f, bold = true))
        val summary = EditText(this).apply {
            setText(item.title)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            contentDescription = "Summary"
        }
        editor.addView(summary)

        editor.addView(text("What you said", 14f, bold = true))
        editor.addView(text("“" + item.words.trim() + "”", 15f).apply { setTextIsSelectable(true) })

        editor.addView(text("Fix or complete the words (your original words are kept)", 14f, bold = true))
        val fix = EditText(this).apply {
            setText(item.fixed.ifBlank { item.words.trim() })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            minLines = 2
            gravity = Gravity.TOP or Gravity.START
            contentDescription = "Fixed words"
        }
        editor.addView(fix)

        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val confirm = button("Confirm") {}
        twoTap(confirm, "Tap again to file") { confirm(item, summary.text.toString(), fix.text.toString()) }
        confirm.contentDescription = "Confirm: file to ${projects.name(projectOf(item))}"
        val discard = button("Discard") {}
        twoTap(discard, "Tap again to discard") { discard(item) }
        discard.contentDescription = "Discard this idea"
        actions.addView(confirm, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(discard, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        editor.addView(actions)

        val nav = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val prev = button("◀ Previous") { index--; render() }.apply { isEnabled = index > 0 }
        val next = button("Next ▶") { index++; render() }.apply { isEnabled = index < items.size - 1 }
        nav.addView(prev, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        nav.addView(next, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        editor.addView(nav)
    }

    private fun renderList() {
        listBox.removeAllViews()
        items.forEachIndexed { i, item ->
            val row = text(
                (if (i == index) "▶ " else "") + "${projects.name(projectOf(item))} · ${item.title}\n" +
                    "“${item.words.trim().take(90)}${if (item.words.trim().length > 90) "…" else ""}”",
                14f,
            ).apply {
                setPadding(dp(4), dp(10), dp(4), dp(10))
                minHeight = dp(48)
                isClickable = true
                isFocusable = true
                if (i == index) typeface = Typeface.DEFAULT_BOLD
                contentDescription = "Idea ${i + 1}: ${item.title}, ${item.where}. Tap to open."
                setOnClickListener { index = i; render(); scroller.smoothScrollTo(0, 0) }
            }
            listBox.addView(row)
        }
    }

    private fun pickProject(item: Item) {
        val choices = projects.pickable.map { it.id to it.name } + (projects.fallback to projects.unsorted.name)
        AlertDialog.Builder(this)
            .setTitle("File this idea to…")
            .setItems(choices.map { it.second }.toTypedArray()) { _, which ->
                chosenProject[item] = choices[which].first
                render()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------------ actions

    private fun confirm(item: Item, summaryText: String, fixText: String) {
        if (busy) return
        val pid = projectOf(item)
        val name = projects.name(pid)
        val fixed = fixText.trim().takeIf { it.isNotEmpty() && it != item.words.trim() }.orEmpty()
        val title = summaryText.trim().ifBlank { item.title }
        busy = true
        when (item) {
            is Item.Local -> {
                val id = item.note.id
                Notes.update(this, id) {
                    it.project = pid
                    it.summary = title
                    it.fixedText = fixed
                    it.status = Notes.Status.CONFIRMED
                    it.live = false
                }
                done(item, "Filing to $name…")
                if (!Ideas.online(this)) {
                    Uploader.schedule(this)
                    busy = false
                    setStatus("Saved — it'll be filed to $name when you're back online.")
                    return
                }
                Uploader.run(this, { Uploader.pushNow(it, id) }) { r ->
                    busy = false
                    if (isDestroyed) return@run
                    setStatus(r.fold({ "Filed to $name ✓" }, { "Saved; it'll be filed automatically. (${it.message})" }))
                }
            }
            is Item.Remote -> {
                setStatus("Updating GitHub…")
                val target = projects.get(pid)
                Uploader.run(this, { c ->
                    if (target == null || pid == projects.fallback) Ideas.editInPlace(c, item.entry, title, fixed)
                    else Ideas.moveUnsorted(c, item.entry, target, title, fixed)
                }) { r ->
                    busy = false
                    if (isDestroyed) return@run
                    r.onSuccess {
                        if (target == null || pid == projects.fallback) {
                            setStatus("Kept in Unsorted, edits saved ✓")
                            remoteLoaded = false
                            reload()
                        } else {
                            done(item, "Moved to $name ✓")
                        }
                    }.onFailure { setStatus("Couldn't update GitHub: ${it.message}") }
                }
            }
        }
    }

    private fun discard(item: Item) {
        if (busy) return
        when (item) {
            is Item.Local -> {
                Notes.update(this, item.note.id) { it.status = Notes.Status.UNDONE; it.live = false }
                done(item, "Discarded")
            }
            is Item.Remote -> {
                busy = true
                setStatus("Updating GitHub…")
                Uploader.run(this, { Ideas.discardUnsorted(it, item.entry) }) { r ->
                    busy = false
                    if (isDestroyed) return@run
                    r.onSuccess { done(item, "Discarded (moved to Done in Unsorted)") }
                        .onFailure { setStatus("Couldn't update GitHub: ${it.message}") }
                }
            }
        }
    }

    /** The idea is handled: drop it and show the next one in the same place. */
    private fun done(item: Item, message: String) {
        val at = items.indexOfFirst { same(it, item) }
        if (at >= 0) items.removeAt(at)
        chosenProject.remove(item)
        if (at in 0 until index) index--
        setStatus(message)
        render()
        window.decorView.announceForAccessibility(message)
    }

    // ------------------------------------------------------------------ two taps

    private var armed: Button? = null
    private var armedLabel: CharSequence = ""
    private val disarm = Runnable { disarmNow() }

    private fun disarmNow() {
        val b = armed ?: return
        armed = null
        main.removeCallbacks(disarm)
        b.text = armedLabel
    }

    private fun talkBackOn() =
        getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true

    /** First tap highlights ("Tap again…"), second acts; clears after 3 s. One tap with TalkBack. */
    private fun twoTap(b: Button, armedText: String, action: () -> Unit) {
        b.setOnClickListener {
            if (talkBackOn() || armed === b) {
                disarmNow()
                action()
                return@setOnClickListener
            }
            disarmNow()
            armed = b
            armedLabel = b.text
            b.text = armedText
            b.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
            main.postDelayed(disarm, 3_000)
        }
    }

    // ------------------------------------------------------------------ view helpers

    private fun text(s: String, sp: Float, bold: Boolean = false) = TextView(this).apply {
        text = s
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun button(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        isAllCaps = false
        setOnClickListener { onClick() }
    }
}
