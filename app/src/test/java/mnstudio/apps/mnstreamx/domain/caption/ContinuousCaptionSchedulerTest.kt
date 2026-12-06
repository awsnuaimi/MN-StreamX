package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import mnstudio.apps.mnstreamx.domain.model.CaptionStage
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ContinuousCaptionSchedulerTest {
    private class Input : CaptionAudioInput {
        val channel = Channel<AudioWindow>(8)
        override var positionUs = Long.MIN_VALUE
        var closed = false
        var continuous = false
        override fun open() = CaptionFeed(channel) { closed = true; channel.cancel() }
        override fun openContinuous(): CaptionFeed { continuous = true; return open() }
    }
    private fun window(start: Long = 0) = AudioWindow(FloatArray(32000), start)
    private val voice = object : ContinuousCaptionScheduler.Voice {
        override fun accept(window: AudioWindow, check: () -> Unit,
            deliver: (ContinuousCaptionScheduler.Segment) -> Unit) {
            check()
            deliver(ContinuousCaptionScheduler.Segment("phrase", window.startUs, window.startUs + 1_000_000))
        }
        override fun finish(deliver: (ContinuousCaptionScheduler.Segment) -> Unit) = Unit
    }
    private fun accepted() = ContinuousCaptionScheduler.Translation.Accepted("مرحبا")

    @Test fun theContinuousSchedulerRequestsQuietPcmInsteadOfBatchSilenceMarkers() = runTest {
        val input = Input(); input.channel.send(window()); input.channel.close()
        ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
            .run(input, voice, ContinuousCaptionScheduler.Text { _, _ -> accepted() }) {}
        assertTrue(input.continuous); assertTrue(input.closed)
    }

    @Test fun resultPublishesWhileMoreAudioIsStillExpectedWithoutAReadingSlotDelay() = runTest {
        val input = Input(); val seen = mutableListOf<CaptionPipelineState>()
        val task = launch {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
                .run(input, voice, ContinuousCaptionScheduler.Text { _, check -> delay(1000); check(); accepted() }, seen::add)
        }
        input.channel.send(window()); runCurrent()
        advanceTimeBy(1000); runCurrent()
        assertEquals("مرحبا", seen.last().cue?.text)
        assertEquals(1000L, seen.last().cue?.producedAtMillis)
        assertFalse(task.isCompleted)
        task.cancel(); task.join(); assertTrue(input.closed)
    }
    @Test fun aRejectedUtteranceDoesNotStopTheNextOneOrBecomeAVisibleCue() = runTest {
        val input = Input(); val seen = mutableListOf<CaptionPipelineState>()
        val measurements = mutableListOf<String>(); var calls = 0
        input.channel.send(window()); input.channel.send(window(2_000_000)); input.channel.close()
        ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime },
            { stage, _, detail -> measurements += "$stage:$detail" }).run(input, voice,
            ContinuousCaptionScheduler.Text { _, _ -> if (++calls == 1)
                ContinuousCaptionScheduler.Translation.Rejected("repetition") else accepted() }, seen::add)
        assertEquals(1, seen.count { it.cue != null })
        assertTrue(measurements.last { it.startsWith("RESIDENT_CUES_TOTAL:") }
            .contains("attempts=2,accepted=1,rejected=1,queue_drop=0"))
    }
    @Test fun seekInvalidatesAnInFlightTranslationAndQueuedOldSpeech() = runTest {
        val input = Input(); val seen = mutableListOf<CaptionPipelineState>(); val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>(); var calls = 0
        val task = launch {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime }).run(input,
                voice, ContinuousCaptionScheduler.Text { _, _ ->
                    if (++calls == 1) { entered.complete(Unit); release.await() }; accepted()
                }, seen::add)
        }
        input.channel.send(window()); entered.await()
        input.channel.send(window(2_000_000)); runCurrent()
        input.channel.send(window(100_000_000)); runCurrent()
        release.complete(Unit); runCurrent()
        assertEquals(listOf(100_000_000L), seen.mapNotNull { it.cue?.startUs })
        task.cancel(); task.join()
    }
    @Test fun overloadStopsInsteadOfReplacingQueuedDialogue() = runTest {
        val input = Input(); input.channel.send(window()); input.channel.close()
        val many = object : ContinuousCaptionScheduler.Voice {
            override fun accept(window: AudioWindow, check: () -> Unit,
                deliver: (ContinuousCaptionScheduler.Segment) -> Unit) {
                repeat(4) { deliver(ContinuousCaptionScheduler.Segment("phrase", it * 1000L, it * 1000L + 1000)) }
            }
            override fun finish(deliver: (ContinuousCaptionScheduler.Segment) -> Unit) = Unit
        }
        val failure = runCatching {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
                .run(input, many, ContinuousCaptionScheduler.Text { _, _ -> accepted() }) {}
        }.exceptionOrNull()
        assertEquals(CaptionStage.THROUGHPUT, (failure as CaptionDeadlineException).stage)
        assertEquals(CaptionDeadlineKind.QUEUE_DEPTH, failure.kind)
        assertTrue(input.closed)
    }
    @Test fun outdatedDialogueIsNeverPublished() = runTest {
        val input = Input(); input.positionUs = 10_000_000
        input.channel.send(window()); input.channel.close(); var cues = 0
        val failure = runCatching {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
                .run(input, voice, ContinuousCaptionScheduler.Text { _, _ -> accepted() }) { if (it.cue != null) cues++ }
        }.exceptionOrNull()
        assertEquals(CaptionStage.LAG, (failure as CaptionDeadlineException).stage)
        assertEquals(CaptionDeadlineKind.MEDIA_AGE, failure.kind)
        assertEquals(0, cues)
    }
    @Test fun translationDeadlineIsCheckedAfterTheLastNativeCallToo() = runTest {
        val input = Input(); input.channel.send(window()); input.channel.close()
        val failure = runCatching {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
                .run(input, voice, ContinuousCaptionScheduler.Text { _, _ -> delay(12001); accepted() }) {}
        }.exceptionOrNull()
        assertEquals(CaptionStage.TRANSLATION, (failure as CaptionDeadlineException).stage)
        assertEquals(CaptionDeadlineKind.COMPUTE, failure.kind)
    }
    @Test fun aLongEndpointHasItsOwnCauseEvenWithInstantRecognitionAndTranslation() = runTest {
        val input = Input(); input.channel.send(window(8_000_000)); input.channel.close()
        val long = object : ContinuousCaptionScheduler.Voice {
            override fun accept(window: AudioWindow, check: () -> Unit,
                deliver: (ContinuousCaptionScheduler.Segment) -> Unit) {
                deliver(ContinuousCaptionScheduler.Segment("long phrase", 0, 9_000_000))
            }
            override fun finish(deliver: (ContinuousCaptionScheduler.Segment) -> Unit) = Unit
        }
        val failure = runCatching {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
                .run(input, long, ContinuousCaptionScheduler.Text { _, _ -> accepted() }) {}
        }.exceptionOrNull() as CaptionDeadlineException
        assertEquals(CaptionDeadlineKind.UTTERANCE_LENGTH, failure.kind)
        assertEquals(9000L, failure.elapsedMillis); assertEquals(8000L, failure.budgetMillis)
    }
    @Test fun queueAndTranslationWaitIsDistinctFromUnknownMediaPosition() = runTest {
        val input = Input(); input.channel.send(window()); input.channel.close()
        var measured = ContinuousCaptionScheduler.Metrics(0, 0, 0, 0, 0, 0, 0, 0, 0)
        val failure = runCatching {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime },
                snapshot = { measured = it })
                .run(input, voice, ContinuousCaptionScheduler.Text { _, _ -> delay(4001); accepted() }) {}
        }.exceptionOrNull() as CaptionDeadlineException
        assertEquals(CaptionDeadlineKind.QUEUE_WAIT, failure.kind)
        assertEquals(4001L, failure.elapsedMillis); assertEquals(4000L, failure.budgetMillis)
        assertEquals(4001L, measured.textMs)
    }
    @Test fun cancellationJoinsTextCleanupBeforeReturningToTheNativeOwners() = runTest {
        val input = Input(); val entered = CompletableDeferred<Unit>(); var cleaned = false
        val task = async {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
                .run(input, voice, ContinuousCaptionScheduler.Text { _, _ ->
                    try { entered.complete(Unit); delay(100000); accepted() } finally { cleaned = true }
                }) {}
        }
        input.channel.send(window()); entered.await()
        task.cancel(); task.join()
        assertTrue(cleaned); assertTrue(input.closed)
    }
    @Test fun audioIdleHasABoundedNativeLifetime() = runTest {
        val input = Input()
        val failure = runCatching {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
                .run(input, voice, ContinuousCaptionScheduler.Text { _, _ -> accepted() }) {}
        }.exceptionOrNull()
        assertEquals(12000L, (failure as CaptionAudioWaitException).waitMillis)
        assertTrue(input.closed)
    }
    @Test fun aGapAfterRealAudioIsInputInactivityAndDoesNotBecomeAComputeDeadline() = runTest {
        val input = Input(); var receivedAudio = 0L; var attempts = 0L
        input.channel.send(window())
        val failure = runCatching {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime },
                snapshot = { receivedAudio = it.audioMs; attempts = it.attempts })
                .run(input, voice, ContinuousCaptionScheduler.Text { _, _ -> accepted() }) {}
        }.exceptionOrNull()
        assertTrue(failure is CaptionAudioWaitException)
        assertEquals(2000L, receivedAudio); assertEquals(1L, attempts); assertTrue(input.closed)
    }
    @Test fun slowRecognitionStillUsesItsUnchangedComputeBudget() = runTest {
        val input = Input(); input.channel.send(window()); var time = 0L
        val slow = object : ContinuousCaptionScheduler.Voice {
            override fun accept(window: AudioWindow, check: () -> Unit,
                deliver: (ContinuousCaptionScheduler.Segment) -> Unit) { time = 8001; check() }
            override fun finish(deliver: (ContinuousCaptionScheduler.Segment) -> Unit) = Unit
        }
        val failure = runCatching {
            ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { time })
                .run(input, slow, ContinuousCaptionScheduler.Text { _, _ -> accepted() }) {}
        }.exceptionOrNull() as CaptionDeadlineException
        assertEquals(CaptionStage.SPEECH, failure.stage); assertEquals(8000L, failure.budgetMillis)
        assertTrue(input.closed)
    }
    @Test fun blockingNativeWorkIsJoinedBeforeTheCallerCanReleaseItsOwners() = runBlocking {
        val input = Input(); val entered = CompletableDeferred<Unit>()
        val closed = java.util.concurrent.atomic.AtomicBoolean()
        java.util.concurrent.Executors.newSingleThreadExecutor().asCoroutineDispatcher().use { dispatcher ->
            val task = launch(Dispatchers.Default) {
                ContinuousCaptionScheduler(dispatcher, { System.nanoTime() / 1000000 }).run(input, voice,
                    ContinuousCaptionScheduler.Text { _, check ->
                        try {
                            entered.complete(Unit)
                            while (true) { Thread.sleep(5); check() }
                            @Suppress("UNREACHABLE_CODE") accepted()
                        } finally { closed.set(true) }
                    }) {}
            }
            input.channel.send(window())
            withTimeout(3000) { entered.await(); task.cancelAndJoin() }
            assertTrue(closed.get()); assertTrue(input.closed)
        }
    }
}