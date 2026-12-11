package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionSettings
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus
import mnstudio.apps.mnstreamx.domain.model.TranslationBackend
import mnstudio.apps.mnstreamx.domain.model.CaptionWorkerFailure
import mnstudio.apps.mnstreamx.domain.repository.CaptionDevice
import mnstudio.apps.mnstreamx.domain.repository.CaptionModels
import mnstudio.apps.mnstreamx.domain.repository.CaptionTranslatorFactory
import mnstudio.apps.mnstreamx.domain.repository.SpeechEngineFactory
import org.junit.Assert.*
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ContinuousCaptionPipelineTest {
    private val input = object : CaptionAudioInput {
        override val positionUs = 0L
        override fun open(): CaptionFeed = error("the selected runner owns audio")
    }
    @Test fun absentPcmIsReportedAsAnAudioInputStopInsteadOfASlowRecognizer() = runTest {
        val storage = CaptionStorageCoordinator()
        val runner = object : ContinuousCaptionRunner {
            override fun enabled(settings: CaptionSettings) = true
            override suspend fun run(input: CaptionAudioInput, publish: (CaptionPipelineState) -> Unit) {
                throw CaptionAudioWaitException(12000)
            }
        }
        val pipeline = CaptionPipeline(backgroundScope, StandardTestDispatcher(testScheduler),
            object : CaptionModels {
                override suspend fun prepare(progress: (Int) -> Unit): File = error("unused")
            }, SpeechEngineFactory { error("unused") }, CaptionTranslatorFactory { error("unused") },
            CaptionDevice { true }, storageCoordinator = storage, continuousRunner = runner)
        pipeline.start(input, CaptionSettings(translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
        runCurrent()
        assertEquals(CaptionStatus.POLISH_STOPPED, pipeline.uiState.value.progress.status)
        assertEquals(CaptionWorkerFailure.AUDIO_ENDED, pipeline.uiState.value.progress.workerFailure)
        assertNull(pipeline.uiState.value.progress.stage)
        assertTrue(storage.beginMaintenance()); storage.endMaintenance()
    }
    @Test fun callerStopCauseSurvivesWorkerContextAndCleanupReleasesTheStorageOwner() = runTest {
        var observed = CaptionStopOrigin.UNKNOWN
        var closed = false
        val storage = CaptionStorageCoordinator()
        val runner = object : ContinuousCaptionRunner {
            override fun enabled(settings: CaptionSettings) = true
            override suspend fun run(input: CaptionAudioInput, publish: (CaptionPipelineState) -> Unit) {
                try { awaitCancellation() }
                catch (error: CancellationException) { observed = CaptionStopOrigin.from(error); throw error }
                finally { closed = true }
            }
        }
        val pipeline = CaptionPipeline(backgroundScope, StandardTestDispatcher(testScheduler),
            object : CaptionModels {
                override suspend fun prepare(progress: (Int) -> Unit): File = error("resident runner owns loading")
            }, SpeechEngineFactory { error("unused") }, CaptionTranslatorFactory { error("unused") },
            CaptionDevice { true }, storageCoordinator = storage, continuousRunner = runner)
        val job = pipeline.start(input, CaptionSettings(translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
        runCurrent()
        pipeline.stop(CaptionStopOrigin.PLAYER_PAUSED)
        job.join()
        assertEquals(CaptionStopOrigin.PLAYER_PAUSED, observed)
        assertTrue(closed); assertTrue(storage.beginMaintenance()); storage.endMaintenance()
    }
    @Test fun explicitRouteOwnsInferenceAndReleasesTheStorageSessionAfterFailure() = runTest {
        val storage = CaptionStorageCoordinator()
        var ran = false
        val runner = object : ContinuousCaptionRunner {
            override fun enabled(settings: CaptionSettings) = true
            override suspend fun run(input: CaptionAudioInput, publish: (CaptionPipelineState) -> Unit) {
                ran = true
                throw CaptionMemoryException(CaptionResourceCheck(false))
            }
        }
        val models = object : CaptionModels {
            override suspend fun prepare(progress: (Int) -> Unit): File = error("no second model loader")
        }
        val pipeline = CaptionPipeline(backgroundScope, StandardTestDispatcher(testScheduler), models,
            SpeechEngineFactory { error("no second voice") }, CaptionTranslatorFactory { error("no second translator") },
            CaptionDevice { true }, storageCoordinator = storage, continuousRunner = runner)
        pipeline.start(input, CaptionSettings(translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
        runCurrent()
        assertTrue(ran); assertEquals(CaptionStatus.LOW_MEMORY, pipeline.uiState.value.progress.status)
        assertTrue(storage.beginMaintenance()); storage.endMaintenance()
    }
    @Test fun aDisabledTrialLeavesTheExistingModelPreparationPathInControl() = runTest {
        var prepared = false
        val models = object : CaptionModels {
            override suspend fun prepare(progress: (Int) -> Unit): File {
                prepared = true; throw CaptionStorageException(0, 100)
            }
        }
        val runner = object : ContinuousCaptionRunner {
            override fun enabled(settings: CaptionSettings) = false
            override suspend fun run(input: CaptionAudioInput, publish: (CaptionPipelineState) -> Unit) = error("disabled")
        }
        val pipeline = CaptionPipeline(backgroundScope, StandardTestDispatcher(testScheduler), models,
            SpeechEngineFactory { error("unused") }, CaptionTranslatorFactory { error("unused") }, CaptionDevice { true },
            continuousRunner = runner)
        pipeline.start(input, CaptionSettings()); runCurrent()
        assertTrue(prepared); assertEquals(CaptionStatus.LOW_STORAGE, pipeline.uiState.value.progress.status)
    }
    @Test fun serialOnlyHandoffCannotReenterAnArmedResidentTrial() = runTest {
        var prepared = false
        val handoff = object : CaptionAudioInput, ResidentValidationHandoff {
            override val positionUs = 0L
            override val allowResidentTrial = false
            override fun open(): CaptionFeed = error("not reached")
            override fun requestSerialAfterValidation() = error("must not reenter validation")
        }
        val models = object : CaptionModels {
            override suspend fun prepare(progress: (Int) -> Unit): File {
                prepared = true; throw CaptionStorageException(0, 100)
            }
        }
        val runner = object : ContinuousCaptionRunner {
            override fun enabled(settings: CaptionSettings): Boolean = error("must bypass armed gate")
            override suspend fun run(input: CaptionAudioInput, publish: (CaptionPipelineState) -> Unit) = error("must not run")
        }
        val pipeline = CaptionPipeline(backgroundScope, StandardTestDispatcher(testScheduler), models,
            SpeechEngineFactory { error("unused") }, CaptionTranslatorFactory { error("unused") }, CaptionDevice { true },
            continuousRunner = runner)
        pipeline.start(handoff, CaptionSettings(translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
        runCurrent()
        assertTrue(prepared); assertEquals(CaptionStatus.LOW_STORAGE, pipeline.uiState.value.progress.status)
    }
}
