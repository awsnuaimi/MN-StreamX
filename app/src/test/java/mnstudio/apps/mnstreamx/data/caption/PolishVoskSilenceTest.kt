package mnstudio.apps.mnstreamx.data.caption

import java.io.File
import kotlinx.coroutines.runBlocking
import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.caption.CaptionResourcePolicy
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** A missing model path proves these cases never load Vosk or its native library. */
class PolishVoskSilenceTest {
    @Before fun prepare() = CaptionDiagnosticJournal.clear()
    @After fun cleanup() = CaptionDiagnosticJournal.clear()

    @Test fun flatGroupDoesNotAllocateNativeStateOrAskForModelAdmission() = runBlocking {
        val voice = VoskSpeechEngine(File("missing-polish-model-for-silence-test"), "pl")
        try {
            val result = voice.transcribeGroup(listOf(AudioWindow(FloatArray(32_000), 0),
                AudioWindow(FloatArray(32_000) { .25f }, 2_000_000))) { error("No allocation expected") }
            assertTrue(result.isEmpty())
            assertFalse(voice.hasResidentWorkingMemory)
            assertEquals(CaptionResourcePolicy.POLISH_VOSK_COLD, voice.memoryStage)
            assertNull(voice.lastGroupDecodeMillis)
            assertTrue(CaptionDiagnosticJournal.summaries().contains(
                "DIRECT_SIGNAL_TOTAL | 0 ms | skipped=1,audio_ms=4000"))
        } finally { voice.cancel() } // No native resources were allocated.
    }
    @Test fun singleFlatWindowPreservesItsDurationWithoutInventingWords() = runBlocking {
        val voice = VoskSpeechEngine(File("missing-polish-model-for-silence-test"), "pl")
        try {
            val result = voice.transcribe(FloatArray(32_000), "pl")
            assertEquals("", result.text)
            assertEquals(2000L, result.endMillis)
            assertFalse(voice.hasResidentWorkingMemory)
        } finally { voice.cancel() }
    }
    @Test fun invalidGroupsStillFailBeforeTheInputGate() = runBlocking {
        val voice = VoskSpeechEngine(File("missing-polish-model-for-silence-test"), "pl")
        try {
            try {
                voice.transcribeGroup(emptyList()) { error("Invalid input") }
                fail("Empty groups must fail")
            } catch (_: IllegalArgumentException) { }
            assertFalse(voice.hasResidentWorkingMemory)
        } finally { voice.cancel() }
    }
    @Test(expected = IllegalStateException::class)
    fun cancelledEngineCannotAcceptEvenFlatInput(): Unit = runBlocking {
        val voice = VoskSpeechEngine(File("missing-polish-model-for-silence-test"), "pl")
        voice.cancel()
        voice.transcribeGroup(listOf(AudioWindow(FloatArray(32_000), 0))) { }
        Unit
    }
}