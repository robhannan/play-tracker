package io.github.robhannan.playtracker.phone.android

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import io.github.robhannan.playtracker.phone.core.ShareImage
import java.io.File
import java.io.FileNotFoundException

/**
 * Hands the report's share card to the app the person picks in the share sheet ([ReportActivity]): read-only access to the one image in
 * the cache's `shared/` folder, granted per share through the intent. Not exported; serves only names [ShareImage] could have made.
 */
class ShareFiles : ContentProvider() {
    override fun onCreate() = true

    private fun file(uri: Uri): File? {
        val name = uri.lastPathSegment ?: return null
        if (uri.pathSegments.size != 1 || !ShareImage.isSafeFileName(name)) return null
        return File(dir(context ?: return null), name).takeIf { it.isFile }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw SecurityException("read only")
        return ParcelFileDescriptor.open(file(uri) ?: throw FileNotFoundException(), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = uri.lastPathSegment?.let(ShareImage::mimeOf)

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
        val f = file(uri) ?: return null
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns).apply {
            addRow(columns.map { when (it) { OpenableColumns.DISPLAY_NAME -> f.name; OpenableColumns.SIZE -> f.length(); else -> null } })
        }
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?) = 0
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0

    companion object {
        fun dir(context: Context) = File(context.cacheDir, "shared")
        fun uri(context: Context, file: File): Uri = Uri.Builder().scheme("content").authority("${context.packageName}.share").appendPath(file.name).build()
    }
}
