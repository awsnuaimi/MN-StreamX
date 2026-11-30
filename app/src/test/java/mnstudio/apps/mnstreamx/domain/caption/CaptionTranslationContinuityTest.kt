package mnstudio.apps.mnstreamx.domain.caption

import org.junit.Assert.*
import org.junit.Test

class CaptionTranslationContinuityTest {
    @Test fun retryDependsOnElapsedTimeWithoutConsumingSpeechWindows() {
        var time = 0L
        val circuit = CaptionTranslationContinuity { time }
        assertTrue(circuit.shouldTranslate())
        repeat(6) { round ->
            circuit.deadline()
            val wait = minOf(round + 1, 4) * 2000L
            repeat(40) { assertFalse(circuit.shouldTranslate()) }
            time += wait - 1
            assertFalse(circuit.shouldTranslate())
            time++
            assertTrue(circuit.shouldTranslate())
        }
        circuit.success()
        assertEquals(0, circuit.consecutiveDeadlines)
        assertTrue(circuit.shouldTranslate())
    }

    @Test fun successClearsThePauseAndAllowsTheNextFreshWindow() {
        var time = -5000L
        val circuit = CaptionTranslationContinuity { time }
        assertTrue(circuit.shouldTranslate())
        circuit.deadline()
        circuit.success()
        assertTrue(circuit.shouldTranslate())
        time += 5600
        assertTrue(circuit.shouldTranslate())
    }

    @Test fun sourceCaptionsAreNeverPassedOffAsTranslatedText() {
        val circuit = CaptionTranslationContinuity()
        assertEquals("[EN · untranslated] Good morning", circuit.untranslated(" Good morning ", "en"))
        assertEquals("[AUTO · untranslated] Welcome", circuit.untranslated("Welcome", "?!"))
    }
}