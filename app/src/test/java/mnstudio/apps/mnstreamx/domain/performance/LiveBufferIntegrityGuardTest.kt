package mnstudio.apps.mnstreamx.domain.performance

import org.junit.Assert.*
import org.junit.Test

class LiveBufferIntegrityGuardTest {
    private val ts = LiveStreamFormatHint.TS
    private val hls = LiveStreamFormatHint.HLS
    private val idle = LiveTransportDetail(bodyActive = true, openGapMs = 10_000)
    private fun sample(g: LiveBufferIntegrityGuard, t: Long, buffering: Boolean = true,
        position: Long = 100, raw: Long = 310_071, observation: LiveLoadObservation? =
            LiveLoadObservation(t, 12 * 1024 * 1024, false, 309_904),
        transport: LiveTransportDetail? = idle, format: LiveStreamFormatHint = ts,
        allowed: Boolean = true, established: Boolean = true, playing: Boolean = false,
        loading: Boolean = false) = g.sample(t, format, allowed, established, position, raw,
            buffering, playing, loading, observation, transport)

    @Test fun oneAnomalyNeverTriggersEarlyRecoveryButCorrelatesNextOnset() {
        val g = LiveBufferIntegrityGuard()
        assertFalse(sample(g, 1000, buffering = false, playing = true).qualified)
        val onset = sample(g, 2000, raw = 500, observation = null)
        assertEquals(1000L, onset.correlationMs)
        assertFalse(onset.qualified)
        assertNull(sample(g, 3000, raw = 500).correlationMs)
    }

    @Test fun persistentFreshStoppedLoadQualifiesOncePerAttempt() {
        val g = LiveBufferIntegrityGuard()
        for (t in 0L..2000L step 1000) assertFalse(sample(g, t).qualified)
        assertTrue(sample(g, 3000).qualified)
        g.accepted(); g.reset()
        for (t in 4000L..10000L step 1000) assertFalse(sample(g, t).qualified)
    }

    @Test fun uncertainOrUnsafeMeasurementsNeverQualify() {
        for (case in 0..10) {
            val g = LiveBufferIntegrityGuard()
            for (t in 0L..12000L step 1000) {
                val result = when (case) {
                    0 -> sample(g, t, observation = null)
                    1 -> sample(g, t, observation = LiveLoadObservation(t - 3000, 0, false, 310_071))
                    2 -> sample(g, t, observation = LiveLoadObservation(t, 24 * 1024 * 1024, false, 310_071))
                    3 -> sample(g, t, observation = LiveLoadObservation(t, 0, true, 310_071))
                    4 -> sample(g, t, observation = LiveLoadObservation(t, 0, false, 8000))
                    5 -> sample(g, t, transport = idle.copy(pendingReads = 1))
                    6 -> sample(g, t, position = t)
                    7 -> sample(g, t, format = hls)
                    8 -> sample(g, t, allowed = false)
                    9 -> sample(g, t, established = false)
                    else -> sample(g, t, loading = true)
                }
                assertFalse("case=$case time=$t", result.qualified)
            }
        }
    }

    @Test fun gapsAndPermissionLossResetCorrelationAndEvidence() {
        val g = LiveBufferIntegrityGuard()
        sample(g, 0, buffering = false)
        assertNull(sample(g, 4000, raw = 0, observation = null).correlationMs)
        sample(g, 5000, buffering = false)
        sample(g, 6000, allowed = false)
        assertNull(sample(g, 7000, raw = 0, observation = null).correlationMs)
        sample(g, 8000); sample(g, 9000); sample(g, 10000)
        assertFalse(sample(g, 11000, playing = true).qualified)
        assertFalse(sample(g, 12000).qualified)
    }

    @Test fun formatLearningRequiresLiveManifestAndCompletedMediaForHls() {
        assertTrue(LiveFormatReliability.canLearn(ts, HlsLiveEdgeDetail()))
        assertFalse(LiveFormatReliability.canLearn(hls, HlsLiveEdgeDetail(confirmed = true, live = false, mediaLoads = 1)))
        assertFalse(LiveFormatReliability.canLearn(hls, HlsLiveEdgeDetail(confirmed = true, live = true)))
        assertTrue(LiveFormatReliability.canLearn(hls, HlsLiveEdgeDetail(confirmed = true, live = true, mediaLoads = 1)))
        assertFalse(LiveFormatReliability.canLearn(LiveStreamFormatHint.UNKNOWN, HlsLiveEdgeDetail()))
    }

    @Test fun accessDenialInvalidatesOnlyMatchingAlternativePreference() {
        assertTrue(LiveFormatReliability.invalidatesAlternative(ts, hls, 401))
        assertTrue(LiveFormatReliability.invalidatesAlternative(hls, ts, 403))
        for (status in listOf(null, 429, 404, 500)) assertFalse(LiveFormatReliability.invalidatesAlternative(ts, hls, status))
        assertFalse(LiveFormatReliability.invalidatesAlternative(ts, ts, 401))
        assertFalse(LiveFormatReliability.invalidatesAlternative(ts, LiveStreamFormatHint.UNKNOWN, 401))
    }

    @Test fun failedTrialRetainsHttpStatusInAudit() {
        val events = mutableListOf<FormatAuditEvent>()
        val audit = LiveFormatAudit({ 10L }, events::add)
        audit.start(ts, hls, LiveFormatReason.CONTENT)
        audit.failed(2004, 401)
        audit.cancel()
        assertEquals(2, events.size)
        assertEquals(FormatAuditKind.FAILED, events.last().kind)
        assertEquals(401, events.last().httpStatus)
        assertEquals(events.first().trialAtMs, events.last().trialAtMs)
    }

    @Test fun attemptValidationResetsAndIntegrityCountersFreezeAfterFinish() {
        val s = LivePlaybackHealthSession({ 100L })
        s.newHlsAttempt(); s.formatOutputProgress()
        s.integritySample(LiveBufferIntegrityGuard.Sample(500, true))
        s.recoveryPolicy(mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPolicyEvent.BUFFER_INTEGRITY_WATCHDOG)
        assertTrue(s.snapshot().formatOutputConfirmed)
        s.newHlsAttempt(); assertFalse(s.snapshot().formatOutputConfirmed)
        s.finish(); s.integritySample(LiveBufferIntegrityGuard.Sample(800, true)); s.formatOutputProgress()
        val summary = s.snapshot()
        assertEquals(1, summary.integrityCorrelatedOnsets)
        assertEquals(500L, summary.integrityCorrelationMaxMs)
        assertEquals(1, summary.integrityQualifiedSamples)
        assertEquals(1, summary.integrityEarlyRequests)
        assertEquals(0, summary.streamDetail!!.earlyWatchdogs)
        assertFalse(summary.formatOutputConfirmed)
    }
}