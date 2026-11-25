package com.harvey.pcruntimeparaandroid.data.chat

import android.content.Context
import java.util.UUID

/**
 * Genera y persiste un identificador anónimo estable por instalación para el
 * chat general, usando el mismo prefijo `Anon-` que GamesPC.
 */
class AnonymousIdManager(private val context: Context) {

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    fun getAnonymousId(): String {
        val existing = prefs.getString(KEY_UNIQUE_ID, null)
        if (!existing.isNullOrBlank()) return existing
        val created = UUID.randomUUID().toString()
        prefs.edit().putString(KEY_UNIQUE_ID, created).apply()
        return created
    }

    fun getAnonymousName(): String = "Anon-" + getAnonymousId().take(5)

    companion object {
        private const val PREFS_NAME = "AppPrefs"
        private const val KEY_UNIQUE_ID = "unique_id"
    }
}
