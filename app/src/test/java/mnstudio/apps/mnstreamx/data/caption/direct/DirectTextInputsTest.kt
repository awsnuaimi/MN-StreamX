package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Assert.*
import org.junit.Test

class DirectTextInputsTest {
    @Test fun aCompleteSubjectVerbContextReachesTheTokenizerUnmodified() {
        val text = "Jutro po śniadaniu w naszym nowym dużym budynku szkolnym moja kochana mama znajdzie salę."
        val seen = mutableListOf<String>()
        val ids = LongArray(32) { it.toLong() }
        val inputs = DirectTextInputs.prepare(DirectLivePolicy.chunks(text), { seen += it; ids })
        assertEquals(listOf(text), seen)
        assertEquals(0, inputs.single().index)
        assertSame(ids, inputs.single().ids)
    }
    @Test fun rejectingTheMiddleUtterancePreservesTheOtherOriginalSlots() {
        val rejected = mutableListOf<Int>()
        val inputs = DirectTextInputs.prepare(listOf("first", "too many", "third"),
            { if (it == "too many") LongArray(193) else longArrayOf(1, 2, 0) },
            { index, reason -> assertEquals("input_limit", reason); rejected += index })
        assertEquals(listOf(1), rejected)
        assertEquals(listOf(0, 2), inputs.map { it.index })
        assertTrue(inputs.all { it.ids.contentEquals(longArrayOf(1, 2, 0)) })
    }
    @Test fun everyOverBudgetInputIsRejectedWithoutTruncation() {
        val rejected = mutableListOf<Int>()
        val inputs = DirectTextInputs.prepare(listOf("a", "b"), { LongArray(193) }, { index, _ -> rejected += index })
        assertTrue(inputs.isEmpty()); assertEquals(listOf(0, 1), rejected)
    }
    @Test fun theExactModelInputCeilingIsAccepted() {
        val ids = LongArray(192)
        assertSame(ids, DirectTextInputs.prepare(listOf("text"), { ids }).single().ids)
    }
    @Test fun strictLabCallsRetainInputFailureInsteadOfPretendingSuccess() {
        assertThrows(IllegalArgumentException::class.java) {
            DirectTextInputs.prepare(listOf("text"), { throw IllegalArgumentException("too long") })
        }
    }
    @Test fun infrastructureFailuresAreNotReportedAsAnInputLimit() {
        var rejected = false
        assertThrows(IllegalStateException::class.java) {
            DirectTextInputs.prepare(listOf("text"), { error("tokenizer unavailable") }, { _, _ -> rejected = true })
        }
        assertFalse(rejected)
    }
    @Test fun anInvalidBatchNeverCallsTheTokenizer() {
        var calls = 0
        assertThrows(IllegalArgumentException::class.java) { DirectTextInputs.prepare(emptyList(), { calls++; longArrayOf(1, 0) }) }
        assertThrows(IllegalArgumentException::class.java) { DirectTextInputs.prepare(List(4) { "x" }, { calls++; longArrayOf(1, 0) }) }
        assertEquals(0, calls)
    }
}