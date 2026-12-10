package mnstudio.apps.mnstreamx.player.caption

import org.junit.Assert.*
import org.junit.Test

class PolishCaptionPerformanceFormatTest {
    @Test fun endpointAndBoundaryCountsAreAcceptedWithoutTranscriptFields() {
        assertEquals(Triple("DIRECT_ENDPOINTS", 0L, "ready=2,overflow=0"),
            PolishCaptionWire.performanceLine("DIRECT_ENDPOINTS | 0 ms | ready=2,overflow=0"))
        assertEquals(Triple("DIRECT_BOUNDARIES", 0L, "separated=2"),
            PolishCaptionWire.performanceLine("DIRECT_BOUNDARIES | 0 ms | separated=2"))
    }
    @Test fun endpointDiagnosticsRejectTextAndOutOfBudgetCounters() {
        for (detail in listOf("ready=7,overflow=0", "ready=2,overflow=private",
            "ready=2,overflow=0,text=private", "ready=2,overflow=1000")) {
            assertNull(PolishCaptionWire.performanceLine("DIRECT_ENDPOINTS | 0 ms | $detail"))
        }
        assertNull(PolishCaptionWire.performanceLine("DIRECT_BOUNDARIES | 0 ms | separated=private"))
    }
    @Test fun admissionAndReclaimDiagnosticsCrossProcessBoundaryWithoutContent() {
        for (line in listOf(
            "DIRECT_ADMISSION | 0 ms | mode=SINGLE,polls=0,free_mb=329,required_mb=288",
            "DIRECT_RECLAIM_PHASE | 200 ms | stage=ADMISSION,ok=true",
            "DIRECT_RECLAIM_FREE | 0 ms | before_mb=300,after_mb=329",
            "DIRECT_RECLAIM_RSS | 0 ms | before_mb=61,after_mb=60",
            "DIRECT_MEMORY_PHASE | 0 ms | stage=ADMISSION,extra_mb=256,reason=FREE")) {
            assertNotNull(PolishCaptionWire.performanceLine(line))
            assertNull(PolishCaptionWire.performanceLine("$line,text=private"))
        }
        assertNull(PolishCaptionWire.performanceLine("DIRECT_ADMISSION | 0 ms | mode=SINGLE,polls=5,free_mb=329,required_mb=288"))
    }
}
