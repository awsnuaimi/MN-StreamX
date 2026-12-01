package mnstudio.apps.mnstreamx.domain.caption

import java.io.*
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PolishWorkerSafetyTest {
    @Test fun workerAndPlaybackCannotModifyTheSameModels() {
        val guard = File.createTempFile("caption-session", ".lock")
        val host = CaptionStorageCoordinator(guard)
        val worker = CaptionStorageCoordinator(guard)
        try {
            assertTrue(worker.beginSession())
            assertFalse(host.beginMaintenance())
            assertFalse(host.beginSession())
            worker.endSession()
            assertTrue(host.beginMaintenance())
            assertFalse(worker.beginSession())
            host.endMaintenance()
            assertTrue(worker.beginSession())
            worker.endSession()
        } finally { guard.delete() }
    }

    @Test fun nativeColdLoadPreservesSystemThreshold() {
        val mib = CaptionResourcePolicy.MIB
        fun check(available: Long) = CaptionResourcePolicy.memory(CaptionResourcePolicy.POLISH_VOSK_COLD,
            available * mib, 180 * mib, systemLowMemory = false, reserveSystemHeadroom = true)
        assertFalse(check(396).allowed)
        assertEquals(396L, check(396).requiredMb)
        assertTrue(check(397).allowed)
    }

    @Test fun cueTimingAndMemoryDetailsSurviveTransport() {
        val state = CaptionPipelineState(CaptionProgress(CaptionStatus.LOW_MEMORY, availableMb = 300,
            requiredMb = 512, stage = CaptionStage.SPEECH, systemThresholdMb = 180),
            CaptionCue("أهلًا", 100, 200, 20), 8, CaptionTiming(500, 6, 2, 0, 8))
        val bytes = ByteArrayOutputStream()
        ObjectOutputStream(bytes).use { it.writeObject(state) }
        val restored = ObjectInputStream(bytes.toByteArray().inputStream()).use { it.readObject() as CaptionPipelineState }
        assertEquals(state.progress, restored.progress)
        assertEquals(state.cue, restored.cue)
        assertEquals(state.timing, restored.timing)
        assertEquals(state.processingMillis, restored.processingMillis)
    }

    @Test fun televisionBudgetAllowsColdSpeechAfterEachTranslationHandoff() = runTest {
        val windows = Channel<AudioWindow>(1)
        var speechResident = false
        val sourceTexts = listOf("dzień dobry", "do zobaczenia")
        val translatedTexts = mutableListOf<String>()
        val residencyAtDecode = mutableListOf<Boolean>()
        var speechCalls = 0
        var releaseCalls = 0
        var translated = 0
        var speechClosed = false
        val device = object : CaptionDevice {
            override fun canRun(target: String) = assess(target).allowed
            override fun assess(target: String) = CaptionResourcePolicy.memory(target,
                304 * CaptionResourcePolicy.MIB, 64 * CaptionResourcePolicy.MIB,
                systemLowMemory = false, reserveSystemHeadroom = true)
        }
        val models = object : CaptionModels {
            override fun memoryStage(source: String, backend: TranslationBackend) = CaptionResourcePolicy.POLISH_VOSK_COLD
            override suspend fun prepare(progress: (Int) -> Unit) = File("vosk-pl")
        }
        val speech = SpeechEngineFactory {
            speechResident = true
            object : SpeechEngine {
                override val memoryStage get() = if (speechResident) CaptionResourcePolicy.LOCAL_WARM
                    else CaptionResourcePolicy.POLISH_VOSK_COLD
                override suspend fun transcribe(samples: FloatArray, language: String): SpeechText {
                    residencyAtDecode += speechResident
                    speechResident = true
                    return SpeechText("pl", sourceTexts[speechCalls++], 0, 2000)
                }
                override fun releaseWorkingMemory() {
                    releaseCalls++
                    speechResident = false
                }
                override fun cancel() = Unit
                override fun close() { speechResident = false; speechClosed = true }
            }
        }
        val text = CaptionTranslatorFactory { object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String {
                assertFalse(speechResident)
                translated++
                translatedTexts += text
                return "مرحبا"
            }
            override fun cancel() = Unit
            override fun close() = Unit
        } }
        val input = object : CaptionAudioInput {
            override val positionUs = Long.MIN_VALUE
            override fun open() = CaptionFeed(windows) { }
        }
        val pipeline = CaptionPipeline(backgroundScope, StandardTestDispatcher(testScheduler), models,
            speech, text, device)
        pipeline.start(input, CaptionSettings(mode = CaptionMode.GENERATED,
            translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
        runCurrent()
        repeat(2) {
            windows.send(AudioWindow(FloatArray(32000), it * 2000000L))
            runCurrent()
            assertEquals("مرحبا", pipeline.uiState.value.cue?.text)
            assertEquals(it * 2000000L, pipeline.uiState.value.cue?.startUs)
        }
        assertEquals(2, speechCalls)
        assertEquals(2, translated)
        assertEquals(sourceTexts, translatedTexts)
        assertEquals(listOf(true, false), residencyAtDecode)
        assertEquals(2, releaseCalls)
        pipeline.stop()
        runCurrent()
        assertTrue(speechClosed)
    }

    @Test fun workerTerminationCannotFallBackToLocalModelsInThePlayer() = runTest {
        var calls = 0
        val remote = object : PolishCaptionRunner {
            override fun arm() = true
            override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings, publish: (CaptionPipelineState) -> Unit) {
                calls++
                publish(CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_STOPPED)))
            }
        }
        val models = object : CaptionModels {
            override suspend fun prepare(progress: (Int) -> Unit): File = error("Local model preparation")
        }
        val pipe = CaptionPipeline(this, StandardTestDispatcher(testScheduler), models,
            SpeechEngineFactory { error("Local speech") }, CaptionTranslatorFactory { error("Local translation") },
            CaptionDevice { error("Local native admission") }, polishRunner = remote)
        val input = object : CaptionAudioInput {
            override val positionUs = 0L
            override fun open(): CaptionFeed = error("Unexpected audio subscriber")
        }
        pipe.start(input, CaptionSettings(mode = CaptionMode.GENERATED,
            translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)).join()
        assertEquals(1, calls)
        assertEquals(CaptionStatus.POLISH_STOPPED, pipe.uiState.value.progress.status)
    }
}