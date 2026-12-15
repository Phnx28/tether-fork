package app.tether.adb

import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicLong

/** Result of one helper launch request. */
enum class HelperStartResult { STARTED, REFUSED, FAILED }

/**
 * The Android side of helper recovery. [probe] must be an authenticated round trip with a
 * deadline, not a TCP connect: a connected socket says nothing when the helper is stuck.
 */
interface HelperRecoveryPlatform {
    fun nowMs(): Long
    fun probe(): Boolean
    fun start(): HelperStartResult
    /** Known connected state, used only to classify a deliberate replacement. */
    fun isConnected(): Boolean = false
}

/**
 * One restart at a time. A claim older than [staleAfterMs] may be taken over; only the
 * current owner can release it, so a late owner cannot clear a newer attempt's claim.
 */
class HelperRestartClaim(private val staleAfterMs: Long) {
    enum class Outcome { TAKEN, BUSY, TAKEN_OVER_STALE }

    private var held = false
    private var heldAt = 0L
    private var owner = 0L

    @Synchronized
    fun take(now: Long, newOwner: Long): Outcome {
        if (!held) {
            held = true
            heldAt = now
            owner = newOwner
            return Outcome.TAKEN
        }
        if (now - heldAt < staleAfterMs) return Outcome.BUSY
        heldAt = now
        owner = newOwner
        return Outcome.TAKEN_OVER_STALE
    }

    /** False when [ownerToRelease] no longer holds the claim. */
    @Synchronized
    fun release(ownerToRelease: Long): Boolean {
        if (!held || owner != ownerToRelease) return false
        held = false
        return true
    }

    @Synchronized
    fun isHeld(): Boolean = held
}

/** Stops automatic retries after [maxAttempts] starts inside one [windowMs]. */
class HelperCircuitBreaker(private val maxAttempts: Int, private val windowMs: Long) {
    private val attempts = ArrayDeque<Long>()
    private var open = false

    /** True exactly when this attempt opens the breaker. */
    @Synchronized
    fun record(now: Long): Boolean {
        if (open) return false
        while (attempts.isNotEmpty() && now - attempts.first() > windowMs) attempts.removeFirst()
        attempts.addLast(now)
        if (attempts.size < maxAttempts) return false
        open = true
        return true
    }

    @Synchronized
    fun reset() {
        attempts.clear()
        open = false
    }

    @Synchronized
    fun isOpen(): Boolean = open
}

/** A death the app asked for is not a crash; the mark expires so a missed one cannot hide a real death. */
class HelperExpectedDeath {
    private var deadline = 0L
    private var shuttingDown = false

    @Synchronized
    fun expect(now: Long, windowMs: Long) {
        deadline = now + windowMs
    }

    /** Consumes the mark once; an expired mark is dropped. */
    @Synchronized
    fun consume(now: Long): Boolean {
        val at = deadline
        deadline = 0L
        return at != 0L && now <= at
    }

    @Synchronized
    fun isExpecting(now: Long): Boolean = deadline != 0L && now <= deadline

    @Synchronized
    fun shutdownStarted() {
        shuttingDown = true
    }

    @Synchronized
    fun isShuttingDown(): Boolean = shuttingDown
}

/**
 * Helper recovery control loop, free of Android calls so it can be tested on the JVM.
 *
 * Call [probeTick] on a schedule, [serverDeathObserved] when the helper socket closes, and
 * [userStart] for an explicit request. A manual stop and a device shutdown suppress automatic
 * restarts until the user starts the helper again.
 */
class HelperRecoverySupervisor(
    private val platform: HelperRecoveryPlatform,
    private val notify: (String) -> Unit,
    private val staleClaimMs: Long = 10 * 60_000L,
    private val baseBackoffMs: Long = 3_000L,
    private val maxBackoffMs: Long = 30_000L,
    private val expectedDeathWindowMs: Long = 30_000L,
    breakerMaxAttempts: Int = 5,
    breakerWindowMs: Long = 20 * 60_000L,
) {
    enum class Outcome {
        STARTED, REFUSED, FAILED, NOT_NEEDED,
        SKIPPED_BUSY, SKIPPED_BREAKER, SKIPPED_COOLDOWN, SKIPPED_STOPPED, SKIPPED_SHUTDOWN
    }

    private val claim = HelperRestartClaim(staleClaimMs)
    private val breaker = HelperCircuitBreaker(breakerMaxAttempts, breakerWindowMs)
    private val death = HelperExpectedDeath()
    private val ownerSeq = AtomicLong()

    @Volatile private var manuallyStopped = false
    @Volatile private var nextAttemptAtMs = 0L
    @Volatile private var failures = 0
    @Volatile private var attempts = 0
    @Volatile private var refusalNotified = false

    fun userStopped() {
        manuallyStopped = true
    }

    fun deviceShuttingDown() {
        death.shutdownStarted()
    }

    fun attempts(): Int = attempts

    fun isManuallyStopped(): Boolean = manuallyStopped

    fun isBreakerOpen(): Boolean = breaker.isOpen()

    fun probeTick(): Outcome {
        if (manuallyStopped) return Outcome.SKIPPED_STOPPED
        if (death.isShuttingDown()) return Outcome.SKIPPED_SHUTDOWN
        if (platform.probe()) {
            onServerRunning()
            return Outcome.NOT_NEEDED
        }
        return attempt("probe", force = false)
    }

    fun serverDeathObserved(): Outcome {
        if (manuallyStopped) return Outcome.SKIPPED_STOPPED
        if (death.isShuttingDown()) return Outcome.SKIPPED_SHUTDOWN
        if (death.consume(platform.nowMs())) return Outcome.NOT_NEEDED
        return attempt("death", force = false)
    }

    /** User start: resets a manual stop and a breaker opened by automatic retries. */
    fun userStart(): Outcome {
        manuallyStopped = false
        breaker.reset()
        refusalNotified = false
        nextAttemptAtMs = 0L
        return attempt("user", force = true)
    }

    /** Planned replacement of a still-running helper, for example after an app update. */
    fun deliberateReplace(): Outcome {
        if (manuallyStopped) return Outcome.SKIPPED_STOPPED
        if (death.isShuttingDown()) return Outcome.SKIPPED_SHUTDOWN
        if (platform.isConnected()) death.expect(platform.nowMs(), expectedDeathWindowMs)
        breaker.reset()
        nextAttemptAtMs = 0L
        return attempt("replace", force = true)
    }

    private fun onServerRunning() {
        synchronized(this) {
            breaker.reset()
            failures = 0
            refusalNotified = false
            nextAttemptAtMs = 0L
        }
    }

    private fun attempt(trigger: String, force: Boolean): Outcome {
        val now = platform.nowMs()
        synchronized(this) {
            checkAllowed(now, force)?.let { return it }
        }

        val owner = ownerSeq.incrementAndGet()
        if (claim.take(now, owner) == HelperRestartClaim.Outcome.BUSY) return Outcome.SKIPPED_BUSY
        try {
            synchronized(this) {
                checkAllowed(platform.nowMs(), force)?.let { return it }
            }
            // The helper may have come back while this caller waited for the claim.
            if (!force && platform.probe()) {
                onServerRunning()
                return Outcome.NOT_NEEDED
            }

            val openedNow = breaker.record(platform.nowMs())
            if (openedNow) notify("recovery circuit open: repeated starts did not bring the helper back")

            val result = try {
                platform.start()
            } catch (e: Exception) {
                HelperStartResult.FAILED
            }
            val live = result == HelperStartResult.STARTED && platform.probe()

            var outcome: Outcome
            var message: String? = null
            synchronized(this) {
                attempts++
                if (live) {
                    breaker.reset()
                    failures = 0
                    refusalNotified = false
                    nextAttemptAtMs = 0L
                    return Outcome.STARTED
                }
                failures++
                nextAttemptAtMs = platform.nowMs() + minOf(maxBackoffMs, baseBackoffMs * failures)
                if (result == HelperStartResult.REFUSED && !refusalNotified) {
                    refusalNotified = true
                    message = "platform refused to start the helper ($trigger)"
                }
                outcome = if (result == HelperStartResult.REFUSED) Outcome.REFUSED else Outcome.FAILED
            }
            message?.let(notify)
            return outcome
        } finally {
            claim.release(owner)
        }
    }

    /** Returns a skip outcome, or null when this attempt may proceed. Caller holds the lock. */
    private fun checkAllowed(now: Long, force: Boolean): Outcome? {
        if (manuallyStopped) return Outcome.SKIPPED_STOPPED
        if (death.isShuttingDown()) return Outcome.SKIPPED_SHUTDOWN
        if (breaker.isOpen()) return Outcome.SKIPPED_BREAKER
        if (!force && now < nextAttemptAtMs) return Outcome.SKIPPED_COOLDOWN
        if (!force && death.isExpecting(now)) return Outcome.SKIPPED_COOLDOWN
        return null
    }
}

/**
 * The trigger that survives the app process: an alarm that checks the watchdog service is
 * alive. The platform supplies [schedule], the running check and the start; a refused start
 * is surfaced once per check rather than retried in a loop. The alarm itself is not a helper
 * probe and must not duplicate the supervisor.
 */
class HelperWatchdogBackstop(
    private val schedule: (Long, () -> Unit) -> Unit,
    private val watchdogRunning: () -> Boolean,
    private val startWatchdog: () -> HelperStartResult,
    private val notify: (String) -> Unit,
    private val intervalMs: Long = 15 * 60_000L,
) {
    private var enabled = true
    private var armed = false

    fun arm() {
        if (!enabled) return
        armed = true
        schedule(intervalMs) { onAlarm() }
    }

    fun disable() {
        enabled = false
        armed = false
    }

    fun isArmed(): Boolean = armed

    private fun onAlarm() {
        armed = false
        if (!enabled) return
        if (!watchdogRunning()) {
            if (startWatchdog() == HelperStartResult.REFUSED) {
                notify("watchdog is not running and the platform refused its start")
            }
        }
        arm()
    }
}
