package com.arkarizdev.offline_hls.engine

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.MediaStore.MediaColumns
import java.io.FileDescriptor
import java.io.IOException

/** [Gallery] on MediaStore. An app needs no permission for items it created itself. */
internal class MediaStoreGallery(context: Context) : Gallery {
    private val resolver = context.applicationContext.contentResolver

    private fun collection(audio: Boolean): Uri =
        if (audio) {
            MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        } else {
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        }

    /**
     * The final name is claimed here, not when publishing: on Android 10 a
     * rename to a name that is taken is not made unique and replaces the other
     * file. The title is free to carry the token, because the scan that comes
     * with publishing sets it anew.
     */
    override fun insertPending(audio: Boolean, token: String, displayName: String, relativePath: String): String {
        val values = ContentValues().apply {
            put(MediaColumns.DISPLAY_NAME, displayName)
            put(MediaColumns.TITLE, token)
            put(MediaColumns.MIME_TYPE, if (audio) "audio/mp4" else "video/mp4")
            put(MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaColumns.IS_PENDING, 1)
        }
        return (resolver.insert(collection(audio), values) ?: throw IOException("insert failed")).toString()
    }

    /** Queries [uri] with pending items included; they are hidden by default. */
    private fun <T> query(uri: Uri, columns: Array<String>, where: String?, args: Array<String>?, read: (android.database.Cursor) -> T): T? {
        val cursor = if (Build.VERSION.SDK_INT >= 30) {
            val q = Bundle().apply {
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                putString(ContentResolver.QUERY_ARG_SQL_SELECTION, where)
                putStringArray(ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, args)
            }
            resolver.query(uri, columns, q, null)
        } else {
            @Suppress("DEPRECATION")
            resolver.query(MediaStore.setIncludePending(uri), columns, where, args, null)
        }
        return cursor?.use(read)
    }

    override fun find(audio: Boolean, token: String): List<String> {
        val base = collection(audio)
        return query(base, arrayOf(MediaColumns._ID), "${MediaColumns.TITLE} = ?", arrayOf(token)) { c ->
            generateSequence { if (c.moveToNext()) ContentUris.withAppendedId(base, c.getLong(0)).toString() else null }.toList()
        } ?: throw IOException("query failed")
    }

    override fun state(uri: String): Gallery.State =
        query(Uri.parse(uri), arrayOf(MediaColumns.IS_PENDING), null, null) { c ->
            when {
                !c.moveToFirst() -> Gallery.State.MISSING
                c.getInt(0) == 0 -> Gallery.State.PUBLISHED
                else -> Gallery.State.PENDING
            }
        } ?: throw IOException("query failed")

    override fun write(uri: String, block: (FileDescriptor) -> Unit) {
        (resolver.openFileDescriptor(Uri.parse(uri), "rw") ?: throw IOException("open failed")).use {
            block(it.fileDescriptor)
        }
    }

    override fun publish(uri: String) {
        val values = ContentValues().apply {
            put(MediaColumns.IS_PENDING, 0)
        }
        if (resolver.update(Uri.parse(uri), values, null, null) < 1) throw IOException("publish failed")
    }

    override fun delete(uri: String) {
        try {
            resolver.delete(Uri.parse(uri), null, null)
        } catch (e: SecurityException) {
            // Also thrown when the item no longer exists.
            if (state(uri) != Gallery.State.MISSING) throw e
        }
    }
}
