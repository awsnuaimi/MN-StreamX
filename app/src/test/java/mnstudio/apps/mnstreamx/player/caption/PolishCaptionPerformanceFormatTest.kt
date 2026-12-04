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
}