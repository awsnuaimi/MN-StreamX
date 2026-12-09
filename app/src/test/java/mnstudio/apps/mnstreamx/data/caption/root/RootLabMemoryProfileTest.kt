package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridPolicy
import org.junit.Assert.*
import org.junit.Test

class RootLabMemoryProfileTest {
    private val standard = RootLabMemoryProfile.Limits.STANDARD
    private val budgeted = RootLabMemoryProfile.Limits.BUDGETED
    private fun memory(rss: Long = 374612, hwm: Long = rss, available: Long = 535293952,
        low: Boolean = false) = DirectHybridPolicy.Memory(rss, hwm, available, 64 * 1048576L, low)

    @Test fun onlyTheExplicitCombinedBudgetTrialsGetTheBudgetedLimits() {
        assertEquals(budgeted, RootLabMemoryProfile.forMode("continuous-budgeted"))
        assertEquals(budgeted, RootLabMemoryProfile.forMode(RootLabThreadPolicy.CONTINUOUS_MODE))
        assertEquals(budgeted, RootLabMemoryProfile.forMode(RootLabProbePolicy.MODE))
        assertEquals(budgeted, RootLabMemoryProfile.forMode(RootLabReplayPolicy.MODE))
        for (mode in listOf("prepare", "serial-control", "resident-control", "continuous-speech", "live", "",
            "continuous-budgeted-live", RootLabThreadPolicy.CONTROL_MODE, "continuous-budgeted-3t"))
            assertEquals(standard, RootLabMemoryProfile.forMode(mode))
        assertEquals(393216L, standard.rssKiB)
        assertNull(standard.pssKiB)
        assertEquals(458752L, budgeted.rssKiB)
        assertEquals(360448L, budgeted.pssKiB)
    }
    @Test fun reportedCheckpointStillFailsTheOriginalProfile() {
        assertEquals("projected-rss", RootLabMemoryProfile.refusal(standard, memory(hwm = 376252), 276496, 24, true))
    }
    @Test fun reportedCheckpointCanAdmitOnlyTheMeasuredBudgetedTrial() {
        assertNull(RootLabMemoryProfile.refusal(budgeted, memory(hwm = 376252), 276496, 24, true))
    }
    @Test fun rssCurrentAndNativeHighWaterCapsRemainHardLimits() {
        assertEquals("rss-limit", RootLabMemoryProfile.refusal(budgeted, memory(rss = 458753), 100000))
        assertEquals("rss-limit", RootLabMemoryProfile.refusal(budgeted, memory(hwm = 458753), 100000))
    }
    @Test fun pssMustBeMeasuredAndWithinItsIndependentLimit() {
        assertEquals("invalid-memory", RootLabMemoryProfile.refusal(budgeted, memory(), null))
        assertEquals("invalid-memory", RootLabMemoryProfile.refusal(budgeted, memory(), 0))
        assertEquals("pss-limit", RootLabMemoryProfile.refusal(budgeted, memory(), 360449))
        assertNull(RootLabMemoryProfile.refusal(budgeted, memory(), 360448))
    }
    @Test fun projectionReservesFortyMibForBothCounters() {
        val lower = memory(rss = 320000)
        assertNull(RootLabMemoryProfile.refusal(budgeted, lower, 319488, 24, true))
        assertEquals("projected-pss", RootLabMemoryProfile.refusal(budgeted, lower, 319489, 24, true))
        assertNull(RootLabMemoryProfile.refusal(budgeted, memory(rss = 417792), 200000, 24, true))
        assertEquals("projected-rss", RootLabMemoryProfile.refusal(budgeted, memory(rss = 417793), 200000, 24, true))
    }
    @Test fun androidSystemPressureCannotBeOverriddenByEitherBudget() {
        assertEquals("system-memory", RootLabMemoryProfile.refusal(budgeted, memory(low = true), 100000))
        assertEquals("system-memory", RootLabMemoryProfile.refusal(budgeted, memory(available = 120 * 1048576L), 100000, 24))
    }
    @Test fun missingOrInconsistentRssStillFails() {
        assertEquals("invalid-memory", RootLabMemoryProfile.refusal(budgeted, memory(rss = 0), 100000))
        assertEquals("invalid-memory", RootLabMemoryProfile.refusal(budgeted, memory(hwm = 1), 100000))
    }
}
