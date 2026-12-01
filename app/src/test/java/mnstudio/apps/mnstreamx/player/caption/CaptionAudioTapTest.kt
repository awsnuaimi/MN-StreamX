package mnstudio.apps.mnstreamx.player.caption

import mnstudio.apps.mnstreamx.domain.caption.PcmFormat
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CaptionAudioTapTest {
    @Test fun shorterAdaptiveWindowsReachTheRendererWithoutChangingPlaybackPcm() = runTest {
        val tap = CaptionAudioTap()
        val feed = tap.open()
        tap.limitWindow(1500)
        val pcm = ByteBuffer.allocate(16000 * 3 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(16000 * 3) { pcm.putShort(16000) }
        pcm.flip()
        tap.accept(pcm, 0, PcmFormat(16000, 1, 2))
        val latest = feed.windows.receive()
        assertEquals(1500L, latest.durationMillis)
        assertEquals(1500000L, latest.startUs)
        assertEquals(0, pcm.position())
        feed.close()
    }
    @Test fun aWorkerLimitChangesFutureRendererWindowsAndKeepsTheLatestOnly() = runTest {
        val tap = CaptionAudioTap(); val feed = tap.open()
        tap.limitWindow(2500)
        val pcm = ByteBuffer.allocate(16000 * 5 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(16000 * 5) { pcm.putShort(16000) }; pcm.flip()
        tap.accept(pcm, 0, PcmFormat(16000, 1, 2))
        val window = feed.windows.receive()
        assertEquals(2500L, window.durationMillis); assertEquals(2500000L, window.startUs)
        assertEquals(0, pcm.position()); assertTrue(feed.windows.tryReceive().isFailure)
        feed.close()
    }
    @Test fun disabledCaptureHasNoQueueAndTheEnabledQueueKeepsOnlyTheLatestWindow() = runTest {
        val tap = CaptionAudioTap()
        fun push(pts: Long) {
            val data = ByteBuffer.allocate(16000 * 5 * 2).order(ByteOrder.LITTLE_ENDIAN)
            repeat(16000 * 5) { data.putShort(16000) }; data.flip()
            tap.accept(data, pts, PcmFormat(16000, 1, 2))
            assertEquals(0, data.position())
        }
        push(0)
        val feed = tap.open(); push(1000000); push(6000000); push(11000000)
        assertEquals(11000000, feed.windows.receive().startUs)
        feed.close(); push(16000000)
        assertTrue(feed.windows.tryReceive().isClosed)
    }
    @Test fun bufferedPolishCaptureRetainsSixWindowsInOrderAndDropsOnlyOverflow() = runTest {
        val tap = CaptionAudioTap()
        tap.limitWindow(1500)
        val feed = tap.openBuffered()
        val pcm = ByteBuffer.allocate(16000 * 12 * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(16000 * 12) { pcm.putShort(16000) }
        pcm.flip()
        tap.accept(pcm, 0, PcmFormat(16000, 1, 2))
        repeat(6) { index ->
            val window = feed.windows.receive()
            assertEquals((index + 2) * 1500000L, window.startUs)
            assertEquals(1500L, window.durationMillis)
        }
        assertTrue(feed.windows.tryReceive().isFailure)
        assertEquals(0, pcm.position())
        feed.close()
    }

    @Test fun bufferedAudioFromAnOldTimelineIsDiscarded() = runTest {
        val tap = CaptionAudioTap()
        tap.limitWindow(1500)
        val feed = tap.openBuffered()
        val pcm = ByteBuffer.allocate(48000).order(ByteOrder.LITTLE_ENDIAN)
        repeat(24000) { pcm.putShort(16000) }
        pcm.flip()
        tap.accept(pcm, 0, PcmFormat(16000, 1, 2))
        tap.discontinuity()
        assertTrue(feed.windows.tryReceive().isFailure)
        tap.accept(pcm, 9000000, PcmFormat(16000, 1, 2))
        assertEquals(9000000L, feed.windows.receive().startUs)
        feed.close()
    }

    @Test fun closingAnOldFeedDoesNotDetachTheNewChannel() = runTest {
        val tap = CaptionAudioTap(); val old = tap.open(); val fresh = tap.open()
        old.close()
        tap.accept(ByteBuffer.allocate(16000 * 2 * 2), 0, PcmFormat(16000, 1, 2))
        assertTrue(fresh.windows.tryReceive().isSuccess)
        fresh.close()
    }
}