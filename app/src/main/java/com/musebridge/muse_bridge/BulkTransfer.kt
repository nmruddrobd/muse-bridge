package com.musebridge.muse_bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.ConnectivityManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Bulk file transfer engine (Phone -> Muse via OAuth-free Drive lane).
 *  Uses 64 MB chunks on Wi-Fi (32 MB on metered networks), 1 MB enc2
 *  AEAD frames, 3-chunk sliding window (~192 MB max Drive quota), and
 *  permanent deletion as soon as Muse writes Firebase ack/<n>. */
object BulkTransfer {

    private const val CHUNK_UNMETERED = 64 * 1024 * 1024 // 64 MB
    private const val CHUNK_METERED = 32 * 1024 * 1024   // 32 MB
    private const val MAX_IN_FLIGHT = 3
    private const val APPROVAL_CHANNEL = "bulk_approval_v2"
    private const val APPROVAL_NOTIF_BASE = 8100

    private class PendingApproval(
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var approved: Boolean = false
    )

    private val approvals = ConcurrentHashMap<String, PendingApproval>()
    private val cancelledIds = ConcurrentHashMap.newKeySet<String>()
    private val activeTransferLock = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var approvedUntilMs: Long = 0L

    fun hasPendingApproval(transferId: String): Boolean = approvals.containsKey(transferId)

    /** One Drive transfer at a time across bulk pull and push
     *  receive: they share the approval overlay and the persisted
     *  orphan-cleanup list. */
    fun tryBeginTransfer(): Boolean =
        activeTransferLock.compareAndSet(false, true)

    fun endTransfer() {
        activeTransferLock.set(false)
    }

    /** Persist Drive chunk ids so a crash/kill mid-transfer is
     *  cleaned up by cleanupOrphans on next start. */
    fun persistInFlightIds(ctx: Context, fileIds: Collection<String>) =
        persistInFlight(ctx, fileIds)

    fun clearPersistedIds(ctx: Context) =
        Store.remove(ctx, Store.K_BULK_STATE)

    fun allowSession(minutes: Int = 15) {
        approvedUntilMs = System.currentTimeMillis() + minutes * 60_000L
    }

    fun clearSession() {
        approvedUntilMs = 0L
    }

    @Volatile var activeProgress: String? = null
        private set

    fun resolveApproval(ctx: Context, transferId: String, approved: Boolean) {
        approvals[transferId]?.let { p ->
            p.approved = approved
            p.latch.countDown()
        }
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.cancel(APPROVAL_NOTIF_BASE + (transferId.hashCode() and 0xFF))
    }

    fun cancel(transferId: String) {
        cancelledIds.add(transferId)
        approvals[transferId]?.let { p ->
            p.approved = false
            p.latch.countDown()
        }
    }

    /** Deletes any leftover Drive fileIds persisted before a crash/kill. */
    fun cleanupOrphans(ctx: Context) {
        val raw = Store.get(ctx, Store.K_BULK_STATE) ?: return
        val scriptUrl = Store.get(ctx, Store.K_SCRIPT_URL) ?: return
        val token = Store.get(ctx, Store.K_MUSE_TOKEN) ?: return
        try {
            val obj = JSONObject(raw)
            val ids = obj.optJSONArray("fileIds") ?: return
            val remaining = mutableListOf<String>()
            for (i in 0 until ids.length()) {
                val fid = ids.optString(i)
                if (fid.isNotEmpty() && !DriveClient.deletePermanent(ctx, scriptUrl, token, fid)) {
                    remaining.add(fid)
                }
            }
            if (remaining.isEmpty()) Store.remove(ctx, Store.K_BULK_STATE)
            else persistInFlight(ctx, remaining)
        } catch (_: Exception) {
        }
    }

    /** Streams [totalSize] bytes from [rawStream] (e.g. 127.0.0.1:8766/bulk/feed)
     *  into encrypted Drive chunks with user approval and Firebase signaling. */
    fun handleFeed(
        ctx: Context,
        transferId: String,
        fileName: String,
        totalSize: Long,
        totalSha256: String,
        rawStream: InputStream,
        onStatus: ((String) -> Unit)? = null
    ): String {
        val fbUrl = Store.get(ctx, Store.K_FB_URL)?.trimEnd('/')
            ?: return "ERROR Firebase not ready"
        val scriptUrl = Store.get(ctx, Store.K_SCRIPT_URL)
            ?: return "ERROR Bridge script not set up"
        val token = Store.get(ctx, Store.K_MUSE_TOKEN)
            ?: return "ERROR Muse token missing"
        if (totalSize <= 0L) return "ERROR empty transfer"
        if (!Regex("^[A-Za-z0-9_-]{8,64}$").matches(transferId)) return "ERROR invalid transferId"
        if (Store.get(ctx, Store.K_BRIDGE_ON) != "1") return "ERROR bridge is off"
        if (!tryBeginTransfer()) {
            return "ERROR another bulk transfer is already running"
        }

        val space = sha256Hex(token.toByteArray(Charsets.UTF_8))
        val base = "$fbUrl/s/$space/bulk/$transferId"
        val metered = isMetered(ctx)
        val chunkSize = if (metered) CHUNK_METERED else CHUNK_UNMETERED
        val totalChunks = ((totalSize + chunkSize - 1L) / chunkSize).toInt()

        fbPut("$base/state.json", "\"pending\"")
        val approved = try {
            awaitApproval(
                ctx, transferId, fileName, totalSize, totalSha256.take(12), metered,
                titleLabel = "Muse is requesting a file from your phone")
        } catch (e: Exception) {
            endTransfer()
            throw e
        }
        if (!approved) {
            endTransfer()
            fbPut("$base/state.json", "\"cancelled\"")
            return "CANCELLED by user on phone"
        }
        fbPut("$base/state.json", "\"approved\"")

        val metaJson = JSONObject()
            .put("name", File(fileName).name)
            .put("size", totalSize)
            .put("chunks", totalChunks)
            .put("sha256", totalSha256)
            .put("dir", "pull")
            .put("chunkSize", chunkSize)
            .toString()
        fbPut("$base/meta.json", jsonStr(BridgeCrypto.encrypt(token, metaJson.toByteArray(Charsets.UTF_8))))
        fbPut("$base/state.json", "\"running\"")

        val inFlight = LinkedHashMap<Int, String>() // chunkIdx -> Drive fileId
        val tmpEnc = File(ctx.cacheDir, "bulk_${transferId.take(12)}.enc2")
        var bytesDone = 0L
        val startedAt = System.currentTimeMillis()

        try {
            for (idx in 0 until totalChunks) {
                if (isCancelled(ctx, base, transferId)) {
                    throw InterruptedException("Cancelled")
                }
                while (inFlight.size >= MAX_IN_FLIGHT) {
                    val oldest = inFlight.entries.first()
                    waitAndDeleteAck(ctx, base, scriptUrl, token, oldest.key, oldest.value, transferId)
                    inFlight.remove(oldest.key)
                    persistInFlight(ctx, inFlight.values)
                }

                val thisPlainLen = minOf(chunkSize.toLong(), totalSize - bytesDone)
                val chunkDigest = MessageDigest.getInstance("SHA-256")
                val bounded = ChunkInputStream(rawStream, thisPlainLen, chunkDigest)
                FileOutputStream(tmpEnc).use { out ->
                    BridgeCrypto.encryptStream(token, transferId, idx, bounded, out)
                }
                if (bounded.bytesRead != thisPlainLen) {
                    throw IllegalStateException("Short read on chunk $idx: ${bounded.bytesRead}/$thisPlainLen")
                }
                val chunkSha = toHex(chunkDigest.digest())

                val uploadUrl = DriveClient.initResumable(
                    ctx, scriptUrl, token, "${transferId.take(16)}_$idx.bin"
                )
                val baseDone = bytesDone
                val fileId = DriveClient.uploadFileResumable(
                    uploadUrl,
                    tmpEnc,
                    onProgress = { up, tot ->
                        val ratio = if (tot > 0L) up.toDouble() / tot else 1.0
                        val overall = baseDone + (thisPlainLen * ratio).toLong()
                        val elapsedS = maxOf(1.0, (System.currentTimeMillis() - startedAt) / 1000.0)
                        val mbps = (overall / (1024.0 * 1024.0)) / elapsedS
                        val msg = String.format(
                            "Bulk: %d / %d MB (%.1f MB/s)",
                            overall / (1024 * 1024), totalSize / (1024 * 1024), mbps
                        )
                        activeProgress = msg
                        onStatus?.invoke(msg)
                    },
                    isCancelled = { isCancelled(ctx, base, transferId) }
                )
                tmpEnc.delete()

                inFlight[idx] = fileId
                persistInFlight(ctx, inFlight.values)

                val dlUrl = DriveClient.shareAnyone(ctx, scriptUrl, token, fileId)
                val chunkMeta = JSONObject()
                    .put("fileId", fileId)
                    .put("url", dlUrl)
                    .put("sha256", chunkSha)
                    .put("bytes", thisPlainLen)
                    .put("state", "ready")
                    .toString()
                fbPut(
                    "$base/chunk/$idx.json",
                    jsonStr(BridgeCrypto.encrypt(token, chunkMeta.toByteArray(Charsets.UTF_8)))
                )
                bytesDone += thisPlainLen
            }

            // Drain remaining ACKs and permanently delete from Drive
            for ((idx, fid) in inFlight.entries.toList()) {
                waitAndDeleteAck(ctx, base, scriptUrl, token, idx, fid, transferId)
                inFlight.remove(idx)
                persistInFlight(ctx, inFlight.values)
            }

            fbPut("$base/state.json", "\"done\"")
            Store.remove(ctx, Store.K_BULK_STATE)
            BridgeLog.add(ctx, "Bulk transfer done: $fileName ($totalChunks chunks)")
            return "OK transfer=$transferId chunks=$totalChunks"
        } catch (e: Exception) {
            val remaining = mutableListOf<String>()
            for (fid in inFlight.values) {
                if (!DriveClient.deletePermanent(ctx, scriptUrl, token, fid)) {
                    remaining.add(fid)
                }
            }
            if (remaining.isEmpty()) Store.remove(ctx, Store.K_BULK_STATE)
            else persistInFlight(ctx, remaining)
            val wasCancelled = cancelledIds.remove(transferId) ||
                e is InterruptedException
            val endState = if (wasCancelled) "cancelled" else "failed"
            fbPut("$base/state.json", "\"$endState\"")
            if (wasCancelled) {
                BridgeLog.add(ctx, "Bulk transfer cancelled: $fileName")
                return "CANCELLED by user on phone"
            }
            BridgeLog.add(ctx, "Bulk transfer failed: ${e.message}")
            return "ERROR ${e.message}"
        } finally {
            tmpEnc.delete()
            activeProgress = null
            endTransfer()
            onStatus?.invoke("Waiting for callers")
        }
    }

    /** Shared approval gate: bulk pull and push receive both honour
     *  the owner's bulk auto-approve setting / 15-minute session,
     *  else the overlay (Accessibility on) or notification. */
    fun awaitApproval(
        ctx: Context,
        transferId: String,
        fileName: String,
        totalSize: Long,
        shaShort: String,
        metered: Boolean,
        actionLabel: String = "encrypted Drive upload",
        titleLabel: String = "Muse is requesting a file from your phone",
        denyLabel: String = "Deny: nothing leaves your phone."
    ): Boolean {
        if (Store.get(ctx, "bulk_auto_approve") == "1" ||
            System.currentTimeMillis() < approvedUntilMs) {
            return true
        }
        val pending = PendingApproval()
        approvals[transferId] = pending
        val nm = ctx.getSystemService(NotificationManager::class.java)
        val reqId = APPROVAL_NOTIF_BASE + (transferId.hashCode() and 0xFF)
        val sizeLabel = formatSize(totalSize)
        val acc = UiTreeService.instance
        val quiet = Store.isQuietMode(ctx)
        try {
            if (acc != null && !quiet) {
                // Accessibility ON (non-quiet): show overlay card.
                BulkApprovalOverlay.show(
                    acc, transferId, fileName, sizeLabel, shaShort, metered,
                    actionLabel, titleLabel, denyLabel)
            } else {
                // Quiet mode or Accessibility OFF: use notification drawer
                // (never drop an overlay over the user's active screen).
                val chId = if (quiet) "${APPROVAL_CHANNEL}_quiet" else APPROVAL_CHANNEL
                if (nm.getNotificationChannel(chId) == null) {
                    val ch = NotificationChannel(
                        chId,
                        if (quiet) "Bulk file approvals (quiet)" else "Bulk file approvals",
                        if (quiet) NotificationManager.IMPORTANCE_DEFAULT
                        else NotificationManager.IMPORTANCE_HIGH
                    ).apply {
                        if (!quiet) {
                            enableVibration(true)
                            vibrationPattern = longArrayOf(0L, 220L, 120L, 220L)
                            setSound(
                                RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_NOTIFICATION)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                    .build()
                            )
                        }
                        lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                    }
                    nm.createNotificationChannel(ch)
                }
                val note = if (metered) " (Mobile/metered data)" else ""
                val openPi = PendingIntent.getActivity(
                    ctx, reqId * 3 + 2,
                    Intent(ctx, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val sessionPi = PendingIntent.getService(
                    ctx, reqId * 3 + 3,
                    Intent(ctx, BridgeService::class.java)
                        .setAction(BridgeService.ACTION_BULK_ALLOW_SESSION)
                        .putExtra("transfer_id", transferId),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val approvePi = PendingIntent.getService(
                    ctx, reqId * 3,
                    Intent(ctx, BridgeService::class.java)
                        .setAction(BridgeService.ACTION_BULK_APPROVE)
                        .putExtra("transfer_id", transferId),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val denyPi = PendingIntent.getService(
                    ctx, reqId * 3 + 1,
                    Intent(ctx, BridgeService::class.java)
                        .setAction(BridgeService.ACTION_BULK_DENY)
                        .putExtra("transfer_id", transferId),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                val nb = Notification.Builder(ctx, chId)
                    .setSmallIcon(R.drawable.ic_bridge_notif)
                    .setColor(Color.rgb(45, 212, 191))
                    .setContentTitle(titleLabel)
                    .setContentText(
                        "$fileName · $sizeLabel · SHA $shaShort…$note")
                    .setStyle(Notification.BigTextStyle().bigText(
                        "$fileName · $sizeLabel · SHA $shaShort…$note\n" +
                            denyLabel))
                    .setCategory(Notification.CATEGORY_MESSAGE)
                    .setVisibility(Notification.VISIBILITY_PUBLIC)
                    .setContentIntent(openPi)
                    .setOngoing(true)
                    .addAction(Notification.Action.Builder(null, "Allow 15m", sessionPi).build())
                    .addAction(Notification.Action.Builder(null, "Once", approvePi).build())
                    .addAction(Notification.Action.Builder(null, "Deny", denyPi).build())
                if (!quiet) {
                    nb.setDefaults(Notification.DEFAULT_ALL)
                    nb.setFullScreenIntent(openPi, true)
                }
                nm.notify(reqId, nb.build())
            }

            pending.latch.await(120, TimeUnit.SECONDS)
            return pending.approved
        } finally {
            BulkApprovalOverlay.dismiss(transferId)
            nm.cancel(reqId)
            approvals.remove(transferId)
        }
    }

    private fun waitAndDeleteAck(
        ctx: Context,
        base: String,
        scriptUrl: String,
        token: String,
        idx: Int,
        fileId: String,
        transferId: String
    ) {
        val deadline = System.currentTimeMillis() + 10 * 60_000L
        while (System.currentTimeMillis() < deadline) {
            if (isCancelled(ctx, base, transferId)) throw InterruptedException("Cancelled")
            val raw = fbGet("$base/ack/$idx.json")
            if (!raw.isNullOrBlank() && raw != "null") {
                val decoded = try {
                    val str = raw.trim().removeSurrounding("\"")
                    JSONObject(String(BridgeCrypto.decrypt(token, str), Charsets.UTF_8))
                } catch (_: Exception) {
                    null
                }
                if (decoded?.optBoolean("ok") == true &&
                    (decoded.optString("transferId").isEmpty() || decoded.optString("transferId") == transferId) &&
                    (!decoded.has("chunk") || decoded.optInt("chunk", -1) == idx)
                ) {
                    DriveClient.deletePermanent(ctx, scriptUrl, token, fileId)
                    return
                }
            }
            Thread.sleep(1000)
        }
        throw IllegalStateException("Timed out waiting for Muse ack/$idx")
    }

    private fun isCancelled(ctx: Context, base: String, transferId: String): Boolean {
        if (Store.get(ctx, Store.K_BRIDGE_ON) != "1") return true
        if (Store.get(ctx, Store.K_MUSE_TOKEN).isNullOrEmpty()) return true
        if (transferId in cancelledIds) return true
        val c = fbGet("$base/cancel.json")
        if (c == "\"1\"" || c == "1" || c == "true") {
            cancelledIds.add(transferId)
            return true
        }
        return false
    }

    private fun persistInFlight(ctx: Context, fileIds: Collection<String>) {
        val arr = JSONArray()
        for (id in fileIds) arr.put(id)
        Store.put(ctx, Store.K_BULK_STATE, JSONObject().put("fileIds", arr).toString())
    }

    private fun isMetered(ctx: Context): Boolean {
        return try {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            cm.isActiveNetworkMetered
        } catch (_: Exception) {
            false
        }
    }

    private fun formatSize(bytes: Long): String {
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1024.0) String.format("%.2f GB", mb / 1024.0)
        else String.format("%.1f MB", mb)
    }

    private fun fbPut(url: String, jsonBody: String): Boolean {
        return try {
            val conn = (URL(FirebaseRest.silentUrl("PUT", url))
                .openConnection() as HttpURLConnection).apply {
                requestMethod = "PUT"
                doOutput = true
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Content-Type", "application/json")
            }
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            conn.disconnect()
            code in 200..299
        } catch (_: Exception) {
            false
        }
    }

    private fun fbGet(url: String): String? {
        return try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
            }
            val res = if (conn.responseCode in 200..299) {
                conn.inputStream.bufferedReader().readText().trim()
            } else null
            conn.disconnect()
            res
        } catch (_: Exception) {
            null
        }
    }

    private fun jsonStr(s: String): String = JSONObject.quote(s)

    private fun sha256Hex(bytes: ByteArray): String =
        toHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun toHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it) }

    /** Reads at most [limit] bytes from [delegate] while updating [digest]. */
    private class ChunkInputStream(
        private val delegate: InputStream,
        private val limit: Long,
        private val digest: MessageDigest
    ) : InputStream() {
        var bytesRead: Long = 0L
            private set

        override fun read(): Int {
            if (bytesRead >= limit) return -1
            val b = delegate.read()
            if (b >= 0) {
                digest.update(b.toByte())
                bytesRead++
            }
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (bytesRead >= limit) return -1
            val allowed = minOf(len.toLong(), limit - bytesRead).toInt()
            val n = delegate.read(b, off, allowed)
            if (n > 0) {
                digest.update(b, off, n)
                bytesRead += n
            }
            return n
        }
    }
}
