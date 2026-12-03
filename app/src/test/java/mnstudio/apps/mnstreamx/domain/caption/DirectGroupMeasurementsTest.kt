package mnstudio.apps.mnstreamx.domain.caption

import org.junit.Test

class DirectGroupMeasurementsTest {
    @Test fun recordsOnlyFullSizedCompletedGroups() {
        val metrics = DirectGroupMeasurements()
        metrics.observe(3, 6000, 15000, 2)
        metrics.observe(4, 8000, 17000, 3)
        metrics.observe(6, 12000, 22000, 4)
        metrics.observe(3, 2000, 4000, 1)
        metrics.observe(2, 4000, 6000, 1)
        metrics.observe(6, 12000, 0, 1)
        check(metrics.snapshot(3) == DirectGroupMeasurements.Measurement(1, 6000, 15000, 2))
        check(metrics.snapshot(4) == DirectGroupMeasurements.Measurement(1, 8000, 17000, 3))
        check(metrics.snapshot(6) == DirectGroupMeasurements.Measurement(1, 12000, 22000, 4))
    }
    @Test fun usesWeightedAudioAndWallTotals() {
        val metrics = DirectGroupMeasurements()
        metrics.observe(4, 8000, 17000, 3)
        metrics.observe(4, 7400, 19000, 0)
        check(metrics.snapshot(4) == DirectGroupMeasurements.Measurement(2, 15400, 36000, 3))
    }
    @Test fun allSizeSummariesSurviveJournalRotation() {
        CaptionDiagnosticJournal.clear()
        try {
            val metrics = DirectGroupMeasurements()
            metrics.observe(3, 6000, 15000, 2)
            metrics.record()
            repeat(120) { CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=speech_empty") }
            check(CaptionDiagnosticJournal.summaries().size == 3)
            check(CaptionDiagnosticJournal.summaries().any { it ==
                "DIRECT_THREE_TOTAL | 0 ms | n=1,audio_ms=6000,wall_ms=15000,ready=2" })
        } finally { CaptionDiagnosticJournal.clear() }
    }
    @Test fun distinguishesActiveClosingAndFailedSendSamples() {
        val accounting = CaptionAudioAccounting()
        val one = AudioWindow(FloatArray(16000), 0)
        val two = AudioWindow(FloatArray(32000), 1_000_000)
        val three = AudioWindow(FloatArray(48000), 3_000_000)
        listOf(one, two, three).forEach(accounting::receive)
        accounting.undelivered(one)
        accounting.sendFailed(two)
        accounting.beginClosing()
        accounting.undelivered(three)
        check(accounting.snapshot() == CaptionAudioAccounting.Snapshot(3, 6000, 3, 6000))
        check(accounting.discardSnapshot() == CaptionAudioAccounting.Discard(1000, 3000, 2000))
    }
}.