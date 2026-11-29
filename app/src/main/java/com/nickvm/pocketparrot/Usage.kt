package com.nickvm.pocketparrot

import android.content.Context
import java.io.File
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters
import java.util.Locale

/**
 * v0.9: usage log for every Claude call, from every companion, so spend can be reviewed later.
 *
 * - One CSV line per billed call in `usage.csv` (app storage): time, companion, action, model,
 *   input/output tokens, web searches, cost in USD (at the prices set in Settings at that time).
 * - Settings shows this month per companion and can share the whole CSV.
 * - The upload job writes one file per ISO week to the ideas repo, `usage/2026-W48.md`
 *   (refreshed while the week runs, final once it's over), so usage can be tracked over time.
 */
object Usage {
    private val ZONE: ZoneId = ZoneId.of("America/Vancouver")
    private const val HEADER = "time,companion,action,model,input_tokens,output_tokens,web_searches,usd"
    private val lock = Any()

    /** Set by the caller before a Claude call (thread-local, so parallel calls don't mix). */
    private val action = ThreadLocal<String>()

    fun <T> withAction(name: String, block: () -> T): T {
        val old = action.get()
        action.set(name)
        try { return block() } finally { action.set(old) }
    }

    private fun file(c: Context) = File(c.applicationContext.filesDir, "usage.csv")

    class Row(
        val time: ZonedDateTime, val companion: String, val action: String, val model: String,
        val input: Long, val output: Long, val searches: Int, val usd: Double,
    )

    fun log(c: Context, companion: String, model: String, input: Long, output: Long, searches: Int, usd: Double) {
        val now = ZonedDateTime.now(ZONE).withNano(0)
        val line = listOf(
            now.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME), companion, action.get() ?: "call", model,
            input.toString(), output.toString(), searches.toString(), String.format(Locale.US, "%.6f", usd),
        ).joinToString(",")
        synchronized(lock) {
            val f = file(c)
            if (!f.exists() || f.length() == 0L) f.writeText(HEADER + "\n")
            f.appendText(line + "\n")
        }
    }

    fun csv(c: Context): String = synchronized(lock) {
        val f = file(c)
        if (f.exists()) f.readText() else HEADER + "\n"
    }

    fun rows(c: Context): List<Row> = csv(c).lines().drop(1).mapNotNull { l ->
        val p = l.split(',')
        if (p.size < 8) return@mapNotNull null
        runCatching {
            Row(
                ZonedDateTime.parse(p[0], DateTimeFormatter.ISO_OFFSET_DATE_TIME).withZoneSameInstant(ZONE),
                p[1], p[2], p[3], p[4].toLong(), p[5].toLong(), p[6].toInt(), p[7].toDouble(),
            )
        }.getOrNull()
    }

    class Total(var calls: Int = 0, var input: Long = 0, var output: Long = 0, var searches: Int = 0, var usd: Double = 0.0) {
        fun add(r: Row) { calls++; input += r.input; output += r.output; searches += r.searches; usd += r.usd }
    }

    private fun totals(rows: List<Row>): Map<String, Total> {
        val out = linkedMapOf<String, Total>()
        rows.forEach { r -> out.getOrPut(r.companion) { Total() }.add(r) }
        return out
    }

    fun label(id: String): String = Crew.members.firstOrNull { it.id == id }?.label ?: id

    /** Settings: one line per companion for this month, most expensive first. */
    fun monthLines(c: Context): List<String> {
        val now = ZonedDateTime.now(ZONE)
        val rows = rows(c).filter { it.time.year == now.year && it.time.monthValue == now.monthValue }
        return totals(rows).entries.sortedByDescending { it.value.usd }.map { (id, t) ->
            "${label(id)}: ${Spend.money(t.usd)} · ${t.calls} calls" + if (t.searches > 0) " · ${t.searches} searches" else ""
        }
    }

    // ------------------------------------------------------------------ weekly files in the ideas repo

    private fun weekStart(d: LocalDate): LocalDate = d.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

    fun weekName(start: LocalDate): String =
        String.format(Locale.US, "%d-W%02d", start.get(IsoFields.WEEK_BASED_YEAR), start.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR))

    fun weekFile(start: LocalDate) = "usage/${weekName(start)}.md"

    private fun money(v: Double) = String.format(Locale.US, "$%.4f", v)

    fun weekMarkdown(c: Context, start: LocalDate, all: List<Row>): String {
        val end = start.plusDays(6)
        val rows = all.filter { val d = it.time.toLocalDate(); !d.isBefore(start) && !d.isAfter(end) }
        val today = LocalDate.now(ZONE)
        val complete = today.isAfter(end)
        val sb = StringBuilder()
        sb.append("# Pocket Parrot usage — ").append(weekName(start)).append('\n')
        sb.append("Mon ").append(start).append(" to Sun ").append(end).append(" · ")
            .append(if (complete) "week complete" else "week so far (updated ${Ideas.nowStamp()})").append("\n\n")
        sb.append("| Companion | Calls | Input tokens | Output tokens | Web searches | Cost (USD) |\n")
        sb.append("|---|---:|---:|---:|---:|---:|\n")
        val total = Total()
        totals(rows).entries.sortedByDescending { it.value.usd }.forEach { (id, t) ->
            sb.append("| ${label(id)} | ${t.calls} | ${t.input} | ${t.output} | ${t.searches} | ${money(t.usd)} |\n")
        }
        rows.forEach { total.add(it) }
        sb.append("| **Total** | ${total.calls} | ${total.input} | ${total.output} | ${total.searches} | **${money(total.usd)}** |\n\n")
        sb.append("## By action\n\n| Companion · action | Calls | Cost (USD) |\n|---|---:|---:|\n")
        val byAction = linkedMapOf<String, Total>()
        rows.forEach { r -> byAction.getOrPut("${label(r.companion)} · ${r.action}") { Total() }.add(r) }
        byAction.entries.sortedByDescending { it.value.usd }.forEach { (k, t) -> sb.append("| $k | ${t.calls} | ${money(t.usd)} |\n") }
        sb.append("\n## By day\n\n| Day | Calls | Cost (USD) |\n|---|---:|---:|\n")
        for (i in 0..6) {
            val d = start.plusDays(i.toLong())
            val dayRows = rows.filter { it.time.toLocalDate() == d }
            sb.append("| ${d.dayOfWeek.name.take(3).lowercase().replaceFirstChar { it.uppercase() }} $d | ${dayRows.size} | ${money(dayRows.sumOf { it.usd })} |\n")
        }
        sb.append("\nMonthly budget: ").append(String.format(Locale.US, "$%.2f", Spend.budget(c)))
            .append(". Costs use the prices set in the app at the time of each call.\n")
        return sb.toString()
    }

    private fun sp(c: Context) = c.getSharedPreferences("pocket_parrot_usage", Context.MODE_PRIVATE)

    /**
     * Uploader thread. Writes every week from the last unfinished one up to this week. A week is
     * marked final once it's over and its file is written; the current week is refreshed at most
     * every 6 hours.
     */
    fun pushWeeks(c: Context) {
        val all = rows(c)
        if (all.isEmpty()) return
        val today = LocalDate.now(ZONE)
        val thisWeek = weekStart(today)
        val p = sp(c)
        val finalDone = p.getString("final_week", null)?.let { runCatching { LocalDate.parse(it) }.getOrNull() }
        var week = finalDone?.plusWeeks(1) ?: weekStart(all.minOf { it.time.toLocalDate() })
        val lastRefresh = p.getLong("current_refresh", 0)
        while (!week.isAfter(thisWeek)) {
            val current = week == thisWeek
            if (current && System.currentTimeMillis() - lastRefresh < 6 * 3600 * 1000L) break
            val md = weekMarkdown(c, week, all)
            Ideas.updateFile(c, weekFile(week), "usage: ${weekName(week)}", { "" }) { md }
            if (current) p.edit().putLong("current_refresh", System.currentTimeMillis()).apply()
            else p.edit().putString("final_week", week.toString()).apply()
            week = week.plusWeeks(1)
        }
    }

    fun epochToLocal(ms: Long): ZonedDateTime = Instant.ofEpochMilli(ms).atZone(ZONE)
}
