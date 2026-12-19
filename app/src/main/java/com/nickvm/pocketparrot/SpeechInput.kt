package com.nickvm.pocketparrot

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Wraps Android's SpeechRecognizer for tap-to-start / tap-to-stop input (v0.7: keeps listening).
 * Must be used from the main thread (all callbacks arrive there too).
 *
 * Android's recognizer always ends a session on a pause, so a listening session is a chain of
 * recognizer runs: each time one ends on its own, its text is kept and a new one starts, until
 * the user taps again. Safety net: after [NOT_HEARING_MS] without hearing anything the host is
 * told (it shows a "can't hear you" look); after [GIVE_UP_MS] the session ends on its own: with
 * what it heard, or quietly if it heard nothing.
 *
 * Tries engines in order: on-device en-CA → Google (online allowed) en-CA → Google en-US.
 * If an engine reports a language error (12/13/14) it moves to the next one and remembers
 * the one that works, so later taps go straight to it.
 */
class SpeechInput(private val context: Context, private val callback: Callback) {

    interface Callback {
        fun onListeningReady()
        /** Final recognized text. [endedEarly] = the session ended on its own (silence), not by a tap. */
        fun onFinalText(text: String, endedEarly: Boolean)
        fun onSpeechError(code: Int, message: String)
        /** false after a few seconds without hearing anything; true again once it hears something. */
        fun onHearing(hearing: Boolean) {}
        /** The session gave up after a long silence without hearing anything at all. */
        fun onNothingHeard() {}
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private data class Engine(val onDevice: Boolean, val language: String, val preferOffline: Boolean, val label: String)

    private val onDeviceAvailable = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

    /** Engines to try, in order, for an input language ("en" or "pt"). */
    private fun enginesFor(lang: String): List<Engine> {
        val tags = when (lang) {
            "pt" -> listOf("pt-BR")
            "fr" -> listOf("fr-CA", "fr-FR") // v0.11: the French instructor (he answers in French)
            else -> listOf("en-CA", "en-US")
        }
        return listOfNotNull(
            if (onDeviceAvailable) Engine(true, tags[0], true, "on-device ${tags[0]}") else null,
        ) + tags.map { Engine(false, it, false, "Google $it") }
    }

    private var lang = "en"
    private var engines: List<Engine> = enginesFor(lang)
    private var engineIndex = 0
    private val engine get() = engines[engineIndex]

    private var session = false          // a listening session is running (until tap or give-up)
    private var recognizerActive = false // a recognizer run is in progress
    private var stopRequested = false
    private var readyReported = false
    private val segments = mutableListOf<String>()
    private var lastPartial = ""
    private var lastHeardAt = 0L
    private var hearing = true
    private var errorRetries = 0

    val engineName: String get() = engine.label

    /** v0.12: end at the first pause after some speech (the translators' "Try it"), not only on a tap. */
    private var stopOnPause = false

    /** Start listening in [language] ("en", "pt" or "fr"). */
    fun start(language: String, oneShot: Boolean = false) {
        cancel()
        stopOnPause = oneShot
        lang = language
        engines = enginesFor(language)
        engineIndex = engines.indexOfFirst { it.label == Prefs.speechEngine(context, language) }.coerceAtLeast(0)
        segments.clear()
        session = true
        stopRequested = false
        readyReported = false
        errorRetries = 0
        hearing = true
        lastHeardAt = SystemClock.elapsedRealtime()
        main.postDelayed(tick, TICK_MS)
        startRecognizer()
    }

    private fun startRecognizer() {
        if (!session) return
        lastPartial = ""
        destroyRecognizer()
        if (!engine.onDevice && !SpeechRecognizer.isRecognitionAvailable(context)) {
            endSession()
            callback.onSpeechError(-1, "No speech recognizer found on this phone")
            return
        }
        val r = if (engine.onDevice) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
        recognizer = r
        recognizerActive = true
        r.setRecognitionListener(listener)
        r.startListening(buildIntent())
    }

    /** Second tap: stop capturing audio and deliver everything heard in this session. */
    fun stop() {
        if (!session) return
        stopRequested = true
        if (recognizerActive) recognizer?.stopListening() else finish(endedEarly = false)
    }

    fun cancel() {
        endSession()
        recognizer?.cancel()
        destroyRecognizer()
    }

    private fun endSession() {
        session = false
        recognizerActive = false
        main.removeCallbacks(tick)
        main.removeCallbacks(restart)
    }

    /** Destroys the current recognizer after this callback returns (never a newer one). */
    private fun destroyLater() {
        val r = recognizer ?: return
        recognizer = null
        main.post { r.destroy() }
    }

    private fun destroyRecognizer() {
        recognizer?.destroy()
        recognizer = null
    }

    private fun collected(): String =
        (segments + lastPartial).map { it.trim() }.filter { it.isNotEmpty() }.joinToString(" ")

    /** Ends the session and delivers the joined text (or "didn't catch that"). */
    private fun finish(endedEarly: Boolean) {
        if (!session) return
        val text = collected()
        endSession()
        destroyLater()
        if (text.isEmpty()) {
            callback.onSpeechError(SpeechRecognizer.ERROR_NO_MATCH, describe(SpeechRecognizer.ERROR_NO_MATCH))
        } else {
            callback.onFinalText(text, endedEarly)
        }
    }

    /** One recognizer run ended: keep its text, then start the next run (unless the user tapped). */
    private fun segmentDone(text: String) {
        if (text.isNotBlank()) segments += text.trim()
        lastPartial = ""
        recognizerActive = false
        if (stopRequested || (stopOnPause && collected().isNotEmpty())) {
            finish(endedEarly = false)
        } else {
            main.removeCallbacks(restart)
            main.postDelayed(restart, RESTART_DELAY_MS)
        }
    }

    private val restart = Runnable { if (session && !stopRequested) startRecognizer() }

    private fun heard() {
        lastHeardAt = SystemClock.elapsedRealtime()
        errorRetries = 0
        if (!hearing) {
            hearing = true
            callback.onHearing(true)
        }
    }

    /** Silence watch: "can't hear you" after 3 s, give up after 15 s. */
    private val tick = object : Runnable {
        override fun run() {
            if (!session || stopRequested) return
            val silent = SystemClock.elapsedRealtime() - lastHeardAt
            if (silent >= GIVE_UP_MS) {
                if (collected().isNotEmpty()) {
                    recognizer?.cancel()
                    finish(endedEarly = true)
                } else {
                    cancel()
                    callback.onNothingHeard()
                }
                return
            }
            if (silent >= NOT_HEARING_MS && hearing) {
                hearing = false
                callback.onHearing(false)
            }
            main.postDelayed(this, TICK_MS)
        }
    }

    private fun buildIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, engine.language)
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, engine.preferOffline)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        // Ask for long silences; most recognizers ignore these, which is why runs are chained.
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 15_000L)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 15_000L)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 30_000L)
    }

    private fun firstResult(b: Bundle?): String =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (!readyReported) {
                readyReported = true
                callback.onListeningReady()
            }
        }

        override fun onBeginningOfSpeech() { if (session) heard() }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (!recognizerActive) return
            val t = firstResult(partialResults)
            if (t.isNotEmpty() && t != lastPartial) {
                lastPartial = t
                heard()
            }
        }

        override fun onResults(results: Bundle?) {
            if (!recognizerActive) return
            segmentDone(firstResult(results).ifEmpty { lastPartial })
        }

        override fun onError(error: Int) {
            if (!recognizerActive) return
            recognizerActive = false
            // This engine lacks the language: switch to the next engine and remember it.
            if (error in LANGUAGE_ERRORS && collected().isEmpty() && engineIndex < engines.size - 1) {
                engineIndex++
                Prefs.setSpeechEngine(context, lang, engine.label)
                if (!stopRequested) {
                    main.post { startRecognizer() } // keep listening on the next engine
                } else {
                    endSession()
                    destroyLater()
                    callback.onSpeechError(error, "Switched speech engine to ${engine.label}. Tap and try again.")
                }
                return
            }
            // A pause with nothing new (no speech / no match): keep what we have and listen on.
            if (error == SpeechRecognizer.ERROR_SPEECH_TIMEOUT || error == SpeechRecognizer.ERROR_NO_MATCH) {
                segmentDone(lastPartial)
                return
            }
            // Busy/client hiccups between runs: retry a few times before giving up.
            if (!stopRequested && errorRetries < 3 &&
                (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY || error == SpeechRecognizer.ERROR_CLIENT)
            ) {
                errorRetries++
                if (lastPartial.isNotBlank()) segments += lastPartial.trim()
                lastPartial = ""
                main.removeCallbacks(restart)
                main.postDelayed(restart, 300)
                return
            }
            if (collected().isNotEmpty()) {
                finish(endedEarly = !stopRequested) // keep what we heard rather than losing it
            } else {
                endSession()
                destroyLater()
                callback.onSpeechError(error, describe(error) + " [${engine.label}]")
            }
        }
    }

    companion object {
        const val NOT_HEARING_MS = 3_000L
        const val GIVE_UP_MS = 15_000L
        private const val TICK_MS = 500L
        private const val RESTART_DELAY_MS = 80L
        // 12 = LANGUAGE_NOT_SUPPORTED, 13 = LANGUAGE_UNAVAILABLE, 14 = CANNOT_CHECK_SUPPORT
        private val LANGUAGE_ERRORS = setOf(12, 13, 14)

        fun describe(code: Int): String = "Speech error $code: " + when (code) {
            1 -> "network timeout"
            2 -> "network error"
            3 -> "mic busy or unavailable (another app may be using it)"
            4 -> "recognition server error"
            5 -> "recognizer client error"
            6 -> "no speech heard"
            7 -> "didn't catch that"
            8 -> "recognizer busy (mic may be in use)"
            9 -> "no microphone permission (background mic blocked?)"
            10 -> "too many requests"
            11 -> "recognizer disconnected"
            12 -> "English (Canada) not supported"
            13 -> "English (Canada) speech pack not downloaded"
            else -> "unknown"
        }
    }
}
