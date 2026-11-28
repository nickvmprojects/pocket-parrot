package com.nickvm.pocketparrot

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * Speaks Canadian French with Android TextToSpeech.
 * Requests transient audio focus WITH ducking, so music/video dips instead of pausing.
 */
class Speaker(context: Context, private val listener: Listener) {

    interface Listener {
        fun onSpeechStart()
        fun onSpeechDone()
    }

    private val app = context.applicationContext
    private val audioManager = app.getSystemService(AudioManager::class.java)
    private val main = Handler(Looper.getMainLooper())

    // Navigation-guidance usage is the classic "duck others while I talk" case.
    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    private val focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener { }
        .build()

    private var ready = false
    private var initError: String? = null
    private var pending: String? = null
    private var speaking = false

    val isSpeaking: Boolean get() = speaking || pending != null

    private val tts: TextToSpeech = TextToSpeech(app) { status -> onInit(status) }

    private fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            failInit("Text-to-speech failed to start")
            return
        }
        val r = tts.setLanguage(Locale.CANADA_FRENCH)
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            failInit("French (Canada) voice not installed")
            return
        }
        // Prefer an installed, offline fr-CA voice (faster start, works without data).
        runCatching {
            tts.voices
                ?.filter {
                    it.locale == Locale.CANADA_FRENCH && !it.isNetworkConnectionRequired &&
                        !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
                }
                ?.maxByOrNull { it.quality }
                ?.let { tts.setVoice(it) }
        }
        tts.setAudioAttributes(attributes)
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                main.post { listener.onSpeechStart() }
            }

            override fun onDone(utteranceId: String?) {
                main.post { finish() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { finish() }
            }

            override fun onStop(utteranceId: String?, interrupted: Boolean) {
                main.post { finish() }
            }
        })
        ready = true
        pending?.let {
            pending = null
            speak(it)
        }
    }

    private fun failInit(message: String) {
        initError = message
        if (pending != null) {
            pending = null
            listener.onSpeechDone()
        }
    }

    /** Returns an error message, or null if speech started (or is queued until TTS is ready). */
    fun speak(text: String): String? {
        initError?.let { return it }
        if (!ready) {
            pending = text
            return null
        }
        val granted = audioManager.requestAudioFocus(focusRequest)
        if (granted == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
            return "Audio is busy (couldn't get audio focus)"
        }
        speaking = true
        val r = tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle(), "pp-" + SystemClock.uptimeMillis())
        if (r != TextToSpeech.SUCCESS) {
            finish()
            return "Couldn't speak the French text"
        }
        return null
    }

    fun stop() {
        pending = null
        if (speaking) tts.stop()
        finish()
    }

    private fun finish() {
        if (!speaking) return
        speaking = false
        audioManager.abandonAudioFocusRequest(focusRequest)
        listener.onSpeechDone()
    }

    fun shutdown() {
        stop()
        tts.shutdown()
    }
}
