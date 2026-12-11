package dev.edde746.mpv.engine.android

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Documents that take [DELAY_MS] to open, as a provider that fetches them would: `content://<AUTHORITY>/<name>` opens
 * the file [name] in the app's cache directory, or fails as a missing document when there is none. The engine opens
 * a document before its `loadfile`, so the file playing goes on meanwhile.
 */
class SlowDocumentProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        Thread.sleep(DELAY_MS)
        val file = File(checkNotNull(context).cacheDir, uri.lastPathSegment ?: "")
        if (!file.isFile) throw FileNotFoundException("no document $uri")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun getType(uri: Uri): String? = null

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0

    companion object {
        const val AUTHORITY = "dev.edde746.mpv.engine.android.test.slowdocuments"
        const val DELAY_MS = 3_000L

        fun uri(name: String): String = "content://$AUTHORITY/$name"
    }
}
