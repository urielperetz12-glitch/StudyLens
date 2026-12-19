package com.studylens.app

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    const val DEFAULT_MODEL = "claude-sonnet-5-5"
    private const val NAME = "studylens"
    private const val KEY_API = "api_key"
    private const val KEY_MODEL = "model"
    private const val KEY_ECO = "eco"

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun apiKey(ctx: Context): String = prefs(ctx).getString(KEY_API, "")?.trim() ?: ""

    fun model(ctx: Context): String {
        val m = prefs(ctx).getString(KEY_MODEL, null)?.trim()
        return if (m.isNullOrEmpty()) DEFAULT_MODEL else m
    }

    /** Economy mode: smaller screenshot (long side 1200 instead of 1568), ~45% fewer image tokens. */
    fun eco(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ECO, false)

    fun save(ctx: Context, apiKey: String, model: String, eco: Boolean) {
        prefs(ctx).edit()
            .putString(KEY_API, apiKey.trim())
            .putString(KEY_MODEL, model.trim().ifEmpty { DEFAULT_MODEL })
            .putBoolean(KEY_ECO, eco)
            .apply()
    }
}
