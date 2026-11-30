package com.voicetype.voicetype

import android.accessibilityservice.AccessibilityService
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Lets VoiceType type transcribed text into the text box of whatever app the
 * user was in (e.g. WhatsApp), like Whisperflow pastes on desktop.
 *
 * The user must enable this service once in Settings > Accessibility >
 * VoiceType ("Paste into other apps"). Without it, VoiceType falls back to
 * copying the text to the clipboard.
 *
 * How paste works: the text is put on the clipboard, then ACTION_PASTE is
 * dispatched to the currently focused editable text field, which inserts it
 * at the cursor. If paste is not supported by that field, ACTION_SET_TEXT is
 * used as a fallback (it replaces the field's content, so the existing text
 * is kept by appending to it first).
 */
class PasteAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile
        var instance: PasteAccessibilityService? = null
            private set

        /** Best-effort paste. Returns true if text was inserted somewhere. */
        fun pasteText(context: Context, text: String): Boolean {
            val service = instance ?: return false
            return service.paste(text)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // We do not react to events; this service only pastes on demand.
    }

    override fun onInterrupt() {}

    /**
     * v6 (paste is now generic, not WhatsApp-only): the root is re-read
     * FRESH on every paste call (never a stored/stale root — in v5 the
     * paste ran while VoiceType was in front, so the root could be
     * VoiceType itself or the wrong app). Targets, in order:
     *  1. the focused editable field,
     *  2. every other editable field on screen (Messages, Notes, Gmail,
     *     Chrome address/search, …),
     * trying ACTION_PASTE on each until one lands, then ACTION_SET_TEXT
     * (append) on the first target as a last resort.
     * Password / secure fields are skipped by design — Android blocks
     * Accessibility paste into them, and pasting a transcription there
     * would be wrong anyway; those fall back to clipboard + notification.
     */
    private fun paste(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val targets = findEditableTargets(root)
        if (targets.isEmpty()) return false

        val clipboard =
            getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("VoiceType", text))
        // 1) Paste at the cursor, focused field first, then any editable.
        for (target in targets) {
            try {
                if (target.performAction(AccessibilityNodeInfo.ACTION_PASTE)) {
                    return true
                }
            } catch (_: Exception) { }
        }
        // 2) Fallback: set the whole field text (existing + new) on the
        // first target. Only the focused/first field is used here, so a
        // set-text never overwrites an unrelated field.
        val first = targets.first()
        val existing = try { first.text?.toString().orEmpty() } catch (_: Exception) { "" }
        val combined = if (existing.isEmpty()) text else "$existing$text"
        val args = Bundle().apply {
            putCharSequence(
                AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                combined,
            )
        }
        return try {
            first.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        } catch (_: Exception) {
            false
        }
    }

    /** Focused editable first, then every other editable on screen.
     * Password fields are excluded. Duplicates (same node reached via
     * several paths) are kept once. */
    private fun findEditableTargets(
        root: AccessibilityNodeInfo,
    ): List<AccessibilityNodeInfo> {
        val out = mutableListOf<AccessibilityNodeInfo>()
        val seen = mutableSetOf<Int>()
        fun add(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (!node.isEditable) return
            if (isPasswordField(node)) return
            val id = System.identityHashCode(node)
            if (seen.add(id)) out.add(node)
        }
        add(root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT))
        collectEditableRecursive(root, out, seen)
        return out
    }

    private fun isPasswordField(node: AccessibilityNodeInfo): Boolean {
        return try {
            node.isPassword
        } catch (_: Exception) {
            false
        }
    }

    private fun collectEditableRecursive(
        node: AccessibilityNodeInfo,
        out: MutableList<AccessibilityNodeInfo>,
        seen: MutableSet<Int>,
    ) {
        if (node.isEditable && !isPasswordField(node)) {
            val id = System.identityHashCode(node)
            if (seen.add(id)) out.add(node)
        }
        for (i in 0 until node.childCount) {
            val child = try { node.getChild(i) } catch (_: Exception) { null }
                ?: continue
            collectEditableRecursive(child, out, seen)
        }
    }
}
