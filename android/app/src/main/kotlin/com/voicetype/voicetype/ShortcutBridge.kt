package com.voicetype.voicetype

import android.app.Activity
import android.content.Intent
import android.util.JsonReader
import android.util.JsonToken
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import java.io.ByteArrayOutputStream
import java.io.StringReader
import java.util.concurrent.Executors

internal class ShortcutBridge(private val activity: Activity) {
    private val engine get() = ShortcutEngine.get(activity)
    private var picker: MethodChannel.Result? = null
    private var exportText: String? = null

    fun handle(call: MethodCall, result: MethodChannel.Result): Boolean {
        try {
            when (call.method) {
                "shortcutState" -> result.success(mapOf(
                    "backup" to engine.export(), "enabled" to engine.enabled, "delimiters" to engine.delimiters,
                ))
                "saveShortcut" -> {
                    engine.save(call.argument<String>("id"), call.argument<String>("abbreviation").orEmpty(),
                        call.argument<String>("expansion").orEmpty(), call.argument<Boolean>("enabled") == true)
                    result.success(null)
                }
                "deleteShortcut" -> {
                    engine.delete(call.argument<String>("id").orEmpty())
                    result.success(null)
                }
                "shortcutSettings" -> {
                    engine.updateSettings(call.argument<Boolean>("enabled") == true,
                        call.argument<String>("delimiters").orEmpty())
                    result.success(null)
                }
                "exportShortcuts" -> pick(EXPORT, result)
                "readShortcutBackup" -> pick(IMPORT, result)
                "importShortcuts" -> {
                    engine.import(call.argument<String>("backup").orEmpty(), call.argument<Boolean>("replace") == true)
                    result.success(null)
                }
                else -> return false
            }
        } catch (e: Exception) {
            result.error("shortcuts", e.message ?: "Could not update shortcuts.", null)
        }
        return true
    }

    @Suppress("DEPRECATION")
    private fun pick(request: Int, result: MethodChannel.Result) {
        require(picker == null) { "A file chooser is already open." }
        val exporting = request == EXPORT
        val intent = Intent(if (exporting) Intent.ACTION_CREATE_DOCUMENT else Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(if (exporting) "application/json" else "*/*")
        if (exporting) intent.putExtra(Intent.EXTRA_TITLE, "VoiceType-shortcuts.json")
        val backup = if (exporting) engine.export() else null
        activity.startActivityForResult(intent, request)
        exportText = backup
        picker = result
    }

    fun onActivityResult(request: Int, resultCode: Int, data: Intent?) {
        if (request != IMPORT && request != EXPORT) return
        val reply = picker ?: return
        val backup = exportText
        picker = null
        exportText = null
        val uri = data?.data
        if (resultCode != Activity.RESULT_OK || uri == null) {
            reply.success(null)
            return
        }
        val resolver = activity.contentResolver
        io.execute {
            try {
                val response = if (request == EXPORT) {
                    requireNotNull(resolver.openOutputStream(uri, "wt")).use {
                        it.write(requireNotNull(backup).toByteArray())
                    }
                    true
                } else {
                    val text = requireNotNull(resolver.openInputStream(uri)).use { input ->
                        val output = ByteArrayOutputStream()
                        val buffer = ByteArray(8192)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            require(output.size() + read <= ShortcutBackup.MAX_BYTES) { "Shortcut backup is too large." }
                            output.write(buffer, 0, read)
                        }
                        output.toByteArray().decodeToString(throwOnInvalidSequence = true)
                    }
                    JsonReader(StringReader(text)).use { reader ->
                        reader.skipValue()
                        require(reader.peek() == JsonToken.END_DOCUMENT) { "Unexpected contents after the shortcut backup." }
                    }
                    val entries = ShortcutBackup.decode(text)
                    mapOf("backup" to text, "count" to entries.count { !it.deleted }, "deleted" to entries.count { it.deleted })
                }
                activity.runOnUiThread { reply.success(response) }
            } catch (_: org.json.JSONException) {
                activity.runOnUiThread { reply.error("invalid_backup", "This file is not a valid VoiceType shortcut backup.", null) }
            } catch (e: Exception) {
                activity.runOnUiThread { reply.error("file_error", e.message ?: "Could not access the file.", null) }
            }
        }
    }

    private companion object {
        const val IMPORT = 7101
        const val EXPORT = 7102
        val io = Executors.newSingleThreadExecutor()
    }
}
