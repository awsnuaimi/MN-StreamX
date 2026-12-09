package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.*
import org.junit.Test

class RootLabProbePolicyTest {
    @Test fun onlyTheExplicitProbeTrialChangesSamplingAndReuse() {
        for (mode in listOf("prepare", "resident-control", "resident-control-2t", "continuous-speech",
            "continuous-budgeted", "continuous-budgeted-2t", "live", "", RootLabProbePolicy.MODE + "-extra")) {
            assertEquals(0L, RootLabProbePolicy.reuseMillis(mode))
            assertEquals(500L, RootLabProbePolicy.pssInterval(mode))
        }
        assertEquals(250L, RootLabProbePolicy.reuseMillis(RootLabProbePolicy.MODE))
        assertEquals(350L, RootLabProbePolicy.pssInterval(RootLabProbePolicy.MODE))
        assertEquals(250L, RootLabProbePolicy.reuseMillis(RootLabReplayPolicy.MODE))
        assertEquals(350L, RootLabProbePolicy.pssInterval(RootLabReplayPolicy.MODE))
        assertEquals(500L, RootLabProbePolicy.PSS_MAX_AGE_MS)
    }
    @Test fun admissionsStageRecordsAndPeriodicChecksCannotReuseASnapshot() {
        assertFalse(RootLabProbePolicy.requiresFresh("speech-chunk", 0, false, false))
        assertTrue(RootLabProbePolicy.requiresFresh("periodic", 0, false, false))
        assertTrue(RootLabProbePolicy.requiresFresh("translate-utterance", 24, true, false))
        assertTrue(RootLabProbePolicy.requiresFresh("stage", 0, false, true))
        assertTrue(RootLabProbePolicy.requiresFresh("reserve", 1, false, false))
    }
    @Test fun theTrialRequiresTheExistingTwoThreadTextControlAndKeepsBothMemoryCaps() {
        assertEquals(2, RootLabThreadPolicy.intraOpThreads(RootLabProbePolicy.MODE))
        assertEquals(RootLabThreadPolicy.CONTROL_MODE, RootLabThreadPolicy.requiredControl(RootLabProbePolicy.MODE))
        assertEquals(RootLabMemoryProfile.Limits.BUDGETED, RootLabMemoryProfile.forMode(RootLabProbePolicy.MODE))
        assertEquals(458752L, RootLabMemoryProfile.forMode(RootLabProbePolicy.MODE).rssKiB)
        assertEquals(360448L, RootLabMemoryProfile.forMode(RootLabProbePolicy.MODE).pssKiB)
    }
}
