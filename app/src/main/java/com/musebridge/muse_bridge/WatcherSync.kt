package com.musebridge.muse_bridge

import android.content.Context
import org.json.JSONObject
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList

/** Holds the latest Termux authorized_keys inventory pushed by Watcher v2
 *  over 127.0.0.1:8766 and queues atomic key ops back to the watcher. */
object WatcherSync {

    private const val STALE_MS = 65_000L
    private val pendingOps = ConcurrentLinkedQueue<String>()
    private val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile var lastSyncAt: Long = 0L
        private set
    @Volatile var watcherVersion: Int = 0
        private set

    fun addListener(l: () -> Unit) { listeners.add(l) }
    fun removeListener(l: () -> Unit) { listeners.remove(l) }

    fun enqueueAdd(pubkey: String) {
        val parsed = KeyInventory.parseStrictCallerKey(pubkey) ?: return
        pendingOps.add("OP ADD ${parsed.canonicalPubkey}")
    }

    fun enqueueRemove(blob: String) {
        val clean = blob.trim()
        if (clean.isNotEmpty()) pendingOps.add("OP REMOVE $clean")
    }

    fun enqueueDedupe() {
        pendingOps.add("OP DEDUPE")
    }

    fun hasPendingOps(): Boolean = pendingOps.isNotEmpty()

    /** Called by BridgeService on POST /watcher/sync. */
    fun handleSync(ctx: Context, body: String): String {
        try {
            val obj = JSONObject(body)
            watcherVersion = obj.optInt("version", 2)
            lastSyncAt = System.currentTimeMillis()
            CompanionWatch.autoDetectTerminalFromHome(ctx, obj.optString("home", ""))
            Store.put(ctx, Store.K_TERMUX_KEYS_JSON, body)
            for (l in listeners) {
                try { l() } catch (_: Exception) {}
            }
        } catch (_: Exception) {
            return "ERROR invalid json"
        }
        val ops = mutableListOf<String>()
        while (true) {
            val op = pendingOps.poll() ?: break
            ops.add(op)
        }
        return if (ops.isEmpty()) "OK" else ops.joinToString("\n")
    }

    fun isSynced(ctx: Context): Boolean =
        lastSyncAt > 0L && !isStale(ctx) && watcherVersion >= 2

    fun isStale(ctx: Context): Boolean {
        if (lastSyncAt == 0L) return true
        return System.currentTimeMillis() - lastSyncAt > STALE_MS
    }

    fun termuxEntries(ctx: Context): List<KeyInventory.TermuxEntry> {
        val raw = Store.get(ctx, Store.K_TERMUX_KEYS_JSON)
        return KeyInventory.parseTermuxJson(raw)
    }
}
