package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.*
import org.junit.Test

class RootLabThreadPolicyTest {
    @Test fun existingAndUnknownModesRetainTheSingleThreadDefault() {
        for (mode in listOf("prepare", "serial-control", "resident-control", "continuous-speech",
            "continuous-budgeted", "live", "", "continuous-budgeted-3t", "resident-control-2t-extra")) {
            assertEquals(mode, 1, RootLabThreadPolicy.intraOpThreads(mode))
        }
    }

    @Test fun onlyTheExplicitCandidatesRequestTwoTranslationThreads() {
        assertEquals(2, RootLabThreadPolicy.intraOpThreads(RootLabThreadPolicy.CONTROL_MODE))
        assertEquals(2, RootLabThreadPolicy.intraOpThreads(RootLabThreadPolicy.CONTINUOUS_MODE))
        assertEquals(2, RootLabThreadPolicy.intraOpThreads(RootLabProbePolicy.MODE))
        assertEquals(2, RootLabThreadPolicy.intraOpThreads(RootLabReplayPolicy.MODE))
    }

    @Test fun oldCompletedControlsRemainUsableForOldExperimentsOnly() {
        for (mode in listOf("continuous-speech", "continuous-budgeted")) {
            assertTrue(RootLabThreadPolicy.comparisonReady(mode, "resident-control", "passed", null))
            assertTrue(RootLabThreadPolicy.comparisonReady(mode, "resident-control", "passed", 1))
            assertFalse(RootLabThreadPolicy.comparisonReady(mode, "resident-control", "passed", 2))
        }
        assertFalse(RootLabThreadPolicy.comparisonReady(RootLabThreadPolicy.CONTINUOUS_MODE,
            "resident-control", "passed", 1))
    }

    @Test fun candidateRequiresItsOwnSuccessfulTwoThreadComparison() {
        val mode = RootLabThreadPolicy.CONTINUOUS_MODE
        val comparison = RootLabThreadPolicy.CONTROL_MODE
        assertEquals(comparison, RootLabThreadPolicy.requiredControl(mode))
        assertTrue(RootLabThreadPolicy.comparisonReady(mode, comparison, "passed", 2))
        for (threads in listOf(null, 0, 1, 3))
            assertFalse(RootLabThreadPolicy.comparisonReady(mode, comparison, "passed", threads))
        for (parity in listOf(null, "different", "baseline-missing"))
            assertFalse(RootLabThreadPolicy.comparisonReady(mode, comparison, parity, 2))
        assertFalse(RootLabThreadPolicy.comparisonReady(mode, null, "passed", 2))
        assertTrue(RootLabThreadPolicy.comparisonReady(RootLabProbePolicy.MODE, comparison, "passed", 2))
        assertFalse(RootLabThreadPolicy.comparisonReady(RootLabProbePolicy.MODE, comparison, "passed", 1))
    }

    @Test fun standaloneControlsAndUnknownModesCannotMasqueradeAsCombinedTrials() {
        for (mode in listOf("resident-control", RootLabThreadPolicy.CONTROL_MODE, "live", "unknown")) {
            assertNull(RootLabThreadPolicy.requiredControl(mode))
            assertFalse(RootLabThreadPolicy.comparisonReady(mode, "resident-control", "passed", 1))
        }
    }
    @Test fun newContinuousModesNeedTheirOwnResidentControlsUnderStandardLimits() {
        for ((mode, control, count) in listOf(
            Triple(RootLabThreadPolicy.STANDARD_TWO, RootLabThreadPolicy.CONTROL_MODE, 2),
            Triple(RootLabThreadPolicy.STANDARD_THREE, RootLabThreadPolicy.CONTROL_THREE, 3))) {
            assertEquals(count, RootLabThreadPolicy.intraOpThreads(mode))
            assertEquals(count, RootLabThreadPolicy.intraOpThreads(control))
            assertEquals(control, RootLabThreadPolicy.requiredControl(mode))
            assertTrue(RootLabThreadPolicy.comparisonReady(mode, control, "passed", count))
            assertFalse(RootLabThreadPolicy.comparisonReady(mode, control, "passed", 1))
            assertFalse(RootLabThreadPolicy.comparisonReady(mode, SerialSharedPolicy.MODE, "passed", count))
            assertEquals(RootLabMemoryProfile.Limits.STANDARD, RootLabMemoryProfile.forMode(mode))
            assertEquals(RootLabMemoryProfile.Limits.STANDARD, RootLabMemoryProfile.forMode(control))
            assertTrue(RootLabThreadPolicy.standardContinuous(mode))
            assertTrue(RootLabThreadPolicy.residentControl(control))
        }
    }
}
