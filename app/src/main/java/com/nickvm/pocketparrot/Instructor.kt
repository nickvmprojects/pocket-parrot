package com.nickvm.pocketparrot

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

/**
 * v0.11: the French instructor (wine-red beret, half-moon glasses, chalkboard). Coaches Nicholas toward
 * NCLC 5 (aiming at NCLC 6 for margin) on TCF Canada, listening and speaking only (reading and writing
 * he studies in a separate chat). Opens only when tapped: a menu card with
 * - Speak: the three TCF speaking tasks. Task 1 (interview) and Task 2 (role-play) are a real
 *   back-and-forth with the examiner (one Haiku call per turn, the examiner's line is spoken in
 *   France French); Task 3 (opinion) is a monologue. Exam mode: no hints, examiner stays in role.
 *   Training mode: a short correction after each answer and a Retry. "Finish & grade" sends the
 *   transcript for a strict score /20, NCLC estimate, P1–P4 errors tagged by PT/EN/ES interference,
 *   a model answer at about NCLC 6 and what the next level needs.
 * - Listen: TCF-style clips (France French TTS, speed setting) with a multiple-choice question. Items
 *   come 12 at a time from one Haiku call when the queue is empty. Exam: one play only.
 * - Review: spaced repetition (no API calls) over the error ledger, the phrase bank and phrases from
 *   the translators' history ([TranslationLog]).
 * - Copy progress record: the same format as his reading/writing tutor chat's record.
 * The error ledger (recurring patterns) lives on the phone; its top 10 go with each grading call.
 * Spec: HANDOFF_v0.11.md.
 */
object InstructorCompanion : CompanionModule {
    override val id = "instructor"
    override val label = "French instructor"
    override val inputLanguage = "fr"

    override val frames: Map<String, Int> = mapOf(
        "idle" to R.drawable.bubble_tcf_idle_01,
        "blink" to R.drawable.bubble_tcf_blink_01,
        "listen1" to R.drawable.bubble_tcf_listen_01,
        "listen2" to R.drawable.bubble_tcf_listen_02,
        "speak2" to R.drawable.bubble_tcf_speak_02,
        "speak3" to R.drawable.bubble_tcf_speak_03,
        "think" to R.drawable.bubble_tcf_think_01,
        "done" to R.drawable.bubble_tcf_done_01,
        "error" to R.drawable.bubble_tcf_error_01,
    )

    private val main = Handler(Looper.getMainLooper())

    // ------------------------------------------------------------------ state

    private enum class Screen { MENU, SPEAK, RESULT, LISTEN, REVIEW }

    private class Turn(val examiner: Boolean, var text: String, var fix: String = "")

    private class Session(val task: Int, val exam: Boolean, val consigne: String) {
        val turns = mutableListOf<Turn>()
        val startedAt = SystemClock.elapsedRealtime()
        var busy = false
        var listening = false
        var grade: JSONObject? = null
        var showAll = false
        var showModel = false
    }

    private class Card(val shell: CardKit.Shell) {
        var screen = Screen.MENU
        lateinit var body: LinearLayout
        lateinit var scroll: ScrollView
        lateinit var status: TextView
        lateinit var buttons: LinearLayout
        var header: TextView? = null
    }

    private var card: Card? = null
    private var host: CompanionHost? = null
    private var session: Session? = null
    private var listen: JSONObject? = null       // current listening item
    private var listenPlays = 0
    private var listenAnswer = -1
    private var listenBusy = false
    private var review: MutableList<ReviewItem> = mutableListOf()
    private var reviewShown = false
    private var reviewDone = 0

    // ------------------------------------------------------------------ CompanionModule

    /** Tap: open the menu; on a Speak screen waiting for an answer, record it; otherwise close the card. */
    override fun onTapInstead(host: CompanionHost): Boolean {
        this.host = host
        val ic = card
        if (ic == null) {
            openCard(host)
            return true
        }
        val s = session
        if (ic.screen == Screen.SPEAK && s != null && !s.busy) {
            // After the host's own "tap handled" reset to idle, so listening isn't undone.
            main.post { if (card === ic && session === s) record(host, ic, s) }
            return true
        }
        closeCard(host)
        return true
    }

    override fun onInterrupt(host: CompanionHost) {
        if (card != null) closeCard(host)
    }

    override fun onListeningEnded(host: CompanionHost) {
        val ic = card ?: return
        val s = session ?: return
        if (!s.listening) return
        s.listening = false
        setStatus(ic, "Didn't catch that. Tap 🎙 Answer (or the bubble) to try again.", CardKit.AMBER)
        render(host)
        host.setBubbleState(BubbleState.IDLE)
    }

    override fun onSpeech(host: CompanionHost, text: String, endedEarly: Boolean) {
        val ic = card
        val s = session
        if (ic == null || s == null || ic.screen != Screen.SPEAK) {
            host.setBubbleState(BubbleState.IDLE)
            return
        }
        s.listening = false
        val said = text.trim()
        if (said.isEmpty()) return onListeningEnded(host)
        s.turns += Turn(examiner = false, text = said)
        if (s.task == 3) { // monologue: no examiner turn
            setStatus(ic, "Add more with 🎙, or Finish & grade.")
            host.setBubbleState(BubbleState.DONE)
            render(host)
            return
        }
        examinerTurn(host, ic, s)
    }

    // ------------------------------------------------------------------ card + menu

    private fun openCard(host: CompanionHost) {
        val c = host.context
        lateinit var ic: Card
        ic = Card(CardKit.shell(c) { if (card === ic) closeCard(host) })
        card = ic
        val col = ic.shell.col
        ic.header = CardKit.text(c, 12f, CardKit.DIM).also { col.addView(it) }
        ic.body = LinearLayout(c).apply { orientation = LinearLayout.VERTICAL }
        ic.scroll = CardKit.capped(c, 340, ic.body)
        col.addView(ic.scroll)
        ic.status = CardKit.text(c, 12f, CardKit.DIM).apply {
            setPadding(0, CardKit.dp(c, 6), 0, 0)
            visibility = View.GONE
        }
        col.addView(ic.status)
        ic.buttons = LinearLayout(c).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, CardKit.dp(c, 6), 0, 0)
        }
        col.addView(ic.buttons)
        show(host, Screen.MENU)
        main.post(ticker)
    }

    private fun closeCard(host: CompanionHost) {
        val s = session
        card = null
        session = null
        main.removeCallbacks(ticker)
        if (s?.listening == true) s.listening = false
        host.stopSpeaking()
        host.dismissCompanionCard()
    }

    private fun show(host: CompanionHost, screen: Screen) {
        val ic = card ?: return
        ic.screen = screen
        ic.status.visibility = View.GONE
        render(host)
        ic.scroll.post { ic.scroll.scrollTo(0, 0) }
    }

    private fun render(host: CompanionHost) {
        val ic = card ?: return
        ic.body.removeAllViews()
        ic.buttons.removeAllViews()
        when (ic.screen) {
            Screen.MENU -> renderMenu(host, ic)
            Screen.SPEAK -> renderSpeak(host, ic)
            Screen.RESULT -> renderResult(host, ic)
            Screen.LISTEN -> renderListen(host, ic)
            Screen.REVIEW -> renderReview(host, ic)
        }
        updateHeader()
        host.showCompanionCard(ic.shell.frame)
    }

    private fun renderMenu(host: CompanionHost, ic: Card) {
        val c = host.context
        val exam = InstructorPrefs.exam(c)
        ic.body.addView(line(c, "TCF Canada · aiming at NCLC 5 (practising at 6)", 14f, CardKit.WHITE, bold = true))
        ic.body.addView(line(c, InstructorStats.menuLine(c), 12f, CardKit.SOFT))
        Spend.warningLine(c).takeIf { it.isNotEmpty() }?.let { ic.body.addView(line(c, it, 12f, CardKit.AMBER)) }
        buttonRow(c, ic,
            toggle(c, "Exam", exam) { InstructorPrefs.setExam(c, true); render(host) },
            toggle(c, "Training", !exam) { InstructorPrefs.setExam(c, false); render(host) },
        )
        ic.buttons.addView(line(c, "Speak — 1 interview · 2 role-play · 3 opinion", 12f, CardKit.DIM))
        buttonRow(c, ic,
            pill(c, "Task 1", "Speaking task 1, interview") { startSpeak(host, 1) },
            pill(c, "Task 2", "Speaking task 2, role-play") { startSpeak(host, 2) },
            pill(c, "Task 3", "Speaking task 3, opinion") { startSpeak(host, 3) },
        )
        val due = Review.dueCount(c)
        buttonRow(c, ic,
            pill(c, "Listen", "Listening drill", primary = true) { startListen(host) },
            pill(c, if (due > 0) "Review ($due)" else "Review", "Review") { startReview(host) },
        )
        buttonRow(c, ic, pill(c, "Copy progress record", "Copy the progress record") {
            val text = InstructorStats.progressRecord(c)
            c.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText("Progress record", text))
            host.haptic(confirm = true)
            setStatus(ic, "Copied. Paste it into your reading/writing tutor chat.", CardKit.GREEN)
        })
    }

    // ------------------------------------------------------------------ Speak

    private val ticker = object : Runnable {
        override fun run() {
            if (card == null) return
            updateHeader()
            main.postDelayed(this, 1_000)
        }
    }

    private fun updateHeader() {
        val ic = card ?: return
        val h = ic.header ?: return
        val s = session
        h.text = when {
            ic.screen == Screen.SPEAK && s != null -> {
                val sec = ((SystemClock.elapsedRealtime() - s.startedAt) / 1000).toInt()
                val limit = Tasks.seconds(s.task)
                h.setTextColor(if (sec > limit) CardKit.AMBER else CardKit.DIM)
                "Task ${s.task} · ${if (s.exam) "Exam" else "Training"} · ${mmss(sec)} / ${mmss(limit)}"
            }
            ic.screen == Screen.RESULT && s != null -> "Task ${s.task} · ${if (s.exam) "Exam" else "Training"} · result"
            ic.screen == Screen.LISTEN -> {
                val hc = host?.context ?: return
                "Listening · ${if (InstructorPrefs.exam(hc)) "Exam: one play" else "Training"} · speed: ${InstructorPrefs.speedLabel(hc).lowercase(Locale.ROOT)}"
            }
            ic.screen == Screen.REVIEW -> "Review · ${reviewDone} done"
            else -> "French instructor"
        }.also { if (ic.screen != Screen.SPEAK) h.setTextColor(CardKit.DIM) }
    }

    private fun mmss(sec: Int) = String.format(Locale.US, "%d:%02d", sec / 60, sec % 60)

    private fun startSpeak(host: CompanionHost, task: Int) {
        val c = host.context
        val exam = InstructorPrefs.exam(c)
        val t = Tasks.pick(c, task)
        val s = Session(task, exam, t.consigne)
        session = s
        if (t.opener.isNotEmpty()) s.turns += Turn(examiner = true, text = t.opener)
        show(host, Screen.SPEAK)
        val ic = card ?: return
        setStatus(ic, if (task == 3) "Tap 🎙 Answer (or the bubble), speak, then tap the bubble to stop." else
            "Listen, then tap 🎙 Answer (or the bubble). Tap the bubble again when you're done.")
        if (t.opener.isNotEmpty()) say(host, t.opener)
    }

    private fun say(host: CompanionHost, text: String) {
        host.speakFrench(text, france = true, rate = InstructorPrefs.speed(host.context)) { err ->
            val ic = card ?: return@speakFrench
            if (err != null && err != "Stopped") setStatus(ic, "Audio: $err", CardKit.AMBER)
        }
    }

    private fun record(host: CompanionHost, ic: Card, s: Session) {
        if (s.busy || s.listening) return
        host.stopSpeaking()
        s.listening = true
        setStatus(ic, "Listening… tap the bubble when you're done.")
        render(host)
        if (!host.listenForFollowUp()) {
            s.listening = false
            setStatus(ic, "Couldn't start listening.", CardKit.RED)
            render(host)
        }
    }

    private fun renderSpeak(host: CompanionHost, ic: Card) {
        val c = host.context
        val s = session ?: return show(host, Screen.MENU)
        ic.body.addView(line(c, s.consigne, 13f, CardKit.SOFT))
        s.turns.forEach { t ->
            ic.body.addView(line(c, (if (t.examiner) "Examinateur : " else "Vous : ") + t.text, 15f,
                if (t.examiner) CardKit.WHITE else 0xFFAECBFA.toInt()))
            if (t.fix.isNotEmpty()) ic.body.addView(line(c, "✎ " + t.fix, 13f, CardKit.AMBER))
        }
        if (s.busy) ic.body.addView(line(c, "…", 15f, CardKit.DIM))
        ic.scroll.post { ic.scroll.fullScroll(View.FOCUS_DOWN) }
        val idle = !s.busy && !s.listening
        val answered = s.turns.any { !it.examiner }
        val row1 = mutableListOf<View>()
        if (idle) row1 += pill(c, "🎙 Answer", "Record your answer", primary = true) { record(host, ic, s) }
        val lastExaminer = s.turns.lastOrNull { it.examiner }
        if (idle && lastExaminer != null) row1 += pill(c, "▶ Repeat", "Hear the examiner again") { say(host, lastExaminer.text) }
        if (idle && !s.exam && answered && s.task != 3 && s.turns.last().examiner) {
            row1 += pill(c, "Retry", "Remove your last answer and try again") {
                // drop the examiner's reply and the answer before it
                if (s.turns.lastOrNull()?.examiner == true) s.turns.removeAt(s.turns.size - 1)
                if (s.turns.lastOrNull()?.examiner == false) s.turns.removeAt(s.turns.size - 1)
                render(host)
                record(host, ic, s)
            }
        }
        if (row1.isNotEmpty()) buttonRow(c, ic, *row1.toTypedArray())
        val row2 = mutableListOf<View>()
        if (idle && answered) row2 += pill(c, "Finish & grade", "Finish and grade") { grade(host, ic, s) }
        if (!s.listening) row2 += pill(c, "Menu", "Back to the menu") { host.stopSpeaking(); session = null; show(host, Screen.MENU) }
        if (row2.isNotEmpty()) buttonRow(c, ic, *row2.toTypedArray())
    }

    private fun examinerTurn(host: CompanionHost, ic: Card, s: Session) {
        val c = host.context
        s.busy = true
        render(host)
        host.setBubbleState(BubbleState.THINKING)
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "user").put("content", "[Commencez la tâche.]"))
        s.turns.forEachIndexed { i, t ->
            if (i == 0 && !t.examiner) messages.put(JSONObject().put("role", "assistant").put("content", "Je vous écoute."))
            messages.put(JSONObject().put("role", if (t.examiner) "assistant" else "user").put("content", t.text))
        }
        val elapsed = ((SystemClock.elapsedRealtime() - s.startedAt) / 1000).toInt()
        val system = Prompts.examiner(s.task, s.exam, s.consigne, elapsed, Tasks.seconds(s.task), Ledger.top(c, 5))
        Thread {
            val r = runCatching {
                Usage.withAction("examiner") { Translator.chat(c, id, system, messages, 350, webSearch = false, timeoutMs = 20_000) }
            }
            main.post {
                s.busy = false
                if (session !== s || card !== ic || !host.isAlive()) return@post
                r.onSuccess { reply ->
                    val parts = reply.text.split(Regex("\\n\\s*FIX\\s*:", RegexOption.IGNORE_CASE), limit = 2)
                    val line = parts[0].trim().removePrefix("Examinateur :").removePrefix("Examinateur:").trim()
                    if (!s.exam && parts.size > 1) s.turns.lastOrNull { !it.examiner }?.fix = parts[1].trim()
                    s.turns += Turn(examiner = true, text = line)
                    ic.status.visibility = View.GONE
                    render(host)
                    say(host, line)
                }.onFailure { e ->
                    setStatus(ic, e.message ?: "The examiner didn't answer. Try 🎙 again.", CardKit.RED)
                    render(host)
                    host.setBubbleState(BubbleState.ERROR)
                }
            }
        }.start()
    }

    private fun grade(host: CompanionHost, ic: Card, s: Session) {
        val c = host.context
        host.stopSpeaking()
        s.busy = true
        setStatus(ic, "Grading…")
        render(host)
        host.setBubbleState(BubbleState.THINKING)
        val elapsed = ((SystemClock.elapsedRealtime() - s.startedAt) / 1000).toInt()
        val transcript = buildString {
            s.turns.forEach { append(if (it.examiner) "EXAMINATEUR: " else "CANDIDAT: ").append(it.text).append('\n') }
        }
        val user = "Task ${s.task} (${Tasks.name(s.task)}), ${if (s.exam) "EXAM" else "TRAINING"} mode, " +
            "${elapsed}s used of ${Tasks.seconds(s.task)}s.\nConsigne: ${s.consigne}\n\nTranscript (speech-to-text):\n$transcript\n" +
            "Error ledger (his recurring patterns, most frequent first):\n${Ledger.top(c, 10).ifEmpty { "(empty)" }}"
        Thread {
            val r = runCatching {
                val reply = Usage.withAction("grade") {
                    Translator.chat(c, id, Prompts.GRADER, JSONArray().put(JSONObject().put("role", "user").put("content", user)),
                        1800, webSearch = false, timeoutMs = 45_000)
                }
                Json.obj(reply.text) ?: throw Translator.TranslationException("Couldn't read the grade. Try again.")
            }
            main.post {
                s.busy = false
                if (session !== s || card !== ic || !host.isAlive()) return@post
                r.onSuccess { g ->
                    s.grade = g
                    runCatching { Ledger.apply(c, g); InstructorStats.addSpeaking(c, s.task, s.exam, g) }
                    host.haptic(confirm = true)
                    host.setBubbleState(BubbleState.DONE)
                    show(host, Screen.RESULT)
                }.onFailure { e ->
                    setStatus(ic, e.message ?: "Grading failed. Try again.", CardKit.RED)
                    render(host)
                    host.setBubbleState(BubbleState.ERROR)
                }
            }
        }.start()
    }

    private fun renderResult(host: CompanionHost, ic: Card) {
        val c = host.context
        val s = session ?: return show(host, Screen.MENU)
        val g = s.grade ?: return show(host, Screen.SPEAK)
        val score = g.optInt("score", -1)
        ic.body.addView(line(c, "${if (score >= 0) "$score/20" else "?"} · ≈ NCLC ${g.optString("nclc", "?")}", 20f, CardKit.WHITE, bold = true))
        g.optString("summary").takeIf { it.isNotBlank() }?.let { ic.body.addView(line(c, it, 14f, CardKit.SOFT)) }
        val errors = Json.list(g.optJSONArray("errors"))
        val main12 = errors.filter { it.optInt("p", 3) <= 2 }
        val rest = errors.filter { it.optInt("p", 3) > 2 }
        if (main12.isEmpty() && rest.isEmpty()) ic.body.addView(line(c, "No errors listed.", 13f, CardKit.DIM))
        (if (s.showAll) main12 + rest else main12).forEach { e ->
            val from = e.optString("from").takeIf { it in setOf("PT", "EN", "ES") }?.let { " · from $it" }.orEmpty()
            ic.body.addView(line(c, "P${e.optInt("p", 3)}$from · ${e.optString("why")}", 12f, CardKit.DIM))
            ic.body.addView(line(c, "✗ ${e.optString("said")}", 14f, CardKit.RED))
            ic.body.addView(line(c, "✓ ${e.optString("fix")}", 14f, CardKit.GREEN))
        }
        g.optString("next").takeIf { it.isNotBlank() }?.let { ic.body.addView(line(c, "Next level: $it", 13f, CardKit.AMBER)) }
        if (s.showModel) {
            ic.body.addView(line(c, "Model answer (≈ NCLC 6):", 12f, CardKit.DIM))
            ic.body.addView(line(c, g.optString("model"), 14f, CardKit.WHITE))
        }
        val row = mutableListOf<View>()
        if (!s.showAll && rest.isNotEmpty()) row += pill(c, "More (${rest.size})", "Show minor errors") { s.showAll = true; render(host) }
        if (g.optString("model").isNotBlank()) {
            row += pill(c, if (s.showModel) "▶ Model" else "Model answer", "Model answer") {
                if (s.showModel) say(host, g.optString("model")) else { s.showModel = true; render(host) }
            }
        }
        if (row.isNotEmpty()) buttonRow(c, ic, *row.toTypedArray())
        buttonRow(c, ic,
            pill(c, "Again", "Same task again", primary = true) { startSpeak(host, s.task) },
            pill(c, "Menu", "Back to the menu") { session = null; show(host, Screen.MENU) },
        )
    }

    // ------------------------------------------------------------------ Listen

    private fun startListen(host: CompanionHost) {
        listen = Listening.next(host.context)
        listenPlays = 0
        listenAnswer = -1
        show(host, Screen.LISTEN)
        if (listen == null) fetchListening(host) else play(host)
    }

    private fun fetchListening(host: CompanionHost) {
        val c = host.context
        val ic = card ?: return
        if (listenBusy) return
        listenBusy = true
        setStatus(ic, "Preparing 12 new clips… (one small Claude call)")
        host.setBubbleState(BubbleState.THINKING)
        Thread {
            val r = runCatching { Listening.fetch(c) }
            main.post {
                listenBusy = false
                if (card !== ic || !host.isAlive()) return@post
                r.onSuccess {
                    host.setBubbleState(BubbleState.IDLE)
                    if (ic.screen == Screen.LISTEN) startListen(host)
                }.onFailure { e ->
                    setStatus(ic, e.message ?: "Couldn't prepare clips.", CardKit.RED)
                    host.setBubbleState(BubbleState.ERROR)
                    render(host)
                }
            }
        }.start()
    }

    private fun play(host: CompanionHost) {
        val item = listen ?: return
        listenPlays++
        render(host)
        host.speakFrench(item.optString("audio"), france = true, rate = InstructorPrefs.speed(host.context)) { err ->
            val ic = card ?: return@speakFrench
            if (err != null && err != "Stopped") setStatus(ic, "Audio: $err", CardKit.AMBER)
        }
    }

    private fun renderListen(host: CompanionHost, ic: Card) {
        val c = host.context
        val item = listen
        val exam = InstructorPrefs.exam(c)
        if (item == null) {
            ic.body.addView(line(c, if (listenBusy) "Preparing clips…" else "No clips yet.", 14f, CardKit.SOFT))
            val row = mutableListOf<View>()
            if (!listenBusy) row += pill(c, "Get clips", "Prepare new clips", primary = true) { fetchListening(host) }
            row += pill(c, "Menu", "Back to the menu") { show(host, Screen.MENU) }
            buttonRow(c, ic, *row.toTypedArray())
            return
        }
        ic.body.addView(line(c, "Clip ${Listening.position(c)} · ${item.optString("focus")}", 12f, CardKit.DIM))
        ic.body.addView(line(c, item.optString("q"), 15f, CardKit.WHITE, bold = true))
        val answered = listenAnswer >= 0
        val right = item.optInt("answer", -1)
        val opts = Json.strings(item.optJSONArray("options"))
        opts.forEachIndexed { i, o ->
            val label = "${'A' + i}  $o"
            val v = if (!answered) pill(c, label, "Answer ${'A' + i}: $o") {
                listenAnswer = i
                host.stopSpeaking()
                Listening.answer(c, item.optString("id"), i == right)
                host.haptic(confirm = i == right)
                host.setBubbleState(if (i == right) BubbleState.DONE else BubbleState.ERROR)
                render(host)
            } else line(c, (if (i == right) "✓ " else if (i == listenAnswer) "✗ " else "   ") + label, 14f,
                if (i == right) CardKit.GREEN else if (i == listenAnswer) CardKit.RED else CardKit.SOFT)
            if (v is TextView) v.gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
            ic.body.addView(v, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = CardKit.dp(c, 4)
            })
        }
        if (answered) {
            ic.body.addView(line(c, item.optString("why"), 13f, CardKit.AMBER))
            ic.body.addView(line(c, "Transcript: " + item.optString("audio"), 13f, CardKit.SOFT))
        }
        val row = mutableListOf<View>()
        val canPlay = answered || !exam || listenPlays == 0
        if (canPlay) row += pill(c, if (listenPlays == 0) "▶ Play" else "▶ Again", "Play the clip") { play(host) }
        row += pill(c, InstructorPrefs.speedLabel(c), "Change speed") { InstructorPrefs.cycleSpeed(c); render(host) }
        if (answered) row += pill(c, "Next", "Next clip", primary = true) { startListen(host) }
        buttonRow(c, ic, *row.toTypedArray())
        buttonRow(c, ic, pill(c, "Menu", "Back to the menu") { host.stopSpeaking(); show(host, Screen.MENU) })
    }

    // ------------------------------------------------------------------ Review

    private fun startReview(host: CompanionHost) {
        review = Review.session(host.context).toMutableList()
        reviewShown = false
        reviewDone = 0
        show(host, Screen.REVIEW)
    }

    private fun renderReview(host: CompanionHost, ic: Card) {
        val c = host.context
        val item = review.firstOrNull()
        if (item == null) {
            ic.body.addView(line(c, if (reviewDone > 0) "All done for now. Bien joué !" else "Nothing due. Practise Speak to fill your ledger.", 15f, CardKit.WHITE))
            buttonRow(c, ic, pill(c, "Menu", "Back to the menu", primary = true) { show(host, Screen.MENU) })
            return
        }
        ic.body.addView(line(c, "${item.kind} · ${review.size} left", 12f, CardKit.DIM))
        ic.body.addView(line(c, item.front, 16f, CardKit.WHITE, bold = true))
        if (reviewShown) {
            ic.body.addView(line(c, item.back, 16f, CardKit.GREEN))
            if (item.note.isNotBlank()) ic.body.addView(line(c, item.note, 13f, CardKit.SOFT))
            val row = mutableListOf<View>(
                pill(c, "Again", "Again soon") {
                    Review.grade(c, item.id, ok = false)
                    review.removeAt(0); review.add(item) // comes back at the end of this session
                    reviewShown = false; render(host)
                },
                pill(c, "Got it", "Got it", primary = true) {
                    Review.grade(c, item.id, ok = true)
                    review.removeAt(0); reviewDone++
                    reviewShown = false; render(host)
                },
            )
            if (item.french.isNotBlank()) row += pill(c, "▶", "Hear it") {
                host.speakFrench(item.french, france = false, rate = 1f) { }
            }
            buttonRow(c, ic, *row.toTypedArray())
        } else {
            buttonRow(c, ic, pill(c, "Show", "Show the answer", primary = true) { reviewShown = true; render(host) })
        }
        buttonRow(c, ic, pill(c, "Menu", "Back to the menu") { show(host, Screen.MENU) })
    }

    // ------------------------------------------------------------------ small UI helpers

    private fun line(c: Context, s: String, sp: Float, color: Int, bold: Boolean = false) =
        CardKit.text(c, sp, color, bold).apply {
            text = s
            setPadding(0, CardKit.dp(c, 3), 0, CardKit.dp(c, 3))
        }

    private fun pill(c: Context, label: String, desc: String, primary: Boolean = false, action: () -> Unit) =
        CardKit.pill(c, label, desc, primary).apply { setOnClickListener { if (card != null) action() } }

    private fun toggle(c: Context, label: String, selected: Boolean, action: () -> Unit) =
        CardKit.pill(c, label, label + if (selected) ", selected" else "", primary = false).apply {
            background = CardKit.pillBg(c, primary = false, selected = selected)
            setOnClickListener { if (card != null && !selected) action() }
        }

    private fun buttonRow(c: Context, ic: Card, vararg views: View) {
        val row = CardKit.row(c).apply { setPadding(0, CardKit.dp(c, 4), 0, 0) }
        views.forEach { row.addView(CardKit.spaced(it, c, 6)) }
        ic.buttons.addView(row)
    }

    private fun setStatus(ic: Card, s: String, color: Int = CardKit.DIM) {
        ic.status.text = s
        ic.status.setTextColor(color)
        ic.status.visibility = View.VISIBLE
    }
}

// ====================================================================== tasks and prompts

/** The three TCF Canada speaking tasks: consignes, openers and time limits. */
private object Tasks {
    class Task(val consigne: String, val opener: String)

    fun name(task: Int) = when (task) { 1 -> "entretien dirigé"; 2 -> "exercice en interaction"; else -> "expression d'un point de vue" }

    /** Speaking time per task (Task 2 here excludes the 2 min of preparation). */
    fun seconds(task: Int) = when (task) { 1 -> 120; 2 -> 210; else -> 270 }

    private val INTERVIEW_OPENERS = listOf(
        "Bonjour. Je vais vous poser quelques questions. Pouvez-vous vous présenter, s'il vous plaît ?",
        "Bonjour, installez-vous. Parlez-moi un peu de vous : qui êtes-vous, où habitez-vous ?",
        "Bonjour. Pour commencer, pouvez-vous me parler de vous et de votre travail ?",
    )

    private val ROLE_PLAYS = listOf(
        "Vous voulez vous inscrire à un cours de natation pour adultes. Vous téléphonez au centre sportif pour avoir des renseignements (horaires, prix, niveau, matériel)." to "Centre sportif municipal, bonjour ! Je vous écoute.",
        "Vous cherchez un appartement à louer. Vous appelez le propriétaire pour poser des questions (loyer, charges, quartier, date de disponibilité, animaux)." to "Allô, oui bonjour ?",
        "Vous voulez acheter un vélo d'occasion vu sur une petite annonce. Vous appelez le vendeur pour avoir des informations (état, prix, âge du vélo, visite)." to "Allô ? Oui, c'est pour le vélo ?",
        "Vous voulez faire du bénévolat dans une banque alimentaire. Vous rencontrez la responsable et vous lui posez des questions (tâches, horaires, formation, conditions)." to "Bonjour, bienvenue ! Vous vous intéressez au bénévolat ?",
        "Vous voulez inscrire votre enfant à un camp de vacances. Vous téléphonez à l'organisation (âge, activités, dates, prix, repas)." to "Camp Les Érables, bonjour !",
        "Vous voulez suivre un cours du soir de français. Vous allez à l'accueil de l'école pour vous renseigner (niveau, durée, prix, inscription)." to "Bonjour, je peux vous aider ?",
        "Vous organisez une fête et vous voulez louer une salle. Vous appelez le centre communautaire (capacité, prix, équipement, horaires)." to "Centre communautaire, bonjour.",
        "Vous voulez adopter un chien. Vous appelez un refuge pour animaux pour avoir des renseignements (conditions, frais, démarches, visite)." to "Refuge Les Amis à quatre pattes, bonjour !",
        "Un collègue vous parle d'un club de randonnée. Vous lui posez des questions pour en savoir plus (sorties, niveau, prix, matériel)." to "Ah, tu veux en savoir plus sur le club ? Vas-y, demande !",
        "Vous voulez prendre des cours de conduite. Vous appelez une auto-école (prix, nombre de leçons, horaires, examen)." to "Auto-école du Centre, bonjour !",
        "Vous voulez acheter un abonnement de transport en commun. Vous allez au comptoir d'information (types d'abonnement, prix, réductions, carte)." to "Bonjour, qu'est-ce que je peux faire pour vous ?",
        "Vous voulez réserver un séjour dans un gîte à la campagne. Vous téléphonez au propriétaire (chambres, prix, repas, activités, accès)." to "Gîte du Lac, bonjour !",
    )

    private val OPINIONS = listOf(
        "« Les enfants passent trop de temps devant les écrans. » Qu'en pensez-vous ?",
        "Faut-il interdire les voitures dans le centre des grandes villes ? Donnez votre opinion.",
        "« Le télétravail est meilleur pour tout le monde. » Êtes-vous d'accord ?",
        "Est-il préférable de vivre à la ville ou à la campagne ? Justifiez votre point de vue.",
        "« Apprendre une deuxième langue devrait être obligatoire à l'école. » Qu'en pensez-vous ?",
        "Les réseaux sociaux rapprochent-ils ou éloignent-ils les gens ?",
        "Faut-il payer les étudiants qui font des stages ? Donnez votre avis.",
        "« Il vaut mieux voyager dans son propre pays qu'à l'étranger. » Êtes-vous d'accord ?",
        "Le sport devrait-il prendre plus de place à l'école ?",
        "« Acheter des vêtements d'occasion, c'est l'avenir. » Qu'en pensez-vous ?",
        "Faut-il réduire la semaine de travail à quatre jours ?",
        "Est-ce une bonne idée de commencer à travailler pendant ses études ?",
        "« Les immigrants enrichissent la culture d'un pays. » Développez votre point de vue.",
        "Les jeunes devraient-ils quitter la maison de leurs parents avant 25 ans ?",
    )

    fun pick(c: Context, task: Int): Task {
        val n = InstructorPrefs.nextIndex(c, task)
        return when (task) {
            1 -> Task("Tâche 1 — Entretien dirigé : l'examinateur vous pose des questions sur vous (environ 2 minutes).",
                INTERVIEW_OPENERS[n % INTERVIEW_OPENERS.size])
            2 -> ROLE_PLAYS[n % ROLE_PLAYS.size].let { (consigne, opener) ->
                Task("Tâche 2 — Interaction : $consigne Posez vos questions à l'examinateur (environ 3 min 30).", opener)
            }
            else -> Task("Tâche 3 — Point de vue (environ 4 min 30) : ${OPINIONS[n % OPINIONS.size]}", "")
        }
    }
}

private object Prompts {
    fun examiner(task: Int, exam: Boolean, consigne: String, elapsed: Int, limit: Int, ledger: String): String {
        val role = when (task) {
            1 -> "You are the TCF Canada speaking examiner for Task 1 (entretien dirigé). Ask him one short question at a time about himself (family, work, home, hobbies, plans, his move to Canada, his daily routine), building on what he just said, like a real examiner."
            else -> "You are the TCF Canada speaking examiner for Task 2 (exercice en interaction). Play the role described in the consigne below. He asks the questions; you answer naturally and briefly with concrete invented details (prices, times, conditions), in the role's register. Don't take over: let him lead and ask."
        }
        val mode = if (exam) """
EXAM MODE: stay strictly in role. Never correct him, never give hints, never translate, never simplify because he struggles. If he is silent or off-topic, react as a real examiner would (repeat or rephrase the question once, or move on).
Reply with your next line only, in French.""" else """
TRAINING MODE: stay in role for your line, then on a new line write "FIX:" followed by a very short correction of his last answer in English: at most the 1–2 errors that matter most (meaning lost or exam-impacting), as "said → correct", naming the likely source (Portuguese, English or Spanish interference) when there is one. If his answer had no real error, write "FIX: ✓" plus one more natural way to say it.${if (ledger.isNotEmpty()) "\nHis recurring patterns (point it out if he repeats one):\n$ledger" else ""}"""
        return """
$role
Consigne: $consigne
Speak natural, standard French (France), everyday register, A2–B1 vocabulary. Keep each line to 1–2 short sentences: it is read aloud by text-to-speech.
His answers come from speech-to-text: ignore obvious recognition glitches.
Time used: ${elapsed}s of about ${limit}s. When the time is up, close the conversation politely in one line ("Merci, c'est terminé.").$mode
""".trim()
    }

    val GRADER = """
You are a strict, realistic TCF Canada speaking (expression orale) grader. The candidate, Nicholas, is a native Brazilian Portuguese speaker, fluent in English, rusty but fluent in Spanish. His goal is at least NCLC 5 in speaking; he trains toward NCLC 6 for safety margin.

Score the candidate's performance in the transcript on the TCF /20 scale and convert it: NCLC 4 = 4–5, NCLC 5 = 6, NCLC 6 = 7–9, NCLC 7 = 10–11, NCLC 8 = 12–13, NCLC 9 = 14–15, NCLC 10+ = 16–20. Judge task completion, fluency, coherence and ability to develop, vocabulary range, grammatical control, interaction (Task 2: did he ask enough relevant questions and react) and register. Do not inflate. When borderline between two levels, give the lower one unless the evidence for the higher one is strong. Short answers, too few questions, or a task stopped well before its time limit cap the score.

The transcript is speech-to-text: pronunciation is not directly observable. Ignore obvious recognizer glitches, but if a word looks like a mishearing caused by pronunciation, report it with "from":"ASR" and say so.

List his errors (max 8, most important first) with a priority:
1 = communication failure (meaning lost or changed), 2 = exam-impacting (understandable but clearly hurts the score), 3 = development error, 4 = refinement.
For each, tag the likely source: "PT" (Portuguese interference), "EN", "ES", or "FR" (French-internal error), and a short reusable pattern label in English (e.g. "preposition after penser", "gender of nouns in -tion", "passé composé with être"). If one of his ledger patterns appears again, reuse its exact label. In "retested", list ledger labels he had a clear chance to get wrong and got right this time.

The model answer: a realistic successful answer to the same task at about NCLC 6 (simple, correct, complete; no C1 vocabulary), in French. For Task 2, write his side only (the questions), 5–7 lines. Max 90 words.

Reply with JSON only, no other text:
{"score":6,"nclc":"5","summary":"2 short sentences in English: what held the score back and what worked","errors":[{"p":1,"said":"his words","fix":"correct French","why":"very short English reason","from":"PT","pattern":"label"}],"retested":["label"],"model":"...","next":"one short line in English: what NCLC 6 would need here"}
""".trim()

    val LISTENING = """
You write TCF Canada-style listening (compréhension orale) practice items for Nicholas, a native Brazilian Portuguese speaker targeting NCLC 5–6 (TCF listening level roughly A2–B2; mostly A2+/B1, a few B2).
Each item is a short recording script read by a single France French text-to-speech voice, plus one multiple-choice question in French with 4 options (exactly one correct, distractors plausible: they reuse words heard in the clip).
Mix the formats: public announcements (station, airport, store), voicemail messages, short dialogues (write each speaker's turn on its own line starting with "— "), radio news or ads, workplace instructions, conversations between friends.
Spread these focus skills across the items, one main focus each: numbers, dates and times, prices, addresses and places, negation (ne… plus / jamais / que), questions and requests, opinions and agreement/disagreement, changes of plan, informal connected speech (y a, chais pas, t'es, on va pas), main idea / purpose.
Scripts: 25–80 words, everyday standard French with natural spoken features. Questions test the focus skill, not trivia.
"why": one short English line pointing to the key words that give the answer (and the trap, if a distractor reused a heard word).

Reply with a JSON array only, no other text, exactly 12 items, easier first:
[{"focus":"prices","audio":"script","q":"question","options":["...","...","...","..."],"answer":0,"why":"..."}]
""".trim()
}

// ====================================================================== data

private object Json {
    fun obj(s: String): JSONObject? {
        val a = s.indexOf('{'); val b = s.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        return runCatching { JSONObject(s.substring(a, b + 1)) }.getOrNull()
    }

    fun arr(s: String): JSONArray? {
        val a = s.indexOf('['); val b = s.lastIndexOf(']')
        if (a < 0 || b <= a) return null
        return runCatching { JSONArray(s.substring(a, b + 1)) }.getOrNull()
    }

    fun list(a: JSONArray?): List<JSONObject> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    fun strings(a: JSONArray?): List<String> = if (a == null) emptyList() else (0 until a.length()).map { a.optString(it) }
}

private object InstructorPrefs {
    private fun sp(c: Context) = c.getSharedPreferences("pocket_parrot_instructor", Context.MODE_PRIVATE)
    private val SPEEDS = listOf(0.85f, 1.0f, 1.15f)

    fun exam(c: Context) = sp(c).getBoolean("exam", false)
    fun setExam(c: Context, v: Boolean) = sp(c).edit().putBoolean("exam", v).apply()
    fun speed(c: Context) = SPEEDS.getOrElse(sp(c).getInt("speed", 1)) { 1f }
    fun speedLabel(c: Context) = when (speed(c)) { 0.85f -> "Slow"; 1.15f -> "Fast"; else -> "Normal" }
    fun cycleSpeed(c: Context) = sp(c).edit().putInt("speed", (sp(c).getInt("speed", 1) + 1) % SPEEDS.size).apply()

    /** Rotates through each task's prompts so the same one doesn't come back right away. */
    fun nextIndex(c: Context, task: Int): Int {
        val k = "task$task"
        val n = sp(c).getInt(k, (0..20).random())
        sp(c).edit().putInt(k, n + 1).apply()
        return n
    }
}

/** Recurring error patterns, most frequent first. Fed by every grade; retested in Review. */
private object Ledger {
    private val store = JsonStore("instructor_ledger.json")
    private const val KEEP = 60

    fun all(c: Context) = store.all(c).sortedWith(compareByDescending<JSONObject> { it.optInt("count") }.thenByDescending { it.optLong("lastSeen") })

    /** "- label (×3, from PT): said → fix" lines for prompts. */
    fun top(c: Context, n: Int): String = all(c).take(n).joinToString("\n") {
        "- ${it.optString("pattern")} (×${it.optInt("count")}, from ${it.optString("from")}): ${it.optString("said")} → ${it.optString("fix")}"
    }

    fun apply(c: Context, g: JSONObject) = store.edit(c) { items ->
        val now = System.currentTimeMillis()
        Json.list(g.optJSONArray("errors")).filter { it.optInt("p", 3) <= 3 && it.optString("pattern").isNotBlank() }.forEach { e ->
            val key = e.optString("pattern").trim().lowercase(Locale.ROOT)
            val item = items.firstOrNull { it.optString("id") == key }
                ?: JSONObject().put("id", key).put("count", 0).put("retestOk", 0).also { items += it }
            item.put("pattern", e.optString("pattern").trim()).put("said", e.optString("said")).put("fix", e.optString("fix"))
                .put("why", e.optString("why")).put("from", e.optString("from")).put("lastSeen", now)
                .put("count", item.optInt("count") + 1)
        }
        Json.strings(g.optJSONArray("retested")).forEach { label ->
            items.firstOrNull { it.optString("id") == label.trim().lowercase(Locale.ROOT) }?.let { it.put("retestOk", it.optInt("retestOk") + 1) }
        }
        if (items.size > KEEP) {
            val keep = items.sortedByDescending { it.optInt("count") * 10_000_000_000L + it.optLong("lastSeen") / 1000 }.take(KEEP).toSet()
            items.retainAll(keep)
        }
    }
}

/** Listening items: fetched 12 at a time, answered once each. */
private object Listening {
    private val store = JsonStore("instructor_listening.json")

    fun next(c: Context): JSONObject? = store.all(c).firstOrNull { !it.optBoolean("done") }

    fun position(c: Context): String {
        val all = store.all(c)
        val batch = all.filter { it.optString("batch") == all.lastOrNull()?.optString("batch") }
        val done = batch.count { it.optBoolean("done") }
        return "${minOf(done + 1, batch.size)}/${batch.size}"
    }

    fun answer(c: Context, id: String, correct: Boolean) {
        store.update(c, id) { it.put("done", true).put("correct", correct).put("at", System.currentTimeMillis()) }
    }

    /** Background thread. One Haiku call; keeps the last 200 answered items for stats. */
    fun fetch(c: Context) {
        val reply = Usage.withAction("listening_batch") {
            Translator.chat(c, InstructorCompanion.id, Prompts.LISTENING,
                JSONArray().put(JSONObject().put("role", "user").put("content", "12 new items, please. Seed: ${UUID.randomUUID().toString().take(8)}")),
                maxTokens = 6000, webSearch = false, timeoutMs = 90_000)
        }
        val arr = Json.arr(reply.text) ?: throw Translator.TranslationException("Couldn't read the clips. Try again.")
        val batch = System.currentTimeMillis().toString()
        val items = Json.list(arr).filter {
            it.optString("audio").isNotBlank() && Json.strings(it.optJSONArray("options")).size >= 2 &&
                it.optInt("answer", -1) in 0 until (it.optJSONArray("options")?.length() ?: 0)
        }
        if (items.isEmpty()) throw Translator.TranslationException("The clips came back empty. Try again.")
        store.edit(c) { all ->
            items.forEach { all += it.put("id", UUID.randomUUID().toString()).put("batch", batch).put("done", false) }
            val answered = all.filter { it.optBoolean("done") }.sortedBy { it.optLong("at") }
            if (answered.size > 200) all.removeAll(answered.take(answered.size - 200).toSet())
        }
    }

    /** Last [n] answers: (correct, total). */
    fun recent(c: Context, n: Int = 30): Pair<Int, Int> {
        val a = store.all(c).filter { it.optBoolean("done") }.sortedByDescending { it.optLong("at") }.take(n)
        return a.count { it.optBoolean("correct") } to a.size
    }

    fun weakFocus(c: Context): String? = store.all(c).filter { it.optBoolean("done") }
        .groupBy { it.optString("focus") }.filter { it.value.size >= 2 }
        .minByOrNull { g -> g.value.count { it.optBoolean("correct") }.toDouble() / g.value.size }?.key
}

class ReviewItem(val id: String, val kind: String, val front: String, val back: String, val note: String, val french: String)

/** Spaced repetition (boxes 0–5) over the ledger, the phrase bank and translator history. No API calls. */
private object Review {
    private val store = JsonStore("instructor_review.json")
    private val DAYS = listOf(0, 1, 3, 7, 14, 30)
    private const val SESSION = 10
    private const val NEW_PHRASES = 4
    private const val DAY = 86_400_000L

    private val PHRASES = listOf(
        "Ask for information" to "Je voudrais avoir des renseignements sur…",
        "Could you tell me…?" to "Est-ce que vous pourriez me dire… ?",
        "I'd like to know…" to "J'aimerais savoir…",
        "How much does it cost?" to "Combien ça coûte ? / Quel est le prix ?",
        "Is it possible to…?" to "Est-ce qu'il est possible de… ?",
        "What are the opening hours?" to "Quels sont les horaires d'ouverture ?",
        "Do I need to bring anything?" to "Est-ce que je dois apporter quelque chose ?",
        "In my opinion…" to "À mon avis… / Selon moi…",
        "I think that…" to "Je pense que… / Je trouve que…",
        "I agree / I disagree" to "Je suis d'accord. / Je ne suis pas d'accord.",
        "First… then… finally…" to "Premièrement… ensuite… enfin…",
        "For example…" to "Par exemple…",
        "However…" to "Cependant… / Pourtant…",
        "On one hand… on the other…" to "D'un côté… de l'autre…",
        "That's why…" to "C'est pourquoi…",
        "The advantage / disadvantage is that…" to "L'avantage, c'est que… / L'inconvénient, c'est que…",
        "Compared to…" to "Par rapport à…",
        "Because / since…" to "Parce que… / Comme…",
        "I recommend that you…" to "Je vous conseille de…",
        "It would be better to…" to "Ce serait mieux de…",
        "To conclude…" to "Pour conclure… / En conclusion…",
        "Can you repeat, please?" to "Pouvez-vous répéter, s'il vous plaît ?",
        "What do you mean by…?" to "Qu'est-ce que vous voulez dire par… ?",
        "I've been living here for two years" to "J'habite ici depuis deux ans.",
        "I'm used to…" to "J'ai l'habitude de…",
        "I'm planning to…" to "J'ai l'intention de… / Je compte…",
        "It depends on…" to "Ça dépend de…",
        "Personally, I prefer…" to "Personnellement, je préfère…",
    )

    private fun candidates(c: Context): List<ReviewItem> {
        val ledger = Ledger.all(c).take(15).map {
            ReviewItem("L:" + it.optString("id"), "Your mistake (${it.optString("pattern")})", "Fix: « ${it.optString("said")} »",
                it.optString("fix"), it.optString("why") + (it.optString("from").takeIf { f -> f in setOf("PT", "EN", "ES") }?.let { f -> " · from $f" } ?: ""),
                it.optString("fix"))
        }
        // v0.12: words missed twice in the translators' "Try it".
        val weak = WeakWords.forReview(c).map {
            val w = it.optString("word"); val phrase = it.optString("phrase")
            ReviewItem("W:" + it.optString("id"), "Pronunciation", "Say it aloud: « $w »", phrase, "Then tap ▶ to compare.", "$w. $phrase")
        }
        val translations = TranslationLog.recent(c, 40).map {
            val lang = if (it.optString("language") == "pt") "Português" else "English"
            ReviewItem("T:" + it.optString("id"), "From your translators ($lang)", it.optString("source"), it.optString("french"), "", it.optString("french"))
        }
        val phrases = PHRASES.mapIndexed { i, (en, fr) -> ReviewItem("P:$i", "Phrase bank", en, fr, "", fr.substringBefore(" / ")) }
        return ledger + weak + translations + phrases
    }

    fun session(c: Context): List<ReviewItem> {
        val now = System.currentTimeMillis()
        val state = store.all(c).associateBy { it.optString("id") }
        val all = candidates(c)
        val due = all.filter { state[it.id]?.let { s -> s.optLong("due") <= now } ?: false }
        val fresh = all.filter { it.id !in state }
        val freshPicked = fresh.filter { !it.id.startsWith("P:") }.take(SESSION) + fresh.filter { it.id.startsWith("P:") }.take(NEW_PHRASES)
        return (due + freshPicked).distinctBy { it.id }.take(SESSION)
    }

    fun dueCount(c: Context): Int = session(c).size

    fun grade(c: Context, id: String, ok: Boolean) = store.edit(c) { items ->
        val s = items.firstOrNull { it.optString("id") == id } ?: JSONObject().put("id", id).put("box", 0).also { items += it }
        val box = if (ok) minOf(s.optInt("box") + 1, DAYS.size - 1) else 0
        val wait = if (ok) DAYS[box] * DAY else 10 * 60_000L
        s.put("box", box).put("due", System.currentTimeMillis() + wait).put("seen", s.optInt("seen") + 1)
        if (id.startsWith("L:") && ok) s.put("retestOk", s.optInt("retestOk") + 1)
    }

    /** Items you keep missing (lowest box, seen most). */
    fun weakest(c: Context, n: Int): List<String> {
        val byId = candidates(c).associateBy { it.id }
        return store.all(c).filter { it.optInt("box") <= 1 && it.optInt("seen") >= 2 }
            .sortedByDescending { it.optInt("seen") }.mapNotNull { byId[it.optString("id")] }
            .take(n).map { "${it.back} (${it.front})" }
    }

    fun retestedOk(c: Context): List<String> = store.all(c).filter { it.optString("id").startsWith("L:") && it.optInt("box") >= 2 }
        .map { it.optString("id").removePrefix("L:") }
}

/** Speaking results and the progress record. */
private object InstructorStats {
    private val store = JsonStore("instructor_speaking.json")

    fun addSpeaking(c: Context, task: Int, exam: Boolean, g: JSONObject) = store.edit(c) { items ->
        items += JSONObject().put("task", task).put("exam", exam).put("score", g.optInt("score", -1))
            .put("nclc", g.optString("nclc")).put("at", System.currentTimeMillis())
        if (items.size > 300) items.removeAt(0)
    }

    private fun recentScores(c: Context, n: Int) = store.all(c).filter { it.optInt("score", -1) >= 0 }
        .sortedByDescending { it.optLong("at") }.take(n)

    /** NCLC from the TCF /20 speaking score. */
    private fun nclcFor(score: Int) = when {
        score >= 16 -> "10+"; score >= 14 -> "9"; score >= 12 -> "8"; score >= 10 -> "7"
        score >= 7 -> "6"; score >= 6 -> "5"; score >= 4 -> "4"; else -> "below 4"
    }

    /** Median of the last 5 graded tasks, rounded down (strict). */
    private fun speakingEstimate(c: Context): String? {
        val s = recentScores(c, 5).map { it.optInt("score") }.sorted()
        if (s.size < 2) return null
        val median = s[(s.size - 1) / 2]
        return "NCLC ${nclcFor(median)} (≈ $median/20, last ${s.size} graded tasks)"
    }

    fun menuLine(c: Context): String {
        val sp = speakingEstimate(c)?.substringBefore(" (") ?: "not assessed yet"
        val (ok, n) = Listening.recent(c)
        val li = if (n >= 5) "${ok * 100 / n}% of last $n" else "not enough clips yet"
        return "Speaking: $sp · Listening: $li"
    }

    fun progressRecord(c: Context): String {
        val today = LocalDate.now(ZoneId.of("America/Vancouver"))
        val all = store.all(c)
        val recentWeek = all.filter { it.optLong("at") > System.currentTimeMillis() - 7 * 86_400_000L }
        val modes = recentWeek.map { if (it.optBoolean("exam")) "Exam" else "Training" }.distinct().ifEmpty { listOf("—") }
        val tasks = recentWeek.map { it.optInt("task") }.distinct().sorted()
        val (ok, n) = Listening.recent(c)
        val ledger = Ledger.all(c)
        val transfer = ledger.filter { it.optString("from") in setOf("PT", "EN", "ES") }.take(5)
        val weakFocus = Listening.weakFocus(c)
        val speak = speakingEstimate(c)
        val speakNum = recentScores(c, 5).map { it.optInt("score") }.sorted().let { if (it.size < 2) null else it[(it.size - 1) / 2] }
        val focus = when {
            speakNum != null && speakNum < 6 -> "Speaking: ${ledger.firstOrNull()?.optString("pattern") ?: "longer, complete answers"}"
            n >= 5 && ok * 100 / n < 60 -> "Listening${weakFocus?.let { ": $it" } ?: ""}"
            else -> "Keep both: one graded Task 2 and 10 clips a day"
        }
        fun d(s: String) = s.ifBlank { "—" }
        return buildString {
            appendLine("**Date:** $today")
            appendLine("**Exam currently targeted:** TCF Canada")
            appendLine("**Mode:** ${modes.joinToString(" + ")} (Pocket Parrot French instructor, phone)")
            appendLine("**Skills practiced:** ${listOfNotNull(if (tasks.isNotEmpty()) "Speaking (tasks ${tasks.joinToString(", ")})" else null, if (n > 0) "Listening" else null).joinToString(", ").ifEmpty { "—" }}")
            appendLine()
            appendLine("**Estimated NCLC**")
            appendLine("- Listening: ${if (n >= 10) "practice score ${ok * 100 / n}% on the last $n TCF-style clips (not a calibrated NCLC estimate)" else "not assessed"}")
            appendLine("- Reading: not assessed (practised in the tutor chat)")
            appendLine("- Writing: not assessed (practised in the tutor chat)")
            appendLine("- Speaking: ${speak ?: "not assessed"}")
            appendLine()
            appendLine("**Three highest-priority weaknesses:**")
            ledger.take(3).forEachIndexed { i, e -> appendLine("${i + 1}. ${e.optString("pattern")} (×${e.optInt("count")}): « ${e.optString("said")} » → « ${e.optString("fix")} »") }
            if (ledger.isEmpty()) appendLine("—")
            appendLine()
            appendLine("**Recurring language-transfer errors:**")
            transfer.forEach { appendLine("- ${it.optString("from")}: ${it.optString("pattern")} — « ${it.optString("said")} » → « ${it.optString("fix")} »") }
            if (transfer.isEmpty()) appendLine("—")
            appendLine()
            appendLine("**Important vocabulary to review:** ${d(Review.weakest(c, 6).joinToString("; "))}")
            appendLine()
            appendLine("**Previously identified errors successfully retested:** ${d((ledger.filter { it.optInt("retestOk") > 0 }.map { it.optString("pattern") } + Review.retestedOk(c)).distinct().take(6).joinToString("; "))}")
            appendLine()
            appendLine("**Recommended focus for next session:** $focus")
            appendLine()
            appendLine("**Distance from NCLC 5:**")
            appendLine("- Speaking: ${when { speakNum == null -> "not enough graded tasks yet"; speakNum >= 7 -> "safely above (NCLC 6+ on recent tasks)"; speakNum >= 6 -> "at the line: NCLC 5 but no margin"; else -> "below: needs about ${6 - speakNum} more point(s) /20" }}")
            appendLine("- Listening: ${if (n < 10) "not enough clips yet" else if (ok * 100 / n >= 75) "practice accuracy looks comfortable" else if (ok * 100 / n >= 55) "near: keep drilling ${weakFocus ?: "weak spots"}" else "below: focus on ${weakFocus ?: "listening"}"}")
            append("- Reading, Writing: see the tutor chat")
        }
    }
}

/** v0.11: the translators' recent phrases (source + French), for the instructor's Review. Last 200. */
object TranslationLog {
    private val store = JsonStore("translations.json")

    fun add(c: Context, source: String, french: String, language: String) {
        if (source.isBlank() || french.isBlank()) return
        store.edit(c) { items ->
            items += JSONObject().put("id", UUID.randomUUID().toString()).put("source", source.trim())
                .put("french", french.trim()).put("language", language).put("at", System.currentTimeMillis())
            if (items.size > 200) items.subList(0, items.size - 200).clear()
        }
    }

    fun recent(c: Context, n: Int): List<JSONObject> =
        store.all(c).sortedByDescending { it.optLong("at") }.filter { it.optString("source").length in 3..140 }.take(n)
}
