package com.musebridge.muse_bridge

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

/** Serves Muse manager cache files to other apps for "Open with"
 *  (ACTION_VIEW chooser). Only files explicitly downloaded into
 *  cacheDir/vmfiles-open are reachable, no path traversal;
 *  read-only. Own provider instead of AndroidX
 *  FileProvider so no new dependency is needed. */
class VmFilesProvider : ContentProvider() {

    private fun openDir(): File =
        File(context!!.cacheDir, "vmfiles-open")

    private fun fileFor(uri: Uri): File {
        val segments = uri.pathSegments.filter { it.isNotBlank() }
        if (segments.isEmpty() || segments.any {
                it == "." || it == ".." || it.contains('\\') }) {
            throw FileNotFoundException(uri.toString())
        }
        val dir = openDir().canonicalFile
        val file = File(dir, segments.joinToString("/")).canonicalFile
        if (!file.path.startsWith(dir.path + File.separator)) {
            throw FileNotFoundException(uri.toString())
        }
        return file
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String =
        FilesUi.mimeFor(uri.lastPathSegment ?: "")

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r") throw FileNotFoundException("read-only")
        val file = fileFor(uri)
        if (!file.isFile) throw FileNotFoundException(uri.toString())
        return ParcelFileDescriptor.open(
            file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(uri: Uri, projection: Array<out String>?,
                       selection: String?, selectionArgs: Array<out String>?,
                       sortOrder: String?): Cursor {
        val file = try { fileFor(uri) } catch (_: Exception) { null }
        val cursor = MatrixCursor(
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        if (file != null && file.isFile) {
            cursor.addRow(arrayOf<Any>(file.name, file.length()))
        }
        return cursor
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?,
                        selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?,
                        selection: String?,
                        selectionArgs: Array<out String>?): Int = 0

    companion object {
        /** Content URI for a file already inside the open-with
         *  cache (cacheDir/vmfiles-open/<account+folder>/<real name>),
         *  so external apps see real filenames/extensions and can
         *  browse same-folder neighbours for Next/Prev. */
        fun uriFor(ctx: android.content.Context, file: File): Uri {
            val base = File(ctx.cacheDir, "vmfiles-open").canonicalFile
            val rel = file.canonicalFile.relativeTo(base).path
            val builder = Uri.Builder()
                .scheme("content")
                .authority(ctx.packageName + ".vmfiles")
            rel.split(File.separator).forEach { builder.appendPath(it) }
            return builder.build()
        }
    }
}
