package mnstudio.apps.mnstreamx.domain.performance

import mnstudio.apps.mnstreamx.domain.diagnostics.DiagnosticReport
import mnstudio.apps.mnstreamx.domain.diagnostics.DiagnosticSource
import mnstudio.apps.mnstreamx.domain.model.HomeLanguage
import mnstudio.apps.mnstreamx.testing.diagnosticSnapshot
import org.junit.Assert.*
import org.junit.Test

class LiveStabilityTelemetryTest {
    @Test fun periodicSingleMissesDoNotBecomeInterruptions() {
        var now = 0L
        val session = LivePlaybackHealthSession({ now })
        session.observeOutput(true)
        repeat(701) {
            now += 10_000; session.observeOutput(false)
            now += 1_000; session.observeOutput(true)
        }
        val result = session.snapshot()
        assertEquals(0, result.interruptionCount)
        assertEquals(701, result.stability!!.clearedSuspects)
    }

    @Test fun sustainedStallIsConfirmedOnlyOnceAndRecovers() {
        var now = 0L
        val session = LivePlaybackHealthSession({ now })
        session.observeOutput(true)
        repeat(2) { now += 1_000; session.observeOutput(false) }
        assertEquals(0, session.snapshot().interruptionCount)
        now += 1_000; session.observeOutput(false)
        assertEquals(1, session.snapshot().interruptionCount)
        now += 1_000; session.observeOutput(false)
        now += 1_000; session.observeOutput(true)
        val result = session.snapshot()
        assertEquals(1, result.interruptionCount)
        assertEquals(1, result.stability!!.confirmedOutputStalls)
        assertEquals(LivePlaybackInterruptionOutcome.RECOVERED, result.interruptions.single().outcome)
    }

    @Test fun pauseAndAttemptResetCannotCarrySuspicions() {
        var now = 0L
        val session = LivePlaybackHealthSession({ now })
        session.observeOutput(true)
        now += 1_000; session.observeOutput(false)
        session.playbackSuspended()
        now += 1_000; session.observeOutput(true)
        now += 1_000; session.observeOutput(false)
        session.newTransferAttempt()
        now += 1_000; session.observeOutput(false)
        now += 1_000; session.observeOutput(false)
        assertEquals(0, session.snapshot().interruptionCount)
    }

    @Test fun realBufferingAndErrorsRemainImmediate() {
        var now = 0L
        val session = LivePlaybackHealthSession({ now })
        session.observeOutput(true)
        now += 10; session.buffering()
        assertEquals(1, session.snapshot().interruptionCount)
        now += 10; session.bufferEnded(); session.observeOutput(true)
        now += 10; session.error()
        assertEquals(2, session.snapshot().interruptionCount)
    }

    @Test fun threeRapidSamplesOrOneDelayedSampleAreNotEnough() {
        val probe = LiveOutputProbe()
        assertEquals(LiveOutputProbe.Observation.NONE, probe.sample(0, false))
        assertEquals(LiveOutputProbe.Observation.NONE, probe.sample(1, false))
        assertEquals(LiveOutputProbe.Observation.NONE, probe.sample(2, false))
        assertEquals(LiveOutputProbe.Observation.CONFIRMED, probe.sample(2000, false))
        probe.reset()
        assertEquals(LiveOutputProbe.Observation.NONE, probe.sample(3000, false))
        assertEquals(LiveOutputProbe.Observation.NONE, probe.sample(10000, false))
        assertEquals(LiveOutputProbe.Observation.CLEARED, probe.sample(11000, true))
    }

    @Test fun overlappingTransfersCountUnionAndIgnoreIdleAndLateCallbacks() {
        var now = 0L
        val meter = LiveTransferMeter { now }
        meter.start(); meter.bytes(100_000)
        now = 500; meter.start(); meter.bytes(200_000)
        now = 1000; meter.end()
        now = 1500; meter.end()
        now = 9000
        assertEquals(LiveTransferMeter.Snapshot(300_000, 1500), meter.snapshot())
        meter.start(); now = 10000; meter.close()
        meter.bytes(100); meter.start(); meter.end()
        now = 20000
        assertEquals(LiveTransferMeter.Snapshot(300_000, 2500), meter.snapshot())
    }

    @Test fun lastAttemptIsIsolatedAndFinishedSessionFreezes() {
        var now = 0L
        val session = LivePlaybackHealthSession({ now })
        val old = session.newTransferAttempt()
        old.start(); old.bytes(100_000); now = 1000
        val current = session.newTransferAttempt()
        old.bytes(5000); old.end()
        current.start(); current.bytes(1_000_000)
        session.sampleBuffer(9000, 4000)
        now = 2000; session.sampleBuffer(5000, 4000)
        session.finish(); current.bytes(5000); now = 9000
        val summary = session.snapshot().stability!!
        assertEquals(1_000_000L, summary.transferBytes)
        assertEquals(1000L, summary.transferActiveMs)
        assertEquals(8000L, summary.activeTransferKbps)
        assertEquals(5000L, summary.bufferMinMs)
        assertEquals(9000L, summary.bufferMaxMs)
        assertEquals(5000L, summary.bufferLastMs)
    }

    @Test fun missingBitrateAndInsufficientTransferTimeStayUnknown() {
        val value = LiveStabilitySummary(transferBytes = 10, transferActiveMs = 999)
        assertNull(value.activeTransferKbps)
        assertNull(value.declaredBitrateKbps)
        val session = LivePlaybackHealthSession({ 0L })
        session.sampleBuffer(-1, -1)
        assertEquals(0, session.snapshot().stability!!.bufferSamples)
    }
    @Test fun reportExposesNumbersInAllLanguagesWithoutCaptionChanges() {
        var now = 0L
        val session = LivePlaybackHealthSession({ now })
        val meter = session.newTransferAttempt()
        meter.start(); meter.bytes(1_000_000)
        now += 1_000; meter.end()
        session.observeOutput(true)
        session.sampleBuffer(8000, 4000)
        now += 1_000; session.observeOutput(false)
        now += 1_000; session.observeOutput(true)
        val snapshot = diagnosticSnapshot().copy(liveHealth = List(8) { session.snapshot() })
        for (language in HomeLanguage.entries) {
            val report = DiagnosticReport.build(snapshot, DiagnosticSource.XTREAM, null,
                emptyList(), emptyList(), language)
            assertEquals(8, Regex("LIVE_OUTPUT_PROBE [|] cleared=1 [|] confirmed=0").findAll(report).count())
            assertTrue(report.contains("LIVE_BUFFER_LEVEL | n=1 | min_ms=8000"))
            assertTrue(report.contains("active_kbps=8000 | declared_kbps=4000"))
            assertTrue(report.toByteArray().size <= DiagnosticReport.MAX_BYTES)
        }
    }
}