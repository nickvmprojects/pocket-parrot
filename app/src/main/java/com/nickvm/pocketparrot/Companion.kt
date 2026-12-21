package com.nickvm.pocketparrot

import android.content.Context
import android.os.SystemClock

/**
 * A crew member. The bubble/fan host (BubbleService) owns the shared services: overlay windows,
 * mic + SpeechRecognizer, Claude HTTP client, TTS, audio focus and the spend meter. A companion
 * owns its frames, its label and what happens after speech recognition.
 *
 * To add a companion (notes, groceries…): implement this, add frames named
 * bubble_<id>_<frame>.png, and append it to [Crew.members].
 */
interface CompanionModule {
    /** Stable id, saved in prefs to remember the active companion. */
    val id: String
    /** Spoken label (TalkBack) and on-screen name, e.g. "English to French". */
    val label: String
    /** Speech recognizer input language: "en" or "pt". */
    val inputLanguage: String
    /** Frame name -> drawable. Keys: idle, blink, listen1, listen2, speak2, speak3, think, done, error. */
    val frames: Map<String, Int>
    /**
     * Optional frame loops per state (e.g. LISTENING -> listen1, listenSpin2, …), played at
     * [LOOP_FRAME_MS] per frame instead of the default animation for that state.
     */
    val loops: Map<BubbleState, List<String>> get() = emptyMap()
    /** Called with the recognized text once the user stops talking. */
    fun onSpeech(host: CompanionHost, text: String, endedEarly: Boolean)
    /**
     * The host is about to start listening, open the fan, close, or switch away. A companion
     * with a pending card resolves it here (e.g. the note taker applies its timeout choice).
     */
    fun onInterrupt(host: CompanionHost) {}
    /**
     * Return false to keep the bubble from listening or opening the fan (v0.7: the note taker
     * while its card waits for Confirm/Change/Undo). No side effects: it's checked on every touch.
     */
    fun canStartListening(host: CompanionHost): Boolean = true
    /** A tap tried to start listening while [canStartListening] is false: explain why. */
    fun onBlocked(host: CompanionHost) {}
    /** The bubble is idle with this companion showing (service start, card closed, switched to). */
    fun onIdle(host: CompanionHost) {}
    /**
     * v0.8: a companion that doesn't listen (the Idea reviewer) handles the tap itself, e.g. by
     * opening a screen. Return true to skip listening.
     */
    fun onTapInstead(host: CompanionHost): Boolean = false
    /**
     * v0.9: listening ended without text (nothing heard, recognizer error) while this companion's
     * card is up, e.g. a Quick questions follow-up.
     */
    fun onListeningEnded(host: CompanionHost) {}
    /** Small count shown on the bubble and in the fan (0 = none). Must be cheap: it's read on draw. */
    fun badge(c: Context): Int = 0
    /**
     * v0.10: picking this companion from the fan runs its tap action right away (the Idea reviewer
     * opens his page). Everyone else just takes over the bubble and waits for a tap.
     */
    val selectOpensTap: Boolean get() = false
    /**
     * v0.13: a finger just landed on the bubble. Return true if that already did the job (the
     * auto-clicker stops on contact); the touch can still drag the bubble but won't count as a tap action.
     */
    fun onTouchDown(host: CompanionHost): Boolean = false

    companion object {
        const val LOOP_FRAME_MS = 130L
    }
}

/** What a companion may ask of the host. */
interface CompanionHost {
    val context: Context
    /** False once the service is stopping or poofing: drop late callbacks. */
    fun isAlive(): Boolean
    fun setBubbleState(s: BubbleState)
    fun showError(message: String, english: String = "")
    /** Shows the word card for a translation and speaks it (shared translator card). */
    fun presentTranslation(source: String, french: String, language: String, endedEarly: Boolean, translationMs: Long)
    /**
     * Shows a companion-owned card under/above the bubble (its own overlay window). It stays
     * until [dismissCompanionCard]; the companion controls its lifetime. v0.10.1: [widthDp] > 0
     * makes it that narrow (the Screenshots capture column), on the bubble's side.
     */
    fun showCompanionCard(content: android.view.View, widthDp: Int = 0)
    /** Removes the companion card. If the bubble shows done/error, it goes back to idle. */
    fun dismissCompanionCard()
    fun haptic(confirm: Boolean)
    /**
     * v0.9: start listening for this companion without closing its card (Quick questions "Ask
     * more"). Skips [CompanionModule.canStartListening] and [CompanionModule.onInterrupt].
     * Returns false if listening couldn't start.
     */
    fun listenForFollowUp(): Boolean
    /** True when [c] is the bubble and it's idle with no card showing. */
    fun isIdleWith(c: CompanionModule): Boolean
    /** v0.10: hide (or show again) the bubble and every card, e.g. while a screenshot is taken. */
    fun setOverlaysHidden(hidden: Boolean)
    /**
     * v0.11: speak French for a companion (the instructor's examiner and listening clips). [france]
     * picks a France French voice; [rate] 1 = normal. [done] runs once on the main thread with
     * null, or an error message. The bubble shows its speaking face meanwhile; tapping it stops.
     */
    fun speakFrench(text: String, france: Boolean, rate: Float, done: (String?) -> Unit)
    fun stopSpeaking()
    /** v0.13: where the bubble is, in screen pixels (null if it isn't showing). */
    fun bubbleBounds(): android.graphics.Rect?
    /** v0.13: small text pill over the bottom of the bubble (null = none). */
    fun setCaption(text: String?)
    /** v0.13: show one of the companion's frames for [ms], then go back to idle. */
    fun flashFrame(name: String, ms: Long)
    /** v0.13: count a tap on the bubble that another window received (7 fast taps close it). */
    fun countBubbleTap()
}

/** Translator: speech in [inputLanguage] -> spoken Canadian French. */
class TranslatorCompanion(
    override val id: String,
    override val label: String,
    override val inputLanguage: String,
    override val frames: Map<String, Int>,
) : CompanionModule {

    override fun onSpeech(host: CompanionHost, text: String, endedEarly: Boolean) {
        host.setBubbleState(BubbleState.THINKING)
        val t0 = SystemClock.elapsedRealtime()
        Translator.translateAsync(host.context, text, inputLanguage) { result ->
            if (!host.isAlive()) return@translateAsync
            val ms = SystemClock.elapsedRealtime() - t0
            result.onSuccess { french -> host.presentTranslation(text, french, inputLanguage, endedEarly, ms) }
                .onFailure { e -> host.showError(e.message ?: "Translation failed", english = text) }
        }
    }

    companion object {
        val EN = TranslatorCompanion(
            "translator_en", "English to French", "en",
            mapOf(
                "idle" to R.drawable.bubble_en_idle_01,
                "blink" to R.drawable.bubble_en_blink_01,
                "listen1" to R.drawable.bubble_en_listen_01,
                "listen2" to R.drawable.bubble_en_listen_02,
                "speak2" to R.drawable.bubble_en_speak_02,
                "speak3" to R.drawable.bubble_en_speak_03,
                "think" to R.drawable.bubble_en_think_01,
                "done" to R.drawable.bubble_en_done_01,
                "error" to R.drawable.bubble_en_error_01,
            )
        )
        val PT = TranslatorCompanion(
            "translator_pt", "Portuguese to French", "pt",
            mapOf(
                "idle" to R.drawable.bubble_pt_idle_01,
                "blink" to R.drawable.bubble_pt_blink_01,
                "listen1" to R.drawable.bubble_pt_listen_01,
                "listen2" to R.drawable.bubble_pt_listen_02,
                "speak2" to R.drawable.bubble_pt_speak_02,
                "speak3" to R.drawable.bubble_pt_speak_03,
                "think" to R.drawable.bubble_pt_think_01,
                "done" to R.drawable.bubble_pt_done_01,
                "error" to R.drawable.bubble_pt_error_01,
            )
        )
    }
}

/** The crew, as data. Order = order in the fan. */
object Crew {
    val members: List<CompanionModule> =
        listOf(
            TranslatorCompanion.EN, TranslatorCompanion.PT, NoteTakerCompanion, ReviewerCompanion,
            JournalCompanion, QuestionsCompanion, ScreenshotsCompanion, InstructorCompanion,
            ClickerCompanion,
        )

    fun get(id: String): CompanionModule = members.firstOrNull { it.id == id } ?: members.first()

    fun active(c: Context): CompanionModule = get(Prefs.activeCompanion(c))
}
