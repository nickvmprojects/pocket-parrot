package com.nickvm.pocketparrot

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.util.Locale

/**
 * Speaks Canadian French.
 *
 * Android 17 only lets apps with a "while-in-use" foreground service play audio in the background.
 * The TTS engine (Google's app) has no such service, so if it plays the sound itself, you hear nothing.
 * We therefore have it render the speech to a WAV file and play that file from OUR process
 * (MediaPlayer), which runs inside our mediaPlayback foreground service.
 *
 * We take transient audio focus WITH ducking, so music/video dips instead of pausing.
 */
class Speaker(context: Context, private val listener: Listener) {

    interface Listener {
        fun onSpeechStart()
        fun onSpeechDone()
        fun onSpeechFailed(message: String) {}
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
    private var currentId: String? = null
    private var player: MediaPlayer? = null
    private val wavFile = File(app.cacheDir, "pocket-parrot-say.wav")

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
        // Prefer an installed, offline fr-CA voice (faster, works without data).
        runCatching {
            tts.voices
                ?.filter {
                    it.locale == Locale.CANADA_FRENCH && !it.isNetworkConnectionRequired &&
                        !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
                }
                ?.maxByOrNull { it.quality }
                ?.let { tts.setVoice(it) }
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {}

            override fun onDone(utteranceId: String?) {
                main.post { if (!rendered(utteranceId, true) && utteranceId == currentId) play() }
            }

            @Deprecated("Deprecated in Java")
            override fun onError(utteranceId: String?) {
                main.post { if (!rendered(utteranceId, false) && utteranceId == currentId) fail("Couldn't create the French audio") }
            }

            override fun onError(utteranceId: String?, errorCode: Int) {
                main.post { if (!rendered(utteranceId, false) && utteranceId == currentId) fail("Couldn't create the French audio (TTS error $errorCode)") }
            }
        })
        ready = true
        pending?.let {
            pending = null
            speak(it)?.let { err -> listener.onSpeechFailed(err) }
        }
    }

    /**
     * v0.11: the French instructor's listening drills use a France French voice (the TCF's recordings
     * are closer to standard European French); everything else stays Canadian. Falls back to fr-CA
     * if no fr-FR voice is installed.
     */
    private var voiceFrance = false

    private fun useVoice(france: Boolean) {
        if (france == voiceFrance) return
        val locale = if (france) Locale.FRANCE else Locale.CANADA_FRENCH
        val r = tts.setLanguage(locale)
        if (france && (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED)) {
            tts.setLanguage(Locale.CANADA_FRENCH)
            return
        }
        voiceFrance = france
        runCatching {
            tts.voices
                ?.filter {
                    it.locale == locale && !it.isNetworkConnectionRequired &&
                        !it.features.contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
                }
                ?.maxByOrNull { it.quality }
                ?.let { tts.setVoice(it) }
        }
    }

    private fun failInit(message: String) {
        initError = message
        if (pending != null) {
            pending = null
            listener.onSpeechFailed(message)
            listener.onSpeechDone()
        }
    }

    /** Returns an error message, or null if speech is on its way (or queued until TTS is ready). */
    fun speak(text: String, france: Boolean = false, rate: Float = 1f): String? {
        initError?.let { return it }
        if (!ready) {
            pending = text
            return null
        }
        useVoice(france)
        tts.setSpeechRate(rate)
        stopPlayback()
        val granted = audioManager.requestAudioFocus(focusRequest)
        if (granted == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
            return "Audio is busy (couldn't get audio focus)"
        }
        speaking = true
        val id = "pp-" + SystemClock.uptimeMillis()
        currentId = id
        wavFile.delete()
        val r = tts.synthesizeToFile(text, Bundle(), wavFile, id)
        if (r != TextToSpeech.SUCCESS) {
            currentId = null
            finish()
            return "Couldn't create the French audio"
        }
        return null
    }

    // ---- v0.12

    private var renderId: String? = null
    private var renderDone: ((ByteArray?) -> Unit)? = null
    private val renderFile = File(app.cacheDir, "pocket-parrot-test.wav")

    /** Creates the audio for [text] without playing it (the Azure test in Settings). Null = failed. */
    fun render(text: String, done: (ByteArray?) -> Unit) {
        if (!ready || renderDone != null) return done(null)
        val id = "render-" + SystemClock.uptimeMillis()
        renderId = id
        renderDone = done
        renderFile.delete()
        if (tts.synthesizeToFile(text, Bundle(), renderFile, id) != TextToSpeech.SUCCESS) rendered(id, false)
    }

    private fun rendered(id: String?, ok: Boolean): Boolean {
        if (id == null || id != renderId) return false
        val cb = renderDone
        renderId = null
        renderDone = null
        val bytes = if (ok) runCatching { renderFile.readBytes() }.getOrNull() else null
        renderFile.delete()
        cb?.invoke(bytes)
        return true
    }

    /** Plays a recording held in memory ("Hear me"). Same callbacks and focus as [speak]. */
    fun playRecording(wav: ByteArray): String? {
        stop()
        if (audioManager.requestAudioFocus(focusRequest) == AudioManager.AUDIOFOCUS_REQUEST_FAILED) {
            return "Audio is busy (couldn't get audio focus)"
        }
        speaking = true
        play(object : MediaDataSource() {
            override fun getSize() = wav.size.toLong()
            override fun close() {}
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
                if (position >= wav.size) return -1
                val n = minOf(size, wav.size - position.toInt())
                System.arraycopy(wav, position.toInt(), buffer, offset, n)
                return n
            }
        })
        return null
    }

    private fun play(recording: MediaDataSource? = null) {
        if (!speaking) return
        val mp = MediaPlayer()
        player = mp
        try {
            mp.setAudioAttributes(attributes)
            if (recording != null) mp.setDataSource(recording) else mp.setDataSource(wavFile.path)
            mp.setOnPreparedListener {
                if (player === it) {
                    it.start()
                    listener.onSpeechStart()
                }
            }
            mp.setOnCompletionListener { if (player === it) finish() }
            mp.setOnErrorListener { p, what, extra ->
                if (player === p) fail("Audio playback error ($what/$extra)")
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            fail("Audio playback error (${e.javaClass.simpleName})")
        }
    }

    private fun fail(message: String) {
        finish()
        listener.onSpeechFailed(message)
    }

    private fun stopPlayback() {
        player?.let { runCatching { it.stop() }; it.release() }
        player = null
    }

    fun stop() {
        pending = null
        if (currentId != null) runCatching { tts.stop() }
        currentId = null
        finish()
    }

    private fun finish() {
        stopPlayback()
        currentId = null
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
