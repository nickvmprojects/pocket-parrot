package com.nickvm.pocketparrot

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.util.Base64
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

/**
 * v0.12: records one try at a phrase (16 kHz mono) and stops by itself after a pause. The audio
 * stays in memory only: it is never written to the phone's storage.
 */
class PhraseRecorder(context: Context, private val done: (Result) -> Unit) {

    /** [wav] null = nothing usable; [problem] says why. */
    class Result(val wav: ByteArray?, val seconds: Double, val problem: String = "")

    private val audio = context.applicationContext.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var stopRequested = false
    @Volatile private var cancelled = false

    // Music would be scored as speech, so ask other apps to pause while the mic is open.
    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        .setOnAudioFocusChangeListener { }
        .build()

    fun start() = Thread { run() }.start()

    /** Tap: score what was said so far. */
    fun stop() { stopRequested = true }

    /** Drop the recording; [done] is not called. */
    fun cancel() { cancelled = true }

    @SuppressLint("MissingPermission") // the host checks RECORD_AUDIO first
    private fun run() {
        var rec: AudioRecord? = null
        val result = try {
            audio.requestAudioFocus(focus)
            val min = AudioRecord.getMinBufferSize(Wav.RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION, Wav.RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, Wav.RATE),
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                Result(null, 0.0, "Couldn't open the microphone. Try again.")
            } else {
                capture(rec)
            }
        } catch (e: Exception) {
            Result(null, 0.0, "Couldn't record (${e.javaClass.simpleName}).")
        } finally {
            rec?.let { r -> runCatching { r.stop() }; r.release() }
            audio.abandonAudioFocusRequest(focus)
        }
        main.post { if (!cancelled) done(result) }
    }

    private fun capture(rec: AudioRecord): Result {
        val frame = ShortArray(Wav.RATE * FRAME_MS / 1000)
        val all = ShortArray(Wav.RATE / 1000 * (Endpointer.MAX_MS + 1_000))
        var n = 0
        val ep = Endpointer(FRAME_MS)
        rec.startRecording()
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            return Result(null, 0.0, "The mic is busy (another app may be using it).")
        }
        while (!cancelled && !stopRequested) {
            var got = 0
            while (got < frame.size) {
                val r = rec.read(frame, got, frame.size - got)
                if (r <= 0) return Result(null, 0.0, "The microphone stopped ($r). Try again.")
                got += r
            }
            if (n + got > all.size) break
            System.arraycopy(frame, 0, all, n, got)
            n += got
            if (ep.frame(Wav.rms(frame, got)) != Endpointer.Event.GO_ON) break
        }
        if (cancelled) return Result(null, 0.0)
        if (ep.allSilent) return Result(null, 0.0, "The mic gave no sound (another app may be using it).")
        if (ep.firstSpeechMs < 0) return Result(null, 0.0, "Didn't hear anything. Try again, a bit louder.")
        // Trim the silence around the phrase: it would only use up free minutes.
        val perMs = Wav.RATE / 1000
        val from = ((ep.firstSpeechMs - 300).coerceAtLeast(0) * perMs).coerceAtMost(n)
        val to = ((ep.lastSpeechMs + 400) * perMs).coerceAtMost(n)
        val pcm = all.copyOfRange(from, to)
        return Result(Wav.encode(pcm), pcm.size.toDouble() / Wav.RATE)
    }

    private companion object {
        const val FRAME_MS = 30
    }
}

/**
 * v0.12: Azure Speech pronunciation assessment over its short-audio REST API (no SDK), in fr-CA.
 * The key is encrypted on the phone ([SecureStore]) and only ever sent to Microsoft's hosts.
 */
object AzureSpeech {
    private const val LANGUAGE = "fr-CA"
    private const val KEY = "azure_speech_key"
    const val DEFAULT_REGION = "canadacentral"
    const val FREE_SECONDS = 5 * 3600
    /** Switch to the phone a little before the free 5 hours end. */
    private const val STOP_AT_SECONDS = FREE_SECONDS - 600

    class AzureException(message: String) : Exception(message)

    fun key(c: Context) = SecureStore.get(c, KEY)
    fun setKey(c: Context, v: String) = SecureStore.put(c, KEY, v)

    private fun sp(c: Context) = c.applicationContext.getSharedPreferences("pocket_parrot_azure", Context.MODE_PRIVATE)

    fun region(c: Context): String = sp(c).getString("region", null)?.takeIf { it.isNotBlank() } ?: DEFAULT_REGION
    fun setRegion(c: Context, v: String) = sp(c).edit().putString("region", v.trim()).apply()

    // ---- free minutes (this phone's count; Azure keeps the real one)

    private fun monthKey() = SimpleDateFormat("yyyy-MM", Locale.US).format(Date())

    fun usedSeconds(c: Context): Float =
        if (sp(c).getString("month", "") == monthKey()) sp(c).getFloat("seconds", 0f) else 0f

    @Synchronized
    private fun addSeconds(c: Context, s: Double) {
        val total = usedSeconds(c) + s.toFloat()
        sp(c).edit().putString("month", monthKey()).putFloat("seconds", total).apply()
    }

    fun freeUsedUp(c: Context) =
        usedSeconds(c) >= STOP_AT_SECONDS || sp(c).getString("quota_out", "") == monthKey()

    fun configured(c: Context) = key(c).isNotEmpty()

    fun usageLine(c: Context): String {
        val min = usedSeconds(c) / 60
        val line = String.format(Locale.US, "This month: %.1f of %d free minutes (this phone)", min, FREE_SECONDS / 60)
        return if (freeUsedUp(c)) "$line. Using the phone's own check until the 1st." else line
    }

    /** Accepts "canadacentral", "Canada Central" or the endpoint address copied from the portal. */
    private fun endpoint(c: Context): String {
        val raw = region(c).trim().lowercase(Locale.US)
        val path = "speech/recognition/conversation/cognitiveservices/v1?language=$LANGUAGE&format=detailed"
        if (raw.contains(".")) {
            val host = raw.removePrefix("https://").substringBefore('/')
            Regex("^([a-z0-9]+)\\.(api\\.cognitive|stt\\.speech)\\.microsoft\\.com$").find(host)?.let {
                return "https://${it.groupValues[1]}.stt.speech.microsoft.com/$path"
            }
            if (Regex("^[a-z0-9-]+\\.cognitiveservices\\.azure\\.com$").matches(host)) return "https://$host/stt/$path"
        } else {
            val r = raw.filter { it.isLetterOrDigit() }
            if (Regex("^[a-z0-9]+$").matches(r)) return "https://$r.stt.speech.microsoft.com/$path"
        }
        throw AzureException("That Azure region doesn't look right. Use e.g. canadacentral (Settings).")
    }

    /** Scores [wav] against [phrase]. Runs on a background thread. */
    fun assess(c: Context, wav: ByteArray, seconds: Double, phrase: String): List<HeardWord> {
        val params = JSONObject()
            .put("ReferenceText", phrase)
            .put("GradingSystem", "HundredMark")
            .put("Granularity", "Word")
            .put("Dimension", "Comprehensive")
            .put("EnableMiscue", "True")
        val url = endpoint(c)
        val conn = URL(url).openConnection() as HttpURLConnection
        val code: Int
        val text: String
        try {
            conn.requestMethod = "POST"
            conn.connectTimeout = 10_000
            conn.readTimeout = 20_000
            conn.doOutput = true
            conn.instanceFollowRedirects = false // never forward the key to another host
            conn.setFixedLengthStreamingMode(wav.size)
            conn.setRequestProperty("Ocp-Apim-Subscription-Key", key(c))
            conn.setRequestProperty("Content-Type", "audio/wav; codecs=audio/pcm; samplerate=16000")
            conn.setRequestProperty("Accept", "application/json")
            conn.setRequestProperty(
                "Pronunciation-Assessment",
                Base64.encodeToString(params.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            )
            conn.outputStream.use { it.write(wav) }
            code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        } catch (e: java.net.UnknownHostException) {
            throw AzureException(
                if (Ideas.online(c)) "Azure region \"${region(c)}\" not found. Check it in Settings." else "No internet connection."
            )
        } catch (e: IOException) {
            throw AzureException("No answer from Azure. Check your internet and try again.")
        } finally {
            conn.disconnect()
        }
        if (code !in 200..299) {
            if (code == 403 && text.contains("quota", ignoreCase = true)) {
                sp(c).edit().putString("quota_out", monthKey()).apply()
                throw AzureException("Azure's free hours are used up. Try again: the phone will check it instead.")
            }
            throw AzureException(
                when (code) {
                    401 -> "Azure rejected the key (401). Check that the key and region match (Settings)."
                    403 -> "Azure refused (403). Check the key and region in Settings."
                    429 -> "Azure is busy (429). Wait a moment and try again."
                    400 -> "Azure couldn't score this (400). This region may not offer it."
                    else -> "Azure error $code. Try again."
                }
            )
        }
        addSeconds(c, seconds)
        return parse(text)
    }

    private fun parse(text: String): List<HeardWord> {
        val json = runCatching { JSONObject(text) }.getOrNull() ?: throw AzureException("Couldn't read Azure's answer.")
        val status = json.optString("RecognitionStatus")
        if (status != "Success") {
            throw AzureException(
                if (status == "Error") "Azure had a problem. Try again." else "Didn't catch that. Try again, a bit louder."
            )
        }
        val words = json.optJSONArray("NBest")?.optJSONObject(0)?.optJSONArray("Words")
            ?: throw AzureException("Azure sent no word scores. This region may not offer them.")
        val out = ArrayList<HeardWord>()
        var scored = false
        for (i in 0 until words.length()) {
            val w = words.optJSONObject(i) ?: continue
            // Scores sit on the word (REST) or in a nested object (SDK style): accept both.
            val p = w.optJSONObject("PronunciationAssessment") ?: w
            val error = p.optString("ErrorType")
            if (error == "Insertion") continue // an extra word isn't on the card
            if (p.has("AccuracyScore")) scored = true
            out += HeardWord(w.optString("Word"), if (error == "Omission") 0.0 else p.optDouble("AccuracyScore", 0.0))
        }
        if (!scored && out.isNotEmpty()) throw AzureException("Azure sent no word scores. This region may not offer them.")
        return out
    }
}

/** v0.12: words said poorly in the translators' "Try it". Two misses put a word in the instructor's Review. */
object WeakWords {
    private val store = JsonStore("weak_words.json")
    private const val MISSES_FOR_REVIEW = 2
    private const val MAX = 100

    fun miss(c: Context, word: String, phrase: String) {
        val key = word.lowercase(Locale.FRENCH).replace('’', '\'')
        store.edit(c) { items ->
            val w = items.firstOrNull { it.optString("word") == key }
                ?: JSONObject().put("id", UUID.randomUUID().toString()).put("word", key).also { items += it }
            w.put("misses", w.optInt("misses") + 1).put("phrase", phrase).put("at", System.currentTimeMillis())
            if (items.size > MAX) items.minByOrNull { it.optLong("at") }?.let { old -> items.remove(old) }
        }
    }

    fun forReview(c: Context): List<JSONObject> =
        store.all(c).filter { it.optInt("misses") >= MISSES_FOR_REVIEW }.sortedByDescending { it.optLong("at") }.take(20)
}
