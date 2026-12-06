package mnstudio.apps.mnstreamx.player.caption

import org.junit.Assert.*
import org.junit.Test

class ResidentPerformanceWireTest {
    @Test fun packetPolicyAndDeadlineDetailsCarryNoFreeText() {
        assertNotNull(PolishCaptionWire.performanceLine("RESIDENT_PCM | 0 ms | window_ms=500,tap_capacity=24,service_capacity=32"))
        assertNotNull(PolishCaptionWire.performanceLine("RESIDENT_DEADLINE | 4250 ms | kind=MEDIA_AGE,value=4250,limit=4000"))
        assertNull(PolishCaptionWire.performanceLine("RESIDENT_DEADLINE | 4250 ms | kind=private,value=4250,limit=4000"))
        assertNull(PolishCaptionWire.performanceLine("RESIDENT_PCM | 0 ms | window_ms=500,tap_capacity=24,service_capacity=32,text=private"))
    }
    @Test fun audioInactivityCrossesIpcAsAFixedReasonAndANumericWait() {
        assertNotNull(PolishCaptionWire.performanceLine("RESIDENT_STOP | 0 ms | reason=audio_wait"))
        assertNotNull(PolishCaptionWire.performanceLine("RESIDENT_AUDIO_WAIT | 12000 ms | wait_ms=12000"))
        assertNull(PolishCaptionWire.performanceLine("RESIDENT_AUDIO_WAIT | 12000 ms | wait_ms=private"))
        assertNull(PolishCaptionWire.performanceLine("RESIDENT_AUDIO_WAIT | 12000 ms | wait_ms=12000,text=private"))
    }
    @Test fun onlyNumericResidentMeasurementsAndFixedStopReasonsCanCrossTheProcessBoundary() {
        assertNotNull(PolishCaptionWire.performanceLine("RESIDENT_MEMORY | 0 ms | rss_mb=432,pss_mb=319,hwm_mb=433,peak_pss_mb=320"))
        assertNotNull(PolishCaptionWire.performanceLine("RESIDENT_GUARD | 0 ms | reason=projected_rss"))
        assertNotNull(PolishCaptionWire.performanceLine("RESIDENT_LAG | 976 ms | age_ms=3200,text_ms=976"))
        assertNotNull(PolishCaptionWire.performanceLine("RESIDENT_STOP | 0 ms | reason=memory"))
        assertNull(PolishCaptionWire.performanceLine("RESIDENT_STOP | 0 ms | reason=private_text"))
        assertNull(PolishCaptionWire.performanceLine("RESIDENT_LAG | 900000 ms | age_ms=3200,text_ms=976"))
        assertNull(PolishCaptionWire.performanceLine("RESIDENT_LAG | 976 ms | age_ms=private,text_ms=976"))
    }
    @Test fun countsSurviveWhileUnknownKeysAndPrivateDetailsAreRejected() {
        val lines = listOf(
            "RESIDENT_WORK_TOTAL | 0 ms | audio_ms=600000,speech_ms=220000,text_ms=100000",
            "RESIDENT_CUES_TOTAL | 0 ms | attempts=120,accepted=110,rejected=10,queue_drop=0",
            "RESIDENT_FLOW_TOTAL | 0 ms | reset=0,missing_ms=0,epoch_drop=0",
            "RESIDENT_AGE_TOTAL | 0 ms | n=110,start_max_ms=4200,end_max_ms=1500")
        lines.forEach { assertNotNull(PolishCaptionWire.summaryLine(it)) }
        assertNull(PolishCaptionWire.summaryLine("RESIDENT_CUES_TOTAL | 0 ms | text=private"))
        assertNull(PolishCaptionWire.summaryLine("RESIDENT_UNKNOWN_TOTAL | 0 ms | attempts=1"))
    }
}