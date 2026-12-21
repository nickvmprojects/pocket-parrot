package com.nickvm.pocketparrot

import android.content.Context

/** v0.13: the auto-clicker's settings (remembered). 0 = no limit. */
object ClickerStore {
    private fun sp(c: Context) = c.getSharedPreferences("clicker", Context.MODE_PRIVATE)

    const val MIN_INTERVAL = 200
    const val MAX_INTERVAL = 60_000

    fun intervalMs(c: Context) = sp(c).getInt("interval_ms", 1_000).coerceIn(MIN_INTERVAL, MAX_INTERVAL)
    fun setIntervalMs(c: Context, v: Int) =
        sp(c).edit().putInt("interval_ms", v.coerceIn(MIN_INTERVAL, MAX_INTERVAL)).apply()

    fun maxClicks(c: Context) = sp(c).getInt("max_clicks", 0).coerceIn(0, 9_999)
    fun setMaxClicks(c: Context, v: Int) = sp(c).edit().putInt("max_clicks", v.coerceIn(0, 9_999)).apply()

    fun maxMinutes(c: Context) = sp(c).getInt("max_minutes", 5).coerceIn(0, 240)
    fun setMaxMinutes(c: Context, v: Int) = sp(c).edit().putInt("max_minutes", v.coerceIn(0, 240)).apply()

    fun vary(c: Context) = sp(c).getBoolean("vary", false)
    fun setVary(c: Context, v: Boolean) = sp(c).edit().putBoolean("vary", v).apply()
}
