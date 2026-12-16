package com.musebridge.muse_bridge

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL

/** OAuth-free Google Drive resumable upload client.
 *  The user's own Apps Script (executeAs USER_DEPLOYING) mints a
 *  single-file resumable upload Location URL via drive_init, sets
 *  anyone/reader via drive_share, and permanently deletes via
 *  drive_delete. Large bytes travel directly phone -> Drive in
 *  8 MB resumable slices, never through Apps Script. */
object DriveClient {

    private const val SLICE_BYTES = 8 * 1024 * 1024 // 8 MB (multiple of 256 KiB)
    private const val MAX_SLICE_RETRIES = 5

    fun initResumable(ctx: Context, scriptUrl: String, token: String, opaqueName: String): String {
        val res = BridgeClient.call(
            ctx, scriptUrl, token, "drive_init",
            JSONObject().put("name", opaqueName)
        )
        if (!res.optBoolean("ok")) {
            throw IllegalStateException("drive_init failed: ${res.optString("error")}")
        }
        return res.optString("upload_url").ifEmpty {
            throw IllegalStateException("drive_init missing upload_url")
        }
    }

    /** Upload [file] to [uploadUrl] in 8 MB resumable slices.
     *  Returns the created Drive fileId. */
    fun uploadFileResumable(
        uploadUrl: String,
        file: File,
        onProgress: ((uploadedBytes: Long, totalBytes: Long) -> Unit)? = null,
        isCancelled: (() -> Boolean)? = null
    ): String {
        val total = file.length()
        require(total > 0L) { "Cannot upload empty file" }
        var offset = 0L
        var attempt = 0
        val buf = ByteArray(SLICE_BYTES)

        RandomAccessFile(file, "r").use { raf ->
            while (offset < total) {
                if (isCancelled?.invoke() == true) {
                    throw InterruptedException("Bulk upload cancelled")
                }
                val chunkLen = minOf(SLICE_BYTES.toLong(), total - offset).toInt()
                raf.seek(offset)
                raf.readFully(buf, 0, chunkLen)

                try {
                    val res = putSlice(uploadUrl, buf, chunkLen, offset, total)
                    attempt = 0
                    if (res.fileId != null) {
                        onProgress?.invoke(total, total)
                        return res.fileId
                    }
                    offset = res.nextOffset
                    onProgress?.invoke(offset, total)
                } catch (e: Exception) {
                    attempt++
                    if (attempt > MAX_SLICE_RETRIES) throw e
                    Thread.sleep(minOf(15_000L, 1000L * (1L shl (attempt - 1))))
                    val probe = queryOffset(uploadUrl, total)
                    if (probe.fileId != null) {
                        onProgress?.invoke(total, total)
                        return probe.fileId
                    }
                    offset = probe.nextOffset
                }
            }
        }
        throw IllegalStateException("Upload loop ended without Drive fileId")
    }

    fun shareAnyone(ctx: Context, scriptUrl: String, token: String, fileId: String): String {
        val res = BridgeClient.call(
            ctx, scriptUrl, token, "drive_share",
            JSONObject().put("file_id", fileId)
        )
        if (!res.optBoolean("ok")) {
            throw IllegalStateException("drive_share failed: ${res.optString("error")}")
        }
        return res.optString("download_url").ifEmpty {
            "https://drive.usercontent.google.com/download?id=$fileId&export=download&confirm=t"
        }
    }

    fun deletePermanent(ctx: Context, scriptUrl: String, token: String, fileId: String): Boolean {
        return try {
            val res = BridgeClient.call(
                ctx, scriptUrl, token, "drive_delete",
                JSONObject().put("file_id", fileId)
            )
            res.optBoolean("ok")
        } catch (_: Exception) {
            false
        }
    }

    private data class SliceResult(val nextOffset: Long, val fileId: String?)

    private fun putSlice(
        uploadUrl: String,
        buf: ByteArray,
        len: Int,
        offset: Long,
        total: Long
    ): SliceResult {
        val conn = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            connectTimeout = 20_000
            readTimeout = 60_000
            setFixedLengthStreamingMode(len)
            setRequestProperty("Content-Type", "application/octet-stream")
            setRequestProperty("Content-Range", "bytes $offset-${offset + len - 1}/$total")
        }
        return try {
            conn.outputStream.use { it.write(buf, 0, len) }
            val code = conn.responseCode
            when (code) {
                200, 201 -> {
                    val body = conn.inputStream.bufferedReader().readText()
                    val id = JSONObject(body).optString("id")
                    if (id.isEmpty()) throw IllegalStateException("Drive 200 without id")
                    SliceResult(total, id)
                }
                308 -> {
                    val range = conn.getHeaderField("Range")
                    val next = parseRangeEnd(range)?.plus(1L) ?: (offset + len)
                    SliceResult(next, null)
                }
                else -> {
                    val err = conn.errorStream?.bufferedReader()?.readText()?.take(200) ?: ""
                    throw IllegalStateException("Drive PUT HTTP $code: $err")
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun queryOffset(uploadUrl: String, total: Long): SliceResult {
        val conn = (URL(uploadUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "PUT"
            doOutput = true
            connectTimeout = 15_000
            readTimeout = 20_000
            setFixedLengthStreamingMode(0)
            setRequestProperty("Content-Range", "bytes */$total")
        }
        return try {
            conn.outputStream.close()
            when (val code = conn.responseCode) {
                200, 201 -> {
                    val body = conn.inputStream.bufferedReader().readText()
                    val id = JSONObject(body).optString("id")
                    SliceResult(total, id.ifEmpty { null })
                }
                308 -> {
                    val next = parseRangeEnd(conn.getHeaderField("Range"))?.plus(1L) ?: 0L
                    SliceResult(next, null)
                }
                else -> throw IllegalStateException("Drive resume probe HTTP $code")
            }
        } finally {
            conn.disconnect()
        }
    }

    private fun parseRangeEnd(range: String?): Long? {
        if (range.isNullOrBlank()) return null
        val dash = range.indexOf('-')
        if (dash < 0) return null
        return range.substring(dash + 1).trim().toLongOrNull()
    }
}
