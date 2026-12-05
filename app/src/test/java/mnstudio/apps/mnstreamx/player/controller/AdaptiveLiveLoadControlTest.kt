package mnstudio.apps.mnstreamx.player.controller

import android.app.Application
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.analytics.PlayerId
import androidx.media3.exoplayer.source.MediaSource.MediaPeriodId
import androidx.media3.exoplayer.source.SinglePeriodTimeline
import mnstudio.apps.mnstreamx.domain.performance.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, manifest = Config.NONE)
@androidx.annotation.OptIn(UnstableApi::class)
class AdaptiveLiveLoadControlTest {
    private var clock = 0L
    private val player = PlayerId.UNSET
    private val control = LiveLoadControl { clock }
    private val mib = BufferResources.MIB
    private val resources = BufferResources(800 * mib, 100 * mib, false, 100 * mib)
    @Before fun prepare() = control.onPrepared(player)
    @After fun release() = control.onReleased(player)
    private fun decision(recommendation: StabilityRecommendation = StabilityRecommendation.HIGH) =
        AdaptiveBufferDecision.select(true, StabilityMemoryResult(StabilityMemoryStatus.ACTIVE,
            recommendation = recommendation), resources)
    private fun timeline(decision: AdaptiveBufferDecision?, selection: Any = Any(), recovery: Boolean = false,
        durationMs: Long = 60_000): Timeline {
        val item = MediaItem.Builder().setUri("https://unit.test/live").setTag(LiveBufferAttempt(selection, recovery, decision)).build()
        return SinglePeriodTimeline(durationMs * 1000, true, true, true, null, item)
    }
    private fun params(timeline: Timeline, ms: Long, rebuffer: Boolean = false) = LoadControl.Parameters(
        player, timeline, MediaPeriodId(timeline.getUidOfPeriod(0)), 0L, ms * 1_000, 1f, true, rebuffer, C.TIME_UNSET)

    @Test fun knownWeakChannelStartsAndResumesWithHigherTargets() {
        val t = timeline(decision())
        assertFalse(control.shouldStartPlayback(params(t, 1499)))
        assertTrue(control.shouldStartPlayback(params(t, 1500)))
        assertFalse(control.shouldStartPlayback(params(t, 4999, true)))
        assertTrue(control.shouldStartPlayback(params(t, 5000, true)))
        clock = 10_000
        assertFalse(control.shouldStartPlayback(params(t, 7999, true)))
        assertTrue(control.shouldStartPlayback(params(t, 8000, true)))
        clock = 20_000
        assertFalse(control.shouldStartPlayback(params(t, 9999, true)))
        assertTrue(control.shouldStartPlayback(params(t, 10000, true)))
        clock = 90_000
        assertFalse(control.shouldStartPlayback(params(t, 4999, true)))
        assertTrue(control.shouldStartPlayback(params(t, 5000, true)))
    }

    @Test fun normalChannelAfterAdaptiveDoesNotInheritItsTargets() {
        val t = timeline(decision())
        assertTrue(control.shouldStartPlayback(params(t, 5000, true)))
        val next = timeline(null)
        assertFalse(control.shouldStartPlayback(params(next, 499)))
        assertTrue(control.shouldStartPlayback(params(next, 500)))
        assertFalse(control.shouldStartPlayback(params(next, 2999, true)))
        assertTrue(control.shouldStartPlayback(params(next, 3000, true)))
    }

    @Test fun higherLoaderTargetAndExistingByteBudget() {
        val t = timeline(decision())
        assertTrue(control.shouldContinueLoading(params(t, 11000)))
        assertTrue(control.shouldContinueLoading(params(t, 24000)))
        assertFalse(control.shouldContinueLoading(params(t, 25000)))
        assertFalse(control.shouldContinueLoading(params(t, 12000)))
        assertTrue(control.shouldContinueLoading(params(t, 11999)))
        val allocator = control.allocator
        repeat(LivePlaybackTuning.TARGET_BUFFER_BYTES / C.DEFAULT_BUFFER_SEGMENT_SIZE) { allocator.allocate() }
        assertFalse(control.shouldContinueLoading(params(t, 1000)))
        assertTrue(control.shouldContinueLoading(params(t, 499)))
        assertFalse(control.shouldStartPlayback(params(t, 499, true)))
        assertTrue(control.shouldStartPlayback(params(t, 500, true)))
    }

    @Test fun shortLiveWindowAndBoundedStartupWait() {
        val short = timeline(decision(StabilityRecommendation.MAXIMUM), durationMs = 4000)
        assertFalse(control.shouldStartPlayback(params(short, 1999, true)))
        assertTrue(control.shouldStartPlayback(params(short, 2000, true)))
        val longer = timeline(decision())
        assertFalse(control.shouldStartPlayback(params(longer, 1000)))
        clock = 5999
        assertFalse(control.shouldStartPlayback(params(longer, 1000)))
        clock = 6000
        assertTrue(control.shouldStartPlayback(params(longer, 1000)))
    }

    @Test fun retryKeepsDecisionAndGuardDowngradesWithoutNewPlayer() {
        val d = decision()
        val key = Any()
        val first = timeline(d, key)
        assertTrue(control.shouldStartPlayback(params(first, 5000, true)))
        control.onStopped(player); control.onPrepared(player)
        val retry = timeline(d, key, recovery = true)
        clock = 10_000
        assertFalse(control.shouldStartPlayback(params(retry, 7999)))
        d.checkResources(resources.copy(lowMemory = true))
        assertTrue(control.shouldStartPlayback(params(retry, 500)))
        assertEquals(LiveBufferProfile.NORMAL, d.profile())
        assertFalse(control.shouldContinueLoading(params(retry, 20000)))
    }
}