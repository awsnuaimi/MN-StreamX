package mnstudio.apps.mnstreamx.data.caption

import java.nio.FloatBuffer

/** Single-pass selection for real-time decoding; avoids beam-width vocabulary scans. */
internal object MarianGreedySelection {
    data class Choice(val token: Long, val repetitionSuppressed: Boolean)

    /** A substituted continuation is not evidence of what was spoken. Reject
     * the utterance before appending that token; never publish an invented repair.
     * This detects decoder intervention, not semantic translation accuracy. */
    class RepetitionGuard {
        var rejected = false
            private set
        fun observe(choice: Choice) {
            if (choice.repetitionSuppressed) rejected = true
        }
    }

    fun next(scores: FloatBuffer, vocabulary: Int, pad: Long, start: Long, history: List<Long>): Long =
        choose(scores, vocabulary, pad, start, history).token

    fun choose(scores: FloatBuffer, vocabulary: Int, pad: Long, start: Long, history: List<Long>): Choice {
        require(vocabulary > 0 && scores.remaining() >= vocabulary)
        val offset = scores.limit() - vocabulary
        return chooseFrom(vocabulary, pad, start, history) { scores.get(offset + it) }
    }

    /** The serial decoder already bulk-copies pinned logits into a reusable array.
     * Keep the same last-vocabulary slice, tie order and finite-score validation. */
    fun choose(scores: FloatArray, vocabulary: Int, pad: Long, start: Long, history: List<Long>): Choice {
        require(vocabulary > 0 && scores.size >= vocabulary)
        val offset = scores.size - vocabulary
        return chooseFrom(vocabulary, pad, start, history) { scores[offset + it] }
    }

    private inline fun chooseFrom(vocabulary: Int, pad: Long, start: Long, history: List<Long>,
        scoreAt: (Int) -> Float): Choice {
        // The ban list is tiny. Use primitives and consult it only when a score
        // could beat the current winner, rather than boxing every vocabulary ID.
        val banned = LongArray(history.size + 1)
        var bannedCount = 0
        if (history.size >= 2) {
            val a = history[history.size - 2]
            val b = history.last()
            for (index in 0 until history.size - 2) {
                if (history[index] == a && history[index + 1] == b) banned[bannedCount++] = history[index + 2]
            }
        }
        // An excessive repeated subword is almost always a failed generation loop.
        if (history.size >= 3 && history.last() == history[history.size - 2] &&
            history.last() == history[history.size - 3]) banned[bannedCount++] = history.last()
        var best = -1L
        var highest = Float.NEGATIVE_INFINITY
        var unconstrained = Float.NEGATIVE_INFINITY
        for (index in 0 until vocabulary) {
            val value = scoreAt(index)
            require(value.isFinite()) { "Invalid Marian decoder score" }
            if (value <= highest) continue
            val token = index.toLong()
            if (token == pad || token == start) continue
            unconstrained = maxOf(unconstrained, value)
            var repeated = false
            for (slot in 0 until bannedCount) if (banned[slot] == token) { repeated = true; break }
            if (repeated) continue
            highest = value
            best = token
        }
        check(best >= 0) { "No valid Marian token" }
        return Choice(best, unconstrained > highest)
    }
}
