package com.musebridge.muse_bridge

import android.app.PendingIntent
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** VM -> phone push receiver (500 KB Drive rule).
 *
 *  Protocol (all Firebase nodes under s/<sha256(token)>/push/,
 *  every payload an enc1 JSON string, writes print=silent;
 *  Firebase carries metadata only, file bytes travel via Drive):
 *
 *  1. Caller writes request.json:
 *     {name, size, sha256, kind: "file"|"apk", target, nonce, ts}
 *     nonce is the transfer id (enc2 AAD), ts is epoch seconds
 *     (fresh within 1 h). One push at a time.
 *  2. App approves via the shared bulk gate (auto-approve setting
 *     / 15-minute session, else overlay/notification), mints
 *     ceil(size / 32 MB) Drive resumable URLs via the owner's
 *     Apps Script (drive_init), writes state.json
 *     {state:"waiting_commit", transfer_id, ...} and urls.json
 *     {transfer_id, chunk_size, chunks, urls:[...]}.
 *  3. Caller PUTs enc2 chunks (32 MB plain each, AAD
 *     "<nonce>:<chunkIdx>:<frameIdx>") to the URLs, then writes
 *     commit.json {transfer_id, chunks:[{fileId, sha256, bytes}]}
 *     (or {transfer_id, cancel:true}).
 *  4. App shares/downloads each chunk from Drive, decrypts,
 *     verifies chunk + whole SHA-256, then writes the file
 *     (quarantine-backup on overwrite) or verifies the APK
 *     signing certificate against the installed app and installs
 *     via Shizuku/ADB pm install, else PackageInstaller.
 *  5. App writes done.json {ok, final:true, ...} or
 *     {ok:false, final:true, error:"<step>: <reason>"}, then
 *     ack-deletes the Drive chunks (drive_delete). For APKs a
 *     provisional done {ok:true, final:false, installing:true}
 *     is written before installing, because a self-update kills
 *     this process before a final done could be written; the
 *     caller confirms by version when final never arrives.
 *
 *  Any failure is a clear done error naming the step. There is
 *  never an SSH or Firebase-chunk fallback. */
object PushReceiver {

    private const val CHUNK_BYTES = 32L * 1024 * 1024
    private const val MAX_CHUNKS = 128 // 4 GB ceiling, as watcher
    private val checking = AtomicBoolean(false)
    private val processed = ConcurrentHashMap.newKeySet<String>()
    private val processedRaw = ConcurrentHashMap.newKeySet<String>()

    private class PushException(val step: String, message: String) :
        Exception(message)

    /** User said no (or did not answer): a calm cancel signal,
     *  not a failure. */
    private class PushCancelled : Exception("cancelled")

    private data class Request(
        val name: String, val size: Long, val sha256: String,
        val kind: String, val target: String, val nonce: String
    )

    private data class WriteResult(
        val path: String, val quarantine: String?, val uri: Uri?
    )

    /** Wake-up entry from BridgeService (SSE event or polling
     *  fallback). Safe to call often: deduped by nonce, one
     *  receiver thread at a time, loops to pick up a newer
     *  request that arrived while one was processing. */
    fun checkAsync(ctx: Context, authBlocked: String?) {
        if (!checking.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext
        thread(name = "push-receiver", isDaemon = true) {
            try {
                repeat(4) {
                    if (!step(appCtx, authBlocked)) return@thread
                }
            } catch (_: Exception) {
                // Next wake-up retries; request stays in Firebase.
            } finally {
                checking.set(false)
            }
        }
    }

    /** Returns true when another (newer) request should be checked. */
    private fun step(ctx: Context, authBlocked: String?): Boolean {
        if (Store.get(ctx, Store.K_BRIDGE_ON) != "1") return false
        val fb = Store.get(ctx, Store.K_FB_URL)?.trimEnd('/')
            ?: return false
        val token = Store.get(ctx, Store.K_MUSE_TOKEN)
            ?.takeIf { it.isNotBlank() } ?: return false
        val space = BridgeClient.sha256Hex(token)
        val base = "$fb/s/$space/push"
        val raw = fbGet("$base/request.json") ?: return false
        if (raw == "null" || raw.isBlank()) return false

        val obj = parseEnc(raw, token)
        if (obj == null) {
            val rawHash = sha256Hex(raw.toByteArray(Charsets.UTF_8))
            if (!processedRaw.add(rawHash)) return false
            writeNode(base, "state", token, JSONObject()
                .put("state", "failed")
                .put("error", "invalid_request: not an enc1 JSON object")
                .put("ts", nowSec()))
            writeNode(base, "done", token, JSONObject()
                .put("ok", false).put("final", true)
                .put("error", "invalid_request: not an enc1 JSON object")
                .put("ts", nowSec()))
            BridgeLog.add(ctx, "Push refused: invalid request")
            return false
        }

        val nonce = obj.optString("nonce")
        val reqOrError = validate(obj)
        if (reqOrError.second != null) {
            val rawHash = sha256Hex(raw.toByteArray(Charsets.UTF_8))
            if (!processedRaw.add(rawHash)) return false
            if (nonce.matches(Regex("^[A-Za-z0-9_-]{8,64}$"))) {
                processed.add(nonce)
            }
            val error = "invalid_request: ${reqOrError.second}"
            writeNode(base, "state", token, JSONObject()
                .put("state", "failed").put("transfer_id", nonce)
                .put("error", error).put("ts", nowSec()))
            writeNode(base, "done", token, JSONObject()
                .put("ok", false).put("final", true)
                .put("transfer_id", nonce)
                .put("error", error).put("ts", nowSec()))
            BridgeLog.add(ctx, "Push refused: $error")
            return false
        }
        val req = reqOrError.first!!
        if (req.nonce in processed) return false
        if (isTerminal(base, token, req.nonce)) {
            processed.add(req.nonce)
            return false
        }
        processed.add(req.nonce)
        if (authBlocked != null) {
            fail(ctx, base, token, req, "auth", "token_$authBlocked")
            return true
        }
        process(ctx, base, token, req)
        return true
    }

    private fun validate(obj: JSONObject): Pair<Request?, String?> {
        val rawName = obj.optString("name")
        val name = File(rawName).name
        val size = obj.optLong("size", -1L)
        val sha = obj.optString("sha256").lowercase()
        val kind = obj.optString("kind", "file").lowercase()
        val target = obj.optString("target", "")
        val nonce = obj.optString("nonce")
        var ts = obj.optLong("ts", 0L)
        if (ts > 10_000_000_000L) ts /= 1000 // tolerate epoch ms
        val now = nowSec()
        return when {
            name.isBlank() || name.any { it.code < 0x20 } ->
                null to "bad name"
            size < 0 || size > CHUNK_BYTES * MAX_CHUNKS ->
                null to "bad size $size (max ${CHUNK_BYTES * MAX_CHUNKS})"
            !sha.matches(Regex("^[0-9a-f]{64}$")) ->
                null to "bad sha256"
            kind != "file" && kind != "apk" ->
                null to "bad kind '$kind'"
            !nonce.matches(Regex("^[A-Za-z0-9_-]{8,64}$")) ->
                null to "bad nonce"
            target.length > 1024 || target.any { it.code < 0x20 } ->
                null to "bad target"
            ts <= 0 || now - ts > 3600 || ts - now > 600 ->
                null to "stale_request (ts must be fresh epoch seconds)"
            else -> Request(name, size, sha, kind, target, nonce) to null
        }
    }

    /** A previous run already finished (or was installing when a
     *  self-update killed the process): never redo it. */
    private fun isTerminal(base: String, token: String,
                           nonce: String): Boolean {
        val done = fbGet("$base/done.json")?.let { parseEnc(it, token) }
        if (done != null && done.optString("transfer_id") == nonce &&
            done.optBoolean("final", true)) return true
        val state = fbGet("$base/state.json")?.let { parseEnc(it, token) }
        if (state != null && state.optString("transfer_id") == nonce) {
            return state.optString("state") in
                setOf("done", "failed", "denied", "cancelled", "installing")
        }
        return false
    }

    private fun process(ctx: Context, base: String, token: String,
                        req: Request) {
        val script = Store.get(ctx, Store.K_SCRIPT_URL)
            ?.takeIf { it.isNotBlank() }
        // One Drive transfer at a time (shared with bulk pull).
        val lockDeadline = System.currentTimeMillis() + 30 * 60_000L
        while (!BulkTransfer.tryBeginTransfer()) {
            if (Store.get(ctx, Store.K_BRIDGE_ON) != "1" ||
                System.currentTimeMillis() > lockDeadline) {
                fail(ctx, base, token, req, "busy",
                    "another Drive transfer is running")
                return
            }
            writeState(base, token, req, "pending_busy")
            Thread.sleep(5000)
        }
        val fileIds = mutableListOf<String>()
        var assembled: File? = null
        var step = "approval"
        try {
            if (script == null) throw PushException("setup",
                "bridge script not set up — Drive lane unavailable, " +
                    "no SSH/Firebase fallback")
            writeState(base, token, req, "pending")
            val action = if (req.kind == "apk")
                "APK install via encrypted Drive download"
            else "encrypted Drive download to phone"
            val title = if (req.kind == "apk")
                "Muse is sending you an app update"
            else "Muse is sending you a file"
            val approved = BulkTransfer.awaitApproval(
                ctx, req.nonce, req.name, req.size, req.sha256.take(12),
                isMetered(ctx), action, title,
                denyLabel = "Deny: nothing is saved on your phone.")
            if (!approved) {
                cancelled(ctx, base, token, req)
                return
            }
            step = "drive_init"
            val count = chunkCount(req.size)
            val urls = JSONArray()
            for (idx in 0 until count) {
                urls.put(DriveClient.initResumable(
                    ctx, script, token, "${req.nonce.take(16)}_$idx.bin"))
            }
            val urlsObj = JSONObject()
                .put("transfer_id", req.nonce)
                .put("chunk_size", CHUNK_BYTES)
                .put("chunks", count)
                .put("urls", urls)
                .put("name", req.name).put("size", req.size)
                .put("sha256", req.sha256).put("kind", req.kind)
                .put("ts", nowSec())
            if (!writeNode(base, "urls", token, urlsObj)) {
                throw PushException(step, "could not write urls.json")
            }
            writeState(base, token, req, "waiting_commit",
                JSONObject().put("chunks", count))

            step = "waiting_commit"
            val chunks = waitCommit(ctx, base, token, req)

            step = "drive_download"
            writeState(base, token, req, "downloading")
            assembled = downloadChunks(
                ctx, script, token, req, chunks, fileIds)

            val extras = JSONObject()
            if (req.kind == "apk") {
                step = "apk_install"
                writeState(base, token, req, "installing")
                val installed = installApk(
                    ctx, base, token, req, assembled)
                val keys = installed.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    extras.put(k, installed.get(k))
                }
            } else {
                step = "write"
                writeState(base, token, req, "writing")
                val result = writeFileTarget(ctx, assembled, req)
                extras.put("path", result.path)
                result.quarantine?.let { extras.put("quarantine", it) }
            }
            val done = baseDone(req, ok = true, final = true)
            val ekeys = extras.keys()
            while (ekeys.hasNext()) {
                val k = ekeys.next()
                done.put(k, extras.get(k))
            }
            writeNode(base, "done", token, done)
            writeState(base, token, req, "done")
            BridgeLog.add(ctx,
                "Push done: ${req.name} (${req.size} bytes, ${req.kind})")
        } catch (e: PushCancelled) {
            cancelled(ctx, base, token, req)
        } catch (e: PushException) {
            fail(ctx, base, token, req, e.step, e.message ?: "failed")
        } catch (e: Exception) {
            fail(ctx, base, token, req, step,
                e.message ?: e.javaClass.simpleName)
        } finally {
            // Ack-delete Drive chunks after done (success or
            // failure); persisted ids cover a crash before this.
            if (script != null && fileIds.isNotEmpty()) {
                for (fid in fileIds) {
                    DriveClient.deletePermanent(ctx, script, token, fid)
                }
                BulkTransfer.clearPersistedIds(ctx)
            }
            assembled?.delete()
            BulkTransfer.endTransfer()
        }
    }

    private fun chunkCount(size: Long): Int =
        if (size <= 0L) 0
        else ((size + CHUNK_BYTES - 1) / CHUNK_BYTES).toInt()

    private fun waitCommit(ctx: Context, base: String, token: String,
                           req: Request): JSONArray {
        val waitMs = minOf(6L * 3600 * 1000,
            maxOf(30L * 60 * 1000, req.size / 131072L * 1000L))
        val deadline = System.currentTimeMillis() + waitMs
        var polls = 0
        while (System.currentTimeMillis() < deadline) {
            if (Store.get(ctx, Store.K_BRIDGE_ON) != "1") {
                throw PushException("waiting_commit", "bridge turned off")
            }
            val raw = fbGet("$base/commit.json")
            if (!raw.isNullOrBlank() && raw != "null") {
                val commit = parseEnc(raw, token)
                if (commit != null &&
                    (commit.optString("transfer_id").isEmpty() ||
                        commit.optString("transfer_id") == req.nonce)) {
                    if (commit.optBoolean("cancel")) {
                        throw PushCancelled()
                    }
                    return commit.optJSONArray("chunks")
                        ?: throw PushException("commit",
                            "commit.json has no chunks array")
                }
            }
            polls++
            if (polls % 10 == 0) {
                // A newer request supersedes this one.
                val current = fbGet("$base/request.json")
                    ?.let { parseEnc(it, token) }
                if (current != null &&
                    current.optString("nonce") != req.nonce) {
                    throw PushException("waiting_commit",
                        "superseded by a newer push request")
                }
            }
            Thread.sleep(3000)
        }
        throw PushException("waiting_commit",
            "commit_timeout (caller did not commit in time)")
    }

    private fun downloadChunks(
        ctx: Context, script: String, token: String, req: Request,
        chunks: JSONArray, fileIds: MutableList<String>
    ): File {
        val count = chunkCount(req.size)
        if (chunks.length() != count) {
            throw PushException("commit",
                "expected $count chunks, got ${chunks.length()}")
        }
        val metas = mutableListOf<JSONObject>()
        for (idx in 0 until count) {
            val chunk = chunks.optJSONObject(idx)
                ?: throw PushException("commit", "chunk $idx not an object")
            val fileId = chunk.optString("fileId")
            val expectedBytes = if (idx < count - 1) CHUNK_BYTES
                else req.size - CHUNK_BYTES * (count - 1)
            if (!fileId.matches(Regex("^[A-Za-z0-9_-]+$"))) {
                throw PushException("commit", "chunk $idx bad fileId")
            }
            if (chunk.optLong("bytes", -1) != expectedBytes) {
                throw PushException("commit",
                    "chunk $idx bytes ${chunk.optLong("bytes", -1)}" +
                        " != expected $expectedBytes")
            }
            if (!chunk.optString("sha256").lowercase()
                    .matches(Regex("^[0-9a-f]{64}$"))) {
                throw PushException("commit", "chunk $idx bad sha256")
            }
            metas.add(chunk)
            fileIds.add(fileId)
        }
        if (fileIds.isNotEmpty()) {
            BulkTransfer.persistInFlightIds(ctx, fileIds)
        }
        val dir = File(ctx.cacheDir, "push").apply { mkdirs() }
        val assembled = File(dir, "${req.nonce}.bin")
        val whole = MessageDigest.getInstance("SHA-256")
        try {
            FileOutputStream(assembled).use { out ->
                for (idx in 0 until count) {
                    val chunk = metas[idx]
                    val plainLen = chunk.optLong("bytes")
                    val dlUrl = DriveClient.shareAnyone(
                        ctx, script, token, chunk.optString("fileId"))
                    val encTmp = File(dir, "${req.nonce}_$idx.enc2")
                    val decTmp = File(dir, "${req.nonce}_$idx.dec")
                    try {
                        downloadDriveFile(dlUrl, encTmp,
                            BridgeCrypto.enc2TotalLength(plainLen))
                        FileInputStream(encTmp).use { ein ->
                            FileOutputStream(decTmp).use { dout ->
                                BridgeCrypto.decryptStream(
                                    token, req.nonce, idx, ein, dout)
                            }
                        }
                        if (decTmp.length() != plainLen ||
                            sha256File(decTmp) !=
                            chunk.optString("sha256").lowercase()) {
                            throw PushException("verify",
                                "chunk $idx SHA-256 mismatch")
                        }
                        FileInputStream(decTmp).use { din ->
                            val buf = ByteArray(262144)
                            while (true) {
                                val n = din.read(buf)
                                if (n < 0) break
                                out.write(buf, 0, n)
                                whole.update(buf, 0, n)
                            }
                        }
                    } finally {
                        encTmp.delete(); decTmp.delete()
                    }
                }
            }
        } catch (e: Exception) {
            assembled.delete()
            throw e
        }
        val wholeSha = whole.digest()
            .joinToString("") { "%02x".format(it) }
        if (assembled.length() != req.size || wholeSha != req.sha256) {
            assembled.delete()
            throw PushException("verify",
                "whole-file SHA-256 mismatch")
        }
        return assembled
    }

    private fun downloadDriveFile(url: String, dest: File,
                                  expectedLen: Long) {
        var last: Exception? = null
        for (attempt in 0..2) {
            try {
                val conn = (URL(url).openConnection()
                    as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 120_000
                    setRequestProperty("User-Agent", "MuseBridge-Push/1.0")
                }
                try {
                    if (conn.responseCode !in 200..299) {
                        throw PushException("drive_download",
                            "Drive download HTTP ${conn.responseCode}")
                    }
                    conn.inputStream.use { input ->
                        FileOutputStream(dest).use { output ->
                            val buf = ByteArray(262144)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                output.write(buf, 0, n)
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                if (dest.length() != expectedLen) {
                    throw PushException("drive_download",
                        "chunk download length ${dest.length()}" +
                            " != expected $expectedLen")
                }
                return
            } catch (e: Exception) {
                last = e
                dest.delete()
                Thread.sleep(minOf(15_000L, 1000L * (1L shl attempt)))
            }
        }
        throw last ?: PushException("drive_download", "download failed")
    }

    // ------------------------------------------------------------ file --

    /** Target semantics:
     *  "" / "download"     -> Download/MuseBridge/<name> (MediaStore)
     *  "app" / "app:<rel>" -> app filesDir/push/<rel or name>
     *  "Download/<...>"    -> that Downloads subpath (MediaStore)
     *  "<rel/path>"        -> Download/MuseBridge/<rel/path>
     *  "/abs/path"         -> app-owned dirs directly; anywhere
     *                         else staged + copied via Shizuku/ADB
     *                         shell (clear error without a shell).
     *  Overwrite always quarantine-backs-up the old copy first. */
    private fun writeFileTarget(ctx: Context, assembled: File,
                                req: Request): WriteResult {
        val target = req.target.trim()
        return when {
            target.isEmpty() || target.equals("download", true) ->
                mediaStoreWrite(ctx, assembled, req.name,
                    "Download/MuseBridge")
            target == "app" || target.startsWith("app:") -> {
                val rel = target.removePrefix("app:").trim('/')
                val parts = if (rel.isEmpty()) listOf(req.name)
                    else sanitizeParts(rel)
                appFileWrite(assembled,
                    File(File(ctx.filesDir, "push"),
                        parts.joinToString("/")), req.nonce)
            }
            target.startsWith("/") -> {
                val dest = File(target)
                val allowed = listOfNotNull(ctx.filesDir, ctx.cacheDir,
                    ctx.getExternalFilesDir(null))
                val canonical = dest.canonicalPath
                if (allowed.any {
                        canonical.startsWith(it.canonicalPath + "/")
                    }) {
                    appFileWrite(assembled, dest, req.nonce)
                } else {
                    shellWrite(ctx, assembled, req, target)
                }
            }
            target.startsWith("Download/") -> {
                val parts = sanitizeParts(target)
                mediaStoreWrite(ctx, assembled, parts.last(),
                    parts.dropLast(1).joinToString("/"))
            }
            else -> {
                val parts = sanitizeParts(target)
                mediaStoreWrite(ctx, assembled, parts.last(),
                    "Download/MuseBridge" +
                        if (parts.size > 1)
                            "/" + parts.dropLast(1).joinToString("/")
                        else "")
            }
        }
    }

    private fun sanitizeParts(path: String): List<String> {
        val parts = path.split('/').filter { it.isNotEmpty() }
        if (parts.isEmpty() || parts.any {
                it == "." || it == ".." || it.any { c -> c.code < 0x20 }
            }) {
            throw PushException("write", "bad target path '$path'")
        }
        return parts
    }

    private fun mediaStoreWrite(ctx: Context, src: File, name: String,
                                relDir: String): WriteResult {
        if (Build.VERSION.SDK_INT < 29) {
            val dir = File(ctx.getExternalFilesDir(
                Environment.DIRECTORY_DOWNLOADS), "MuseBridge")
            return appFileWrite(src, File(dir, name), "push")
        }
        val resolver = ctx.contentResolver
        val collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI
        var quarantine: String? = null
        // Quarantine-backup an existing app-owned copy by rename.
        try {
            resolver.query(collection,
                arrayOf(MediaStore.Downloads._ID,
                    MediaStore.Downloads.DISPLAY_NAME,
                    MediaStore.Downloads.RELATIVE_PATH),
                MediaStore.Downloads.DISPLAY_NAME + "=?",
                arrayOf(name), null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val rel = cursor.getString(2)?.trimEnd('/') ?: ""
                    if (rel == relDir) {
                        val id = cursor.getLong(0)
                        val uri = ContentUris.withAppendedId(collection, id)
                        val backupName =
                            "$name.quarantine-${timestamp()}"
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME,
                                backupName)
                        }
                        if (resolver.update(uri, values, null, null) > 0) {
                            quarantine = "$relDir/$backupName"
                        }
                        break
                    }
                }
            }
        } catch (_: Exception) {
            // Not owned / not visible: insert below; the system
            // renames the new file instead of overwriting.
        }
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE,
                if (name.endsWith(".apk", true))
                    "application/vnd.android.package-archive"
                else "application/octet-stream")
            put(MediaStore.Downloads.RELATIVE_PATH, relDir)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values)
            ?: throw PushException("write",
                "could not create $relDir/$name in Downloads")
        try {
            val out = resolver.openOutputStream(uri)
                ?: throw PushException("write",
                    "could not open $relDir/$name for writing")
            out.use { output ->
                FileInputStream(src).use { it.copyTo(output) }
            }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) { }
            throw e
        }
        var actual = name
        try {
            resolver.query(uri,
                arrayOf(MediaStore.Downloads.DISPLAY_NAME),
                null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getString(0)?.takeIf { it.isNotBlank() }
                        ?.let { actual = it }
                }
            }
        } catch (_: Exception) { }
        return WriteResult("$relDir/$actual", quarantine, uri)
    }

    private fun appFileWrite(src: File, dest: File,
                             nonce: String): WriteResult {
        val parent = dest.parentFile
            ?: throw PushException("write", "bad destination ${dest.path}")
        parent.mkdirs()
        var quarantine: String? = null
        if (dest.exists()) {
            val qDir = File(parent, ".quarantine").apply { mkdirs() }
            val backup = File(qDir, "${timestamp()}-${dest.name}")
            if (!dest.renameTo(backup)) {
                dest.copyTo(backup, overwrite = false)
                dest.delete()
            }
            quarantine = backup.absolutePath
        }
        val tmp = File(parent, ".push-$nonce.part")
        src.copyTo(tmp, overwrite = true)
        if (!tmp.renameTo(dest)) {
            tmp.copyTo(dest, overwrite = true)
            tmp.delete()
        }
        return WriteResult(dest.absolutePath, quarantine, null)
    }

    private fun shellWrite(ctx: Context, assembled: File, req: Request,
                           target: String): WriteResult {
        val dir = target.substringBeforeLast('/', "")
        if (dir.isEmpty() || target.endsWith("/")) {
            throw PushException("write", "bad target path '$target'")
        }
        val staged = mediaStoreWrite(ctx, assembled,
            ".push-${req.nonce}-${req.name}", "Download/MuseBridge")
        val stagedPath = "/sdcard/" + staged.path
        val quarantinePath =
            "$dir/.quarantine/${timestamp()}-${req.name}"
        try {
            val cmd = "mkdir -p ${q(dir)} && " +
                "if [ -e ${q(target)} ]; then " +
                "mkdir -p ${q("$dir/.quarantine")} && " +
                "mv ${q(target)} ${q(quarantinePath)} && " +
                "echo PUSH_QUARANTINED; fi && " +
                "cp ${q(stagedPath)} ${q(target)} && " +
                "sha256sum ${q(target)}"
            val (out, _) = runShell(ctx, cmd, "write")
            if (!out.lowercase().contains(req.sha256)) {
                throw PushException("write",
                    "shell copy did not verify: ${out.take(200)}")
            }
            return WriteResult(target,
                if (out.contains("PUSH_QUARANTINED")) quarantinePath
                else null, null)
        } finally {
            staged.uri?.let {
                try { ctx.contentResolver.delete(it, null, null) }
                catch (_: Exception) { }
            }
        }
    }

    // ------------------------------------------------------------- apk --

    private fun installApk(ctx: Context, base: String, token: String,
                           req: Request, apk: File): JSONObject {
        val pm = ctx.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28)
            PackageManager.GET_SIGNING_CERTIFICATES
        else @Suppress("DEPRECATION") PackageManager.GET_SIGNATURES
        val archive = pm.getPackageArchiveInfo(apk.absolutePath, flags)
            ?: throw PushException("apk_verify", "not a valid APK")
        val pkg = archive.packageName
            ?: throw PushException("apk_verify", "APK has no package name")
        val versionCode = if (Build.VERSION.SDK_INT >= 28)
            archive.longVersionCode
        else @Suppress("DEPRECATION") archive.versionCode.toLong()
        val archiveCerts = signerDigests(archive, includeHistory = false)
        if (archiveCerts.isEmpty()) {
            throw PushException("apk_verify", "APK has no signing certificate")
        }
        val installed = try {
            pm.getPackageInfo(pkg, flags)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        }
        if (installed != null) {
            val installedCerts =
                signerDigests(installed, includeHistory = true)
            if (archiveCerts.intersect(installedCerts).isEmpty()) {
                throw PushException("apk_verify",
                    "signing certificate does not match installed $pkg")
            }
        }
        // Provisional done: a self-update kills this process, so
        // the final done may never be writable. Caller confirms
        // by installed version when final does not arrive.
        writeNode(base, "done", token, baseDone(req, ok = true,
            final = false)
            .put("installing", true)
            .put("package", pkg)
            .put("version_code", versionCode)
            .put("fresh_install", installed == null))

        var shellError: String? = null
        if (PowerMode.shizukuGranted() || PowerMode.adbConnected(ctx)) {
            val staged = mediaStoreWrite(ctx, apk,
                ".push-${req.nonce}.apk", "Download/MuseBridge")
            try {
                val (out, via) = runShell(ctx,
                    "pm install -r -d -t --user 0 " +
                        q("/sdcard/" + staged.path),
                    "apk_install")
                if (out.contains("Success")) {
                    return JSONObject()
                        .put("package", pkg)
                        .put("version_code", versionCode)
                        .put("version_name", archive.versionName ?: "")
                        .put("fresh_install", installed == null)
                        .put("install_via", via)
                }
                shellError = out.take(200)
            } catch (e: Exception) {
                shellError = e.message
            } finally {
                staged.uri?.let {
                    try { ctx.contentResolver.delete(it, null, null) }
                    catch (_: Exception) { }
                }
            }
            BridgeLog.add(ctx,
                "Push APK shell install failed ($shellError), " +
                    "trying PackageInstaller")
        }
        return packageInstallerInstall(
            ctx, pm, apk, pkg, versionCode, archive.versionName ?: "",
            installed == null, shellError)
    }

    private fun packageInstallerInstall(
        ctx: Context, pm: PackageManager, apk: File, pkg: String,
        versionCode: Long, versionName: String, fresh: Boolean,
        shellError: String?
    ): JSONObject {
        if (!pm.canRequestPackageInstalls()) {
            throw PushException("apk_install",
                "install permission not granted" +
                    (shellError?.let { " (shell: $it)" } ?: ""))
        }
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(pkg)
        if (Build.VERSION.SDK_INT >= 31) {
            try {
                params.setRequireUserAction(
                    PackageInstaller.SessionParams
                        .USER_ACTION_NOT_REQUIRED)
            } catch (_: Exception) { }
        }
        val sessionId = installer.createSession(params)
        val session = installer.openSession(sessionId)
        var committed = false
        try {
            session.openWrite("base.apk", 0, apk.length()).use { out ->
                FileInputStream(apk).use { it.copyTo(out) }
                session.fsync(out)
            }
            val intent = Intent(ctx, UpdateChecker.InstallReceiver::class.java)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= 31)
                    PendingIntent.FLAG_MUTABLE else 0)
            val pending = PendingIntent.getBroadcast(
                ctx, sessionId, intent, flags)
            val commitAt = System.currentTimeMillis()
            session.commit(pending.intentSender)
            committed = true
            // No synchronous result without a manifest receiver of
            // our own: poll the installed package instead. User
            // confirmation (when the system asks) happens through
            // the existing InstallReceiver.
            val deadline = commitAt + 5 * 60_000L
            while (System.currentTimeMillis() < deadline) {
                val info = try {
                    pm.getPackageInfo(pkg, 0)
                } catch (_: PackageManager.NameNotFoundException) {
                    null
                }
                if (info != null &&
                    info.lastUpdateTime >= commitAt - 5000) {
                    return JSONObject()
                        .put("package", pkg)
                        .put("version_code", versionCode)
                        .put("version_name", versionName)
                        .put("fresh_install", fresh)
                        .put("install_via", "package_installer")
                }
                Thread.sleep(2000)
            }
            throw PushException("apk_install",
                "install_not_confirmed (user confirmation may be " +
                    "pending on the phone)" +
                    (shellError?.let { " (shell: $it)" } ?: ""))
        } finally {
            if (!committed) {
                try { session.abandon() } catch (_: Exception) { }
            }
            try { session.close() } catch (_: Exception) { }
        }
    }

    private fun signerDigests(info: PackageInfo,
                              includeHistory: Boolean): Set<String> {
        if (Build.VERSION.SDK_INT >= 28) {
            val signing = info.signingInfo ?: return emptySet()
            val sigs = mutableListOf<android.content.pm.Signature>()
            signing.apkContentsSigners?.let { sigs.addAll(it) }
            if (includeHistory) {
                signing.signingCertificateHistory?.let { sigs.addAll(it) }
            }
            return sigs.map { sha256Hex(it.toByteArray()) }.toSet()
        }
        @Suppress("DEPRECATION")
        return info.signatures?.map { sha256Hex(it.toByteArray()) }
            ?.toSet() ?: emptySet()
    }

    // ----------------------------------------------------------- shell --

    private fun runShell(ctx: Context, command: String,
                         step: String): Pair<String, String> {
        val (out, via) = when {
            PowerMode.shizukuGranted() ->
                PowerMode.shizukuShell(ctx, command) to "shizuku"
            PowerMode.adbConnected(ctx) ->
                AdbClient.shell(ctx, command) to "adb"
            else -> throw PushException(step,
                "no Shizuku/ADB shell available for this target — " +
                    "no SSH/Firebase fallback")
        }
        if (out.startsWith("ERROR")) {
            throw PushException(step, out.take(300))
        }
        return out to via
    }

    private fun q(path: String): String =
        "'" + path.replace("'", "'\\''") + "'"

    // -------------------------------------------------------- firebase --

    private fun baseDone(req: Request, ok: Boolean,
                         final: Boolean): JSONObject = JSONObject()
        .put("ok", ok).put("final", final)
        .put("transfer_id", req.nonce)
        .put("name", req.name).put("size", req.size)
        .put("sha256", req.sha256).put("kind", req.kind)
        .put("ts", nowSec())

    private fun writeState(base: String, token: String, req: Request,
                           state: String,
                           extra: JSONObject? = null) {
        val obj = JSONObject()
            .put("state", state)
            .put("transfer_id", req.nonce)
            .put("name", req.name).put("size", req.size)
            .put("kind", req.kind).put("ts", nowSec())
        if (extra != null) {
            val keys = extra.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                obj.put(k, extra.get(k))
            }
        }
        writeNode(base, "state", token, obj)
    }

    /** Clean cancelled state: no error field, done carries
     *  cancelled=true so the caller exits calmly. */
    private fun cancelled(ctx: Context, base: String, token: String,
                          req: Request) {
        writeState(base, token, req, "cancelled")
        writeNode(base, "done", token,
            baseDone(req, ok = false, final = true)
                .put("cancelled", true))
        BridgeLog.add(ctx, "Push cancelled: ${req.name}")
    }

    private fun fail(ctx: Context, base: String, token: String,
                     req: Request, step: String, message: String) {
        val error = "$step: $message"
        writeState(base, token, req, "failed",
            JSONObject().put("error", error))
        writeNode(base, "done", token,
            baseDone(req, ok = false, final = true)
                .put("error", error))
        BridgeLog.add(ctx, "Push failed: ${req.name} — $error")
    }

    private fun writeNode(base: String, node: String, token: String,
                          obj: JSONObject): Boolean {
        val body = JSONObject.quote(BridgeCrypto.encrypt(
            token, obj.toString().toByteArray(Charsets.UTF_8)))
        for (attempt in 1..3) {
            if (fbPut("$base/$node.json", body)) return true
            Thread.sleep(500L * attempt)
        }
        return false
    }

    private fun parseEnc(raw: String, token: String): JSONObject? {
        return try {
            val value = org.json.JSONTokener(raw.trim()).nextValue()
                as? String ?: return null
            JSONObject(String(
                BridgeCrypto.decrypt(token, value), Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun fbPut(url: String, body: String): Boolean {
        return try {
            val conn = (URL(FirebaseRest.silentUrl("PUT", url))
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use {
                it.write(body.toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        } catch (_: Exception) {
            false
        }
    }

    private fun fbGet(url: String): String? {
        return try {
            val conn = (URL(url).openConnection()
                as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
            }
            val text = if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else null
            conn.disconnect()
            text?.trim()
        } catch (_: Exception) {
            null
        }
    }

    // ----------------------------------------------------------- misc --

    private fun isMetered(ctx: Context): Boolean = try {
        ctx.getSystemService(ConnectivityManager::class.java)
            .isActiveNetworkMetered
    } catch (_: Exception) {
        false
    }

    private fun nowSec(): Long = System.currentTimeMillis() / 1000

    private fun timestamp(): String =
        SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(262144)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
