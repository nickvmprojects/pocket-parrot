package com.nickvm.pocketparrot

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL

/** Calls the Claude API directly: translation into Canadian French, and (on demand) word alignment. */
object Translator {
    private const val ENDPOINT = "https://api.anthropic.com/v1/messages"
    const val MODEL = "claude-haiku-5-5"
    private const val TIMEOUT_MS = 10_000

    private fun translatePrompt(source: String) =
        "You translate spoken $source from a learner into natural, standard Canadian French " +
            "(Québec-neutral, suitable for the TEF/TCF Canada exam: correct grammar, everyday register, " +
            "no heavy slang or joual). The input is raw speech-to-text: ignore filler words, false starts " +
            "and repetitions, and fix obvious recognition errors. Reply with the French translation only " +
            "— no quotes, notes or explanations."

    private const val ALIGN_PROMPT =
        "You align a French translation with its source sentence, word by word, for a language learner. " +
            "You get numbered SOURCE tokens and numbered FRENCH tokens. For each French token, list the " +
            "source token numbers that express the same meaning. Grammatical words with no direct " +
            "counterpart (articles, elided l'/d'/qu', auxiliaries, ne…pas parts) link to the source words " +
            "they belong to grammatically. Omit a French token only if nothing in the source relates to it. " +
            "Reply with JSON only, no other text: {\"links\":[[frenchIndex,[sourceIndex,...]],...]}"

    class TranslationException(message: String) : Exception(message)

    private val main = Handler(Looper.getMainLooper())

    private fun sourceName(language: String) = if (language == "pt") "Brazilian Portuguese" else "English"

    /** Runs on a background thread; [done] is called on the main thread. */
    fun translateAsync(context: Context, text: String, language: String, done: (Result<String>) -> Unit) {
        val app = context.applicationContext
        val source = sourceName(language)
        Thread {
            val result = runCatching { call(app, translatePrompt(source), text, maxTokens = 300) }
            main.post { done(result) }
        }.start()
    }

    /**
     * Asks which source tokens each French token comes from.
     * Result: French token index -> source token indices. [done] runs on the main thread.
     */
    fun alignAsync(
        context: Context,
        sourceTokens: List<String>,
        frenchTokens: List<String>,
        language: String,
        done: (Result<Map<Int, List<Int>>>) -> Unit,
    ) {
        val app = context.applicationContext
        val user = buildString {
            append("SOURCE (").append(sourceName(language)).append("):\n")
            sourceTokens.forEachIndexed { i, t -> append(i).append(' ').append(t).append('\n') }
            append("\nFRENCH:\n")
            frenchTokens.forEachIndexed { i, t -> append(i).append(' ').append(t).append('\n') }
        }
        Thread {
            val result = runCatching {
                val reply = call(app, ALIGN_PROMPT, user, maxTokens = 1500)
                parseLinks(reply, sourceTokens.size, frenchTokens.size)
            }
            main.post { done(result) }
        }.start()
    }

    private val pairRegex = Regex("""\[\s*(\d+)\s*,\s*\[([\d\s,]*)\]""")

    /** Reads every complete [french,[source...]] pair, even if the JSON was cut off or wrapped. */
    private fun parseLinks(reply: String, sourceCount: Int, frenchCount: Int): Map<Int, List<Int>> {
        if (!reply.contains('[')) throw TranslationException("Couldn't read the word links.")
        val out = mutableMapOf<Int, List<Int>>()
        for (m in pairRegex.findAll(reply)) {
            val f = m.groupValues[1].toIntOrNull() ?: continue
            if (f !in 0 until frenchCount) continue
            val src = m.groupValues[2].split(',').mapNotNull { it.trim().toIntOrNull() }
                .filter { it in 0 until sourceCount }
            if (src.isNotEmpty()) out[f] = (out[f].orEmpty() + src).distinct()
        }
        return out
    }

    // ------------------------------------------------------------------ HTTP

    /** Shared Claude call (also used by the note taker classifier). Runs on a background thread. */
    internal fun call(context: Context, system: String, user: String, maxTokens: Int): String {
        val apiKey = Prefs.apiKey(context)
        if (apiKey.isBlank()) throw TranslationException("No API key. Open Pocket Parrot and paste it.")
        // Shared monthly cap for every companion (see Spend).
        if (Spend.overBudget(context)) throw TranslationException(Spend.BUDGET_REACHED)
        // We ask for low temperature and no extended thinking (thinking can use up the whole
        // reply budget and leave no text). If the model rejects either setting, drop it and retry.
        var temperature = true
        var thinkingOff = true
        repeat(3) {
            try {
                return request(context, apiKey, system, user, maxTokens, temperature, thinkingOff)
            } catch (e: SettingRejected) {
                when (e.setting) {
                    "temperature" -> temperature = false
                    "thinking" -> thinkingOff = false
                }
            }
        }
        throw TranslationException("Claude rejected the request settings.")
    }

    private class SettingRejected(val setting: String) : Exception()

    private fun request(
        context: Context, apiKey: String, system: String, user: String, maxTokens: Int,
        withTemperature: Boolean, thinkingOff: Boolean,
    ): String {
        val json = JSONObject()
            .put("model", MODEL)
            .put("max_tokens", maxTokens)
            .put("system", system)
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", user)))
        if (withTemperature) json.put("temperature", 0.2)
        if (thinkingOff) json.put("thinking", JSONObject().put("type", "disabled"))
        val body = json.toString()

        val conn = URL(ENDPOINT).openConnection() as HttpURLConnection
        val code: Int
        val text: String
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = TIMEOUT_MS
            conn.readTimeout = TIMEOUT_MS
            conn.doOutput = true
            conn.setRequestProperty("x-api-key", apiKey)
            conn.setRequestProperty("anthropic-version", "2023-06-01")
            conn.setRequestProperty("content-type", "application/json")
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        } catch (e: SocketTimeoutException) {
            throw TranslationException("Timed out (10 s). Check your connection.")
        } catch (e: IOException) {
            throw TranslationException("No connection to Claude. Check your internet.")
        } finally {
            conn.disconnect()
        }

        if (code !in 200..299) {
            val apiMsg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                .getOrDefault("")
            if (code == 400 && withTemperature && apiMsg.contains("temperature", ignoreCase = true)) {
                throw SettingRejected("temperature")
            }
            if (code == 400 && thinkingOff && apiMsg.contains("thinking", ignoreCase = true)) {
                throw SettingRejected("thinking")
            }
            throw TranslationException(
                when {
                    code == 401 -> "API key rejected (401). Check the key in the app."
                    code == 400 && apiMsg.contains("credit", ignoreCase = true) -> "Out of API credits."
                    code == 403 -> "Key not allowed (403). $apiMsg"
                    code == 404 -> "Model not found (404). $apiMsg"
                    code == 429 -> "Too many requests (429). Try again in a moment."
                    code == 529 || code >= 500 -> "Claude is busy ($code). Try again."
                    else -> "API error $code. $apiMsg"
                }.trim()
            )
        }

        val reply = JSONObject(text)
        // Billed whether or not the reply has text: add it to the spend meter.
        reply.optJSONObject("usage")?.let { u ->
            val input = u.optLong("input_tokens") + u.optLong("cache_creation_input_tokens") +
                u.optLong("cache_read_input_tokens")
            Spend.record(context, input, u.optLong("output_tokens"))
        }
        val content = reply.optJSONArray("content") ?: JSONArray()
        for (i in 0 until content.length()) {
            val block = content.getJSONObject(i)
            if (block.optString("type") == "text") {
                val out = block.optString("text").trim()
                if (out.isNotEmpty()) return out
            }
        }
        val stop = reply.optString("stop_reason", "unknown")
        throw TranslationException("Claude returned no text (stop reason: $stop).")
    }
}
