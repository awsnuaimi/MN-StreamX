package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PolishAudioBatcherTest {
    private fun window(start: Long, millis: Int = 1500, value: Float = 0.1f) =
        AudioWindow(FloatArray(millis * 16) { value }, start)

    @Test fun firstAudioDoesNotWaitForAnotherWindow() = runBlocking {
        val queue = Channel<AudioWindow>(6)
        val first = window(0)
        queue.send(first)
        assertSame(first, withTimeout(1000) { PolishAudioBatcher(queue).next { 1_500_000 } })
        queue.cancel()
    }

    @Test fun adjacentQueuedAudioIsMergedInOrderWithoutExceedingFiveSeconds() = runBlocking {
        val queue = Channel<AudioWindow>(6)
        val batcher = PolishAudioBatcher(queue)
        repeat(4) { queue.send(window(it * 1_500_000L, value = it.toFloat())) }
        queue.close()
        val first = requireNotNull(batcher.next { 6_000_000 })
        assertEquals(4500L, first.durationMillis)
        assertEquals(0L, first.startUs)
        assertTrue(first.samples.contentEquals(FloatArray(72_000) { (it / 24_000).toFloat() }))
        assertEquals(4_500_000L, batcher.next { 6_000_000 }?.startUs)
        assertNull(batcher.next { 6_000_000 })
    }

    @Test fun gapsAndSilenceAreNotJoinedIntoAnIncorrectTimeline() = runBlocking {
        val queue = Channel<AudioWindow>(6)
        val batcher = PolishAudioBatcher(queue)
        val first = window(0)
        val gap = window(3_000_000)
        val silence = AudioWindow(FloatArray(0), 4_500_000)
        val last = window(6_000_000)
        listOf(first, gap, silence, last).forEach { queue.send(it) }
        queue.close()
        listOf(first, gap, silence, last).forEach { assertSame(it, batcher.next { Long.MIN_VALUE }) }
        queue.cancel()
    }

    @Test fun overloadUsesMeasuredCostToAvoidStartingAnAlreadyLateBatch() = runBlocking {
        val queue = Channel<AudioWindow>(6)
        val batcher = PolishAudioBatcher(queue)
        batcher.observeCost(17_000)
        repeat(6) { queue.send(window(it * 1_500_000L)) }
        queue.close()
        val result = requireNotNull(batcher.next { 9_000_000 })
        assertEquals(4_500_000L, result.startUs)
        assertEquals(4500L, result.durationMillis)
        queue.cancel()
    }

    @Test fun onlyRemainingSpeechIsNotDroppedByPredictionAlone() = runBlocking {
        val queue = Channel<AudioWindow>(6)
        val batcher = PolishAudioBatcher(queue)
        batcher.observeCost(25_000)
        val only = window(0)
        queue.send(only)
        queue.close()
        assertSame(only, batcher.next { 10_000_000 })
        queue.cancel()
    }

    @Test fun pendingAudioIsBoundedWhenNewWindowsKeepArriving() = runBlocking {
        val queue = Channel<AudioWindow>(6)
        val batcher = PolishAudioBatcher(queue)
        repeat(6) { queue.send(window(it * 3_000_000L)) }
        assertEquals(0L, batcher.next { Long.MIN_VALUE }?.startUs)
        repeat(6) { queue.send(window((it + 6) * 3_000_000L)) }
        queue.close()
        assertEquals(18_000_000L, batcher.next { Long.MIN_VALUE }?.startUs)
        repeat(5) { assertNotNull(batcher.next { Long.MIN_VALUE }) }
        assertNull(batcher.next { Long.MIN_VALUE })
    }
}