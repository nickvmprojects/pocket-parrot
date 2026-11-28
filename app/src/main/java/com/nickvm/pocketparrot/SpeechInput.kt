package com.nickvm.pocketparrot

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer

/**
 * Wraps Android's SpeechRecognizer for tap-to-start / tap-to-stop English input.
 * Must be used from the main thread (all callbacks arrive there too).
 *
 * Prefers the on-device recognizer. If the on-device engine reports that English (Canada)
 * isn't available, it silently falls back to the standard Google recognizer.
 */
class SpeechInput(private val context: Context, private val callback: Callback) {

    interface Callback {
        fun onListeningReady()
        /** Final English text. [endedEarly] = the recognizer stopped on its own before the second tap. */
        fun onFinalText(text: String, endedEarly: Boolean)
        fun onSpeechError(code: Int, message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var useOnDevice = SpeechRecognizer.isOnDeviceRecognitionAvailable(context)
    private var active = false
    private var stopRequested = false
    private var lastPartial = ""

    val engineName: String get() = if (useOnDevice) "on-device" else "Google"

    fun start() {
        lastPartial = ""
        stopRequested = false
        destroyRecognizer()
        if (!useOnDevice && !SpeechRecognizer.isRecognitionAvailable(context)) {
            callback.onSpeechError(-1, "No speech recognizer found on this phone")
            return
        }
        val r = if (useOnDevice) {
            SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
        } else {
            SpeechRecognizer.createSpeechRecognizer(context)
        }
        recognizer = r
        active = true
        r.setRecognitionListener(listener)
        r.startListening(buildIntent())
    }

    /** Second tap: stop capturing audio and deliver the result. */
    fun stop() {
        if (!active) return
        stopRequested = true
        recognizer?.stopListening()
    }

    fun cancel() {
        active = false
        recognizer?.cancel()
        destroyRecognizer()
    }

    private fun destroyRecognizer() {
        recognizer?.destroy()
        recognizer = null
    }

    private fun buildIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-CA")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
        // Ask for very long silences so the user decides when to stop (tap again).
        // Recognizers may ignore these; partial results are kept as a safety net.
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 15_000L)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 15_000L)
        putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_MINIMUM_LENGTH_MILLIS, 30_000L)
    }

    private fun firstResult(b: Bundle?): String =
        b?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.trim().orEmpty()

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            callback.onListeningReady()
        }

        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            val t = firstResult(partialResults)
            if (t.isNotEmpty()) lastPartial = t
        }

        override fun onResults(results: Bundle?) {
            if (!active) return
            active = false
            val text = firstResult(results).ifEmpty { lastPartial }
            main.post { destroyRecognizer() }
            if (text.isEmpty()) {
                callback.onSpeechError(SpeechRecognizer.ERROR_NO_MATCH, describe(SpeechRecognizer.ERROR_NO_MATCH))
            } else {
                callback.onFinalText(text, endedEarly = !stopRequested)
            }
        }

        override fun onError(error: Int) {
            if (!active) return
            // On-device engine without the English (Canada) pack: switch to the standard recognizer once.
            if (useOnDevice && error in LANGUAGE_ERRORS && lastPartial.isEmpty() && !stopRequested) {
                useOnDevice = false
                active = false
                main.post { start() }
                return
            }
            active = false
            main.post { destroyRecognizer() }
            if (lastPartial.isNotEmpty()) {
                // Keep what we heard rather than losing it.
                callback.onFinalText(lastPartial, endedEarly = !stopRequested)
            } else {
                callback.onSpeechError(error, describe(error))
            }
        }
    }

    companion object {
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
