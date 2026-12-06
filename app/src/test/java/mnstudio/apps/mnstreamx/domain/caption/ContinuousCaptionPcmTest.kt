package mnstudio.apps.mnstreamx.domain.caption

import org.junit.Assert.*
import org.junit.Test

class ContinuousCaptionPcmTest {
    @Test fun packetSubdivisionPreservesEverySampleItsOrderAndItsMediaTime() {
        val input = ShortArray(32000) { (it - 16000).toShort() }; val rows = mutableListOf<AudioWindow>()
        ContinuousCaptionPcm.receive(input, 3_000_000, rows::add)
        assertEquals(listOf(3_000_000L, 3_500_000L, 4_000_000L, 4_500_000L), rows.map { it.startUs })
        assertTrue(rows.all { it.samples.size == 8000 && it.durationMillis == 500L })
        val output = rows.flatMap { it.samples.asList() }
        input.forEachIndexed { index, sample -> assertEquals(sample / 32768f, output[index], 0f) }
    }
    @Test fun aShortTailIsNeitherPaddedNorDiscarded() {
        val rows = mutableListOf<AudioWindow>()
        ContinuousCaptionPcm.receive(ShortArray(12000), 0, rows::add)
        assertEquals(listOf(8000, 4000), rows.map { it.samples.size })
        assertEquals(listOf(0L, 500_000L), rows.map { it.startUs })
        assertEquals(750L, rows.sumOf { it.durationMillis })
    }
    @Test fun theContinuousQueuesKeepTheSamePcmTimeAndPayloadReservesAsTheOldTwoSecondFeed() {
        assertEquals(6 * 32000, ContinuousCaptionPcm.TAP_CAPACITY * ContinuousCaptionPcm.SAMPLES)
        assertEquals(8 * 32000, ContinuousCaptionPcm.SERVICE_CAPACITY * ContinuousCaptionPcm.SAMPLES)
        assertEquals(12000, ContinuousCaptionPcm.TAP_CAPACITY * ContinuousCaptionPcm.WINDOW_MS)
        assertEquals(16000, ContinuousCaptionPcm.SERVICE_CAPACITY * ContinuousCaptionPcm.WINDOW_MS)
    }
    @Test fun serviceOverflowKeepsOrderAndAccountsForOnlyTheExcessHalfSecondPackets() {
        var lost = 0L
        val queue = CaptionAudioBuffer.continuousService { lost += it.durationMillis }
        repeat(34) { queue.trySend(AudioWindow(FloatArray(8000), it * 500_000L)) }
        assertEquals(1000L, lost)
        repeat(32) { assertEquals((it + 2) * 500_000L, queue.tryReceive().getOrThrow().startUs) }
        assertTrue(queue.tryReceive().isFailure); queue.cancel()
    }
    @Test fun theTapQueueHasItsOwnTwelveSecondFifoReserve() {
        val queue = CaptionAudioBuffer.continuousTap()
        repeat(26) { queue.trySend(AudioWindow(FloatArray(8000), it * 500_000L)) }
        repeat(24) { assertEquals((it + 2) * 500_000L, queue.tryReceive().getOrThrow().startUs) }
        assertTrue(queue.tryReceive().isFailure); queue.cancel()
    }
}