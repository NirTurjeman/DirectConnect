package com.directconnect.sdk.transfer

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * A file the application wants to send. The SDK only needs a name, a size and a way to
 * read the bytes, so it never needs filesystem permissions of its own.
 */
interface FileSource {
    val name: String
    val size: Long
    fun openStream(): InputStream
}

/** Wraps a Uri from the system file picker; the app keeps the read permission. */
class UriFileSource(context: Context, private val uri: Uri) : FileSource {
    private val appContext = context.applicationContext

    override val name: String
    override val size: Long

    init {
        var resolvedName: String? = null
        var resolvedSize = -1L
        appContext.contentResolver
            .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (nameColumn >= 0 && !cursor.isNull(nameColumn)) {
                        resolvedName = cursor.getString(nameColumn)
                    }
                    if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) {
                        resolvedSize = cursor.getLong(sizeColumn)
                    }
                }
            }
        name = resolvedName?.ifBlank { null } ?: uri.lastPathSegment?.ifBlank { null } ?: "file"
        size = if (resolvedSize >= 0) resolvedSize else throw IOException("File size is unknown")
    }

    override fun openStream(): InputStream =
        appContext.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open $uri")
}

/** Used by the tests and by anything that already has a real file. */
class LocalFileSource(private val file: File) : FileSource {
    override val name: String = file.name
    override val size: Long = file.length()
    override fun openStream(): InputStream = FileInputStream(file)
}
