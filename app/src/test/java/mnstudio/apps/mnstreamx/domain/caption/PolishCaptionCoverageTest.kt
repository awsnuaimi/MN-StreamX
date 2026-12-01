package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class PolishCaptionCoverageTest {
    @Test fun queuedAudioSurvivesWindowReductionAndExactTranslationIsReused() = runTest {
        val windows = Channel<AudioWindow>(6)
        var speechCalls = 0
        var textCalls = 0
        var releases = 0
        val input = object : CaptionAudioInput {
            override val positionUs = Long.MIN_VALUE
            override fun open(): CaptionFeed = error("Polish must open a buffered feed")
            override fun openBuffered() = CaptionFeed(windows) { windows.cancel() }
        }
        val pipeline = CaptionPipeline(backgroundScope, StandardTestDispatcher(testScheduler),
            object : CaptionModels {
                override suspend fun prepare(progress: (Int) -> Unit) = File("model")
            }, SpeechEngineFactory { object : SpeechEngine {
                override suspend fun transcribe(samples: FloatArray, language: String): SpeechText {
                    speechCalls++
                    return SpeechText("pl", "dzień dobry", 0, samples.size * 1000L / 16000)
                }
                override fun releaseWorkingMemory() { releases++ }
                override fun cancel() = Unit
                override fun close() = Unit
            } }, CaptionTranslatorFactory { object : CaptionTranslator {
                override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
                override suspend fun translate(text: String): String {
                    textCalls++
                    return "صباح الخير"
                }
                override fun cancel() = Unit
                override fun close() = Unit
            } }, CaptionDevice { true })
        pipeline.start(input, CaptionSettings(mode = CaptionMode.GENERATED,
            translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
        runCurrent()
        windows.send(AudioWindow(FloatArray(32000), 0)); runCurrent()
        windows.send(AudioWindow(FloatArray(80000), 2000000)); runCurrent()
        assertEquals(2, speechCalls)
        assertEquals(1, textCalls)
        assertEquals(1, releases)
        assertEquals(2000000L, pipeline.uiState.value.cue?.startUs)
        pipeline.stop(); runCurrent()
    }

    @Test fun translationCooldownKeepsWaitingSpeechInsteadOfConsumingIt() = runTest {
        val windows = Channel<AudioWindow>(6)
        var speechCalls = 0
        var textCalls = 0
        val input = object : CaptionAudioInput {
            override val positionUs = Long.MIN_VALUE
            override fun open() = CaptionFeed(windows) { windows.cancel() }
        }
        val pipeline = CaptionPipeline(backgroundScope, StandardTestDispatcher(testScheduler),
            object : CaptionModels {
                override suspend fun prepare(progress: (Int) -> Unit) = File("model")
            }, SpeechEngineFactory { object : SpeechEngine {
                override suspend fun transcribe(samples: FloatArray, language: String): SpeechText {
                    speechCalls++
                    return SpeechText("pl", "dzień dobry", 0, 1500)
                }
                override fun cancel() = Unit
                override fun close() = Unit
            } }, CaptionTranslatorFactory { object : CaptionTranslator {
                override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
                override suspend fun translate(text: String): String {
                    if (++textCalls == 1) throw CaptionDeadlineException(CaptionStage.TRANSLATION, 8000, 8000)
                    return "صباح الخير"
                }
                override fun cancel() = Unit
                override fun close() = Unit
            } }, CaptionDevice { true }, now = { testScheduler.currentTime })
        pipeline.start(input, CaptionSettings(mode = CaptionMode.GENERATED,
            translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
        runCurrent()
        windows.send(AudioWindow(FloatArray(24000), 0)); runCurrent()
        assertEquals(CaptionStatus.TRANSLATION_DELAYED, pipeline.uiState.value.progress.status)
        windows.send(AudioWindow(FloatArray(24000), 1500000)); runCurrent()
        assertEquals(1, speechCalls)
        advanceTimeBy(2000); runCurrent()
        assertEquals(2, speechCalls)
        assertEquals(2, textCalls)
        assertEquals(1500000L, pipeline.uiState.value.cue?.startUs)
        pipeline.stop(); runCurrent()
    }
    @Test fun queuedSpeechUsesOneColdHandoffForAContiguousBatch() = runTest {
        val windows = Channel<AudioWindow>(6)
        val sizes = mutableListOf<Int>()
        var speechResident = false
        var releases = 0
        var translations = 0
        val input = object : CaptionAudioInput {
            override val positionUs = Long.MIN_VALUE
            override fun open() = CaptionFeed(windows) { windows.cancel() }
        }
        val pipeline = CaptionPipeline(backgroundScope, StandardTestDispatcher(testScheduler),
            object : CaptionModels {
                override suspend fun prepare(progress: (Int) -> Unit) = File("model")
            }, SpeechEngineFactory { object : SpeechEngine {
                override suspend fun transcribe(samples: FloatArray, language: String): SpeechText {
                    speechResident = true
                    sizes += samples.size
                    return SpeechText("pl", if (sizes.size == 1) "dzień dobry" else "do zobaczenia",
                        0, samples.size * 1000L / 16000)
                }
                override fun releaseWorkingMemory() { speechResident = false; releases++ }
                override fun cancel() = Unit
                override fun close() { speechResident = false }
            } }, CaptionTranslatorFactory { object : CaptionTranslator {
                override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
                override suspend fun translate(text: String): String {
                    assertFalse(speechResident)
                    if (++translations == 1) delay(4000)
                    return if (translations == 1) "صباح الخير" else "إلى اللقاء"
                }
                override fun cancel() = Unit
                override fun close() = Unit
            } }, CaptionDevice { true }, now = { testScheduler.currentTime })
        pipeline.start(input, CaptionSettings(mode = CaptionMode.GENERATED,
            translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
        runCurrent()
        windows.send(AudioWindow(FloatArray(32000), 0)); runCurrent()
        repeat(3) { windows.send(AudioWindow(FloatArray(24000), 2_000_000L + it * 1_500_000L)) }
        assertEquals(1, translations)
        advanceTimeBy(4000); runCurrent()
        assertEquals(listOf(32000, 72000), sizes)
        assertEquals(2, translations)
        assertEquals(2, releases)
        assertEquals("إلى اللقاء", pipeline.uiState.value.cue?.text)
        assertEquals(2_000_000L, pipeline.uiState.value.cue?.startUs)
        assertEquals(6_500_000L, pipeline.uiState.value.cue?.endUs)
        pipeline.stop(); runCurrent()
    }
}