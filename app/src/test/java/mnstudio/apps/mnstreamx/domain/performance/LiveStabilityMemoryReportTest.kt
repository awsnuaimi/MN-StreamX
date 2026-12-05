package mnstudio.apps.mnstreamx.domain.performance

import mnstudio.apps.mnstreamx.domain.diagnostics.*
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPhase
import mnstudio.apps.mnstreamx.domain.model.HomeLanguage
import mnstudio.apps.mnstreamx.testing.diagnosticSnapshot
import org.junit.Assert.*
import org.junit.Test

class LiveStabilityMemoryReportTest {
    @Test fun exportsObservationsAndRecommendationInThreeLanguagesWithoutIdentifiers() {
        var time = 0L
        val key = requireNotNull(StabilityIdentity.from("https://private.example/live/private-user/private-secret/7.ts", "7", true))
        val sink = StabilityMemorySink { _, _, done ->
            done(StabilityMemoryResult(StabilityMemoryStatus.SAVED, 64, 40, StabilityRecommendation.MAXIMUM, 2, true)); true
        }
        val session = LivePlaybackHealthSession({ time }, stabilityIdentity = key, memorySink = sink, captionTap = true)
        session.stabilityConnectionChanged(StabilityConnection.VALIDATED)
        session.observeOutput(true)
        repeat(11) { time += 1000; session.buffering(157); time += 2000; session.bufferEnded(); session.observeOutput(true) }
        session.finish()
        val snapshot = diagnosticSnapshot().copy(liveHealth = List(8) { session.snapshot() })
        for (language in HomeLanguage.entries) {
            val report = DiagnosticReport.build(snapshot, DiagnosticSource.XTREAM, null, emptyList(), emptyList(), language)
            assertEquals(8, Regex("LIVE_STABILITY_OBSERVATION [|] caption_tap=true").findAll(report).count())
            assertTrue(report.contains("low_buffer=11"))
            assertTrue(report.contains("score=40 | recommend=MAXIMUM"))
            assertTrue(report.contains("provider_5xx_channels=2 | recent_offline=true"))
            assertFalse(report.contains("private.example")); assertFalse(report.contains("private-user"))
            assertFalse(report.contains("private-secret")); assertFalse(report.contains(key.profile))
            assertTrue(report.toByteArray().size <= DiagnosticReport.MAX_BYTES)
        }
    }

    @Test fun eightBusySessionsAndFullCaptionJournalFitPortableReport() {
        val error = LivePlaybackInterruptionError(
            LivePlaybackError(LivePlaybackErrorOrigin.NETWORK_TIMEOUT, 2002, 503, true),
            604_800_000L, LivePlaybackErrorStage.WAITING_NETWORK, 1_000_000)
        val interruption = LivePlaybackInterruption(604_800_000L, 604_800_000L, 0, 0, 0,
            1_000_000, LivePlaybackInterruptionOutcome.RECOVERED, errorCount = 1_000_000,
            errors = List(3) { error })
        val live = LivePlaybackHealthSummary(604_800_000L, 604_800_000L, 1_000_000,
            604_800_000L, 604_800_000L, 1_000_000, 1_000_000, true, 1_000_000,
            List(6) { interruption }, LiveStabilitySummary(1_000_000, 1_000_000, 1_000_000,
                604_800_000L, 604_800_000L, 604_800_000L, 1_000_000L, 1_000_000_000_000L, 604_800_000L),
            StabilityEvidence(true, 604_800_000L, 1_000_000, 1_000_000, 1_000_000, 1_000_000,
                1_000_000, 1_000_000, 1_000_000), StabilityMemoryResult(StabilityMemoryStatus.SAVED,
                100, 40, StabilityRecommendation.MAXIMUM, 64, true), LiveBufferDecisionSnapshot(43, LiveBufferProfile.HIGH, LiveBufferProfile.HIGH, BufferDecisionReason.LEARNED_WEAK, false))
        val events = List(64) { DiagnosticEvent(it.toLong(), Long.MAX_VALUE, DiagnosticArea.CONNECTION,
            DiagnosticIssue.TLS, "a".repeat(64), 1_000_000, 599) }
        val checks = List(12) { DiagnosticCheck(DiagnosticArea.SERIES_CATALOG, DiagnosticStatus.NOTICE,
            DiagnosticIssue.LIMIT, 200, 120_000L, 20_000) }
        val recorder = PerformanceRecorder { 0L }
        PerformanceStage.entries.filter { it != PerformanceStage.NAV_COMPOSE }.forEach { recorder.recordMillis(it, 600_000) }
        PerformanceScreen.entries.forEach { recorder.recordMillis(PerformanceStage.NAV_COMPOSE, 600_000, screen = it) }
        val archived = LivePlaybackHistoryEntry(Long.MAX_VALUE, Long.MAX_VALUE,
            LivePlaybackInterruptionTrigger.PLAYER_ERROR, LiveRecoveryPhase.WAITING_NETWORK, false, interruption)
        val snapshot = diagnosticSnapshot().copy(liveHealth = List(8) { live }, performance = recorder.snapshot(),
            savedLiveInterruptions = List(12) { archived })
        try {
            CaptionDiagnosticJournal.clear()
            repeat(96) { CaptionDiagnosticJournal.record("C".repeat(32), 600_000, "a".repeat(64)) }
            for (language in HomeLanguage.entries) {
                val report = DiagnosticReport.build(snapshot, DiagnosticSource.XTREAM, null, checks, events, language)
                assertEquals(8, Regex("LIVE_STABILITY_MEMORY [|]").findAll(report).count())
                assertEquals(96, Regex("C".repeat(32)).findAll(report).count())
                assertEquals(8, Regex("LIVE_BUFFER_PROFILE [|]").findAll(report).count())
                assertTrue(report.toByteArray().size <= DiagnosticReport.MAX_BYTES)
            }
        } finally { CaptionDiagnosticJournal.clear() }
    }
}