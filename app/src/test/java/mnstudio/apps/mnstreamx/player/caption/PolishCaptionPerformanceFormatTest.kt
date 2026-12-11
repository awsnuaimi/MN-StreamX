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
    @Test fun adaptiveBudgetCountsAreContentFreeAndBounded() {
        assertNotNull(PolishCaptionWire.summaryLine("DIRECT_BUDGET_TOTAL | 0 ms | speech_drop=4,text_drop=2"))
        assertNull(PolishCaptionWire.summaryLine("DIRECT_BUDGET_TOTAL | 0 ms | speech_drop=4,text_drop=2,text=private"))
        for (stage in listOf("DIRECT_SPEECH_BUDGET", "DIRECT_TEXT_BUDGET")) {
            assertNotNull(PolishCaptionWire.performanceLine("$stage | 0 ms | kept=1,dropped=2"))
            assertNull(PolishCaptionWire.performanceLine("$stage | 0 ms | kept=1,dropped=7"))
            assertNull(PolishCaptionWire.performanceLine("$stage | 0 ms | kept=1,dropped=2,text=private"))
        }
    }
    @Test fun liveEngineTotalsCrossProcessBoundaryWithoutContent() {
        for (line in listOf(
            "DIRECT_MT_OPEN_TOTAL | 0 ms | n=3,graph_ms=900,setup_ms=1500,check_ms=20",
            "DIRECT_MT_RUN_TOTAL | 0 ms | enc_ms=700,first_ms=300,past_ms=4500,steps=14",
            "DIRECT_MT_JVM_TOTAL | 0 ms | input_ms=4,copy_ms=8,select_ms=10,output_ms=3")) {
            assertNotNull(PolishCaptionWire.summaryLine(line))
            assertNull(PolishCaptionWire.summaryLine("$line,text=private"))
        }
    }
    @Test fun sharedRouteDiagnosticsAreStrictAndContentFree() {
        assertNotNull(PolishCaptionWire.performanceLine("DIRECT_SHARED_ROUTE | 23 ms | reason=QUALIFIED"))
        assertNull(PolishCaptionWire.performanceLine("DIRECT_SHARED_ROUTE | 0 ms | reason=private"))
        val line = "DIRECT_SHARED_TOTAL | 0 ms | mode=SHARED,shared=12,original=0,fallback=0,verify_ms=1500"
        assertNotNull(PolishCaptionWire.summaryLine(line))
        assertNull(PolishCaptionWire.summaryLine("$line,text=private"))
    }
    @org.junit.Test fun vocabularyTotalsAreStrictAndContentFree() {
        check(PolishCaptionWire.summaryLine("DIRECT_VOCAB_TOTAL | 0 ms | build=1,reuse=54,build_ms=800") != null)
        check(PolishCaptionWire.summaryLine("DIRECT_VOCAB_TOTAL | 0 ms | build=1,reuse=54,build_ms=800,text=secret") == null)
        check(PolishCaptionWire.summaryLine("DIRECT_VOCAB_TOTAL | 0 ms | build=-1,reuse=0,build_ms=0") == null)
    }
    @Test fun adaptiveThreadTotalsDoNotAcceptPrivateFieldsOrUnknownReasons() {
        val line = "DIRECT_THREADS_TOTAL | 0 ms | qualified=true,t1=2,t2=9,reason=BALANCED"
        assertNotNull(PolishCaptionWire.summaryLine(line))
        assertNull(PolishCaptionWire.summaryLine("$line,text=private"))
        assertNull(PolishCaptionWire.summaryLine(line.replace("BALANCED", "unknown")))
        assertNull(PolishCaptionWire.summaryLine(line.replace("t2=9", "t2=-1")))
    }
    @Test fun threadTimingTotalsSeparateCompletedWorkAndRejectUnexpectedContent() {
        val line = "DIRECT_THREAD_TIMING_TOTAL | 0 ms | t1_ok=2,t1_ms=18000,t2_ok=9,t2_ms=54000"
        assertNotNull(PolishCaptionWire.summaryLine(line))
        assertNull(PolishCaptionWire.summaryLine("$line,text=private"))
        assertNull(PolishCaptionWire.summaryLine(line.replace("t1_ok=2", "t1_ok=-2")))
    }
}
