package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.*
import org.junit.Test

class RootSpeechBoundaryTest {
    private fun speech(ms: Int) = ShortArray(ms * 16) { 12000 }
    private fun quiet(ms: Int) = ShortArray(ms * 16)
    @Test fun uncertainIncompleteOrStaleWordMetadataCannotAuthorizeAnAcousticCut() {
        assertTrue(RootSpeechBoundary.wordReady(64000, 3.75, 0.9))
        assertFalse(RootSpeechBoundary.wordReady(64000, 3.95, 0.9))
        assertFalse(RootSpeechBoundary.wordReady(64000, 3.0, 0.9))
        assertFalse(RootSpeechBoundary.wordReady(64000, 3.75, 0.4))
        assertFalse(RootSpeechBoundary.wordReady(64000, Double.NaN, 0.9))
        assertFalse(RootSpeechBoundary.wordReady(64000, 3.75, Double.NaN))
        assertFalse(RootSpeechBoundary.wordReady(64000, -1.0, 0.9))
        assertFalse(RootSpeechBoundary.wordReady(-1, 0.0, 1.0))
    }
    @Test fun requiresAnActualQuietTailAndNeverCutsContinuousSpeechOnTimeAlone() {
        val boundary = RootSpeechBoundary()
        assertFalse(boundary.accept(speech(9000)))
        assertFalse(boundary.accept(quiet(100)))
        assertTrue(boundary.accept(quiet(100)))
    }
    @Test fun pureSilenceAndVeryShortSpeechDoNotCreateArtificialClauses() {
        val boundary = RootSpeechBoundary()
        assertFalse(boundary.accept(quiet(5000)))
        assertFalse(boundary.accept(speech(100)))
        assertFalse(boundary.accept(quiet(1000)))
    }
    @Test fun aPauseBeforeThreeSecondsDoesNotForceANativeEndpoint() {
        val boundary = RootSpeechBoundary()
        assertFalse(boundary.accept(speech(2000)))
        assertFalse(boundary.accept(quiet(200)))
        assertFalse(boundary.accept(speech(1000)))
        assertTrue(boundary.accept(quiet(200)))
    }
    @Test fun shortLowEnergyConsonantGapsAreNotAccumulatedAcrossVoicedAudio() {
        val boundary = RootSpeechBoundary()
        repeat(10) {
            assertFalse(boundary.accept(speech(400)))
            assertFalse(boundary.accept(quiet(100)))
        }
        assertTrue(boundary.accept(quiet(100)))
    }
    @Test fun resetAndArbitraryPcmPacketBoundariesDoNotInheritAnOldQuietTail() {
        val boundary = RootSpeechBoundary()
        boundary.accept(speech(3500))
        val silence = quiet(200)
        assertFalse(boundary.accept(silence.copyOfRange(0, 1703)))
        assertTrue(boundary.accept(silence.copyOfRange(1703, silence.size)))
        boundary.reset()
        assertFalse(boundary.accept(quiet(1000)))
    }
}