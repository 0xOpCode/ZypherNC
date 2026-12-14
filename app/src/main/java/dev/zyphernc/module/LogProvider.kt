package dev.zyphernc.module

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import java.io.FileNotFoundException

class LogProvider : ContentProvider() {
    companion object {
        const val METHOD_APPEND_BATCH = "append_batch"
        const val KEY_ENTRIES_JSON = "entries_json"
        const val PATH_CUSTOM_LIB = "custom_lib"
    }

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        val ctx = context ?: return null
        if (mode != "r") throw SecurityException("Read-only provider")
        val segments = uri.pathSegments
        if (segments.size != 2 || segments[0] != PATH_CUSTOM_LIB) {
            throw FileNotFoundException("Unknown URI path")
        }
        val file = CustomLibStore.resolveStoredFile(ctx, segments[1])
            ?.takeIf { it.isFile && it.canRead() }
            ?: throw FileNotFoundException("Library missing")
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val ctx = context ?: return null
        if (method == METHOD_APPEND_BATCH && extras != null) {
            val raw = extras.getString(KEY_ENTRIES_JSON) ?: return null
            runCatching {
                val entries = LogStore.decodeBatchJson(raw)
                LogStore.appendBatch(ctx, entries)
            }
            return Bundle.EMPTY
        }
        return null
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
