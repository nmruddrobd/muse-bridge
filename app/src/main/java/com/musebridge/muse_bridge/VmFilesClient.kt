package com.musebridge.muse_bridge

import android.content.Context
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** Client for the VM files watcher (tools/vmfiles.py in the Muse VM).
 *
 *  The app writes an enc1-encrypted, HMAC-signed request under
 *  s/<sha256(token)>/vmfiles/req/<id>.json in the user's own Firebase;
 *  the watcher in the VM answers under resp/<id>.json and keeps a
 *  heartbeat in presence.json. The signing key is per Muse account and
 *  separate from the pair token, so a stolen pair alone cannot read or
 *  change VM files. All calls block: use from a worker thread. */
object VmFilesClient {

    class VmFilesException(message: String) : Exception(message)

    private const val CHUNK = 49152
    // Owner rule: a file over 500 KB is a large file. Its bytes go
    // via the Drive lane (enc2 chunks, same as BulkTransfer) in both
    // directions, never through Firebase chunks; only known-small
    // files (<= 500 KB) may use Firebase. Metadata (list/search/
    // delta) always stays on Firebase.
    private const val DRIVE_THRESHOLD = 500L * 1024
    private const val DRIVE_CHUNK_BYTES = 32L * 1024 * 1024
    private const val REQUEST_TIMEOUT_MS = 20_000L
    private const val POLL_MS = 400L

    // ------------------------------------------------------------- keys --

    /** Label of the Muse account the owner picked, same source the
     *  Connect Muse page uses; falls back to the default label. */
    fun activeLabel(ctx: Context): String =
        Store.get(ctx, Store.K_SELECTED_CALLER)?.takeIf { it.isNotBlank() }
            ?: "Muse"

    fun displayName(ctx: Context, label: String = activeLabel(ctx)): String {
        val raw = Store.get(ctx, Store.K_CALLER_NAMES) ?: return label
        return try {
            JSONObject(raw).optString(label).takeIf { it.isNotBlank() } ?: label
        } catch (_: Exception) {
            label
        }
    }

    private fun keyMap(ctx: Context): JSONObject {
        val raw = Store.get(ctx, Store.K_VMFILES_KEYS) ?: return JSONObject()
        return try { JSONObject(raw) } catch (_: Exception) { JSONObject() }
    }

    fun keyFor(ctx: Context, label: String = activeLabel(ctx)): String? =
        keyMap(ctx).optString(label).takeIf { it.isNotBlank() }

    fun hasKey(ctx: Context): Boolean = keyFor(ctx) != null

    /** Create (or replace) the VM files key for the active account.
     *  The owner gives the new key to that Muse once; the old key stops
     *  working as soon as the watcher config holds the new one. */
    fun generateKey(ctx: Context, label: String = activeLabel(ctx)): String {
        val bytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val key = bytes.joinToString("") { "%02x".format(it) }
        val map = keyMap(ctx)
        map.put(label, key)
        Store.put(ctx, Store.K_VMFILES_KEYS, map.toString())
        return key
    }

    fun rotateKey(ctx: Context): String = generateKey(ctx)

    // --------------------------------------------------------- transport --

    private fun token(ctx: Context): String =
        Store.get(ctx, Store.K_MUSE_TOKEN)?.takeIf { it.isNotBlank() }
            ?: throw VmFilesException("No Muse pair yet — finish Connect Muse first.")

    private fun vmUrl(ctx: Context, node: String): String {
        val fb = Store.get(ctx, Store.K_FB_URL)?.trimEnd('/')
            ?.takeIf { it.isNotBlank() }
            ?: throw VmFilesException("Firebase is not set up yet.")
        return "$fb/s/${BridgeClient.sha256Hex(token(ctx))}/vmfiles/$node.json"
    }

    private fun http(method: String, url: String, body: String? = null): String? {
        // Firebase drops connections sometimes (seen live); retry those,
        // but a real HTTP answer is final.
        var last: Exception? = null
        for (attempt in 0..3) {
            try {
                return httpOnce(method, url, body)
            } catch (e: VmFilesException) {
                throw e
            } catch (e: Exception) {
                last = e
                Thread.sleep(600L * (attempt + 1))
            }
        }
        throw last ?: VmFilesException("Firebase unreachable")
    }

    private fun httpOnce(method: String, url: String, body: String? = null): String? {
        val conn = (URL(FirebaseRest.silentUrl(method, url))
            .openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 8000
            readTimeout = 15000
            if (body != null) {
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
            }
        }
        try {
            if (body != null) {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val text = try {
                (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.readText()
            } catch (_: Exception) {
                null
            }
            if (code !in 200..299) {
                throw VmFilesException("Firebase answered HTTP $code" +
                    (if (text.isNullOrBlank()) "" else ": ${text.take(160)}"))
            }
            return text
        } finally {
            conn.disconnect()
        }
    }

    /** Canonical params JSON matching Python
     *  json.dumps(params, sort_keys=True, separators=(",", ":"),
     *  ensure_ascii=False) for the flat string/int/bool params we send. */
    fun canonicalParams(params: JSONObject): String {
        val keys = params.keys().asSequence().sorted().toList()
        val sb = StringBuilder("{")
        keys.forEachIndexed { i, k ->
            if (i > 0) sb.append(',')
            sb.append(quote(k)).append(':')
            when (val v = params.get(k)) {
                is String -> sb.append(quote(v))
                is Boolean -> sb.append(if (v) "true" else "false")
                is Int, is Long -> sb.append(v.toString())
                else -> sb.append(quote(v.toString()))
            }
        }
        return sb.append('}').toString()
    }

    private fun quote(s: String): String {
        val sb = StringBuilder("\"")
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else -> if (c.code < 0x20) sb.append("\\u%04x".format(c.code))
                        else sb.append(c)
            }
        }
        return sb.append('"').toString()
    }

    private fun hmacHex(key: String, data: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return mac.doFinal(data.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun randomHex(bytes: Int): String =
        ByteArray(bytes).also { SecureRandom().nextBytes(it) }
            .joinToString("") { "%02x".format(it) }

    /** Aggregate routing (500 KB Drive rule): a batch/window whose
     *  total is over 500 KB, or that contains any unknown size
     *  (<= 0 means the list could not confirm it), travels via
     *  Drive as a whole — never file-by-file over Firebase. */
    fun aggregateForceDrive(sizes: Collection<Long>): Boolean {
        var total = 0L
        for (size in sizes) {
            if (size <= 0L) return true
            total += size
            if (total > DRIVE_THRESHOLD) return true
        }
        return false
    }

    // ------------------------------------------------------------ calls --

    /** True when the watcher heartbeat is fresher than 120 seconds —
     *  the same stale rule as phone presence. Never fake green. */
    fun presenceFresh(ctx: Context): Boolean {
        return try {
            val raw = http("GET", vmUrl(ctx, "presence")) ?: return false
            if (raw == "null") return false
            val plain = BridgeCrypto.decrypt(token(ctx),
                org.json.JSONTokener(raw).nextValue() as String)
            val at = JSONObject(String(plain, Charsets.UTF_8)).optLong("at", 0)
            val atSec = if (at > 10_000_000_000L) at / 1000 else at
            atSec > 0 && (System.currentTimeMillis() / 1000 - atSec) < 120
        } catch (_: Exception) {
            false
        }
    }

    /** Send one signed request and wait for the watcher's answer.
     *  Returns the result object; throws VmFilesException with the
     *  watcher's own error text (secret_read_only, exists, …). */
    fun request(ctx: Context, op: String, path: String,
                params: JSONObject = JSONObject(),
                timeoutMs: Long = REQUEST_TIMEOUT_MS): JSONObject {
        val key = keyFor(ctx)
            ?: throw VmFilesException("No VM files key yet.")
        val nonce = randomHex(8)
        val ts = System.currentTimeMillis() / 1000
        val canonical = op + "\n" + path + "\n" + canonicalParams(params) +
            "\n" + nonce + "\n" + ts
        val req = JSONObject()
            .put("op", op)
            .put("path", path)
            .put("params", params)
            .put("nonce", nonce)
            .put("ts", ts)
            .put("sig", hmacHex(key, canonical))
        val id = randomHex(8)
        val body = JSONObject.quote(
            BridgeCrypto.encrypt(token(ctx), req.toString().toByteArray(Charsets.UTF_8)))
        try {
            http("PUT", vmUrl(ctx, "req/$id"), body)
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                Thread.sleep(POLL_MS)
                val raw = try {
                    http("GET", vmUrl(ctx, "resp/$id"))
                } catch (_: Exception) {
                    null
                }
                if (raw.isNullOrBlank() || raw == "null") continue
                val plain = BridgeCrypto.decrypt(token(ctx),
                    org.json.JSONTokener(raw).nextValue() as String)
                val resp = JSONObject(String(plain, Charsets.UTF_8))
                if (!resp.optBoolean("ok")) {
                    throw VmFilesException(
                        resp.optString("error").ifBlank { "watcher_error" })
                }
                return resp.optJSONObject("result") ?: JSONObject()
            }
            throw VmFilesException(
                "The VM watcher did not answer. It may be offline.")
        } finally {
            try { http("DELETE", vmUrl(ctx, "resp/$id")) } catch (_: Exception) { }
            try { http("DELETE", vmUrl(ctx, "req/$id")) } catch (_: Exception) { }
        }
    }

    // -------------------------------------------------------- pagination --

    /** True when the watcher's metadata byte budget trimmed this
     *  list/delta/search response. A trimmed page is a prefix: only
     *  continue from next_offset, and a trimmed delta is partial —
     *  never apply it, fall back to list pages instead. */
    fun isPaginated(r: JSONObject): Boolean = r.optBoolean("paginated")

    /** Server offset of the next list page, or null when this page
     *  completes the folder. Uses the watcher's next_offset when
     *  present: a budget-trimmed page is shorter than the requested
     *  limit, so offset + limit would skip entries. Old watchers
     *  without it fall back to offset + entries received. A page
     *  that makes no progress returns null instead of looping. */
    fun nextOffset(r: JSONObject, entriesInPage: Int): Int? {
        if (entriesInPage <= 0) return null
        val offset = r.optInt("offset", 0)
        val next = if (r.has("next_offset")) r.optInt("next_offset")
            else offset + entriesInPage
        val total = r.optInt("total", -1)
        if (next <= offset) return null
        if (total >= 0 && next >= total) return null
        if (total < 0 && !r.optBoolean("truncated") &&
            !r.optBoolean("paginated")) return null
        return next
    }

    /** List a whole folder, following next_offset page by page.
     *  For callers that must not silently miss entries (picker
     *  destinations, recursive transfer): one capped or trimmed
     *  page would drop the rest. Returns the first response with
     *  "entries" replaced by every page concatenated (children,
     *  storage, etag stay from page one); "truncated"/"paginated"
     *  stay true only if [maxEntries] stopped the walk early or a
     *  page made no progress. Blocking: worker thread only. */
    fun listAll(ctx: Context, path: String, params: JSONObject,
                timeoutMs: Long = REQUEST_TIMEOUT_MS,
                maxEntries: Int = Int.MAX_VALUE): JSONObject {
        var offset = params.optInt("offset", 0)
        var first: JSONObject? = null
        var lastNext = offset
        var complete = false
        val all = org.json.JSONArray()
        var pages = 0
        while (pages < 10_000) {  // safety bound, never a silent cap
            val p = JSONObject(params.toString()).put("offset", offset)
            if (pages > 0) p.put("depth", 1)  // preload is page-one only
            val r = request(ctx, "list", path, p, timeoutMs)
            if (first == null) first = r
            val arr = r.optJSONArray("entries")
            val count = arr?.length() ?: 0
            if (arr != null) for (i in 0 until count) all.put(arr.opt(i))
            pages++
            lastNext = offset + count
            val next = nextOffset(r, count)
            if (next == null) {
                complete = count > 0 || r.optInt("total", -1) == 0
                break
            }
            lastNext = next
            if (all.length() >= maxEntries) break
            offset = next
        }
        return first!!.put("entries", all)
            .put("truncated", !complete)
            .put("paginated", !complete)
            .put("next_offset", lastNext)
    }

    /** Download a whole file. Routing law (500 KB Drive rule):
     *  known > 500 KB, unknown size, or [forceDrive] (aggregate
     *  batch/window) -> Drive lane only; known <= 500 KB may use
     *  48 KB Firebase chunks. Unknown never errors and never
     *  guesses Firebase: the watcher stats the file itself inside
     *  drive_download and reports the real size back. If the
     *  bridge script (Drive lane) is not set up, a Drive-routed
     *  download fails with a clear error instead of falling back
     *  to Firebase chunks. [onStatus] names the lane honestly for
     *  the progress UI. Returns total bytes. */
    fun downloadToStream(ctx: Context, path: String, out: OutputStream,
                         onStatus: (String) -> Unit = {},
                         forceDrive: Boolean = false,
                         onProgress: (Long, Long) -> Unit = { _, _ -> }): Long {
        var size = try {
            request(ctx, "stat", path).optLong("size", -1)
        } catch (_: Exception) { -1L }
        if (size < 0) {
            // One retry: a raced/transient stat must not push a
            // known-small file onto Drive, but a still-unknown
            // size routes Drive, never Firebase.
            size = try {
                request(ctx, "stat", path).optLong("size", -1)
            } catch (_: Exception) { -1L }
        }
        if (forceDrive || size < 0 || size > DRIVE_THRESHOLD) {
            if (scriptUrl(ctx) == null) {
                throw VmFilesException(
                    "This download must travel via Google Drive " +
                    "(over 500 KB, unknown size, or part of a large " +
                    "batch) — but the bridge script is not set up " +
                    "yet. Finish the Bridge Setup in Settings, then " +
                    "try again. It will not be sent over Firebase.")
            }
            onStatus("via Google Drive")
            return downloadViaDrive(ctx, path, size, out, onProgress)
        }
        onStatus("via Firebase")
        return downloadViaFirebase(ctx, path, out, onProgress)
    }

    private fun scriptUrl(ctx: Context): String? =
        Store.get(ctx, Store.K_SCRIPT_URL)?.takeIf { it.isNotBlank() }

    private fun downloadViaFirebase(ctx: Context, path: String,
                                    out: OutputStream,
                                    onProgress: (Long, Long) -> Unit): Long {
        var offset = 0L
        var total = -1L
        while (true) {
            val r = request(ctx, "download_chunk", path, JSONObject()
                .put("offset", offset).put("len", CHUNK))
            total = r.optLong("size", total)
            if (total > DRIVE_THRESHOLD) {
                // Size grew (or stat lied) after the lane was chosen:
                // stop before writing, never stream a large file
                // through Firebase.
                throw VmFilesException(
                    "This file is larger than 500 KB, so it must " +
                    "travel via Google Drive. The Firebase download " +
                    "was stopped.")
            }
            val data = Base64.decode(r.optString("data_b64"), Base64.DEFAULT)
            out.write(data)
            offset += data.size
            onProgress(offset, total)
            if (r.optBoolean("eof") || data.isEmpty()) break
        }
        out.flush()
        return offset
    }

    /** Upload a stream. Routing law (500 KB Drive rule): known
     *  > 500 KB or [forceDrive] (aggregate batch) -> Drive lane;
     *  known <= 500 KB may use Firebase chunks. Unknown size
     *  (size < 0 or no hash) never errors and never guesses: the
     *  stream is spooled to a local temp file first — local disk
     *  is free, Firebase is not — measured and hashed there, then
     *  routed by the measured size. A Drive-routed upload with
     *  no bridge script fails clearly, never via Firebase. */
    fun uploadStream(ctx: Context, path: String, size: Long, sha256: String,
                     openStream: () -> InputStream, overwrite: Boolean,
                     onStatus: (String) -> Unit = {},
                     forceDrive: Boolean = false,
                     onProgress: (Long, Long) -> Unit = { _, _ -> }) {
        if (size < 0 || sha256.isBlank()) {
            val spool = File(ctx.cacheDir,
                "vmf_spool_${randomHex(6)}.bin")
            try {
                val digest = MessageDigest.getInstance("SHA-256")
                var measured = 0L
                openStream().use { input ->
                    FileOutputStream(spool).use { output ->
                        val buf = ByteArray(262144)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            digest.update(buf, 0, n)
                            measured += n
                        }
                    }
                }
                val measuredSha = digest.digest()
                    .joinToString("") { "%02x".format(it) }
                uploadStream(ctx, path, measured, measuredSha,
                    openStream = { FileInputStream(spool) },
                    overwrite = overwrite, onStatus = onStatus,
                    forceDrive = forceDrive, onProgress = onProgress)
            } finally {
                spool.delete()
            }
            return
        }
        if (forceDrive || size > DRIVE_THRESHOLD) {
            if (scriptUrl(ctx) == null) {
                throw VmFilesException(
                    "This upload must travel via Google Drive " +
                    "(over 500 KB or part of a large batch) — but " +
                    "the bridge script is not set up yet. Finish " +
                    "the Bridge Setup in Settings, then try again. " +
                    "It will not be sent over Firebase.")
            }
            onStatus("via Google Drive")
            uploadViaDrive(ctx, path, size, sha256, openStream, overwrite,
                onProgress)
            return
        }
        onStatus("via Firebase")
        uploadViaFirebase(ctx, path, size, sha256, openStream, overwrite,
            onProgress)
    }

    private fun uploadViaFirebase(ctx: Context, path: String, size: Long,
                                  sha256: String,
                                  openStream: () -> InputStream,
                                  overwrite: Boolean,
                                  onProgress: (Long, Long) -> Unit) {
        val begin = request(ctx, "upload_begin", path, JSONObject()
            .put("size", size).put("sha256", sha256))
        val uploadId = begin.optString("upload_id")
        if (uploadId.isBlank()) throw VmFilesException("upload_begin failed")
        try {
            openStream().use { input ->
                val buf = ByteArray(CHUNK)
                var offset = 0L
                while (true) {
                    var filled = 0
                    while (filled < buf.size) {
                        val n = input.read(buf, filled, buf.size - filled)
                        if (n < 0) break
                        filled += n
                    }
                    if (filled == 0) break
                    request(ctx, "upload_chunk", path, JSONObject()
                        .put("upload_id", uploadId)
                        .put("offset", offset)
                        .put("data_b64", Base64.encodeToString(
                            buf.copyOf(filled), Base64.NO_WRAP)))
                    offset += filled
                    onProgress(offset, size)
                    if (filled < buf.size) break
                }
            }
            request(ctx, "upload_commit", path, JSONObject()
                .put("upload_id", uploadId)
                .put("overwrite", overwrite))
        } catch (e: Exception) {
            try {
                request(ctx, "upload_abort", path,
                    JSONObject().put("upload_id", uploadId))
            } catch (_: Exception) { }
            throw e
        }
    }


    // ------------------------------------------------------ drive lane --
    // Reuses the existing bulk lane exactly: enc2 chunk encryption
    // (BridgeCrypto), DriveClient resumable upload via the owner's
    // Apps Script (drive_init/share/delete are owner-only, so the app
    // mints upload URLs and the watcher only PUTs ciphertext to them),
    // ack-then-delete. The watcher holds no Drive credentials.

    private fun driveTimeoutMs(size: Long): Long =
        maxOf(180_000L, size / (256L * 1024) * 1000L) // ~256 KB/s floor

    private fun downloadViaDrive(ctx: Context, path: String, size: Long,
                                 out: OutputStream,
                                 onProgress: (Long, Long) -> Unit): Long {
        val script = scriptUrl(ctx)
            ?: throw VmFilesException("Bridge script not set up")
        val token = token(ctx)
        // Unknown size: the watcher stats the file itself and only
        // needs at least as many resumable URLs as 32 MB chunks
        // (extra minted sessions simply expire unused). Start
        // small and escalate only if it answers too_many_chunks,
        // up to its 128-chunk / 4 GB ceiling.
        val urlCounts = if (size >= 0) {
            listOf(maxOf(1, ((size + DRIVE_CHUNK_BYTES - 1) /
                DRIVE_CHUNK_BYTES).toInt()))
        } else {
            listOf(4, 16, 64, 128)
        }
        var transferId = ""
        var result: JSONObject? = null
        var lastError: VmFilesException? = null
        for (count in urlCounts) {
            transferId = "vmf" + randomHex(10)
            val urls = (0 until count).map { idx ->
                DriveClient.initResumable(ctx, script, token,
                    "${transferId.take(16)}_$idx.bin")
            }
            try {
                result = request(ctx, "drive_download", path, JSONObject()
                    .put("transfer_id", transferId)
                    .put("upload_urls", urls.joinToString("\n")),
                    timeoutMs = driveTimeoutMs(maxOf(size,
                        count * DRIVE_CHUNK_BYTES)))
                break
            } catch (e: VmFilesException) {
                if (e.message != "too_many_chunks") throw e
                lastError = e
            }
        }
        val resultObj = result ?: throw (lastError
            ?: VmFilesException("drive_download failed"))
        val knownSize = resultObj.optLong("size", size)
        val chunks = resultObj.optJSONArray("chunks")
            ?: throw VmFilesException("drive_download returned no chunks")
        val whole = MessageDigest.getInstance("SHA-256")
        var done = 0L
        val fileIds = mutableListOf<String>()
        try {
            for (idx in 0 until chunks.length()) {
                val chunk = chunks.getJSONObject(idx)
                val fileId = chunk.optString("fileId")
                fileIds.add(fileId)
                val dlUrl = DriveClient.shareAnyone(ctx, script, token, fileId)
                val encTmp = File(ctx.cacheDir, "vmf_${transferId}_$idx.enc2")
                val decTmp = File(ctx.cacheDir, "vmf_${transferId}_$idx.dec")
                try {
                    downloadDriveFile(dlUrl, encTmp)
                    FileInputStream(encTmp).use { ein ->
                        FileOutputStream(decTmp).use { dout ->
                            BridgeCrypto.decryptStream(
                                token, transferId, idx, ein, dout)
                        }
                    }
                    if (sha256File(decTmp) != chunk.optString("sha256")) {
                        throw VmFilesException("Chunk $idx SHA-256 mismatch")
                    }
                    FileInputStream(decTmp).use { din ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = din.read(buf)
                            if (n < 0) break
                            out.write(buf, 0, n)
                            whole.update(buf, 0, n)
                            done += n
                            onProgress(done, knownSize)
                        }
                    }
                } finally {
                    encTmp.delete(); decTmp.delete()
                }
                // Ack: this chunk verified on the phone, delete from Drive.
                DriveClient.deletePermanent(ctx, script, token, fileId)
                fileIds.remove(fileId)
            }
        } catch (e: Exception) {
            for (fid in fileIds) {
                DriveClient.deletePermanent(ctx, script, token, fid)
            }
            throw e
        }
        out.flush()
        val expected = resultObj.optString("sha256")
        if (expected.isNotEmpty() &&
            whole.digest().joinToString("") { "%02x".format(it) } != expected) {
            throw VmFilesException("Final SHA-256 mismatch")
        }
        return done
    }

    private fun uploadViaDrive(ctx: Context, path: String, size: Long,
                               sha256: String,
                               openStream: () -> InputStream,
                               overwrite: Boolean,
                               onProgress: (Long, Long) -> Unit) {
        val script = scriptUrl(ctx)
            ?: throw VmFilesException("Bridge script not set up")
        val token = token(ctx)
        val transferId = "vmf" + randomHex(10)
        val chunksMeta = org.json.JSONArray()
        val fileIds = mutableListOf<String>()
        var done = 0L
        var idx = 0
        try {
            openStream().use { input ->
                while (done < size) {
                    val plainLen = minOf(DRIVE_CHUNK_BYTES, size - done)
                    val plainTmp = File(ctx.cacheDir,
                        "vmf_${transferId}_$idx.plain")
                    val encTmp = File(ctx.cacheDir,
                        "vmf_${transferId}_$idx.enc2")
                    try {
                        val digest = MessageDigest.getInstance("SHA-256")
                        var remaining = plainLen
                        FileOutputStream(plainTmp).use { pout ->
                            val buf = ByteArray(65536)
                            while (remaining > 0) {
                                val n = input.read(buf, 0,
                                    minOf(buf.size.toLong(), remaining)
                                        .toInt())
                                if (n < 0) throw VmFilesException(
                                    "Source ended early")
                                pout.write(buf, 0, n)
                                digest.update(buf, 0, n)
                                remaining -= n
                            }
                        }
                        FileInputStream(plainTmp).use { pin ->
                            FileOutputStream(encTmp).use { eout ->
                                BridgeCrypto.encryptStream(
                                    token, transferId, idx, pin, eout)
                            }
                        }
                        val baseDone = done
                        val uploadUrl = DriveClient.initResumable(
                            ctx, script, token,
                            "${transferId.take(16)}_$idx.bin")
                        val fileId = DriveClient.uploadFileResumable(
                            uploadUrl, encTmp,
                            onProgress = { up, tot ->
                                val ratio = if (tot > 0) {
                                    up.toDouble() / tot
                                } else 1.0
                                onProgress(
                                    baseDone + (plainLen * ratio).toLong(),
                                    size)
                            })
                        fileIds.add(fileId)
                        val dlUrl = DriveClient.shareAnyone(
                            ctx, script, token, fileId)
                        chunksMeta.put(JSONObject()
                            .put("fileId", fileId)
                            .put("url", dlUrl)
                            .put("sha256", digest.digest()
                                .joinToString("") { "%02x".format(it) })
                            .put("bytes", plainLen))
                    } finally {
                        plainTmp.delete(); encTmp.delete()
                    }
                    done += plainLen
                    onProgress(done, size)
                    idx++
                }
            }
            // Signal the watcher over Firebase; it pulls the chunks from
            // Drive (bulk_pull mechanism), verifies SHA, places the file
            // (quarantine backup on overwrite, secret dest refused).
            request(ctx, "drive_upload_commit", path, JSONObject()
                .put("transfer_id", transferId)
                .put("size", size)
                .put("sha256", sha256)
                .put("overwrite", overwrite)
                .put("chunks", chunksMeta.toString()),
                timeoutMs = driveTimeoutMs(size))
        } finally {
            // Ack-then-delete: chunks are deleted only after the watcher
            // confirmed placement (or on failure, as cleanup).
            for (fid in fileIds) {
                DriveClient.deletePermanent(ctx, script, token, fid)
            }
        }
    }

    private fun downloadDriveFile(url: String, dest: File) {
        var last: Exception? = null
        for (attempt in 0..4) {
            try {
                val conn = (URL(url).openConnection()
                    as HttpURLConnection).apply {
                    connectTimeout = 20_000
                    readTimeout = 120_000
                    setRequestProperty("User-Agent", "MuseBridge-VmFiles/1.0")
                }
                try {
                    if (conn.responseCode !in 200..299) {
                        throw VmFilesException(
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
                    return
                } finally {
                    conn.disconnect()
                }
            } catch (e: Exception) {
                last = e
                Thread.sleep(minOf(30_000L, 1000L * (1L shl attempt)))
            }
        }
        throw last ?: VmFilesException("Drive download failed")
    }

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

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
