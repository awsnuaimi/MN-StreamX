package mnstudio.apps.mnstreamx.domain.diagnostics

import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.HomeLanguage
import mnstudio.apps.mnstreamx.testing.diagnosticSnapshot
import org.junit.Assert.*
import org.junit.Test

class ResidentTrialReportTest {
    @Test fun theSavedBuildAndCancellationOriginAreExportedAsFixedFields() {
        val snapshot = ResidentTrialSnapshot(ResidentTrialPhase.CANCELLED, ResidentTrialStage.TEXT_LOAD, 0,
            buildCode = 136301, stopOrigin = CaptionStopOrigin.LIFECYCLE_STOPPED)
        val rows = ResidentTrialReport.lines(snapshot, false)
        assertTrue(rows.contains("RESIDENT_LAST_BUILD | version_code=136301"))
        assertTrue(rows.contains("RESIDENT_LAST_CANCEL | origin=LIFECYCLE_STOPPED"))
        val legacy = ResidentTrialReport.lines(snapshot.copy(buildCode = 0, stopOrigin = CaptionStopOrigin.UNKNOWN), false)
        assertTrue(legacy.contains("RESIDENT_LAST_BUILD | version_code=0"))
        assertTrue(legacy.contains("RESIDENT_LAST_CANCEL | origin=UNKNOWN"))
    }
    @Test fun savedAttemptIsExportedEvenAfterSessionMeasurementsAreCleared() {
        CaptionDiagnosticJournal.clear()
        val snapshot = diagnosticSnapshot().copy(residentCaption = ResidentTrialSnapshot(
            ResidentTrialPhase.STOPPED, ResidentTrialStage.VOICE_LOAD, 1796432400000,
            reason = ResidentTrialReason.MEMORY, consumed = true, refusal = ResidentTrialRefusal.PROJECTED_RSS),
            residentTrialArmed = false)
        val base = DiagnosticReport.build(snapshot, DiagnosticSource.NONE, null, emptyList(), emptyList(), HomeLanguage.ARABIC)
        val text = ResidentTrialReport.build(snapshot, DiagnosticSource.NONE, null, emptyList(), emptyList(), HomeLanguage.ARABIC)
        assertTrue(text.startsWith(base))
        assertTrue(text.contains("آخر محاولة محفوظة للمسار المقيم"))
        assertTrue(text.contains("phase=STOPPED,stage=VOICE_LOAD,reason=MEMORY"))
        assertTrue(text.contains("consumed=true,pcm=false,audio_ms=0"))
        assertTrue(text.contains("guard=PROJECTED_RSS"))
    }
    @Test fun anUnusedActivationIsNotReportedAsAnActiveCaptionProcess() {
        val rows = ResidentTrialReport.lines(null, true)
        assertEquals(listOf("RESIDENT_ARMED | pending=true", "RESIDENT_LAST | state=NOT_RECORDED"), rows)
    }
    @Test fun categoriesCannotCarryDialogueAndNumericOutputIsBounded() {
        val rows = ResidentTrialReport.lines(ResidentTrialSnapshot(ResidentTrialPhase.CANCELLED,
            ResidentTrialStage.WAIT_AUDIO, Long.MAX_VALUE, elapsedMs = Long.MIN_VALUE, rssKiB = Long.MAX_VALUE), false)
        assertTrue(rows.any { it.contains("elapsed_ms=0") })
        assertTrue(rows.any { it.contains("rss_kib=999999999999") })
        assertTrue(rows.all { it.length < 220 })
    }
}