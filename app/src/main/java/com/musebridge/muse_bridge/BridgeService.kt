package com.musebridge.muse_bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.Socket
import kotlin.concurrent.thread

/**
 * The always-on heart of Muse Bridge.
 *
 * Transport (owner's design): Firebase Realtime Database is the
 * ONLY everyday path — connection requests, SSH bytes and live
 * presence all travel through the user's own Firebase, in
 * milliseconds. The Sheet is only bootstrap: first setup/claim,
 * token identity, and log/backup. There is no Sheet fallback: if
 * Firebase is missing or refusing, that problem is shown on the
 * live map with its reason, never silently routed via the Sheet.
 */
class BridgeService : Service() {
    private fun preview(b: ByteArray): String {
        val s = String(b, Charsets.UTF_8)
        val printable = s.count { it in ' '..'~' }
        return if (s.isNotEmpty() && printable * 10 >= s.length * 9)
            s.replace("\n", " ").replace("\r", " ")
        else "(binary data)"
    }


    @Volatile private var running = false
    @Volatile private var stateText = "Waiting for callers"
    private var worker: Thread? = null
    @Volatile private var loopGeneration = 0
    @Volatile private var lastLoopTickElapsed = 0L
    @Volatile private var supervisorThread: Thread? = null
    private val uiLock = Any()
    @Volatile private var uiThread: Thread? = null
    @Volatile private var uiServer: java.net.ServerSocket? = null

    // Active session state
    @Volatile private var sessionId: String? = null
    @Volatile private var sessionLabel: String? = null
    private var socket: Socket? = null
    private var lastCallerSeq = 0
    private var phoneSeq = 0
    // Consumed caller chunks already deleted from Firebase during
    // the session (see maybePruneCallerChunks).
    private var prunedCallerSeq = 0
    private var pruneInFlight = false
    private val outBuffer = ByteArrayOutputStream()
    @Volatile private var socketAlive = false
    @Volatile private var lastActivityMs = 0L
    @Volatile private var firebase: String? = null  // RTDB base for session
    @Volatile private var sessionGeneration = 0
    private var lastClosedCheckMs = 0L

    // SSE fast path (polling remains the fallback): one stream
    // watches the request node while idle, one watches the
    // session c node while connected.
    @Volatile private var requestStream: FirebaseSse? = null
    @Volatile private var requestStreamKey: String? = null
    // Push receiver stream: s/<space>/push/request.json (VM->phone
    // Drive push lane). SSE wake-up + polling fallback, same
    // pattern as the request stream.
    @Volatile private var pushStream: FirebaseSse? = null
    @Volatile private var pushStreamKey: String? = null
    // Session byte budget (500 KB Drive rule): an SSH session's
    // size is unknowable in advance, so plain bytes are counted
    // in both directions against a 2 MB cap. File-shaped work
    // must use the Drive lane, never the session. Warn state at
    // 75%; at the cap the session closes with a clear
    // drive_lane_required error (presence + last_session_error).
    private val sessionBytes = java.util.concurrent.atomic.AtomicLong(0L)
    @Volatile private var sessionBudgetWarned = false
    @Volatile private var lastSessionError: String? = null
    @Volatile private var sessionStream: FirebaseSse? = null
    private val sessionLock = Any()
    private val chunkLock = Any()
    private val pendingChunks = sortedMapOf<Int, String>()
    @Volatile private var closePending = false
    @Volatile private var sessionStartedMs = 0L
    // Speed diagnostics, surfaced in presence: how long the
    // last answered flag took, and the last chunk PUT latency.
    @Volatile private var lastAnsweredMs = -1L
    @Volatile private var lastFlushPutMs = -1L
    // Last known sshd state, surfaced in presence so a caller
    // can tell "Termux asleep" without trying to connect.
    // null = not probed yet.
    @Volatile private var lastSshdAwake: Boolean? = null
    // Script-auth verdict cached from the health ping: when the
    // script says the token is revoked/expired, the Firebase
    // transport and local endpoint stop honouring it too —
    // revocation must reach every path, not just the script.
    @Volatile private var authBlocked: String? = null
    private val wakeSignal = Object()
    @Volatile private var forcePresenceNow = false
    @Volatile private var forceRequestPollNow = false
    @Volatile private var disconnectedSinceMs = 0L
    @Volatile private var lastNetworkKey = ""
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var dozeReceiver: android.content.BroadcastReceiver? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val wakeLockSync = Any()
    @Volatile private var wakeLockUntilElapsed = 0L
    private val presenceBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var presenceStartedElapsed = 0L
    private val probeBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val reqPollBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val presenceExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "bridge-presence").apply { isDaemon = true }
    }
    private val requestExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "bridge-req-poll").apply { isDaemon = true }
    }
    private val bgExec = java.util.concurrent.Executors.newFixedThreadPool(2) { r ->
        Thread(r, "bridge-bg-probe").apply { isDaemon = true }
    }

    internal fun currentStateText(): String = stateText

    private fun acquireTransportWakeLock() {
        synchronized(wakeLockSync) {
            try {
                val pm = getSystemService(PowerManager::class.java) ?: return
                val wl = wakeLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "musebridge:transport"
                ).apply { setReferenceCounted(false) }.also { wakeLock = it }
                if (!wl.isHeld) wl.acquire()
                wakeLockUntilElapsed = Long.MAX_VALUE
            } catch (_: Throwable) { }
        }
    }

    private fun pulseWakeLock(durationMs: Long = 12_000L) {
        if (running) {
            acquireTransportWakeLock()
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (wakeLockUntilElapsed - now > durationMs / 2) return
        synchronized(wakeLockSync) {
            try {
                val pm = getSystemService(PowerManager::class.java) ?: return
                val wl = wakeLock ?: pm.newWakeLock(
                    PowerManager.PARTIAL_WAKE_LOCK, "musebridge:transport"
                ).apply { setReferenceCounted(false) }.also { wakeLock = it }
                wl.acquire(durationMs)
                wakeLockUntilElapsed = now + durationMs
            } catch (_: Throwable) { }
        }
    }

    private fun releaseWakeLock() {
        synchronized(wakeLockSync) {
            try {
                if (wakeLock?.isHeld == true) wakeLock?.release()
            } catch (_: Throwable) { }
            wakeLockUntilElapsed = 0L
        }
    }

    private fun wakeLoop() {
        synchronized(wakeSignal) { wakeSignal.notifyAll() }
    }

    private fun sleepInterruptibly(ms: Long) {
        if (ms <= 0L) return
        synchronized(wakeSignal) {
            try { wakeSignal.wait(ms) } catch (_: InterruptedException) { }
        }
    }

    internal fun forceReconnect(reason: String) {
        if (!running) return
        pulseWakeLock(12_000L)
        BridgeLog.add(this, "Firebase reconnect ($reason)")
        stopRequestStream()
        stopPushStream()
        val base = firebase
        val gen = sessionGeneration
        if (sessionId != null && base != null) {
            sessionStream?.stop()
            val stream = FirebaseSse("$base/c.json") { _, path, data ->
                if (gen == sessionGeneration) onCallerChunkEvent(path, data)
            }
            sessionStream = stream
            thread(name = "bridge-session-sse", isDaemon = true) { stream.run() }
        }
        forcePresenceNow = true
        wakeLoop()
    }

    private fun registerNetWatch() {
        if (netCallback != null) return
        try {
            val cm = getSystemService(ConnectivityManager::class.java) ?: return
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    val key = "${network.networkHandle}:up"
                    if (key != lastNetworkKey) {
                        lastNetworkKey = key
                        forceReconnect("network-available")
                    }
                }
                override fun onLost(network: Network) {
                    lastNetworkKey = "lost"
                    pulseWakeLock(8_000L)
                    stopRequestStream()
                    stopPushStream()
                    wakeLoop()
                }
                override fun onCapabilitiesChanged(
                    network: Network,
                    caps: NetworkCapabilities
                ) {
                    val valid = caps.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                    val key = "${network.networkHandle}:$valid"
                    if (valid && key != lastNetworkKey) {
                        lastNetworkKey = key
                        forceReconnect("network-validated")
                    }
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (_: Throwable) { }
    }

    private fun unregisterNetWatch() {
        val cb = netCallback ?: return
        netCallback = null
        try {
            getSystemService(ConnectivityManager::class.java)
                ?.unregisterNetworkCallback(cb)
        } catch (_: Throwable) { }
    }

    private fun registerDozeWatch() {
        if (dozeReceiver != null) return
        try {
            val r = object : android.content.BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    val act = intent?.action ?: return
                    if (!running) return
                    val pm = getSystemService(PowerManager::class.java)
                    val idle = pm?.isDeviceIdleMode == true
                    if (act == PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED && idle) return
                    if (requestStream?.isAliveAndFresh(35_000L) != true) {
                        val why = if (act == Intent.ACTION_SCREEN_ON) "screen-on" else "doze-exit"
                        forceReconnect(why)
                    } else {
                        forceRequestPollNow = true
                        wakeLoop()
                    }
                }
            }
            val filter = android.content.IntentFilter().apply {
                addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                addAction(Intent.ACTION_SCREEN_ON)
            }
            registerReceiver(r, filter)
            dozeReceiver = r
        } catch (_: Throwable) { }
    }

    private fun unregisterDozeWatch() {
        val r = dozeReceiver ?: return
        dozeReceiver = null
        try { unregisterReceiver(r) } catch (_: Throwable) { }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        Store.put(this, "last_boot_return",
            System.currentTimeMillis().toString())
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Muse Bridge", NotificationManager.IMPORTANCE_LOW)
                .apply { description = "Bridge on/off and live state" })
        startForeground(NOTIF_ID, buildNotification(),
            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        registerNetWatch()
        registerDozeWatch()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_RECONNECT -> {
                forceReconnect("user-action")
                return START_STICKY
            }
            ACTION_STOP -> {
                Store.put(this, Store.K_BRIDGE_ON, "0")
                BridgeLog.add(this, "Bridge OFF")
                stopBridge()
                return START_NOT_STICKY
            }
            ACTION_BULK_ALLOW_SESSION -> {
                intent.getStringExtra("transfer_id")?.let {
                    if (BulkTransfer.hasPendingApproval(it)) {
                        BulkTransfer.allowSession(15)
                        BulkTransfer.resolveApproval(this, it, true)
                    }
                }
                return START_STICKY
            }
            ACTION_BULK_APPROVE -> {
                intent.getStringExtra("transfer_id")?.let {
                    BulkTransfer.resolveApproval(this, it, true)
                }
                return START_STICKY
            }
            ACTION_BULK_DENY -> {
                intent.getStringExtra("transfer_id")?.let {
                    BulkTransfer.clearSession()
                    BulkTransfer.resolveApproval(this, it, false)
                }
                return START_STICKY
            }
            ACTION_BULK_CANCEL -> {
                intent.getStringExtra("transfer_id")?.let {
                    BulkTransfer.cancel(it)
                }
                return START_STICKY
            }
        }
        Store.put(this, Store.K_BRIDGE_ON, "1")
        if (!running) BridgeLog.add(this, "Bridge ON")
        if (!running || worker?.isAlive != true) {
            val firstStart = !running
            running = true
            acquireTransportWakeLock()
            val gen = ++loopGeneration
            lastLoopTickElapsed = SystemClock.elapsedRealtime()
            worker = thread(name = "bridge-poll") { loop(gen) }
            if (firstStart) {
                thread(name = "bulk-cleanup", isDaemon = true) {
                    BulkTransfer.cleanupOrphans(this)
                }
            }
        }
        ensureSupervisor()
        ensureUiEndpoint()
        refreshNotification()
        return START_STICKY
    }

    private fun ensureSupervisor() {
        if (!running) return
        if (supervisorThread?.isAlive == true) return
        supervisorThread = thread(name = "bridge-supervisor", isDaemon = true) {
            while (running) {
                try { Thread.sleep(10_000L) }
                catch (_: InterruptedException) { if (!running) break }
                if (!running) break
                val now = SystemClock.elapsedRealtime()
                if (presenceBusy.get() && presenceStartedElapsed > 0L &&
                    now - presenceStartedElapsed > 25_000L) {
                    presenceBusy.set(false)
                }
                val lastTick = lastLoopTickElapsed
                val stalled = (worker?.isAlive != true) ||
                    (lastTick > 0L && now - lastTick > 25_000L)
                if (stalled) {
                    val stallSec = if (lastTick > 0L) (now - lastTick) / 1000L else -1L
                    BridgeLog.add(this,
                        "Watchdog: bridge-poll stalled (${stallSec}s) — respawning worker")
                    val old = worker
                    val gen = ++loopGeneration
                    lastLoopTickElapsed = now
                    try { old?.interrupt() } catch (_: Throwable) { }
                    stopRequestStream()
                    stopPushStream()
                    forcePresenceNow = true
                    forceRequestPollNow = true
                    worker = thread(name = "bridge-poll") { loop(gen) }
                    wakeLoop()
                }
            }
        }
    }

    private fun ensureUiEndpoint() {
        if (!running) return
        synchronized(uiLock) {
            if (uiThread?.isAlive == true && uiServer?.isClosed == false) return
            if (uiThread?.isAlive == true) return
            uiThread = thread(name = "ui-endpoint", isDaemon = true) { uiEndpoint() }
        }
    }

    private fun stopUiEndpoint() {
        synchronized(uiLock) {
            val s = uiServer
            uiServer = null
            try { s?.close() } catch (_: Throwable) { }
            try { uiThread?.interrupt() } catch (_: Throwable) { }
            uiThread = null
        }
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
        if (instance == this) instance = null
        running = false
        wakeLoop()
        unregisterNetWatch()
        unregisterDozeWatch()
        stopUiEndpoint()
        stopRequestStream()
        stopPushStream()
        closeSession()
        releaseWakeLock()
        try { supervisorThread?.interrupt() } catch (_: Throwable) { }
        supervisorThread = null
        try { presenceExec.shutdownNow() } catch (_: Throwable) { }
        try { requestExec.shutdownNow() } catch (_: Throwable) { }
        try { bgExec.shutdownNow() } catch (_: Throwable) { }
        super.onDestroy()
    }

    private fun stopBridge() {
        running = false
        wakeLoop()
        unregisterNetWatch()
        unregisterDozeWatch()
        stopUiEndpoint()
        BulkTransfer.clearSession()
        stopRequestStream()
        stopPushStream()
        closeSession()
        releaseWakeLock()
        thread {
            try {
                val url = Store.get(this, Store.K_SCRIPT_URL)
                val token = Store.get(this, Store.K_MUSE_TOKEN)
                if (url != null && token != null) {
                    BridgeClient.call(this, url, token, "phone_status",
                        JSONObject().put("status", "offline"))
                }
            } catch (e: Exception) { /* best effort */ }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /* ---------------- polling loop ---------------- */

    /** Local UI-tree endpoint: 127.0.0.1 only, Muse token required.
     *  Reached via SSH/Termux on the phone; never from the network.
     *  Self-healing supervisor loop: retries bind on EADDRINUSE or
     *  transient socket errors while [running] is true. */
    private fun uiEndpoint() {
        val pool = java.util.concurrent.Executors.newFixedThreadPool(8) { r ->
            Thread(r, "ui-endpoint-worker").apply { isDaemon = true }
        }
        var backoffMs = 400L
        try {
            while (running) {
                var server: java.net.ServerSocket? = null
                try {
                    val s = java.net.ServerSocket()
                    s.reuseAddress = true
                    s.bind(java.net.InetSocketAddress(
                        java.net.InetAddress.getByName("127.0.0.1"), 8766))
                    server = s
                    uiServer = s
                    backoffMs = 400L
                    while (running && !s.isClosed) {
                        val socket = s.accept()
                        pool.execute {
                            try {
                                socket.soTimeout = 5000
                                val rawIn = socket.getInputStream()
                                val requestLine = readHttpLine(rawIn) ?: ""
                                var token = ""
                                var watcherSecret = ""
                                var bulkId = ""
                                var bulkName = ""
                                var bulkSha = ""
                                var contentLength = 0L
                                var headerLines = 0
                                var headerBytes = 0
                                while (true) {
                                    val line = readHttpLine(rawIn) ?: break
                                    if (line.isEmpty()) break
                                    headerLines++; headerBytes += line.length
                                    if (headerLines > 32 || headerBytes > 8192) break
                                    val lower = line.lowercase()
                                    if (lower.startsWith("x-bridge-token:"))
                                        token = line.substringAfter(':').trim()
                                    if (lower.startsWith("x-watcher-secret:"))
                                        watcherSecret = line.substringAfter(':').trim()
                                    if (lower.startsWith("x-bulk-id:"))
                                        bulkId = line.substringAfter(':').trim()
                                    if (lower.startsWith("x-bulk-name:"))
                                        bulkName = line.substringAfter(':').trim()
                                    if (lower.startsWith("x-bulk-sha256:"))
                                        bulkSha = line.substringAfter(':').trim()
                                    if (lower.startsWith("content-length:"))
                                        contentLength = line.substringAfter(':').trim().toLongOrNull() ?: 0L
                                }
                                val isWatcherSync = requestLine.startsWith("POST /watcher/sync ")
                                val isBulkFeed = requestLine.startsWith("POST /bulk/feed ")
                                val maxBody = 64 * 1024
                                val length = contentLength.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                val reply = if (isWatcherSync) {
                                    val expectedSecret = WatcherScript.secret(this)
                                    val secretOk = java.security.MessageDigest.isEqual(
                                        watcherSecret.toByteArray(Charsets.UTF_8),
                                        expectedSecret.toByteArray(Charsets.UTF_8)
                                    )
                                    when {
                                        !secretOk -> "ERROR bad secret"
                                        contentLength < 0L || contentLength > maxBody -> "ERROR body too large"
                                        else -> WatcherSync.handleSync(
                                            this, readHttpBytes(rawIn, length))
                                    }
                                } else if (isBulkFeed) {
                                    val expected = Store.get(this, Store.K_MUSE_TOKEN)
                                    val tokenOk = expected != null &&
                                        java.security.MessageDigest.isEqual(
                                            token.toByteArray(Charsets.UTF_8),
                                            expected.toByteArray(Charsets.UTF_8)
                                        )
                                    when {
                                        !tokenOk -> "ERROR bad token"
                                        authBlocked != null ->
                                            "ERROR token $authBlocked — open Connect Muse"
                                        bulkId.isEmpty() || bulkName.isEmpty() || bulkSha.length != 64 ->
                                            "ERROR missing X-Bulk-Id / X-Bulk-Name / X-Bulk-Sha256"
                                        contentLength <= 0L -> "ERROR empty content-length"
                                        else -> {
                                            socket.soTimeout = 120_000
                                            BulkTransfer.handleFeed(
                                                this, bulkId, bulkName, contentLength, bulkSha, rawIn
                                            ) { msg -> setState(msg) }
                                        }
                                    }
                                } else {
                                    val expected = Store.get(this, Store.K_MUSE_TOKEN)
                                    val tokenOk = expected != null &&
                                        java.security.MessageDigest.isEqual(
                                            token.toByteArray(Charsets.UTF_8),
                                            expected.toByteArray(Charsets.UTF_8)
                                        )
                                    when {
                                        !tokenOk -> "ERROR bad token"
                                        authBlocked != null ->
                                            "ERROR token $authBlocked — open Connect Muse"
                                        contentLength < 0L || contentLength > maxBody ->
                                            "ERROR body too large"
                                        else -> {
                                            val t0 = System.currentTimeMillis()
                                            val res = handleUiCommand(
                                                readHttpBytes(rawIn, length).trim())
                                            BridgeMapView.TrafficPulses.record(
                                                System.currentTimeMillis() - t0)
                                            res
                                        }
                                    }
                                }
                                val bytes = reply.toByteArray(Charsets.UTF_8)
                                val out = socket.getOutputStream()
                                out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                                    "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n")
                                    .toByteArray())
                                out.write(bytes); out.flush()
                            } catch (_: Throwable) { /* one bad request */ }
                            try { socket.close() } catch (_: Throwable) {}
                        }
                    }
                } catch (t: Throwable) {
                    if (!running) break
                    BridgeLog.add(this,
                        "UI endpoint restarting: ${t.message?.take(60) ?: t.javaClass.simpleName}")
                } finally {
                    if (uiServer === server) uiServer = null
                    try { server?.close() } catch (_: Throwable) { }
                }
                if (running) {
                    try { Thread.sleep(backoffMs) }
                    catch (_: InterruptedException) { if (!running) break }
                    backoffMs = minOf(backoffMs * 2, 2000L)
                }
            }
        } finally {
            try { pool.shutdownNow() } catch (_: Throwable) { }
        }
    }

    private fun readHttpLine(input: java.io.InputStream): String? {
        val buf = java.io.ByteArrayOutputStream()
        var b = input.read()
        if (b < 0) return null
        while (b >= 0) {
            if (b == '\n'.code) break
            if (b != '\r'.code) buf.write(b)
            b = input.read()
        }
        return String(buf.toByteArray(), Charsets.UTF_8)
    }

    private fun readHttpBytes(input: java.io.InputStream, length: Int): String {
        if (length <= 0) return ""
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(buf, read, length - read)
            if (n < 0) break
            read += n
        }
        return String(buf, 0, read, Charsets.UTF_8)
    }

    private fun handleUiCommand(cmd: String): String {
        CompanionWatch.handleHeadlessCommand(this, this, cmd)?.let { return it }
        val tool = cmd.substringBefore(" ")
        val gated = mapOf("tap_node" to "tool_tap", "tap_text" to "tool_tap",
            "long_press_node" to "tool_tap", "set_text" to "tool_type",
            "gesture_swipe" to "tool_tap", "gesture_pinch" to "tool_tap")
        val key = gated[tool]
        if (key != null && Store.get(this, key) == "0")
            return "ERROR $tool tool is OFF — enable it in Settings → Control"
        val svc = UiTreeService.instance
        if (key != null && Store.get(this, Store.K_PAUSE_ON_TOUCH) == "1") {
            val touchAge = svc?.lastUserTouchAgeMs() ?: -1L
            if (touchAge in 0..5000L) {
                return "BUSY user is actively touching the screen — wait a moment"
            }
        }
        val parts = cmd.split(" ", limit = 4)
        return when (parts[0]) {
            "doctor" -> {
                val sb = StringBuilder()
                sb.append("bridge_on=").append(isOn(this)).append("\n")
                sb.append("email_picked=").append(Store.hasEmail(this)).append("\n")
                sb.append("set_up=").append(Store.isSetUp(this)).append("\n")
                sb.append("ui_control=").append(svc != null).append("\n")
                sb.append("shizuku=").append(PowerMode.shizukuState(this)).append("\n")
                sb.append("adb=").append(Store.get(this, Store.K_ADB_STATE) ?: "off").append("\n")
                sb.append("companion_terminal=").append(
                    CompanionWatch.rememberedTerminal(this) ?: "auto").append("\n")
                sb.append("quiet_mode=").append(Store.isQuietMode(this)).append("\n")
                sb.append("auto_wake=").append(Store.isAutoWakeOn(this)).append("\n")
                sb.append("firebase_ready=").append(SetupState.firebaseReady(this)).append("\n")
                sb.append("shell_tool=").append(Store.get(this, "tool_shell") == "1").append("\n")
                sb.append("last_session=").append(Store.get(this, "last_session") ?: "none").append("\n")
                sb.append("service_running=").append(isRunning()).append("\n")
                sb.append("ui_endpoint=").append(
                    if (uiServer?.isClosed == false && uiThread?.isAlive == true) "listening"
                    else "restarting").append("\n")
                sb.append("request_stream=").append(
                    if (requestStream?.isAliveAndFresh() == true) "healthy"
                    else "polling-fallback").append("\n")
                sb.append("request_stream_silence_s=").append(
                    requestStream?.silenceSeconds() ?: -1L).append("\n")
                if (disconnectedSinceMs > 0L) {
                    val since = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                        .format(java.util.Date(disconnectedSinceMs))
                    sb.append("disconnected_since=").append(since).append("\n")
                }
                sb.append("session_stream=").append(
                    if (sessionStream?.isAliveAndFresh() == true) "healthy"
                    else "polling-fallback").append("\n")
                for (item in HealthCheck.evaluate(this)) {
                    sb.append("health.").append(item.id).append("=")
                        .append(item.status).append(" ")
                        .append(item.reason).append("\n")
                }
                sb.setLength(sb.length - 1)
                sb.toString()
            }
            "capabilities" -> {
                val shizuku = PowerMode.shizukuState(this)
                val shell = PowerMode.shizukuGranted()
                "{\"ui_tree\":${svc != null},\"gestures\":${svc != null}," +
                    "\"screenshot\":false,\"shizuku\":\"$shizuku\"," +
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
                        BridgeLog.add(this, "Shell blocked (command not logged)")
                        "ERROR blocked command"
                    }
                    PowerMode.shizukuGranted() ->
                        PowerMode.shizukuShell(this, command)
                    else -> AdbClient.shell(this, command)
                }
            }
            "adb_pair" -> {
                if (Store.get(this, "tool_shell") != "1" &&
                    Store.isSetUp(this))
                    return "ERROR adb_pair needs the shell tool ON " +
                        "(Settings → Control)"
                val p2 = parts.getOrNull(1)?.split(",")
                AdbClient.pair(this, p2?.getOrNull(0)?.toIntOrNull() ?: 0,
                    p2?.getOrNull(1) ?: "")
            }
            "adb_connect" -> {
                if (Store.get(this, "tool_shell") != "1" &&
                    Store.isSetUp(this))
                    "ERROR adb_connect needs the shell tool ON " +
                        "(Settings → Control)"
                else AdbClient.connect(this,
                    parts.getOrNull(1)?.toIntOrNull() ?: 0)
            }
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
                        step.startsWith("batch ") ->
                            "ERROR nested batch not allowed"
                        step.startsWith("wait ") -> {
                            Thread.sleep((step.removePrefix("wait ")
                                .toLongOrNull() ?: 500)
                                .coerceIn(0, 15000)); "OK wait"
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
            "gesture_pinch" -> {
                val n = parts.getOrNull(1)?.split(",")?.mapNotNull { it.toIntOrNull() }
                if (n != null && n.size == 4) svc?.pinch(n[0], n[1], n[2], n[3])
                    ?: "ERROR accessibility not enabled"
                else "ERROR usage gesture_pinch cx,cy,fromDist,toDist"
            }
            else -> "ERROR unknown command"
        }
    }

    private fun loop(myGen: Int) {
        var lastPresenceElapsed = 0L
        var lastHealthProbeElapsed = 0L
        var lastAccRescueElapsed = 0L
        var lastPushPollElapsed = 0L
        var lastSanityPollElapsed = 0L
        var lastSessionSanityPollElapsed = 0L
        var lastActiveReqPollElapsed = 0L
        while (running && myGen == loopGeneration) {
            lastLoopTickElapsed = SystemClock.elapsedRealtime()
            try {
                val scriptUrl = Store.get(this, Store.K_SCRIPT_URL)
                val token = Store.get(this, Store.K_MUSE_TOKEN)
                if (scriptUrl == null || token == null) {
                    setState("Setup not finished — open the app")
                    sleepInterruptibly(15000)
                    continue
                }
                if (BridgeClient.tokenExpired(this)) {
                    Store.put(this, Store.K_FB_ERROR,
                        "Token expired — tap New token in Connect Muse")
                    setState("Token expired — tap New token")
                    sleepInterruptibly(5000)
                    continue
                }
                val fb = Store.get(this, Store.K_FB_URL)
                if (fb == null) {
                    Store.put(this, Store.K_FB_ERROR,
                        "Firebase not set up — finish setup step 6")
                    setState("Firebase not set up — finish step 6")
                    sleepInterruptibly(5000)
                    continue
                }
                val nowEl = SystemClock.elapsedRealtime()
                acquireTransportWakeLock()
                ensureUiEndpoint()
                val netUp = HealthCheck.internetOn(this)
                if (netUp && (forcePresenceNow ||
                        lastPresenceElapsed == 0L ||
                        nowEl - lastPresenceElapsed > 25_000L)) {
                    if (presenceBusy.compareAndSet(false, true)) {
                        forcePresenceNow = false
                        lastPresenceElapsed = nowEl
                        presenceStartedElapsed = nowEl
                        presenceExec.execute {
                            try {
                                writeFirebasePresence(fb, token)
                                try { HealthCheck.checkTransitions(this) }
                                catch (_: Exception) { }
                            } catch (_: Throwable) {
                            } finally {
                                presenceBusy.set(false)
                            }
                        }
                    }
                }
                if (UiTreeService.instance == null &&
                    nowEl - lastAccRescueElapsed > 60_000L &&
                    (PowerMode.shizukuGranted() || PowerMode.adbConnected(this))) {
                    lastAccRescueElapsed = nowEl
                    bgExec.execute {
                        try { PowerMode.autoEnableAccessibility(this) }
                        catch (_: Throwable) { }
                    }
                }
                if (lastHealthProbeElapsed == 0L ||
                    nowEl - lastHealthProbeElapsed > 180_000L) {
                    if (probeBusy.compareAndSet(false, true)) {
                        lastHealthProbeElapsed = nowEl
                        bgExec.execute {
                            try {
                                CompanionWatch.tryWakeAll(this, "health-cycle")
                                healthProbes(scriptUrl, token)
                            } catch (_: Throwable) {
                            } finally {
                                probeBusy.set(false)
                            }
                        }
                    }
                }
                if (!netUp) {
                    setState("Waiting for internet…")
                    sleepInterruptibly(3000)
                    continue
                }
                ensureRequestStream(fb, token)
                ensurePushStream(fb, token)
                SetupZipUpdate.maybeCheckAsync(this, fb, token)
                if (pushStream?.isAliveAndFresh() != true &&
                    nowEl - lastPushPollElapsed > 5000L) {
                    lastPushPollElapsed = nowEl
                    PushReceiver.checkAsync(this, authBlocked)
                }
                if (sessionId == null) {
                    if (requestStream?.isAliveAndFresh() == true) {
                        if (disconnectedSinceMs > 0L) {
                            val downSec = (System.currentTimeMillis() - disconnectedSinceMs) / 1000L
                            BridgeLog.add(this, "Firebase stream recovered after ${downSec}s")
                            disconnectedSinceMs = 0L
                        }
                        setState("Waiting for callers")
                        // Sanity poll on post-session close or every 15s so a missed SSE
                        // event (e.g. request arrived while previous session was closing)
                        // can never strand a caller for 125s.
                        if (forceRequestPollNow || nowEl - lastSanityPollElapsed > 15_000L) {
                            forceRequestPollNow = false
                            lastSanityPollElapsed = nowEl
                            pollFirebaseRequest(fb)
                        }
                        sleepInterruptibly(500)
                    } else {
                        if (disconnectedSinceMs == 0L) {
                            disconnectedSinceMs = System.currentTimeMillis()
                            BridgeLog.add(this,
                                "Firebase stream down (silence=${requestStream?.silenceSeconds() ?: -1}s)")
                        }
                        val since = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)
                            .format(java.util.Date(disconnectedSinceMs))
                        setState("Reconnecting since $since…")
                        pollFirebaseRequest(fb)
                        sleepInterruptibly(1500)
                    }
                } else {
                    pulseWakeLock(15_000L)
                    if (synchronized(chunkLock) { lastCallerSeq } == 0 &&
                        System.currentTimeMillis() - sessionStartedMs >
                        20000) {
                        BridgeLog.add(this,
                            "Session abandoned: no caller chunk in 20s")
                        setState("Session abandoned — waiting")
                        closeSession()
                        continue
                    }
                    if (System.currentTimeMillis() - lastActivityMs > 90000) {
                        setState("Session timed out — waiting")
                        closeSession()
                        continue
                    }
                    val base = firebase
                    if (base == null) {
                        setState("Firebase problem — session closed")
                        closeSession()
                        continue
                    }
                    val sStream = sessionStream
                    if (sStream == null || sStream.needsWatchdogRestart(60_000L)) {
                        sStream?.stop()
                        val gen = sessionGeneration
                        val fresh = FirebaseSse("$base/c.json") { _, path, data ->
                            if (gen == sessionGeneration) onCallerChunkEvent(path, data)
                        }
                        sessionStream = fresh
                        thread(name = "bridge-session-sse", isDaemon = true) { fresh.run() }
                    }
                    val gap = synchronized(chunkLock) {
                        pendingChunks.isNotEmpty() &&
                            !pendingChunks.containsKey(lastCallerSeq + 1)
                    }
                    val streamOk = sessionStream?.isAliveAndFresh() == true
                    val idleMs = System.currentTimeMillis() - lastActivityMs
                    val needSessionSanity = streamOk && !gap && idleMs > 5_000L &&
                        nowEl - lastSessionSanityPollElapsed > 3_000L
                    val worked = if (streamOk && !gap && !needSessionSanity) false else {
                        if (needSessionSanity) lastSessionSanityPollElapsed = nowEl
                        pollFirebase()
                    }
                    if (nowEl - lastActiveReqPollElapsed > 8_000L) {
                        lastActiveReqPollElapsed = nowEl
                        pollFirebaseRequestAsync(fb)
                    }
                    if (!socketAlive) {
                        setState("Session ended")
                        closeSession()
                    }
                    sleepInterruptibly(when {
                        streamOk && !gap -> 100
                        worked -> 10
                        idleMs < 10000 -> 40
                        else -> 500
                    })
                }
            } catch (e: InterruptedException) {
                if (!running) return
            } catch (t: Throwable) {
                setState("Reconnecting — ${t.message?.take(36) ?: "recovering"}")
                sleepInterruptibly(4000)
            }
        }
    }

    /** Throttled network probes for HealthCheck (plan step 2):
     *  script ping + Termux banner every 5 minutes. Offline
     *  records unknown, never a false broken. */
    private fun healthProbes(scriptUrl: String, token: String) {
        try {
            if (!HealthCheck.internetOn(this)) {
                HealthCheck.recordProbe(this, HealthCheck.SCRIPT,
                    null, "no internet")
            } else {
                val alive = try {
                    val res = BridgeClient.ping(scriptUrl, token)
                    val err = res.optString("error")
                    if (res.optBoolean("ok")) {
                        if (authBlocked != null) {
                            authBlocked = null
                            BridgeLog.add(this, "Token accepted again")
                        }
                        try {
                            BridgeClient.ensureRecoverySecret(
                                this, scriptUrl, token)
                        } catch (e: Exception) { /* old script */ }
                        true
                    } else {
                        if (err == "token_revoked" ||
                            err == "token_expired") {
                            if (authBlocked != err) {
                                authBlocked = err
                                BridgeLog.add(this,
                                    "Token $err — transport closed")
                                setState("Token $err — open Connect Muse")
                                closeSession()
                            }
                        }
                        false
                    }
                } catch (e: Exception) { false }
                HealthCheck.recordProbe(this, HealthCheck.SCRIPT,
                    alive, if (alive) "sheet + script ok"
                    else "not answering")
            }
            val banner = SshCheck.banner()
            lastSshdAwake = banner != null
            HealthCheck.recordProbe(this, HealthCheck.TERMUX,
                banner != null,
                if (banner != null) "sshd awake" else "sshd asleep")
            HealthCheck.checkTransitions(this)
        } catch (e: Exception) { /* next cycle */ }
    }

    /** Live presence in Firebase: s/<token-hash>/presence.json.
     *  Callers read this to know the phone is awake — no Sheet. */
    private fun writeFirebasePresence(fb: String, token: String) {
        try {
            val space = BridgeClient.sha256Hex(token)
            val body = JSONObject()
                .put("status", "online")
                .put("at", System.currentTimeMillis())
                .put("session", sessionId ?: "")
                .put("stream",
                    if (requestStream?.isAliveAndFresh() == true) "healthy"
                    else "polling-fallback")
                .put("ui_endpoint",
                    if (uiServer?.isClosed == false && uiThread?.isAlive == true) "listening"
                    else "restarting")
                .put("sse_silence_s", requestStream?.silenceSeconds() ?: -1L)
                .put("answered_ms", lastAnsweredMs)
                .put("session_bytes", sessionBytes.get())
                .put("session_cap_bytes", SESSION_BYTE_CAP)
                .put("session_budget_warn", sessionBudgetWarned)
                .put("last_session_error", lastSessionError ?: "")
                .put("flush_put_ms", lastFlushPutMs)
                .put("sshd", when (lastSshdAwake) {
                    true -> "awake"
                    false -> "asleep"
                    null -> "unknown"
                })
                .toString()
            val ok = httpJson("PUT", "$fb/s/$space/presence.json",
                body) != null
            if (ok) {
                Store.remove(this, Store.K_FB_ERROR)
                HealthCheck.recordProbe(this, HealthCheck.FIREBASE,
                    true, "database ok")
            } else if (!HealthCheck.internetOn(this)) {
                HealthCheck.recordProbe(this, HealthCheck.FIREBASE,
                    null, "no internet")
            } else {
                Store.put(this, Store.K_FB_ERROR,
                    "Firebase refused presence — check rules (step 6.5)")
                HealthCheck.recordProbe(this, HealthCheck.FIREBASE,
                    false, "Firebase refused — check rules (step 6.5)")
            }
        } catch (e: Exception) {
            if (!HealthCheck.internetOn(this)) {
                HealthCheck.recordProbe(this, HealthCheck.FIREBASE,
                    null, "no internet")
            } else {
                Store.put(this, Store.K_FB_ERROR,
                    "Firebase unreachable: ${e.message?.take(60)}")
                HealthCheck.recordProbe(this, HealthCheck.FIREBASE,
                    false, "Firebase unreachable")
            }
        }
    }

    /** Keep one SSE stream on the request node for the current
     *  Firebase/token pair; restart it if either changes. The
     *  event is a wake-up: the request itself is then read once
     *  through the same checked path polling uses, so partial
     *  patch events can never start a half-known session. */
    private fun ensureRequestStream(fb: String, token: String) {
        val space = BridgeClient.sha256Hex(token)
        val key = "$fb|$space"
        val cur = requestStream
        if (requestStreamKey == key && cur != null &&
            !cur.needsWatchdogRestart(60_000L)) return
        if (cur != null) {
            pulseWakeLock(10_000L)
            BridgeLog.add(this,
                "SSE watchdog: restarting request stream (${cur.silenceSeconds()}s silent)")
        }
        stopRequestStream()
        requestStreamKey = key
        val stream = FirebaseSse("$fb/s/$space/request.json") { _, _, _ ->
            if (running &&
                !BridgeClient.tokenExpired(this) &&
                Store.get(this, Store.K_FB_URL) == fb) {
                pollFirebaseRequestAsync(fb)
            }
        }
        requestStream = stream
        thread(name = "bridge-request-sse", isDaemon = true) { stream.run() }
    }

    private fun pollFirebaseRequestAsync(fb: String) {
        if (!reqPollBusy.compareAndSet(false, true)) return
        try {
            requestExec.execute {
                try {
                    if (running) pollFirebaseRequest(fb)
                } catch (_: Throwable) {
                } finally {
                    reqPollBusy.set(false)
                }
            }
        } catch (_: Throwable) {
            reqPollBusy.set(false)
        }
    }

    private fun stopRequestStream() {
        requestStream?.stop()
        requestStream = null
        requestStreamKey = null
    }

    /** Keep one SSE stream on the push request node; the event is
     *  only a wake-up — PushReceiver re-reads request.json through
     *  its checked path and dedupes by nonce, so partial events
     *  can never start a half-known push. */
    private fun ensurePushStream(fb: String, token: String) {
        val space = BridgeClient.sha256Hex(token)
        val key = "$fb|$space"
        val cur = pushStream
        if (pushStreamKey == key && cur != null &&
            !cur.needsWatchdogRestart(65_000L)) return
        stopPushStream()
        pushStreamKey = key
        val stream = FirebaseSse("$fb/s/$space/push/request.json") { _, _, _ ->
            if (running && !BridgeClient.tokenExpired(this) &&
                Store.get(this, Store.K_FB_URL) == fb) {
                PushReceiver.checkAsync(this, authBlocked)
            }
        }
        pushStream = stream
        thread(name = "bridge-push-sse", isDaemon = true) { stream.run() }
    }

    private fun stopPushStream() {
        pushStream?.stop()
        pushStream = null
        pushStreamKey = null
    }

    private fun pollFirebaseRequest(fb: String): Boolean {
        val seenAt = System.currentTimeMillis()
        var c: java.net.HttpURLConnection? = null
        return try {
            val token = Store.get(this, Store.K_MUSE_TOKEN) ?: return false
            val space = BridgeClient.sha256Hex(token)
            val u = java.net.URL("$fb/s/$space/request.json")
            c = u.openConnection() as java.net.HttpURLConnection
            c.connectTimeout = 4000; c.readTimeout = 4000
            c.setRequestProperty("Connection", "close")
            if (c.responseCode !in 200..299) {
                try { c.errorStream?.bufferedReader()?.use { it.readText() } } catch (_: Throwable) { }
                Store.put(this, Store.K_FB_ERROR,
                    "Firebase refused requests (HTTP " +
                        "${c.responseCode}) — check rules (step 6.5)")
                setState("Firebase problem — see live map")
                return false
            }
            Store.remove(this, Store.K_FB_ERROR)
            val body = c.inputStream.bufferedReader().use { it.readText() }
            if (body == "null" || body.isBlank()) return false
            val req = JSONObject(body)
            startSession(fb, space, req, seenAt)
        } catch (e: Exception) {
            Store.put(this, Store.K_FB_ERROR,
                "Firebase unreachable: ${e.message?.take(60)}")
            setState("Firebase problem — see live map")
            false
        } finally {
            try { c?.disconnect() } catch (_: Throwable) { }
        }
    }

    /** Single door into a session: the SSE wake-up and the
     *  polling fallback can race, but only one start wins. */
    private fun startSession(fb: String, space: String,
                             req: JSONObject, seenAt: Long): Boolean {
        synchronized(sessionLock) {
            val session = req.optString("session")
            if (session.isEmpty() || req.optBoolean("answered"))
                return false
            if (authBlocked != null) {
                httpJson("PUT",
                    "$fb/s/$space/request/answered.json",
                    "\"token_$authBlocked\"")
                BridgeLog.add(this,
                    "Connect refused: token $authBlocked")
                return true
            }
            if (sessionId != null) {
                if (session == sessionId) return false
                val idleMs = System.currentTimeMillis() - lastActivityMs
                if (idleMs < 8_000L) {
                    httpJson("PUT",
                        "$fb/s/$space/request/answered.json",
                        "\"busy\"")
                    BridgeLog.add(this,
                        "Connect refused: session busy (active ${idleMs / 1000}s ago)")
                    return false
                }
                // Warm or half-dead session superseded by a fresh caller request:
                // preempt immediately instead of stranding the caller for 90s.
                BridgeLog.add(this,
                    "Session preempted by new caller request (idle ${idleMs / 1000}s)")
                closeSession()
            }
            if (!openSshSocket()) {
                val woke = CompanionWatch.tryWakeSshBlocking(this, 2600L) &&
                    openSshSocket()
                if (!woke) {
                    lastSshdAwake = false
                    httpJson("PUT", "$fb/s/$space/request/answered.json",
                        "\"ssh_asleep\"")
                    setState("SSH asleep — open ${TerminalApps.primaryLabel(this)}")
                    return true
                }
            }
            CompanionWatch.resetSshBackoff()
            sessionId = session
            BridgeMapView.TrafficPulses.record(
                System.currentTimeMillis() - seenAt)
            BridgeClient.touchToken(this)
            firebase = "$fb/s/$space/$session"
            sessionStartedMs = System.currentTimeMillis()
            lastActivityMs = sessionStartedMs
            sessionBytes.set(0L)
            sessionBudgetWarned = false
            sessionLabel = req.optString("label", "Muse")
            lastCallerSeq = 0
            phoneSeq = 0
            synchronized(chunkLock) {
                prunedCallerSeq = 0
                pruneInFlight = false
            }
            lastClosedCheckMs = 0L
            closePending = false
            synchronized(chunkLock) { pendingChunks.clear() }
            val gen = ++sessionGeneration
            val base = firebase
            thread(name = "bridge-firebase-flush") {
                while (gen == sessionGeneration && sessionId != null) {
                    if (!flushFirebase(base, gen)) {
                        try { Thread.sleep(20) }
                        catch (_: InterruptedException) { break }
                    }
                }
            }
            val stream = FirebaseSse("$base/c.json") { _, path, data ->
                if (gen == sessionGeneration) onCallerChunkEvent(path, data)
            }
            sessionStream = stream
            thread(name = "bridge-session-sse", isDaemon = true) {
                stream.run()
            }
            // The answered flag is the caller's only signal to
            // proceed: verify it landed, retry, and abandon the
            // session at once if it cannot be written instead
            // of holding the bridge hostage.
            var answered = false
            for (attempt in 1..3) {
                if (httpJson("PUT", "$fb/s/$space/request/answered.json",
                        "true") != null) {
                    answered = true
                    break
                }
                try { Thread.sleep(300L * attempt) }
                catch (_: InterruptedException) { break }
            }
            if (!answered) {
                BridgeLog.add(this,
                    "Session abandoned: answered flag not written")
                setState("Firebase problem — see live map")
                closeSession()
                return true
            }
            lastAnsweredMs = System.currentTimeMillis() - seenAt
            httpJson("PUT", "$fb/s/$space/request/transport.json",
                "\"firebase\"")
            setState("Connected: $sessionLabel")
            BridgeLog.add(this, "Session started: $sessionLabel (firebase)")
            return true
        }
    }

    /** Caller chunks from the c stream: snapshot array/object,
     *  single put /<seq>, patch {"/<seq>": chunk}, closed marker. */
    private fun onCallerChunkEvent(path: String, data: Any?) {
        when {
            path == "/" && data is JSONArray -> {
                for (i in 1 until data.length()) {
                    val raw = data.optString(i)
                    if (raw.isNotEmpty()) deliverCallerChunk(i, raw)
                }
            }
            path == "/" && data is JSONObject -> {
                val keys = data.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val seq = key.trim('/').toIntOrNull()
                    val raw = data.optString(key)
                    when {
                        seq != null && raw.isNotEmpty() ->
                            deliverCallerChunk(seq, raw)
                        key.trim('/') == "closed" && raw == "1" ->
                            onCallerClosed()
                    }
                }
            }
            path == "/closed" && data?.toString() == "1" ->
                onCallerClosed()
            else -> {
                val seq = path.trim('/').toIntOrNull()
                val raw = data as? String
                if (seq != null && !raw.isNullOrEmpty()) {
                    deliverCallerChunk(seq, raw)
                }
            }
        }
    }

    private fun onCallerClosed() {
        val drained = synchronized(chunkLock) { pendingChunks.isEmpty() }
        if (drained) {
            setState("Session ended")
            closeSession()
        } else {
            // Final chunks still in a gap: close once they land.
            closePending = true
        }
    }

    /** Dedupe by sequence and hold out-of-order chunks until
     *  the gap fills, so no SSH byte is delivered twice or
     *  out of order whichever path (SSE or polling) brought it. */
    private fun deliverCallerChunk(seq: Int, raw: String) {
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
        synchronized(chunkLock) {
            if (seq <= lastCallerSeq || pendingChunks.containsKey(seq)) {
                return
            }
            pendingChunks[seq] = raw
            while (pendingChunks.containsKey(lastCallerSeq + 1)) {
                val next = lastCallerSeq + 1
                val value = pendingChunks.remove(next) ?: break
                val now = System.currentTimeMillis()
                val gap = if (lastActivityMs > 0L) now - lastActivityMs else 450L
                lastActivityMs = now
                BridgeMapView.TrafficPulses.record(gap.coerceAtMost(2500L))
                val bytes = try {
                    BridgeCrypto.decrypt(token, value)
                } catch (e: Exception) {
                    BridgeLog.add(this,
                        "firebase c$next decrypt failed: " +
                            "${e.message?.take(60)}")
                    setState("Firebase decrypt failed — session closed")
                    closeSession()
                    return
                }
                if (next <= 3) BridgeLog.add(this,
                    "firebase c$next ${bytes.size}B: " +
                        "(bytes not logged)")
                if (!countSessionBytes(bytes.size.toLong())) {
                    // Budget exceeded: chunk not delivered, session
                    // closed with the Drive-lane error.
                    return
                }
                try {
                    socket?.getOutputStream()?.apply {
                        write(bytes); flush()
                    }
                } catch (e: Exception) {
                    BridgeLog.add(this, "firebase c$next ssh write failed")
                    socketAlive = false
                    return
                }
                lastCallerSeq = next
            }
        }
        maybePruneCallerChunks()
        if (closePending &&
            synchronized(chunkLock) { pendingChunks.isEmpty() }) {
            closePending = false
            setState("Session ended")
            closeSession()
        }
    }

    /** Count plain session bytes (both directions) against the
     *  2 MB cap. Returns false when the cap is exceeded: the
     *  caller must not deliver/flush that piece. Warn state is
     *  surfaced in presence + notification at 75%. */
    private fun countSessionBytes(n: Long): Boolean {
        val total = sessionBytes.addAndGet(n)
        if (!sessionBudgetWarned &&
            total >= SESSION_BYTE_CAP * 3 / 4) {
            sessionBudgetWarned = true
            BridgeLog.add(this,
                "Session data high (${total / 1024} KB of " +
                    "${SESSION_BYTE_CAP / (1024 * 1024)} MB) — " +
                    "large files must use the Drive lane")
            setState("Session data high — large files via Drive lane")
        }
        if (total > SESSION_BYTE_CAP) {
            exceedSessionBudget()
            return false
        }
        return true
    }

    /** Close the session at the byte cap with a clear error the
     *  caller can read: presence last_session_error plus
     *  s/<space>/last_session_error.json (outside the session
     *  node, which closeSession deletes). Never a silent cut,
     *  and never an SSH/Firebase fallback for the file. */
    private fun exceedSessionBudget() {
        val message = "drive_lane_required: session byte budget " +
            "exceeded (${sessionBytes.get()} of $SESSION_BYTE_CAP bytes) " +
            "— move files via the Drive bulk/push lane, not SSH"
        lastSessionError = message
        BridgeLog.add(this, "Session closed: $message")
        setState("Session closed: 2 MB budget — use Drive lane")
        val token = Store.get(this, Store.K_MUSE_TOKEN)
        val fb = Store.get(this, Store.K_FB_URL)?.trimEnd('/')
        if (token != null && fb != null) {
            val space = BridgeClient.sha256Hex(token)
            val body = JSONObject()
                .put("error", "drive_lane_required")
                .put("message", message)
                .put("session", sessionId ?: "")
                .put("bytes", sessionBytes.get())
                .put("cap_bytes", SESSION_BYTE_CAP)
                .put("at", System.currentTimeMillis())
                .toString()
            thread(name = "bridge-budget-error", isDaemon = true) {
                httpJson("PUT",
                    "$fb/s/$space/last_session_error.json", body)
            }
        }
        closeSession()
    }

    /** Delete caller chunks already delivered to sshd, in batches,
     *  while the session runs — not only at closeSession. Without
     *  this, every SSE reconnect re-downloads the whole c node
     *  snapshot and burns Firebase quota (measured 2026-12-18:
     *  ~800 MB in a day of long sessions). The caller prunes its
     *  p/<seq> chunks the same way; neither side ever re-reads a
     *  delivered chunk, so old peers stay compatible. Pruning is
     *  best-effort on its own thread and never blocks delivery. */
    private fun maybePruneCallerChunks() {
        val base = firebase ?: return
        val gen = sessionGeneration
        val upto: Int
        synchronized(chunkLock) {
            if (pruneInFlight ||
                lastCallerSeq - prunedCallerSeq < PRUNE_EVERY) return
            pruneInFlight = true
            upto = lastCallerSeq
        }
        thread(name = "bridge-chunk-prune", isDaemon = true) {
            var ok = false
            try {
                val from = synchronized(chunkLock) { prunedCallerSeq } + 1
                if (from <= upto && gen == sessionGeneration) {
                    // One multi-path PATCH deletes the whole batch;
                    // null values delete keys in RTDB.
                    val body = JSONObject()
                    for (i in from..upto) body.put(i.toString(),
                        JSONObject.NULL)
                    if (httpJson("PATCH", "$base/c.json",
                            body.toString()) != null &&
                        gen == sessionGeneration) {
                        synchronized(chunkLock) {
                            if (upto > prunedCallerSeq) {
                                prunedCallerSeq = upto
                            }
                        }
                        ok = true
                    }
                }
            } catch (_: Exception) {
                // Retried on a later chunk; delivery is unaffected.
            } finally {
                synchronized(chunkLock) { pruneInFlight = false }
            }
            // More may have accumulated while pruning.
            if (ok && gen == sessionGeneration) maybePruneCallerChunks()
        }
    }

    private fun openSshSocket(): Boolean {
        return try {
            val s = Socket("127.0.0.1", 8022)
            s.tcpNoDelay = true
            socket = s
            socketAlive = true
            lastSshdAwake = true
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

    /* ---------------- Firebase (user's Firebase) ---------------- */

    private fun httpJson(method: String, url: String, body: String?): String? {
        return try {
            val conn = java.net.URL(FirebaseRest.silentUrl(method, url))
                .openConnection() as java.net.HttpURLConnection
            conn.requestMethod = method
            conn.connectTimeout = 8000
            conn.readTimeout = 8000
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json")
                conn.outputStream.use { it.write(body.toByteArray()) }
            }
            val code = conn.responseCode
            // Fully read and close so the connection returns to
            // the keep-alive pool instead of a fresh TLS handshake
            // for every chunk.
            val text = (if (code in 200..299) conn.inputStream
                else conn.errorStream)?.bufferedReader()
                ?.use { it.readText() }
            // print=silent writes answer 204 with no body: that
            // is success, reported as "" (callers test != null).
            if (code in 200..299) (text ?: "") else null
        } catch (e: Exception) { null }
    }

    /** Receive caller chunks. Polls only the next expected chunk
     *  (c/<seq>.json), never the whole c node: replies stay tiny
     *  however long the session runs, and queued chunks are drained
     *  back to back without sleeping between them. Returns true
     *  when at least one chunk was processed. */
    private fun pollFirebase(): Boolean {
        val base = firebase ?: return false
        var worked = false
        for (step in 1..50) {
            val seq = synchronized(chunkLock) { lastCallerSeq + 1 }
            val text = httpJson("GET", "$base/c/$seq.json", null)
                ?: return worked
            if (text == "null" || text.isBlank()) break
            val raw = try {
                org.json.JSONTokener(text.trim()).nextValue()
                    as? String ?: ""
            } catch (e: Exception) { "" }
            if (raw.isEmpty()) break
            // Same dedupe door as SSE: a chunk the stream
            // already delivered is ignored, never written twice.
            deliverCallerChunk(seq, raw)
            if (sessionId == null) return true
            worked = true
            if (synchronized(chunkLock) { lastCallerSeq } < seq) break
        }
        // Caller close marker, checked at most every 2 seconds.
        val now = System.currentTimeMillis()
        if (now - lastClosedCheckMs > 2000) {
            lastClosedCheckMs = now
            val closed = httpJson("GET", "$base/c/closed.json", null)
            if (closed?.trim() == "\"1\"") {
                onCallerClosed()
                return true
            }
        }
        return worked
    }

    private fun flushFirebase(base: String?, gen: Int): Boolean {
        if (base == null || gen != sessionGeneration) return false
        // Coalesce bursts: sshd often emits several small SSH
        // packets back to back (channel confirm, exec success,
        // data). Waiting 25ms to merge them into one chunk PUT
        // saves whole network round trips on warm commands.
        val small = synchronized(outBuffer) {
            outBuffer.size() in 1..4095
        }
        if (small) {
            try { Thread.sleep(25) } catch (_: InterruptedException) { }
        }
        val bytes: ByteArray
        synchronized(outBuffer) {
            if (outBuffer.size() == 0) return false
            bytes = outBuffer.toByteArray()
            outBuffer.reset()
        }
        val token = Store.get(this, Store.K_MUSE_TOKEN) ?: ""
        var off = 0
        while (off < bytes.size) {
            val end = minOf(off + 60000, bytes.size)
            if (!countSessionBytes((end - off).toLong())) {
                // Budget exceeded: this piece is not flushed and
                // the session is already closing with the
                // Drive-lane error.
                return true
            }
            phoneSeq++
            val b64 = BridgeCrypto.encrypt(token,
                bytes.copyOfRange(off, end))
            if (phoneSeq <= 3) BridgeLog.add(this,
                "firebase p$phoneSeq ${end - off}B: " +
                    "(bytes not logged)")
            val payload = JSONObject.quote(b64)
            var sent = false
            for (attempt in 1..3) {
                val putStart = System.currentTimeMillis()
                if (httpJson("PUT", "$base/p/$phoneSeq.json", payload) != null) {
                    lastFlushPutMs =
                        System.currentTimeMillis() - putStart
                    sent = true
                    break
                }
                if (attempt < 3) {
                    try { Thread.sleep(150L * attempt) } catch (_: InterruptedException) { break }
                }
            }
            if (!sent) {
                BridgeLog.add(this,
                    "firebase p$phoneSeq PUT failed after 3 attempts")
                setState("Firebase send failed — session closed")
                closeSession()
                return true
            }
            off = end
        }
        return true
    }

    private fun closeSession() {
        sessionGeneration++
        // Stop the c stream before deleting the session node,
        // so it cannot reconnect into a deleted path or feed
        // chunks into the next session.
        sessionStream?.stop()
        sessionStream = null
        closePending = false
        synchronized(chunkLock) { pendingChunks.clear() }
        if (sessionId != null) {
            BridgeLog.add(this, "Session ended: $sessionLabel")
            Store.put(this, "last_session",
                "$sessionLabel · ${java.text.SimpleDateFormat("HH:mm",
                    java.util.Locale.US).format(java.util.Date())} · " +
                    if (firebase != null) "Firebase" else "sheet")
        }
        // Firebase cleanup: delete this session's data so nothing piles up.
        firebase?.let { base ->
            thread { httpJson("DELETE", "$base.json", null) }
        }
        socketAlive = false
        try { socket?.close() } catch (e: Exception) { }
        socket = null
        sessionId = null
        sessionLabel = null
        firebase = null
        synchronized(outBuffer) { outBuffer.reset() }
        // Immediately check for any caller request that arrived while this session was closing.
        forceRequestPollNow = true
        wakeLoop()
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
        val reconnectIntent = PendingIntent.getService(
            this, 2,
            Intent(this, BridgeService::class.java).setAction(ACTION_RECONNECT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val degraded = stateText.startsWith("Reconnecting") ||
            stateText.startsWith("Firebase problem") ||
            stateText.startsWith("Waiting for internet")
        val title = if (degraded) "Muse Bridge — ON (reconnecting)"
        else "Muse Bridge — ON"
        val b = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_bridge_notif)
            .setColor(android.graphics.Color.rgb(45, 212, 191))
            .setContentTitle(title)
            .setContentText(stateText)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Turn off", stopIntent).build())
        if (degraded) {
            b.addAction(Notification.Action.Builder(null, "Reconnect", reconnectIntent).build())
        }
        b.addAction(Notification.Action.Builder(null, "Open app", openIntent).build())
        return b.build()
    }

    companion object {
        // Prune consumed session chunks in batches of this many, so
        // a reconnect snapshot holds at most a batch, not the
        // whole session.
        const val PRUNE_EVERY = 2
        // 2 MB plain-byte session cap, both directions combined.
        const val SESSION_BYTE_CAP = 2L * 1024 * 1024
        const val CHANNEL = "bridge"
        const val NOTIF_ID = 42
        const val ACTION_STOP = "com.musebridge.STOP"
        const val ACTION_RECONNECT = "com.musebridge.RECONNECT"
        const val ACTION_BULK_ALLOW_SESSION = "com.musebridge.BULK_ALLOW_SESSION"
        const val ACTION_BULK_APPROVE = "com.musebridge.BULK_APPROVE"
        const val ACTION_BULK_DENY = "com.musebridge.BULK_DENY"
        const val ACTION_BULK_CANCEL = "com.musebridge.BULK_CANCEL"

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, BridgeService::class.java))
        }

        fun stop(ctx: Context) {
            ctx.startService(
                Intent(ctx, BridgeService::class.java).setAction(ACTION_STOP))
        }

        fun isOn(ctx: Context): Boolean = Store.get(ctx, Store.K_BRIDGE_ON) == "1"

        @Volatile var instance: BridgeService? = null

        /** Actual running state, not the stored ON flag. */
        fun isRunning(): Boolean = instance != null
    }
}
