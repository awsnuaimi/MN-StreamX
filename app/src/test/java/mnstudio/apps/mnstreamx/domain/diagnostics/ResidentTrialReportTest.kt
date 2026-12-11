package mnstudio.apps.mnstreamx.domain.diagnostics

import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.HomeLanguage
import mnstudio.apps.mnstreamx.testing.diagnosticSnapshot
import org.junit.Assert.*
import org.junit.Test

class ResidentTrialReportTest {
    @Test fun savedBoundedSegmentationUsesFixedNumericFieldsOnly() {
        val row = ResidentTrialSnapshot(ResidentTrialPhase.STOPPED, ResidentTrialStage.INFERENCE, 0,
            liveValidation = true, segmentationBounded = true, naturalCuts = 2, acousticCuts = 1,
            forcedCuts = 3, forcedEmpty = 1, maxUtteranceMs = 6100, timestampRepairs = 2)
        val lines = ResidentTrialReport.lines(row, false)
        assertTrue(lines.contains("RESIDENT_LAST_SEGMENTS | policy=bounded_v1,natural=2,acoustic=1,forced=3,empty=1"))
        assertTrue(lines.contains("RESIDENT_LAST_SEGMENT_TIMING | max_ms=6100,timestamp_repairs=2,target_ms=6000"))
        assertFalse(ResidentTrialReport.lines(row.copy(segmentationBounded = false), false).any { it.contains("LAST_SEGMENT") })
    }
    @Test fun failedDeadlineDetailsAreSeparateFromTheAgesOfPreviouslyAcceptedCues() {
        val record = ResidentTrialSnapshot(ResidentTrialPhase.STOPPED, ResidentTrialStage.INFERENCE, 0,
            reason = ResidentTrialReason.LAG, endAgeMs = 3601, speechMs = 7000, textMs = 1400,
            deadlineKind = CaptionDeadlineKind.UTTERANCE_LENGTH, deadlineValue = 9000, deadlineLimit = 8000)
        val rows = ResidentTrialReport.lines(record, false)
        assertTrue(rows.contains("RESIDENT_LAST_TIMING | speech_ms=7000,text_ms=1400"))
        assertTrue(rows.contains("RESIDENT_LAST_DEADLINE | kind=UTTERANCE_LENGTH,value=9000,limit=8000"))
        assertTrue(rows.any { it.contains("end_max_ms=3601") })
    }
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
    @Test fun activationRefusalIsExportedEvenWhenNoInferenceAttemptWasEverRecorded() {
        val activation = ResidentActivationSnapshot(ResidentActivationState.REFUSED,
            ResidentActivationReason.BUDGETED_CONTROL_MISSING, 1796500000000, 137101)
        val rows = ResidentTrialReport.lines(null, false, activation)
        assertTrue(rows.contains("RESIDENT_ACTIVATION | state=REFUSED,reason=BUDGETED_CONTROL_MISSING"))
        assertTrue(rows.contains("RESIDENT_LAST | state=NOT_RECORDED"))
        val snapshot = diagnosticSnapshot().copy(residentActivation = activation)
        val report = ResidentTrialReport.build(snapshot, DiagnosticSource.NONE, null, emptyList(), emptyList(), HomeLanguage.GERMAN)
        assertTrue(report.contains("RESIDENT_ACTIVATION_BUILD | version_code=137101"))
    }
}
