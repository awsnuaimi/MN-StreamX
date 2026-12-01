package mnstudio.apps.mnstreamx.domain.caption

import org.junit.Assert.*
import org.junit.Test

class CaptionAudioBufferTest {
    @Test fun polishFifoKeepsTheNewestSixInArrivalOrder() {
        val queue = CaptionAudioBuffer.polish()
        repeat(8) { assertTrue(queue.trySend(AudioWindow(FloatArray(1), it.toLong())).isSuccess) }
        repeat(6) { assertEquals(it + 2L, queue.tryReceive().getOrThrow().startUs) }
        assertTrue(queue.tryReceive().isFailure)
        queue.cancel()
    }

    @Test fun cacheKeepsExactMatchesAndEvictsLeastRecentlyUsed() {
        val cache = CaptionTranslationCache(2)
        cache.remember("one", "واحد")
        cache.remember("two", "اثنان")
        assertEquals("واحد", cache["one"])
        cache.remember("three", "ثلاثة")
        assertNull(cache["two"])
        assertNull(cache["One"])
        assertEquals("ثلاثة", cache["three"])
        cache.remember("bad", "")
        assertNull(cache["bad"])
    }
}