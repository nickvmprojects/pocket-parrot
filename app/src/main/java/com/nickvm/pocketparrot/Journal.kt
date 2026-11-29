package com.nickvm.pocketparrot

import android.os.Handler
import android.os.Looper
import android.view.View
import android.content.Context
import org.json.JSONObject
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * v0.9: the Journal companion (Sage: sage-green tuque, leaf pin, silver hair, scarf, thick black
 * glasses). Say what happened, a thought, or how you feel; the card shows the words with an
 * optional mood, and Save / Discard (two taps). Saved entries go to the ideas repo, one file per
 * day: `journal/2026/11/2026-11-29.md`. No Claude call: costs nothing.
 * Never lose an entry: saved on the phone first, uploaded by the same job as the ideas.
 * Spec: HANDOFF_v0.9.md.
 */
object JournalCompanion : CompanionModule {
    override val id = "journal"
    override val label = "Journal"
    override val inputLanguage = "en"

    override val frames: Map<String, Int> = mapOf(
        "idle" to R.drawable.bubble_jnl_idle_01,
        "blink" to R.drawable.bubble_jnl_blink_01,
        "listen1" to R.drawable.bubble_jnl_listen_01,
        "listen2" to R.drawable.bubble_jnl_listen_02,
        "speak2" to R.drawable.bubble_jnl_speak_02,
        "speak3" to R.drawable.bubble_jnl_speak_03,
        "think" to R.drawable.bubble_jnl_think_01,
        "done" to R.drawable.bubble_jnl_done_01,
        "error" to R.drawable.bubble_jnl_error_01,
    )

    private val main = Handler(Looper.getMainLooper())
    private const val SAVED_VISIBLE_MS = 2_500L
    private const val PROBLEM_VISIBLE_MS = 6_000L

    private class Card(val shell: CardKit.Shell, val entryId: String, val twoTap: CardKit.TwoTap) {
        var deciding = true
        var mood = -1
        val moodViews = mutableListOf<android.widget.TextView>()
        lateinit var title: android.widget.TextView
        lateinit var status: android.widget.TextView
        lateinit var buttons: View
        lateinit var moodBlock: View
        var fade: Runnable? = null
    }

    private var card: Card? = null

    override fun onSpeech(host: CompanionHost, text: String, endedEarly: Boolean) {
        val e = runCatching { JournalStore.add(host.context, text) }.getOrElse {
            host.showError("Couldn't save the entry on the phone (${it.javaClass.simpleName}).", english = text)
            return
        }
        showCard(host, e)
    }

    override fun canStartListening(host: CompanionHost) = card?.deciding != true

    override fun onBlocked(host: CompanionHost) {
        val jc = card ?: return
        host.haptic(confirm = false)
        setStatus(jc, "Choose Save or Discard first", CardKit.AMBER)
        jc.shell.frame.announceForAccessibility("Choose Save or Discard first")
    }

    /** An entry left waiting (bubble closed while its card was up) comes back when Sage is idle. */
    override fun onIdle(host: CompanionHost) {
        if (card != null) return
        val e = JournalStore.oldestWaiting(host.context) ?: return
        showCard(host, e)
    }

    override fun onInterrupt(host: CompanionHost) {
        // The entry stays WAITING on the phone; its card comes back next time.
        closeCard(host, dismiss = true)
    }

    override fun badge(c: Context): Int = JournalStore.waitingFast(c)

    private val TIME = DateTimeFormatter.ofPattern("EEE h:mm a", Locale.CANADA)

    private fun showCard(host: CompanionHost, e: JSONObject) {
        val c = host.context
        closeCard(host, dismiss = false)
        val jc = Card(CardKit.shell(c, onClose = null), e.getString("id"), CardKit.TwoTap(c) { host.haptic(false) })
        card = jc
        val col = jc.shell.col
        jc.title = CardKit.text(c, 16f, CardKit.WHITE, bold = true).apply {
            text = "Journal · " + Usage.epochToLocal(e.getLong("createdAt")).format(TIME)
        }
        col.addView(jc.title)
        val words = CardKit.text(c, 15f, 0xFFE8EAED.toInt()).apply {
            text = e.getString("text").trim()
            setPadding(0, CardKit.dp(c, 6), 0, 0)
            setTextIsSelectable(false)
        }
        col.addView(CardKit.capped(c, 200, words))

        // Optional mood: single tap selects, tap again clears.
        val moodCol = android.widget.LinearLayout(c).apply { orientation = android.widget.LinearLayout.VERTICAL }
        moodCol.addView(CardKit.text(c, 12f, CardKit.DIM).apply {
            text = "Mood (optional)"
            setPadding(0, CardKit.dp(c, 8), 0, CardKit.dp(c, 4))
        })
        val moods = CardKit.row(c)
        JournalStore.MOODS.forEachIndexed { i, (emoji, word) ->
            val v = CardKit.pill(c, emoji, "Mood: $word", primary = false).apply {
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f)
                setPadding(CardKit.dp(c, 6), 0, CardKit.dp(c, 6), 0)
                setOnClickListener {
                    if (card !== jc || !jc.deciding) return@setOnClickListener
                    jc.mood = if (jc.mood == i) -1 else i
                    host.haptic(false)
                    refreshMoods(c, jc)
                    announceForAccessibility(if (jc.mood == i) "Mood $word selected" else "Mood cleared")
                }
            }
            jc.moodViews += v
            moods.addView(CardKit.spaced(v, c, 6))
        }
        moodCol.addView(android.widget.HorizontalScrollView(c).apply {
            isHorizontalScrollBarEnabled = false
            addView(moods)
        })
        jc.moodBlock = moodCol
        col.addView(moodCol)

        jc.status = CardKit.text(c, 12f, CardKit.DIM).apply {
            setPadding(0, CardKit.dp(c, 6), 0, 0)
            text = if (CardKit.talkBackOn(c)) "" else "Tap Save or Discard twice."
            visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        }
        col.addView(jc.status)

        val buttons = CardKit.row(c).apply { setPadding(0, CardKit.dp(c, 8), 0, 0) }
        val saveBtn = CardKit.pill(c, "Save", "Save to your journal", primary = true)
        jc.twoTap.bind(saveBtn, { card === jc && jc.deciding }) { save(host, jc) }
        buttons.addView(CardKit.spaced(saveBtn, c))
        val discardBtn = CardKit.pill(c, "Discard", "Discard this entry", primary = false)
        jc.twoTap.bind(discardBtn, { card === jc && jc.deciding }) { discard(host, jc) }
        buttons.addView(discardBtn)
        jc.buttons = buttons
        col.addView(buttons)

        host.setBubbleState(BubbleState.DONE)
        host.showCompanionCard(jc.shell.frame)
        jc.shell.frame.announceForAccessibility("Journal entry. Pick a mood if you like, then Save or Discard.")
    }

    private fun refreshMoods(c: Context, jc: Card) {
        jc.moodViews.forEachIndexed { i, v -> v.background = CardKit.pillBg(c, primary = false, selected = i == jc.mood) }
    }

    private fun setStatus(jc: Card, s: String, color: Int = CardKit.DIM) {
        jc.status.text = s
        jc.status.setTextColor(color)
        jc.status.visibility = View.VISIBLE
    }

    private fun endDeciding(jc: Card) {
        jc.deciding = false
        jc.twoTap.disarm()
        jc.buttons.visibility = View.GONE
        jc.moodBlock.visibility = View.GONE
    }

    private fun save(host: CompanionHost, jc: Card) {
        if (card !== jc || !jc.deciding) return
        val c = host.context
        endDeciding(jc)
        JournalStore.update(c, jc.entryId) {
            it.put("mood", jc.mood)
            it.put("status", JournalStore.SAVED)
        }
        val moodText = JournalStore.MOODS.getOrNull(jc.mood)?.let { " · ${it.first}" }.orEmpty()
        jc.title.text = "Saved$moodText ✓"
        host.haptic(confirm = true)
        if (!Ideas.online(c)) {
            Uploader.schedule(c)
            setStatus(jc, "Saved on the phone. It goes to your journal on GitHub when you're online.")
            jc.shell.frame.announceForAccessibility("Saved on the phone")
            fadeLater(host, jc, PROBLEM_VISIBLE_MS)
            return
        }
        setStatus(jc, "Saving to your journal…")
        host.setBubbleState(BubbleState.THINKING)
        Uploader.run(c, { JournalStore.push(it) }) { r ->
            if (card !== jc) return@run
            host.setBubbleState(BubbleState.DONE)
            r.onSuccess {
                setStatus(jc, "In your journal ✓", CardKit.GREEN)
                jc.shell.frame.announceForAccessibility("Saved to your journal")
                fadeLater(host, jc, SAVED_VISIBLE_MS)
            }.onFailure { e ->
                Uploader.schedule(c)
                setStatus(jc, (e.message ?: "Couldn't upload it.") + "\nSaved on the phone; it'll upload automatically.", CardKit.RED)
                fadeLater(host, jc, PROBLEM_VISIBLE_MS)
            }
        }
    }

    private fun discard(host: CompanionHost, jc: Card) {
        if (card !== jc || !jc.deciding) return
        endDeciding(jc)
        JournalStore.update(host.context, jc.entryId) { it.put("status", JournalStore.DISCARDED) }
        jc.title.text = "Discarded"
        jc.status.visibility = View.GONE
        jc.shell.frame.announceForAccessibility("Discarded")
        host.setBubbleState(BubbleState.IDLE)
        fadeLater(host, jc, 1_000L)
    }

    private fun fadeLater(host: CompanionHost, jc: Card, ms: Long) {
        jc.fade?.let { main.removeCallbacks(it) }
        val f = Runnable {
            if (card !== jc) return@Runnable
            jc.shell.frame.animate().alpha(0f).setDuration(400).withEndAction {
                if (card === jc) closeCard(host, dismiss = true)
            }.start()
        }
        jc.fade = f
        main.postDelayed(f, ms)
    }

    private fun closeCard(host: CompanionHost, dismiss: Boolean) {
        val jc = card ?: return
        card = null
        jc.twoTap.disarm()
        jc.fade?.let { main.removeCallbacks(it) }
        jc.shell.frame.animate().cancel()
        if (dismiss) host.dismissCompanionCard()
    }
}

/** Journal entries on the phone (journal.json) and their upload to the ideas repo. */
object JournalStore {
    const val WAITING = "WAITING"     // card up / not decided yet
    const val SAVED = "SAVED"         // to upload
    const val PUSHED = "PUSHED"
    const val DISCARDED = "DISCARDED"
    private const val KEEP_MS = 7L * 24 * 3600 * 1000

    val MOODS = listOf("😞" to "Very low", "😕" to "Low", "😐" to "Okay", "🙂" to "Good", "😄" to "Great")

    private val store = JsonStore("journal.json")

    @Volatile private var waitingCount = -1

    private fun prune(items: MutableList<JSONObject>) {
        val now = System.currentTimeMillis()
        items.removeAll {
            val st = it.optString("status")
            (st == PUSHED || st == DISCARDED) && now - it.optLong("updatedAt") > KEEP_MS
        }
        waitingCount = items.count { it.optString("status") == WAITING }
    }

    fun add(c: Context, text: String): JSONObject = store.edit(c) { items ->
        val now = System.currentTimeMillis()
        val e = JSONObject().put("id", UUID.randomUUID().toString()).put("createdAt", now)
            .put("text", text).put("mood", -1).put("status", WAITING).put("updatedAt", now)
        items += e
        prune(items)
        e
    }

    fun update(c: Context, id: String, change: (JSONObject) -> Unit) = store.edit(c) { items ->
        items.firstOrNull { it.optString("id") == id }?.let { change(it); it.put("updatedAt", System.currentTimeMillis()) }
        prune(items)
    }

    fun oldestWaiting(c: Context): JSONObject? =
        store.all(c).filter { it.optString("status") == WAITING }.minByOrNull { it.optLong("createdAt") }

    fun waitingFast(c: Context): Int {
        if (waitingCount < 0) waitingCount = store.all(c).count { it.optString("status") == WAITING }
        return waitingCount
    }

    fun toUpload(c: Context): Int = store.all(c).count { it.optString("status") == SAVED }

    private val DAY_TITLE = DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.CANADA)
    private val HM = DateTimeFormatter.ofPattern("HH:mm")

    fun dayFile(createdAt: Long): String {
        val d = Usage.epochToLocal(createdAt).toLocalDate()
        return String.format(Locale.US, "journal/%04d/%02d/%s.md", d.year, d.monthValue, d)
    }

    fun entry(e: JSONObject): String {
        val t = Usage.epochToLocal(e.getLong("createdAt"))
        val mood = MOODS.getOrNull(e.optInt("mood", -1))?.let { " · ${it.first} ${it.second}" }.orEmpty()
        val quote = e.getString("text").trim().lines().joinToString("\n") { "> $it" }
        return "### ${t.format(HM)}$mood\n$quote\n"
    }

    /** Uploader thread: uploads every SAVED entry, one commit per day file. Throws on failure. */
    fun push(c: Context) {
        val saved = store.all(c).filter { it.optString("status") == SAVED }.sortedBy { it.optLong("createdAt") }
        var error: Exception? = null
        for ((file, entries) in saved.groupBy { dayFile(it.getLong("createdAt")) }) {
            try {
                val day = Usage.epochToLocal(entries[0].getLong("createdAt"))
                val msg = "journal: ${day.toLocalDate()} (${entries.size} ${if (entries.size == 1) "entry" else "entries"})"
                Ideas.updateFile(c, file, msg, { "# Journal — ${day.format(DAY_TITLE)}\n" }) { content ->
                    val sb = StringBuilder(content.trimEnd()).append("\n\n")
                    entries.forEach { sb.append(entry(it)).append('\n') }
                    sb.toString().trimEnd() + "\n"
                }
                val ids = entries.map { it.getString("id") }.toSet()
                store.edit(c) { items ->
                    items.filter { it.optString("id") in ids }.forEach {
                        it.put("status", PUSHED).put("updatedAt", System.currentTimeMillis())
                    }
                    prune(items)
                }
            } catch (e: Exception) {
                error = e
                if ((e as? Ideas.GitHubException)?.authProblem == true) break
            }
        }
        error?.let { throw it }
    }
}
