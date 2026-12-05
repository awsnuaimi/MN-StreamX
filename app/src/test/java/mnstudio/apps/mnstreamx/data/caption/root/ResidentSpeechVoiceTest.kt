package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import mnstudio.apps.mnstreamx.domain.caption.ContinuousCaptionScheduler
import org.junit.Assert.*
import org.junit.Test

class ResidentSpeechVoiceTest {
    @Test fun anInFlightFiveSecondWindowPreservesAllSamplesAndNeverCreatesAnExtraEndpoint() {
        var samples = 0; var resets = 0; var finishes = 0; var checks = 0
        val recognizer = object : RootSpeechRecognizer {
            override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? { samples += pcm.size; return null }
            override fun finish(): RootSpeechRecognizer.Endpoint {
                finishes++; return RootSpeechRecognizer.Endpoint("complete sentence")
            }
            override fun reset() { resets++ }
        }
        val voice = ResidentSpeechVoice(recognizer) {}
        val results = mutableListOf<ContinuousCaptionScheduler.Segment>()
        voice.accept(AudioWindow(FloatArray(80000), 7_000_000), { checks++ }, results::add)
        assertEquals(80000, samples); assertEquals(50, checks); assertEquals(0, resets)
        assertTrue(results.isEmpty())
        voice.finish(results::add)
        assertEquals(1, finishes); assertEquals(1, results.size)
        assertEquals(7_000_000L, results.single().startUs); assertEquals(12_000_000L, results.single().endUs)
    }
    @Test fun realPcmDiscontinuityResetsInsteadOfJoiningTwoDifferentSentences() {
        var resets = 0
        val recognizer = object : RootSpeechRecognizer {
            override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? = null
            override fun finish() = RootSpeechRecognizer.Endpoint("after gap")
            override fun reset() { resets++ }
        }
        val voice = ResidentSpeechVoice(recognizer) {}
        voice.accept(AudioWindow(FloatArray(32000), 0), {}, {})
        voice.accept(AudioWindow(FloatArray(32000), 8_000_000), {}, {})
        val results = mutableListOf<ContinuousCaptionScheduler.Segment>(); voice.finish(results::add)
        assertEquals(1, resets); assertEquals(8_000_000L, results.single().startUs)
    }
}