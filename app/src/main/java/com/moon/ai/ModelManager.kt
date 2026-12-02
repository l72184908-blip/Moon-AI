package com.moon.ai

import android.content.Context
import java.io.File

/**
 * The model file on this phone.
 *
 * Cortex ships with NO model inside the APK and downloads nothing:
 * the user adds a Google offline model file (.litertlm, e.g. a Gemma
 * build) from the phone's file picker. The picked file is copied into
 * filesDir/models/ and its name is remembered in prefs. Only one
 * model is kept — adding a new one deletes the old one.
 */
object ModelManager {

    fun modelsDir(context: Context): File = File(context.filesDir, "models")

    /**
     * The active model file, or null when no model has been added.
     *
     * If no name is saved in prefs but a .litertlm file already sits
     * in filesDir/models/ (left there by the old bundled-model
     * version), that file is adopted as the active model.
     */
    fun activeModelFile(context: Context): File? {
        val dir = modelsDir(context)
        val savedName = Prefs.getActiveModelName(context)
        if (!savedName.isNullOrBlank()) {
            val saved = File(dir, savedName)
            if (saved.isFile && saved.length() > 0) return saved
            Prefs.clearActiveModelName(context)
        }
        val found = dir.listFiles()
            ?.filter { it.isFile && it.length() > 0 && isModelFileName(it.name) }
            ?.maxByOrNull { it.lastModified() }
        if (found != null) {
            Prefs.saveActiveModelName(context, found.name)
        }
        return found
    }

    fun isModelFileName(name: String): Boolean =
        name.lowercase().endsWith(".litertlm")

    /** Deletes every model file in the models folder. */
    fun deleteAllModels(context: Context) {
        modelsDir(context).listFiles()
            ?.filter { it.isFile && isModelFileName(it.name) }
            ?.forEach { it.delete() }
        Prefs.clearActiveModelName(context)
    }

    /** Short human-readable size, e.g. "557 MB" or "3.4 GB". */
    fun formatSize(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var unit = -1
        while (value >= 1024 && unit < units.size - 1) {
            value /= 1024
            unit++
        }
        return if (value >= 100) "%.0f %s".format(value, units[unit])
        else "%.1f %s".format(value, units[unit])
    }
}
