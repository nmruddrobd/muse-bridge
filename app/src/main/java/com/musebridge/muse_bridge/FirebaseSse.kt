package com.musebridge.muse_bridge

import android.os.SystemClock
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * One Firebase Realtime Database SSE stream (REST
 * text/event-stream), no SDK.
 *
 * True liveness: [isAliveAndFresh] checks monotonic elapsedRealtime
 * (which continues ticking through screen-off Doze), worker thread
 * survival, and Firebase's ~30s `:keep-alive` heartbeat. If a socket
 * silently freezes across a Wi-Fi switch or Doze suspend, [isAliveAndFresh]
 * turns false within [maxSilenceMs] and [stop] abandons the stuck
 * BoringSSL socket on a disposal thread without blocking callers.
 */
class FirebaseSse(
    private val url: String,
    private val onEvent: (event: String, path: String, data: Any?) -> Unit,
) {
    @Volatile var healthy = false
        private set
    @Volatile private var stopped = false
    @Volatile private var conn: HttpURLConnection? = null
    @Volatile private var workerThread: Thread? = null
    @Volatile var startedElapsedMs: Long = SystemClock.elapsedRealtime()
        private set
    @Volatile var lastLineElapsedMs: Long = 0L
        private set
    @Volatile var reconnectCount: Int = 0
        private set
    @Volatile var lastError: String? = null
        private set

    fun isThreadAlive(): Boolean = workerThread?.isAlive == true && !stopped

    /** True only while the reader thread is alive AND an actual HTTP 200
     *  line (or keep-alive) arrived within [maxSilenceMs] of monotonic time. */
    fun isAliveAndFresh(maxSilenceMs: Long = 55_000L): Boolean {
        if (!healthy || stopped) return false
        val t = workerThread ?: return false
        if (!t.isAlive) return false
        val last = lastLineElapsedMs
        if (last <= 0L) return false
        return (SystemClock.elapsedRealtime() - last) < maxSilenceMs
    }

    /** True when this stream either exited or has gone silent long enough
     *  that the watchdog should tear it down and open a fresh socket. */
    fun needsWatchdogRestart(maxSilenceMs: Long = 60_000L): Boolean {
        if (stopped) return true
        val now = SystemClock.elapsedRealtime()
        val t = workerThread
        if (t != null && !t.isAlive) return true
        val ref = if (lastLineElapsedMs > 0L) lastLineElapsedMs else startedElapsedMs
        return (now - ref) >= maxSilenceMs
    }

    fun silenceSeconds(): Long {
        val last = lastLineElapsedMs
        if (last <= 0L) return -1L
        return (SystemClock.elapsedRealtime() - last) / 1000L
    }

    /** Non-blocking teardown: never stalls on a stuck SSL read lock. */
    fun stop() {
        stopped = true
        healthy = false
        val oldConn = conn
        conn = null
        val oldThread = workerThread
        try { oldThread?.interrupt() } catch (_: Throwable) { }
        if (oldConn != null) {
            thread(name = "sse-disconnect", isDaemon = true) {
                try { oldConn.inputStream?.close() } catch (_: Throwable) { }
                try { oldConn.disconnect() } catch (_: Throwable) { }
            }
        }
    }

    /** Blocking; run on its own thread. Returns after [stop]. */
    fun run() {
        workerThread = Thread.currentThread()
        startedElapsedMs = SystemClock.elapsedRealtime()
        var backoffMs = 1000L
        var attempts = 0
        while (!stopped) {
            var c: HttpURLConnection? = null
            try {
                if (attempts > 0) reconnectCount = attempts
                attempts++
                c = URL(url).openConnection() as HttpURLConnection
                conn = c
                c.connectTimeout = 8000
                // Keep-alive arrives ~every 30s; 55s of silence
                // means the connection is half-dead.
                c.readTimeout = 55000
                c.useCaches = false
                c.setRequestProperty("Accept", "text/event-stream")
                c.setRequestProperty("Cache-Control", "no-cache")
                c.setRequestProperty("Accept-Encoding", "identity")
                // Never return a long-lived SSE socket to Android's keep-alive
                // pool, where stale TLS sockets poison post-Wi-Fi reconnects.
                c.setRequestProperty("Connection", "close")
                val code = c.responseCode
                if (code !in 200..299) {
                    throw IOException("HTTP $code")
                }
                lastLineElapsedMs = SystemClock.elapsedRealtime()
                healthy = true
                lastError = null
                backoffMs = 1000L
                val reader = c.inputStream.bufferedReader()
                var event: String? = null
                val data = StringBuilder()
                while (!stopped) {
                    val line = reader.readLine()
                        ?: throw IOException("stream eof")
                    lastLineElapsedMs = SystemClock.elapsedRealtime()
                    when {
                        line.isEmpty() -> {
                            val ev = event
                            val payload = data.toString()
                            event = null
                            data.setLength(0)
                            if (ev == "cancel" || ev == "auth_revoked") {
                                throw IOException("firebase sse $ev")
                            }
                            if ((ev == "put" || ev == "patch") &&
                                payload.isNotEmpty()) {
                                try {
                                    val obj = JSONObject(payload)
                                    onEvent(ev, obj.optString("path", "/"),
                                        if (obj.isNull("data")) null
                                        else obj.opt("data"))
                                } catch (_: Exception) { /* bad event */ }
                            }
                        }
                        line.startsWith("event:") ->
                            event = line.substring(6).trim()
                        line.startsWith("data:") -> {
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(line.substring(5).trim())
                        }
                        // keep-alive and comments update lastLineElapsedMs:
                        // true proof of socket life.
                    }
                }
            } catch (t: Throwable) {
                if (stopped || t is InterruptedException) return
                lastError = t.message?.take(80) ?: t.javaClass.simpleName
            } finally {
                healthy = false
                val stale = c
                if (conn === stale) conn = null
                if (stale != null) {
                    thread(name = "sse-cleanup", isDaemon = true) {
                        try { stale.inputStream?.close() } catch (_: Throwable) { }
                        try { stale.disconnect() } catch (_: Throwable) { }
                    }
                }
            }
            if (!stopped) {
                try { Thread.sleep(backoffMs) }
                catch (_: InterruptedException) { return }
                backoffMs = minOf(backoffMs * 2, 15000L)
            }
        }
    }
}
