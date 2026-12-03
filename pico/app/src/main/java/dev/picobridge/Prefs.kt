package dev.picobridge

import android.content.Context

object Prefs {
    private fun sp(c: Context) = c.getSharedPreferences("pico_bridge", Context.MODE_PRIVATE)

    fun relayUrl(c: Context): String = sp(c).getString("relay", "") ?: ""
    fun setRelayUrl(c: Context, v: String) = sp(c).edit().putString("relay", v.trim()).apply()

    /** "Turn off" in the notification: stays off (also across reboots) until switched on in the app. */
    fun enabled(c: Context): Boolean = sp(c).getBoolean("enabled", true)
    fun setEnabled(c: Context, v: Boolean) = sp(c).edit().putBoolean("enabled", v).apply()
}
