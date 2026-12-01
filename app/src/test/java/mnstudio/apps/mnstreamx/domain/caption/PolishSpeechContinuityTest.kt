package mnstudio.apps.mnstreamx.domain.caption

import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class PolishSpeechContinuityTest {
    private class Session(val scope: TestScope) {
        val windows = Channel<AudioWindow>(Channel.CONFLATED)
        var limit = 5000
        var time = 0L
        var calls = 0
        var recoveries = 0
        var translations = 0
        var speechClosed = false
        var textClosed = false
        var feedClosed = false
        var failUntil = 0
        var completeAfterMillis = 100L
        var speechTexts = listOf("dzień dobry")
        val translatedTexts = mutableListOf<String>()
        val processedWindows = mutableListOf<Int>()
        private val input = object : CaptionAudioInput {
            override val positionUs = Long.MIN_VALUE
            override fun limitWindow(millis: Int) { limit = millis }
            override fun open() = CaptionFeed(windows) { feedClosed = true }
        }
        val pipeline = CaptionPipeline(scope.backgroundScope, StandardTestDispatcher(scope.testScheduler),
            object : CaptionModels {
                override suspend fun prepare(progress: (Int) -> Unit) = File("cached-polish")
            },
            SpeechEngineFactory { object : SpeechEngine {
                override suspend fun transcribe(samples: FloatArray, language: String): SpeechText {
                    calls++
                    processedWindows += samples.size / 16
                    if (calls <= failUntil) {
                        time += 10164
                        throw CaptionDeadlineException(CaptionStage.SPEECH, 10164, 10000)
                    }
                    time += completeAfterMillis
                    val text = speechTexts[(calls - 1) % speechTexts.size]
                    return SpeechText("pl", text, 0, samples.size * 1000L / 16000)
                }
                override fun recoverAfterDeadline() { recoveries++ }
                override fun cancel() = Unit
                override fun close() { speechClosed = true }
            } },
            CaptionTranslatorFactory { object : CaptionTranslator {
                override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
                override suspend fun translate(text: String): String {
                    translations++
                    translatedTexts += text
                    return "صباح الخير"
                }
                override fun cancel() = Unit
                override fun close() { textClosed = true }
            } }, CaptionDevice { true }, now = { time })

        fun start() {
            pipeline.start(input, CaptionSettings(mode = CaptionMode.GENERATED,
                translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
            scope.runCurrent()
        }
        suspend fun audio(startUs: Long) {
            windows.send(AudioWindow(FloatArray(limit * 16) { 0.2f }, startUs))
            scope.runCurrent()
        }
        fun stop() { pipeline.stop(); scope.runCurrent() }
    }

    @Test fun repeatedSpeechDeadlinesCanRecoverOnAFreshWindow() = runTest {
        val session = Session(this)
        session.failUntil = 4
        session.start()
        repeat(3) { session.audio(it * 5000000L) }
        assertEquals(CaptionStatus.ADAPTING, session.pipeline.uiState.value.progress.status)
        assertEquals(1500, session.limit)
        assertFalse(session.feedClosed)
        session.audio(15000000)
        assertEquals(3, session.calls)
        advanceTimeBy(2000)
        runCurrent()
        assertEquals(4, session.calls)
        session.audio(20000000)
        advanceTimeBy(2000)
        runCurrent()
        assertEquals(5, session.calls)
        assertEquals(4, session.recoveries)
        assertEquals(1, session.translations)
        assertEquals("صباح الخير", session.pipeline.uiState.value.cue?.text)
        assertEquals(20000000L, session.pipeline.uiState.value.cue?.startUs)
        session.stop()
        assertTrue(session.speechClosed && session.textClosed && session.feedClosed)
    }

    @Test fun theLatestQueuedWindowReplacesOlderAudioDuringThePause() = runTest {
        val session = Session(this)
        session.failUntil = 3
        session.start()
        repeat(3) { session.audio(it * 5000000L) }
        session.audio(15000000)
        session.audio(20000000)
        session.audio(25000000)
        assertEquals(3, session.calls)
        advanceTimeBy(2000)
        runCurrent()
        assertEquals(4, session.calls)
        assertEquals(25000000L, session.pipeline.uiState.value.cue?.startUs)
        session.stop()
    }

    @Test fun stoppingDuringTheDeadlinePauseClosesEnginesAndPreventsMoreWork() = runTest {
        val session = Session(this)
        session.failUntil = 3
        session.start()
        repeat(3) { session.audio(it * 5000000L) }
        session.stop()
        session.audio(15000000)
        advanceTimeBy(5000)
        runCurrent()
        assertEquals(3, session.calls)
        assertEquals(0, session.translations)
        assertEquals(CaptionStatus.OFF, session.pipeline.uiState.value.progress.status)
        assertTrue(session.speechClosed && session.textClosed && session.feedClosed)
    }

    @Test fun aCompletedLateWindowIsTranslatedWhileThroughputAdapts() = runTest {
        val session = Session(this)
        session.completeAfterMillis = 10164
        session.start()
        session.audio(0)
        assertEquals(1, session.translations)
        assertEquals("صباح الخير", session.pipeline.uiState.value.cue?.text)
        assertEquals(CaptionStatus.LISTENING, session.pipeline.uiState.value.progress.status)
        assertEquals(1500, session.limit)
        assertEquals(10164L, session.pipeline.uiState.value.timing?.speechMillis)
        val cue = session.pipeline.uiState.value.cue
        assertEquals("", CaptionPresentation.visible(cue, Long.MIN_VALUE, session.time + 7000))
        assertEquals(CaptionStatus.LISTENING, session.pipeline.uiState.value.progress.status)
        session.stop()
    }

    @Test fun expensiveSuccessfulSpeechKeepsTheShorterWindowWithoutCyclingRecoveryMessages() = runTest {
        val session = Session(this)
        session.completeAfterMillis = 5000
        // Distinct utterances force real translation calls despite the exact-match cache.
        session.speechTexts = listOf("dzień dobry", "jak się masz", "do zobaczenia",
            "bardzo dziękuję", "miłego wieczoru")
        session.start()
        repeat(5) {
            session.audio(it * 10000000L)
            assertEquals(1500, session.limit)
            assertEquals(CaptionStatus.LISTENING, session.pipeline.uiState.value.progress.status)
            assertEquals("صباح الخير", session.pipeline.uiState.value.cue?.text)
            assertEquals(it * 10000000L, session.pipeline.uiState.value.cue?.startUs)
        }
        assertEquals(listOf(2000, 1500, 1500, 1500, 1500), session.processedWindows)
        assertEquals(5, session.calls)
        assertEquals(5, session.translations)
        assertEquals(session.speechTexts, session.translatedTexts)
        session.stop()
    }

    @Test fun fastSpeechKeepsTheInitialWindowForMoreContext() = runTest {
        val session = Session(this)
        session.start()
        repeat(3) { session.audio(it * 3000000L) }
        assertEquals(listOf(2000, 2000, 2000), session.processedWindows)
        assertEquals(2000, session.limit)
        session.stop()
    }
}