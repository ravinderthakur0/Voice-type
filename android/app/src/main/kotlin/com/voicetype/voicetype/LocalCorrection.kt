package com.voicetype.voicetype

import android.app.ActivityManager
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

internal object LocalCorrection {
    private const val MODEL_BYTES = 1_117_320_736L
    private const val MODEL_HASH = "6a1a2eb6d15622bf3c96857206351ba97e1af16c30d7a74ee38970e434e9407e"
    private const val URL = "https://huggingface.co/Qwen/Qwen2.5-1.5B-Instruct-GGUF/resolve/" +
        "91cad51170dc346986eccefdc2dd33a9da36ead9/qwen2.5-1.5b-instruct-q4_k_m.gguf"
    private val worker = Executors.newSingleThreadExecutor()
    private val downloader = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val cancelDownload = AtomicBoolean(false)
    private var nextId = 0L
    private var activeId: Long? = null
    private var cancelled = false
    private var directCorrection = false
    val busy get() = activeId != null
    private val nativeAvailable by lazy {
        try {
            System.loadLibrary("voicetype_local")
            true
        } catch (_: LinkageError) {
            false
        }
    }

    @Volatile private var downloaded = 0L
    @Volatile private var downloading = false
    @Volatile private var downloadError: String? = null

    private external fun runNative(path: ByteArray, input: ByteArray, id: Long): ByteArray?
    private external fun cancelNative(id: Long)

    private fun model(context: Context) = File(context.noBackupFilesDir, "qwen2.5-1.5b-q4_k_m.gguf")

    private fun preferences(context: Context) =
        context.getSharedPreferences("voicetype_writing", Context.MODE_PRIVATE)

    fun enabled(context: Context): Boolean = preferences(context).getBoolean("focusedCorrection", true)

    fun setEnabled(context: Context, enabled: Boolean) {
        preferences(context).edit().putBoolean("focusedCorrection", enabled).apply()
    }

    fun status(context: Context): Map<String, Any?> = mapOf(
        "enabled" to enabled(context),
        "installed" to (model(context).length() == MODEL_BYTES),
        "downloading" to downloading,
        "progress" to (downloaded.toDouble() / MODEL_BYTES),
        "error" to downloadError,
        "availableBytes" to context.noBackupFilesDir.usableSpace,
    )

    fun download(context: Context) {
        if (downloading || model(context).length() == MODEL_BYTES) return
        val directory = context.noBackupFilesDir
        if (directory.usableSpace < MODEL_BYTES + 128_000_000L) {
            downloadError = "Free at least 1.25 GB of storage to download the proofreading model."
            return
        }
        val destination = model(context)
        val partial = File(directory, "${destination.name}.partial")
        downloadError = null
        downloading = true
        downloaded = 0
        cancelDownload.set(false)
        downloader.execute {
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                val connection = URL(URL).openConnection() as HttpsURLConnection
                connection.connectTimeout = 15_000
                connection.readTimeout = 10_000
                try {
                    if (connection.responseCode != 200) throw IOException("HTTP ${connection.responseCode}")
                    connection.inputStream.use { input ->
                        partial.outputStream().buffered().use { output ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                if (cancelDownload.get()) throw CancellationException()
                                val read = input.read(buffer)
                                if (read < 0) break
                                downloaded += read
                                if (downloaded > MODEL_BYTES) throw IOException("Unexpected download size.")
                                output.write(buffer, 0, read)
                                digest.update(buffer, 0, read)
                            }
                        }
                    }
                } finally {
                    connection.disconnect()
                }
                if (cancelDownload.get()) throw CancellationException()
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                if (downloaded != MODEL_BYTES || hash != MODEL_HASH) throw IOException("The model failed integrity verification.")
                if (!partial.renameTo(destination)) throw IOException("Could not install the model.")
            } catch (_: CancellationException) {
                downloadError = null
            } catch (e: IOException) {
                downloadError = e.message ?: "Could not download the model."
            } catch (_: Exception) {
                downloadError = "Could not download the model."
            } finally {
                partial.delete()
                downloading = false
            }
        }
    }

    fun stopDownload() {
        if (downloading) cancelDownload.set(true)
    }

    fun delete(context: Context) {
        require(!busy && !downloading) { "Wait for the current model operation to finish." }
        val installed = model(context)
        check(!installed.exists() || installed.delete()) { "Could not delete the model." }
    }

    fun cancel() {
        val id = activeId ?: return
        cancelled = true
        cancelNative(id)
    }

    fun correct(context: Context, input: String, callback: (String?, String?) -> Unit) {
        val model = model(context)
        val text = input.trim()
        val memory = ActivityManager.MemoryInfo()
        (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).getMemoryInfo(memory)
        val error = when {
            busy -> "Proofreading is already running."
            text.isEmpty() -> "Select some text to correct."
            text.toByteArray().size > 3500 -> "Select a shorter passage to correct."
            model.length() != MODEL_BYTES -> "Download the proofreading model in VoiceType first."
            memory.lowMemory || memory.availMem < 1_000_000_000L -> "Free up memory and try again."
            !nativeAvailable -> "Local inference is unavailable on this device."
            else -> null
        }
        if (error != null) {
            callback(null, error)
            return
        }
        val id = ++nextId
        activeId = id
        cancelled = false
        val timeout = Runnable { if (activeId == id) cancel() }
        main.postDelayed(timeout, 90_000)
        worker.execute {
            val corrected = try {
                runNative(model.absolutePath.toByteArray(), text.toByteArray(), id)
                    ?.decodeToString(throwOnInvalidSequence = true)?.trim()
                    ?.takeIf { CorrectionGuard.accepts(text, it) }
                    ?.let { input.takeWhile(Char::isWhitespace) + it + input.takeLastWhile(Char::isWhitespace) }
            } catch (_: Exception) {
                null
            } catch (_: OutOfMemoryError) {
                null
            }
            main.post {
                main.removeCallbacks(timeout)
                val wasCancelled = cancelled
                activeId = null
                val message = when {
                    wasCancelled -> "Proofreading cancelled."
                    corrected == null -> "Could not safely correct this passage."
                    else -> null
                }
                callback(if (wasCancelled) null else corrected, message)
            }
        }
    }

    fun correctFocused(context: Context, finished: () -> Unit) {
        if (directCorrection && busy) {
            cancel()
            Toast.makeText(context, "Cancelling proofreading…", Toast.LENGTH_SHORT).show()
            return
        }
        if (!enabled(context)) {
            Toast.makeText(context, "Proofreading is turned off in VoiceType.", Toast.LENGTH_SHORT).show()
            finished()
            return
        }
        val service = PasteAccessibilityService.instance
        val target = service?.focusedField()
        if (service == null || target == null) {
            Toast.makeText(context, "Focus a supported text field first.", Toast.LENGTH_SHORT).show()
            finished()
            return
        }
        directCorrection = true
        correct(context, target.selectedText) { value, error ->
            directCorrection = false
            val message = when {
                value == null -> error ?: "Could not correct text."
                value == target.selectedText -> "No changes needed."
                service === PasteAccessibilityService.instance &&
                    service.replace(target, value, selectWholeField = true) -> "Text corrected."
                else -> {
                    if (runCatching { copy(context, value) }.isSuccess) {
                        "Text copied. Paste it where you want it."
                    } else {
                        "Could not replace the text. Try again in a supported field."
                    }
                }
            }
            Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
            finished()
        }
    }

    fun copy(context: Context, text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val clip = ClipData.newPlainText("VoiceType", text)
        clip.description.extras = PersistableBundle().apply {
            putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true)
        }
        clipboard.setPrimaryClip(clip)
    }

}
