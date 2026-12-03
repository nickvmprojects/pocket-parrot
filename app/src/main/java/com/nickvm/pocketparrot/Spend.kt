package com.nickvm.pocketparrot

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Monthly Claude spend meter, shared by every companion. Each reply's `usage` tokens are added
 * to this month's totals; dollars are computed from the price table in Settings (editable, no
 * rebuild needed). At 100% of the budget all Claude calls pause until the 1st of the month.
 *
 * [setRemoteSpend] is the hook for the future notes/groceries server, which will report its own
 * month-to-date spend so one cap covers everything. It is 0 for now.
 */
object Spend {
    const val DEFAULT_PRICE_IN = 0.10   // $ per million input tokens (Claude Haiku 5.5, prompts ≤100K)
    const val DEFAULT_PRICE_OUT = 0.50  // $ per million output tokens
    const val DEFAULT_BUDGET = 5.00 // v0.11: raised from $1 for the French instructor
    const val DEFAULT_PRICE_SEARCH = 0.01 // $ per web search (v0.9: Quick questions "Look it up")
    const val BUDGET_REACHED = "Monthly budget reached. Claude features pause until the 1st (see Settings)."

    private val lock = Any()

    private fun sp(c: Context) = c.getSharedPreferences("pocket_parrot_spend", Context.MODE_PRIVATE)

    private fun monthKey(): String = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())

    class Month(val inputTokens: Long, val outputTokens: Long, val calls: Int, val searches: Int = 0)

    fun month(c: Context): Month {
        val p = sp(c)
        if (p.getString("month", "") != monthKey()) return Month(0, 0, 0)
        return Month(p.getLong("in", 0), p.getLong("out", 0), p.getInt("calls", 0), p.getInt("searches", 0))
    }

    /**
     * Called from the HTTP thread after every billed reply. v0.9: [feature] (the companion id) and
     * the call's cost also go to the usage log ([Usage]), so spend can be reviewed per companion.
     */
    fun record(c: Context, feature: String, inputTokens: Long, outputTokens: Long, searches: Int = 0) {
        val usd: Double
        synchronized(lock) {
            val m = month(c)
            sp(c).edit()
                .putString("month", monthKey())
                .putLong("in", m.inputTokens + inputTokens)
                .putLong("out", m.outputTokens + outputTokens)
                .putInt("calls", m.calls + 1)
                .putInt("searches", m.searches + searches)
                .commit()
            usd = inputTokens * priceIn(c) / 1e6 + outputTokens * priceOut(c) / 1e6 + searches * priceSearch(c)
        }
        runCatching { Usage.log(c, feature, Translator.MODEL, inputTokens, outputTokens, searches, usd) }
    }

    private fun num(c: Context, key: String, default: Double): Double =
        sp(c).getString(key, null)?.toDoubleOrNull()?.takeIf { it >= 0 } ?: default

    fun priceIn(c: Context) = num(c, "price_in", DEFAULT_PRICE_IN)
    fun priceOut(c: Context) = num(c, "price_out", DEFAULT_PRICE_OUT)
    fun budget(c: Context): Double {
        // v0.11: a budget still at the old $1 default goes up to $5 once (Nicholas, 2026-12-02).
        val p = sp(c)
        if (!p.getBoolean("budget_v11", false)) {
            val old = p.getString("budget", null)?.toDoubleOrNull()
            p.edit().putBoolean("budget_v11", true).apply {
                if (old != null && old == 1.0) putString("budget", "5.00")
            }.apply()
        }
        return num(c, "budget", DEFAULT_BUDGET)
    }
    fun priceSearch(c: Context) = num(c, "price_search", DEFAULT_PRICE_SEARCH)
    fun setPriceSearch(c: Context, v: String) = sp(c).edit().putString("price_search", v.trim()).apply()
    fun setPriceIn(c: Context, v: String) = sp(c).edit().putString("price_in", v.trim()).apply()
    fun setPriceOut(c: Context, v: String) = sp(c).edit().putString("price_out", v.trim()).apply()
    fun setBudget(c: Context, v: String) = sp(c).edit().putString("budget", v.trim()).apply()

    /** Month-to-date spend reported by other services (VM server). Resets with the month. */
    fun remoteSpend(c: Context): Double {
        val p = sp(c)
        if (p.getString("remote_month", "") != monthKey()) return 0.0
        return p.getString("remote_usd", null)?.toDoubleOrNull() ?: 0.0
    }

    fun setRemoteSpend(c: Context, usd: Double) =
        sp(c).edit().putString("remote_month", monthKey()).putString("remote_usd", usd.toString()).apply()

    fun spentUsd(c: Context): Double {
        val m = month(c)
        return m.inputTokens * priceIn(c) / 1e6 + m.outputTokens * priceOut(c) / 1e6 +
            m.searches * priceSearch(c) + remoteSpend(c)
    }

    fun fraction(c: Context): Double {
        val b = budget(c)
        return if (b <= 0) 0.0 else spentUsd(c) / b
    }

    fun overBudget(c: Context) = budget(c) > 0 && spentUsd(c) >= budget(c)

    /** Small amounts get 4 decimals so the meter visibly moves after each call. */
    fun money(usd: Double): String =
        if (usd < 0.10) String.format(Locale.US, "$%.4f", usd) else String.format(Locale.US, "$%.2f", usd)

    fun summary(c: Context): String =
        "This month: ${money(spentUsd(c))} of ${String.format(Locale.US, "$%.2f", budget(c))}"

    fun details(c: Context): String {
        val m = month(c)
        return String.format(
            Locale.US, "%d calls · %,d input + %,d output tokens · %d web searches",
            m.calls, m.inputTokens, m.outputTokens, m.searches
        )
    }

    /** Card line from 80% of the budget, else "". */
    fun warningLine(c: Context): String =
        if (fraction(c) >= 0.8) "⚠ Budget: ${summary(c).removePrefix("This month: ")} used this month" else ""
}
