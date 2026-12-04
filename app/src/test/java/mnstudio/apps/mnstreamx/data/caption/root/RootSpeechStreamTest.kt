package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import org.junit.Assert.*
import org.junit.Test

class RootSpeechStreamTest {
    private class Voice : RootSpeechRecognizer {
        var resets = 0; var finalizations = 0; var accepts = 0
        var next: RootSpeechRecognizer.Endpoint? = null
        override fun reset() { resets++ }
        override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? { accepts++; return next.also { next = null } }
        override fun finish(): RootSpeechRecognizer.Endpoint { finalizations++; return RootSpeechRecognizer.Endpoint("koniec") }
    }
    @Test fun contiguousWindowsNeverForceFinalOrReset() {
        val voice = Voice(); val stream = RootSpeechStream(voice); val results = mutableListOf<RootSpeechStream.Segment>()
        repeat(3) { stream.accept(AudioWindow(FloatArray(32000), it * 2_000_000L), delivered = results::add) }
        assertEquals(60, voice.accepts); assertEquals(0, voice.resets); assertEquals(0, voice.finalizations)
        assertTrue(results.isEmpty()); stream.finish(results::add); stream.finish(results::add)
        assertEquals(1, voice.finalizations); assertEquals(6_000_000L, results.single().endUs)
        assertEquals(96000L, stream.audioSamples)
    }
    @Test fun naturalEndpointKeepsRecognizerAndUsesWordTimes() {
        val voice = Voice(); val stream = RootSpeechStream(voice); val results = mutableListOf<RootSpeechStream.Segment>()
        voice.next = RootSpeechRecognizer.Endpoint("Tak", 0.02, 0.08)
        stream.accept(AudioWindow(FloatArray(1600), 10_000_000), delivered = results::add)
        assertEquals(10_020_000L, results.single().startUs); assertEquals(10_080_000L, results.single().endUs)
        assertEquals(0, voice.resets); assertEquals(0, voice.finalizations)
    }
    @Test fun gapDiscardsUnfinishedSentenceWithoutFinalizingAcrossMissingAudio() {
        val voice = Voice(); val stream = RootSpeechStream(voice)
        stream.accept(AudioWindow(FloatArray(1600), 0)) { fail("unexpected") }
        stream.accept(AudioWindow(FloatArray(1600), 1_000_000)) { fail("unexpected") }
        assertEquals(1, voice.resets); assertEquals(0, voice.finalizations); assertEquals(900000L, stream.gapsUs)
    }
    @Test fun backwardSeekStartsNewEpoch() {
        val voice = Voice(); val stream = RootSpeechStream(voice); val results = mutableListOf<RootSpeechStream.Segment>()
        stream.accept(AudioWindow(FloatArray(1600), 10_000_000), delivered = results::add)
        voice.next = RootSpeechRecognizer.Endpoint("tak", 0.01, 0.09)
        stream.accept(AudioWindow(FloatArray(1600), 1_000_000), delivered = results::add)
        assertEquals(1_010_000L, results.single().startUs); assertEquals(1, stream.resets)
    }
    @Test fun cancellationIsCheckedBeforeNativeCall() {
        val voice = Voice(); val stream = RootSpeechStream(voice)
        assertThrows(IllegalStateException::class.java) {
            stream.accept(AudioWindow(FloatArray(1600), 0), beforeChunk = { error("cancelled") }) {}
        }
        assertEquals(0, voice.accepts)
    }
    @Test fun noAudioDoesNotInvokeFinalization() {
        val voice = Voice(); RootSpeechStream(voice).finish { fail("unexpected") }; assertEquals(0, voice.finalizations)
    }
    @Test fun rejectsUnboundedAudioAndInputAfterEnd() {
        val stream = RootSpeechStream(Voice())
        assertThrows(IllegalArgumentException::class.java) { stream.accept(AudioWindow(FloatArray(32001), 0)) {} }
        stream.finish {}
        assertThrows(IllegalStateException::class.java) { stream.accept(AudioWindow(FloatArray(1), 0)) {} }
    }
}