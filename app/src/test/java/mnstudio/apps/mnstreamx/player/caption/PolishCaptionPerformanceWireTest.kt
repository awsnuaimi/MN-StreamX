package mnstudio.apps.mnstreamx.player.caption

import android.os.Bundle
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PolishCaptionPerformanceWireTest {
    @Test fun freshnessMeasurementsSurviveTransportWithoutImportingFreeText() {
        CaptionDiagnosticJournal.record("DIRECT_FRESH_TOTAL", 0, "groups=2,windows=4,audio_ms=8000")
        CaptionDiagnosticJournal.record("DIRECT_FRESH_DROP", 0, "count=2,audio_ms=4000")
        CaptionDiagnosticJournal.record("DIRECT_FRESH_DROP", 0, "count=2,audio_ms=private")
        val data = PolishCaptionWire.performance()
        CaptionDiagnosticJournal.clear()
        PolishCaptionWire.readPerformance(data)
        assertEquals(listOf("DIRECT_FRESH_TOTAL | 0 ms | groups=2,windows=4,audio_ms=8000"),
            CaptionDiagnosticJournal.summaries())
        assertTrue(CaptionDiagnosticJournal.snapshot().contains("DIRECT_FRESH_DROP | 0 ms | count=2,audio_ms=4000"))
        assertFalse(CaptionDiagnosticJournal.snapshot().any { it.contains("private") })
    }
    @Test fun phaseThirteenGateAndRejectionReasonsReachHostWithoutText() {
        PolishCaptionWire.resetPerformance()
        CaptionDiagnosticJournal.clear()
        CaptionDiagnosticJournal.record("DIRECT_SIGNAL_TOTAL", 0, "skipped=3,audio_ms=12000")
        CaptionDiagnosticJournal.record("VOSK_INPUT", 0, "reason=flat_pcm,audio_ms=4000")
        CaptionDiagnosticJournal.record("DIRECT_REJECT", 0, "reason=repetition")
        CaptionDiagnosticJournal.record("DIRECT_CUE_AGE", 0, "oldest_ms=21000,queue_ms=2500")
        CaptionDiagnosticJournal.record("DIRECT_REJECT", 0, "reason=private_words")
        val data = PolishCaptionWire.performance()
        CaptionDiagnosticJournal.clear()
        PolishCaptionWire.readPerformance(data)
        assertEquals(listOf("DIRECT_SIGNAL_TOTAL | 0 ms | skipped=3,audio_ms=12000"),
            CaptionDiagnosticJournal.summaries())
        assertTrue(CaptionDiagnosticJournal.snapshot().contains("VOSK_INPUT | 0 ms | reason=flat_pcm,audio_ms=4000"))
        assertTrue(CaptionDiagnosticJournal.snapshot().contains("DIRECT_REJECT | 0 ms | reason=repetition"))
        assertTrue(CaptionDiagnosticJournal.snapshot().contains("DIRECT_CUE_AGE | 0 ms | oldest_ms=21000,queue_ms=2500"))
        assertFalse(CaptionDiagnosticJournal.snapshot().any { it.contains("private_words") })
    }
    @Before fun prepare() {
        PolishCaptionWire.resetPerformance()
        CaptionDiagnosticJournal.clear()
    }
    @After fun cleanup() = CaptionDiagnosticJournal.clear()

    @Test fun workerPerformanceCanReachHostWithoutAnyNewCue() {
        CaptionDiagnosticJournal.record("CAPTION_BATCH", 0, "windows=3,dropped=2,audio_ms=4500")
        CaptionDiagnosticJournal.record("CAPTION_LATENCY", 13700, "audio_ms=4500,speech_ms=5100,text_ms=7900")
        val data = PolishCaptionWire.performance()
        CaptionDiagnosticJournal.clear()
        PolishCaptionWire.readPerformance(data)
        PolishCaptionWire.readPerformance(data)
        assertEquals(listOf("CAPTION_BATCH | 0 ms | windows=3,dropped=2,audio_ms=4500",
            "CAPTION_LATENCY | 13700 ms | audio_ms=4500,speech_ms=5100,text_ms=7900"),
            CaptionDiagnosticJournal.snapshot())
    }

    @Test fun directRouteAndBatchMeasurementsReachHost() {
        CaptionDiagnosticJournal.record("DIRECT_ROUTE", 0, "route=pl-ar")
        CaptionDiagnosticJournal.record("DIRECT_BATCH", 4400, "size=3")
        CaptionDiagnosticJournal.record("DIRECT_MEMORY", 0, "rss_mb=320,available_mb=600")
        CaptionDiagnosticJournal.record("DIRECT_DEADLINE", 12000, "reason=budget")
        CaptionDiagnosticJournal.record("DIRECT_BATCH", 1, "size=4")
        val data = PolishCaptionWire.performance()
        CaptionDiagnosticJournal.clear()
        PolishCaptionWire.readPerformance(data)
        assertEquals(listOf("DIRECT_ROUTE | 0 ms | route=pl-ar",
            "DIRECT_BATCH | 4400 ms | size=3",
            "DIRECT_MEMORY | 0 ms | rss_mb=320,available_mb=600",
            "DIRECT_DEADLINE | 12000 ms | reason=budget"), CaptionDiagnosticJournal.snapshot())
    }

    @Test fun terminalFailureAndRejectReasonsAreForwardedWithoutMessages() {
        CaptionDiagnosticJournal.record("CAPTION_FAILURE", 0, "type=IllegalStateException")
        CaptionDiagnosticJournal.record("DIRECT_REJECT", 0, "reason=no_eos")
        CaptionDiagnosticJournal.record("DIRECT_SCHEDULE", 0, "windows=3,audio_ms=6000,dropped=0")
        CaptionDiagnosticJournal.record("DIRECT_CUES", 0, "ready=2,stale=1,overflow=0")
        CaptionDiagnosticJournal.record("DIRECT_AUDIO_DROP", 0, "count=4")
        CaptionDiagnosticJournal.record("CAPTION_FAILURE", 0, "type=private_text")
        val data = PolishCaptionWire.performance()
        CaptionDiagnosticJournal.clear()
        PolishCaptionWire.readPerformance(data)
        assertEquals(5, CaptionDiagnosticJournal.snapshot().size)
        assertTrue(CaptionDiagnosticJournal.snapshot().first().endsWith("type=IllegalStateException"))
    }

    @Test fun cumulativeMeasurementsAreIndependentOfRecentEventsAndRejectText() {
        CaptionDiagnosticJournal.record("DIRECT_TOTAL", 0, "groups=4,audio_ms=24000,ready=3,stale=2")
        CaptionDiagnosticJournal.record("DIRECT_AUDIO_TOTAL", 0, "count=17")
        CaptionDiagnosticJournal.record("DIRECT_TIMING_TOTAL", 0, "n=4,wall_ms=60000,speech_ms=40000,text_ms=20000")
        val data = PolishCaptionWire.performance()
        CaptionDiagnosticJournal.clear()
        val rows = data.getStringArrayList("captionTotals")!!
        rows.add("DIRECT_LOSS_TOTAL | 0 ms | private_text")
        PolishCaptionWire.readPerformance(data)
        PolishCaptionWire.readPerformance(data)
        assertEquals(3, CaptionDiagnosticJournal.summaries().size)
        assertTrue(CaptionDiagnosticJournal.summaries().any { it.endsWith("count=17") })
        assertTrue(CaptionDiagnosticJournal.summaries().none { it.contains("private_text") })
        PolishCaptionWire.resetPerformance()
        assertTrue(CaptionDiagnosticJournal.summaries().isEmpty())
    }

    @Test fun arbitraryTextIsNotImportedIntoHostDiagnostics() {
        val data = Bundle().apply { putStringArrayList("captionPerformance", arrayListOf(
            "CAPTION_SKIP | 0 ms | reason=private_text",
            "CAPTION_BATCH | 0 ms | windows=1,dropped=0,audio_ms=1500,source=private",
            "CAPTION_SKIP | 9999 ms | reason=stale_after_decode")) }
        PolishCaptionWire.readPerformance(data)
        assertEquals(listOf("CAPTION_SKIP | 9999 ms | reason=stale_after_decode"),
            CaptionDiagnosticJournal.snapshot())
    }
    @Test fun phaseTenCoverageAndProfilesReachHost() {
        PolishCaptionWire.resetPerformance()
        CaptionDiagnosticJournal.record("DIRECT_SCHEDULE", 0, "windows=6,audio_ms=12000,dropped=1")
        CaptionDiagnosticJournal.record("DIRECT_STREAM", 8000, "windows=6,resets=1,segments=5")
        CaptionDiagnosticJournal.record("DIRECT_GROUP_POLICY", 0, "target=6,predict_ms=21000")
        CaptionDiagnosticJournal.record("VOSK_PROFILE", 2100, "stage=LOAD")
        CaptionDiagnosticJournal.record("DIRECT_TOKENIZER", 850, "stage=OPEN")
        CaptionDiagnosticJournal.record("DIRECT_INPUT_TOTAL", 0, "received=15,received_ms=30000,drop_ms=6000")
        CaptionDiagnosticJournal.record("DIRECT_COVERAGE_TOTAL", 0, "timed_ms=12000,pre_drop_ms=2000")
        val data = PolishCaptionWire.performance()
        CaptionDiagnosticJournal.clear()
        PolishCaptionWire.readPerformance(data)
        assertEquals(7, CaptionDiagnosticJournal.snapshot().size)
        assertEquals(2, CaptionDiagnosticJournal.summaries().size)
    }
    @Test fun phaseTwelveAllThirteenSummariesReachHost() {
        PolishCaptionWire.resetPerformance()
        val rows = linkedMapOf(
            "DIRECT_TOTAL" to "groups=4,audio_ms=24000,ready=3,stale=2",
            "DIRECT_LOSS_TOTAL" to "pre=0,rejected=0,overflow=0",
            "DIRECT_TIMING_TOTAL" to "n=4,wall_ms=60000,speech_ms=40000,text_ms=20000",
            "DIRECT_COVERAGE_TOTAL" to "timed_ms=12000,pre_drop_ms=2000",
            "DIRECT_VOSK_TOTAL" to "n=4,audio_ms=24000,decode_ms=20000,setup_ms=12000",
            "DIRECT_WARM_TOTAL" to "warm=1,speech_only=1",
            "DIRECT_TRIAL_TOTAL" to "target4=1,target6=0,full3=3,full4=1,full6=0",
            "DIRECT_INPUT_TOTAL" to "received=15,received_ms=30000,drop_ms=6000",
            "DIRECT_AUDIO_TOTAL" to "count=3",
            "DIRECT_THREE_TOTAL" to "n=2,audio_ms=12000,wall_ms=30000,ready=3",
            "DIRECT_FOUR_TOTAL" to "n=1,audio_ms=8000,wall_ms=17000,ready=2",
            "DIRECT_SIX_TOTAL" to "n=0,audio_ms=0,wall_ms=0,ready=0",
            "DIRECT_DISCARD_TOTAL" to "active_ms=4000,closing_ms=1000,send_fail_ms=1000"
        )
        rows.forEach { (key, value) -> CaptionDiagnosticJournal.record(key, 0, value) }
        val data = PolishCaptionWire.performance()
        CaptionDiagnosticJournal.clear()
        PolishCaptionWire.readPerformance(data)
        assertEquals(rows.map { (key, value) -> "$key | 0 ms | $value" },
            CaptionDiagnosticJournal.summaries())
    }

}