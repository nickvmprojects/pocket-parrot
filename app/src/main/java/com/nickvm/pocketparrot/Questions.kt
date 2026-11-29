package com.nickvm.pocketparrot

import android.content.Context
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID

/**
 * v0.9: the Quick questions companion (Big "?": sunshine-yellow tuque with a big "?", berry-red
 * hair; the "?" turns into "!" when the answer arrives). Ask by voice; one cheap Haiku call
 * answers (no web search). The card stays until its ✕ (or the 7-tap close), moves with the
 * bubble, and locks the bubble meanwhile. On the card:
 * - Look it up: the same question again with web search (1–2 searches), replacing the answer.
 * - Ask more: listen for a follow-up that keeps the conversation as context.
 * Every question and answer goes to the phone log (last 50) and to `qa/2026-11.md` in the ideas repo.
 * Spec: HANDOFF_v0.9.md.
 */
object QuestionsCompanion : CompanionModule {
    override val id = "quick_questions"
    override val label = "Quick questions"
    override val inputLanguage = "en"

    override val frames: Map<String, Int> = mapOf(
        "idle" to R.drawable.bubble_qa_idle_01,
        "blink" to R.drawable.bubble_qa_blink_01,
        "listen1" to R.drawable.bubble_qa_listen_01,
        "listen2" to R.drawable.bubble_qa_listen_02,
        "speak2" to R.drawable.bubble_qa_speak_02,
        "speak3" to R.drawable.bubble_qa_speak_03,
        "think" to R.drawable.bubble_qa_think_01,
        "done" to R.drawable.bubble_qa_done_01,
        "error" to R.drawable.bubble_qa_error_01,
    )

    private const val MAX_TURNS_SENT = 4
    private const val ANSWER_TOKENS = 450
    private const val LOOKUP_TOKENS = 700

    private fun basePrompt(): String {
        val today = LocalDate.now(ZoneId.of("America/Vancouver"))
            .format(DateTimeFormatter.ofPattern("EEEE, MMMM d, yyyy", Locale.CANADA))
        return """
You answer quick questions from Nicholas's phone. The answer is shown on a small card. Be fast and direct.
- Answer in 1–3 sentences. Lead with the answer; no preamble and don't restate the question.
- Use a short list (at most 6 short "- " items) only when the answer is naturally a list or steps. No headers, no bold, no other markdown.
- Give specific answers (a number, date, name) rather than vague ranges when you can.
- No follow-up offers and no filler caveats. Exception: keep one short line if health, money or safety is involved.
- If the question is ambiguous, give the most likely answer plus one line on the alternative. Don't ask clarifying questions.
- If you're not sure, say so in a few words instead of guessing.
- If the question is too big for a quick answer, say so in one line and give the short version anyway.
- Questions are dictated by voice: read past transcription errors. If your interpretation changes the answer, state it briefly ("Assuming you meant X:").
- Reply in the language of the question (English, Spanish, Portuguese or French).
- Defaults: he's in Vancouver, BC. Use metric units, CAD and Pacific time unless he says otherwise. Today is $today.
""".trim()
    }

    private fun answerPrompt() = basePrompt() + "\n- You can't search the web for this answer. If it depends on " +
        "current information (prices, hours, weather, news, sports, who holds a role, product or software " +
        "versions), answer from what you know and add a few words saying it may be out of date: he can tap Look it up."

    private fun lookupPrompt() = basePrompt() + "\n- Search the web (one or two searches) and answer from what " +
        "you find, still in 1–3 sentences. Don't describe the search. End with the main source's site name in parentheses."

    // ------------------------------------------------------------------ the conversation on the card

    private class Turn(val logId: String, val question: String) {
        var answer: String? = null
        var error: String? = null
        var lookedUp = false
        var busy = false
    }

    private class Card(val shell: CardKit.Shell) {
        val turns = mutableListOf<Turn>()
        lateinit var thread: LinearLayout
        lateinit var scroll: ScrollView
        lateinit var status: TextView
        lateinit var lookUp: TextView
        lateinit var askMore: TextView
        lateinit var retry: TextView
        var followUpListening = false
    }

    private var card: Card? = null

    /** Locked while the card is up, except right after Ask more (the follow-up listen). */
    override fun canStartListening(host: CompanionHost) = card == null

    override fun onBlocked(host: CompanionHost) {
        val qc = card ?: return
        host.haptic(confirm = false)
        setStatus(qc, "Close this card (✕) first, or tap Ask more.", CardKit.AMBER)
        qc.shell.frame.announceForAccessibility("Close this card first, or tap Ask more")
    }

    /** 7-tap close, settings switch, service stop. */
    override fun onInterrupt(host: CompanionHost) {
        if (card != null) closeCard(host)
    }

    override fun onListeningEnded(host: CompanionHost) {
        val qc = card ?: return
        if (!qc.followUpListening) return
        qc.followUpListening = false
        setStatus(qc, "Didn't catch a follow-up. Tap Ask more to try again.")
        refreshButtons(qc)
        host.setBubbleState(BubbleState.DONE)
    }

    override fun onSpeech(host: CompanionHost, text: String, endedEarly: Boolean) {
        val qc = card ?: newCard(host)
        qc.followUpListening = false
        val turn = Turn(UUID.randomUUID().toString(), text.trim())
        qc.turns += turn
        ask(host, qc, turn, lookUp = false)
    }

    private fun ask(host: CompanionHost, qc: Card, turn: Turn, lookUp: Boolean) {
        val c = host.context
        turn.error = null
        if (!Ideas.online(c)) {
            turn.error = "No connection. Tap Try again when you're online."
            render(host, qc)
            host.setBubbleState(BubbleState.ERROR)
            return
        }
        turn.busy = true
        setStatus(qc, if (lookUp) "Looking it up on the web…" else "Thinking…")
        render(host, qc)
        host.setBubbleState(BubbleState.THINKING)
        val messages = JSONArray()
        val idx = qc.turns.indexOf(turn)
        qc.turns.subList(maxOf(0, idx - MAX_TURNS_SENT + 1), idx).forEach { t ->
            val a = t.answer ?: return@forEach
            messages.put(JSONObject().put("role", "user").put("content", t.question))
            messages.put(JSONObject().put("role", "assistant").put("content", a))
        }
        messages.put(JSONObject().put("role", "user").put("content", turn.question))
        val action = when {
            lookUp -> "look_up"
            idx > 0 -> "follow_up"
            else -> "answer"
        }
        Thread {
            val r = runCatching {
                Usage.withAction(action) {
                    Translator.chat(
                        c, id, if (lookUp) lookupPrompt() else answerPrompt(), messages,
                        if (lookUp) LOOKUP_TOKENS else ANSWER_TOKENS, webSearch = lookUp,
                    )
                }
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                turn.busy = false
                r.onSuccess { reply ->
                    turn.answer = clean(reply.text)
                    if (lookUp) turn.lookedUp = true
                    runCatching { QaLog.save(c, turn.logId, turn.question, turn.answer!!, turn.lookedUp) }
                    Uploader.schedule(c, 60_000) // log goes to GitHub in the background
                }.onFailure { e -> turn.error = e.message ?: "Couldn't get an answer." }
                if (card !== qc || !host.isAlive()) return@post
                qc.status.visibility = View.GONE
                render(host, qc)
                if (turn.error != null) {
                    host.setBubbleState(BubbleState.ERROR)
                    qc.shell.frame.announceForAccessibility(turn.error.orEmpty())
                } else {
                    host.haptic(confirm = true)
                    host.setBubbleState(BubbleState.DONE)
                    qc.shell.frame.announceForAccessibility(turn.answer.orEmpty())
                }
            }
        }.start()
    }

    /** Markdown the model may still add: bold markers, headers. */
    private fun clean(s: String) = s.replace("**", "").lines().joinToString("\n") { it.removePrefix("### ").removePrefix("## ") }.trim()

    private fun newCard(host: CompanionHost): Card {
        val c = host.context
        lateinit var qc: Card
        qc = Card(CardKit.shell(c) { if (card === qc) closeCard(host) })
        card = qc
        val col = qc.shell.col
        qc.thread = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        qc.scroll = CardKit.capped(c, 320, qc.thread)
        col.addView(qc.scroll)
        qc.status = CardKit.text(c, 12f, CardKit.DIM).apply {
            setPadding(0, CardKit.dp(c, 6), 0, 0)
            visibility = View.GONE
        }
        col.addView(qc.status)
        val buttons = CardKit.row(c).apply { setPadding(0, CardKit.dp(c, 8), 0, 0) }
        qc.lookUp = CardKit.pill(c, "Look it up", "Look it up on the web", primary = false).apply {
            setOnClickListener {
                val t = qc.turns.lastOrNull() ?: return@setOnClickListener
                if (card !== qc || t.busy || qc.followUpListening) return@setOnClickListener
                ask(host, qc, t, lookUp = true)
            }
        }
        qc.askMore = CardKit.pill(c, "Ask more", "Ask a follow-up question", primary = true).apply {
            setOnClickListener {
                if (card !== qc || qc.turns.any { it.busy } || qc.followUpListening) return@setOnClickListener
                qc.followUpListening = true
                setStatus(qc, "Listening for your follow-up… tap the bubble when you're done.")
                refreshButtons(qc)
                if (!host.listenForFollowUp()) {
                    qc.followUpListening = false
                    setStatus(qc, "Couldn't start listening.", CardKit.RED)
                    refreshButtons(qc)
                }
            }
        }
        qc.retry = CardKit.pill(c, "Try again", "Ask again", primary = false).apply {
            setOnClickListener {
                val t = qc.turns.lastOrNull() ?: return@setOnClickListener
                if (card !== qc || t.busy) return@setOnClickListener
                ask(host, qc, t, lookUp = t.lookedUp)
            }
        }
        buttons.addView(CardKit.spaced(qc.lookUp, c))
        buttons.addView(CardKit.spaced(qc.askMore, c))
        buttons.addView(qc.retry)
        col.addView(buttons)
        return qc
    }

    private fun render(host: CompanionHost, qc: Card) {
        val c = host.context
        qc.thread.removeAllViews()
        qc.turns.forEachIndexed { i, t ->
            qc.thread.addView(CardKit.text(c, 13f, CardKit.SOFT).apply {
                text = "“${t.question}”"
                setPadding(0, if (i == 0) 0 else CardKit.dp(c, 10), 0, CardKit.dp(c, 3))
            })
            val body = when {
                t.busy -> "…"
                t.error != null -> t.error.orEmpty()
                else -> t.answer.orEmpty()
            }
            qc.thread.addView(CardKit.text(c, 16f, if (t.error != null && !t.busy) CardKit.RED else CardKit.WHITE).apply {
                text = body
            })
            if (t.lookedUp && !t.busy && t.error == null) {
                qc.thread.addView(CardKit.text(c, 11f, CardKit.DIM).apply { text = "Looked up on the web" })
            }
        }
        refreshButtons(qc)
        host.showCompanionCard(qc.shell.frame) // re-layout (and keep it beside the bubble)
        qc.scroll.post { qc.scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun refreshButtons(qc: Card) {
        val last = qc.turns.lastOrNull()
        val busy = qc.turns.any { it.busy } || qc.followUpListening
        val failed = last?.error != null
        val answered = last != null && last.answer != null
        qc.lookUp.visibility = if (!busy && !failed && answered && last?.lookedUp == false) View.VISIBLE else View.GONE
        qc.askMore.visibility = if (!busy && !failed && answered) View.VISIBLE else View.GONE
        qc.retry.visibility = if (!busy && failed) View.VISIBLE else View.GONE
    }

    private fun setStatus(qc: Card, s: String, color: Int = CardKit.DIM) {
        qc.status.text = s
        qc.status.setTextColor(color)
        qc.status.visibility = View.VISIBLE
    }

    private fun closeCard(host: CompanionHost) {
        if (card == null) return
        card = null
        host.dismissCompanionCard()
    }
}

/** Questions and answers: the last 50 on the phone (qa.json), all of them in `qa/<month>.md` in the ideas repo. */
object QaLog {
    private const val KEEP = 50
    private val store = JsonStore("qa.json")
    private val STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun save(c: Context, id: String, question: String, answer: String, lookedUp: Boolean) = store.edit(c) { items ->
        val e = items.firstOrNull { it.optString("id") == id }
            ?: JSONObject().put("id", id).put("createdAt", System.currentTimeMillis()).also { items += it }
        e.put("question", question).put("answer", answer).put("lookedUp", lookedUp).put("pushed", false)
        // Keep the newest 50, but never drop one that isn't on GitHub yet.
        val sorted = items.sortedByDescending { it.optLong("createdAt") }
        val drop = sorted.drop(KEEP).filter { it.optBoolean("pushed") }.toSet()
        items.removeAll { it in drop }
    }

    fun recent(c: Context): List<JSONObject> = store.all(c).sortedByDescending { it.optLong("createdAt") }

    fun toUpload(c: Context) = store.all(c).count { !it.optBoolean("pushed") }

    fun entry(e: JSONObject): String {
        val t = Usage.epochToLocal(e.optLong("createdAt")).format(STAMP)
        val tail = if (e.optBoolean("lookedUp")) " · looked up" else ""
        return "### $t$tail\n**Q:** ${e.optString("question").trim()}\n\n**A:** ${e.optString("answer").trim()}\n"
    }

    /** Uploader thread: appends every unpushed entry to its month file, one commit per month. */
    fun push(c: Context) {
        val todo = store.all(c).filter { !it.optBoolean("pushed") }.sortedBy { it.optLong("createdAt") }
        for ((month, entries) in todo.groupBy { Usage.epochToLocal(it.optLong("createdAt")).toLocalDate().toString().take(7) }) {
            Ideas.updateFile(c, "qa/$month.md", "qa: $month (${entries.size})", { "# Quick questions — $month\n" }) { content ->
                val sb = StringBuilder(content.trimEnd()).append("\n\n")
                entries.forEach { sb.append(entry(it)).append('\n') }
                sb.toString().trimEnd() + "\n"
            }
            val ids = entries.map { it.optString("id") }.toSet()
            store.edit(c) { items -> items.filter { it.optString("id") in ids }.forEach { it.put("pushed", true) } }
        }
    }
}
