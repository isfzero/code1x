package com.lumen.app.logs

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File

/**
 * Saves a log text as a .txt file that the user can find in the phone's Downloads folder.
 * Sharing text alone does not store a file, so the share sheet's "save" option had nothing to keep.
 */
object LogFileSaver {
    /** Returns true when the file was written. Blocking: call it off the main thread. */
    fun save(context: Context, fileName: String, text: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            saveToDownloads(context, fileName, text)
        } else {
            // Before Android 10 there is no MediaStore route without storage permission, so the app's own folder is used.
            val dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: return false
            dir.mkdirs()
            File(dir, fileName).writeText(text, Charsets.UTF_8)
            true
        }
    } catch (_: Exception) {
        false
    }

    private fun saveToDownloads(context: Context, fileName: String, text: String): Boolean {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
            put(MediaStore.Downloads.MIME_TYPE, "text/plain")
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return false
        val written = runCatching {
            resolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)); true } ?: false
        }.getOrDefault(false)
        if (!written) {
            runCatching { resolver.delete(uri, null, null) }
            return false
        }
        // Clearing IS_PENDING makes the file visible to the file manager and to share targets.
        resolver.update(uri, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
        return true
    }
}
