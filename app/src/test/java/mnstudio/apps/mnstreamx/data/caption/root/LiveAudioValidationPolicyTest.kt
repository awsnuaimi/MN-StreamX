package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.*
import org.junit.Test

class LiveAudioValidationPolicyTest {
    private val policy = LiveAudioValidationPolicy
    private val fast = LiveAudioValidationPolicy.Endurance(300000, 4800000, 50, 50, 50, 50, 0, 0,
        341992, 343216, .45186, 371933184, 0, true, true, 0, 0, 1, 1, 2, null, null)
    private val paced = fast.copy(accepted = 49, rejected = 1, peakRss = 325872, hwm = 328860,
        rtf = 1.01433, minAvailable = 336134144, p95MediaAgeMs = 3921, p95InputLagMs = 173)

    @Test fun currentMeasurementsPassOnlyTrialNotProduction() {
        assertTrue(policy.qualifies(fast, false)); assertTrue(policy.qualifies(paced, true))
        assertTrue(fast.hwm > 320 * 1024); assertTrue(paced.hwm > 320 * 1024)
    }
    @Test fun enforceFullPcmAndOwnerClosure() {
        for (row in listOf(fast.copy(samples = 4799999), fast.copy(inputComplete = false),
            fast.copy(ownersClosed = false), fast.copy(missingUs = 1), fast.copy(discontinuities = 1),
            fast.copy(modelLoads = 2), fast.copy(audioMs = 299999))) assertFalse(policy.qualifies(row, false))
    }
    @Test fun enforceQueueAndAccounting() {
        for (row in listOf(fast.copy(drops = 1), fast.copy(offered = 49), fast.copy(completed = 49),
            fast.copy(attempts = 49), fast.copy(queueCapacity = 3), fast.copy(queuePeak = 3),
            fast.copy(accepted = 47, rejected = 3), fast.copy(accepted = 49, rejected = 0)))
            assertFalse(policy.qualifies(row, false))
    }
    @Test fun hardRssHwmAndSystemLimitsRemain() {
        assertFalse(policy.qualifies(fast.copy(hwm = 393217), false))
        assertFalse(policy.qualifies(fast.copy(peakRss = 343217), false))
        assertFalse(policy.qualifies(fast.copy(minAvailable = 96 * 1024 * 1024L), false))
        assertFalse(policy.qualifies(fast.copy(probeFailures = 1), false))
        assertEquals(72L, policy.MT_RESERVE_MIB + 16)
    }
    @Test fun pacedAndFastHaveDifferentSpeedCriteria() {
        for (rtf in listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.0, .8001))
            assertFalse(policy.qualifies(fast.copy(rtf = rtf), false))
        assertFalse(policy.qualifies(paced.copy(rtf = 1.1001), true))
        assertFalse(policy.qualifies(paced.copy(p95MediaAgeMs = null), true))
        assertFalse(policy.qualifies(paced.copy(p95MediaAgeMs = 4001), true))
        assertFalse(policy.qualifies(paced.copy(p95InputLagMs = 2501), true))
        assertFalse(policy.qualifies(paced, false))
    }
    @Test fun armingIsBoundedAndClockRollbackFailsClosed() {
        val at = 1000000L
        assertTrue(policy.validArm(at, at)); assertTrue(policy.validArm(at, at + 599999))
        assertFalse(policy.validArm(at, at + 600000)); assertFalse(policy.validArm(at, at - 1))
        assertFalse(policy.validArm(0, 100000))
    }
    @Test fun liveMemoryGuardUsesStandardRssAndIndependentPssProjection() {
        val limits = RootLabMemoryProfile.Limits.LIVE_VALIDATION
        fun memory(rss: Long = 280000, hwm: Long = 343216, available: Long = 336134144, low: Boolean = false) =
            mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridPolicy.Memory(rss, hwm, available, 64 * 1048576L, low)
        assertEquals(393216L, limits.rssKiB)
        assertEquals(360448L, limits.pssKiB!!)
        assertNull(RootLabMemoryProfile.refusal(limits, memory(), 244000, policy.MT_RESERVE_MIB, true))
        assertEquals("projected-rss", RootLabMemoryProfile.refusal(limits, memory(rss = 320000), 244000, policy.MT_RESERVE_MIB, true))
        assertEquals("projected-pss", RootLabMemoryProfile.refusal(limits, memory(), 300000, policy.MT_RESERVE_MIB, true))
        assertEquals("rss-limit", RootLabMemoryProfile.refusal(limits, memory(hwm = 393217), 244000))
        assertEquals("system-memory", RootLabMemoryProfile.refusal(limits, memory(low = true), 244000))
        assertEquals("invalid-memory", RootLabMemoryProfile.refusal(limits, memory(), null))
    }
}
