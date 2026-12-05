package mnstudio.apps.mnstreamx.domain.performance

import org.junit.Assert.*
import org.junit.Test

class HlsLiveEdgePolicyTest {
    private val window = HlsWindowSample(60_000, 42_000, 6_000, 10, 10,
        dynamic = true, seekable = true, live = true)

    @Test fun normalDoesNotChangeSourceDefault() {
        assertEquals(HlsEdgePlan(HlsEdgeReason.NORMAL_PROFILE),
            HlsLiveEdgePolicy.plan(LiveBufferProfile.NORMAL, window, 42_000, true))
    }

    @Test fun higherProfilesUseOneOrTwoTargetSegments() {
        assertEquals(HlsEdgePlan(HlsEdgeReason.SEEK_REQUESTED, 36_000, 6_000),
            HlsLiveEdgePolicy.plan(LiveBufferProfile.HIGH, window, 42_000, true))
        assertEquals(HlsEdgePlan(HlsEdgeReason.SEEK_REQUESTED, 30_000, 12_000),
            HlsLiveEdgePolicy.plan(LiveBufferProfile.MAXIMUM, window, 42_000, true))
    }

    @Test fun longSegmentsAreBounded() {
        val long = window.copy(durationMs = 180_000, defaultPositionMs = 100_000, targetSegmentMs = 30_000)
        assertEquals(10_000L, HlsLiveEdgePolicy.plan(LiveBufferProfile.HIGH, long, 100_000, true).extraMs)
        assertEquals(20_000L, HlsLiveEdgePolicy.plan(LiveBufferProfile.MAXIMUM, long, 100_000, true).extraMs)
    }

    @Test fun preserveOldestSegmentMarginAndShortWindow() {
        val short = window.copy(durationMs = 18_000, defaultPositionMs = 9_000, segmentCount = 3)
        assertEquals(HlsEdgePlan(HlsEdgeReason.SEEK_REQUESTED, 6_000, 3_000),
            HlsLiveEdgePolicy.plan(LiveBufferProfile.MAXIMUM, short, 9_000, true))
        assertEquals(HlsEdgeReason.NO_HEADROOM,
            HlsLiveEdgePolicy.plan(LiveBufferProfile.HIGH, short.copy(defaultPositionMs = 6_500), 6_500, true).reason)
    }

    @Test fun neverSeekForwardOrDuringPlayback() {
        assertEquals(HlsEdgeReason.ALREADY_BEHIND,
            HlsLiveEdgePolicy.plan(LiveBufferProfile.HIGH, window, 30_000, true).reason)
        assertEquals(HlsEdgeReason.NOT_STARTING,
            HlsLiveEdgePolicy.plan(LiveBufferProfile.MAXIMUM, window, 42_000, false).reason)
    }

    @Test fun noSeekOnUnknownUnseekableOrNonLiveWindow() {
        val invalid = listOf(window.copy(seekable = false), window.copy(durationMs = -1),
            window.copy(defaultPositionMs = -1), window.copy(targetSegmentMs = -1), window.copy(segmentCount = 2))
        invalid.forEach { assertEquals(HlsEdgeReason.UNSAFE_WINDOW,
            HlsLiveEdgePolicy.plan(LiveBufferProfile.HIGH, it, 42_000, true).reason) }
        assertEquals(HlsEdgeReason.NOT_LIVE,
            HlsLiveEdgePolicy.plan(LiveBufferProfile.HIGH, window.copy(live = false), 42_000, true).reason)
        assertEquals(HlsEdgeReason.NOT_LIVE,
            HlsLiveEdgePolicy.plan(LiveBufferProfile.HIGH, window.copy(dynamic = false), 42_000, true).reason)
    }

    @Test fun oneDecisionOnlyEvenAfterRefreshAndDowngrade() {
        val meter = HlsLiveEdgeTelemetry()
        assertTrue(meter.needsDecision())
        meter.timeline(window, 0)
        assertEquals(HlsEdgeReason.SEEK_REQUESTED, meter.decide(LiveBufferProfile.HIGH, window, 42_000, true)?.reason)
        assertFalse(meter.needsDecision())
        meter.timeline(window.copy(mediaSequence = 11), 6_000)
        assertNull(meter.decide(LiveBufferProfile.MAXIMUM, window, 42_000, true))
        assertEquals(6_000L, meter.snapshot().extraMs)
        meter.seekRejected()
        assertEquals(HlsEdgeReason.SEEK_REJECTED, meter.snapshot().reason)
    }

    @Test fun offsetUnknownIsNotInventedAndClosedMeterIsFrozen() {
        val meter = HlsLiveEdgeTelemetry()
        meter.offset(20_000) // unconfirmed
        meter.timeline(window, 100)
        meter.offset(Long.MIN_VALUE)
        meter.offset(-1)
        meter.offset(20_000)
        meter.offset(15_000)
        meter.offset(21_000)
        val before = meter.snapshot()
        assertEquals(3, before.offsetSamples)
        assertEquals(15_000L, before.offsetMinMs)
        assertEquals(21_000L, before.offsetMaxMs)
        meter.close(); meter.offset(900); meter.timeline(window.copy(mediaSequence = 12), 10_000)
        meter.loadCompleted(false, 40_000, 1_000)
        assertEquals(before, meter.snapshot())
    }

    @Test fun intervalsExcludeManifestLoadsAndDoNotClaimPublicationTimes() {
        val meter = HlsLiveEdgeTelemetry()
        meter.timeline(window, 0)
        meter.timeline(window, 1_000)
        meter.timeline(window.copy(mediaSequence = 11), 6_000)
        meter.timeline(window.copy(mediaSequence = 12), 13_000)
        meter.loadCompleted(false, 1_000, 400)
        meter.loadCompleted(true, 5_000, 100)
        meter.loadCompleted(false, 7_000, 500)
        meter.loadCompleted(false, 8_000, 1_500) // overlap, idle is zero
        meter.loadCompleted(false, 6_000, 100) // out-of-order callback
        meter.bufferingOnset(11_000, 2_500)
        val d = meter.snapshot()
        assertTrue(d.confirmed)
        assertEquals(4, d.timelineUpdates)
        assertEquals(2, d.playlistAdvances)
        assertEquals(7_000L, d.playlistAdvanceMaxMs)
        assertEquals(1, d.manifestLoads)
        assertEquals(3, d.mediaLoads)
        assertEquals(6_000L, d.mediaIntervalMaxMs)
        assertEquals(5_500L, d.mediaIdleMaxMs)
        assertEquals(1, d.bufferingSamples)
        assertEquals(3_000L, d.bufferingSinceMediaMaxMs)
        assertEquals(2_500L, d.bufferingOffsetMinMs)
    }

    @Test fun aNewAttemptAndSessionFinishFreezeOldTelemetry() {
        val session = LivePlaybackHealthSession({ 0L })
        val old = session.newHlsAttempt()
        old.timeline(window, 0)
        val next = session.newHlsAttempt()
        old.offset(9_000)
        assertFalse(session.snapshot().hlsDetail!!.confirmed)
        next.timeline(window, 0); next.offset(18_000)
        session.finish()
        next.offset(1_000)
        assertEquals(18_000L, session.snapshot().hlsDetail!!.offsetLastMs)
        assertFalse(session.newHlsAttempt().needsDecision())
    }
}