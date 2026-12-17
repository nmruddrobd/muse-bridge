package com.musebridge.muse_bridge

import android.content.Context
import android.util.Base64
import org.json.JSONObject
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
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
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

    /** Download a whole file in 48 KB chunks. Returns total bytes. */
    fun downloadToStream(ctx: Context, path: String, out: OutputStream,
                         onProgress: (Long, Long) -> Unit = { _, _ -> }): Long {
        var offset = 0L
        var total = -1L
        while (true) {
            val r = request(ctx, "download_chunk", path, JSONObject()
                .put("offset", offset).put("len", CHUNK))
            total = r.optLong("size", total)
            val data = Base64.decode(r.optString("data_b64"), Base64.DEFAULT)
            out.write(data)
            offset += data.size
            onProgress(offset, total)
            if (r.optBoolean("eof") || data.isEmpty()) break
        }
        out.flush()
        return offset
    }

    /** Upload a stream: hash pass is the caller's job (it owns the
     *  source); here we stream chunks and commit with that hash. */
    fun uploadStream(ctx: Context, path: String, size: Long, sha256: String,
                     openStream: () -> InputStream, overwrite: Boolean,
                     onProgress: (Long, Long) -> Unit = { _, _ -> }) {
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

    fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}
