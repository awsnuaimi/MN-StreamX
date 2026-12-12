package mnstudio.apps.mnstreamx.domain.performance

import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.diagnostics.*
import mnstudio.apps.mnstreamx.domain.model.HomeLanguage
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPhase
import mnstudio.apps.mnstreamx.testing.diagnosticSnapshot
import org.junit.Assert.*
import org.junit.Test

class LiveStreamTelemetryTest {
    @Test fun activeBodyGapsExcludeIdleBetweenTransfers() {
        var now = 0L
        val meter = LiveTransferMeter { now }
        meter.start(); meter.bytes(100)
        now = 2_500; meter.bytes(100)
        now = 3_000; meter.end()
        now = 30_000; meter.start()
        now = 31_000; meter.bytes(100)
        now = 35_000
        assertEquals(4_000L, meter.detailSnapshot().openGapMs)
        assertEquals(1, meter.detailSnapshot().gapCount)
        meter.end()
        assertEquals(LiveTransportDetail(2, 6_500, 4_000), meter.detailSnapshot())
    }

    @Test fun overlappingBodiesAndRetirementDoNotDuplicateGaps() {
        var now = 0L
        val meter = LiveTransferMeter { now }
        meter.start(); meter.bytes(100)
        now = 1_000; meter.start()
        now = 2_000; meter.end()
        now = 3_000; meter.close()
        now = 10_000; meter.bytes(10); meter.end(); meter.start()
        assertEquals(LiveTransportDetail(1, 3_000, 3_000), meter.detailSnapshot())
        assertEquals(3_000L, meter.snapshot().activeMs)
    }

    @Test fun headerWaitsRemainSeparateFromBodyActivity() {
        val meter = LiveTransferMeter { 0L }
        meter.responseHeaders(8_500); meter.responseHeaders(100)
        meter.endedWithoutHeaders(12_000)
        meter.close(); meter.responseHeaders(99_000); meter.endedWithoutHeaders(99_000)
        val result = meter.detailSnapshot()
        assertEquals(2, result.headersCount)
        assertEquals(8_500L, result.headersMaxMs)
        assertEquals(1, result.noHeadersCount)
        assertEquals(12_000L, result.noHeadersMaxMs)
        assertEquals(0, result.gapCount)
    }

    @Test fun sampleProgressAndDrainAreIndependentOfOutputProbe() {
        val meter = LiveStreamTelemetry(0L)
        meter.sample(0, 0, 5_000, true, false, false, null)
        meter.sample(1_000, 1_000, 4_000, true, false, false, null)
        meter.sample(2_000, 2_000, 6_000, true, false, true, null)
        val d = meter.snapshot(null)
        assertEquals(2_000L, d.progressMs)
        assertEquals(2_000L, d.observedMs)
        assertEquals(1, d.drainSamples)
        assertEquals(1_000L, d.maxDrainMs)
        assertEquals(1_000L, d.maxDrainRateMsPerSec)
    }

    @Test fun pauseSeekAndLongSamplingGapCannotInflateProgress() {
        val meter = LiveStreamTelemetry(0L)
        meter.sample(0, 0, 5_000, true, false, false, null)
        meter.sample(1_000, 10_000, 3_000, true, false, false, null) // discontinuity
        meter.sample(2_000, 10_000, 2_000, false, true, true, null)
        meter.sample(3_000, 11_000, 2_000, true, false, true, null)
        meter.sample(100_000, 108_000, 2_000, true, false, true, null)
        meter.resetSample()
        meter.sample(101_000, 109_000, 2_000, true, false, true, null)
        meter.sample(102_000, 110_000, 1_000, true, false, true, null)
        val d = meter.snapshot(null)
        assertEquals(1_000L, d.progressMs)
        assertEquals(4_000L, d.observedMs)
        assertEquals(1, d.drainSamples)
    }

    @Test fun staleOrFutureAllocatorSnapshotsAreNotCounted() {
        val meter = LiveStreamTelemetry(0L)
        val target = 24 * 1024 * 1024
        meter.sample(1_000, 1_000, 1_000, true, false, false, LiveLoadObservation(1_000, target, false))
        meter.sample(2_000, 2_000, 500, true, true, true, LiveLoadObservation(2_000, target - 1, true))
        meter.sample(5_000, 3_000, 50, false, true, true, LiveLoadObservation(2_000, target + 1, false))
        meter.sample(6_000, 3_000, 50, false, true, false, LiveLoadObservation(7_000, target + 1, false))
        val d = meter.snapshot(null)
        assertEquals(2, d.allocationSamples)
        assertEquals(target, d.allocatedPeakBytes)
        assertEquals(target - 1, d.allocatedLastBytes)
        assertEquals(1, d.atTargetSamples)
        assertEquals(1, d.loadStoppedLowSamples)
        assertEquals(1, d.loadRequestedSamples)
        assertEquals(2, d.lowLoadingSamples)
        assertEquals(2, d.lowIdleSamples)
        assertEquals(3, d.bufferingSamples)
    }

    @Test fun bufferingContextCapturesOnlyPostStartOnsetsAndFreshAllocation() {
        var now = 0L
        val session = LivePlaybackHealthSession({ now })
        val meter = session.newTransferAttempt(); meter.start(); meter.bytes(100)
        session.buffering(0, true); session.bufferEnded() // startup, excluded
        session.observeOutput(true)
        now = 3_000
        session.buffering(50, true, LiveLoadObservation(now, 24 * 1024 * 1024, false))
        session.buffering(20, true) // same incident, no duplicate
        meter.bytes(100); session.bufferEnded(); session.observeOutput(true)
        now = 4_000
        session.buffering(100, null, LiveLoadObservation(0, 24 * 1024 * 1024, false))
        val d = session.snapshot().streamDetail!!
        assertEquals(2, d.bufferOnsets)
        assertEquals(2, d.onsetLowBuffer)
        assertEquals(2, d.onsetActiveBody)
        assertEquals(1, d.onsetBodyGap)
        assertEquals(1, d.onsetAtTarget)
        assertEquals(1, d.onsetLoadStopped)
        assertEquals(1, d.onsetUnknownAlloc)
        assertEquals(1, d.onsetLoading)
        assertEquals(1, d.onsetUnknownLoading)
    }

    @Test fun streamFormatIsHintOnlyAndDoesNotReturnPrivateUrl() {
        assertEquals(LiveStreamFormatHint.TS, LiveStreamFormatHint.from("https://unit.test/user/secret/7.ts"))
        assertEquals(LiveStreamFormatHint.HLS, LiveStreamFormatHint.from("https://unit.test/live?output=m3u8"))
        assertEquals(LiveStreamFormatHint.DASH, LiveStreamFormatHint.from("https://unit.test/7.mpd"))
        assertEquals(LiveStreamFormatHint.UNKNOWN, LiveStreamFormatHint.from("https://unit.test/path?secret=ts"))
        assertEquals(LiveStreamFormatHint.UNKNOWN, LiveStreamFormatHint.from("not a url"))
    }

    @Test fun recoveryCountsTransitionsAndErrorsEvenBeforeFirstFrame() {
        val session = LivePlaybackHealthSession({ 0L })
        session.recoveryChanged(LiveRecoveryPhase.WAITING_NETWORK)
        session.recoveryChanged(LiveRecoveryPhase.WAITING_NETWORK)
        session.recoveryChanged(LiveRecoveryPhase.SCHEDULED)
        session.recoveryChanged(LiveRecoveryPhase.CONNECTING)
        session.error(details = LivePlaybackError(LivePlaybackErrorOrigin.WATCHDOG, 2002, null, true))
        session.error(details = LivePlaybackError(LivePlaybackErrorOrigin.NETWORK_TIMEOUT, 2002, null, true))
        session.error(details = LivePlaybackError(LivePlaybackErrorOrigin.PLAYER, 2004, 403, false))
        session.recoveryChanged(LiveRecoveryPhase.FAILED)
        val detail = session.snapshot().streamDetail!!
        assertEquals(1, detail.waitingNetwork)
        assertEquals(1, detail.scheduled)
        assertEquals(1, detail.connecting)
        assertEquals(1, detail.failed)
        assertEquals(1, detail.watchdogErrors)
        assertEquals(1, detail.networkTimeoutErrors)
        assertEquals(1, detail.nonRetryableErrors)
        assertEquals(0, session.snapshot().interruptionCount)
    }

    @Test fun newAttemptAndFinishedSessionIsolateSamplesAndTransport() {
        var now = 0L
        val session = LivePlaybackHealthSession({ now })
        val old = session.newTransferAttempt(); old.start(); old.bytes(100)
        session.sampleStream(0, 2_000, true, false, true, null)
        now = 1_000; session.sampleStream(1_000, 1_000, true, false, true, null)
        now = 2_000; val next = session.newTransferAttempt()
        old.responseHeaders(99_000)
        next.responseHeaders(3_000)
        session.sampleStream(0, 3_000, true, false, true, null)
        now = 3_000; session.sampleStream(1_000, 2_000, true, false, true, null)
        session.finish()
        val frozen = session.snapshot().streamDetail!!
        now = 30_000; next.responseHeaders(90_000)
        session.sampleStream(2_000, 2_000, true, false, true, null)
        session.recoveryChanged(LiveRecoveryPhase.FAILED)
        assertEquals(2_000L, frozen.progressMs)
        assertEquals(3_000L, frozen.transport!!.headersMaxMs)
        assertEquals(frozen, session.snapshot().streamDetail)
    }

    @Test fun reportRetainsAdvancedSummariesAndCaptionRowsUnderPressure() {
        val error = LivePlaybackInterruptionError(
            LivePlaybackError(LivePlaybackErrorOrigin.NETWORK_TIMEOUT, 2002, 503, true),
            604_800_000L, LivePlaybackErrorStage.WAITING_NETWORK, 1_000_000)
        val incident = LivePlaybackInterruption(604_800_000L, 604_800_000L, 0, 0, 0, 1_000_000,
            LivePlaybackInterruptionOutcome.RECOVERED, errorCount = 1_000_000, errors = List(3) { error })
        val detail = LiveStreamDetail(format = LiveStreamFormatHint.HLS,
            transport = LiveTransportDetail(100, 50_000, 8_000, 2_000, 100, 12_000, 2, 8_000),
            samples = 100, progressMs = 90_000, allocationSamples = 100, allocatedPeakBytes = 24 * 1024 * 1024)
        val live = LivePlaybackHealthSummary(604_800_000L, 604_800_000L, 1_000_000,
            604_800_000L, 604_800_000L, 1_000_000, 1_000_000, true, 1_000_000,
            List(6) { incident }, LiveStabilitySummary(), StabilityEvidence(true), StabilityMemoryResult(StabilityMemoryStatus.SAVED),
            LiveBufferDecisionSnapshot(43, LiveBufferProfile.HIGH, LiveBufferProfile.HIGH, BufferDecisionReason.LEARNED_WEAK, false), detail,
            HlsLiveEdgeDetail(confirmed = true, windowMs = 60_000, targetSegmentMs = 6_000,
                reason = HlsEdgeReason.SEEK_REQUESTED, extraMs = 6_000, offsetLastMs = 24_000),
            LiveFormatDetail(LiveFormatCapabilities.BOTH, LiveStreamFormatHint.TS, LiveStreamFormatHint.TS,
                LiveStreamFormatHint.HLS, LiveFormatReason.SOURCE_ENDED, 1, 2, null,
                LiveFormatBlock.NONE, true, true),
            LiveWatchdogBlocker.values().associateWith { 1_000_000 })
        val events = List(64) { DiagnosticEvent(it.toLong(), Long.MAX_VALUE, DiagnosticArea.CONNECTION, DiagnosticIssue.TLS) }
        val recorder = PerformanceRecorder { 0L }
        PerformanceStage.entries.filter { it != PerformanceStage.NAV_COMPOSE }.forEach { recorder.recordMillis(it, 600_000) }
        PerformanceScreen.entries.forEach { recorder.recordMillis(PerformanceStage.NAV_COMPOSE, 600_000, screen = it) }
        val snapshot = diagnosticSnapshot().copy(liveHealth = List(8) { live.copy(preferences = LiveStabilityPreferences(), runtimeRetryRequests = 1,
                starvationQualifiedSamples = 100, starvationEarlyRequests = 1,
                allocatorLifecycle = LiveAllocatorLifecycleSnapshot(starts = 100, resets = 99,
                    firstLoadLastBytes = 1_000_000, afterLastBytes = 0), terminalIdleMs = 100_000) }, performance = recorder.snapshot(),
            liveSettings = LiveStabilityPreferences(LiveFormatPreferenceMode.PREFER_HLS, LiveBufferPreferenceMode.MAXIMUM, false, true),
            longLiveSelections = List(4) { LiveLongSelectionSummary(14_400_000, 14_380_000, 1, 1, 1, LiveStreamFormatHint.TS, 0) },
            runtimeFaults = List(8) { LiveRuntimeFault(1_800_000_000_000L, LiveRuntimeCause.ILLEGAL_STATE,
                LiveRuntimeState.BUFFERING, 310_000, false, true, true, true, true, LiveRuntimeCodec.HEVC) },
            formatAudit = FormatAuditSnapshot(events = List(32) { index ->
                FormatAuditEvent(1_800_000_000_000L + index, FormatAuditKind.STARTED,
                    LiveStreamFormatHint.TS, LiveStreamFormatHint.HLS, LiveFormatReason.SOURCE_ENDED,
                    trialAtMs = 1_800_000_000_000L + index, eligibleErrors = 1_000_000)
            }), appStorage = AppStorageBreakdown(AppStorageArea.values().associateWith { 1_000_000_000L }, 4096, true,
                AppStorageDetail.values().associateWith { 1_000_000_000L }))
        try {
            CaptionDiagnosticJournal.clear()
            repeat(96) { CaptionDiagnosticJournal.record("CAPTION_LATENCY", 18_000, "a".repeat(64)) }
            val totals = listOf("DIRECT_TOTAL", "DIRECT_LOSS_TOTAL", "DIRECT_AUDIO_TOTAL", "DIRECT_TIMING_TOTAL",
                "DIRECT_INPUT_TOTAL", "DIRECT_COVERAGE_TOTAL", "DIRECT_VOSK_TOTAL", "DIRECT_WARM_TOTAL",
                "DIRECT_TRIAL_TOTAL", "DIRECT_THREE_TOTAL", "DIRECT_FOUR_TOTAL", "DIRECT_SIX_TOTAL",
                "DIRECT_DISCARD_TOTAL", "DIRECT_SIGNAL_TOTAL", "DIRECT_FRESH_TOTAL", "DIRECT_BUDGET_TOTAL",
                "DIRECT_MT_OPEN_TOTAL", "DIRECT_MT_RUN_TOTAL", "DIRECT_MT_JVM_TOTAL", "DIRECT_VOCAB_TOTAL",
                "DIRECT_SHARED_TOTAL", "DIRECT_THREADS_TOTAL", "DIRECT_THREAD_TIMING_TOTAL",
                "RESIDENT_WORK_TOTAL", "RESIDENT_CUES_TOTAL", "RESIDENT_FLOW_TOTAL", "RESIDENT_AGE_TOTAL")
            totals.forEach { CaptionDiagnosticJournal.record(it, 0, "a".repeat(96)) }
            for (lang in HomeLanguage.entries) {
                val report = DiagnosticReport.build(snapshot, DiagnosticSource.XTREAM, null, emptyList(), events, lang)
                for (marker in listOf("LIVE_FORMAT_CAPABILITIES", "LIVE_FORMAT_SELECTION", "LIVE_FORMAT_FALLBACK", "LIVE_FORMAT_MEMORY", "LIVE_STREAM_FORMAT", "LIVE_DATA_GAP", "LIVE_HTTP_HEADERS", "LIVE_ACTIVE_PLAY_TIME",
                    "LIVE_BUFFER_DRAIN", "LIVE_BUFFER_ALLOCATED", "LIVE_LOADING_STATE", "LIVE_BUFFERING_CONTEXT", "LIVE_RECOVERY_DECISION", "LIVE_BUFFER_PROFILE",
                    "LIVE_TIMELINE_INTEGRITY", "LIVE_READ_DEMAND", "LIVE_ERROR_CLASS", "LIVE_HLS_TIMELINE", "LIVE_EDGE_OFFSET", "LIVE_WINDOW_DISTANCE", "LIVE_HLS_PLAYLIST_REFRESH", "LIVE_HLS_SEGMENT_INTERVAL", "LIVE_HLS_LOAD_WAIT", "LIVE_WATCHDOG_BLOCKER")) {
                    assertEquals("$lang: $marker", 8, Regex("$marker [|]").findAll(report).count())
                }
                assertEquals(96, Regex("CAPTION_LATENCY [|]").findAll(report).count())
                totals.forEach { assertTrue("$lang: $it", report.contains("$it |")) }
                assertTrue(report.contains("LIVE_FORMAT_HISTORY |"))
                assertTrue("$lang: S8.4 schema marker", report.contains("LIVE_STABILITY_SCHEMA | S8.4 | format_audit=true | storage_scan=true"))
                assertEquals(8, Regex("LIVE_BUFFER_INTEGRITY_GUARD [|]").findAll(report).count())
                for (marker in listOf("LIVE_SELECTION_TIME", "LIVE_RUNTIME_RECOVERY", "LIVE_ALLOCATOR_LIFECYCLE")) {
                    assertEquals("$lang: $marker", 8, Regex("$marker [|]").findAll(report).count())
                }
                assertTrue(report.contains("APP_STORAGE_BREAKDOWN |"))
                assertTrue(report.contains("APP_STORAGE_DETAILS |"))
                assertTrue(report.contains("LIVE_STABILITY_SETTINGS | status=AVAILABLE | format=PREFER_HLS | buffer=MAXIMUM | fallback=false | reconnect=true"))
                assertEquals(4, Regex("LIVE_LONG_SELECTION [|]").findAll(report).count())
                assertEquals(8, Regex("LIVE_RUNTIME_CHECK [|]").findAll(report).count())
                assertEquals(8, Regex("LIVE_SELECTION_SETTINGS [|]").findAll(report).count())
                assertTrue(report.contains("LIVE_FORMAT_MEMORY_READ |"))
                assertTrue(report.contains("hint=HLS"))
                assertTrue(report.contains("peak_sample_bytes=25165824"))
                assertTrue(report.toByteArray().size <= DiagnosticReport.MAX_BYTES)
            }
        } finally { CaptionDiagnosticJournal.clear() }
    }

    @Test fun completedPostHeaderTimingIsIndependentAndFrozenOnRetirement() {
        val meter = LiveTransferMeter { 0L }
        meter.responseHeaders(90)
        meter.afterHeadersCompleted(11_000)
        meter.afterHeadersCompleted(50)
        meter.close(); meter.afterHeadersCompleted(99_000)
        assertEquals(1, meter.detailSnapshot().headersCount)
        assertEquals(90L, meter.detailSnapshot().headersMaxMs)
        assertEquals(2, meter.detailSnapshot().afterHeadersCount)
        assertEquals(11_000L, meter.detailSnapshot().afterHeadersMaxMs)
    }

    @Test fun policyEventsAreBoundedToSession() {
        val session = LivePlaybackHealthSession({ 0L })
        session.recoveryPolicy(mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPolicyEvent.STABLE_RESET)
        session.recoveryPolicy(mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPolicyEvent.WINDOW_PRIORITY)
        session.finish()
        session.recoveryPolicy(mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPolicyEvent.WINDOW_PRIORITY)
        assertEquals(1, session.snapshot().streamDetail!!.stableResets)
        assertEquals(1, session.snapshot().streamDetail!!.windowPriorityRequests)
    }
}
