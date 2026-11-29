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

/** Calls the Claude API directly to translate English speech into Canadian French. */
object Translator {
    private const val ENDPOINT = "https://api.anthropic.com/v1/messages"
    const val MODEL = "claude-haiku-5-5"
    private const val TIMEOUT_MS = 10_000

    private fun systemPrompt(source: String) =
        "You translate spoken $source from a learner into natural, standard Canadian French " +
            "(Québec-neutral, suitable for the TEF/TCF Canada exam: correct grammar, everyday register, " +
            "no heavy slang or joual). The input is raw speech-to-text: ignore filler words, false starts " +
            "and repetitions, and fix obvious recognition errors. Reply with the French translation only " +
            "— no quotes, notes or explanations."

    class TranslationException(message: String) : Exception(message)

    private val main = Handler(Looper.getMainLooper())

    /** Runs on a background thread; [done] is called on the main thread. */
    fun translateAsync(context: Context, text: String, language: String, done: (Result<String>) -> Unit) {
        val key = Prefs.apiKey(context)
        val source = if (language == "pt") "Brazilian Portuguese" else "English"
        Thread {
            val result = runCatching { translate(key, text, source) }
            main.post { done(result) }
        }.start()
    }

    private fun translate(apiKey: String, english: String, source: String): String {
        if (apiKey.isBlank()) throw TranslationException("No API key. Open Pocket Parrot and paste it.")
        return try {
            request(apiKey, english, source, withTemperature = true)
        } catch (e: TemperatureRejected) {
            // Some models don't accept a temperature setting; retry once without it.
            request(apiKey, english, source, withTemperature = false)
        }
    }

    private class TemperatureRejected : Exception()

    private fun request(apiKey: String, english: String, source: String, withTemperature: Boolean): String {
        val json = JSONObject()
            .put("model", MODEL)
            .put("max_tokens", 300)
            .put("system", systemPrompt(source))
            .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", english)))
        if (withTemperature) json.put("temperature", 0.2)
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
            throw TranslationException("Translation timed out (10 s). Check your connection.")
        } catch (e: IOException) {
            throw TranslationException("No connection to Claude. Check your internet.")
        } finally {
            conn.disconnect()
        }

        if (code !in 200..299) {
            val apiMsg = runCatching { JSONObject(text).getJSONObject("error").getString("message") }
                .getOrDefault("")
            if (code == 400 && withTemperature && apiMsg.contains("temperature", ignoreCase = true)) {
                throw TemperatureRejected()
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

        val content = JSONObject(text).optJSONArray("content") ?: JSONArray()
        for (i in 0 until content.length()) {
            val block = content.getJSONObject(i)
            if (block.optString("type") == "text") {
                val french = block.optString("text").trim()
                if (french.isNotEmpty()) return french
            }
        }
        throw TranslationException("Claude returned no translation.")
    }
}
