package app.tether.audio

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import app.tether.R
import app.tether.adb.Adb
import app.tether.adb.HelperLife
import app.tether.adb.HelperRecoveryPlatform
import app.tether.adb.HelperRecoverySupervisor
import app.tether.adb.HelperStartResult
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * App side of the shell-helper link (protocol §6). SELinux does not let the shell domain connect to an
 * app's Unix socket, so the helper (uid 2000) listens on 127.0.0.1:<port> and we connect to it. The
 * helper and we prove to each other that we know the random token passed on its command line (HMAC challenge-
 * response, protocol §6); the token itself never crosses the socket, and a new one is made for every launch.
 */
class HelperBridge(private val ctx: Context) {
    companion object {
        const val TAG = "Tether"
        const val HELLO = 1; const val START = 2; const val STOP = 3; const val DOWN = 4; const val UP = 5
        const val INFO = 6; const val PROBE = 7; const val QUIT = 8; const val SELFTEST = 9; const val AUTH = 10
        const val NET = 11; const val CHALLENGE = 12; const val PROOF = 14; const val LOCAL = 15; const val CALL = 16; const val DIAG = 17; const val MODULE = 18
        const val PING = 19
        private const val NOTIF_RECOVERY = 31
        private const val PREF_BLOCKED = "audio_blocked_fingerprint"
        private const val PREF_ZERO_CALLS = "audio_zero_calls"
        /** Largest frame we accept from the helper (a 20 ms PCM frame is 640 bytes; JSON infos are small). */
        const val MAX_FRAME = 1 shl 20

        /** Call-audio level by Android version, see [audioLevel]. */
        fun audioLevelFor(sdk: Int) = when {
            sdk >= 33 -> "full"
            sdk >= 30 -> "fallback"
            else -> "unavailable"
        }
    }

    private val prefs = ctx.getSharedPreferences("helper", Context.MODE_PRIVATE)
    /** The running helper's port: a new one each launch, so an app squatting on it cannot keep call audio off. */
    @Volatile var port: Int = prefs.getInt("port", 0).takeIf { it > 0 } ?: newPort()
        private set

    private fun newPort(): Int = (47000 + SecureRandom().nextInt(2000)).also { prefs.edit().putInt("port", it).apply() }
    /** The running helper's token (set when we launch it; a new one each launch). */
    @Volatile private var token: String = prefs.getString("token", null) ?: newToken()

    private fun newToken(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        .also { prefs.edit().putString("token", it).apply() }

    @Volatile private var sock: Socket? = null
    @Volatile private var out: DataOutputStream? = null
    @Volatile var hello: JSONObject? = null; private set
    @Volatile var lastInfo: JSONObject? = null; private set
    /**
     * The call-audio Magisk module as the helper last reported it (MODULE, helper MagiskModule): `{state, why?, error?,
     * notes?}`; null until asked.
     */
    @Volatile var module: JSONObject? = null

    /** Asks the helper about the module ([action]: state, install, remove, reboot) and keeps its answer in [module]. */
    fun module(action: String): JSONObject? =
        request("module", if (action == "install") 150 else 60, JSONObject().put("do", action))?.also { module = it; onChange?.invoke() }

    /**
     * The helper switches this phone's mics off in the codec (a rooted Qualcomm phone, helper CodecMic): its hello, or
     * a later uplink report (the helper asks su once it is up, so its hello may come first).
     */
    val codecMic: Boolean get() = hello?.optBoolean("codecMic") == true || lastUplink?.optBoolean("codecMic") == true ||
        lastInfo?.optJSONObject("uplink")?.optBoolean("codecMic") == true
    /** Standing-delay figures of the last bridged call (capture backlog, inject queue, drops). */
    @Volatile var lastStats: JSONObject? = null; private set
    /** The helper's uplink report (mic mute, uplink check), from the start INFO or a later `{uplink}` INFO; null between calls. */
    @Volatile var lastUplink: JSONObject? = null; private set
    /** The helper's report on the phone's own mic in this call (INFO `mic`: setting, path, redirect mode); null between calls. */
    @Volatile var lastMic: JSONObject? = null; private set
    /** Every mic report (also the one inside the start INFO). */
    @Volatile var onMic: ((JSONObject) -> Unit)? = null
    @Volatile var onDown: ((ShortArray) -> Unit)? = null
    /** A call's start INFO (methods, mutes, errors). */
    @Volatile var onInfo: ((JSONObject) -> Unit)? = null
    /** A path-watch finding during a call (INFO `path`: `event`, `note`). */
    @Volatile var onPath: ((JSONObject) -> Unit)? = null
    /** Samsung's call-forwarding mode: the helper's last `callFwd` report (switched on, off and why, failed). */
    @Volatile var lastCallFwd: JSONObject? = null; private set
    /** Every `callFwd` report, from a start INFO or the one the helper sends when the mode goes off. */
    @Volatile var onCallFwd: ((JSONObject) -> Unit)? = null
    /** A diagnostics snapshot the helper took by itself (INFO `{autodiag, trigger, testLine}`: a dead path, a call's end). */
    @Volatile var onDiag: ((JSONObject) -> Unit)? = null
    /** A SIM's foreground call changed its precise state (INFO `{precise: {sub, fg, bg, ringing}}`: dialing, alerting, …). */
    @Volatile var onPrecise: ((JSONObject) -> Unit)? = null
    /**
     * Id of the last START sent; its start INFO echoes it. [lastInfo] is cleared with every START, so until this call's
     * paths are open (the helper waits for the call's audio mode) nothing of the previous call is taken for this one's.
     */
    @Volatile var startId = 0; private set
    /** Every uplink report (also the one inside the start INFO). */
    @Volatile var onUplink: ((JSONObject) -> Unit)? = null
    @Volatile var onChange: (() -> Unit)? = null
    @Volatile private var pending: Pair<String, CompletableFuture<JSONObject>>? = null
    private val pingLock = Any()
    private var pingPending: Pair<String, CompletableFuture<String>>? = null

    val connected get() = sock != null && hello != null

    /** Kept for symmetry with the service start-up; tries to attach to an already running helper. */
    fun listen() {
        Thread({ tryConnect() }, "helper-connect").start()
    }

    @Synchronized fun tryConnect(): Boolean {
        if (sock != null) return true
        return try {
            val s = Socket()
            s.connect(InetSocketAddress("127.0.0.1", port), 500)
            s.tcpNoDelay = true
            s.soTimeout = 1500
            val input = DataInputStream(s.getInputStream().buffered())
            val o = DataOutputStream(s.getOutputStream().buffered())
            // Whoever listens must first send a challenge and then prove it knows the token: nothing is sent to an
            // impostor that took the port, and the token never goes on the wire.
            val ours = ByteArray(16).also { SecureRandom().nextBytes(it) }
            if (!app.tether.helper.HelperAuth.appAuthenticate(input, o, token, ours)) {
                Log.w(TAG, "the listener on the helper port could not prove itself: not using it"); s.close(); return false
            }
            s.soTimeout = 0
            sock = s
            out = o
            // Downlink audio is encoded on this thread: urgent-audio priority keeps it on a fast core
            // (at default priority a call in the background measured 6.4 ms per Opus frame instead of ~2 ms).
            Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO); readLoop(s, input) }, "helper-rx").start()
            repeat(20) { if (hello != null) return true; Thread.sleep(50) }
            hello != null
        } catch (e: Exception) {
            false
        }
    }

    private fun readLoop(c: Socket, input: DataInputStream) {
        try {
            while (true) {
                val type = input.readUnsignedByte()
                val len = input.readInt()
                if (len !in 0..MAX_FRAME) throw java.io.IOException("helper frame of $len bytes")
                val p = ByteArray(len).also { input.readFully(it) }
                when (type) {
                    HELLO -> {
                        hello = JSONObject(String(p))
                        clearRecoveryNotice()
                        Log.i(TAG, "helper connected: $hello")
                        onChange?.invoke()
                    }
                    DOWN -> {
                        val s = ShortArray(len / 2) { (p[2 * it].toInt() and 0xff or (p[2 * it + 1].toInt() shl 8)).toShort() }
                        onDown?.invoke(s)
                    }
                    INFO -> {
                        val o = JSONObject(String(p))
                        val pend = pending
                        if (o.has("pong")) {
                            val pong = o.optString("pong")
                            synchronized(pingLock) {
                                val waiting = pingPending
                                if (waiting != null && waiting.first == pong) waiting.second.complete(pong)
                            }
                        } else if (o.has("autodiag")) {
                            Log.i(TAG, "helper diagnostics snapshot: ${o.optString("trigger")}")
                            onDiag?.invoke(o)
                        } else if (o.has("precise")) {
                            o.optJSONObject("precise")?.let { pc -> Log.i(TAG, "helper precise call state: $pc"); onPrecise?.invoke(pc) }
                        } else if (pend != null && o.has(pend.first)) {
                            pending = null
                            pend.second.complete(o.getJSONObject(pend.first))
                        } else if (o.has("stats")) {
                            lastStats = o.getJSONObject("stats")
                            lastUplink = null; lastMic = null
                            Log.i(TAG, "helper call-audio stats: $lastStats")
                        } else if (o.has("capture") || o.has("inject")) {
                            if (o.has("id") && o.optInt("id", -1) != startId) { Log.i(TAG, "start info of an older start dropped"); continue }
                            lastInfo = o
                            lastUplink = o.optJSONObject("uplink")
                            lastMic = o.optJSONObject("mic")
                            Log.i(TAG, "helper info: $o")
                            onInfo?.invoke(o)
                            lastUplink?.let { u -> onUplink?.invoke(u) }
                            lastMic?.let { m -> onMic?.invoke(m) }
                            o.optJSONObject("callFwd")?.let { f -> lastCallFwd = f; onCallFwd?.invoke(f) }
                            onChange?.invoke()
                        } else if (o.has("callFwd")) {
                            o.optJSONObject("callFwd")?.let { f -> lastCallFwd = f; Log.i(TAG, "helper call forwarding: $f"); onCallFwd?.invoke(f) }
                        } else if (o.has("path")) {
                            o.optJSONObject("path")?.let { pth -> Log.i(TAG, "helper path: $pth"); onPath?.invoke(pth) }
                        } else if (o.has("uplink") || o.has("mic")) {
                            o.optJSONObject("uplink")?.let { u -> lastUplink = u; Log.i(TAG, "helper uplink: $u"); onUplink?.invoke(u) }
                            o.optJSONObject("mic")?.let { m -> lastMic = m; Log.i(TAG, "helper mic: $m"); onMic?.invoke(m) }
                            onChange?.invoke()
                        } else {
                            // A reply that came after its request timed out: never mistaken for the audio methods.
                            Log.i(TAG, "late helper reply dropped: ${o.keys().asSequence().toList()}")
                        }
                    }
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "helper disconnected: ${e.message}")
        } finally {
            if (sock === c) {
                val wasUp = hello != null
                sock = null; out = null; hello = null; lastInfo = null; lastUplink = null; lastMic = null
                // In the link log: a helper gone with adbd (USB unplug on Samsung, Wi-Fi off) explains silent calls later.
                if (wasUp) app.tether.link.LinkLog.add("audio helper stopped (its connection closed)" +
                    (if (whyStopped() == "wifi") ": the phone is not on Wi-Fi, so it cannot start again until Wi-Fi is on for a moment" else ""))
                // Whoever waits for an answer from this helper stops waiting now (not after its 20-25 s timeout).
                pending?.second?.completeExceptionally(java.io.IOException("helper gone")); pending = null
                // Start recovery at once rather than waiting for the next reconcile tick.
                if (wasUp) kick()
            }
            runCatching { c.close() }
            onChange?.invoke()
        }
    }

    private fun send(type: Int, payload: ByteArray = ByteArray(0)): Boolean {
        val o = out ?: return false
        return try {
            synchronized(o) { o.writeByte(type); o.writeInt(payload.size); o.write(payload); o.flush() }
            true
        } catch (e: Exception) {
            false
        }
    }

    /**
     * [testLine]: the call is Tether's own test line (no network behind it): the helper plays the far end's listener.
     * [mic]: the phone-mic setting (MicPath.Setting: auto, mute, open); [micMute]: with "mute", whether to mute this
     * call (see LocalMutes); [micCheck]: then watch the uplink; [redirect]: what this phone remembers of the redirect modes.
     */
    fun start(rate: Int, capture: String = "auto", inject: String = "auto", injectMs: Int = 40, testLine: Boolean = false,
              mic: String = "auto", micMute: Boolean = false, micCheck: Boolean = true, redirect: JSONObject = JSONObject(),
              muteMemory: String? = null, active: Boolean = true, callFwd: String? = null): Boolean {
        val id = ++startId
        lastInfo = null; lastUplink = null; lastMic = null
        return send(START, JSONObject().put("id", id).put("rate", rate).put("capture", capture).put("inject", inject).put("injectMs", injectMs)
            .put("testLine", testLine).put("mic", mic).put("micMute", micMute).put("micCheck", micCheck).put("redirect", redirect)
            .put("muteMemory", muteMemory ?: JSONObject.NULL).put("active", active)
            .apply { callFwd?.let { put("callFwd", it) } }
            .toString().toByteArray())
    }

    /** The phone-mic setting changed during a bridged call. */
    fun local(mic: String, micMute: Boolean, micCheck: Boolean, redirect: JSONObject = JSONObject(), muteMemory: String? = null) =
        send(LOCAL, JSONObject().put("mic", mic).put("micMute", micMute).put("micCheck", micCheck).put("redirect", redirect)
            .put("muteMemory", muteMemory ?: JSONObject.NULL).toString().toByteArray())

    /** The bridged call is now active (connected) or no longer: the helper passes the uplink only while it is. */
    fun call(active: Boolean) = send(CALL, JSONObject().put("active", active).toString().toByteArray())

    fun stop() = send(STOP)

    fun up(pcm: ShortArray): Boolean {
        val b = ByteArray(pcm.size * 2)
        for (i in pcm.indices) { b[2 * i] = pcm[i].toInt().toByte(); b[2 * i + 1] = (pcm[i].toInt() shr 8).toByte() }
        return send(UP, b)
    }

    fun quit() = send(QUIT)

    /**
     * Network switches (mobile data, hotspot, Bluetooth tethering). [what] null only reads the state.
     * Returns {"data","hotspot","bt"[,"err"]} or null when the helper is not reachable.
     */
    private val requestLock = Any()

    fun net(what: String? = null, on: Boolean = false, sub: Int? = null, extra: JSONObject? = null): JSONObject? {
        // Its own lock, not the bridge's monitor: a slow switch must never hold up tryConnect / audio control.
        synchronized(requestLock) {
            val f = CompletableFuture<JSONObject>()
            pending = "net" to f
            val req = (extra ?: JSONObject()).apply { if (what != null) put("what", what).put("on", on); sub?.let { put("sub", it) } }
            if (!send(NET, req.toString().toByteArray())) { pending = null; return null }
            return try { f.get(25, TimeUnit.SECONDS) } catch (e: Exception) { pending = null; null }
        }
    }

    /** Sends PROBE / SELFTEST / DIAG (with [body], e.g. `{methods, micMute}`) and waits for the matching INFO. */
    fun request(kind: String, timeoutSec: Long = 20, body: JSONObject? = null): JSONObject? {
        synchronized(requestLock) {
            val f = CompletableFuture<JSONObject>()
            pending = kind to f
            val type = when (kind) { "probe" -> PROBE; "diag" -> DIAG; "module" -> MODULE; else -> SELFTEST }
            if (!send(type, body?.toString()?.toByteArray() ?: ByteArray(0))) { pending = null; return null }
            return try { f.get(timeoutSec, TimeUnit.SECONDS) } catch (e: Exception) { pending = null; null }
        }
    }

    /**
     * Authenticated liveness round trip. It says nothing about a socket that is merely open:
     * a hung helper stops answering this, and the supervisor replaces it. The frame is
     * side-effect-free, unlike the self-test's `PROBE`, which stops the active call audio.
     */
    fun ping(timeoutMs: Long = 1_500): Boolean {
        if (!connected) return false
        val nonce = java.util.UUID.randomUUID().toString()
        val f = CompletableFuture<String>()
        synchronized(pingLock) {
            if (pingPending != null) return false
            pingPending = nonce to f
        }
        if (!send(PING, JSONObject().put("n", nonce).toString().toByteArray())) {
            synchronized(pingLock) { if (pingPending?.first == nonce) pingPending = null }
            return false
        }
        return try {
            f.get(timeoutMs, TimeUnit.MILLISECONDS) == nonce
        } catch (e: Exception) {
            false
        } finally {
            synchronized(pingLock) { if (pingPending?.first == nonce) pingPending = null }
        }
    }

    /**
     * Shell command that starts the helper detached from the ADB stream. The subshell + setsid detach it
     * into its own session; the trailing sleep keeps the ADB shell (and its process group) alive until
     * that has happened, otherwise adbd can kill the child while the stream closes. It still stays in adbd's cgroup
     * (the shell user may not move itself out), so it ends when adbd stops: see [HelperLife] (issues #26, #29).
     */
    fun launchCommand(): String {
        val apk = ctx.applicationInfo.sourceDir
        // Any older helper (previous install or token) is stopped first so the new one can take the port. The class
        // name is spelled through a variable so pkill never matches this launching shell itself.
        return "pkill -f 'app[.]tether[.]helper[.]HelperMain serve' 2>/dev/null; sleep 0.3; " +
            "(M=HelperMain; setsid sh -c \"CLASSPATH=$apk exec app_process / app.tether.helper.\$M serve $port $token\" " +
            "</dev/null >/data/local/tmp/tether-helper.log 2>&1 &); sleep 1; echo launched"
    }

    /** Switches Samsung's call-forwarding mode off without the helper's server. */
    fun callFwdOffCommand(): String =
        "CLASSPATH=${ctx.applicationInfo.sourceDir} app_process / app.tether.helper.HelperMain callfwd off 2>&1"

    /** Runs [callFwdOffCommand] over the app's adb connection: null when both switches read off, else why not. */
    fun callFwdOffWithoutHelper(timeoutMs: Long = 15_000): String? = runCatching {
        val out = pool.submit<String> { Adb.get(ctx).shell(callFwdOffCommand()) }.get(timeoutMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (out.contains("off: true")) null else "the phone did not confirm it: ${out.trim().take(200)}"
    }.getOrElse { (it.cause ?: it).message ?: it.javaClass.simpleName }

    /** A helper started from an older APK keeps running old code after an update: replace it. */
    val isStale: Boolean get() {
        val h = hello ?: return false
        return h.optString("apk") != ctx.applicationInfo.sourceDir
    }

    private val pool = java.util.concurrent.Executors.newCachedThreadPool { r -> Thread(r, "helper-launch").apply { isDaemon = true } }
    private val recoveryWork = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "helper-recovery").apply { isDaemon = true } }
    private val recoveryBusy = java.util.concurrent.atomic.AtomicBoolean(false)
    private val forceNextLaunch = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var lastError = "helper did not connect"
    @Volatile private var lastFailure: String? = null

    private val recovery = HelperRecoverySupervisor(
        platform = object : HelperRecoveryPlatform {
            override fun nowMs(): Long = android.os.SystemClock.elapsedRealtime()
            override fun probe(): Boolean = ping()
            override fun start(): HelperStartResult {
                val err = launch()
                if (err == null) {
                    lastFailure = null
                    return HelperStartResult.STARTED
                }
                lastError = err
                if (err != lastFailure) {
                    lastFailure = err
                    app.tether.link.LinkLog.add("audio helper did not start: $err")
                }
                Log.w(TAG, "helper launch failed: $err")
                return HelperStartResult.FAILED
            }
            override fun isConnected(): Boolean = connected
        },
        notify = { reason ->
            app.tether.link.LinkLog.add(reason)
            showRecoveryNotice(reason)
        }
    )

    private fun showRecoveryNotice(reason: String) {
        val text = if (reason.startsWith("platform refused")) ctx.getString(R.string.helper_recovery_refused)
            else ctx.getString(R.string.helper_recovery_paused)
        val pi = PendingIntent.getActivity(ctx, 0, Intent(ctx, app.tether.ui.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val n = Notification.Builder(ctx, app.tether.TetherApp.CH_SETUP)
            .setSmallIcon(R.drawable.ic_tether)
            .setContentTitle(ctx.getString(R.string.step_helper))
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.notify(NOTIF_RECOVERY, n) }
    }

    private fun clearRecoveryNotice() {
        runCatching { ctx.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_RECOVERY) }
    }

    /** Why the last start failed, while the helper is not running: shown under "Stopped" and kept in the link log. */
    val failure: String? get() = if (connected) null else lastFailure

    /**
     * Starts (or replaces) the helper in the background and returns at once. Recovery is single-flight,
     * backed off and stopped by the circuit breaker; a failed probe restarts a hung helper.
     */
    fun kick() {
        if (connected && !isStale) {
            forceNextLaunch.set(false)
            return
        }
        val force = forceNextLaunch.getAndSet(false)
        if (!recoveryBusy.compareAndSet(false, true)) {
            if (force) forceNextLaunch.set(true)
            return
        }
        recoveryWork.execute {
            try {
                val outcome = when {
                    force -> recovery.userStart()
                    connected && isStale -> recovery.deliberateReplace()
                    else -> recovery.probeTick()
                }
                if (outcome == HelperRecoverySupervisor.Outcome.STARTED ||
                    outcome == HelperRecoverySupervisor.Outcome.NOT_NEEDED) lastFailure = null
            } finally {
                recoveryBusy.set(false)
                onChange?.invoke()
                if (forceNextLaunch.get()) kick()
            }
        }
    }

    /** Periodic authenticated liveness check, only for a connected helper. */
    fun probeNow() {
        if ((ctx as? app.tether.TetherApp)?.prefs?.getBoolean("adb_paired", false) != true) return
        if (!connected || isStale) { kick(); return }
        if (!recoveryBusy.compareAndSet(false, true)) return
        recoveryWork.execute {
            try { recovery.probeTick() } finally {
                recoveryBusy.set(false)
                onChange?.invoke()
                if (forceNextLaunch.get()) kick()
            }
        }
    }

    /** Waits (bounded) for a running helper; null when it is up, otherwise the reason. */
    fun ensureRunning(waitMs: Long = 25_000, user: Boolean = true): String? {
        if ((connected || tryConnect()) && !isStale) return null
        if (user) forceNextLaunch.set(true)
        kick()
        val end = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < end) {
            if (connected && !isStale) return null
            if (!recoveryBusy.get() && forceNextLaunch.get()) kick()
            if (!recoveryBusy.get() && !forceNextLaunch.get()) break
            Thread.sleep(100)
        }
        return if (connected && !isStale) null else if (recoveryBusy.get() || forceNextLaunch.get()) "starting" else (lastFailure ?: lastError)
    }

    private fun launch(): String? {
        if (connected && !isStale && ping(500)) return null
        if (connected || tryConnect()) {
            // A helper that is connected but does not answer the ping is hung (or stale): replace it.
            if (!isStale && connected && ping(500)) return null
            Log.i(TAG, "helper is stale or did not answer a probe; restarting it")
            quit()
            repeat(20) { if (!connected) return@repeat; Thread.sleep(100) }
            runCatching { sock?.close() }
            sock = null; out = null; hello = null
            Thread.sleep(300)
        }
        if (connected || tryConnect()) return null
        // No adbd to reach without Wi-Fi (Wireless debugging is off): say so instead of three ADB attempts (#26, #29).
        if (whyStopped() == "wifi") return "the Android phone is not on Wi-Fi, so Wireless debugging is off and the helper cannot start"
        token = newToken()   // a fresh token for every launch
        port = newPort()
        val f = pool.submit<String> { Adb.get(ctx).shell(launchCommand()) }
        return try {
            f.get(12, TimeUnit.SECONDS)
            repeat(25) { if (tryConnect()) return null; Thread.sleep(200) }
            Adb.reset()
            "helper did not connect"
        } catch (t: Throwable) {
            // Timeout or a dead session: throw the connection away so the next attempt starts clean.
            f.cancel(true)
            val cause = (t as? java.util.concurrent.ExecutionException)?.cause ?: t
            val last = if (t is java.util.concurrent.TimeoutException) "adb session timed out" else (cause.message ?: cause.javaClass.simpleName)
            Log.w(TAG, "helper launch failed: $last")
            Adb.reset()
            last
        }
    }

    fun state(): JSONObject {
        val info = lastInfo
        val u = lastUplink
        return JSONObject()
            .put("state", if (connected) "running" else "stopped")
            .apply { info?.optString("inject")?.takeIf { it.isNotEmpty() && it != "null" }?.let { put("method", it) } }
            .apply { info?.optString("capture")?.takeIf { it.isNotEmpty() && it != "null" }?.let { put("capture", it) } }
            .put("up", info?.optString("inject")?.let { it.isNotEmpty() && it != "null" } ?: false)
            .put("down", info?.optString("capture")?.let { it.isNotEmpty() && it != "null" } ?: false)
            .put("audio", audioLevel())
            // A redirect mode took the call off the phone: fully silent. After the uplink check undid the mic mute (or a
            // redirect mode was undone), the phone is no longer fully silent.
            .apply { info?.optString("silent")?.takeIf { it.isNotEmpty() }?.let { put("silent", silentNow(it, u, lastMic)) } }
            // Without Wi-Fi (issues #26, #29): why it cannot start, or that it would stop (see HelperLife).
            .apply {
                whyStopped()?.let { put("why", it) }
                val usb = Adb.usbDebugging(ctx)
                if (HelperLife.needsWifi(connected, android.os.Build.VERSION.SDK_INT, usb)) put("needsWifi", true)
                // Samsung restarts adbd when the USB cable is pulled: without Wi-Fi the helper would not come back.
                if (HelperLife.stopsOnUnplug(connected, android.os.Build.VERSION.SDK_INT, usb, Adb.usbConnected(ctx), Adb.onWifi(ctx), Adb.samsung, legacy()))
                    put("stopsOnUnplug", true)
            }
    }

    /** TCP debugging (`adb tcpip`) is set up: adbd is reachable on 127.0.0.1 without Wi-Fi. */
    private fun legacy(): Boolean = (ctx as? app.tether.TetherApp)?.prefs?.getBoolean(Adb.PREF_LEGACY, false) ?: false

    /** The helper is not running and cannot start now (no Wi-Fi): status `helper.why`. */
    fun cannotStart(): String? = whyStopped()

    /** Status `helper.why` (see [HelperLife.why]). */
    private fun whyStopped(): String? = HelperLife.why(connected, android.os.Build.VERSION.SDK_INT, Adb.onWifi(ctx),
        android.provider.Settings.Global.getInt(ctx.contentResolver, "adb_wifi_enabled", 0) == 1, legacy())

    /** Status `silent` from the start INFO's [atStart] and the latest uplink / mic reports. */
    private fun silentNow(atStart: String, u: JSONObject?, mic: JSONObject?): String = when {
        atStart == "none" && mic?.optString("path") != "off" -> "none"
        mic?.optString("path") == "off" -> "full"
        u?.optBoolean("micMuted", false) == true -> "full"
        else -> if (atStart == "none") "none" else "earpiece"
    }

    /**
     * "full" on Android 13+ (interception API), "fallback" on 11-12 (voice-call capture, incall-music inject),
     * "unavailable" on 8-10, "blocked" when this phone's software gave Tether no call audio in a real call
     * ([audioBlocked]).
     */
    fun audioLevel(): String = if (audioBlocked()) "blocked" else audioLevelFor(android.os.Build.VERSION.SDK_INT)

    /**
     * This firmware gives Tether no call audio (the downlink capture read only zeros in a real call, issue #13):
     * remembered by build fingerprint, so a system update or a self-test that hears call audio clears it.
     */
    fun audioBlocked(): Boolean = app.tether.link.AudioOwner.blocked(prefs.getString(PREF_BLOCKED, null), blockedKey())
    fun rememberAudioBlocked() = prefs.edit().putString(PREF_BLOCKED, blockedKey()).apply()

    /**
     * The firmware and this Tether install: a system update, a new Tether version or any reinstall (test builds share
     * a version number) tries call audio again (a fault of Tether's own could look like a phone that gives none, as on
     * the A73 before 1.2.4, issue #13).
     */
    private fun blockedKey(): String {
        val pi = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }.getOrNull()
        val code = pi?.let { if (android.os.Build.VERSION.SDK_INT >= 28) it.longVersionCode else @Suppress("DEPRECATION") it.versionCode.toLong() } ?: 0L
        return "${android.os.Build.FINGERPRINT}|$code|${pi?.lastUpdateTime ?: 0L}"
    }
    fun forgetAudioBlocked() {
        if (prefs.contains(PREF_BLOCKED) || prefs.contains(PREF_ZERO_CALLS)) prefs.edit().remove(PREF_BLOCKED).remove(PREF_ZERO_CALLS).apply()
    }

    /** A bridged call read only zeros: true when that makes [AudioOwner.ZERO_CALLS] in a row (then remembered blocked). */
    fun noteZeroCall(): Boolean {
        val (n, block) = app.tether.link.AudioOwner.zeroCall(prefs.getInt(PREF_ZERO_CALLS, 0))
        prefs.edit().putInt(PREF_ZERO_CALLS, n).apply()
        if (block) rememberAudioBlocked()
        return block
    }

    /** A bridged call heard call audio: the count of zero calls in a row starts again. */
    fun noteAudioHeard() { if (prefs.getInt(PREF_ZERO_CALLS, 0) != 0) prefs.edit().remove(PREF_ZERO_CALLS).apply() }
}
