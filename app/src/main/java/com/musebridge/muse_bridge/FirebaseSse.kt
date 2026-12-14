package com.musebridge.muse_bridge

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * One Firebase Realtime Database SSE stream (REST
 * text/event-stream), no SDK.
 *
 * The stream is the fast path only: callers keep their polling
 * fallback and switch to it whenever [healthy] is false. A
 * stream is healthy only while lines actually arrive — Firebase
 * sends a keep-alive event about every 30 seconds, so a
 * half-dead connection (network switch, doze) is detected by
 * the read timeout instead of looking open forever.
 *
 * Reconnects with backoff (1s doubling to 30s). Every reconnect
 * starts with a snapshot put of the whole node; consumers must
 * dedupe by sequence/session id.
 */
class FirebaseSse(
    private val url: String,
    private val onEvent: (event: String, path: String, data: Any?) -> Unit,
) {
    @Volatile var healthy = false
        private set
    @Volatile private var stopped = false
    @Volatile private var conn: HttpURLConnection? = null

    fun stop() {
        stopped = true
        healthy = false
        try { conn?.disconnect() } catch (e: Exception) { }
    }

    /** Blocking; run on its own thread. Returns after [stop]. */
    fun run() {
        var backoffMs = 1000L
        while (!stopped) {
            try {
                val c = URL(url).openConnection() as HttpURLConnection
                conn = c
                c.connectTimeout = 8000
                // Keep-alive arrives ~every 30s; 75s of silence
                // means the connection is half-dead.
                c.readTimeout = 75000
                c.setRequestProperty("Accept", "text/event-stream")
                c.setRequestProperty("Cache-Control", "no-cache")
                c.setRequestProperty("Accept-Encoding", "identity")
                if (c.responseCode !in 200..299) {
                    throw java.io.IOException("HTTP ${c.responseCode}")
                }
                healthy = true
                backoffMs = 1000L
                val reader = c.inputStream.bufferedReader()
                var event: String? = null
                val data = StringBuilder()
                while (!stopped) {
                    val line = reader.readLine()
                        ?: throw java.io.IOException("stream eof")
                    when {
                        line.isEmpty() -> {
                            val ev = event
                            if ((ev == "put" || ev == "patch") &&
                                data.isNotEmpty()) {
                                try {
                                    val obj = JSONObject(data.toString())
                                    onEvent(ev, obj.optString("path", "/"),
                                        if (obj.isNull("data")) null
                                        else obj.opt("data"))
                                } catch (e: Exception) { /* bad event */ }
                            }
                            event = null
                            data.setLength(0)
                        }
                        line.startsWith("event:") ->
                            event = line.substring(6).trim()
                        line.startsWith("data:") -> {
                            if (data.isNotEmpty()) data.append('\n')
                            data.append(line.substring(5).trim())
                        }
                        // keep-alive and comments: proof of life,
                        // nothing to deliver.
                    }
                }
            } catch (e: Exception) {
                // Fall through to backoff/reconnect; the polling
                // fallback covers the gap.
            } finally {
                healthy = false
                try { conn?.disconnect() } catch (e: Exception) { }
                conn = null
            }
            if (!stopped) {
                try { Thread.sleep(backoffMs) }
                catch (e: InterruptedException) { return }
                backoffMs = minOf(backoffMs * 2, 30000L)
            }
        }
    }
}
