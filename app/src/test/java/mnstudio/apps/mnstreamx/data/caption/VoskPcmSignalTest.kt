package mnstudio.apps.mnstreamx.data.caption

import org.junit.Assert.*
import org.junit.Test

class VoskPcmSignalTest {
    @Test fun emptyAndDigitalSilenceHaveNoSignal() {
        assertFalse(VoskPcmSignal.present(FloatArray(0)))
        assertFalse(VoskPcmSignal.present(FloatArray(32_000)))
    }
    @Test fun constantOffsetsAndClippedConstantsAreNotSpeechEvidence() {
        for (dc in listOf(-4f, -1f, -.3f, 0f, .3f, 1f, 4f))
            assertFalse(VoskPcmSignal.present(FloatArray(32_000) { dc }))
    }
    @Test fun nonFiniteInputUsesTheSameZeroSanitizationAsPcmConversion() {
        assertFalse(VoskPcmSignal.present(floatArrayOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)))
    }
    @Test fun veryQuietButRealPcmVariationPasses() {
        assertTrue(VoskPcmSignal.present(floatArrayOf(-1f / 32768, 1f / 32768)))
        assertTrue(VoskPcmSignal.present(FloatArray(32_000) { if (it % 2 == 0) .0001f else -.0001f }))
    }
    @Test fun subQuantizationVariationsDoNotInventASignal() {
        assertFalse(VoskPcmSignal.present(floatArrayOf(-.00001f, .00001f)))
        assertFalse(VoskPcmSignal.present(floatArrayOf(0f, 1f / 32768)))
    }
    @Test fun signalAtTheEndIsFoundWithoutMutatingSamples() {
        val samples = FloatArray(32_000).apply { this[lastIndex] = .01f }
        val original = samples.copyOf()
        assertTrue(VoskPcmSignal.present(samples))
        assertTrue(original.contentEquals(samples))
    }
    @Test fun tonesPassBecauseThisGateDoesNotClaimVoiceDetection() {
        assertTrue(VoskPcmSignal.present(FloatArray(32_000) { kotlin.math.sin(it * .1).toFloat() * .02f }))
    }
}