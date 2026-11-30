package com.voicetype.voicetype

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class PasteAccessibilityService : AccessibilityService() {
    companion object {
        var instance: PasteAccessibilityService? = null
            private set

        private var dictationTarget: Field? = null

        fun captureDictationTarget() {
            dictationTarget = instance?.focusedField()
        }

        fun clearDictationTarget() {
            dictationTarget = null
        }

        fun deliverDictation(text: String): Boolean {
            val target = dictationTarget
            clearDictationTarget()
            return target != null && instance?.replace(target, text, selectWholeField = false) == true
        }
    }

    internal data class Field(
        val node: AccessibilityNodeInfo,
        val text: String,
        val start: Int,
        val end: Int,
        val focusGeneration: Long,
    ) {
        val hasSelection get() = start != end
        val selectedText get() = if (hasSelection) text.substring(start, end) else text
    }

    private var focusGeneration = 0L
    private var generatedEdit: Pair<AccessibilityNodeInfo, Int>? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        clearDictationTarget()
        generatedEdit = null
        focusGeneration++
        return super.onUnbind(intent)
    }

    override fun onInterrupt() {
        clearDictationTarget()
        focusGeneration++
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        when (event.eventType) {
            AccessibilityEvent.TYPE_VIEW_FOCUSED -> {
                focusGeneration++
                generatedEdit = null
            }
            AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED -> expandShortcut(event)
        }
    }

    private fun expandShortcut(event: AccessibilityEvent) {
        val engine = ShortcutEngine.get(this)
        if (!engine.enabled || event.isPassword || event.addedCount != 1 || event.removedCount != 0) return
        val source = event.source ?: return
        val field = focusedField() ?: return
        if (field.node != source || field.hasSelection || field.start != event.fromIndex + 1) return
        if (event.text.singleOrNull()?.toString() != field.text) return
        val selfEdit = generatedEdit?.let { it.first == source && it.second == field.text.hashCode() } == true
        generatedEdit = null
        if (selfEdit) return
        if (field.node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_SELECTION }) return
        val expansion = engine.expand(field.text, field.start) ?: return
        update(field.node, expansion.text, expansion.cursor)
    }

    internal fun focusedField(): Field? {
        val lock = getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
        if (lock.isKeyguardLocked) return null
        val node = rootInActiveWindow?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
        if (node.packageName == packageName || !node.isEditable || !node.isFocused ||
            !node.isEnabled || !node.isVisibleToUser || protected(node) ||
            node.actionList.none { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }) return null
        val value = if (Build.VERSION.SDK_INT >= 26 && node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val rawStart = node.textSelectionStart
        val rawEnd = node.textSelectionEnd
        val start = if (value.isEmpty()) 0 else minOf(rawStart, rawEnd)
        val end = if (value.isEmpty()) 0 else maxOf(rawStart, rawEnd)
        if (start < 0 || end > value.length || value.length > 64_000) return null
        return Field(node, value, start, end, focusGeneration)
    }

    private fun protected(node: AccessibilityNodeInfo): Boolean {
        if (node.isPassword || (Build.VERSION.SDK_INT >= 34 && node.isAccessibilityDataSensitive)) return true
        val inputClass = node.inputType and android.text.InputType.TYPE_MASK_CLASS
        val variation = node.inputType and android.text.InputType.TYPE_MASK_VARIATION
        return when (inputClass) {
            android.text.InputType.TYPE_CLASS_TEXT -> variation in setOf(
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD,
                android.text.InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
                android.text.InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            )
            android.text.InputType.TYPE_CLASS_NUMBER ->
                variation == android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    internal fun replace(target: Field, replacement: String, selectWholeField: Boolean): Boolean {
        val current = focusedField() ?: return false
        if (current != target) return false
        val wholeField = selectWholeField && !target.hasSelection
        val from = if (wholeField) 0 else target.start
        val to = if (wholeField) target.text.length else target.end
        val updated = target.text.replaceRange(from, to, replacement)
        return updated == target.text || update(current.node, updated, from + replacement.length)
    }

    private fun update(node: AccessibilityNodeInfo, value: String, cursor: Int): Boolean {
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        generatedEdit = node to value.hashCode()
        val max = node.maxTextLength
        if (max >= 0 && value.length > max) {
            generatedEdit = null
            return false
        }
        if (runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false).not()) {
            generatedEdit = null
            return false
        }
        runCatching {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, cursor)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, cursor)
            })
        }
        return true
    }
}
