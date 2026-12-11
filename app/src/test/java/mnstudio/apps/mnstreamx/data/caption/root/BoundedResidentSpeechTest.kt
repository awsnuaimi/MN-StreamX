package mnstudio.apps.mnstreamx.data.caption.root

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import mnstudio.apps.mnstreamx.domain.caption.CaptionAudioInput
import mnstudio.apps.mnstreamx.domain.caption.CaptionFeed
import mnstudio.apps.mnstreamx.domain.caption.CaptionDeadlineException
import mnstudio.apps.mnstreamx.domain.caption.CaptionDeadlineKind
import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import mnstudio.apps.mnstreamx.domain.caption.ContinuousCaptionScheduler
import org.junit.Assert.*
import org.junit.Test

class BoundedResidentSpeechTest {
    private class Voice : RootSpeechRecognizer {
        var samples = 0L; var sinceCut = 0L; var forced = 0; var natural = 0
        var resets = 0; var finishes = 0; var acoustic = 0
        var naturalAt = -1L; var allowAcoustic = false; var empty = false; var stale = false
        val observed = mutableListOf<Short>()
        private fun result(text: String): RootSpeechRecognizer.Endpoint {
            val start = (samples - sinceCut) / 16000.0
            val end = samples / 16000.0
            sinceCut = 0
            return RootSpeechRecognizer.Endpoint(if (empty) "" else text,
                if (stale) 0.0 else start, if (stale) 0.1 else end)
        }
        override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? {
            observed.addAll(pcm.toList()); samples += pcm.size; sinceCut += pcm.size
            return if (samples == naturalAt) { natural++; result("natural") } else null
        }
        override fun boundary(): RootSpeechRecognizer.Endpoint? = if (allowAcoustic) {
            acoustic++; result("acoustic $acoustic")
        } else null
        override fun forceBoundary(): RootSpeechRecognizer.Endpoint { forced++; return result("forced $forced") }
        override fun finish(): RootSpeechRecognizer.Endpoint { finishes++; return result("finish") }
        override fun reset() { resets++; samples = 0; sinceCut = 0 }
    }

    @Test fun uninterruptedTwentySecondSpeechIsFinalizedBeforeEightSecondsWithoutReplayingPcm() {
        val native = Voice(); val delivered = mutableListOf<ContinuousCaptionScheduler.Segment>()
        var stats = RootSpeechStream.Segmentation()
        val voice = ResidentSpeechVoice(native, bounded = true, onSegmentation = { stats = it }) {}
        val input = FloatArray(322560) { index -> ((index % 2048) + 1) / 4096f }
        var offset = 0
        // Deliberately vary packet sizes, including a 5-second transport window.
        for (size in listOf(80000, 79999, 123, 64000, 80000, 18438)) {
            val end = offset + size
            voice.accept(AudioWindow(input.copyOfRange(offset, end), 10_000_000 + offset * 1_000_000L / 16000), {}, delivered::add)
            offset = end
        }
        assertEquals(input.size, offset); voice.finish(delivered::add)
        assertEquals(input.size.toLong(), native.samples)
        assertEquals(input.size, native.observed.size)
        assertEquals(input.map { (it * 32768).toInt().toShort() }, native.observed)
        assertEquals(3, native.forced); assertEquals(0, native.resets); assertEquals(1, native.finishes)
        assertEquals(listOf("forced 1", "forced 2", "forced 3", "finish"), delivered.map { it.text })
        assertTrue(delivered.all { it.endUs - it.startUs in 1..8_000_000L })
        assertTrue(delivered.zipWithNext().all { (a,b) -> a.endUs <= b.startUs })
        assertEquals(3L, stats.forced); assertEquals(0L, stats.forcedEmpty)
        assertTrue(stats.maxUtteranceMs in 6000..6200)
    }
    @Test fun unchangedSchedulerTranslatesBoundedSegmentsButRejectsTheLegacyTwentySecondUtterance() = runBlocking {
        suspend fun run(bounded: Boolean): Pair<Throwable?, List<String>> {
            val channel = Channel<AudioWindow>(Channel.UNLIMITED)
            repeat(40) { i -> channel.trySend(AudioWindow(FloatArray(8000) { .4f }, i * 500_000L)).getOrThrow() }
            channel.close()
            val input = object : CaptionAudioInput {
                // This tests the length guard only, not the separate live media-age limit.
                override val positionUs = Long.MIN_VALUE
                override fun open() = error("continuous only")
                override fun openContinuous() = CaptionFeed(channel) {}
            }
            val translated = mutableListOf<String>()
            val failure = runCatching {
                withTimeout(5000) {
                    ContinuousCaptionScheduler(Dispatchers.Unconfined, { 0L }, measure = { _, _, _ -> })
                        .run(input, ResidentSpeechVoice(Voice(), bounded = bounded) {},
                            ContinuousCaptionScheduler.Text { text, check ->
                                check(); translated += text
                                ContinuousCaptionScheduler.Translation.Accepted("مرحبا")
                            }) {}
                }
            }.exceptionOrNull()
            return failure to translated
        }
        val legacy = run(false)
        assertEquals(CaptionDeadlineKind.UTTERANCE_LENGTH, (legacy.first as CaptionDeadlineException).kind)
        assertTrue(legacy.second.isEmpty())
        val bounded = run(true)
        assertEquals(null, bounded.first)
        assertEquals(listOf("forced 1", "forced 2", "forced 3", "finish"), bounded.second)
    }
    @Test fun naturalEndpointAtHardLimitWinsAndFinishDoesNotEmitItAgain() {
        val voice = Voice().apply { naturalAt = 96000 }
        val stream = RootSpeechStream(voice, bounded = true)
        val segments = mutableListOf<RootSpeechStream.Segment>()
        repeat(3) { stream.accept(AudioWindow(FloatArray(32000) { .5f }, it * 2_000_000L), delivered = segments::add) }
        stream.finish(segments::add); stream.finish(segments::add)
        assertEquals(listOf("natural"), segments.map { it.text })
        assertEquals(0, voice.forced); assertEquals(0, voice.finishes)
    }
    @Test fun confirmedAcousticPauseWinsBeforeHardLimit() {
        val voice = Voice().apply { allowAcoustic = true }
        val stream = RootSpeechStream(voice, clauses = true, bounded = true)
        val segments = mutableListOf<RootSpeechStream.Segment>()
        repeat(7) { i -> stream.accept(AudioWindow(FloatArray(8000) { .4f }, i * 500_000L), delivered = segments::add) }
        stream.accept(AudioWindow(FloatArray(3200), 3_500_000), delivered = segments::add)
        assertEquals(listOf("acoustic 1"), segments.map { it.text }); assertEquals(0, voice.forced)
    }
    @Test fun emptyHardResultsAdvanceDecoderButNeverFabricateText() {
        val voice = Voice().apply { empty = true }
        var stats = RootSpeechStream.Segmentation()
        val stream = RootSpeechStream(voice, bounded = true, onSegmentation = { stats = it })
        repeat(6) { stream.accept(AudioWindow(FloatArray(32000), it * 2_000_000L)) { fail("empty result") } }
        stream.finish { fail("duplicate result") }
        assertEquals(2, voice.forced); assertEquals(2L, stats.forcedEmpty); assertEquals(0, voice.finishes)
        assertEquals(0L, stats.maxUtteranceMs)
    }
    @Test fun oldNativeWordTimesCannotAttachNewTextToAnEarlierSegment() {
        val voice = Voice().apply { stale = true }; var stats = RootSpeechStream.Segmentation()
        val stream = RootSpeechStream(voice, bounded = true, onSegmentation = { stats = it })
        val segments = mutableListOf<RootSpeechStream.Segment>()
        repeat(6) { stream.accept(AudioWindow(FloatArray(32000), it * 2_000_000L), delivered = segments::add) }
        assertEquals(2, segments.size); assertEquals(6_000_000L, segments.last().startUs)
        assertEquals(12_000_000L, segments.last().endUs); assertEquals(1L, stats.timestampRepairs)
    }
    @Test fun gradualTimestampDriftCannotExceedTheMediaTimeBudget() {
        val voice = Voice(); val stream = RootSpeechStream(voice, bounded = true)
        val segments = mutableListOf<RootSpeechStream.Segment>()
        repeat(35) { stream.accept(AudioWindow(FloatArray(1600), it * 190_000L), delivered = segments::add) }
        assertEquals(1, voice.forced); assertTrue(segments.single().endUs - segments.single().startUs <= 6_200_000L)
        assertTrue(voice.samples < 96000L)
    }
    @Test fun discontinuityDiscardsIncompleteEpochAndRestartsBudget() {
        val voice = Voice(); val stream = RootSpeechStream(voice, bounded = true)
        val segments = mutableListOf<RootSpeechStream.Segment>()
        repeat(2) { stream.accept(AudioWindow(FloatArray(32000), it * 2_000_000L), delivered = segments::add) }
        repeat(3) { stream.accept(AudioWindow(FloatArray(32000), 9_000_000 + it * 2_000_000L), delivered = segments::add) }
        assertEquals(1, voice.resets); assertEquals(1, voice.forced); assertEquals(9_000_000L, segments.single().startUs)
        assertEquals(5000000L, stream.gapsUs)
    }
    @Test fun cancelledBeforeHardFinalizationNeverInvokesNativeResult() {
        val voice = Voice(); val stream = RootSpeechStream(voice, bounded = true)
        repeat(2) { stream.accept(AudioWindow(FloatArray(32000), it * 2_000_000L)) {} }
        assertThrows(IllegalStateException::class.java) {
            stream.accept(AudioWindow(FloatArray(32000), 4_000_000), beforeChunk = {
                if (voice.samples >= 96000L) error("cancelled")
            }) { fail("cancelled") }
        }
        assertEquals(0, voice.forced)
    }
    @Test fun cancelledDuringHardFinalizationCannotPublishLateText() {
        val voice = Voice(); val stream = RootSpeechStream(voice, bounded = true)
        repeat(2) { stream.accept(AudioWindow(FloatArray(32000), it * 2_000_000L)) {} }
        assertThrows(IllegalStateException::class.java) {
            stream.accept(AudioWindow(FloatArray(32000), 4_000_000), beforeChunk = {
                if (voice.forced > 0) error("cancelled")
            }) { fail("late result") }
        }
        assertEquals(1, voice.forced)
    }
}
