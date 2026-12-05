package mnstudio.apps.mnstreamx.domain.performance

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class LiveStabilityMemoryTest {
    private val now = 1_800_000L
    private fun key(id: String = "7", caption: Boolean = false, format: String = "ts", host: String = "example.test") =
        requireNotNull(StabilityIdentity.from("https://$host/live/user/password/$id.$format", id, caption))
    private fun incident(outcome: LivePlaybackInterruptionOutcome = LivePlaybackInterruptionOutcome.RECOVERED,
        duration: Long = 2_000, network: Long = 0, errors: Int = 0) = LivePlaybackInterruption(
        duration, network, 0, 0, duration - network, 0, outcome, errorCount = errors)

    @Test fun oneWeakChannelDoesNotPenalizeAnotherOrCaptionModeOrFormat() {
        val ledger = StabilityLedger()
        val weak = ledger.update(key(), StabilityEvidence(false, lowBuffer = 5), now)
        assertEquals(40, weak.score)
        assertEquals(StabilityRecommendation.MAXIMUM, weak.recommendation)
        for (different in listOf(key("8"), key(caption = true), key(format = "m3u8"), key(host = "other.test"))) {
            assertNull(ledger.update(different, StabilityEvidence(false), now).score)
        }
        assertEquals(40, ledger.update(key(), StabilityEvidence(false), now).priorScore)
    }

    @Test fun weakChannelNeedsEvidenceAndScoreDecaysWithTime() {
        val ledger = StabilityLedger()
        assertNull(ledger.update(key(), StabilityEvidence(false, lowBuffer = 1), now).score)
        assertEquals(64, ledger.update(key(), StabilityEvidence(false, lowBuffer = 2), now).score)
        val later = ledger.update(key(), StabilityEvidence(false, lowBuffer = 3), now + StabilityLedger.HALF_LIFE)
        assertEquals(28, later.score)
        assertEquals(StabilityRecommendation.MAXIMUM, later.recommendation)
        assertNull(ledger.update(key(), StabilityEvidence(false), now + StabilityLedger.HALF_LIFE + StabilityLedger.TTL + 1).score)
    }

    @Test fun stableCreditRequiresActualValidatedProgressAndCleanSession() {
        val ledger = StabilityLedger()
        assertEquals(40, ledger.update(key(), StabilityEvidence(false, lowBuffer = 5), now).score)
        assertEquals(40, ledger.update(key(), StabilityEvidence(false, validPlayMs = 600_000, ambiguous = 1), now).score)
        assertEquals(40, ledger.update(key(), StabilityEvidence(false, validPlayMs = 119_999), now).score)
        assertEquals(52, ledger.update(key(), StabilityEvidence(false, validPlayMs = 240_000), now).score)
        assertEquals(StabilityRecommendation.NORMAL, ledger.update(key("other"), StabilityEvidence(false, validPlayMs = 120_000), now).recommendation)
    }

    @Test fun providerCountsDistinctChannelsOnlyAndNetworkHasOwnSignal() {
        val ledger = StabilityLedger()
        val first = ledger.update(key(), StabilityEvidence(false, server5xx = 50, lastServer5xxAtMs = now), now)
        assertEquals(1, first.provider5xxChannels); assertNull(first.score)
        assertEquals(1, ledger.update(key(caption = true), StabilityEvidence(true, server5xx = 1, lastServer5xxAtMs = now), now).provider5xxChannels)
        val second = ledger.update(key("8"), StabilityEvidence(false, server5xx = 1, offline = 1, lastServer5xxAtMs = now, lastOfflineAtMs = now), now)
        assertEquals(2, second.provider5xxChannels); assertTrue(second.recentOffline); assertNull(second.score)
        val expired = ledger.update(key(), StabilityEvidence(false), now + StabilityLedger.EVENT_WINDOW_MS + 1)
        assertEquals(0, expired.provider5xxChannels); assertFalse(expired.recentOffline)
    }

    @Test fun endpointKeysExcludeCredentialsAndReportsCanRemainAnonymous() {
        val a = key()
        val b = requireNotNull(StabilityIdentity.from("https://EXAMPLE.test:443/live/other/secret/7.ts?token=hidden", "7", false))
        assertEquals(a, b)
        assertTrue(listOf(a.endpoint, a.channel, a.profile).all { it.matches(Regex("[a-f0-9]{64}")) })
        assertNull(StabilityIdentity.from("file:///local/7.ts", "7", false))
    }

    @Test fun collectorSeparatesLowBufferAndOutputWithAvailableData() {
        val e = StabilityEvidenceCollector(true) { now }
        e.connectionChanged(StabilityConnection.VALIDATED)
        e.begin(LivePlaybackInterruptionTrigger.BUFFERING, 200); e.end(incident())
        e.begin(LivePlaybackInterruptionTrigger.OUTPUT_STALLED, 6_000); e.end(incident())
        e.begin(LivePlaybackInterruptionTrigger.BUFFERING, null); e.end(incident())
        assertEquals(StabilityEvidence(true, lowBuffer = 1, outputWithBuffer = 1, ambiguous = 1, lowBufferPoints = 12.0, lowBufferPointsAtMs = now), e.snapshot())
    }

    @Test fun unvalidatedOfflineAndInterruptedNetworkNeverBecomeChannelPenalty() {
        val e = StabilityEvidenceCollector(false) { now }
        e.begin(LivePlaybackInterruptionTrigger.BUFFERING, 0); e.end(incident())
        e.connectionChanged(StabilityConnection.VALIDATED)
        e.begin(LivePlaybackInterruptionTrigger.BUFFERING, 10)
        e.connectionChanged(StabilityConnection.OFFLINE); e.connectionChanged(StabilityConnection.OFFLINE)
        e.connectionChanged(StabilityConnection.VALIDATED); e.end(incident(network = 1000))
        assertEquals(0, e.snapshot().lowBuffer)
        assertEquals(1, e.snapshot().offline); assertEquals(2, e.snapshot().ambiguous)
    }

    @Test fun accessThrottleAndHttpErrorsAreSeparateAndNotDoubleCounted() {
        val e = StabilityEvidenceCollector(false) { now }
        e.connectionChanged(StabilityConnection.VALIDATED)
        e.begin(LivePlaybackInterruptionTrigger.BUFFERING, 0)
        e.error(403); e.end(incident(errors = 1))
        e.error(429); e.error(458); e.error(503); e.error(null)
        e.connectionChanged(StabilityConnection.UNKNOWN); e.error(503)
        assertEquals(StabilityEvidence(false, access = 1, rateLimited = 2, server5xx = 1, ambiguous = 2, lastServer5xxAtMs = now), e.snapshot())
    }

    @Test fun cancelledShortAndStartupBufferAreNotLearnedAsWeakness() {
        var time = 0L
        val session = LivePlaybackHealthSession({ time }, stabilityIdentity = key())
        session.stabilityConnectionChanged(StabilityConnection.VALIDATED)
        session.buffering(0); time += 12_000; session.bufferEnded(); session.observeOutput(true)
        session.buffering(0); time += 63; session.finish()
        assertEquals(0, session.snapshot().stabilityEvidence!!.lowBuffer)
    }

    @Test fun healthCollectsAllIncidentsNotJustSixAndOnlySubmitsOnce() {
        var time = 0L; var submitted = 0
        val sink = StabilityMemorySink { _, evidence, callback ->
            submitted++; assertEquals(11, evidence.lowBuffer)
            callback(StabilityMemoryResult(StabilityMemoryStatus.SAVED, score = 40)); true
        }
        val session = LivePlaybackHealthSession({ time }, stabilityIdentity = key(), memorySink = sink)
        session.stabilityConnectionChanged(StabilityConnection.VALIDATED)
        session.observeOutput(true)
        repeat(11) { time += 1000; session.buffering(157); time += 2000; session.bufferEnded(); session.observeOutput(true) }
        session.finish(); session.finish()
        assertEquals(6, session.snapshot().interruptions.size)
        assertEquals(11, session.snapshot().stabilityEvidence!!.lowBuffer)
        assertEquals(1, submitted); assertEquals(40, session.snapshot().stabilityMemory!!.score)
    }

    @Test fun progressExcludesLongGapsSuspensionAndUnknownNetwork() {
        val e = StabilityEvidenceCollector(false) { now }
        e.progress(0); e.progress(1000)
        e.connectionChanged(StabilityConnection.VALIDATED)
        e.progress(2000); e.progress(3000); e.progress(9000); e.resetProgress(); e.progress(10000); e.progress(11000)
        assertEquals(2000L, e.snapshot().validPlayMs)
    }

    @Test fun roundTripRestoresChannelHistoryAndRejectsTruncationAndTrailingData() {
        val ledger = StabilityLedger()
        ledger.update(key(), StabilityEvidence(false, lowBuffer = 5, server5xx = 1, offline = 1, lastServer5xxAtMs = now, lastOfflineAtMs = now), now)
        val out = ByteArrayOutputStream(); StabilityLedgerCodec.write(out, ledger.state())
        val bytes = out.toByteArray()
        val restored = StabilityLedger(StabilityLedgerCodec.read(ByteArrayInputStream(bytes)))
        assertEquals(40, restored.update(key(), StabilityEvidence(false), now).priorScore)
        assertEquals(1, restored.update(key(), StabilityEvidence(false), now).provider5xxChannels)
        for (bad in listOf(bytes.copyOf(8), bytes + byteArrayOf(1))) {
            assertTrue(runCatching { StabilityLedgerCodec.read(ByteArrayInputStream(bad)) }.isFailure)
        }
    }

    @Test fun longSelectionDoesNotMakeOldFailuresRecentAtFinish() {
        var wall = now
        val e = StabilityEvidenceCollector(false) { wall }
        e.connectionChanged(StabilityConnection.VALIDATED)
        repeat(5) { e.begin(LivePlaybackInterruptionTrigger.BUFFERING, 0); e.end(incident()) }
        e.error(503); e.connectionChanged(StabilityConnection.OFFLINE)
        wall += StabilityLedger.HALF_LIFE * 4
        val result = StabilityLedger().update(key(), e.snapshot(), wall)
        assertNull(result.score); assertEquals(0, result.provider5xxChannels); assertFalse(result.recentOffline)
    }

    @Test fun boundedStorageAndClockRollback() {
        val ledger = StabilityLedger()
        repeat(200) { i -> ledger.update(key("$i"), StabilityEvidence(false, lowBuffer = 5, server5xx = 1, lastServer5xxAtMs = now + i), now + i) }
        assertEquals(128, ledger.state().profiles.size); assertEquals(64, ledger.state().serverEvents.size)
        val out = ByteArrayOutputStream(); StabilityLedgerCodec.write(out, ledger.state())
        assertTrue(out.size() <= StabilityLedgerCodec.MAX_BYTES)
        assertNull(ledger.update(key("199"), StabilityEvidence(false), now - 1).score)
    }

    @Test fun weakScoreSurvivesLongIdleAndLegacyCodecWithoutRefreshingTtl() {
        val ledger = StabilityLedger()
        ledger.update(key(), StabilityEvidence(false, validPlayMs = 701_677, lowBuffer = 9,
            lowBufferPoints = 57.0, lowBufferPointsAtMs = now), now)
        val bytes = ByteArrayOutputStream().also { StabilityLedgerCodec.write(it, ledger.state()) }.toByteArray()
        val stored = StabilityLedgerCodec.read(ByteArrayInputStream(bytes))
        val restored = StabilityLedger(stored)
        for (elapsed in listOf(0L, 30 * 60_000L, StabilityLedger.HALF_LIFE,
            12 * 60 * 60_000L, StabilityLedger.TTL)) {
            val result = restored.lookup(key(), now + elapsed)
            assertEquals(StabilityRecommendation.HIGH, result.recommendation)
            assertEquals(StabilityLookupReason.AVAILABLE, result.lookupReason)
        }
        assertEquals(stored, restored.state())
        assertEquals(StabilityLookupReason.EXPIRED, restored.lookup(key(), now + StabilityLedger.TTL + 1).lookupReason)
    }

    @Test fun onlyCleanPlaybackCanClearRetainedHighBeforeExpiry() {
        val ledger = StabilityLedger()
        ledger.update(key(), StabilityEvidence(false, validPlayMs = 700_000, lowBuffer = 5), now)
        val later = now + StabilityLedger.HALF_LIFE
        assertEquals(64, ledger.lookup(key(), later).score)
        assertEquals(StabilityRecommendation.HIGH, ledger.update(key(), StabilityEvidence(false,
            validPlayMs = 600_000, access = 1), later).recommendation)
        assertEquals(StabilityRecommendation.HIGH, ledger.update(key(), StabilityEvidence(false,
            validPlayMs = 119_999), later).recommendation)
        assertEquals(76, ledger.update(key(), StabilityEvidence(false, validPlayMs = 240_000), later).score)
        assertEquals(StabilityRecommendation.NORMAL, ledger.update(key(), StabilityEvidence(false,
            validPlayMs = 240_000), later + 240_000).recommendation)
    }

    @Test fun idleTimeDoesNotRetainProviderOrNetworkWarningsForTwoHours() {
        val ledger = StabilityLedger()
        ledger.update(key(), StabilityEvidence(false, lowBuffer = 5, server5xx = 1, offline = 1,
            lastServer5xxAtMs = now, lastOfflineAtMs = now), now)
        val later = ledger.lookup(key(), now + StabilityLedger.EVENT_WINDOW_MS + 1)
        assertEquals(0, later.provider5xxChannels)
        assertFalse(later.recentOffline)
        assertTrue(later.recommendation in listOf(StabilityRecommendation.HIGH, StabilityRecommendation.MAXIMUM))
    }

    @Test fun lookupDistinguishesAbsenceExpirationClockAndInsufficientEvidence() {
        val ledger = StabilityLedger()
        assertEquals(StabilityLookupReason.NO_RECORD, ledger.lookup(key(), now).lookupReason)
        ledger.update(key(), StabilityEvidence(false, lowBuffer = 1), now)
        assertEquals(StabilityLookupReason.INSUFFICIENT_EVIDENCE, ledger.lookup(key(), now).lookupReason)
        assertEquals(StabilityLookupReason.CLOCK_ROLLBACK, ledger.lookup(key(), now - 1).lookupReason)
        assertEquals(StabilityLookupReason.EXPIRED, ledger.lookup(key(), now + StabilityLedger.TTL + 1).lookupReason)
        val unclear = StabilityLedger(StabilityLedgerState(mapOf(key().profile to StabilityRisk(30.0, 600_000, now))))
        assertEquals(StabilityLookupReason.INCONCLUSIVE_SCORE, unclear.lookup(key(), now).lookupReason)
    }

}