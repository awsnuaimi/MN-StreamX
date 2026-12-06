package mnstudio.apps.mnstreamx.player.caption

import mnstudio.apps.mnstreamx.domain.caption.PcmFormat
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CaptionAudioTapTest {
    @Test fun continuousFeedsPreserveQuietSamplesAndBatchFeedsKeepTheirExistingSilenceMarkers() {
        val tap = CaptionAudioTap(); tap.limitWindow(2000)
        val continuous = tap.openContinuous()
        tap.accept(ByteBuffer.allocate(64000), 0, PcmFormat(16000, 1, 2))
        repeat(4) { index ->
            val quiet = checkNotNull(continuous.windows.tryReceive().getOrNull())
            assertEquals(500L, quiet.durationMillis); assertEquals(index * 500_000L, quiet.startUs)
            assertTrue(quiet.samples.all { it == 0f })
        }
        val batch = tap.openBuffered(); continuous.close()
        tap.accept(ByteBuffer.allocate(64000), 2_000_000, PcmFormat(16000, 1, 2))
        assertTrue(checkNotNull(batch.windows.tryReceive().getOrNull()).samples.isEmpty())
        batch.close()
    }
    @Test fun discoveringTheTrackLanguageDoesNotReplaceThePcmTimeline() {
        val tap = CaptionAudioTap()
        val epoch = tap.epoch.value
        tap.sourceLanguage("pl")
        assertEquals("pl", tap.languageHint)
        assertEquals(epoch, tap.epoch.value)
        tap.sourceLanguage(null)
        assertNull(tap.languageHint)
        assertEquals(epoch, tap.epoch.value)
    }
    @Test fun rendererStartupFlushesBeforeTheFirstWindowDoNotInvalidateInitialization() {
        val tap = CaptionAudioTap()
        repeat(3) { tap.discontinuity() }
        assertEquals(0L, tap.epoch.value)
        val feed = tap.openBuffered()
        repeat(3) { tap.discontinuity() }
        assertEquals(0L, tap.epoch.value)
        tap.limitWindow(2000)
        // A partial window is discarded by a flush, but it never reached inference.
        tap.accept(ByteBuffer.allocate(16000), 0, PcmFormat(16000, 1, 2))
        tap.discontinuity()
        assertEquals(0L, tap.epoch.value)
        tap.accept(ByteBuffer.allocate(64000), 9_000_000, PcmFormat(16000, 1, 2))
        assertEquals(9_000_000L, checkNotNull(feed.windows.tryReceive().getOrNull()).startUs)
        tap.discontinuity()
        assertEquals(1L, tap.epoch.value)
        tap.discontinuity()
        assertEquals("an already cleared timeline must not cause another restart", 1L, tap.epoch.value)
        feed.close()
    }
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