package mnstudio.apps.mnstreamx.player.caption

import android.os.Bundle
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.caption.CaptionPipelineState
import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class PolishCaptionWireMemoryTest {
    @Before fun prepare() = CaptionDiagnosticJournal.clear()
    @After fun cleanup() = CaptionDiagnosticJournal.clear()

    @Test fun workerMemoryMeasurementsReachThePlayerJournalWithoutRepeatingEveryState() {
        val detail = "stage=MODEL,heap_mb=171,pss_mb=203"
        CaptionDiagnosticJournal.record("VOSK_MEMORY", 0, detail)
        val state = CaptionPipelineState(CaptionProgress(CaptionStatus.LISTENING))
        val data = PolishCaptionWire.state(state)
        CaptionDiagnosticJournal.clear()
        assertEquals(state.progress, PolishCaptionWire.read(data)?.progress)
        assertEquals(listOf("VOSK_MEMORY | 0 ms | $detail"), CaptionDiagnosticJournal.snapshot())
        PolishCaptionWire.read(data)
        assertEquals(1, CaptionDiagnosticJournal.snapshot().size)
    }

    @Test fun legacyStatesStillDecode() {
        val state = CaptionPipelineState(CaptionProgress(CaptionStatus.LISTENING))
        val data = Bundle().apply { putSerializable("state", state) }
        assertEquals(state.progress, PolishCaptionWire.read(data)?.progress)
        assertTrue(CaptionDiagnosticJournal.snapshot().isEmpty())
    }

    @Test fun transportOnlyAcceptsBoundedNumericMemoryDetails() {
        val state = CaptionPipelineState()
        val data = Bundle().apply {
            putSerializable("state", state)
            putStringArrayList("voskMemory", arrayListOf(
                "private text", "stage=MODEL,heap_mb=12,pss_mb=34,file=private",
                "stage=RELEASED,heap_mb=7,pss_mb=31"))
        }
        assertNotNull(PolishCaptionWire.read(data))
        assertEquals(listOf("VOSK_MEMORY | 0 ms | stage=RELEASED,heap_mb=7,pss_mb=31"),
            CaptionDiagnosticJournal.snapshot())
    }
}