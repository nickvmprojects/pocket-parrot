package com.nickvm.pocketparrot

import android.content.Context

/** App-private settings. The API key lives only here (never logged, never backed up). */
object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("pocket_parrot", Context.MODE_PRIVATE)

    fun apiKey(c: Context): String = sp(c).getString("api_key", "").orEmpty().trim()
    fun setApiKey(c: Context, v: String) = sp(c).edit().putString("api_key", v.trim()).apply()

    fun textOnly(c: Context) = sp(c).getBoolean("text_only", false)
    fun setTextOnly(c: Context, v: Boolean) = sp(c).edit().putBoolean("text_only", v).apply()

    fun showTimings(c: Context) = sp(c).getBoolean("show_timings", false)
    fun setShowTimings(c: Context, v: Boolean) = sp(c).edit().putBoolean("show_timings", v).apply()

    fun bubbleRight(c: Context) = sp(c).getBoolean("bubble_right", true)
    fun bubbleY(c: Context) = sp(c).getInt("bubble_y", -1)
    fun saveBubble(c: Context, right: Boolean, y: Int) =
        sp(c).edit().putBoolean("bubble_right", right).putInt("bubble_y", y).apply()

    fun speechEngine(c: Context, lang: String): String = sp(c).getString("speech_engine_$lang", "").orEmpty()
    fun setSpeechEngine(c: Context, lang: String, v: String) =
        sp(c).edit().putString("speech_engine_$lang", v).apply()

    /**
     * Id of the active companion (see Crew). Remembered across restarts. Before v0.5 the bubble
     * had an input language instead; a saved "pt" maps to the Portuguese translator.
     */
    fun activeCompanion(c: Context): String =
        sp(c).getString("active_companion", null)
            ?: if (sp(c).getString("input_lang", "en") == "pt") "translator_pt" else "translator_en"
    fun setActiveCompanion(c: Context, id: String) = sp(c).edit().putString("active_companion", id).apply()

    fun registerListener(c: Context, l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        sp(c).registerOnSharedPreferenceChangeListener(l)
    fun unregisterListener(c: Context, l: android.content.SharedPreferences.OnSharedPreferenceChangeListener) =
        sp(c).unregisterOnSharedPreferenceChangeListener(l)

    fun wordHintCount(c: Context) = sp(c).getInt("word_hint_count", 0)
    fun setWordHintCount(c: Context, v: Int) = sp(c).edit().putInt("word_hint_count", v).apply()

    fun asked(c: Context, permission: String) = sp(c).getBoolean("asked_$permission", false)
    fun setAsked(c: Context, permission: String) = sp(c).edit().putBoolean("asked_$permission", true).apply()
}
