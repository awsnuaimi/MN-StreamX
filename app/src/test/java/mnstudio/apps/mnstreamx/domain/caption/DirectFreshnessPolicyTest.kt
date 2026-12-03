package mnstudio.apps.mnstreamx.domain.caption

import org.junit.Assert.*
import org.junit.Test

class DirectFreshnessPolicyTest {
    private fun window(startUs: Long) = AudioWindow(FloatArray(32_000), startUs)

    @Test fun noMeasuredOverloadPreservesQueuedSpeech() {
        val policy = DirectFreshnessPolicy()
        assertTrue(policy.freshEnough(window(0), 30_000_000))
        policy.observe(6000, 4000)
        assertFalse(policy.overloaded)
        assertTrue(policy.freshEnough(window(0), 30_000_000))
    }
    @Test fun overloadedInputStopsRefreshingAtATwoSecondNewestWindowAge() {
        val policy = DirectFreshnessPolicy()
        policy.observe(6000, 15_000)
        assertTrue(policy.overloaded)
        assertFalse(policy.freshEnough(window(0), 20_000_000))
        assertTrue(policy.freshEnough(window(16_000_000), 20_000_000))
        assertFalse(policy.freshEnough(window(16_000_000), 20_001_000))
    }
    @Test fun unknownAndBackwardClocksDoNotDiscardAudio() {
        val policy = DirectFreshnessPolicy().apply { observe(6000, 15_000) }
        assertTrue(policy.freshEnough(window(0), Long.MIN_VALUE))
        assertTrue(policy.freshEnough(window(Long.MIN_VALUE), 20_000_000))
        assertTrue(policy.freshEnough(window(20_000_000), 5_000_000))
    }
    @Test fun fastLaterCyclesCanDisableFreshnessReplacement() {
        val policy = DirectFreshnessPolicy().apply { observe(6000, 18_000) }
        repeat(10) { policy.observe(6000, 1000) }
        assertFalse(policy.overloaded)
    }
    @Test fun incompleteOrInvalidTimingDoesNotEnableThePolicy() {
        val policy = DirectFreshnessPolicy()
        for ((audio, wall) in listOf(0L to 5000L, 6000L to 0L, -1L to 100L,
            12_001L to 20_000L, 6000L to 600_001L)) policy.observe(audio, wall)
        assertFalse(policy.overloaded)
    }
    @Test fun largeDiscontinuousTimestampsCannotOverflowAgeArithmetic() {
        val policy = DirectFreshnessPolicy().apply { observe(6000, 15_000) }
        assertTrue(policy.freshEnough(window(Long.MAX_VALUE - 2_000_000), Long.MAX_VALUE))
        assertFalse(policy.freshEnough(window(Long.MAX_VALUE - 20_000_000), Long.MAX_VALUE))
    }
}