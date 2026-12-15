package app.tether.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class HelperRecoveryTest {
    @Test
    fun staleClaimKeepsItsNewOwner() {
        val claim = HelperRestartClaim(600_000)
        assertEquals(HelperRestartClaim.Outcome.TAKEN, claim.take(1_000, 1))
        assertEquals(HelperRestartClaim.Outcome.TAKEN_OVER_STALE, claim.take(601_000, 2))
        assertFalse("late owner must not clear a newer claim", claim.release(1))
        assertTrue(claim.isHeld())
        assertEquals(HelperRestartClaim.Outcome.BUSY, claim.take(601_001, 3))
        assertTrue(claim.release(2))
        assertFalse(claim.isHeld())
    }

    @Test
    fun circuitBreakerDropsOldAttemptsAndResets() {
        val breaker = HelperCircuitBreaker(5, 1_200_000)
        for (i in 0 until 4) assertFalse(breaker.record(i * 1_000L))
        assertTrue(breaker.record(4_000))
        assertTrue(breaker.isOpen())
        assertFalse(breaker.record(5_000))
        breaker.reset()
        assertFalse(breaker.isOpen())

        val windowed = HelperCircuitBreaker(2, 10_000)
        assertFalse(windowed.record(0))
        assertFalse(windowed.record(11_001))
        assertTrue(windowed.record(12_000))
    }

    @Test
    fun expectedDeathExpiresAndShutdownStaysSet() {
        val death = HelperExpectedDeath()
        death.expect(1_000, 30_000)
        assertTrue(death.consume(1_001))
        assertFalse(death.consume(1_002))
        death.expect(1_000, 30_000)
        assertFalse(death.consume(31_001))
        death.shutdownStarted()
        assertTrue(death.isShuttingDown())
    }

    @Test
    fun concurrentTriggersStartOnce() {
        val platform = FakePlatform()
        val supervisor = HelperRecoverySupervisor(platform, notify = { })
        val threads = 24
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val go = CountDownLatch(1)
        val done = CountDownLatch(threads)
        repeat(threads) {
            pool.execute {
                ready.countDown()
                try {
                    go.await()
                    supervisor.probeTick()
                } finally {
                    done.countDown()
                }
            }
        }
        assertTrue(ready.await(5, TimeUnit.SECONDS))
        go.countDown()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertEquals(1, platform.startCalls)
        assertTrue(platform.running)
        assertEquals(1, supervisor.attempts())
    }

    @Test
    fun probeRestartsAHungHelper() {
        val platform = FakePlatform().apply { running = true }
        val supervisor = HelperRecoverySupervisor(platform, notify = { })
        assertEquals(HelperRecoverySupervisor.Outcome.NOT_NEEDED, supervisor.probeTick())
        assertEquals(0, platform.startCalls)
        platform.hang()
        assertEquals(HelperRecoverySupervisor.Outcome.STARTED, supervisor.probeTick())
        assertEquals(1, platform.startCalls)
        assertTrue(platform.running)
        assertFalse(platform.hung)
    }

    @Test
    fun userStartDoesNotRestartARunningHelper() {
        val platform = FakePlatform().apply { running = true }
        val supervisor = HelperRecoverySupervisor(platform, notify = { })
        assertEquals(HelperRecoverySupervisor.Outcome.NOT_NEEDED, supervisor.userStart())
        assertEquals(0, platform.startCalls)
    }

    @Test
    fun aSuccessfulFifthStartDoesNotNotifyTheBreaker() {
        val platform = FakePlatform().apply {
            failStarts = 4
            result = HelperStartResult.STARTED
        }
        val notes = mutableListOf<String>()
        val supervisor = HelperRecoverySupervisor(platform, notify = notes::add)
        repeat(80) {
            if (platform.running) return@repeat
            platform.advance(1_000)
            supervisor.probeTick()
        }
        assertTrue(platform.running)
        assertEquals(5, platform.startCalls)
        assertFalse(supervisor.isBreakerOpen())
        assertTrue(notes.isEmpty())
    }

    @Test
    fun failuresOpenBreakerAndUserStartResetsIt() {
        val platform = FakePlatform().apply { result = HelperStartResult.FAILED }
        val notes = mutableListOf<String>()
        val supervisor = HelperRecoverySupervisor(platform, notify = notes::add)
        repeat(60) {
            platform.advance(1_000)
            supervisor.probeTick()
        }
        assertEquals(5, platform.startCalls)
        assertTrue(supervisor.isBreakerOpen())
        assertTrue(notes.isNotEmpty())

        platform.result = HelperStartResult.STARTED
        assertEquals(HelperRecoverySupervisor.Outcome.STARTED, supervisor.userStart())
        assertTrue(platform.running)
        assertFalse(supervisor.isBreakerOpen())
    }

    @Test
    fun manualStopAndShutdownSuppressRecovery() {
        val platform = FakePlatform()
        val supervisor = HelperRecoverySupervisor(platform, notify = { })
        supervisor.userStopped()
        assertEquals(HelperRecoverySupervisor.Outcome.SKIPPED_STOPPED, supervisor.probeTick())
        assertEquals(HelperRecoverySupervisor.Outcome.SKIPPED_STOPPED, supervisor.serverDeathObserved())
        assertEquals(0, platform.startCalls)

        assertEquals(HelperRecoverySupervisor.Outcome.STARTED, supervisor.userStart())
        supervisor.deviceShuttingDown()
        assertEquals(HelperRecoverySupervisor.Outcome.SKIPPED_SHUTDOWN, supervisor.probeTick())
        assertEquals(HelperRecoverySupervisor.Outcome.SKIPPED_SHUTDOWN, supervisor.serverDeathObserved())
        assertEquals(HelperRecoverySupervisor.Outcome.SKIPPED_SHUTDOWN, supervisor.userStart())
        assertEquals(1, platform.startCalls)
    }

    @Test
    fun platformRefusalIsBoundedAndReportedOnce() {
        val platform = FakePlatform().apply { result = HelperStartResult.REFUSED }
        val notes = mutableListOf<String>()
        val supervisor = HelperRecoverySupervisor(platform, notify = notes::add)
        repeat(60) {
            platform.advance(1_000)
            supervisor.probeTick()
        }
        assertEquals(5, platform.startCalls)
        assertTrue(supervisor.isBreakerOpen())
        assertEquals(2, notes.size)
    }

    @Test
    fun thirtySecondProbePeriodExceedsThirtySecondBudget() {
        assertTrue(timeToRecover(1_000) <= 2_000)
        assertTrue(timeToRecover(30_000) > 30_000)
    }

    private fun timeToRecover(probePeriodMs: Long): Long {
        val platform = FakePlatform().apply {
            running = true
            kill()
        }
        val supervisor = HelperRecoverySupervisor(platform, notify = { })
        repeat(10) {
            if (platform.running) return platform.now
            platform.advance(probePeriodMs)
            supervisor.probeTick()
        }
        return platform.now
    }

    private class FakePlatform : HelperRecoveryPlatform {
        var now = 0L
        var running = false
        var hung = false
        var result = HelperStartResult.STARTED
        var failStarts = 0
        var startDurationMs = 500L
        var startCalls = 0

        @Synchronized override fun nowMs(): Long = now

        @Synchronized override fun probe(): Boolean = running && !hung

        @Synchronized override fun start(): HelperStartResult {
            startCalls++
            now += startDurationMs
            val outcome = if (startCalls <= failStarts) HelperStartResult.FAILED else result
            if (outcome == HelperStartResult.STARTED) {
                running = true
                hung = false
            }
            return outcome
        }

        @Synchronized override fun isConnected(): Boolean = running

        @Synchronized fun advance(ms: Long) {
            now += ms
        }

        @Synchronized fun kill() {
            running = false
        }

        @Synchronized fun hang() {
            hung = true
        }
    }
}
