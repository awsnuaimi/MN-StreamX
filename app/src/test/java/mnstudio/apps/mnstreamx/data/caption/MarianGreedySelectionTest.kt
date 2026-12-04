package mnstudio.apps.mnstreamx.data.caption

import org.junit.Assert.*
import org.junit.Test
import java.nio.FloatBuffer

class MarianGreedySelectionTest {
    @Test fun highestScoreWinsInOneLinearPass() {
        assertEquals(2L, MarianGreedySelection.next(
            FloatBuffer.wrap(floatArrayOf(0f, 1f, 4f, 3f)), 4, 0, 3, emptyList()))
    }
    @Test fun padAndDecoderStartCannotAppearAsCaptions() {
        assertEquals(1L, MarianGreedySelection.next(
            FloatBuffer.wrap(floatArrayOf(100f, 2f, 99f, 1f)), 4, 0, 2, emptyList()))
    }
    @Test fun repeatedTrigramIsPreventedButOrdinaryRepetitionIsAllowed() {
        val scores = FloatBuffer.wrap(floatArrayOf(0f, 6f, 5f, 1f, 0f))
        assertEquals(1L, MarianGreedySelection.next(scores, 5, 0, 4, listOf(1, 2)))
        assertEquals(2L, MarianGreedySelection.next(scores, 5, 0, 4, listOf(1, 2, 1, 2)))
    }
    @Test fun consecutiveTokenLoopCannotRunForever() {
        assertEquals(2L, MarianGreedySelection.next(FloatBuffer.wrap(floatArrayOf(0f, 8f, 7f, 0f)),
            4, 0, 3, listOf(1, 1, 1)))
    }
    @Test(expected = IllegalArgumentException::class)
    fun malformedScoresFailRatherThanProduceGibberish() {
        MarianGreedySelection.next(FloatBuffer.wrap(floatArrayOf(0f, Float.NaN, 2f)),
            3, 0, 2, emptyList())
    }

    @Test fun optimizedSelectionPreservesTheExistingTokenRules() {
        val random = kotlin.random.Random(13013)
        repeat(600) {
            val vocabulary = random.nextInt(5, 600)
            val scores = FloatArray(vocabulary) { random.nextInt(-50, 51).toFloat() }
            val history = List(random.nextInt(0, 49)) { random.nextInt(1, vocabulary - 1).toLong() }
            val blocked = history.windowed(3).filter { it.take(2) == history.takeLast(2) }
                .map { it.last() }.toMutableSet()
            if (history.size >= 3 && history.takeLast(3).distinct().size == 1) blocked.add(history.last())
            val allowed = (1 until vocabulary - 1).filter { it.toLong() !in blocked }
            if (allowed.isNotEmpty()) {
                val expected = allowed.maxBy { scores[it] }.toLong()
                val buffer = FloatBuffer.wrap(floatArrayOf(999f, -999f) + scores).apply { position(2) }
                val choice = MarianGreedySelection.choose(buffer, vocabulary, 0, (vocabulary - 1).toLong(), history)
                assertEquals(expected, choice.token)
                assertEquals(2, buffer.position())
            }
        }
    }

    @Test fun repetitionConflictIsReportedOnlyForAStrictlyBetterBlockedToken() {
        val history = listOf(1L, 2L, 1L, 2L)
        val tied = MarianGreedySelection.choose(FloatBuffer.wrap(floatArrayOf(0f, 5f, 5f, 0f)),
            4, 0, 3, history)
        assertEquals(2L, tied.token)
        assertFalse(tied.repetitionSuppressed)
        val conflict = MarianGreedySelection.choose(FloatBuffer.wrap(floatArrayOf(0f, 6f, 5f, 0f)),
            4, 0, 3, history)
        assertEquals(2L, conflict.token)
        assertTrue(conflict.repetitionSuppressed)
    }

    @Test fun firstForcedSubstitutionRejectsTheUtteranceAndRemainsRejected() {
        val guard = MarianGreedySelection.RepetitionGuard()
        val ordinary = MarianGreedySelection.Choice(1, false)
        guard.observe(ordinary)
        assertFalse(guard.rejected)
        guard.observe(MarianGreedySelection.Choice(2, true))
        assertTrue(guard.rejected)
        repeat(20) { guard.observe(ordinary) }
        assertTrue(guard.rejected)
        assertFalse(MarianGreedySelection.RepetitionGuard().rejected)
    }

    @Test fun forcedContinuationNeverBecomesAPublishedRepair() {
        val history = mutableListOf(1L, 2L, 1L, 2L)
        val guard = MarianGreedySelection.RepetitionGuard()
        val choice = MarianGreedySelection.choose(FloatBuffer.wrap(floatArrayOf(0f, 9f, 8f, 0f)),
            4, 0, 3, history)
        guard.observe(choice)
        if (!guard.rejected) history.add(choice.token)
        assertTrue(guard.rejected)
        assertEquals(listOf(1L, 2L, 1L, 2L), history)
    }

    @Test fun ordinaryEmphaticRepetitionDoesNotTriggerTheGuard() {
        val guard = MarianGreedySelection.RepetitionGuard()
        val history = listOf(1L, 1L)
        val choice = MarianGreedySelection.choose(FloatBuffer.wrap(floatArrayOf(0f, 9f, 8f, 0f)),
            4, 0, 3, history)
        assertEquals(1L, choice.token)
        assertFalse(choice.repetitionSuppressed)
        guard.observe(choice)
        assertFalse(guard.rejected)
    }
}