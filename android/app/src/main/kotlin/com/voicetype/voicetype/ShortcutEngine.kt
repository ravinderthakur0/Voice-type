package com.voicetype.voicetype

import android.content.Context
import org.json.JSONObject

/** Explicitly configured local shortcuts; no typed text is stored. */
internal class ShortcutEngine(context: Context) {
    private val prefs = context.getSharedPreferences("voicetype_shortcuts", Context.MODE_PRIVATE)
    data class Expansion(val text: String, val cursor: Int)

    fun entries(): Map<String, String> {
        val json = JSONObject(prefs.getString("entries", "{}") ?: "{}")
        return json.keys().asSequence().associateWith { json.getString(it) }
    }

    fun save(entries: Map<String, String>) {
        require(entries.keys.all { it.isNotBlank() && it.none(Char::isWhitespace) })
        prefs.edit().putString("entries", JSONObject(entries).toString()).apply()
    }

    fun expand(text: String, cursor: Int): Expansion? {
        if (cursor !in 1..text.length || text[cursor - 1] != ' ') return null
        val end = cursor - 1
        var start = end
        while (start > 0 && !text[start - 1].isWhitespace()) start--
        if (start == end) return null
        val replacement = entries()[text.substring(start, end)] ?: return null
        return Expansion(text.replaceRange(start, end, replacement), start + replacement.length + 1)
    }
}
