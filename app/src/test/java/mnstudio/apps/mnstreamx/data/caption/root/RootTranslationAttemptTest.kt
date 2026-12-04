package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CancellationException
import mnstudio.apps.mnstreamx.data.caption.direct.DirectEngineFailure
import mnstudio.apps.mnstreamx.data.caption.direct.DirectEngineFault

class RootTranslationAttemptTest {
    @Test fun noSpeechOrOnlyRejectedOutputsCannotPassTheExperiment() {
        assertEquals("speech-empty", assertThrows(IllegalStateException::class.java) {
            RootTranslationAttempt.requireAccepted(0, 0)
        }.message)
        assertEquals("translation-all-rejected", assertThrows(IllegalStateException::class.java) {
            RootTranslationAttempt.requireAccepted(3, 0)
        }.message)
        RootTranslationAttempt.requireAccepted(3, 2)
    }
    @Test fun aRejectedFirstUtteranceDoesNotPreventLaterTranslationAttempts() {
        val published = mutableListOf<String>()
        val outcomes = (0..2).map { index ->
            RootTranslationAttempt.run { reject, deliver ->
                if (index == 0) reject("repetition") else deliver("ترجمة $index", 10L)
            }.also { outcome ->
                if (outcome is RootTranslationAttempt.Outcome.Accepted) published += outcome.text
            }
        }
        assertEquals(RootTranslationAttempt.Outcome.Rejected("repetition"), outcomes.first())
        assertEquals(listOf("ترجمة 1", "ترجمة 2"), published)
    }
    @Test fun everyExpectedRejectionIsAnExplicitOutcome() {
        for (reason in listOf("input_limit", "repetition", "no_eos", "no_arabic"))
            assertEquals(RootTranslationAttempt.Outcome.Rejected(reason), RootTranslationAttempt.run { reject, _ -> reject(reason) })
    }
    @Test fun anUnknownWorkerFailureStillStopsInsteadOfBecomingARejection() {
        val failure = IllegalStateException("native fault")
        assertSame(failure, assertThrows(IllegalStateException::class.java) {
            RootTranslationAttempt.run { _, _ -> throw failure }
        })
    }
    @Test fun decoderWiringFailuresRemainFatal() {
        val failure = DirectEngineFailure(DirectEngineFault.CACHE_STATE)
        assertSame(failure, assertThrows(DirectEngineFailure::class.java) {
            RootTranslationAttempt.run { _, _ -> throw failure }
        })
    }
    @Test fun cancellationStillPropagates() {
        assertThrows(CancellationException::class.java) {
            RootTranslationAttempt.run { _, _ -> throw CancellationException() }
        }
    }
    @Test fun duplicateAndMissingOutcomesFailTheProtocol() {
        assertEquals("translation-outcome-missing", assertThrows(IllegalStateException::class.java) {
            RootTranslationAttempt.run { _, _ -> }
        }.message)
        assertEquals("translation-outcome-duplicate", assertThrows(IllegalStateException::class.java) {
            RootTranslationAttempt.run { reject, deliver -> reject("no_eos"); deliver("نص", 0) }
        }.message)
    }
    @Test fun unknownReasonsAndInvalidSuccessCannotPretendToComplete() {
        assertEquals("translation-rejection-unknown", assertThrows(IllegalStateException::class.java) {
            RootTranslationAttempt.run { reject, _ -> reject("private text") }
        }.message)
        assertEquals("translation-output-invalid", assertThrows(IllegalStateException::class.java) {
            RootTranslationAttempt.run { _, deliver -> deliver("", 0) }
        }.message)
    }
}