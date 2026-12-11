package com.musebridge.muse_bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Socket
import kotlin.concurrent.thread

/**
 * The always-on heart of Muse Bridge.
 *
 * A foreground service with a persistent control notification. It polls
 * the owner's Sheet for connection requests (7s idle, faster during a
 * session). A session bridges bytes between the Sheet's Stream tab
 * (base64 chunks of SSH ciphertext, written by the token-authenticated
 * Apps Script for callers, by this app via the Sheets API for the
 * phone) and Termux sshd at 127.0.0.1:8022.
 *
 * Why the Sheet carries data: Muse's VM network is proxy-only (no UDP,
 * no direct TCP), so peer-to-peer WebRTC cannot reach it today. The
 * Sheet is in the owner's own Google account — no third-party relay,
 * no VPS — and SSH encryption means the Sheet only ever sees
 * ciphertext. WebRTC remains the planned upgrade for callers on open
 * networks.
 */
class BridgeService : Service() {

    @Volatile private var running = false
    @Volatile private var stateText = "Waiting for callers"
    private var worker: Thread? = null

    // Active session state
    @Volatile private var sessionId: String? = null
    @Volatile private var sessionLabel: String? = null
    private var socket: Socket? = null
    private var lastCallerSeq = 0
    private var phoneSeq = 0
    private val outBuffer = ByteArrayOutputStream()
    @Volatile private var socketAlive = false
    @Volatile private var lastActivityMs = 0L
    @Volatile private var signInListening = false
    @Volatile private var fastLane: String? = null  // RTDB base for session

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Muse Bridge", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Bridge on/off and live state" })
        startForeground(NOTIF_ID, buildNotification(),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SIGNIN_LISTEN) {
            // The sign-in loopback listener lives in THIS service:
            // a separate SignInService got "Stop FGS timeout" from
            // Android/MIUI after ~50s (2026-12-11), so the browser
            // redirect found no server. BridgeService stays alive.
            if (!signInListening) {
                signInListening = true
                thread(name = "signin-listen", isDaemon = true) {
                    try {
                        Auth.runLoopbackServer(applicationContext,
                            "http://127.0.0.1:${Config.LOOPBACK_PORT}/oauth2redirect")
                    } finally {
                        signInListening = false
                    }
                }
            }
            if (!running) return START_STICKY
            refreshNotification()
            return START_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            Store.put(this, Store.K_BRIDGE_ON, "0")
            BridgeLog.add(this, "Bridge OFF")
            stopBridge()
            return START_NOT_STICKY
        }
        Store.put(this, Store.K_BRIDGE_ON, "1")
        if (!running) BridgeLog.add(this, "Bridge ON")
        if (!running) {
            running = true
            worker = thread(name = "bridge-poll") { loop() }
            thread(name = "ui-endpoint", isDaemon = true) { uiEndpoint() }
        }
        refreshNotification()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiped from recents: the bridge stays on, held by the
        // foreground notification, until turned off or force-stopped.
        if (Store.get(this, Store.K_BRIDGE_ON) == "1") {
            startForegroundService(Intent(this, BridgeService::class.java))
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        closeSession()
        super.onDestroy()
    }

    private fun stopBridge() {
        running = false
        closeSession()
        thread {
            try {
                val access = Auth.accessToken(this)
                val sheetId = Store.get(this, Store.K_SHEET_ID)
                if (access != null && sheetId != null) {
                    GoogleApi.writeCell(access, sheetId, "Info!B3", "offline")
                }
            } catch (e: Exception) { /* best effort */ }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /* ---------------- polling loop ---------------- */

    /** Local UI-tree endpoint: 127.0.0.1 only, Muse token required.
     *  Reached via SSH/Termux on the phone; never from the network. */
    private fun uiEndpoint() {
        try {
            val server = java.net.ServerSocket()
            server.reuseAddress = true
            server.bind(java.net.InetSocketAddress(
                java.net.InetAddress.getByName("127.0.0.1"), 8766))
            while (running) {
                val socket = server.accept()
                thread(isDaemon = true) {
                    try {
                        val reader = socket.getInputStream().bufferedReader()
                        val requestLine = reader.readLine() ?: ""
                        var token = ""
                        var length = 0
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                            val lower = line.lowercase()
                            if (lower.startsWith("x-bridge-token:"))
                                token = line.substringAfter(':').trim()
                            if (lower.startsWith("content-length:"))
                                length = line.substringAfter(':').trim().toIntOrNull() ?: 0
                        }
                        val body = if (length > 0) {
                            val buf = CharArray(length)
                            var read = 0
                            while (read < length) {
                                val n = reader.read(buf, read, length - read)
                                if (n < 0) break
                                read += n
                            }
                            String(buf, 0, read)
                        } else ""
                        val expected = Store.get(this, Store.K_MUSE_TOKEN)
                        val reply = when {
                            expected == null || token != expected ->
                                "ERROR bad token"
                            else -> handleUiCommand(body.trim())
                        }
                        val bytes = reply.toByteArray(Charsets.UTF_8)
                        val out = socket.getOutputStream()
                        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                            "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                            .toByteArray())
                        out.write(bytes); out.flush()
                    } catch (e: Exception) { /* one bad request */ }
                    try { socket.close() } catch (e: Exception) {}
                }
            }
            server.close()
        } catch (e: Exception) {
            BridgeLog.add(this, "UI endpoint stopped: ${e.message}")
        }
    }

    private fun handleUiCommand(cmd: String): String {
        val tool = cmd.substringBefore(" ")
        val gated = mapOf("tap_node" to "tool_tap", "tap_text" to "tool_tap",
            "long_press_node" to "tool_tap", "set_text" to "tool_type",
            "gesture_swipe" to "tool_tap")
        val key = gated[tool]
        if (key != null && Store.get(this, key) == "0")
            return "ERROR $tool tool is OFF — enable it in Settings → Control"
        val svc = UiTreeService.instance
        val parts = cmd.split(" ", limit = 4)
        return when (parts[0]) {
            "doctor" -> {
                val sb = StringBuilder()
                sb.append("bridge_on=").append(isOn(this)).append("\n")
                sb.append("signed_in=").append(Store.isSignedIn(this)).append("\n")
                sb.append("set_up=").append(Store.isSetUp(this)).append("\n")
                sb.append("ui_control=").append(svc != null).append("\n")
                sb.append("shizuku=").append(PowerMode.shizukuState(this)).append("\n")
                sb.append("adb=").append(Store.get(this, Store.K_ADB_STATE) ?: "off").append("\n")
                sb.append("fast_lane=").append(Store.get(this, Store.K_FB_URL) != null).append("\n")
                sb.append("shell_tool=").append(Store.get(this, "tool_shell") == "1").append("\n")
                sb.append("last_session=").append(Store.get(this, "last_session") ?: "none")
                sb.toString()
            }
            "capabilities" -> {
                val shizuku = PowerMode.shizukuState(this)
                val shell = PowerMode.shizukuGranted()
                "{\"ui_tree\":${svc != null},\"gestures\":${svc != null}," +
                    "\"screenshot\":${svc != null},\"shizuku\":\"$shizuku\"," +
                    "\"adb\":\"guided\",\"shell\":$shell}"
            }
            "shell" -> {
                val command = cmd.removePrefix("shell ").trim()
                val blocked = listOf("rm -rf /", "mkfs", "dd if=",
                    ":(){", "reboot", "shutdown", "pm clear",
                    "settings put secure", "locksettings")
                when {
                    Store.get(this, "tool_shell") != "1" ->
                        "ERROR shell tool is OFF — enable it in " +
                            "Settings → Control"
                    blocked.any { command.contains(it, true) } -> {
                        BridgeLog.add(this, "Shell blocked: ${command.take(60)}")
                        "ERROR blocked command"
                    }
                    PowerMode.shizukuGranted() ->
                        PowerMode.shizukuShell(this, command)
                    else -> AdbClient.shell(this, command)
                }
            }
            "adb_pair" -> {
                val p2 = parts.getOrNull(1)?.split(",")
                AdbClient.pair(this, p2?.getOrNull(0)?.toIntOrNull() ?: 0,
                    p2?.getOrNull(1) ?: "")
            }
            "adb_connect" -> AdbClient.connect(this,
                parts.getOrNull(1)?.toIntOrNull() ?: 0)
            "approve_tap" -> {
                val rest = cmd.removePrefix("approve_tap ").trim()
                val code = rest.substringBefore(" ")
                val label = rest.substringAfter(" ", "")
                if (svc?.approveWithCode(code, label) == true)
                    "OK approved next tap"
                else "ERROR wrong code — ask the user again"
            }
            "batch" -> {
                // batch tap_text Settings ;; wait 800 ;; assert_text Wi-Fi
                val steps = cmd.removePrefix("batch ").split(";;")
                    .map { it.trim() }.filter { it.isNotEmpty() }
                val out = StringBuilder()
                for ((i, step) in steps.withIndex()) {
                    val r = when {
                        step.startsWith("wait ") -> {
                            Thread.sleep(step.removePrefix("wait ")
                                .toLongOrNull() ?: 500); "OK wait"
                        }
                        step.startsWith("assert_text ") -> {
                            val want = step.removePrefix("assert_text ")
                            val tree = svc?.snapshot() ?: ""
                            if (tree.contains(want, true)) "OK assert"
                            else "FAIL assert: $want not on screen"
                        }
                        else -> handleUiCommand(step)
                    }
                    out.append("${i + 1}. $r\n")
                    if (r.startsWith("FAIL") || r.startsWith("ERROR") ||
                        r.startsWith("NEEDS_APPROVAL")) break
                }
                out.toString().trim()
            }
            "wait_text" -> {
                val want = cmd.removePrefix("wait_text ").trim()
                val deadline = System.currentTimeMillis() + 15000
                var found = false
                while (System.currentTimeMillis() < deadline) {
                    if ((svc?.snapshot() ?: "").contains(want, true)) {
                        found = true; break
                    }
                    Thread.sleep(400)
                }
                if (found) "OK found: $want" else "FAIL not found: $want"
            }
            "tap_text" -> svc?.tapText(cmd.removePrefix("tap_text ").trim())
                ?: "ERROR accessibility not enabled"
            "ui_tree" -> svc?.snapshot() ?: "ERROR accessibility not enabled"
            "tap_node" -> svc?.tapNode(parts.getOrNull(1)?.toIntOrNull() ?: -1,
                parts.getOrNull(2) ?: "", false) ?: "ERROR accessibility not enabled"
            "long_press_node" -> svc?.tapNode(parts.getOrNull(1)?.toIntOrNull() ?: -1,
                parts.getOrNull(2) ?: "", true) ?: "ERROR accessibility not enabled"
            "set_text" -> svc?.setText(parts.getOrNull(1)?.toIntOrNull() ?: -1,
                parts.getOrNull(2) ?: "", parts.getOrNull(3) ?: "")
                ?: "ERROR accessibility not enabled"
            "scroll_node" -> svc?.scrollNode(parts.getOrNull(1)?.toIntOrNull() ?: -1,
                parts.getOrNull(2) ?: "", parts.getOrNull(3) != "back")
                ?: "ERROR accessibility not enabled"
            "global" -> svc?.global(parts.getOrNull(1) ?: "")
                ?: "ERROR accessibility not enabled"
            "gesture_swipe" -> {
                val n = parts.getOrNull(1)?.split(",")?.mapNotNull { it.toIntOrNull() }
                if (n != null && n.size == 4) svc?.swipe(n[0], n[1], n[2], n[3], 300)
                    ?: "ERROR accessibility not enabled"
                else "ERROR usage gesture_swipe x1,y1,x2,y2"
            }
            else -> "ERROR unknown command"
        }
    }

    private fun loop() {
        var lastInfoWrite = 0L
        while (running) {
            try {
                val access = Auth.accessToken(this)
                val sheetId = Store.get(this, Store.K_SHEET_ID)
                if (access == null || sheetId == null) {
                    setState("Signed out — open the app")
                    Thread.sleep(15000)
                    continue
                }
                if (System.currentTimeMillis() - lastInfoWrite > 60000) {
                    writeInfo(access, sheetId)
                    lastInfoWrite = System.currentTimeMillis()
                }
                if (sessionId == null) {
                    // Fast session start: Firebase request lane first
                    // (1s poll), Sheet poll stays as fallback.
                    val fb = Store.get(this, Store.K_FB_URL)
                    if (fb != null && pollFirebaseRequest(fb)) {
                        // session opened
                    } else {
                        pollRequests(access, sheetId)
                        Thread.sleep(if (fb != null) 1000 else 7000)
                    }
                } else {
                    if (System.currentTimeMillis() - lastActivityMs > 90000) {
                        setState("Session timed out — waiting")
                        closeSession()
                        continue
                    }
                    if (fastLane != null) {
                        pollFast()
                        flushFast()
                        if (!socketAlive) {
                            setState("Session ended")
                            closeSession()
                        }
                        Thread.sleep(250)
                    } else {
                        pollStream(access, sheetId)
                        flushOut(access, sheetId)
                        if (!socketAlive) {
                            setState("Session ended")
                            closeSession()
                        }
                        Thread.sleep(800)
                    }
                }
            } catch (e: InterruptedException) {
                return
            } catch (e: Exception) {
                setState("Waiting — ${e.message?.take(40) ?: "network"}")
                Thread.sleep(8000)
            }
        }
    }

    private fun writeInfo(access: String, sheetId: String) {
        // Info rows: 1 header, 2 version, 3 status, 4 last_seen, 5 device
        try {
            val rows = GoogleApi.readRange(access, sheetId, "Info!A1:B20")
            fun rowOf(key: String): Int {
                for (i in rows.indices) if (rows[i].getOrNull(0) == key) return i + 1
                return -1
            }
            var r = rowOf("status")
            if (r < 0) {
                GoogleApi.appendRow(access, sheetId, "Info!A:B", listOf("status", "online"))
            } else GoogleApi.writeCell(access, sheetId, "Info!B$r", "online")
            r = rowOf("last_seen")
            if (r < 0) {
                GoogleApi.appendRow(access, sheetId, "Info!A:B",
                    listOf("last_seen", GoogleApi.nowIso()))
            } else GoogleApi.writeCell(access, sheetId, "Info!B$r", GoogleApi.nowIso())
        } catch (e: Exception) { /* status is best effort */ }
    }

    /** Caller writes {session, transport} to s/<lane>/request.json;
     *  we answer by opening sshd and writing answered=true there. */
    private fun pollFirebaseRequest(fb: String): Boolean {
        return try {
            val token = Store.get(this, Store.K_MUSE_TOKEN) ?: return false
            val lane = GoogleApi.sha256Hex(token)
            val u = java.net.URL("$fb/s/$lane/request.json")
            val c = u.openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 4000; c.readTimeout = 4000
            if (c.responseCode !in 200..299) return false
            val body = c.inputStream.bufferedReader().readText()
            if (body == "null" || body.isBlank()) return false
            val req = JSONObject(body)
            val session = req.optString("session")
            if (session.isEmpty() || req.optBoolean("answered")) return false
            if (!openSshSocket()) {
                httpJson("PUT", "$fb/s/$lane/request/answered.json",
                    "\"ssh_asleep\"")
                setState("SSH asleep — open Termux")
                return true
            }
            sessionId = session
            fastLane = "$fb/s/$lane/$session"
            lastActivityMs = System.currentTimeMillis()
            sessionLabel = req.optString("label", "Muse")
            lastCallerSeq = 0
            phoneSeq = 0
            httpJson("PUT", "$fb/s/$lane/request/answered.json", "true")
            httpJson("PUT", "$fb/s/$lane/request/transport.json",
                "\"fast\"")
            setState("Connected: $sessionLabel")
            BridgeLog.add(this, "Session started: $sessionLabel (firebase)")
            true
        } catch (e: Exception) { false }
    }

    private fun pollRequests(access: String, sheetId: String) {
        val rows = GoogleApi.readRange(access, sheetId, "Requests!A2:G100")
        for ((idx, row) in rows.withIndex()) {
            if (row.size < 6) continue
            val status = row[4]
            if (status != "pending") continue
            val payload = try { JSONObject(row[5]) } catch (e: Exception) { JSONObject() }
            val session = payload.optString("session")
            if (session.isEmpty()) continue
            // Answer: connect to sshd, then mark answered.
            if (openSshSocket()) {
                sessionId = session
                fastLane = if (payload.optString("transport") == "fast") {
                    val fb = Store.get(this, Store.K_FB_URL)
                    val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
                    if (fb != null) "$fb/s/${GoogleApi.sha256Hex(token)}/$session"
                    else null
                } else null
                lastActivityMs = System.currentTimeMillis()
                sessionLabel = row.getOrNull(2) ?: "caller"
                lastCallerSeq = 0
                phoneSeq = 0
                GoogleApi.writeCell(access, sheetId, "Requests!E${idx + 2}", "answered")
                GoogleApi.writeCell(access, sheetId, "Requests!G${idx + 2}",
                    JSONObject().put("transport", if (fastLane != null) "fast" else "sheet-stream").toString())
                setState("Connected: $sessionLabel")
                BridgeLog.add(this, "Session started: $sessionLabel")
            } else {
                GoogleApi.writeCell(access, sheetId, "Requests!E${idx + 2}", "ssh_asleep")
                setState("SSH asleep — open Termux")
            }
            return
        }
        if (stateText.startsWith("Connected") || stateText.startsWith("Session")) {
            setState("Waiting for callers")
        }
    }

    private fun openSshSocket(): Boolean {
        return try {
            val s = Socket("127.0.0.1", 8022)
            s.tcpNoDelay = true
            socket = s
            socketAlive = true
            synchronized(outBuffer) { outBuffer.reset() }
            thread(name = "bridge-sshd-reader") {
                val buf = ByteArray(16384)
                try {
                    while (socketAlive) {
                        val n = s.getInputStream().read(buf)
                        if (n < 0) break
                        synchronized(outBuffer) { outBuffer.write(buf, 0, n) }
                    }
                } catch (e: Exception) { /* closed */ }
                socketAlive = false
            }
            true
        } catch (e: Exception) {
            socketAlive = false
            false
        }
    }

    private fun pollStream(access: String, sheetId: String) {
        val session = sessionId ?: return
        val rows = GoogleApi.readRange(access, sheetId, "Stream!A2:E1200")
        val fresh = rows.filter {
            it.size >= 4 && it[0] == session && it[2] == "caller" &&
                (it[1].toIntOrNull() ?: 0) > lastCallerSeq
        }.sortedBy { it[1].toIntOrNull() ?: 0 }
        for (row in fresh) {
            val seq = row[1].toIntOrNull() ?: continue
            if (seq <= lastCallerSeq) continue
            lastActivityMs = System.currentTimeMillis()
            val bytes = Base64.decode(row[3], Base64.DEFAULT)
            socket?.getOutputStream()?.apply { write(bytes); flush() }
            lastCallerSeq = seq
        }
        // Session closed by caller?
        val reqs = GoogleApi.readRange(access, sheetId, "Requests!A2:G100")
        val mine = reqs.firstOrNull { it.size >= 6 && it[5].contains(session) }
        if (mine != null && mine[4] == "closed") {
            setState("Session ended")
            closeSession()
        }
    }

    private fun flushOut(access: String, sheetId: String) {
        val session = sessionId ?: return
        val bytes: ByteArray
        synchronized(outBuffer) {
            if (outBuffer.size() == 0) return
            bytes = outBuffer.toByteArray()
            outBuffer.reset()
        }
        var off = 0
        while (off < bytes.size) {
            val end = minOf(off + 12000, bytes.size)
            phoneSeq++
            GoogleApi.appendRow(access, sheetId, "Stream!A:E", listOf(
                session, phoneSeq.toString(), "phone",
                Base64.encodeToString(bytes.copyOfRange(off, end), Base64.NO_WRAP),
                GoogleApi.nowIso()))
            off = end
        }
    }

    /* ---------------- fast lane (user's Firebase) ---------------- */

    private fun httpJson(method: String, url: String, body: String?): String? {
        return try {
            val conn = java.net.URL(url).openConnection()
                as java.net.HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            val text = (if (code in 200..299) conn.inputStream
                else conn.errorStream)?.bufferedReader()?.readText()
            if (code in 200..299) text else null
        } catch (e: Exception) { null }
    }

    private fun pollFast() {
        val base = fastLane ?: return
        val text = httpJson("GET", "$base/c.json", null) ?: return
        if (text == "null") return
        val obj = try { JSONObject(text) } catch (e: Exception) { return }
        val seqs = obj.keys().asSequence()
            .mapNotNull { it.toIntOrNull() }
            .filter { it > lastCallerSeq }.sorted().toList()
        for (seq in seqs) {
            if (seq != lastCallerSeq + 1) break
            lastActivityMs = System.currentTimeMillis()
            val bytes = Base64.decode(obj.optString(seq.toString()), Base64.DEFAULT)
            if (seq <= 3) BridgeLog.add(this,
                "fast c$seq ${bytes.size}B: " +
                    String(bytes.take(24).toByteArray()).replace("\n", " "))
            socket?.getOutputStream()?.apply { write(bytes); flush() }
            lastCallerSeq = seq
        }
        if (obj.optString("closed") == "1") {
            setState("Session ended")
            closeSession()
        }
    }

    private fun flushFast() {
        val base = fastLane ?: return
        val bytes: ByteArray
        synchronized(outBuffer) {
            if (outBuffer.size() == 0) return
            bytes = outBuffer.toByteArray()
            outBuffer.reset()
        }
        var off = 0
        while (off < bytes.size) {
            val end = minOf(off + 60000, bytes.size)
            phoneSeq++
            val b64 = Base64.encodeToString(
                bytes.copyOfRange(off, end), Base64.NO_WRAP)
            if (phoneSeq <= 3) BridgeLog.add(this,
                "fast p$phoneSeq ${end - off}B: " +
                    String(bytes.copyOfRange(off, minOf(off + 24, end)))
                        .replace("\n", " "))
            httpJson("PUT", "$base/p/$phoneSeq.json",
                JSONObject.quote(b64))
            off = end
        }
    }

    private fun closeSession() {
        if (sessionId != null) {
            BridgeLog.add(this, "Session ended: $sessionLabel")
            Store.put(this, "last_session",
                "$sessionLabel · ${java.text.SimpleDateFormat("HH:mm",
                    java.util.Locale.US).format(java.util.Date())} · " +
                    if (fastLane != null) "fast lane" else "sheet")
        }
        // Firebase cleanup: delete this session's data so nothing piles up.
        fastLane?.let { base ->
            thread { httpJson("DELETE", "$base.json", null) }
        }
        socketAlive = false
        try { socket?.close() } catch (e: Exception) { }
        socket = null
        sessionId = null
        sessionLabel = null
        fastLane = null
        synchronized(outBuffer) { outBuffer.reset() }
    }

    /* ---------------- notification ---------------- */

    private fun setState(text: String) {
        if (stateText != text) {
            stateText = text
            refreshNotification()
        }
    }

    private fun refreshNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, BridgeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bridge_notif)
            .setContentTitle("Muse Bridge — ON")
            .setContentText(stateText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Turn off", stopIntent).build())
            .addAction(Notification.Action.Builder(null, "Open app", openIntent).build())
            .build()
    }

    companion object {
        const val CHANNEL = "bridge"
        const val NOTIF_ID = 42
        const val ACTION_STOP = "com.musebridge.STOP"
        const val ACTION_SIGNIN_LISTEN = "com.musebridge.SIGNIN_LISTEN"

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, BridgeService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.startService(
                Intent(ctx, BridgeService::class.java).setAction(ACTION_STOP))
        }

        fun isOn(ctx: Context): Boolean = Store.get(ctx, Store.K_BRIDGE_ON) == "1"
    }
}
