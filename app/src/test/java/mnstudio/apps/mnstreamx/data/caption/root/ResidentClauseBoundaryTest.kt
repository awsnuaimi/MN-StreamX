package mnstudio.apps.mnstreamx.data.caption.root

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.*
import mnstudio.apps.mnstreamx.domain.caption.*
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ResidentClauseBoundaryTest {
    private class Input : CaptionAudioInput {
        val channel = Channel<AudioWindow>(4)
        override var positionUs = 0L
        override fun open() = CaptionFeed(channel) { channel.cancel() }
    }
    private class Voice : RootSpeechRecognizer {
        var samples = 0L; var calls = 0; var clauses = 0; var resets = 0
        private var start = 0.0
        override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? {
            samples += pcm.size; calls++; return null
        }
        override fun boundary(): RootSpeechRecognizer.Endpoint {
            clauses++
            val end = samples / 16000.0
            return RootSpeechRecognizer.Endpoint("clause $clauses", start, end - 0.2).also { start = end }
        }
        override fun finish() = if (clauses == 0)
            RootSpeechRecognizer.Endpoint("whole long utterance", 0.0, 10.9) else RootSpeechRecognizer.Endpoint("")
        override fun reset() { resets++ }
    }
    @Test fun acousticClauseEndpointsPreventTheEightSecondStopWithoutRaisingItsLimitOrReplayingPcm() = runTest {
        suspend fun run(clauses: Boolean): Triple<Throwable?, List<String>, Voice> {
            val input = Input(); val native = Voice(); val source = mutableListOf<String>()
            val legacy = RootSpeechStream(native)
            val voice = if (clauses) ResidentSpeechVoice(native) {} else object : ContinuousCaptionScheduler.Voice {
                override fun accept(window: AudioWindow, check: () -> Unit,
                    deliver: (ContinuousCaptionScheduler.Segment) -> Unit) = legacy.accept(window, check) {
                    deliver(ContinuousCaptionScheduler.Segment(it.text, it.startUs, it.endUs))
                }
                override fun finish(deliver: (ContinuousCaptionScheduler.Segment) -> Unit) = legacy.finish {
                    deliver(ContinuousCaptionScheduler.Segment(it.text, it.startUs, it.endUs))
                }
            }
            val task = async {
                runCatching {
                    ContinuousCaptionScheduler(StandardTestDispatcher(testScheduler), { testScheduler.currentTime })
                        .run(input, voice, ContinuousCaptionScheduler.Text { text, _ ->
                            source += text; delay(100); ContinuousCaptionScheduler.Translation.Accepted("مرحبا")
                        }) {}
                }.exceptionOrNull()
            }
            runCurrent()
            // Three 3.5s spoken clauses separated by 200ms quiet; the recognizer never
            // reports a natural endpoint. Transport adds only a final 400ms quiet tail.
            repeat(23) { packet ->
                advanceTimeBy(500)
                val pcm = FloatArray(8000) { sample ->
                    val absolute = packet * 8000 + sample
                    if (absolute < 177600 && absolute % 59200 < 56000) 0.4f else 0f
                }
                input.positionUs = (packet + 1) * 500_000L
                input.channel.send(AudioWindow(pcm, packet * 500_000L)); runCurrent()
            }
            input.channel.close(); runCurrent()
            return Triple(task.await(), source, native)
        }
        val old = run(false); val current = run(true)
        val failure = old.first as CaptionDeadlineException
        assertEquals(CaptionDeadlineKind.UTTERANCE_LENGTH, failure.kind)
        assertEquals(8000L, failure.budgetMillis); assertTrue(old.second.isEmpty())
        assertNull(current.first)
        assertEquals(listOf("clause 1", "clause 2", "clause 3"), current.second)
        assertEquals(3, current.third.clauses); assertEquals(0, current.third.resets)
        assertEquals(old.third.samples, current.third.samples)
        assertEquals(old.third.calls, current.third.calls)
    }
}