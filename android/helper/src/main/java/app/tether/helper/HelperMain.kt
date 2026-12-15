package app.tether.helper

import org.json.JSONArray
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.system.exitProcess

/**
 * Entry point run as the shell user:
 *
 *   CLASSPATH=$(pm path app.tether.android | cut -d: -f2) app_process / app.tether.helper.HelperMain <cmd>
 *
 * Commands: `serve <port> <token>` (talks to the app over 127.0.0.1), `probe`, `selftest`,
 * `record <method> <seconds> <file.pcm>`, `tone <method> <seconds>`, `silence [on|off [mic]]`, `mode [<n> [ms]]`,
 * `module [state|install|remove]` (the call-audio Magisk module, MagiskModule).
 */
object HelperMain {
    const val VERSION = 3   // 3: mutual challenge-response instead of a token on the wire

    object F {
        const val HELLO = 1; const val START = 2; const val STOP = 3; const val DOWN = 4; const val UP = 5
        const val INFO = 6; const val PROBE = 7; const val QUIT = 8; const val SELFTEST = 9; const val AUTH = 10; const val CHALLENGE = 12; const val PROOF = 14
        const val NET = 11; const val LOCAL = 15
        /** App → helper `{"active": bool}`: the bridged call is (no longer) active; the uplink flows only while it is. */
        const val CALL = 16
        /** App → helper `{logcat?}`: call-audio diagnostics for a problem report (answers INFO `{diag: …}`, see Diag). */
        const val DIAG = 17
        /** App → helper `{do: state|install|remove|reboot}`: the call-audio Magisk module (MagiskModule; answers INFO `{module: …}`). */
        const val MODULE = 18
        /** App → helper `{n}`: liveness check (answers INFO `{pong: n}` without touching call audio). */
        const val PING = 19
    }

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            ShellEnv.init()
            when (args.firstOrNull() ?: "serve") {
                "probe" -> println(CallAudio.probe().toString(2))
                "module" -> println(MagiskModule.handle(JSONObject().put("do", args.getOrNull(1) ?: "state")).toString(2))
                "diag" -> println(Diag.full(null).toString(2))
                "selftest" -> println(CallAudio.selfTest().toString(2))
                "record" -> record(args[1], args[2].toInt(), args[3])
                "tone" -> tone(args[1], args[2].toInt())
                "param" -> { // param <key=value>... : set vendor audio parameters, then read each key back
                    for (kv in args.drop(1)) {
                        if ('=' in kv) ShellEnv.audioManager.setParameters(kv)
                        val k = kv.substringBefore('=')
                        println("$k -> '${ShellEnv.audioManager.getParameters(k)}'")
                    }
                }
                // callfwd [off [force]] : Samsung's call-forwarding mode; the app runs `callfwd off` when no helper runs. `off`
                // switches only what Tether's marker says Tether switched on; `off force` both switches whatever they read.
                "callfwd" -> {
                    when {
                        args.getOrNull(1) == "off" && args.getOrNull(2) == "force" -> println("off: ${CallAudio.callFwdOff()}")
                        args.getOrNull(1) == "off" -> println("off: ${CallAudio.callFwdOffLeftover()}")
                    }
                    println(CallAudio.callFwdState().toString())
                }
                "mode" -> mode(args.getOrNull(1)?.toInt(), args.getOrNull(2)?.toLong() ?: 1000)
                "silence" -> { // silence [on|off [mic]] : the phone's own call silencing (CallAudio.Silence) without a call, for testing
                    println("silence mode: ${CallAudio.silence.name.lowercase()}")
                    if (args.size >= 2) println(CallAudio.localCallAudio(args[1] == "on", args.getOrNull(2) == "mic", JSONArray()))
                }
                "net" -> { // net [data|hotspot|bt on|off] : flip a network switch, then print the state
                    if (args.size >= 3 && args[1] == "datasub") println("data SIM ${args[2]}: ${Net.setDataSub(args[2].toInt()) ?: "ok"}")
                    else if (args.size >= 4 && args[1] == "rat") println("slot ${args[2]} → ${args[3]}: ${Net.setRat(args[2].toInt(), args[3]) ?: "ok"}")
                    else if (args.size >= 3) println("set ${args[1]} ${args[2]}: ${Net.set(args[1], args[2] == "on") ?: "ok"}")
                    if (args.size >= 3) Thread.sleep(2500)
                    println(Net.state())
                    println(Net.dataSources())
                }
                "serve" -> Server(args[1].toInt(), args[2]).serveForever()
                else -> { System.err.println("unknown command"); exitProcess(2) }
            }
            exitProcess(0)
        } catch (t: Throwable) {
            t.printStackTrace()
            exitProcess(1)
        }
    }

    private fun record(method: String, secs: Int, path: String) {
        val rate = 16000
        val c = CallAudio.openCapture(method, rate)
        val buf = ShortArray(rate / 50)
        FileOutputStream(File(path)).use { out ->
            val bytes = ByteArray(buf.size * 2)
            repeat(secs * 50) {
                val n = c.read(buf)
                for (i in 0 until maxOf(0, n)) { bytes[2 * i] = buf[i].toInt().toByte(); bytes[2 * i + 1] = (buf[i].toInt() shr 8).toByte() }
                if (n > 0) out.write(bytes, 0, n * 2)
            }
        }
        c.stop()
        println("recorded $secs s via $method to $path")
    }

    /**
     * `mode [<n> [ms]]`: prints the audio mode and whether call screening mode is declared; with [n], asks for audio
     * mode n (MicPath.Mode: 4 call screening, 5 call redirect, 6 communication redirect) as the shell for [ms], opens the
     * interception record and track in it, prints every mode change meanwhile, and withdraws the request.
     */
    private fun mode(n: Int?, ms: Long) {
        val am = ShellEnv.audioManager
        println("mode ${MicPath.Mode.name(am.mode)}, call screening mode declared: ${CallAudio.screeningSupported()}, interceptable: ${CallAudio.isInterceptable()}")
        if (n == null) return
        // Opened first, in the mode the phone is in (as in a call: the helper opens them in the call's own mode).
        val cap = runCatching { CallAudio.openCapture("intercept", 16000) }.onFailure { println("capture intercept: ${CallAudio.describe(it)}") }.getOrNull()
        val inj = runCatching { CallAudio.openInject("intercept", 16000) }.onFailure { println("inject intercept: ${CallAudio.describe(it)}") }.getOrNull()
        val t0 = System.nanoTime()
        val ok = CallAudio.requestMode(n)
        println("setMode(${MicPath.Mode.name(n)}): ${if (ok) "in it" else "NOT in it (mode ${MicPath.Mode.name(am.mode)})"} after ${(System.nanoTime() - t0) / 1_000_000} ms")
        cap?.let { c -> val b = ShortArray(320); var nz = 0; var r = 0; repeat(10) { val k = c.read(b); if (k > 0) { r += k; nz += CallAudio.nonZero(b, k) } }; println("capture intercept in it: read $r, non-zero $nz") }
        inj?.let { i -> repeat(10) { i.write(ShortArray(320)) }; println("inject intercept in it: routed ${i.routedTo()}, played ${i.playedFrames()}") }
        var last = am.mode
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { val m = am.mode; if (m != last) { println("mode changed to ${MicPath.Mode.name(m)}"); last = m }; Thread.sleep(50) }
        CallAudio.requestMode(MicPath.Mode.NORMAL)
        Thread.sleep(200)
        println("released: mode ${MicPath.Mode.name(am.mode)}")
        cap?.stop(); inj?.stop()
    }

    private fun tone(method: String, secs: Int) {
        val rate = 16000
        val i = CallAudio.openInject(method, rate)
        println("routed to ${i.routedTo()}")
        repeat(secs * 50) { i.write(CallAudio.tone(800.0, rate, rate / 50, phase0 = it * rate / 50)) }
        i.stop()
    }

    /**
     * Listens on 127.0.0.1:[port]. SELinux forbids shell → app Unix sockets, so the app connects to us.
     * Mutual challenge-response (protocol §6): we send a random challenge, the peer answers with its own nonce and
     * HMAC-SHA256(token, "app" ‖ ours ‖ its), we prove ourselves with HMAC(token, "helper" ‖ its ‖ ours). The token
     * (known only to the app that launched us) never crosses the socket. Each connection authenticates on its own
     * thread with a short timeout, so nothing that merely connects can keep the app out.
     */
    class Server(private val port: Int, private val token: String) {
        @Volatile private lateinit var out: DataOutputStream
        /** The iPhone's voice on its way to the inject track (see UplinkBuffer); a new one per call. */
        @Volatile private var up = UplinkBuffer()
        /** The client's own voice coming back in the capture (#76); a new one per inject track, made by the up thread. */
        @Volatile private var echo: EchoGate? = null
        @Volatile private var capture: Capture? = null
        @Volatile private var inject: Inject? = null
        @Volatile private var running = false
        private val threads = java.util.concurrent.CopyOnWriteArrayList<Thread>()
        /** Unblock the audio threads' blocking reads and writes (stop() runs them before joining, issue #15). */
        private val halts = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
        /**
         * start / stop / the mic setting / a session taking over all hold this (issue #15: they raced). Never held by
         * the audio threads themselves while stop() joins them, except through [tryLockFor].
         */
        private val audioLock = java.util.concurrent.locks.ReentrantLock()
        /** Bumped by every start and stop: an audio thread of an older call stops on its own. */
        @Volatile private var callGen = 0
        @Volatile private var localMuted = false
        /** How this call mutes the phone's microphone (see LocalMutes); the uplink check may undo it. */
        @Volatile private var plan = LocalMutes.Plan.NONE
        @Volatile private var check: UplinkCheck? = null
        /** The mute was put back after its check found VOICE_UPLINK blind (the vendor key is trusted, LocalMutes). */
        @Volatile private var keptBlind = false
        /** Bumped whenever a check is started or abandoned: an older check thread stops on its own. */
        @Volatile private var checkGen = 0
        private val meter = InjectMeter()
        /** Downlink frames and their non-zero samples since the last take (RedirectGuard's downlink check). */
        private val downMeter = DownMeter()
        /** The same for the path watch. */
        private val watchMeter = DownMeter()
        /** The user's "phone mic during bridged calls" and what this phone model remembers of the redirect modes and the mute. */
        @Volatile private var mic = MicPath.Setting.AUTO
        @Volatile private var redirectMemory: Map<MicPath.Redirect, MicPath.Verdict> = emptyMap()
        @Volatile private var muteMemory: LocalMutes.Memory? = null
        /** An app that predates `muteMemory` said not to mute (setting "mute" after the mute broke the uplink). */
        @Volatile private var legacyNoMute = false
        @Volatile private var testLine = false
        /** This call's redirect audio mode (null: none), and whether we asked Android for a mode (withdrawn at stop). */
        @Volatile private var guard: RedirectGuard? = null
        @Volatile private var modeHeld = false
        @Volatile private var redirectGen = 0
        /** With the default setting: the vendor mute is the next layer once the redirect mode is off for good. */
        @Volatile private var fallbackPending = false
        /** Guards [plan] changes from the check thread against the session thread (never the object's monitor, see sendLock). */
        private val planLock = Any()
        /** The call's audio paths are open (the open thread finished); until then a mic change is only noted. */
        @Volatile private var pathsOpen = false

        /**
         * The app says whether the bridged call is active (connected). Before that the iPhone's voice is dropped: a real
         * modem takes nothing from the uplink while dialing, so it only piled up (1 s ahead, 232 of 308 frames dropped
         * in one call, 2026-11-24). An app that never says counts as active from the start.
         */
        @Volatile private var callActive = true
        @Volatile private var activeSinceMs = -1L
        /** Bumped when the call becomes active: the up thread restarts its first-second figures. */
        @Volatile private var activeEpoch = 0
        /** The app's id of this START, echoed in its INFO (an INFO of an older START is never taken for this one's). */
        @Volatile private var startId: Any = JSONObject.NULL

        /** Samsung's call-forwarding mode for this call (CallForward); null when the call does not use it. */
        @Volatile private var fwd: CallForward.Session? = null
        /** The phone answers for the mode, read when the call's paths open. */
        @Volatile private var fwdHas = false
        /** START `callFwd: "first"`: the app remembers the mode carried this phone's last bridged call. */
        @Volatile private var callFwdFirst = false
        /** START `callFwd` "allow" or "first": the owner turned the mode on (Settings); without it nothing of it is read or written. */
        @Volatile private var callFwdAllowed = false
        /** START `noCallFwd`: this call already fell back from the mode: never again in it. */
        @Volatile private var callFwdBlocked = false
        /** This call's START, to open its paths again without the mode after a fall-back. */
        @Volatile private var lastStart: JSONObject? = null

        @Volatile private var current: Socket? = null

        /** A SIM's foreground call changed its precise state: to the app, whenever a connection is up (protocol §6). */
        private fun reportPrecise(p: JSONObject) { info(JSONObject().put("precise", p)) }

        fun serveForever() {
            // Never lets a throwable escape a thread: app_process ends the whole helper on an uncaught one.
            Thread({ runCatching { PreciseCalls.ensure(::reportPrecise) } }, "precise-calls").start()
            // Reuse the address: a just-stopped helper's connections linger in TIME_WAIT on this port.
            val ss = ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 8) }
            ShellEnv.log("listening on 127.0.0.1:$port")
            // A helper that died mid-call would leave the phone muted for its next call: always start clean.
            CallAudio.restoreLocalCallAudio()
            // Whether the codec can take the phone's mics out of calls (asks su once; never holds up the app's connect).
            Thread({ CallAudio.probeCodecMic() }, "codec-mic-probe").apply { isDaemon = true }.start()
            // At most a few connections authenticating at once, each with one 2 s deadline for the whole exchange
            // (not per read). When all are taken the oldest is dropped, so a local app holding them open cannot lock
            // the real app out; it can only slow its connect a little.
            val pending = java.util.concurrent.Semaphore(4)
            val waiting = java.util.concurrent.ConcurrentLinkedDeque<Socket>()
            val deadlines = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "auth-deadline").apply { isDaemon = true } }
            while (true) {
                val s = ss.accept()
                if (!pending.tryAcquire()) {
                    waiting.pollFirst()?.let { runCatching { it.close() } }
                    if (!pending.tryAcquire(500, java.util.concurrent.TimeUnit.MILLISECONDS)) { runCatching { s.close() }; continue }
                }
                waiting.addLast(s)
                val released = java.util.concurrent.atomic.AtomicBoolean(false)
                val authDone = { if (released.compareAndSet(false, true)) { waiting.remove(s); pending.release() } }
                // Claims the slot itself, so it can never close a connection that authenticated at the same moment.
                deadlines.schedule({ if (released.compareAndSet(false, true)) { waiting.remove(s); pending.release(); runCatching { s.close() } } },
                    2, java.util.concurrent.TimeUnit.SECONDS)
                Thread({
                    var quit = false
                    try {
                        s.tcpNoDelay = true
                        quit = session(s, authDone)
                    } catch (e: Exception) {
                        ShellEnv.log("session ended: $e")
                    } finally {
                        // Only the session that owns the audio may stop it (a newer one may already have started).
                        withAudio { if (current === s) { stop(CallForward.OffReason.HELPER_STOP); current = null } }
                        runCatching { s.close() }
                        authDone()
                    }
                    if (quit) exitProcess(0)
                }, "session").start()
            }
        }

        private inline fun <T> withAudio(f: () -> T): T { audioLock.lock(); try { return f() } finally { audioLock.unlock() } }

        /** For an audio thread: the audio lock, or false once its call ([gen]) is over (stop() may be joining it). */
        private fun tryLockFor(gen: Int): Boolean {
            while (running && callGen == gen) if (audioLock.tryLock(20, java.util.concurrent.TimeUnit.MILLISECONDS)) {
                if (running && callGen == gen) return true
                audioLock.unlock(); return false
            }
            return false
        }

        /** Returns true when the app asked us to quit. */
        private fun session(s: Socket, authDone: () -> Unit): Boolean {
            val input = DataInputStream(s.getInputStream().buffered())
            val o = DataOutputStream(s.getOutputStream().buffered())
            s.soTimeout = 2000
            val ours = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
            val proof = HelperAuth.helperVerify(input, o, token, ours) ?: run { ShellEnv.log("bad proof"); return false }
            authDone()   // before PROOF: the deadline or an eviction must never close an authenticated connection
            HelperAuth.writeProof(o, proof)
            s.soTimeout = 0
            // Authenticated: this connection takes over (an older one is closed and stops nothing of ours).
            withAudio { current?.let { old -> if (old !== s) runCatching { old.close() } }; current = s; stop(); out = o }
            send(F.HELLO, JSONObject().put("pid", android.os.Process.myPid()).put("uid", android.os.Process.myUid())
                .put("sdk", android.os.Build.VERSION.SDK_INT).put("version", VERSION).put("codecMic", CallAudio.codecMic)
                .put("apk", System.getProperty("java.class.path") ?: "")
                // Tether's call-forwarding marker is still there (a switch stayed on): the app keeps watching for it.
                .put("callFwdLeft", CallAudio.CallFwdMarker.read() != null)
                // The SIMs whose precise call state (the network's call progress, for the clients' ringback) is followed:
                // the start-up registration's result, waited for briefly (the app waits about 1 s for HELLO).
                .put("precise", PreciseCalls.status(waitMs = 500)).toString().toByteArray())
            // Each connection checks again for SIMs added or removed since (off this thread: binder calls).
            Thread({ runCatching { PreciseCalls.ensure(::reportPrecise) } }, "precise-calls").start()
            while (true) {
                val (type, payload) = Frames.read(input) ?: return false
                when (type) {
                    F.START -> start(JSONObject(String(payload)))
                    // STOP may say why (`{reason: "moved-to-phone"|"hold"|…}`, contracts/helper-socket.md); none: the call ended.
                    F.STOP -> withAudio { stop(CallForward.OffReason.of(Frames.json(payload).optString("reason").ifEmpty { null })) }
                    F.UP -> {
                        if (!callActive) { stats.upBeforeActive++; continue }
                        val sh = Frames.pcm(payload)
                        // Frames arrive in bursts (Bluetooth connection events carry 0-3, more after a hold-up): the
                        // buffer keeps them and steers the delay ahead of each frame (queue + track) in quiet frames.
                        up.push(sh, System.nanoTime(), inject?.pendingFrames() ?: -1)
                    }
                    F.CALL -> setActive(Frames.json(payload).optBoolean("active", true))
                    F.PROBE -> { withAudio { stop() }; info(JSONObject().put("probe", CallAudio.probe())) }
                    // Never touches call audio: the app's periodic liveness check (HelperBridge.ping).
                    F.PING -> info(JSONObject().put("pong", Frames.json(payload).optString("n")))
                    // Never stops a call's audio: it only looks (dumpsys takes a second or two, so on its own thread).
                    F.DIAG -> {
                        val req = Frames.json(payload)
                        Thread({ info(JSONObject().put("diag", Diag.full(ownState(), logcat = req.optBoolean("logcat")))) }, "diag").start()
                    }
                    F.SELFTEST -> { withAudio { stop() }; info(JSONObject().put("selftest", selfTest(Frames.json(payload)))) }
                    F.LOCAL -> setMicMute(Frames.json(payload))
                    // Builds or checks the module (su, Magisk: seconds) on its own thread, never touching a call's audio.
                    F.MODULE -> { val req = Frames.json(payload); Thread({ info(JSONObject().put("module", MagiskModule.handle(req))) }, "module").start() }
                    F.NET -> {   // {"what": "data"|"hotspot"|"bt", "on": bool} or {} to just read the state
                        val req = Frames.json(payload)
                        Thread({
                            val err = Net.request(req)
                            if (req.has("what")) Thread.sleep(1500)
                            info(JSONObject().put("net", Net.state().apply { err?.let { put("err", it) } }))
                        }, "net").start()
                    }
                    F.QUIT -> return true
                }
            }
        }

        /** Its own lock: a takeover holds the audio lock while stop() joins the audio threads, which may be
         *  sending right then (on that lock they could not finish, and every join waited its full timeout). */
        private val sendLock = Any()
        private fun send(type: Int, payload: ByteArray) = synchronized(sendLock) { Frames.write(out, type, payload) }

        private fun info(o: JSONObject) = runCatching { send(F.INFO, o.toString().toByteArray()) }

        /** F.CALL: the bridged call became active (connected) or stopped being so (hold, ended). */
        private fun setActive(active: Boolean) {
            if (active == callActive) return
            callActive = active
            if (active) {
                activeSinceMs = System.currentTimeMillis()
                // What the iPhone said while dialing never reaches anyone: start the uplink and its figures afresh.
                up.clear()
                stats.activated()
                activeEpoch++
                ShellEnv.log("call active: uplink starts now")
            } else activeSinceMs = -1
        }

        private fun activeForMs(): Long = if (callActive && activeSinceMs > 0) System.currentTimeMillis() - activeSinceMs else -1

        private fun start(cfg: JSONObject) = withAudio {
            stop()
            val rate = cfg.optInt("rate", 16000)
            this.rate = rate
            val errors = JSONArray()
            if (android.os.Build.VERSION.SDK_INT < CallAudio.MIN_SDK_AUDIO) errors.put("call audio is not available: it needs Android 11 or later")
            val capOrder = cfg.optString("capture", "auto").let { if (it == "auto") CallAudio.captureMethods else listOf(it) }
            val injOrder = UplinkRoutes.fixedOrAuto(cfg.optString("inject", "auto"), CallAudio.injectMethods)
            val injectMs = cfg.optInt("injectMs", 40)
            this.injectMs = injectMs
            injectTried.clear(); injectOrder = emptyList(); injectWhy = ""; injectSwitched = null; startErrors = JSONArray()
            startId = cfg.opt("id") ?: JSONObject.NULL
            lastStart = JSONObject(cfg.toString())
            callFwdFirst = cfg.optString("callFwd") == "first"
            callFwdAllowed = CallForward.allows(cfg.optString("callFwd"))
            callFwdBlocked = cfg.optBoolean("noCallFwd")
            callActive = cfg.optBoolean("active", true)
            activeSinceMs = if (callActive) System.currentTimeMillis() else -1
            up = UplinkBuffer(frame = rate / 50, rate = rate)
            echo = null
            running = true
            pathsOpen = false
            val gen = ++callGen
            localMuted = true
            // The call is bridged to the iPhone: silence the Android phone's own earpiece always (the microphone is
            // decided once the paths are open, see applyMic). The downlink is still captured, the injected uplink still
            // goes out.
            val micCfg = MicConfig.of(cfg)
            mic = micCfg.mic
            redirectMemory = micCfg.redirect ?: emptyMap()
            muteMemory = micCfg.muteMemory
            legacyNoMute = micCfg.legacyNoMute
            testLine = cfg.optBoolean("testLine")
            plan = LocalMutes.Plan.NONE; keptBlind = false
            val local = CallAudio.localCallAudio(muted = true, mic = false, errors = errors)
            localNote = local.note; localOk = local.ok
            stats.reset()
            meter.take()
            downReads = 0; downSamples = 0; downNonZero = 0; downLiveReads = 0; callStartedAt = System.currentTimeMillis()
            // The paths open on their own thread: the session keeps reading (a STOP is never stuck behind a wait for
            // the call's audio mode, issue #15), and a START never queues up behind another.
            threads.add(Thread({
                val t0 = System.currentTimeMillis()
                val gate = OpenGate()
                // Nothing of the call's audio exists before the phone routes it (see OpenGate).
                val waitedMode = CallAudio.audioMode()
                while (running && callGen == gen && !gate.ready(CallAudio.audioMode(), activeForMs())) Thread.sleep(30)
                if (!running || callGen != gen) return@Thread
                // Each direction has its own grace for the interception API (a slow capture used to leave the
                // injection none, issue #14), and every inject method is tried until one is routed to the call.
                val errs = ArrayList<String>()
                // Samsung's call-forwarding mode (CallForward): first when this phone remembers it worked, else only
                // when every usual inject method failed to open, never on the test line.
                // Opt-in: without it (and on other makers, and on the test line) the switches are not even read.
                val fwdMayUse = CallForward.mayRead(lastStart?.optString("callFwd"), callFwdBlocked, testLine, android.os.Build.MANUFACTURER)
                fwdHas = fwdMayUse && CallForward.hasMode(CallAudio.callFwdRead(CallForward.Switch.FIRST), CallAudio.callFwdRead(CallForward.Switch.SECOND))
                val fwdInputs = {
                    CallForward.Inputs(android.os.Build.MANUFACTURER, CallAudio.callFwdRead(CallForward.Switch.FIRST),
                        CallAudio.callFwdRead(CallForward.Switch.SECOND), injectOpened = false, memoryFirst = callFwdFirst,
                        testLine = testLine, headset = CallAudio.headsetConnected(), bridged = true, allowed = callFwdAllowed)
                }
                var fwdWhy: String? = null
                var fwdPaths: Pair<Capture, Inject>? = null
                val before = if (callFwdBlocked || !fwdHas) null else CallForward.decide(fwdInputs(), CallForward.Decision.Phase.BEFORE)
                if (before?.use == CallForward.Use.FIRST) { fwdPaths = openCallFwd(rate, errs); if (fwdPaths != null) fwdWhy = before.why }
                var cap: Capture? = fwdPaths?.first ?: PathOpener<Capture>("capture", OpenGate(), openEnv(gen), open = { CallAudio.openCapture(it, rate) },
                    close = { it.stop() }, describe = CallAudio::describe).run(capOrder, errs)?.path
                val injOpener = injectOpener(gen, rate, injectMs)
                val opened = if (fwdPaths != null) null else injOpener.run(injOrder, errs)
                var inj: Inject? = fwdPaths?.second ?: opened?.path
                if (inj == null && fwdMayUse && !fwdHas) errs.add("callfwd: ${CallForward.SWITCHES_UNAVAILABLE}")
                if (inj == null && !callFwdBlocked && fwdHas && running && callGen == gen) {
                    val after = CallForward.decide(fwdInputs(), CallForward.Decision.Phase.AFTER, triedFirst = before?.use == CallForward.Use.FIRST)
                    if (after.use == CallForward.Use.AFTER) {
                        val paths = openCallFwd(rate, errs)
                        if (paths != null) { cap?.stop(); cap = paths.first; inj = paths.second; fwdWhy = after.why }
                    } else ShellEnv.log("call forwarding not used: ${after.why}")
                }
                errs.forEach { errors.put(it) }
                if (!tryLockFor(gen)) { cap?.stop(); inj?.stop(); if (fwd?.on == true) callFwdOff(CallForward.OffReason.CALL_END); return@Thread }
                try {
                    capture = cap; inject = inj
                    injectTried.clear(); injectTried.addAll(injOpener.tried); injectOrder = injOrder
                    injectWhy = fwdWhy?.let { "call forwarding: $it" } ?: opened?.why ?: (if (injOrder.isEmpty() && CallAudio.uplinkUnwired) UplinkRoutes.UNWIRED_WHY
                        else if (injOrder.isEmpty()) "no inject method on this Android version" else "none opened: " + errs.filter { it.startsWith("inject:") }.joinToString("; "))
                    if (inj != null) ShellEnv.log("inject ${inj.name}: $injectWhy")
                    cap?.let { c -> halts.add { c.halt() } }
                    inj?.let { i -> halts.add { i.halt() } }
                    stats.openWaitMs = System.currentTimeMillis() - t0
                    // What the capture buffered while the inject side was still being refused is stale (and overran
                    // its buffer: a 55 ms standing backlog and a slow capture clock on the test line, 2026-11-25).
                    cap?.drain(rate)
                    startStreams(rate, gen)
                    pathsOpen = true
                    applyMic(rate)
                    if (fwd?.on == true) startFwdWatch(gen)
                    startErrors = errors
                    info(startInfo())
                    ShellEnv.log("call paths open after ${stats.openWaitMs} ms (waited in ${MicPath.Mode.name(waitedMode)}): capture ${cap?.name} inject ${inj?.name}")
                } finally { audioLock.unlock() }
            }, "open").apply { start() })
        }

        /**
         * Switches Samsung's call-forwarding mode on for this call and opens both of its paths; null,
         * with the mode off again, when no switch takes or a path will not open. While the mode is on, Samsung's own
         * earpiece and microphone keys stay unwritten: the mode already takes both out of the call.
         */
        private fun openCallFwd(rate: Int, errs: MutableList<String>): Pair<Capture, Inject>? {
            val id = startId.toString()
            val now = System.currentTimeMillis()
            val s = CallAudio.callFwdOn(id)
            if (s == null) { errs.add("callfwd: no switch took"); fwd = CallForward.Session(id, null, now); return null }
            val session = CallForward.Session(id, s, now)
            fwd = session
            ShellEnv.log("call forwarding on (${s.label} switch)")
            if (localMuted) { localMuted = false; CallAudio.localCallAudio(muted = false, mic = false, errors = JSONArray()) }
            localNote = "call forwarding: this phone's earpiece and microphone are out of the call"; localOk = true
            var c: Capture? = null
            return try {
                c = CallAudio.openCapture("callfwd", rate)
                c to CallAudio.openInject("callfwd", rate, injectMs)
            } catch (t: Throwable) {
                c?.stop()
                errs.add("callfwd: ${CallAudio.describe(t)}")
                callFwdOff(CallForward.OffReason.VOICE_MISSING)
                localMuted = true
                val local = CallAudio.localCallAudio(muted = true, mic = false, errors = JSONArray())
                localNote = local.note; localOk = local.ok
                null
            }
        }

        /** Switches the mode off and records why; a switch that stays on keeps its marker for the next start. */
        private fun callFwdOff(reason: CallForward.OffReason) {
            val f = fwd ?: return
            if (!f.on) return
            f.downRmsDb = CallAudio.CallFwdLevel.db()
            val clean = CallAudio.callFwdOff()
            f.off(reason, System.currentTimeMillis(), clean)
            ShellEnv.log("call forwarding off (${reason.text}): " + if (clean) "both switches off" else "a switch stayed on, marker kept for the next start")
        }

        /**
         * Once a second while the mode carries the call: a headset connecting, or five spoken seconds of the iPhone's
         * voice not being played into the call, end the mode for the rest of the call. This phone's
         * uplink is not listened to while the mode is on (opening VOICE_UPLINK there is untested), so the play head is
         * the check, as on phones that cannot show what goes into the call.
         */
        private fun startFwdWatch(gen: Int) {
            threads.add(Thread({
                val watch = CallForward.VoiceWatch()
                var played = inject?.playedFrames() ?: -1L
                var speech = stats.speechFrames
                while (running && callGen == gen && fwd?.on == true) {
                    try { Thread.sleep(1000) } catch (e: InterruptedException) { break }
                    if (!(running && callGen == gen)) break
                    fwd?.downRmsDb = CallAudio.CallFwdLevel.db()
                    if (CallAudio.headsetConnected()) { fallBack(gen, CallForward.OffReason.HEADSET); break }
                    val nowPlayed = inject?.playedFrames() ?: -1L
                    val nowSpeech = stats.speechFrames
                    val ok = CallForward.voiceOk(heard = null, playedBefore = played, playedNow = nowPlayed)
                    val speaking = nowSpeech > speech
                    played = nowPlayed; speech = nowSpeech
                    if (callActive && watch.update(System.currentTimeMillis(), speaking, ok)) { fallBack(gen, CallForward.OffReason.VOICE_MISSING); break }
                }
            }, "callfwd-watch").apply { isDaemon = true; start() })
        }

        /** Ends the mode mid-call and opens the call's paths again without it: today's behaviour for the rest of the call. */
        private fun fallBack(gen: Int, reason: CallForward.OffReason) {
            val cfg = lastStart ?: return
            Thread({
                withAudio {
                    if (!running || callGen != gen) return@withAudio
                    ShellEnv.log("call forwarding given up mid-call: ${reason.text}")
                    stop(reason)
                    start(JSONObject(cfg.toString()).put("noCallFwd", true).put("active", callActive))
                }
            }, "callfwd-fallback").start()
        }

        /** This call's start errors (every method that failed), for [startInfo]. */
        @Volatile private var startErrors = JSONArray()
        /** The inject methods this call may use, those tried so far, and why the one in use was chosen (INFO `injectWhy`). */
        @Volatile private var injectOrder: List<String> = emptyList()
        private val injectTried = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile private var injectWhy = ""
        /** A newer injection replaced a dead one during this call (INFO `injectSwitched`). */
        @Volatile private var injectSwitched: String? = null

        /** The start INFO (the app logs it as "call audio path: …"); sent again when the injection changes mid-call. */
        private fun startInfo(): JSONObject {
            val cap = capture; val inj = inject
            // In the call-forwarding mode Android reports the earpiece while the track goes into the call: no verdict.
            val routedCall = inj?.takeIf { CallForward.trustsRoute(it.name) }?.let { CallAudio.routedToCall(it.routedType(), testLine) }
            return JSONObject().put("id", startId).put("capture", cap?.name ?: JSONObject.NULL).put("inject", inj?.name ?: JSONObject.NULL)
                .put("testLineFarEnd", farEnd).put("routed", inj?.routedTo() ?: JSONObject.NULL).put("routedToCall", routedCall ?: JSONObject.NULL)
                .put("injectWhy", injectWhy).apply { injectSwitched?.let { put("injectSwitched", it) } }
                .put("interceptInjectDead", CallAudio.interceptInjectDead).put("uplinkUnwired", CallAudio.uplinkUnwired).put("codecMicNote", CodecMic.note)
                .put("openWaitMs", stats.openWaitMs).put("openMode", MicPath.Mode.name(CallAudio.audioMode())).put("active", callActive)
                .put("earpiece", localNote)
                .put("silent", if (fwd?.on == true) "full" else LocalMutes.silent(plan, localOk, guard?.state == RedirectGuard.State.ON))
                .apply { fwd?.let { put("callFwd", it.json(fwdHas)) } }
                .put("voiceVolume", CallAudio.voiceVolume())
                .put("mic", micJson())
                .put("silence", CallAudio.silence.name.lowercase()).put("telecomMicMute", plan.telecomMic).put("errors", startErrors)
                .put("uplink", uplinkJson(uplinkWhy()))
                .put("buffers", JSONObject().put("captureFrames", cap?.bufferFrames() ?: 0)
                    .put("injectFrames", inj?.bufferFrames() ?: 0).put("injectLatencyMs", inj?.latencyMs() ?: -1))
        }

        private fun openEnv(gen: Int) = object : PathOpener.Env {
            override fun alive() = running && callGen == gen
            override fun mode() = CallAudio.audioMode()
            override fun nowMs() = System.currentTimeMillis()
            override fun activeForMs() = this@Server.activeForMs()
            override fun sleep(ms: Long) = Thread.sleep(ms)
        }

        /** The injection side: every method judged by where Android routed its track (InjectChoice). */
        private fun injectOpener(gen: Int, rate: Int, injectMs: Int) = PathOpener<Inject>("inject", OpenGate(), openEnv(gen),
            open = { CallAudio.openInject(it, rate, injectMs) }, close = { it.stop() },
            // The test line (VoIP, no network behind it) keeps the interception track as before: its far end is simulated.
            judge = { m, i -> (if (testLine && m == "intercept") InjectChoice.Verdict.KEEP else InjectChoice.judge(m, InjectChoice.route(i.routedType(), testLine))) to "routed ${i.routedTo()}" },
            describe = CallAudio::describe, onlyIfNothingElse = setOf("policy_mix"))

        @Volatile private var injectMs = 40

        /**
         * The injection this call uses is not taken by the phone (its play position stands still while audio waits,
         * PathWatch): move the uplink to the next method not tried yet this call (issue #14), with the same route check.
         * Runs on its own thread; the up thread follows [inject]. False when nothing else is left to try.
         */
        private fun switchInject(gen: Int, why: String): Boolean {
            val rest = injectOrder.filter { it !in injectTried }
            if (rest.isEmpty()) return false
            Thread({
                if (!tryLockFor(gen)) return@Thread
                try {
                    val old = inject ?: return@Thread
                    inject = null
                    old.halt(); old.stop()
                    val errs = ArrayList<String>()
                    val o = injectOpener(gen, rate, injectMs)
                    var opened = o.run(rest, errs)
                    injectTried.addAll(o.tried.filter { it !in injectTried })
                    // Nothing else opened: back to the old method (stuck it may be, but it is all this phone has).
                    if (opened == null) opened = injectOpener(gen, rate, injectMs).run(listOf(old.name), errs)
                    val inj = opened?.path
                    inject = inj
                    inj?.let { i -> halts.add { i.halt() } }
                    injectSwitched = "${old.name} → ${inj?.name ?: "none"}: $why"
                    injectWhy = opened?.why ?: "none opened: " + errs.joinToString("; ")
                    errs.forEach { startErrors.put(it) }
                    ShellEnv.log("inject switched ${old.name} → ${inj?.name}: $why; ${injectWhy}")
                    // The mic plan follows the track: a redirect mode needs the interception API's, Android's mute on
                    // Qualcomm the in-call music one (LocalMutes).
                    applyMic(rate)
                    info(startInfo())
                } finally { audioLock.unlock() }
            }, "inject-switch").apply { start() }
            return true
        }

        @Volatile private var farEnd = false
        /** This call's downlink reads: how many, their samples, the non-zero ones (Diag: "reads only zeros" or not). */
        @Volatile private var downReads = 0L
        @Volatile private var downSamples = 0L
        @Volatile private var downNonZero = 0L
        @Volatile private var downLiveReads = 0L
        @Volatile private var callStartedAt = 0L

        /** The helper's own view of this call's audio for Diag: methods, routing, what the downlink and uplink did. */
        private fun ownState(): JSONObject {
            val cap = capture; val inj = inject
            return JSONObject().put("running", running).put("pathsOpen", pathsOpen).put("testLine", testLine).put("active", callActive)
                .put("callSeconds", if (running && callStartedAt > 0) (System.currentTimeMillis() - callStartedAt) / 1000 else JSONObject.NULL)
                .put("capture", cap?.name ?: JSONObject.NULL).put("inject", inj?.name ?: JSONObject.NULL)
                .put("routed", inj?.routedType()?.takeIf { it >= 0 }?.let { DiagFilter.deviceName(it) } ?: JSONObject.NULL)
                .put("routedToCall", inj?.let { CallAudio.routedToCall(it.routedType(), testLine) } ?: JSONObject.NULL)
                .put("downReads", downReads).put("downSamples", downSamples).put("downNonZeroSamples", downNonZero).put("downReadsWithSound", downLiveReads)
                .put("captureFrames", cap?.capturedFrames() ?: -1)
                .put("upWrites", stats.upWrites).put("upPlayedFrames", inj?.playedFrames() ?: -1).put("upSpeechFrames", stats.speechFrames)
                .put("downSpeechFrames", stats.downSpeechSamples / maxOf(1, rate / 50))
                .put("injectUnderruns", inj?.underruns() ?: -1).put("openWaitMs", stats.openWaitMs)
                .put("mic", runCatching { micJson() }.getOrDefault(JSONObject())).put("uplink", runCatching { uplinkJson() }.getOrDefault(JSONObject()))
        }

        /** An automatic snapshot (a dead path, a call's end): the fast part now, the rest on its own thread. */
        private fun autoDiag(trigger: String) {
            val own = ownState()
            val quick = runCatching { Diag.quick(own) }.getOrNull() ?: return
            Thread({
                val full = runCatching { Diag.full(own, quick) }.getOrDefault(quick)
                info(JSONObject().put("autodiag", full).put("trigger", trigger).put("testLine", own.optBoolean("testLine")))
            }, "autodiag").apply { isDaemon = true; start() }
        }

        /** The audio threads of call [gen], once its paths are open (holding the audio lock). */
        private fun startStreams(rate: Int, gen: Int) {
            capture?.let { c ->
                threads.add(Thread({
                    audioPriority("down")
                    val buf = ShortArray(rate / 50)
                    val bytes = ByteArray(buf.size * 2)
                    // Standing delay guard: the smallest backlog over a 1 s window is delay that never drains (a slow
                    // start, a GC pause); when it is over one frame, drop down to half a frame. The minimum, not the
                    // instant value: some capture paths deliver in bursts of 100+ ms (remote submix on the test line),
                    // and right after a burst the backlog is high without any lasting delay — trimming then threw away
                    // far-end voice (1.3 s of a 6.5 s call, 2026-11-23). Only audio already buffered is discarded
                    // (non-blocking reads), since the estimate comes from timestamps and can be wrong.
                    var windowMin = Int.MAX_VALUE
                    var windowReads = 0
                    while (running && callGen == gen) {
                        val n = c.read(buf)
                        if (n <= 0) { if (n < 0) break; Thread.sleep(2); continue }   // a stuck record: no busy spin
                        val nz = CallAudio.nonZero(buf, n)
                        downMeter.add(n, nz); watchMeter.add(n, nz)
                        downReads++; downSamples += n; downNonZero += nz; if (nz > 0) downLiveReads++
                        // The far end's speech, as for the uplink: frames with nothing but zeros or a quiet line are none.
                        if (nz > 0 && CallAudio.rms(buf, n) >= UplinkCheck.SPEECH_RMS) stats.downSpeechSamples += n
                        stats.captureClock.mark(System.nanoTime(), c.capturedFrames())
                        val b = c.backlogFrames()
                        // After the meters: they judge what the phone captured, the client gets it without its own echo.
                        echo?.let { g -> inject?.let { g.process(buf, n, it.playedFrames()) } }
                        if (b >= 0) {
                            stats.backlog(b * 1000 / rate)
                            windowMin = minOf(windowMin, b)
                            if (++windowReads >= 50) {
                                if (windowMin > rate / 50) stats.trim(windowMin - rate / 100, c.drain(windowMin - rate / 100))
                                windowMin = Int.MAX_VALUE; windowReads = 0
                            }
                        }
                        for (i in 0 until n) { bytes[2 * i] = buf[i].toInt().toByte(); bytes[2 * i + 1] = (buf[i].toInt() shr 8).toByte() }
                        try { send(F.DOWN, bytes.copyOf(n * 2)) } catch (e: Exception) { break }
                    }
                }, "down").apply { start() })
            }
            // Tether's test line has no network behind it: on its VoIP path nothing reads the injected uplink, and an
            // unread remote submix takes it ~10 % slower than real time (14.4 kHz for 16 kHz on the reference phone,
            // 2026-11-23), which no real call does. Read it as the far end would, so test calls run at the call's clock.
            farEnd = testLine && inject?.name == "intercept" && ShellEnv.audioManager.mode == android.media.AudioManager.MODE_IN_COMMUNICATION
            if (farEnd) threads.add(Thread({
                runCatching { CallAudio.openCapture("voice_communication", rate) }
                    .onFailure { ShellEnv.log("test line far end: ${CallAudio.describe(it)}") }.getOrNull()?.let { far ->
                        halts.add { far.halt() }
                        val b = ShortArray(rate / 50)
                        while (running && callGen == gen) { val n = far.read(b); if (n < 0) break; if (n == 0) Thread.sleep(2) }
                        far.stop()
                    }
            }, "far-end").apply { start() })
            if (inject != null) {
                threads.add(Thread({
                    // No silence padding: an underrunning AudioTrack plays silence by itself, while padded
                    // silence would sit in the buffer and push every later frame back. The buffer corrects the delay
                    // in quiet frames instead (see UplinkBuffer).
                    audioPriority("up")
                    var writes = 0
                    var epoch = activeEpoch
                    var last: Inject? = null
                    while (running && callGen == gen) {
                        val buf = up
                        val s = buf.take(100) ?: continue
                        if (epoch != activeEpoch) { epoch = activeEpoch; writes = 0 }
                        if (s.isEmpty()) continue   // a quiet frame cut whole
                        // The track in use (switchInject may replace a dead one; none for a moment while it does).
                        val inj = inject ?: continue
                        if (inj !== last) { if (last != null) { writes = 0; stats.injectClock.reset() }; last = inj; if (capture != null) echo = EchoGate(rate) }
                        try { inj.write(s) } catch (e: Exception) { if (inject === inj) break else continue }
                        echo?.reference(s)
                        stats.upWrites++
                        val level = CallAudio.rms(s, s.size)
                        meter.add(level)
                        if (level >= UplinkCheck.SPEECH_RMS) stats.speechFrames++
                        stats.injectClock.mark(System.nanoTime(), inj.playedFrames())
                        if (++writes % 10 == 0) inj.queuedFrames().takeIf { it >= 0 }?.let { stats.queued(it * 1000 / rate) }
                        if (writes == 50) stats.startUnderruns = inj.underruns()   // the first second: the path starting up
                        if (writes >= 50) buf.noteUnderruns(inj.underruns())
                    }
                }, "up").apply { start() })
            }
            startWatch(gen)
        }

        /** Once a second: what a person reporting "no audio" needs in the link log (PathWatch). */
        private fun startWatch(gen: Int) {
            val w = PathWatch(testLine)
            threads.add(Thread({
                var lastPlayed = -1L; var lastWrites = 0
                var lastInj: Inject? = null
                var slowSaid = false
                watchMeter.take()
                while (running && callGen == gen) {
                    repeat(10) { if (running && callGen == gen) Thread.sleep(100) }
                    if (!running || callGen != gen) break
                    val (df, dnz) = watchMeter.take()
                    val inj = inject
                    if (inj !== lastInj) { if (lastInj != null) w.rearmUplink(); lastInj = inj; lastPlayed = -1 }
                    val played = inj?.playedFrames() ?: -1
                    val delta = if (played >= 0 && lastPlayed >= 0) played - lastPlayed else -1
                    lastPlayed = played
                    val writes = stats.upWrites
                    val waiting = inj != null && (writes > lastWrites || up.size > 0)
                    lastWrites = writes
                    // The track taken clearly slower than real time over 10 s of the active call (issue #14): said once, and
                    // the next inject method tried (#104: a Xiaomi took `intercept` at ~14.8 kHz and the far end heard
                    // nothing, while `telephony_tx` carried the voice; the app then starts calls with the method that worked).
                    if (!slowSaid && !testLine && inj != null && CallForward.trustsTimestamp(inj.name) && activeForMs() >= 10_000) {
                        val hz = stats.injectClock.hz()
                        if (PathWatch.slowInject(hz, rate)) {
                            slowSaid = true
                            var text = PathWatch.slowText(inj.name, inj.routedTo(), hz, rate)
                            if (switchInject(gen, "taken at about ${Math.round(hz)} Hz instead of $rate Hz")) text += "; trying the next inject method"
                            ShellEnv.log("path: $text"); autoDiag("up-slow")
                            info(JSONObject().put("path", JSONObject().put("event", "up-slow").put("note", text)))
                        } else if (hz > 0) slowSaid = true
                    }
                    val e = w.second(PathWatch.Second(callActive, df, dnz, waiting, delta)) ?: continue
                    var text = PathWatch.text(e, capture?.name, inj?.name, inj?.routedTo())
                    // A track nobody takes: try the next inject method (not on the test line, whose far end is simulated).
                    if (e == PathWatch.Event.UP_STUCK && !testLine && switchInject(gen, "its play position stood still")) text += "; trying the next inject method"
                    ShellEnv.log("path: $text")
                    // While the record and track are still open: is Android silencing them, or does the phone deliver nothing?
                    autoDiag(e.wire)
                    info(JSONObject().put("path", JSONObject().put("event", e.wire).put("note", text)))
                }
            }, "watch").apply { start() })
        }

        @Volatile private var localNote = ""
        @Volatile private var localOk = true

        /** Why no uplink check runs this call (null: one does). */
        private fun uplinkWhy(): String? = when {
            check != null || guard?.check != null -> null
            inject == null -> "no uplink injection"
            guard != null -> "the redirect mode was checked on this phone before"
            keptBlind -> "this phone's VOICE_UPLINK cannot show the injected voice"
            !plan.micMuted -> "the phone's mic is not muted"
            muteMemory == LocalMutes.Memory.UNVERIFIED -> "this phone's VOICE_UPLINK cannot show the injected voice; the vendor's mic key is known to keep it"
            else -> "checked on this phone before"
        }

        /**
         * The uplink as far as the helper knows: `state` checking | ok | muted-locally-fixed | unverified | off (no local
         * mic mute, nothing to check), `micMuted`, `telecomMicMute` (the app mutes the mic through Telecom), `unmuted`
         * (the check undid the mute this call), `blind` (VOICE_UPLINK shows nothing of the injected voice), `kept` (the
         * mute was put back anyway: the vendor's key is known to keep it), `note`. [why]: the reason when no check runs.
         */
        private fun uplinkJson(why: String? = null): JSONObject {
            val g = guard
            val c = check ?: g?.check
            val state = when {
                c != null -> c.state.wire
                inject == null -> UplinkCheck.State.UNVERIFIED.wire
                g != null -> (if (redirectMemory[g.redirect] == MicPath.Verdict.OK) UplinkCheck.State.OK else UplinkCheck.State.UNVERIFIED).wire
                !plan.micMuted -> "off"
                muteMemory == LocalMutes.Memory.UNVERIFIED -> UplinkCheck.State.UNVERIFIED.wire
                else -> UplinkCheck.State.OK.wire   // muted, and a check on this phone saw the uplink work before
            }
            return JSONObject().put("state", state).put("for", (c?.mitigation ?: if (g != null) UplinkCheck.Mitigation.REDIRECT else UplinkCheck.Mitigation.MUTE).wire)
                .put("micMuted", plan.micMuted).put("telecomMicMute", plan.telecomMic)
                .put("vendorMicMute", plan.vendorMic).put("codecMicMute", plan.vendorMic && !CallAudio.silence.vendorMicKeys).put("codecMic", CallAudio.codecMic).put("unmuted", c?.unmuted == true && !keptBlind).put("blind", c?.blind == true).put("kept", keptBlind)
                .put("note", c?.note?.takeIf { it.isNotEmpty() }?.let { if (keptBlind) "$it; the vendor's mic key is known to keep the injected voice: mute put back" else it } ?: why ?: "")
                .put("local", localNote)
        }

        private fun reportUplink() = info(JSONObject().put("uplink", uplinkJson()).put("mic", micJson()))

        /**
         * The phone's own mic in this call (INFO `mic`): `setting` auto | mute | open; `path` off (a redirect mode took it
         * out of the call) | muted | open; `layer` (MicPath.Layer) with the default setting; with a redirect mode:
         * `mode`, `state` waiting | on | reverted | stopped, `verdict` (what this call found out, for the app to
         * remember), `reasserts`, `note`.
         */
        private fun micJson(): JSONObject {
            val g = guard
            val path = when {
                g?.state == RedirectGuard.State.ON -> "off"
                plan.micMuted -> "muted"
                else -> "open"
            }
            return JSONObject().put("setting", mic.wire).put("path", path).apply {
                if (mic == MicPath.Setting.AUTO) put("layer", when {
                    g != null && (g.state == RedirectGuard.State.ON || g.state == RedirectGuard.State.WAITING || fallbackPending) -> MicPath.Layer.REDIRECT.wire
                    plan.vendorMic -> MicPath.Layer.VENDOR_MUTE.wire
                    plan.telecomMic -> MicPath.Layer.ANDROID_MUTE.wire
                    else -> MicPath.Layer.OPEN.wire
                })
                if (g != null) {
                    put("mode", g.redirect.wire).put("state", g.state.wire).put("reasserts", g.reasserts).put("note", g.note)
                    g.verdict?.let { put("verdict", it.wire) }
                } else put("note", autoNote ?: if (mic != MicPath.Setting.AUTO) "setting ${mic.wire}" else "")
            }
        }

        /** With the default setting and no redirect mode: why, and what the chain does instead. */
        @Volatile private var autoNote: String? = null

        /**
         * The phone's mic for this call, from the setting (holding the audio lock, the paths open): the user's choice, or
         * the automatic chain (MicPath): a redirect mode where this phone allows one, else (and after it is undone) the
         * vendor's mic-source key, else open.
         */
        private fun applyMic(rate: Int) = synchronized(planLock) {
            checkGen++; check = null
            redirectGen++; releaseMode(); guard = null
            fallbackPending = false; autoNote = null; keptBlind = false
            val errs = JSONArray()
            if (fwd?.on == true) {
                // The call-forwarding mode already takes this phone's mic and earpiece out of the call.
                if (plan.vendorMic) CallAudio.vendorMicMute(false, errs)
                plan = LocalMutes.Plan.NONE
                autoNote = "call forwarding: this phone's microphone is out of the call"
                return@synchronized
            }
            val next = when (mic) {
                MicPath.Setting.OPEN -> LocalMutes.Plan.NONE
                MicPath.Setting.MUTE -> if (legacyNoMute) LocalMutes.Plan.NONE else LocalMutes.manualPlan(CallAudio.silence, muteMemory, inject?.name, CallAudio.codecMic)
                MicPath.Setting.AUTO -> {
                    val callMode = CallAudio.audioMode()
                    val r = MicPath.choose(android.os.Build.VERSION.SDK_INT, mic, callMode, inject?.name, CallAudio.screeningSupported(), redirectMemory,
                        samsung = CallAudio.hasSamsungCallMute)
                    if (r != null) { startRedirect(rate, r); fallbackPending = true; LocalMutes.Plan.NONE }
                    else {
                        val p = LocalMutes.autoPlan(CallAudio.silence, muteMemory, injecting = inject != null, inject = inject?.name, codecMic = CallAudio.codecMic)
                        autoNote = MicPath.noRedirectWhy(android.os.Build.VERSION.SDK_INT, inject?.name, callMode, redirectMemory, CallAudio.hasSamsungCallMute) + "; " + autoMuteNote(p)
                        p
                    }
                }
            }
            if (next.vendorMic != plan.vendorMic) CallAudio.vendorMicMute(next.vendorMic, errs)?.let { localNote = CallAudio.mergeLocal(localNote, it) }
            plan = next
            if (plan.micMuted && plan.check && inject != null) startCheck(rate)
        }

        private fun autoMuteNote(p: LocalMutes.Plan): String = when {
            inject == null && !p.micMuted -> "no uplink injection opened: mic open, so the far end hears this phone's own mic rather than nothing"
            p.vendorMic -> (if (CallAudio.silence.vendorMicKeys) "the vendor's mic key mutes the mic at its source"
                else "the codec's mic inputs are switched off (root)") + if (p.check) " (uplink checked)" else ""
            p.telecomMic -> "Android's mic mute (in-call music: the audio HAL mutes only the mic device)" + if (p.check) " (uplink checked)" else ""
            !CallAudio.silence.vendorMicKeys && !CallAudio.codecMic -> "no mic-source key known for this phone (${CallAudio.silence.name.lowercase()}): mic open"
            muteMemory == LocalMutes.Memory.BREAKS_UPLINK -> "the vendor's mic key silenced the uplink on this phone before: mic open"
            else -> "the vendor's mic key cannot be checked on this phone and is not known to keep the injected voice: mic open"
        }

        /** The default chain's next layer once the redirect mode is off for good (called from the redirect thread). */
        private fun applyFallback(rate: Int, g: RedirectGuard) = synchronized(planLock) {
            if (!fallbackPending || guard !== g || !running) return@synchronized
            fallbackPending = false
            // This call showed VOICE_UPLINK blind: a check of the mute would only undo it, as it did the mode.
            val mem = if (g.blindUplink && muteMemory == null) LocalMutes.Memory.UNVERIFIED else muteMemory
            val p = LocalMutes.autoPlan(CallAudio.silence, mem, injecting = inject != null, inject = inject?.name, codecMic = CallAudio.codecMic)
            val errs = JSONArray()
            if (p.vendorMic) CallAudio.vendorMicMute(true, errs)?.let { localNote = CallAudio.mergeLocal(localNote, it) }
            plan = p
            if (p.vendorMic && mem == LocalMutes.Memory.UNVERIFIED) muteMemory = mem
            autoNote = "${g.redirect.wire} ${g.verdict?.wire ?: g.state.wire}; " + autoMuteNote(p)
            ShellEnv.log("mic: after ${g.redirect.wire}: ${autoNote}")
            if (p.micMuted && p.check && inject != null) startCheck(rate)
        }

        /**
         * Sets this call's redirect audio mode and watches it once a second (RedirectGuard): the mode held against
         * Telecom, the downlink alive, and, while the mode is untested on this phone, the iPhone's voice in
         * VOICE_UPLINK. A revert gives the call back its own mode for the rest of the call; once settled, the default
         * chain's next layer takes the mic (applyFallback).
         */
        private fun startRedirect(rate: Int, r: MicPath.Redirect) {
            val callMode = CallAudio.audioMode()
            val g = RedirectGuard(r, waitDownlink = !testLine, speechCheck = MicPath.wantSpeechCheck(redirectMemory[r]))
            guard = g
            val gen = ++redirectGen
            val call = callGen
            ShellEnv.log("redirect: ${r.wire} for a call in ${MicPath.Mode.name(callMode)} (remembered ${redirectMemory[r]?.wire ?: "nothing"})")
            threads.add(Thread({
                var cap: Capture? = null
                if (g.check != null) cap = try { CallAudio.openCapture("voice_uplink", rate).also { c -> halts.add { c.halt() } } } catch (t: Throwable) {
                    g.uplinkUnavailable("voice_uplink capture: ${CallAudio.describe(t)}"); null
                }
                val buf = ShortArray(rate / 50)
                var last = ""
                try {
                    meter.take(); downMeter.take()
                    while (running && redirectGen == gen) {
                        var window: UplinkCheck.Window? = null
                        val c = cap
                        if (c != null && g.check?.done == false) {
                            var frames = 0; var sum = 0.0
                            while (frames < 50 && running && redirectGen == gen) {
                                val n = c.read(buf)
                                if (n < 0) { g.uplinkUnavailable("voice_uplink capture stopped ($n)"); break }
                                if (n == 0) { Thread.sleep(2); continue }
                                sum += CallAudio.rms(buf, n); frames++
                            }
                            val (speech, speechRms) = meter.take()
                            if (frames >= 50) window = UplinkCheck.Window(speech, speechRms, sum / frames)
                        } else {
                            if (c != null) { c.stop(); cap = null }
                            repeat(10) { if (running && redirectGen == gen) Thread.sleep(100) }
                            meter.take()
                        }
                        if (!running || redirectGen != gen) break
                        val (df, dnz) = downMeter.take()
                        when (g.second(RedirectGuard.Second(df, dnz, CallAudio.audioMode(), window))) {
                            RedirectGuard.Action.APPLY, RedirectGuard.Action.REASSERT -> {
                                val ok = CallAudio.requestMode(r.audioMode)
                                modeHeld = true
                                ShellEnv.log("redirect: ${r.wire} ${if (ok) "on" else "asked, phone in ${MicPath.Mode.name(CallAudio.audioMode())}"} (reasserts ${g.reasserts})")
                            }
                            RedirectGuard.Action.REVERT -> releaseMode()
                            RedirectGuard.Action.NONE -> {}
                        }
                        // The next layer takes the mic under the audio lock (it may start a check thread).
                        if (fallbackPending && g.settled && tryLockFor(call)) try { applyFallback(rate, g) } finally { audioLock.unlock() }
                        val now = "${g.state}|${g.verdict}|${g.note}|${g.check?.state}|${g.reasserts}|${plan.micMuted}"
                        if (now != last) { last = now; ShellEnv.log("redirect: ${g.state.wire} ${g.verdict?.wire ?: ""} ${g.note}"); reportUplink() }
                    }
                } finally { cap?.stop() }
            }, "redirect").apply { start() })
        }

        /** Withdraws our audio-mode request: the call has its own mode (Telecom's) again. */
        private fun releaseMode() {
            if (!modeHeld) return
            modeHeld = false
            CallAudio.requestMode(MicPath.Mode.NORMAL)
            ShellEnv.log("redirect: released, mode ${MicPath.Mode.name(CallAudio.audioMode())}")
        }

        /**
         * Captures VOICE_UPLINK next to the call's own audio and feeds [UplinkCheck] once a second. Opened only while the
         * phone's mic is muted locally (a second capture of the call is one more thing a HAL may mishandle). When the
         * check finds the capture blind and the vendor's key is known to keep the injected voice, the mute goes back on.
         */
        private fun startCheck(rate: Int) {
            val c = UplinkCheck()
            check = c
            val gen = ++checkGen
            val muted = plan
            threads.add(Thread({
                val cap = try { CallAudio.openCapture("voice_uplink", rate).also { k -> halts.add { k.halt() } } } catch (t: Throwable) {
                    c.fail("voice_uplink capture: ${CallAudio.describe(t)}"); reportUplink(); return@Thread
                }
                try {
                    val buf = ShortArray(rate / 50)
                    var frames = 0; var sum = 0.0
                    meter.take()
                    while (running && checkGen == gen && !c.done) {
                        val n = cap.read(buf)
                        if (n < 0) { c.fail("voice_uplink capture stopped ($n)"); break }
                        if (n == 0) { Thread.sleep(2); continue }
                        sum += CallAudio.rms(buf, n); frames++
                        if (frames < 50) continue
                        val (speech, speechRms) = meter.take()
                        val act = c.window(UplinkCheck.Window(speech, speechRms, sum / frames))
                        frames = 0; sum = 0.0
                        if (act == UplinkCheck.Action.UNMUTE) synchronized(planLock) {
                            if (checkGen != gen) return@synchronized
                            val errs = JSONArray()
                            if (plan.vendorMic) CallAudio.vendorMicMute(false, errs)?.let { localNote = CallAudio.mergeLocal(localNote, it) }
                            plan = LocalMutes.undone(plan)
                            ShellEnv.log("uplink check: ${c.note}")
                            reportUplink()
                        }
                        if (c.done) {
                            if (c.blind && c.unmuted && LocalMutes.keepWhenBlind(muted, CallAudio.silence, CallAudio.codecMic)) synchronized(planLock) {
                                if (checkGen != gen) return@synchronized
                                val errs = JSONArray()
                                CallAudio.vendorMicMute(true, errs)?.let { localNote = CallAudio.mergeLocal(localNote, it) }
                                plan = muted.copy(check = false); keptBlind = true
                            }
                            ShellEnv.log("uplink check: ${c.state.wire} (${c.note})${if (keptBlind) ", mute put back" else ""}"); reportUplink()
                        }
                    }
                } finally { cap.stop() }
            }, "uplink-check").apply { start() })
        }

        /** The user changed the phone-mic setting during a call: apply it now (a redirect mode or the mute, with its checks). */
        private fun setMicMute(req: JSONObject) {
            withAudio {
                if (!running) return
                val micCfg = MicConfig.of(req)
                mic = micCfg.mic
                micCfg.redirect?.let { redirectMemory = it }
                muteMemory = micCfg.muteMemory
                legacyNoMute = micCfg.legacyNoMute
                if (pathsOpen) applyMic(rate)   // else the open thread applies it once the paths are open
            }
            reportUplink()
        }

        /**
         * SELFTEST `{methods?, micMute?, redirect?, callFwd?}`: with micMute the vendor's mic key is on during the test (the app
         * mutes Telecom); without it the redirect modes are tested too (unless `redirect` is false).
         */
        private fun selfTest(req: JSONObject): JSONObject {
            val methods = req.optJSONArray("methods")?.let { a -> (0 until a.length()).map { a.getString(it) } }?.filter { it in CallAudio.injectMethods }
                ?: CallAudio.injectMethods
            val mic = req.optBoolean("micMute", false)
            val errs = JSONArray()
            if (mic) CallAudio.vendorMicMute(true, errs)
            val r = try { CallAudio.selfTest(methods = methods, captures = !mic) } finally { if (mic) CallAudio.vendorMicMute(false, errs) }
            // Samsung's call-forwarding mode: its own row, only when the owner turned the mode on (`callFwd`), never on
            // the test line; the mode ends off.
            if (!mic && !testLine && req.optBoolean("callFwd")) runCatching { CallAudio.callFwdSelfTest() }.getOrNull()?.let { r.getJSONArray("methods").put(it) }
            // The redirect modes (MicPath): which one takes this phone's mic out of the call without silencing anything.
            if (!mic && req.optBoolean("redirect", true)) {
                val red = runCatching { CallAudio.redirectSelfTest() }.getOrElse { JSONObject().put("methods", JSONArray().put(JSONObject().put("name", "mic:redirect").put("ok", false).put("note", CallAudio.describe(it)))) }
                red.optJSONArray("methods")?.let { a -> for (i in 0 until a.length()) r.getJSONArray("methods").put(a.get(i)) }
                red.optJSONObject("redirect")?.takeIf { it.length() > 0 }?.let { r.put("redirect", it) }
                r.put("callMode", red.optString("callMode"))
            }
            return r.put("silence", CallAudio.silence.name.lowercase()).put("micByTelecom", !CallAudio.silence.vendorMicKeys && !CallAudio.codecMic)
                .put("blindSafe", CallAudio.silence.blindSafe).put("micMuted", mic).apply { if (errs.length() > 0) put("errors", errs) }
        }

        /** Standing-delay figures for one call (sent with INFO every 5 s and at stop). */
        private class Stats {
            var backlogSum = 0L; var backlogN = 0; var backlogMax = 0
            var queuedSum = 0L; var queuedN = 0; var queuedMax = 0
            @Volatile var capDropped = 0
            /** Capture trims: how often the guard fired, and how often its estimate found nothing buffered to drop. */
            var trims = 0; var trimMisses = 0
            /** The capture's and the track's sample clocks against the monotonic clock (a real call: the modem's). */
            val captureClock = ClockRate(); val injectClock = ClockRate()
            @Volatile var startUnderruns = -1
            /** Injected frames with speech in them: none in a whole call means the iPhone sent only silence. */
            @Volatile var speechFrames = 0
            /**
             * Captured downlink samples with speech in them (the far end's voice): none in a call the user calls silent
             * means the far end's audio never reached the phone (2026-11-28: 579 frames sent, nothing said what was in them).
             */
            @Volatile var downSpeechSamples = 0L
            /** Uplink frames dropped because the call was not active yet (dialing, ringing, on hold). */
            @Volatile var upBeforeActive = 0
            /** Frames written to the inject track (the path watch's "is the uplink waiting"). */
            @Volatile var upWrites = 0
            /** How long the paths waited for the call's audio mode / the interception API, ms. */
            @Volatile var openWaitMs = -1L
            fun reset() { speechFrames = 0; downSpeechSamples = 0; backlogSum = 0; backlogN = 0; backlogMax = 0; queuedSum = 0; queuedN = 0; queuedMax = 0; capDropped = 0; trims = 0; trimMisses = 0; captureClock.reset(); injectClock.reset(); startUnderruns = -1; upBeforeActive = 0; upWrites = 0; openWaitMs = -1 }
            /** The call became active: the uplink's figures count from here (dialing is no measure of the call's clock). */
            fun activated() { injectClock.reset(); startUnderruns = -1; queuedSum = 0; queuedN = 0; queuedMax = 0 }
            fun trim(estimated: Int, dropped: Int) {
                trims++; capDropped += dropped
                if (dropped * 2 < estimated) trimMisses++
            }
            fun backlog(ms: Int) { backlogSum += ms; backlogN++; backlogMax = maxOf(backlogMax, ms) }
            fun queued(ms: Int) { queuedSum += ms; queuedN++; queuedMax = maxOf(queuedMax, ms) }
            fun json(rate: Int, up: UplinkBuffer): JSONObject {
                val ms = { samples: Int -> samples * 1000 / rate }
                return JSONObject()
                    .put("captureBacklogMs", if (backlogN > 0) backlogSum / backlogN else -1).put("captureBacklogMaxMs", backlogMax)
                    .put("injectQueuedMs", if (queuedN > 0) queuedSum / queuedN else -1).put("injectQueuedMaxMs", queuedMax)
                    .put("captureDroppedMs", capDropped * 1000L / rate).put("captureTrims", trims).put("captureTrimMisses", trimMisses)
                    // Uplink: frames lost to a full buffer (voice), and what the delay steering did (quiet frames cut /
                    // repeated, speech sped up / slowed down, late audio dropped after a hold-up), the delay ahead of
                    // an arriving frame and its target.
                    .put("uplinkFrames", up.arrived).put("uplinkDroppedFrames", up.overflowFrames).put("uplinkSpeechFrames", speechFrames)
                    .put("uplinkBeforeActiveFrames", upBeforeActive)
                    .put("downlinkSpeechFrames", downSpeechSamples / maxOf(1, rate / 50))
                    .put("uplinkQuietCutMs", ms(up.quietCut)).put("uplinkQuietAddedMs", ms(up.inserted)).put("uplinkLateCutMs", ms(up.lateCut))
                    .put("uplinkSpedUpMs", ms(up.compressed)).put("uplinkSlowedMs", ms(up.stretched))
                    .put("uplinkAheadMs", ms(up.levelAvg)).put("uplinkAheadMaxMs", ms(up.levelMax)).put("uplinkTargetMs", ms(up.target)).put("uplinkSinkExtraMs", ms(up.sinkExtra))
                    .put("captureClockHz", captureClock.hz()).put("injectClockHz", injectClock.hz()).put("injectUnderrunsFirstSecond", startUnderruns)
                    .put("openWaitMs", openWaitMs)
            }
        }
        /** Samples per second of a sample clock, from its first and latest position after a short settling time. */
        class ClockRate {
            private var n = 0; private var t0 = 0L; private var f0 = 0L; private var t1 = 0L; private var f1 = 0L
            fun reset() { n = 0 }
            fun mark(nowNs: Long, frames: Long) {
                if (frames < 0) return
                if (++n == 25) { t0 = nowNs; f0 = frames } else if (n > 25) { t1 = nowNs; f1 = frames }
            }
            /** Rounded to 0.1 Hz; -1 until ~1 s was seen. */
            fun hz(): Double = if (n > 75 && t1 > t0) Math.round((f1 - f0) * 1e10 / (t1 - t0)) / 10.0 else -1.0
        }
        private val stats = Stats()
        @Volatile private var rate = 16000

        /** Holding the audio lock. The audio threads are woken first (their blocking reads and writes return), then joined. */
        private fun stop(reason: CallForward.OffReason = CallForward.OffReason.CALL_END) {
            // Nothing reported here may stop the call's restore below (the phone's earpiece, its mic keys, the codec
            // mute): at a call's end the audio objects may already be released under us (a Xiaomi Mi 8 kept its mics
            // and earpiece off after the call when reading the released track threw here).
            // Both directions went through the mode this call: the iPhone's voice played, the far end heard.
            fwd?.let { f -> if (f.on) runCatching { f.carriedBoth = (inject?.playedFrames() ?: 0L) > rate && CallAudio.CallFwdLevel.speechFrames() >= 25 } }
            if (running && pathsOpen) runCatching { autoDiag("call-end") }.onFailure { ShellEnv.log("call-end snapshot: ${CallAudio.describe(it)}") }
            if (running) runCatching {
                info(JSONObject().put("stats", stats.json(rate, up).put("injectUnderruns", inject?.underruns() ?: -1)
                    .put("injectBufferFrames", inject?.bufferFrames() ?: -1).put("uplink", uplinkJson()).put("mic", micJson())
                    .put("inject", inject?.name ?: JSONObject.NULL).put("injectWhy", injectWhy).apply { injectSwitched?.let { put("injectSwitched", it) } }
                    .apply { echo?.let { put("echo", it.json()) } }))
            }.onFailure { ShellEnv.log("call-end stats: ${CallAudio.describe(it)}") }
            running = false
            callGen++
            checkGen++
            redirectGen++
            pathsOpen = false
            for (h in halts) runCatching { h() }
            threads.forEach { it.join(1500) }
            threads.clear()
            halts.clear()
            releaseMode()   // before anything else of the call stops: the phone's own call path comes back first
            guard = null; fallbackPending = false
            callFwdOff(reason)   // likewise: the mode off before its paths close
            runCatching { capture?.stop() }; capture = null
            runCatching { inject?.stop() }; inject = null
            fwd?.let { f -> info(JSONObject().put("id", startId).put("callFwd", f.json(fwdHas))) }
            fwd = null
            if (localMuted) { localMuted = false; CallAudio.localCallAudio(muted = false, mic = false, errors = JSONArray()) }
            CodecMic.release()   // whatever this call's plan was: the codec's mics and earpiece always come back
            plan = LocalMutes.Plan.NONE; check = null; keptBlind = false
            callActive = true; activeSinceMs = -1
        }
    }

/** The app ↔ helper socket's frames (protocol §6): a type byte, a big-endian length, then the payload. */
internal object Frames {
    /** The largest payload accepted (a 20 ms PCM frame is 640 bytes; JSON infos are small). */
    const val MAX = 1 shl 20

    /** The next frame, null when the stream ended before it or its length is out of range (the session ends). */
    fun read(input: DataInputStream): Pair<Int, ByteArray>? {
        val type = try { input.readUnsignedByte() } catch (e: Exception) { return null }
        val len = input.readInt()
        if (len < 0 || len > MAX) return null
        return type to ByteArray(len).also { input.readFully(it) }
    }

    fun write(o: DataOutputStream, type: Int, payload: ByteArray) { o.writeByte(type); o.writeInt(payload.size); o.write(payload); o.flush() }

    /** An UP payload: 16-bit little-endian mono PCM (an odd last byte is ignored). */
    fun pcm(payload: ByteArray): ShortArray =
        ShortArray(payload.size / 2) { (payload[2 * it].toInt() and 0xff or (payload[2 * it + 1].toInt() shl 8)).toShort() }

    /** A JSON payload (CALL, DIAG, SELFTEST, LOCAL, NET); `{}` when it is not JSON. */
    fun json(payload: ByteArray): JSONObject = runCatching { JSONObject(String(payload)) }.getOrDefault(JSONObject())
}

/**
 * The phone-mic part of START and LOCAL (from the app's settings): the user's setting (`mic`, or the old boolean
 * `micMute`), what this phone model remembers of the redirect modes ([redirect]: null when the request has none) and of
 * the mute, and whether an app from before `muteMemory` said not to mute ([legacyNoMute]).
 */
internal data class MicConfig(val mic: MicPath.Setting, val redirect: Map<MicPath.Redirect, MicPath.Verdict>?,
                              val muteMemory: LocalMutes.Memory?, val legacyNoMute: Boolean) {
    companion object {
        fun of(o: JSONObject) = MicConfig(
            MicPath.Setting.of(o.optString("mic").takeIf { o.has("mic") }, o.optBoolean("micMute", false)),
            if (o.has("redirect")) MicPath.memoryOf(o.optJSONObject("redirect")) else null,
            LocalMutes.Memory.of(o.optString("muteMemory").takeIf { o.has("muteMemory") }),
            !o.has("muteMemory") && !o.optBoolean("micMute", true))
    }
}

/** The down thread adds every frame it reads; the redirect guard takes a second's worth. */
internal class DownMeter {
    private var frames = 0
    private var nonZero = 0
    @Synchronized fun add(n: Int, nz: Int) { frames++; nonZero += nz }
    /** Frames read and their non-zero samples since the last call. */
    @Synchronized fun take(): Pair<Int, Int> = (frames to nonZero).also { frames = 0; nonZero = 0 }
}

/** Urgent-audio priority for the helper's audio threads (logged when the shell user may not raise it). */
internal fun audioPriority(name: String) {
    try { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO) }
    catch (t: Throwable) { System.err.println("helper: $name thread keeps default priority: ${t.message}") }
}

}
