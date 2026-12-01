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
    @Before fun prepare() = CaptionDiagnosticJournal.clear()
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

    @Test fun arbitraryTextIsNotImportedIntoHostDiagnostics() {
        val data = Bundle().apply { putStringArrayList("captionPerformance", arrayListOf(
            "CAPTION_SKIP | 0 ms | reason=private_text",
            "CAPTION_BATCH | 0 ms | windows=1,dropped=0,audio_ms=1500,source=private",
            "CAPTION_SKIP | 9999 ms | reason=stale_after_decode")) }
        PolishCaptionWire.readPerformance(data)
        assertEquals(listOf("CAPTION_SKIP | 9999 ms | reason=stale_after_decode"),
            CaptionDiagnosticJournal.snapshot())
    }
}