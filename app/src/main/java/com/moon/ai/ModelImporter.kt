package com.moon.ai

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Copies a user-picked .litertlm model file into internal storage
 * (filesDir/models/) with progress. Runs on Dispatchers.IO; callers
 * must be in a coroutine scope.
 *
 * The copy goes to a temporary file first and is only moved into
 * place once complete, so a failed or cancelled copy never destroys
 * the model that was already there. After the new file is in place,
 * the old model file is deleted to save space.
 */
object ModelImporter {

    // Free-space margin kept on top of the model file itself.
    private const val SPACE_MARGIN_BYTES = 100L * 1024 * 1024

    /**
     * @param onProgress copied bytes and total bytes (total is -1
     * when the picker does not report a size). Called on the IO
     * thread — hop to the main thread before touching views.
     * @return the model file now in internal storage.
     * @throws IllegalArgumentException when the picked file is not a
     * .litertlm file, or there is not enough free space.
     */
    suspend fun importModel(
        context: Context,
        uri: Uri,
        onProgress: (copied: Long, total: Long) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val (displayName, size) = pickedInfo(context, uri)
        val fileName = sanitizeFileName(displayName)
        if (!ModelManager.isModelFileName(fileName)) {
            throw IllegalArgumentException(
                "That file is not a model. Pick a .litertlm model file " +
                    "(for example a Gemma model from Google AI Edge Gallery)."
            )
        }

        val dir = ModelManager.modelsDir(context)
        dir.mkdirs()
        if (size > 0) {
            // The old model is only deleted after the copy finishes,
            // so both files must fit at the same time.
            val free = dir.freeSpace
            if (free < size + SPACE_MARGIN_BYTES) {
                throw IllegalArgumentException(
                    "Not enough free space. This model is " +
                        "${ModelManager.formatSize(size)} and the phone has " +
                        "${ModelManager.formatSize(free)} free. " +
                        "Free up some space and try again."
                )
            }
        }

        val temp = File(dir, ".adding-${System.currentTimeMillis()}.tmp")
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Could not open the picked file.")
            var copied = 0L
            var lastReport = System.currentTimeMillis()
            input.use { stream ->
                FileOutputStream(temp).use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    var read: Int
                    while (stream.read(buffer).also { read = it } != -1) {
                        ensureActive()
                        output.write(buffer, 0, read)
                        copied += read
                        val now = System.currentTimeMillis()
                        if (now - lastReport > 200) {
                            lastReport = now
                            onProgress(copied, size)
                        }
                    }
                }
            }
            onProgress(copied, size)
            if (copied == 0L) {
                throw IOException("The picked file is empty.")
            }
            if (size > 0 && copied != size) {
                throw IOException(
                    "Copy incomplete: $copied of $size bytes. Try adding the model again."
                )
            }

            val destination = File(dir, fileName)
            if (destination.exists()) destination.delete()
            if (!temp.renameTo(destination)) {
                throw IOException("Could not save the model file. Try again.")
            }

            // New model is in place: remove the old one(s) to save space.
            dir.listFiles()
                ?.filter {
                    it.isFile && it.name != destination.name &&
                        ModelManager.isModelFileName(it.name)
                }
                ?.forEach { it.delete() }
            Prefs.saveActiveModelName(context, destination.name)
            destination
        } catch (e: Exception) {
            temp.delete()
            throw e
        }
    }

    /** Display name and size of the picked file (size -1 if unknown). */
    private fun pickedInfo(context: Context, uri: Uri): Pair<String, Long> {
        var name: String? = null
        var size = -1L
        context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameIndex >= 0) name = cursor.getString(nameIndex)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                    size = cursor.getLong(sizeIndex)
                }
            }
        }
        val fallback = uri.lastPathSegment?.substringAfterLast('/') ?: "model.litertlm"
        return (name?.takeIf { it.isNotBlank() } ?: fallback) to size
    }

    /** Keeps only the plain file name, with no path parts. */
    private fun sanitizeFileName(displayName: String): String {
        val plain = displayName.substringAfterLast('/').substringAfterLast('\\').trim()
        return plain.ifBlank { "model.litertlm" }
    }
}
