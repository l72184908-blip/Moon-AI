package com.moon.ai

import android.content.Context

/** Tiny settings store: remembers which model file is active. */
object Prefs {
    private const val NAME = "moon_ai"
    private const val KEY_ACTIVE_MODEL = "active_model_name"

    // Key used by the old in-app-download versions. Cortex has no
    // download and no token, so any leftover value is wiped on launch.
    private const val LEGACY_TOKEN_KEY = "hf_token"

    fun getActiveModelName(context: Context): String? =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_MODEL, null)

    fun saveActiveModelName(context: Context, name: String) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_ACTIVE_MODEL, name)
            .apply()
    }

    fun clearActiveModelName(context: Context) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .remove(KEY_ACTIVE_MODEL)
            .apply()
    }

    fun clearLegacyToken(context: Context) {
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE).edit()
            .remove(LEGACY_TOKEN_KEY)
            .apply()
    }
}
