package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.CaptionStage
import org.junit.Assert.*
import org.junit.Test

class CaptionThroughputTest {
    private fun window(start: Long, millis: Int = 5000) = AudioWindow(FloatArray(millis * 16), start * 1000)
    @Test fun oneWarmupDoesNotTriggerTheSustainedSlowCounter() {
        val policy = CaptionThroughput()
        assertNull(policy.assess(window(0), 7000, Long.MIN_VALUE))
        assertNull(policy.assess(window(5000), 7000, Long.MIN_VALUE))
        val failure = policy.assess(window(10000), 7000, Long.MIN_VALUE)
        assertEquals(CaptionStage.THROUGHPUT, failure?.stage)
        assertEquals(7000L, failure?.elapsedMillis); assertEquals(6000L, failure?.budgetMillis)
    }
    @Test fun shortUtterancesSeparatedBySilenceUseTheRealArrivalCadence() {
        val policy = CaptionThroughput()
        for (start in listOf(0L, 5000L, 10000L, 15000L)) {
            assertNull(policy.assess(window(start, 2000), 4000, Long.MIN_VALUE))
        }
    }
    @Test fun aSingleExcessivelyLongWarmupStillStops() {
        val failure = CaptionThroughput().assess(window(0), 10001, Long.MIN_VALUE)
        assertEquals(CaptionStage.THROUGHPUT, failure?.stage); assertEquals(10000L, failure?.budgetMillis)
    }
    @Test fun boundedDelayIsAcceptedButOverTwentySecondsOfLagIsRejected() {
        assertNull(CaptionThroughput().assess(window(0), 9000, 14000000))
        val failure = CaptionThroughput().assess(window(0), 1000, 27000000)
        assertEquals(CaptionStage.LAG, failure?.stage)
        assertEquals(22000L, failure?.elapsedMillis)
        assertEquals(20000L, failure?.budgetMillis)
    }
    @Test fun aFastWindowResetsTheSlowStreak() {
        val policy = CaptionThroughput()
        assertNull(policy.assess(window(0), 7000, Long.MIN_VALUE))
        assertNull(policy.assess(window(5000), 7000, Long.MIN_VALUE))
        assertNull(policy.assess(window(10000), 1000, Long.MIN_VALUE))
        assertNull(policy.assess(window(15000), 7000, Long.MIN_VALUE))
    }
    @Test fun throughputBackoffCannotRetryForeverAfterSuccessfulWindows() {
        val recovery = CaptionWindowRecovery()
        assertEquals(5000, recovery.windowMillis)
        assertTrue(recovery.adaptThroughput())
        assertEquals(3500, recovery.windowMillis)
        recovery.succeeded()
        assertTrue(recovery.adaptThroughput())
        assertEquals(2500, recovery.windowMillis)
        recovery.succeeded()
        assertFalse(recovery.adaptThroughput())
        assertEquals(2500, recovery.windowMillis)
    }
    @Test fun duplicateTimestampsDoNotGrantAnArtificiallyLongBudget() {
        val policy = CaptionThroughput()
        assertNull(policy.assess(window(0, 2000), 4000, Long.MIN_VALUE))
        assertNull(policy.assess(window(0, 2000), 4000, Long.MIN_VALUE))
        assertNotNull(policy.assess(window(0, 2000), 4000, Long.MIN_VALUE))
    }

    @Test fun polishDeadlinesReachTwoSecondsAndKeepListeningWithABoundedPause() {
        val recovery = CaptionWindowRecovery(3500, minimumWindowMillis = 2000,
            keepListeningOnDeadline = true)
        assertTrue(recovery.retry())
        assertEquals(2500, recovery.windowMillis)
        assertEquals(0L, recovery.retryDelayMillis)
        assertTrue(recovery.retry())
        assertEquals(2000, recovery.windowMillis)
        repeat(20) {
            assertTrue(recovery.retry())
            assertEquals(2000, recovery.windowMillis)
            assertEquals(2000L, recovery.retryDelayMillis)
        }
        assertFalse(recovery.adaptThroughput())
        recovery.succeeded()
        assertEquals(0L, recovery.retryDelayMillis)
        assertTrue(recovery.accepts(window(0, 2000)))
        assertFalse(recovery.accepts(window(0, 2500)))
    }

    @Test fun defaultRecoveryStillTerminatesAfterThreeConsecutiveDeadlines() {
        val recovery = CaptionWindowRecovery()
        assertTrue(recovery.retry())
        assertTrue(recovery.retry())
        assertFalse(recovery.retry())
        assertEquals(2500, recovery.windowMillis)
        assertEquals(0L, recovery.retryDelayMillis)
    }

    @Test fun shorterPolishWindowsStayStableAcrossSuccessfulAndSlowResults() {
        val recovery = CaptionWindowRecovery(2000, minimumWindowMillis = CaptionWindowRecovery.MIN_CAPTURE_MILLIS,
            keepListeningOnDeadline = true)
        assertTrue(recovery.adaptThroughput())
        repeat(5) {
            recovery.succeeded()
            assertEquals(1500, recovery.windowMillis)
            assertFalse(recovery.adaptThroughput())
        }
        repeat(3) { assertTrue(recovery.retry()) }
        assertEquals(2000L, recovery.retryDelayMillis)
        assertTrue(recovery.accepts(window(0, 1500)))
        assertFalse(recovery.accepts(window(0, 2000)))
    }
}