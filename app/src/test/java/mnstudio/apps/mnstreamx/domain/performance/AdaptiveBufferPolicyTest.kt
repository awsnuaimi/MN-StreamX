package mnstudio.apps.mnstreamx.domain.performance

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test
import mnstudio.apps.mnstreamx.domain.diagnostics.*
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.model.HomeLanguage
import mnstudio.apps.mnstreamx.testing.diagnosticSnapshot

class AdaptiveBufferPolicyTest {
    private val now = 20_000_000L
    private val mib = BufferResources.MIB
    private val ample = BufferResources(800 * mib, 150 * mib, false, 100 * mib)
    private fun key(id: String = "7", caption: Boolean = true, format: String = "ts") =
        requireNotNull(StabilityIdentity.from("https://unit.test/live/user/pass/$id.$format", id, caption))
    private fun learned(recommendation: StabilityRecommendation, score: Int? = null) =
        StabilityMemoryResult(StabilityMemoryStatus.ACTIVE, score = score, recommendation = recommendation)

    @Test fun weakChannelReceivesHighWhileStableAndUnknownStayNormal() {
        val ledger = StabilityLedger()
        ledger.update(key(), StabilityEvidence(true, validPlayMs = 700_000, lowBuffer = 9,
            lowBufferPoints = 57.0, lowBufferPointsAtMs = now), now)
        ledger.update(key("8"), StabilityEvidence(true, validPlayMs = 2_000_000), now)
        val weak = AdaptiveBufferDecision.select(true, ledger.lookup(key(), now), ample)
        assertEquals(43, weak.snapshot().priorScore)
        assertEquals(LiveBufferProfile.HIGH, weak.profile())
        assertEquals(LiveBufferProfile.NORMAL, AdaptiveBufferDecision.select(true, ledger.lookup(key("8"), now), ample).profile())
        assertEquals(LiveBufferProfile.NORMAL, AdaptiveBufferDecision.select(true, ledger.lookup(key("9"), now), ample).profile())
    }

    @Test fun lookupDoesNotMutateOrRefreshExpiration() {
        val ledger = StabilityLedger()
        ledger.update(key(), StabilityEvidence(true, lowBuffer = 5, validPlayMs = 600_000), now)
        val original = ledger.state()
        assertEquals(64, ledger.lookup(key(), now + StabilityLedger.HALF_LIFE).score)
        assertEquals(StabilityRecommendation.HIGH, ledger.lookup(key(), now + StabilityLedger.HALF_LIFE).recommendation)
        assertNull(ledger.lookup(key(), now + StabilityLedger.TTL + 1).score)
        assertNull(ledger.lookup(key(), now - 1).score)
        assertEquals(original, ledger.state())
    }

    @Test fun restoredLedgerMaintainsIsolationOfCaptionAndFormat() {
        val ledger = StabilityLedger()
        ledger.update(key(), StabilityEvidence(true, lowBuffer = 5), now)
        val bytes = ByteArrayOutputStream().also { StabilityLedgerCodec.write(it, ledger.state()) }.toByteArray()
        val restored = StabilityLedgerCodec.read(ByteArrayInputStream(bytes))
        assertEquals(StabilityRecommendation.MAXIMUM, StabilityLedger.recommendation(restored, key(), now).recommendation)
        assertNull(StabilityLedger.recommendation(restored, key(caption = false), now).score)
        assertNull(StabilityLedger.recommendation(restored, key(format = "m3u8"), now).score)
    }

    @Test fun unknownUnidentifiedAndLoadingMemoryNeverActivateAdaptive() {
        val loading = AdaptiveBufferDecision.select(true, null, ample)
        assertEquals(LiveBufferProfile.NORMAL, loading.profile())
        assertEquals(BufferDecisionReason.MEMORY_LOADING, loading.snapshot().reason)
        val unknown = AdaptiveBufferDecision.select(true, learned(StabilityRecommendation.UNKNOWN, 70), ample)
        assertEquals(BufferDecisionReason.NO_EVIDENCE, unknown.snapshot().reason)
        assertEquals(LiveBufferProfile.NORMAL, unknown.profile())
        assertEquals(BufferDecisionReason.UNIDENTIFIED, AdaptiveBufferDecision.select(false, null, ample).snapshot().reason)
    }

    @Test fun initialGuardRejectsLowMemoryOrUnknownResources() {
        val high = learned(StabilityRecommendation.HIGH, 43)
        for (resource in listOf(null, ample.copy(lowMemory = true), ample.copy(availableBytes = 383 * mib),
            ample.copy(heapHeadroomBytes = 31 * mib), ample.copy(lowThresholdBytes = 700 * mib))) {
            val decision = AdaptiveBufferDecision.select(true, high, resource)
            assertEquals(LiveBufferProfile.HIGH, decision.snapshot().requested)
            assertEquals(LiveBufferProfile.NORMAL, decision.profile())
            assertTrue(decision.snapshot().downgraded)
            assertEquals(LiveBufferProfile.NORMAL, decision.snapshot().initial)
        }
        assertTrue(BufferResources(384 * mib, 256 * mib, false, 32 * mib).allowsAdaptive())
    }

    @Test fun liveDowngradeIsStickyUntilNextSelection() {
        val risk = learned(StabilityRecommendation.MAXIMUM, 40)
        val decision = AdaptiveBufferDecision.select(true, risk, ample)
        assertEquals(LiveBufferProfile.MAXIMUM, decision.profile())
        decision.checkResources(ample.copy(lowMemory = true))
        decision.checkResources(ample)
        assertEquals(LiveBufferProfile.NORMAL, decision.profile())
        assertEquals(BufferDecisionReason.RESOURCE_GUARD, decision.snapshot().reason)
        assertEquals(LiveBufferProfile.MAXIMUM, decision.snapshot().initial)
        assertEquals(LiveBufferProfile.MAXIMUM, AdaptiveBufferDecision.select(true, risk, ample).profile())
    }

    @Test fun loaderUsesHysteresisAndSpeedWithoutIncreasingByteTarget() {
        val profile = LiveBufferProfile.HIGH
        val cap = (24 * mib).toInt()
        fun load(ms: Long, speed: Float = 1f, bytes: Int = 0, prior: Boolean = false) =
            AdaptiveBufferLoading.shouldLoad(ms * 1000, speed, bytes, cap, profile, prior)
        assertTrue(load(11_999)); assertFalse(load(12_000))
        assertTrue(load(24_999, prior = true)); assertFalse(load(25_000, prior = true))
        assertTrue(load(17_999, speed = 1.5f)); assertFalse(load(18_000, speed = 1.5f))
        assertFalse(load(1_000, bytes = cap)); assertTrue(load(499, bytes = cap))
        assertFalse(load(500, bytes = cap)); assertTrue(load(1_000, bytes = cap - 1))
    }

    @Test fun profilesMaintainOrderingAndOriginalDefaults() {
        assertEquals(listOf(500, 8_000, 20_000, 3_000, 5_000, 8_000), LiveBufferProfile.NORMAL.let {
            listOf(it.startMs, it.minMs, it.maxMs, it.resumeMs, it.repeatMs, it.frequentMs) })
        for (p in LiveBufferProfile.entries) {
            assertTrue(p.startMs <= p.resumeMs && p.resumeMs <= p.repeatMs && p.repeatMs <= p.frequentMs)
            assertTrue(p.frequentMs <= p.minMs && p.minMs <= p.maxMs)
        }
    }

    @Test fun healthSnapshotReportsGuardOutcomeWithoutIdentifiers() {
        val decision = AdaptiveBufferDecision.select(true, learned(StabilityRecommendation.HIGH, 43), ample)
        val session = LivePlaybackHealthSession({ 0L }, stabilityIdentity = key(), bufferDecision = decision)
        assertEquals(LiveBufferProfile.HIGH, session.snapshot().bufferDecision!!.effective)
        decision.checkResources(null)
        session.finish()
        val result = session.snapshot().bufferDecision!!
        assertEquals(LiveBufferProfile.NORMAL, result.effective)
        assertTrue(result.downgraded)
        assertFalse(result.toString().contains(key().profile))
    }

    @Test fun profileReportRetainsCaptionAndMemoryLinesInThreeLanguages() {
        val d = AdaptiveBufferDecision.select(true, learned(StabilityRecommendation.HIGH, 43), ample)
        val session = LivePlaybackHealthSession({ 0L }, stabilityIdentity = key(), bufferDecision = d)
        val live = session.snapshot()
        d.checkResources(null)
        val downgraded = session.snapshot()
        val snapshot = diagnosticSnapshot().copy(liveHealth = List(4) { live } + List(4) { downgraded })
        try {
            CaptionDiagnosticJournal.clear()
            repeat(96) { CaptionDiagnosticJournal.record("CAPTION_LATENCY", 18_000, "audio_ms=8000,speech_ms=12000,text_ms=6000") }
            for (lang in HomeLanguage.entries) {
                val report = DiagnosticReport.build(snapshot, DiagnosticSource.XTREAM, null, emptyList(), emptyList(), lang)
                assertEquals(8, Regex("LIVE_BUFFER_PROFILE [|]").findAll(report).count())
                assertEquals(8, Regex("LIVE_STABILITY_MEMORY [|]").findAll(report).count())
                assertEquals(96, Regex("CAPTION_LATENCY [|]").findAll(report).count())
                assertTrue(report.contains("requested=HIGH | initial=HIGH | effective=HIGH"))
                assertTrue(report.contains("requested=HIGH | initial=HIGH | effective=NORMAL | reason=RESOURCE_GUARD"))
                assertTrue(report.contains("start_ms=1500 | min_ms=12000 | max_ms=25000"))
                assertTrue(report.contains("resume_ms=5000/8000/10000 | target_mib=24"))
                assertFalse(report.contains(key().profile)); assertFalse(report.contains("unit.test"))
                assertTrue(report.toByteArray().size <= DiagnosticReport.MAX_BYTES)
            }
        } finally { CaptionDiagnosticJournal.clear() }
    }

    @Test fun retainedHighIsAppliedAndUnknownReasonsReachExportedReport() {
        val ledger = StabilityLedger()
        ledger.update(key(), StabilityEvidence(true, lowBuffer = 5, validPlayMs = 600_000), now)
        val later = now + StabilityLedger.HALF_LIFE
        val high = AdaptiveBufferDecision.select(true, ledger.lookup(key(), later), ample)
        assertEquals(LiveBufferProfile.HIGH, high.profile())
        assertEquals(BufferDecisionReason.LEARNED_WEAK, high.snapshot().reason)
        val missing = AdaptiveBufferDecision.select(true, ledger.lookup(key("other"), later), ample)
        val expired = AdaptiveBufferDecision.select(true, ledger.lookup(key(), now + StabilityLedger.TTL + 1), ample)
        val clock = AdaptiveBufferDecision.select(true, ledger.lookup(key(), now - 1), ample)
        val lowEvidence = StabilityLedger().apply { update(key(), StabilityEvidence(true, lowBuffer = 1), now) }
        val insufficient = AdaptiveBufferDecision.select(true, lowEvidence.lookup(key(), now), ample)
        val decisions = listOf(high, missing, expired, clock, insufficient)
        assertTrue(decisions.drop(1).all { it.profile() == LiveBufferProfile.NORMAL })
        val snapshot = diagnosticSnapshot().copy(liveHealth = decisions.map {
            LivePlaybackHealthSession({ 0L }, stabilityIdentity = key(), bufferDecision = it).snapshot()
        })
        for (lang in HomeLanguage.entries) {
            val report = DiagnosticReport.build(snapshot, DiagnosticSource.XTREAM, null, emptyList(), emptyList(), lang)
            for (reason in listOf("LEARNED_WEAK", "NO_RECORD", "EXPIRED", "CLOCK_ROLLBACK", "INSUFFICIENT_EVIDENCE")) {
                assertTrue(report.contains("reason=$reason"))
            }
            assertFalse(report.contains(key().profile))
            assertTrue(report.toByteArray().size <= DiagnosticReport.MAX_BYTES)
        }
    }

}