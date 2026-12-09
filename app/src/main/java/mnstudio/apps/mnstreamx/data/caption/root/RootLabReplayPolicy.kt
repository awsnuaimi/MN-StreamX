package mnstudio.apps.mnstreamx.data.caption.root

import java.security.MessageDigest

/** Fixed-fixture consistency audit. It cannot certify throughput or live eligibility. */
internal object RootLabReplayPolicy {
    const val MODE = "fixture-replay-audit"
    const val REPEATS = 3
    const val MAX_INPUTS = 4
    const val MAX_SOURCE_CHARS = 512
    const val FIXTURE_END_US = 18_000_000L
    val THREADS: List<Int> = listOf(1, 2)

    data class Input(val text: String, val startUs: Long, val endUs: Long)
    sealed interface Terminal {
        data class Accepted(val text: String) : Terminal
        data class Rejected(val reason: String) : Terminal
    }
    data class Captured(val input: Input, val terminal: Terminal)
    data class Row(val input: Int, val threads: Int, val repeat: Int, val terminal: Terminal)
    data class Comparison(val input: Int, val singleDistinct: Int, val doubleDistinct: Int,
        val stable: Boolean, val threadsMatch: Boolean, val captureMatches: Boolean)
    data class Summary(val classification: String, val inputs: List<Comparison>) {
        val stable get() = inputs.all { it.stable }
        val threadsMatch get() = inputs.all { it.threadsMatch }
        val captureMatches get() = inputs.all { it.captureMatches }
    }

    fun terminal(outcome: RootTranslationAttempt.Outcome): Terminal = when (outcome) {
        is RootTranslationAttempt.Outcome.Accepted -> Terminal.Accepted(outcome.text)
        is RootTranslationAttempt.Outcome.Rejected -> Terminal.Rejected(outcome.reason)
    }

    fun validate(inputs: List<Input>) {
        check(inputs.isNotEmpty()) { "fixture-replay-empty" }
        check(inputs.size <= MAX_INPUTS) { "fixture-replay-input-limit" }
        check(inputs.all { it.text.isNotBlank() && it.text.length <= MAX_SOURCE_CHARS &&
            it.startUs >= 0 && it.endUs > it.startUs && it.endUs <= FIXTURE_END_US }) { "fixture-replay-invalid" }
        check(inputs.map { it.startUs to it.endUs }.distinct().size == inputs.size) { "fixture-replay-ambiguous" }
    }

    /** Compare full strings/reasons, never just hashes, timings or accepted-only subsets. */
    fun summarize(captured: List<Captured>, rows: List<Row>): Summary {
        validate(captured.map { it.input })
        check(rows.size == captured.size * THREADS.size * REPEATS &&
            rows.map { Triple(it.input, it.threads, it.repeat) }.distinct().size == rows.size &&
            rows.all { it.input in 1..captured.size && it.threads in THREADS && it.repeat in 1..REPEATS }) {
            "fixture-replay-incomplete"
        }
        val compared = captured.mapIndexed { index, capture ->
            val attempts = rows.filter { it.input == index + 1 }
            val single = attempts.filter { it.threads == 1 }.map { it.terminal }.distinct()
            val double = attempts.filter { it.threads == 2 }.map { it.terminal }.distinct()
            val stable = single.size == 1 && double.size == 1
            Comparison(index + 1, single.size, double.size, stable,
                stable && single.single() == double.single(), attempts.all { it.terminal == capture.terminal })
        }
        val classification = when {
            compared.any { !it.stable } -> "WITHIN_CONFIGURATION_VARIATION"
            compared.any { !it.threadsMatch } -> "CONFIGURATION_DIFFERENCE"
            compared.any { !it.captureMatches } -> "CAPTURE_REPLAY_DIFFERENCE"
            else -> "CONSISTENT"
        }
        return Summary(classification, compared)
    }

    fun sha256(text: String): String = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        .joinToString("") { (it.toInt() and 255).toString(16).padStart(2, '0') }
}
