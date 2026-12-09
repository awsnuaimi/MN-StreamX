package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.*
import org.junit.Test

class RootLabReplayPolicyTest {
    private val accepted = RootLabReplayPolicy.Terminal.Accepted("كيف حالك؟")
    private val rejected = RootLabReplayPolicy.Terminal.Rejected("repetition")
    private val captured = listOf(RootLabReplayPolicy.Captured(
        RootLabReplayPolicy.Input("dzień dobry", 150000, 3480000), rejected))
    private fun rows(value: (Int, Int) -> RootLabReplayPolicy.Terminal = { _, _ -> rejected }) =
        RootLabReplayPolicy.THREADS.flatMap { threads -> (1..3).map { pass ->
            RootLabReplayPolicy.Row(1, threads, pass, value(threads, pass))
        } }

    @Test fun rejectedOutputsRemainVisibleAndConsistentWithoutCertifyingQuality() {
        val result = RootLabReplayPolicy.summarize(captured, rows())
        assertEquals("CONSISTENT", result.classification)
        assertTrue(result.stable); assertTrue(result.threadsMatch); assertTrue(result.captureMatches)
        assertEquals(1, result.inputs.single().singleDistinct)
    }

    @Test fun unstableRepeatsTakePriorityOverDifferencesBetweenConfigurations() {
        val result = RootLabReplayPolicy.summarize(captured, rows { threads, pass ->
            if (threads == 1 && pass == 2) accepted else rejected
        })
        assertEquals("WITHIN_CONFIGURATION_VARIATION", result.classification)
        assertFalse(result.stable); assertFalse(result.threadsMatch); assertFalse(result.captureMatches)
        assertEquals(2, result.inputs.single().singleDistinct)
        assertEquals(1, result.inputs.single().doubleDistinct)
    }

    @Test fun stableButDifferentConfigurationsAreDistinguishedFromCaptureDifferences() {
        val differentThreads = RootLabReplayPolicy.summarize(captured, rows { threads, _ ->
            if (threads == 1) rejected else accepted
        })
        assertEquals("CONFIGURATION_DIFFERENCE", differentThreads.classification)
        assertTrue(differentThreads.stable); assertFalse(differentThreads.threadsMatch)
        val differentCapture = RootLabReplayPolicy.summarize(captured, rows { _, _ -> accepted })
        assertEquals("CAPTURE_REPLAY_DIFFERENCE", differentCapture.classification)
        assertTrue(differentCapture.threadsMatch); assertFalse(differentCapture.captureMatches)
    }

    @Test fun fullUnicodeTextAndRejectionReasonsParticipateInEquality() {
        val results = listOf(RootLabReplayPolicy.Terminal.Accepted("أمي"), RootLabReplayPolicy.Terminal.Accepted("امي"),
            RootLabReplayPolicy.Terminal.Rejected("repetition"), RootLabReplayPolicy.Terminal.Rejected("no_eos"))
        for (pair in results.zipWithNext()) {
            val result = RootLabReplayPolicy.summarize(captured, rows { _, pass -> if (pass == 2) pair.second else pair.first })
            assertEquals("WITHIN_CONFIGURATION_VARIATION", result.classification)
        }
    }

    @Test fun decoderElapsedTimesCannotCreateAFalseOutputDifference() {
        val early = RootLabReplayPolicy.terminal(RootTranslationAttempt.Outcome.Accepted("نفس النص", 1))
        val late = RootLabReplayPolicy.terminal(RootTranslationAttempt.Outcome.Accepted("نفس النص", 9000))
        assertEquals(early, late)
        assertNotEquals(early, RootLabReplayPolicy.Terminal.Accepted("نفس النص "))
        assertEquals(RootLabReplayPolicy.Terminal.Rejected("no_eos"),
            RootLabReplayPolicy.terminal(RootTranslationAttempt.Outcome.Rejected("no_eos")))
    }

    @Test fun missingDuplicateOutOfRangeAndExtraAttemptsCannotProduceACompleteSummary() {
        val complete = rows()
        for (invalid in listOf(complete.drop(1), complete + complete.first(),
            complete.dropLast(1) + complete.first(), complete.dropLast(1) + complete.last().copy(input = 0),
            complete.dropLast(1) + complete.last().copy(threads = 3),
            complete.dropLast(1) + complete.last().copy(repeat = 4))) {
            assertEquals("fixture-replay-incomplete", assertThrows(IllegalStateException::class.java) {
                RootLabReplayPolicy.summarize(captured, invalid)
            }.message)
        }
    }

    @Test fun maximumFixtureCoverageIncludesEveryInputAndBothConfigurations() {
        val maximum = (1..4).map { n -> captured.single().copy(input = captured.single().input.copy(
            text = "x".repeat(512), startUs = n * 1000L, endUs = n * 1000L + 1)) }
        val all = (1..4).flatMap { input -> rows().map { it.copy(input = input) } }
        val result = RootLabReplayPolicy.summarize(maximum, all)
        assertEquals(24, all.size); assertEquals(4, result.inputs.size)
        assertTrue(result.captureMatches)
    }

    @Test fun invalidInputsStopTheAuditInsteadOfTruncatingOrGuessingAnIdentity() {
        val input = captured.single().input
        val invalid = listOf(emptyList(), List(5) { input }, listOf(input.copy(text = " ")),
            listOf(input.copy(text = "x".repeat(513))), listOf(input.copy(startUs = -1)),
            listOf(input.copy(endUs = input.startUs)), listOf(input.copy(endUs = 18_000_001)),
            listOf(input, input.copy(text = "a different hypothesis")))
        val reasons = listOf("fixture-replay-empty", "fixture-replay-input-limit", "fixture-replay-invalid",
            "fixture-replay-invalid", "fixture-replay-invalid", "fixture-replay-invalid", "fixture-replay-invalid",
            "fixture-replay-ambiguous")
        invalid.zip(reasons).forEach { (inputs, reason) ->
            assertEquals(reason, assertThrows(IllegalStateException::class.java) { RootLabReplayPolicy.validate(inputs) }.message)
        }
    }

    @Test fun hashesUseExactUtf8BytesWithNoNormalization() {
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", RootLabReplayPolicy.sha256("abc"))
        assertNotEquals(RootLabReplayPolicy.sha256("dzień"), RootLabReplayPolicy.sha256("dzien"))
        assertNotEquals(RootLabReplayPolicy.sha256("أمي"), RootLabReplayPolicy.sha256("امي"))
        assertNotEquals(RootLabReplayPolicy.sha256("x"), RootLabReplayPolicy.sha256("x "))
    }

    @Test fun diagnosticModeRetainsItsOwnControlMemoryAndProbePolicy() {
        val mode = RootLabReplayPolicy.MODE
        assertEquals(2, RootLabThreadPolicy.intraOpThreads(mode))
        assertEquals(RootLabThreadPolicy.CONTROL_MODE, RootLabThreadPolicy.requiredControl(mode))
        assertTrue(RootLabThreadPolicy.comparisonReady(mode, RootLabThreadPolicy.CONTROL_MODE, "passed", 2))
        assertFalse(RootLabThreadPolicy.comparisonReady(mode, "resident-control", "passed", 1))
        assertEquals(RootLabMemoryProfile.Limits.BUDGETED, RootLabMemoryProfile.forMode(mode))
        assertTrue(RootLabProbePolicy.usesReuse(mode))
        assertEquals(250L, RootLabProbePolicy.reuseMillis(mode)); assertEquals(350L, RootLabProbePolicy.pssInterval(mode))
        assertFalse(RootLabProbePolicy.usesReuse(mode + "-extra"))
        assertEquals(1, RootLabThreadPolicy.intraOpThreads(mode + "-extra"))
        assertEquals(RootLabMemoryProfile.Limits.STANDARD, RootLabMemoryProfile.forMode(mode + "-extra"))
    }
}
