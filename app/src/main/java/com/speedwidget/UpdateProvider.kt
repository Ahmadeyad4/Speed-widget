package com.speedwidget

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/**
 * Minimal provider that serves APK files from filesDir/updates/
 * (downloaded update, to the system installer) and filesDir/shared/
 * (the installed app itself, when sharing) with no AndroidX
 * dependency. Only plain file names inside those two folders are
 * served.
 */
class UpdateProvider : ContentProvider() {

    private fun fileFor(uri: Uri): File {
        val segments = uri.pathSegments
        if (segments.size != 2) throw FileNotFoundException("bad uri")
        val folder = when (segments[0]) {
            "updates", "shared" -> segments[0]
            else -> throw FileNotFoundException("bad folder")
        }
        val safe = File(segments[1]).name
        return File(File(context!!.filesDir, folder), safe)
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String =
        "application/vnd.android.package-archive"

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor {
        val file = fileFor(uri)
        val cursor = MatrixCursor(
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        )
        cursor.addRow(arrayOf(file.name, file.length()))
        return cursor
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val file = fileFor(uri)
        if (!file.exists()) throw FileNotFoundException(file.path)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
