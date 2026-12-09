package mnstudio.apps.mnstreamx.data.caption.root

/** A bounded observer of the synthetic producer and its joined translation worker.
 * It never changes queue admission, speech segmentation or translation decisions. */
internal class RootLabReplayCapture {
    private data class Pending(val segment: RootSpeechStream.Segment,
        var terminal: RootLabReplayPolicy.Terminal? = null)
    private val pending = ArrayList<Pending>(RootLabReplayPolicy.MAX_INPUTS)
    private var issue: String? = null
    private var closed = false

    @Synchronized fun offer(segment: RootSpeechStream.Segment) {
        check(!closed) { "fixture-replay-incomplete" }
        if (issue != null) return
        if (pending.size == RootLabReplayPolicy.MAX_INPUTS) { issue = "fixture-replay-input-limit"; return }
        if (segment.text.length > RootLabReplayPolicy.MAX_SOURCE_CHARS) { issue = "fixture-replay-invalid"; return }
        pending += Pending(segment)
    }

    @Synchronized fun outcome(segment: RootSpeechStream.Segment, outcome: RootTranslationAttempt.Outcome) {
        check(!closed) { "fixture-replay-incomplete" }
        if (issue != null) return
        // Identity binds an outcome to its actual queued segment, even if intervals collide.
        val entry = pending.firstOrNull { it.segment === segment }
        if (entry == null || entry.terminal != null) { issue = "fixture-replay-ambiguous"; return }
        entry.terminal = RootLabReplayPolicy.terminal(outcome)
    }

    /** Call only after both producer and translation worker have completed. */
    @Synchronized fun finish(): List<RootLabReplayPolicy.Captured> {
        check(!closed) { "fixture-replay-incomplete" }
        issue?.let { error(it) }
        val inputs = pending.map { RootLabReplayPolicy.Input(it.segment.text, it.segment.startUs, it.segment.endUs) }
        RootLabReplayPolicy.validate(inputs)
        val values = pending.mapIndexed { index, entry ->
            RootLabReplayPolicy.Captured(inputs[index], checkNotNull(entry.terminal) { "fixture-replay-incomplete" })
        }
        closed = true
        pending.clear()
        return values
    }
}
