package com.voicetype.voicetype

import org.junit.Assert.*
import org.junit.Test
import java.util.UUID

class ShortcutEngineTest {
    @Test fun expansionPreservesSuffixAndCursor() {
        val result = ShortcutEngine.expand("Hello addr remainder", 11, " ", mapOf("addr" to "Street\nCity"))
        assertEquals("Hello Street\nCity remainder", result?.text)
        assertEquals("Hello Street\nCity ".length, result?.cursor)
    }

    @Test fun handlesUnicodeAndPunctuation() {
        val result = ShortcutEngine.expand("📝 你好;", "📝 你好;".length, " ;", mapOf("你好" to "ਸਤਿ ਸ੍ਰੀ ਅਕਾਲ"))
        assertEquals("📝 ਸਤਿ ਸ੍ਰੀ ਅਕਾਲ;", result?.text)
    }

    @Test fun doesNotReplacePartialWordOrWithoutDelimiter() {
        assertNull(ShortcutEngine.expand("xaddr ", 6, " ", mapOf("addr" to "Street")))
        assertNull(ShortcutEngine.expand("addr.", 5, " ", mapOf("addr" to "Street")))
    }

    @Test fun expandsOnlyOneShortcutPerEdit() {
        assertEquals("sig ", ShortcutEngine.expand(
            "addr ", 5, " ", mapOf("addr" to "sig", "sig" to "Signature"),
        )?.text)
        assertNull(ShortcutEngine.expand("sig ", 4, " ", mapOf("sig" to "sig")))
    }

    @Test fun handlesRepeatedShortcutsAndDigits() {
        val result = ShortcutEngine.expand("done sig2 ", 10, " ", mapOf("sig2" to "Second signature"))
        assertEquals("done Second signature ", result?.text)
    }

    @Test fun preservesEnabledStateAndUnicodeInBackups() {
        val entries = listOf(shortcut().copy(enabled = false, expansion = "第一行\nDeuxième ligne"))
        assertEquals(entries, ShortcutBackup.decode(ShortcutBackup.encode(entries)))
    }

    @Test fun rejectsUnsupportedBackupVersion() {
        assertThrows(IllegalArgumentException::class.java) {
            ShortcutBackup.decode("""{"version":2,"shortcuts":[]}""")
        }
    }

    @Test fun mergeKeepsNewerLocalEdits() {
        val older = shortcut()
        val newer = older.copy(expansion = "new", modifiedAt = 10)
        assertEquals(listOf(newer), ShortcutBackup.merge(listOf(newer), listOf(older), false, 20))
        assertEquals(listOf(newer), ShortcutBackup.merge(listOf(older), listOf(newer), false, 20))
    }

    @Test fun olderBackupsCannotResurrectDeletedShortcut() {
        val original = shortcut()
        val deleted = original.copy(expansion = "", enabled = false, deleted = true, modifiedAt = 6)
        assertEquals(listOf(deleted), ShortcutBackup.merge(listOf(deleted), listOf(original), false, 20))
    }

    @Test fun replacementRecordsDeletions() {
        val original = shortcut("addr")
        val replacement = shortcut("sig")
        val merged = ShortcutBackup.merge(listOf(original), listOf(replacement), true, 20)
        assertTrue(merged.single { it.id == original.id }.deleted)
        assertEquals(replacement, merged.single { it.id == replacement.id })
    }

    @Test fun duplicateNamesDoNotOverwriteEitherEntry() {
        assertThrows(IllegalArgumentException::class.java) {
            ShortcutBackup.merge(listOf(shortcut()), listOf(shortcut()), false, 20)
        }
    }

    @Test fun detectsConflictingVersionsWithIdenticalTimestamps() {
        val original = shortcut()
        assertThrows(IllegalStateException::class.java) {
            ShortcutBackup.merge(listOf(original), listOf(original.copy(expansion = "changed")), false, 20)
        }
    }

    private fun shortcut(name: String = "aaa") =
        Shortcut(UUID.randomUUID().toString(), name, "A shortcut", true, 1, 2)
}
