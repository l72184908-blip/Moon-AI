package com.moon.ai

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Tiny breadcrumb log for diagnosing a native generation crash.
 *
 * It records only stage/model/length/count metadata. Prompt and reply
 * content are never written. Every operation is best-effort: logging
 * failures are swallowed so diagnostics can never crash the app.
 */
object GenerationLog {

    private const val FILE_NAME = "last_generation.txt"
    private const val MAX_READ_CHARS = 1600

    @Synchronized
    fun record(
        context: Context,
        stage: String,
        modelName: String?,
        modelBytes: Long,
        promptChars: Int = 0,
        replyChars: Int = 0,
        outputChunks: Int = 0,
        errorType: String? = null
    ) {
        try {
            val dir = context.filesDir
            val target = File(dir, FILE_NAME)
            val temp = File(dir, "$FILE_NAME.tmp")
            val text = buildString {
                appendLine("time=${timestamp()}")
                appendLine("stage=${sanitize(stage)}")
                appendLine("model=${sanitize(modelName ?: "unknown")}")
                appendLine("model_bytes=$modelBytes")
                appendLine("prompt_chars=$promptChars")
                appendLine("reply_chars=$replyChars")
                appendLine("output_chunks=$outputChunks")
                if (!errorType.isNullOrBlank()) {
                    appendLine("error_type=${sanitize(errorType)}")
                }
            }
            temp.writeText(text)
            if (!temp.renameTo(target)) {
                target.writeText(text)
                temp.delete()
            }
        } catch (_: Throwable) {
            // Diagnostics must never affect chat.
        }
    }

    fun read(context: Context): String? {
        return try {
            val file = File(context.filesDir, FILE_NAME)
            if (!file.isFile) {
                null
            } else {
                file.readText().take(MAX_READ_CHARS).trim().ifBlank { null }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun timestamp(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())

    private fun sanitize(value: String): String =
        value.replace('\n', ' ').replace('\r', ' ').trim()
}
