package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class PolishCaptionActivationTest {
    @Test fun restoringTheAppWaitsForAnExplicitStart() {
        val gate = PolishCaptionActivation()
        assertNull(gate.request())
        assertEquals(CaptionStatus.POLISH_PAUSED, gate.paused().progress.status)
    }

    @Test fun aPlayerRebindingPreservesTheMemoryFailure() {
        val gate = PolishCaptionActivation()
        gate.arm()
        val request = requireNotNull(gate.request())
        val failure = CaptionPipelineState(CaptionProgress(CaptionStatus.LOW_MEMORY, availableMb = 180,
            requiredMb = 512, stage = CaptionStage.SPEECH, systemThresholdMb = 180))
        assertTrue(gate.complete(request, failure))
        assertNull(gate.request())
        assertSame(failure, gate.paused())
    }

    @Test fun anOldSessionCannotConsumeANewRetry() {
        val gate = PolishCaptionActivation()
        gate.arm()
        val old = requireNotNull(gate.request())
        assertTrue(gate.arm())
        val retry = requireNotNull(gate.request())
        assertNotEquals(old, retry)
        assertFalse(gate.complete(old, CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_STOPPED))))
        assertEquals(retry, gate.request())
        val failedRetry = CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_STOPPED,
            workerFailure = CaptionWorkerFailure.DISCONNECTED))
        assertTrue(gate.complete(retry, failedRetry))
        assertSame(failedRetry, gate.paused())
    }
}