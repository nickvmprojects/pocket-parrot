package com.nickvm.pocketparrot

/** A word in a displayed string: [start, end) character range. */
data class Token(val text: String, val start: Int, val end: Int)

/** Splits sentences into tappable word tokens. Positions match the original string. */
object Words {
    private const val L = "\\p{L}\\p{N}"

    // English / Portuguese: keep inner apostrophes and hyphens ("don't", "guarda-chuva").
    private val sourceWord = Regex("[$L]+(?:['’\\-][$L]+)*")

    // French: split elisions into their own token ("l'" + "eau", "qu'" + "il"),
    // keep hyphenated words together ("peut-être", "voulez-vous").
    private val frenchWord = Regex(
        "(?i)(?<![$L])(?:jusqu|lorsqu|puisqu|quoiqu|qu|[cdjlmnst])['’]|[$L]+(?:-[$L]+)*"
    )

    fun source(s: String) = tokenize(s, sourceWord)
    fun french(s: String) = tokenize(s, frenchWord)

    private fun tokenize(s: String, re: Regex) =
        re.findAll(s).map { Token(it.value, it.range.first, it.range.last + 1) }.toList()

    /** Index of the token containing character [offset] (or the nearest one within 1 char), else -1. */
    fun at(tokens: List<Token>, offset: Int): Int {
        tokens.forEachIndexed { i, t -> if (offset >= t.start && offset < t.end) return i }
        tokens.forEachIndexed { i, t -> if (offset == t.end) return i }
        return -1
    }

    /** Token containing [offset], or else the closest token (used while dragging a selection). */
    fun nearest(tokens: List<Token>, offset: Int): Int {
        if (tokens.isEmpty()) return -1
        val hit = at(tokens, offset)
        if (hit >= 0) return hit
        return tokens.indices.minByOrNull { i ->
            val t = tokens[i]
            if (offset < t.start) t.start - offset else offset - t.end
        } ?: -1
    }
}
