package mnstudio.apps.mnstreamx.data.caption.root

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class RootLabProbeGateTest {
    @Test fun baselineNeverReusesEvenAtTheSameTimestamp() {
        val gate = RootLabProbeGate(0, { 0 }) {}
        repeat(3) { gate.check(false) { null } }
        assertEquals(3L, gate.stats().probes); assertEquals(0L, gate.stats().reused)
    }
    @Test fun ordinaryChecksReuseOnlyWithinTheBoundedReadAge() {
        var clock = 0L
        val gate = RootLabProbeGate(250, { clock }) {}
        gate.check(false) { null }
        for (at in listOf(0L, 100L, 250L)) { clock = at; gate.check(false) { fail("unexpected probe"); null } }
        clock = 251; gate.check(false) { null }
        assertEquals(2L, gate.stats().probes); assertEquals(3L, gate.stats().reused)
        assertEquals(250L, gate.stats().maxReuseAgeMillis)
    }
    @Test fun freshnessFromPssCanExpireBeforeTheRssReuseWindow() {
        var clock = 0L
        val gate = RootLabProbeGate(250, { clock }) {}
        gate.check(false) { 40L }
        clock = 40; gate.check(false) { fail("still within PSS age bound"); null }
        clock = 41; gate.check(false) { null }
        assertEquals(2L, gate.stats().probes)
    }
    @Test fun slowReadCannotResetTheAgeOfItsOldInputs() {
        var clock = 0L
        val gate = RootLabProbeGate(250, { clock }) {}
        gate.check(false) { clock = 300; null }
        gate.check(false) { null }
        assertEquals(2L, gate.stats().probes); assertEquals(300L, gate.stats().probeMillis)
    }
    @Test fun aClockRollbackForcesAReadInsteadOfCreatingAnUnboundedCache() {
        var clock = 100L
        val gate = RootLabProbeGate(250, { clock }) {}
        gate.check(false) { null }; clock = 99; gate.check(false) { null }
        assertEquals(2L, gate.stats().probes)
    }
    @Test fun explicitFreshRequestsCannotUseEvenAnUnexpiredSnapshot() {
        val gate = RootLabProbeGate(250, { 0 }) {}
        gate.check(false) { null }; repeat(4) { gate.check(true) { null } }
        assertEquals(5L, gate.stats().probes); assertEquals(0L, gate.stats().reused)
    }
    @Test fun stopSignalsAreCheckedOnTheFastPath() {
        val stopped = AtomicBoolean(false)
        val reason = IllegalStateException("deadline")
        val gate = RootLabProbeGate(250, { 0 }) { if (stopped.get()) throw reason }
        gate.check(false) { null }; stopped.set(true)
        assertSame(reason, assertThrows(IllegalStateException::class.java) { gate.check(false) { null } })
        assertEquals(0L, gate.stats().reused)
    }
    @Test fun aFailedProbeInvalidatesAnEarlierSuccessfulSnapshot() {
        val gate = RootLabProbeGate(250, { 0 }) {}
        gate.check(false) { null }
        val reason = IllegalArgumentException("sample unavailable")
        assertSame(reason, assertThrows(IllegalArgumentException::class.java) { gate.check(true) { throw reason } })
        gate.check(false) { null }
        assertEquals(3L, gate.stats().probes); assertEquals(1L, gate.stats().failures)
    }
    @Test fun successfulProbesCannotHideAStopPublishedDuringTheRead() {
        var stopped = false
        val gate = RootLabProbeGate(250, { 0 }) { check(!stopped) }
        assertThrows(IllegalStateException::class.java) { gate.check(false) { stopped = true; null } }
        stopped = false; gate.check(false) { null }
        assertEquals(2L, gate.stats().probes); assertEquals(0L, gate.stats().reused)
    }
    @Test fun physicalReadsAreSerializedButFreshNormalChecksNeedNotWaitForOne() {
        val clock = AtomicLong(0)
        val stopped = AtomicBoolean(false)
        val gate = RootLabProbeGate(250, clock::get) { check(!stopped.get()) }
        gate.check(true) { 500L }
        val entered = CountDownLatch(1); val release = CountDownLatch(1)
        val normalDone = CountDownLatch(1); val freshStarted = CountDownLatch(1); val freshEntered = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(3)
        try {
            clock.set(100)
            val background = pool.submit { gate.check(true) {
                entered.countDown(); check(release.await(10, TimeUnit.SECONDS)); 500L
            } }
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            val normal = pool.submit { gate.check(false) { fail("normal check should reuse"); null }; normalDone.countDown() }
            assertTrue(normalDone.await(5, TimeUnit.SECONDS)); normal.get(5, TimeUnit.SECONDS)
            stopped.set(true)
            assertThrows(IllegalStateException::class.java) { gate.check(false) { null } }
            stopped.set(false)
            val fresh = pool.submit { freshStarted.countDown(); gate.check(true) { freshEntered.countDown(); null } }
            assertTrue(freshStarted.await(5, TimeUnit.SECONDS))
            assertFalse(freshEntered.await(50, TimeUnit.MILLISECONDS))
            release.countDown()
            background.get(10, TimeUnit.SECONDS); fresh.get(10, TimeUnit.SECONDS)
            assertEquals(0L, freshEntered.count); assertEquals(1L, gate.stats().reused)
            assertEquals(3L, gate.stats().probes)
        } finally { release.countDown(); pool.shutdownNow(); assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS)) }
    }
}