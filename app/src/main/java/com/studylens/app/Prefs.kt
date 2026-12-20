package com.studylens.app

import android.content.Context
import android.content.SharedPreferences

object Prefs {
    const val DEFAULT_MODEL = "claude-sonnet-5-5"
    private const val NAME = "studylens"
    private const val KEY_API = "api_key"
    private const val KEY_MODEL = "model"
    private const val KEY_ECO = "eco"
    private const val KEY_HISTORY = "history"
    private const val KEY_RESULT = "last_result"

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    fun apiKey(ctx: Context): String = sanitizeKey(prefs(ctx).getString(KEY_API, "") ?: "")

    /**
     * Pulls a clean key out of whatever was pasted. Header values can't contain
     * newlines, so if the user pasted a whole curl example or a key with a stray
     * line break, we extract the sk-ant-... token and drop everything around it.
     */
    fun sanitizeKey(raw: String): String {
        val idx = raw.indexOf("sk-ant-")
        if (idx >= 0) {
            return raw.substring(idx).takeWhile { !it.isWhitespace() && it != '"' && it != '\'' }
        }
        return raw.filterNot { it.isWhitespace() }
    }

    fun model(ctx: Context): String {
        val m = prefs(ctx).getString(KEY_MODEL, null)?.trim()
        return if (m.isNullOrEmpty()) DEFAULT_MODEL else m
    }

    /** Economy mode: smaller screenshot (long side 1200 instead of 1568), ~45% fewer image tokens. */
    fun eco(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_ECO, false)

    // The answers survive closing the app, so the user can reopen them without a new API call.
    fun loadHistory(ctx: Context): String = prefs(ctx).getString(KEY_HISTORY, "") ?: ""

    fun saveHistory(ctx: Context, history: String) {
        prefs(ctx).edit().putString(KEY_HISTORY, history).apply()
    }

    fun lastResult(ctx: Context): String = prefs(ctx).getString(KEY_RESULT, "") ?: ""

    fun saveResult(ctx: Context, text: String) {
        prefs(ctx).edit().putString(KEY_RESULT, text).apply()
    }

    fun clearSaved(ctx: Context) {
        prefs(ctx).edit().remove(KEY_HISTORY).remove(KEY_RESULT).apply()
    }

    fun save(ctx: Context, apiKey: String, model: String, eco: Boolean) {
        prefs(ctx).edit()
            .putString(KEY_API, sanitizeKey(apiKey))
            .putString(KEY_MODEL, model.trim().ifEmpty { DEFAULT_MODEL })
            .putBoolean(KEY_ECO, eco)
            .apply()
    }
}
