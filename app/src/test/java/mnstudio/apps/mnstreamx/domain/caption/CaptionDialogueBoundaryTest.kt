package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import mnstudio.apps.mnstreamx.data.caption.VoskWindowDecoder
import mnstudio.apps.mnstreamx.data.caption.VoskWindowRecognizer
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import org.junit.Assert.*
import org.junit.Test

/** Fake native endpoints and translations; the decoder, scheduler and presentation are real. */
class CaptionDialogueBoundaryTest {
    @Test fun twoEndpointsInOneWindowBecomeTwoOrderedDisplayCues() = runBlocking {
        val windows = Channel<AudioWindow>(1)
        windows.send(AudioWindow(FloatArray(32000), 0)); windows.close()
        var accepted = 0
        var held = false
        val native = object : VoskWindowRecognizer {
            override fun reset() = Unit
            override fun accept(samples: ShortArray): String? {
                accepted += samples.size
                return when (accepted) {
                    8000 -> "co tu robisz wyjdź z mojego domu"
                    24000 -> "poczekaj chwilę i posłuchaj mnie"
                    else -> null
                }
            }
            override fun finish() = ""
        }
        val voice = object : SpeechEngine, GroupedSpeechEngine {
            override val hasResidentWorkingMemory get() = held
            override suspend fun transcribe(samples: FloatArray, language: String): SpeechText = error("Grouped only")
            override suspend fun transcribeGroup(windows: List<AudioWindow>, beforeWindow: () -> Unit): List<TimedSpeech> {
                held = true
                return VoskWindowDecoder().decodeGroup(windows, native, beforeWindow)
            }
            override fun releaseWorkingMemory() { held = false }
            override fun cancel() = Unit
            override fun close() { held = false }
        }
        val translations = listOf("ماذا تفعل هنا؟ اخرج من بيتي.", "انتظر قليلًا واسمعني.")
        val translator = object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String): String = error("Batch expected")
            override suspend fun translateBatch(texts: List<String>): List<String> {
                assertFalse(held)
                assertEquals(listOf("co tu robisz wyjdź z mojego domu", "poczekaj chwilę i posłuchaj mnie"), texts)
                return translations
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val input = object : CaptionAudioInput {
            override val positionUs = 2000000L
            override fun open(): CaptionFeed = error("Already open")
        }
        val states = mutableListOf<CaptionPipelineState>()
        try {
            DirectSpeechScheduler { 1000L }.run(windows, input, voice, translator,
                CaptionDevice { true }, { true }, states::add)
            val cues = states.first { it.cueSequence.isNotEmpty() }.cueSequence
            assertEquals(translations, cues.map { it.text })
            assertEquals(listOf(0L, 500000L), cues.map { it.startUs })
            assertEquals(listOf(500000L, 1500000L), cues.map { it.endUs })
            assertEquals(translations[0], CaptionPresentation.visibleSequence(cues, input.positionUs, 1000))
            assertEquals(translations[1], CaptionPresentation.visibleSequence(cues, input.positionUs, 3500))
            assertEquals(32000, accepted)
            assertFalse(held)
        } finally { CaptionDiagnosticJournal.clear() }
    }
}