package com.nickvm.pocketparrot

import java.io.ByteArrayOutputStream
import java.text.Normalizer
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/*
 * v0.12 pronunciation check: the parts with no Android in them (scoring, pause detection, WAV),
 * so a chat without the Android SDK can compile and test them.
 */

enum class Grade { GOOD, ALMOST, MISS }

/** One word as the scorer heard it. [accuracy] 0–100; an omitted word counts as 0. */
class HeardWord(val text: String, val accuracy: Double)

object PronounceScore {
    const val GOOD_FROM = 80.0
    const val ALMOST_FROM = 60.0

    private val COMBINING = Regex("\\p{M}+")

    /** Lowercase letters and digits only, accents removed ("L’été" -> "lete"). */
    fun letters(s: String): String =
        Normalizer.normalize(s.lowercase().replace("œ", "oe").replace("æ", "ae"), Normalizer.Form.NFD)
            .replace(COMBINING, "").filter { it.isLetterOrDigit() }

    fun gradeOf(accuracy: Double) = when {
        accuracy >= GOOD_FROM -> Grade.GOOD
        accuracy >= ALMOST_FROM -> Grade.ALMOST
        else -> Grade.MISS
    }

    /**
     * Puts the scorer's words onto the card's French tokens. The two split words differently
     * ("l'eau" vs "l'" + "eau"), so they are aligned letter by letter. A token takes the lowest
     * score of the words it overlaps; a token with no counterpart (e.g. "3" read back as "trois")
     * is left out, so it stays uncoloured rather than wrongly red.
     */
    fun fromScored(tokens: List<Token>, heard: List<HeardWord>): Map<Int, Double> {
        val a = StringBuilder(); val aOwner = ArrayList<Int>()
        tokens.forEachIndexed { i, t -> letters(t.text).forEach { a.append(it); aOwner += i } }
        val b = StringBuilder(); val bOwner = ArrayList<Int>()
        heard.forEachIndexed { i, w -> letters(w.text).forEach { b.append(it); bOwner += i } }
        val pairs = HashMap<Pair<Int, Int>, Int>()
        for ((x, y) in lcs(a.length, b.length) { i, j -> a[i] == b[j] }) {
            pairs.merge(aOwner[x] to bOwner[y], 1, Int::plus)
        }
        val out = LinkedHashMap<Int, Double>()
        for ((k, n) in pairs) {
            val shorter = minOf(letters(tokens[k.first].text).length, letters(heard[k.second].text).length)
            if (n * 2 < shorter) continue // a few stray letters in common: not the same word
            out.merge(k.first, heard[k.second].accuracy) { p, q -> minOf(p, q) }
        }
        return out
    }

    /**
     * The phone's fallback: compares the words it recognized with the phrase. Same-sounding
     * spellings count as the same word. Gives a score only so both paths share the colours.
     */
    fun fromTranscript(tokens: List<Token>, said: List<Token>): Map<Int, Double> {
        val n = tokens.size; val m = said.size
        val sim = Array(n) { i -> DoubleArray(m) { j -> similarity(tokens[i].text, said[j].text) } }
        // Best total similarity, keeping word order.
        val best = Array(n + 1) { DoubleArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
            best[i][j] = max(max(best[i + 1][j], best[i][j + 1]), sim[i][j] + best[i + 1][j + 1])
        }
        val out = LinkedHashMap<Int, Double>()
        for (i in 0 until n) out[i] = 0.0
        var i = 0; var j = 0
        while (i < n && j < m) {
            when (best[i][j]) {
                sim[i][j] + best[i + 1][j + 1] -> { out[i] = sim[i][j] * 100; i++; j++ }
                best[i + 1][j] -> i++
                else -> j++
            }
        }
        return out
    }

    /** Rough sound key: silent endings dropped, so "parlé", "parler" and "parlez" match. */
    fun soundKey(word: String): String {
        val w = word.lowercase()
        val k = letters(w)
        if (k.length <= 2) return k
        val stripped = Normalizer.normalize(w, Normalizer.Form.NFC).filter { it.isLetterOrDigit() }
        if (Regex("(é|ée|és|ées|er|ez)$").containsMatchIn(stripped)) {
            return k.replace(Regex("(ees|ee|es|er|ez|e)$"), "") + "E"
        }
        return k.replace(Regex("(es|s|x|t|d|e)+$"), "").ifEmpty { k }
    }

    private fun similarity(a: String, b: String): Double {
        val x = letters(a); val y = letters(b)
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x == y || soundKey(a) == soundKey(b)) return 1.0
        val same = lcs(x.length, y.length) { i, j -> x[i] == y[j] }.size
        val s = 2.0 * same / (x.length + y.length)
        return if (s < 0.5) 0.0 else minOf(s, 0.79) // never "good" unless it's the same word
    }

    private fun lcs(n: Int, m: Int, eq: (Int, Int) -> Boolean): List<Pair<Int, Int>> {
        val t = Array(n + 1) { IntArray(m + 1) }
        for (i in n - 1 downTo 0) for (j in m - 1 downTo 0) {
            t[i][j] = if (eq(i, j)) t[i + 1][j + 1] + 1 else max(t[i + 1][j], t[i][j + 1])
        }
        val out = ArrayList<Pair<Int, Int>>()
        var i = 0; var j = 0
        while (i < n && j < m) {
            if (eq(i, j) && t[i][j] == t[i + 1][j + 1] + 1) { out += i to j; i++; j++ }
            else if (t[i + 1][j] >= t[i][j + 1]) i++ else j++
        }
        return out
    }

    /** Whole phrase: no red and few ambers = clear; a third or more red = try again. */
    fun verdict(grades: Collection<Grade>): Grade {
        if (grades.isEmpty()) return Grade.MISS
        val miss = grades.count { it == Grade.MISS }
        val almost = grades.count { it == Grade.ALMOST }
        return when {
            miss * 3 >= grades.size -> Grade.MISS
            miss == 0 && almost * 5 <= grades.size -> Grade.GOOD
            else -> Grade.ALMOST
        }
    }

    /** The word to say for token [i]: an elision is joined to its neighbour ("l'" + "eau"). */
    fun spokenWord(tokens: List<Token>, i: Int): String {
        fun elided(k: Int) = tokens.getOrNull(k)?.text?.let { it.endsWith("'") || it.endsWith("’") } == true
        var from = i
        var to = i
        while (elided(from - 1)) from--
        while (elided(to) && to < tokens.size - 1) to++
        return tokens.subList(from, to + 1).joinToString("") { it.text }
    }
}

/**
 * Decides when the speaker has finished. Feed it the loudness (RMS) of each audio frame; the
 * noise floor follows the quietest recent frames, so it adapts to a fan or a street.
 */
class Endpointer(private val frameMs: Int) {
    private var floor = -1.0
    private var speechMs = 0
    private var t = 0
    /** Time range that holds speech, in ms from the start (-1 = none yet). */
    var firstSpeechMs = -1
        private set
    var lastSpeechMs = -1
        private set
    var allSilent = true // digital silence: the mic is muted or used by another app
        private set

    enum class Event { GO_ON, FINISHED, NOTHING_HEARD, TOO_LONG }

    fun frame(rms: Double): Event {
        if (rms > 0.0) allSilent = false
        floor = if (floor < 0) max(rms, 20.0) else max(20.0, minOf(rms, floor * 1.005))
        val speech = rms > max(250.0, floor * 3)
        t += frameMs
        if (speech) {
            speechMs += frameMs
            if (speechMs >= MIN_SPEECH_MS) {
                if (firstSpeechMs < 0) firstSpeechMs = max(0, t - speechMs)
                lastSpeechMs = t
            }
        } else if (firstSpeechMs < 0) {
            speechMs = max(0, speechMs - frameMs) // a click or a bump isn't speech
        }
        return when {
            t >= MAX_MS -> Event.TOO_LONG
            firstSpeechMs < 0 && t >= NOTHING_MS -> Event.NOTHING_HEARD
            firstSpeechMs >= 0 && t - lastSpeechMs >= PAUSE_MS -> Event.FINISHED
            else -> Event.GO_ON
        }
    }

    companion object {
        const val PAUSE_MS = 1_800      // a learner's mid-phrase hesitation should fit in this
        const val NOTHING_MS = 8_000
        const val MAX_MS = 28_000       // the scoring service takes at most 30 s
        const val MIN_SPEECH_MS = 150
    }
}

/** 16-bit PCM mono WAV helpers. */
object Wav {
    const val RATE = 16_000

    fun rms(buf: ShortArray, n: Int): Double {
        if (n == 0) return 0.0
        var s = 0.0
        for (i in 0 until n) s += buf[i].toDouble() * buf[i]
        return sqrt(s / n)
    }

    fun encode(pcm: ShortArray, rate: Int = RATE): ByteArray {
        val out = ByteArrayOutputStream(44 + pcm.size * 2)
        fun i32(v: Int) { for (k in 0..3) out.write(v shr (8 * k)) }
        fun i16(v: Int) { for (k in 0..1) out.write(v shr (8 * k)) }
        out.write("RIFF".toByteArray()); i32(36 + pcm.size * 2); out.write("WAVEfmt ".toByteArray())
        i32(16); i16(1); i16(1); i32(rate); i32(rate * 2); i16(2); i16(16)
        out.write("data".toByteArray()); i32(pcm.size * 2)
        pcm.forEach { i16(it.toInt()) }
        return out.toByteArray()
    }

    /** Reads a 16-bit PCM WAV and converts it to 16 kHz mono. Null if it isn't one. */
    fun to16k(wav: ByteArray): ShortArray? {
        fun u16(p: Int) = (wav[p].toInt() and 255) or ((wav[p + 1].toInt() and 255) shl 8)
        fun i32(p: Int) = u16(p) or (u16(p + 2) shl 16)
        if (wav.size < 44 || String(wav, 0, 4, Charsets.ISO_8859_1) != "RIFF") return null
        var p = 12
        var rate = 0; var channels = 1; var bits = 0
        while (p + 8 <= wav.size) {
            val id = String(wav, p, 4, Charsets.ISO_8859_1)
            val declared = i32(p + 4)
            val start = p + 8
            if (id == "fmt " && start + 16 <= wav.size) {
                channels = u16(start + 2); rate = i32(start + 4); bits = u16(start + 14)
            }
            if (id == "data") {
                if (rate <= 0 || bits != 16 || channels < 1) return null
                // Some voices leave the size unset while streaming: use what's there.
                val size = if (declared <= 0 || declared > wav.size - start) wav.size - start else declared
                val frames = size / (2 * channels)
                val src = DoubleArray(frames) { f ->
                    (0 until channels).sumOf { c -> u16(start + (f * channels + c) * 2).toShort().toDouble() } / channels
                }
                if (frames == 0) return null
                val n = (frames.toLong() * RATE / rate).toInt()
                return ShortArray(n) { i ->
                    val x = i.toDouble() * rate / RATE
                    val k = x.toInt().coerceAtMost(frames - 1)
                    val next = src[minOf(k + 1, frames - 1)]
                    (src[k] + (next - src[k]) * (x - k)).roundToInt().coerceIn(-32768, 32767).toShort()
                }
            }
            if (declared < 0) return null
            p = start + declared + (declared and 1)
        }
        return null
    }
}
