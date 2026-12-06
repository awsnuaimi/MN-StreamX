package mnstudio.apps.mnstreamx.domain.performance

import org.junit.Assert.*
import org.junit.Test

class LiveTimelineIntegrityTest {
    @Test fun anomalousBufferIsRetainedButExcludedFromDrain() {
        var now = 0L
        val session = LivePlaybackHealthSession({ now })
        fun sample(position: Long, buffer: Long, load: Long, shouldLoad: Boolean) {
            now = position
            session.sampleBuffer(buffer, null)
            session.sampleStream(position, buffer, true, false, false,
                LiveLoadObservation(now, 21 * 1024 * 1024, shouldLoad, load))
        }
        sample(0, 20_000, 20_000, true)
        sample(1_000, 954_460, 954_460, false)
        sample(2_000, 12_000, 12_000, true)
        sample(3_000, 11_000, 11_000, true)
        val summary = session.snapshot()
        val detail = summary.streamDetail!!
        assertEquals(954_460L, summary.stability!!.bufferMaxMs)
        assertEquals(1, detail.suspiciousBufferSamples)
        assertEquals(954_460L, detail.suspiciousBufferMaxMs)
        assertEquals(3, detail.plausibleBufferSamples)
        assertEquals(11_000L, detail.plausibleBufferMinMs)
        assertEquals(20_000L, detail.plausibleBufferMaxMs)
        assertEquals(1, detail.suspiciousLoadSamples)
        assertEquals(1, detail.suspiciousLoadStoppedSamples)
        assertEquals(954_460L, detail.suspiciousLoadMaxMs)
        assertEquals(1, detail.drainSamples)
        assertEquals(1_000L, detail.maxDrainMs)
        assertEquals(3_000L, detail.progressMs)
    }

    @Test fun adjacentPositionJumpsAreCountedButNotCreditedAsProgress() {
        val meter = LiveStreamTelemetry(0L)
        meter.sample(0, 10_000, 20_000, true, false, false, null)
        meter.sample(1_000, 11_000, 20_000, true, false, false, null)
        meter.sample(2_000, 1_000, 20_000, true, false, false, null)
        meter.sample(3_000, 50_000, 20_000, true, false, false, null)
        meter.resetSample()
        meter.sample(4_000, 10_000, 20_000, true, false, false, null)
        val detail = meter.snapshot(null)
        assertEquals(2, detail.positionJumpSamples)
        assertEquals(49_000L, detail.positionJumpMaxMs)
        assertEquals(1_000L, detail.progressMs)
    }

    @Test fun staleLoadObservationCannotConfirmSuspiciousLoading() {
        val meter = LiveStreamTelemetry(0L)
        meter.sample(10_000, 1_000, 0, false, true, true, LiveLoadObservation(0, 0, false, 954_460))
        val value = meter.snapshot(null)
        assertEquals(0, value.suspiciousLoadSamples)
        assertEquals(0, value.suspiciousLoadStoppedSamples)
        assertEquals(0, value.loadStoppedLowSamples)
    }

    @Test fun diagnosticBoundIsNotTheProfileMax() {
        assertTrue(LiveTimelineIntegrity.plausible(31_880))
        assertTrue(LiveTimelineIntegrity.plausible(120_000))
        assertTrue(LiveTimelineIntegrity.suspicious(120_001))
        assertFalse(LiveTimelineIntegrity.plausible(-1))
    }

    @Test fun anOpenBodyCanBeIdleWithoutAnOutstandingRead() {
        var now = 0L
        val transfer = LiveTransferMeter { now }
        transfer.start(); transfer.bytes(100)
        now = 12_000L
        val idle = transfer.detailSnapshot()
        assertEquals(12_000L, idle.openGapMs)
        assertEquals(0, idle.pendingReads)
        assertEquals(0L, idle.pendingReadMs)
        val token = transfer.readStarted()
        now = 20_000L
        assertEquals(1, transfer.detailSnapshot().pendingReads)
        assertEquals(8_000L, transfer.detailSnapshot().pendingReadMs)
        transfer.bytes(100); transfer.readFinished(token)
        val done = transfer.detailSnapshot()
        assertEquals(0, done.pendingReads)
        assertEquals(0L, done.pendingReadMs)
        assertEquals(1, done.finishedReads)
        assertEquals(1, done.slowReads)
        assertEquals(8_000L, done.readMaxMs)
        assertEquals(0L, done.openGapMs)
    }

    @Test fun overlappingReadsDoNotExposeAnAmbiguousPendingAge() {
        var now = 0L
        val transfer = LiveTransferMeter { now }
        transfer.start()
        val first = transfer.readStarted()
        now = 3_000
        val second = transfer.readStarted()
        now = 10_000
        assertEquals(2, transfer.detailSnapshot().pendingReads)
        assertEquals(0L, transfer.detailSnapshot().pendingReadMs)
        transfer.readFinished(first)
        assertEquals(1, transfer.detailSnapshot().pendingReads)
        assertEquals(0L, transfer.detailSnapshot().pendingReadMs)
        transfer.readFinished(second)
        assertEquals(2, transfer.detailSnapshot().finishedReads)
        val third = transfer.readStarted()
        now = 18_000
        assertEquals(8_000L, transfer.detailSnapshot().pendingReadMs)
        transfer.close()
        transfer.readFinished(third)
        assertEquals(-1L, transfer.readStarted())
        assertEquals(0, transfer.detailSnapshot().pendingReads)
        assertEquals(2, transfer.detailSnapshot().finishedReads)
    }

    @Test fun readDemandSamplesDistinguishIdleBodyFromBlockedRead() {
        val meter = LiveStreamTelemetry(0L)
        val idle = LiveTransportDetail(bodyActive = true, openGapMs = 12_000)
        meter.sample(1_000, 1_000, 10_000, true, false, false, null, idle)
        meter.sample(2_000, 1_000, 100, false, true, true, null,
            idle.copy(pendingReads = 1, pendingReadMs = 3_000))
        val value = meter.snapshot(null)
        assertEquals(1, value.idleBodyGapSamples)
        assertEquals(1, value.pendingReadSamples)
        assertEquals(1, value.blockedReadSamples)
    }

    private val now = 10_000L
    private val load = LiveLoadObservation(now, 1_000_000, true, 500)
    private val read = LiveTransportDetail(bodyActive = true, openGapMs = 8_000, pendingReads = 1, pendingReadMs = 8_000)
    private fun candidate(format: LiveStreamFormatHint = LiveStreamFormatHint.TS,
        buffering: Boolean = true, loading: Boolean = true, buffer: Long = 500,
        decision: LiveLoadObservation? = load, transport: LiveTransportDetail? = read) =
        LiveReadStallPolicy.qualifies(format, buffering, loading, buffer, now, decision, transport)

    @Test fun earlyCandidateRequiresEverySignal() {
        assertTrue(candidate())
        assertFalse(candidate(format = LiveStreamFormatHint.HLS))
        assertFalse(candidate(format = LiveStreamFormatHint.UNKNOWN))
        assertFalse(candidate(buffering = false))
        assertFalse(candidate(loading = false))
        assertFalse(candidate(buffer = 1_001))
        assertFalse(candidate(buffer = 954_460))
        assertFalse(candidate(decision = null))
        assertFalse(candidate(decision = load.copy(shouldLoad = false)))
        assertFalse(candidate(decision = load.copy(bufferedMs = 954_460)))
        assertFalse(candidate(decision = load.copy(bufferedMs = null)))
        assertFalse(candidate(decision = load.copy(allocatedBytes = 24 * 1024 * 1024)))
        assertFalse(candidate(transport = null))
        assertFalse(candidate(transport = read.copy(bodyActive = false)))
        assertFalse(candidate(transport = read.copy(pendingReads = 0)))
        assertFalse(candidate(transport = read.copy(pendingReads = 2)))
        assertFalse(candidate(transport = read.copy(pendingReadMs = 7_999)))
        assertFalse(candidate(transport = read.copy(openGapMs = 7_999)))
    }

    @Test fun staleOrFutureDecisionDoesNotShortenWatchdog() {
        assertTrue(candidate(decision = load.copy(atMs = now - 2_500)))
        assertFalse(candidate(decision = load.copy(atMs = now - 2_501)))
        assertFalse(candidate(decision = load.copy(atMs = now + 1)))
    }

    @Test fun resourceGuardExplainsFirstFailedConditionWithoutChangingThresholds() {
        val mib = BufferResources.MIB
        val enough = BufferResources(384 * mib, 64 * mib, false, 32 * mib)
        assertTrue(enough.allowsAdaptive())
        assertNull(enough.blocker())
        assertEquals(BufferResourceBlocker.SYSTEM_LOW, enough.copy(lowMemory = true, availableBytes = 0).blocker())
        assertEquals(BufferResourceBlocker.AVAILABLE_RAM, enough.copy(availableBytes = 384 * mib - 1).blocker())
        assertEquals(BufferResourceBlocker.AVAILABLE_RAM, enough.copy(lowThresholdBytes = 300 * mib).blocker())
        assertEquals(BufferResourceBlocker.HEAP_HEADROOM, enough.copy(heapHeadroomBytes = 32 * mib - 1).blocker())
        val learned = StabilityMemoryResult(StabilityMemoryStatus.SAVED, score = 45, recommendation = StabilityRecommendation.HIGH)
        val selected = AdaptiveBufferDecision.select(true, learned, enough)
        assertEquals(LiveBufferProfile.HIGH, selected.profile())
        selected.checkResources(enough.copy(availableBytes = 338 * mib))
        assertEquals(BufferResourceBlocker.AVAILABLE_RAM, selected.snapshot().resourceBlocker)
        selected.checkResources(enough)
        assertEquals(LiveBufferProfile.NORMAL, selected.profile())
        val missing = AdaptiveBufferDecision.select(true, learned, null)
        assertEquals(BufferResourceBlocker.UNAVAILABLE, missing.snapshot().resourceBlocker)
    }

    @Test fun errorsSeparateContentWindowAndSourceEndFromWatchdog() {
        val meter = LiveStreamTelemetry(0L)
        meter.error(LivePlaybackError(LivePlaybackErrorOrigin.PLAYER, 3003, null, true))
        meter.error(LivePlaybackError(LivePlaybackErrorOrigin.PLAYER, 3001, null, true))
        meter.error(LivePlaybackError(LivePlaybackErrorOrigin.PLAYER, 1002, null, true))
        meter.error(LivePlaybackError(LivePlaybackErrorOrigin.SOURCE_ENDED, 2000, null, true))
        meter.error(LivePlaybackError(LivePlaybackErrorOrigin.WATCHDOG, 2002, null, true))
        meter.error(LivePlaybackError(LivePlaybackErrorOrigin.NETWORK_TIMEOUT, 2002, null, true))
        meter.error(LivePlaybackError(LivePlaybackErrorOrigin.PLAYER, 3003, 403, false))
        val value = meter.snapshot(null)
        assertEquals(2, value.contentErrors)
        assertEquals(1, value.windowErrors)
        assertEquals(1, value.sourceEnds)
        assertEquals(1, value.watchdogErrors)
        assertEquals(1, value.networkTimeoutErrors)
        assertEquals(1, value.nonRetryableErrors)
    }
}