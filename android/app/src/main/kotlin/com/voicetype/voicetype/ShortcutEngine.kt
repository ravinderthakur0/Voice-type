package com.voicetype.voicetype

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class Shortcut(
    val id: String,
    val abbreviation: String,
    val expansion: String,
    val enabled: Boolean,
    val createdAt: Long,
    val modifiedAt: Long,
    val deleted: Boolean = false,
) {
    fun json() = JSONObject()
        .put("id", id)
        .put("abbreviation", abbreviation)
        .put("expansion", expansion)
        .put("enabled", enabled)
        .put("createdAt", createdAt)
        .put("modifiedAt", modifiedAt)
        .put("deleted", deleted)

    companion object {
        fun parse(json: JSONObject): Shortcut {
            val id = json.get("id") as? String ?: error("Invalid shortcut ID.")
            require(UUID.fromString(id).toString() == id) { "Invalid shortcut ID." }
            val abbreviation = json.get("abbreviation") as? String ?: error("Invalid abbreviation.")
            val expansion = json.get("expansion") as? String ?: error("Invalid expansion.")
            val enabled = json.get("enabled") as? Boolean ?: error("Invalid enabled status.")
            val createdAt = timestamp(json.get("createdAt"))
            val modifiedAt = timestamp(json.get("modifiedAt"))
            val deleted = json.get("deleted") as? Boolean ?: error("Invalid deletion status.")
            require(modifiedAt >= createdAt) { "Invalid shortcut timestamps." }
            validateShortcut(abbreviation, expansion, deleted)
            return Shortcut(id, abbreviation, expansion, enabled, createdAt, modifiedAt, deleted)
        }

        private fun timestamp(value: Any): Long {
            require(value is Int || value is Long) { "Invalid shortcut timestamp." }
            return (value as Number).toLong().also {
                require(it in 0..253402300799999L) { "Invalid shortcut timestamp." }
            }
        }
    }
}

private fun validateShortcut(abbreviation: String, expansion: String, deleted: Boolean = false) {
    require(abbreviation.length <= 80 && abbreviation.isNotBlank() &&
        abbreviation.none { it.isWhitespace() || it.isISOControl() }) {
        "Use 1–80 characters without spaces for the abbreviation."
    }
    require(expansion.length <= 32_000 && (deleted || expansion.isNotBlank())) {
        "Enter expansion text of up to 32,000 characters."
    }
}

internal object ShortcutBackup {
    const val MAX_BYTES = 8_000_000

    fun encode(entries: Collection<Shortcut>): String =
        JSONObject().put("version", 1).put("shortcuts", JSONArray(entries.map(Shortcut::json))).toString()

    fun decode(text: String): List<Shortcut> {
        val json = JSONObject(text)
        require(json.opt("version") == 1) { "Unsupported shortcut backup version." }
        val items = json.getJSONArray("shortcuts")
        val entries = List(items.length()) { Shortcut.parse(items.getJSONObject(it)) }
        require(entries.map { it.id }.toSet().size == entries.size) { "Backup contains duplicate IDs." }
        validateNames(entries)
        return entries
    }

    fun validateNames(entries: Collection<Shortcut>) {
        val names = mutableSetOf<String>()
        for (entry in entries) {
            require(entry.deleted || names.add(entry.abbreviation)) {
                "Duplicate abbreviation: ${entry.abbreviation}. Rename one shortcut and try again."
            }
        }
    }

    fun merge(current: List<Shortcut>, imported: List<Shortcut>, replace: Boolean, now: Long): List<Shortcut> {
        val result = current.associateBy { it.id }.toMutableMap()
        if (replace) {
            val ids = imported.mapTo(mutableSetOf()) { it.id }
            for (entry in current) {
                if (entry.id !in ids && !entry.deleted) result[entry.id] = entry.tombstone(now)
            }
        }
        for (entry in imported) {
            val local = result[entry.id]
            result[entry.id] = when {
                local == null || local == entry -> entry
                replace -> entry.copy(modifiedAt = maxOf(now, local.modifiedAt + 1, entry.modifiedAt))
                local.modifiedAt < entry.modifiedAt -> entry
                local.modifiedAt > entry.modifiedAt -> local
                local.deleted -> local
                entry.deleted -> entry
                else -> error("Backup has a different version of ${entry.abbreviation} with the same timestamp. Edit the local shortcut or use Replace all.")
            }
        }
        return result.values.toList().also(::validateNames)
    }
}

private fun Shortcut.tombstone(now: Long) =
    copy(expansion = "", enabled = false, modifiedAt = maxOf(now, modifiedAt + 1), deleted = true)

internal class ShortcutEngine private constructor(context: Context) {
    companion object {
        private var instance: ShortcutEngine? = null

        @Synchronized
        fun get(context: Context): ShortcutEngine =
            instance ?: ShortcutEngine(context.applicationContext).also { instance = it }

        fun expand(text: String, cursor: Int, delimiters: String, replacements: Map<String, String>): Expansion? {
            if (cursor !in 2..text.length || text[cursor - 1] !in delimiters) return null
            val end = cursor - 1
            var start = end
            while (start > 0 && !text[start - 1].isWhitespace() && text[start - 1] !in delimiters) start--
            val replacement = replacements[text.substring(start, end)] ?: return null
            val updated = text.replaceRange(start, end, replacement)
            if (updated == text) return null
            return Expansion(updated, start + replacement.length + 1)
        }
    }

    data class Expansion(val text: String, val cursor: Int)
    private val prefs = context.getSharedPreferences("voicetype_shortcuts", Context.MODE_PRIVATE)
    private var entries = load()
    private var replacements = activeReplacements(entries)
    val enabled get() = prefs.getBoolean("enabled", false)
    val delimiters: String get() = prefs.getString("delimiters", " \n") ?: " \n"

    private fun load(): List<Shortcut> {
        prefs.getString("backup", null)?.let { return ShortcutBackup.decode(it) }
        val legacy = JSONObject(prefs.getString("entries", "{}") ?: "{}")
        val migrated = legacy.keys().asSequence().map {
            Shortcut(UUID.randomUUID().toString(), it, legacy.getString(it), true, 0, 0)
        }.toList()
        if (migrated.isNotEmpty()) {
            check(prefs.edit().putString("backup", ShortcutBackup.encode(migrated)).remove("entries").commit())
        }
        return migrated
    }

    fun export(): String = ShortcutBackup.encode(entries)

    fun updateSettings(enabled: Boolean, delimiters: String) {
        require(delimiters.length in 1..16 && delimiters.none(Char::isLetterOrDigit)) {
            "Choose 1–16 delimiter characters, such as spaces or punctuation."
        }
        prefs.edit().putBoolean("enabled", enabled).putString("delimiters", delimiters).apply()
    }

    fun save(id: String?, abbreviation: String, expansion: String, enabled: Boolean) {
        validateShortcut(abbreviation, expansion)
        val existing = entries.firstOrNull { it.id == id && !it.deleted }
        require(id == null || existing != null) { "This shortcut no longer exists." }
        val now = System.currentTimeMillis()
        val entry = Shortcut(id ?: UUID.randomUUID().toString(), abbreviation, expansion, enabled,
            existing?.createdAt ?: now, maxOf(now, (existing?.modifiedAt ?: 0) + 1))
        persist(entries.filterNot { it.id == entry.id } + entry)
    }

    fun delete(id: String) {
        persist(entries.map { if (it.id == id && !it.deleted) it.tombstone(System.currentTimeMillis()) else it })
    }

    fun import(text: String, replace: Boolean) {
        require(text.toByteArray().size <= ShortcutBackup.MAX_BYTES) { "Shortcut backup is too large." }
        persist(ShortcutBackup.merge(entries, ShortcutBackup.decode(text), replace, System.currentTimeMillis()))
    }

    fun expand(text: String, cursor: Int): Expansion? =
        if (enabled) expand(text, cursor, delimiters, replacements) else null

    private fun persist(updated: List<Shortcut>) {
        ShortcutBackup.validateNames(updated)
        val backup = ShortcutBackup.encode(updated)
        require(backup.toByteArray().size <= ShortcutBackup.MAX_BYTES) { "Shortcut storage is full." }
        check(prefs.edit().putString("backup", backup).commit()) { "Could not save shortcuts." }
        entries = updated
        replacements = activeReplacements(updated)
    }

    private fun activeReplacements(entries: List<Shortcut>) =
        entries.filter { !it.deleted && it.enabled }.associate { it.abbreviation to it.expansion }
}
