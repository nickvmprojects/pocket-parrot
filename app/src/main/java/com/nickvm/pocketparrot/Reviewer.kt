package com.nickvm.pocketparrot

import android.content.Context
import android.content.Intent

/**
 * v0.8: the Idea reviewer (purple tuque, two pairs of glasses). He doesn't listen: a tap, or
 * choosing him from the fan, opens the full-screen review page ([ReviewActivity]) with every idea
 * waiting for a decision: Later / unanswered / offline ideas on the phone, and the Pending
 * entries of unsorted.md on GitHub. His badge shows how many are waiting.
 * Spec: HANDOFF_v0.8.md. Art: ART_idea-reviewer-frames_v0.1.md.
 */
object ReviewerCompanion : CompanionModule {
    override val id = "idea_reviewer"
    override val label = "Idea reviewer"
    override val inputLanguage = "en" // never used: he doesn't listen

    override val frames: Map<String, Int> = mapOf(
        "idle" to R.drawable.bubble_rev_idle_01,
        "blink" to R.drawable.bubble_rev_blink_01,
        "listen1" to R.drawable.bubble_rev_listen_01,
        "listen2" to R.drawable.bubble_rev_listen_02,
        "speak2" to R.drawable.bubble_rev_speak_02,
        "speak3" to R.drawable.bubble_rev_speak_03,
        "think" to R.drawable.bubble_rev_think_01,
        "done" to R.drawable.bubble_rev_done_01,
        "error" to R.drawable.bubble_rev_error_01,
    )

    override fun onSpeech(host: CompanionHost, text: String, endedEarly: Boolean) {
        host.setBubbleState(BubbleState.IDLE) // not reached: onTapInstead opens the page
    }

    /** v0.10: choosing him from the fan still opens his page right away. */
    override val selectOpensTap = true

    override fun onTapInstead(host: CompanionHost): Boolean {
        val c = host.context
        // Allowed from the bubble's service: the app holds "Display over other apps".
        c.startActivity(
            Intent(c, ReviewActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        )
        return true
    }

    override fun badge(c: Context): Int = Notes.needsChoiceFast(c) + Ideas.cachedUnsortedCount(c)
}
