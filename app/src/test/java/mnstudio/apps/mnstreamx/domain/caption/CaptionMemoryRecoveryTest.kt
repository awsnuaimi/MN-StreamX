package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import mnstudio.apps.mnstreamx.domain.model.CaptionMemoryOrigin
import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionStage
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CaptionMemoryRecoveryTest {
    private val translation = CaptionProgress(CaptionStatus.LOW_MEMORY, availableMb = 333,
        requiredMb = 352, stage = CaptionStage.TRANSLATION, memoryOrigin = CaptionMemoryOrigin.WORKING_SET)
    private fun speech(free: Long, allowed: Boolean = true, required: Long = 280, low: Boolean = false) =
        CaptionResourceCheck(allowed, availableMb = free, requiredMb = required,
            stage = CaptionStage.SPEECH, systemLowMemory = low, systemThresholdMb = 64)

    @Test fun freeRamThatOnlyAdmitsSpeechNeverResumesARefusedTextStage() = runTest {
        var probes = 0
        val result = CaptionMemoryRecovery(assess = { probes++; speech(333) }).await(translation)
        assertFalse(result.ready); assertEquals(10, probes)
        assertEquals(30_000L, testScheduler.currentTime)
        assertEquals(352L, result.progress.requiredMb)
        assertEquals(333L, result.progress.availableMb)
        assertEquals(CaptionStage.TRANSLATION, result.progress.stage)
    }
    @Test fun onlyTwoConsecutiveSamplesAboveTheActualRefusedBudgetResume() = runTest {
        val values = ArrayDeque(listOf(338L, 353L, 352L, 360L, 361L))
        val result = CaptionMemoryRecovery(assess = { speech(values.removeFirst()) }).await(translation)
        assertTrue(result.ready); assertTrue(values.isEmpty())
        assertEquals(15_000L, testScheduler.currentTime)
        assertEquals(361L, result.progress.availableMb)
        assertEquals(352L, result.progress.requiredMb)
    }
    @Test fun aLargerCurrentAdmissionRequirementIsAlsoEnforced() = runTest {
        val result = CaptionMemoryRecovery(assess = { speech(400, required = 420) }).await(translation)
        assertFalse(result.ready); assertEquals(420L, result.progress.requiredMb)
        assertEquals(CaptionStage.SPEECH, result.progress.stage)
    }
    @Test fun systemPressureAndMissingFreeRamCannotBeTreatedAsRecovery() = runTest {
        val low = CaptionMemoryRecovery(assess = { speech(600, low = true) }).await(translation)
        assertFalse(low.ready); assertEquals(CaptionStatus.MEMORY_PRESSURE, low.progress.status)
        val unknown = CaptionMemoryRecovery(assess = { speech(600).copy(availableMb = null) }).await(translation)
        assertFalse(unknown.ready)
    }
    @Test fun speechAdmissionMustRemainHealthyEvenWhenTheTextBudgetFits() = runTest {
        val result = CaptionMemoryRecovery(assess = { speech(600, allowed = false) }).await(translation)
        assertFalse(result.ready)
    }
    @Test fun anRssOrPssRefusalCannotBeReplacedWithAFreeRamOnlyRestart() = runTest {
        var probes = 0
        val original = translation.copy(requiredMb = null)
        val result = CaptionMemoryRecovery(assess = { probes++; speech(600) }).await(original)
        assertFalse(result.ready); assertSame(original, result.progress)
        assertEquals(0, probes); assertEquals(0L, testScheduler.currentTime)
    }
    @Test fun cancellationDuringTheWaitDoesNotStartAnotherProbe() = runTest {
        var probes = 0
        val task = launch { CaptionMemoryRecovery(assess = { probes++; speech(333) }).await(translation) }
        runCurrent(); advanceTimeBy(3_001); runCurrent()
        task.cancelAndJoin(); advanceUntilIdle()
        assertEquals(1, probes)
    }
}