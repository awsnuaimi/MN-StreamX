package mnstudio.apps.mnstreamx.domain.caption

import java.util.ArrayDeque

/** Bounded, content-free measurements for offline caption troubleshooting. */
object CaptionDiagnosticJournal {
    private const val LIMIT = 96
    private val totals = linkedMapOf<String, String>()
    private val totalStages = setOf("DIRECT_TOTAL", "DIRECT_LOSS_TOTAL", "DIRECT_AUDIO_TOTAL", "DIRECT_TIMING_TOTAL", "DIRECT_INPUT_TOTAL", "DIRECT_COVERAGE_TOTAL", "DIRECT_VOSK_TOTAL", "DIRECT_WARM_TOTAL", "DIRECT_TRIAL_TOTAL",
        "DIRECT_THREE_TOTAL", "DIRECT_FOUR_TOTAL", "DIRECT_SIX_TOTAL", "DIRECT_DISCARD_TOTAL", "DIRECT_SIGNAL_TOTAL", "DIRECT_FRESH_TOTAL", "DIRECT_BUDGET_TOTAL",
        "DIRECT_MT_OPEN_TOTAL", "DIRECT_MT_RUN_TOTAL", "DIRECT_MT_JVM_TOTAL", "DIRECT_VOCAB_TOTAL", "DIRECT_SHARED_TOTAL", "DIRECT_THREADS_TOTAL", "DIRECT_THREAD_TIMING_TOTAL",
        "RESIDENT_WORK_TOTAL", "RESIDENT_CUES_TOTAL", "RESIDENT_FLOW_TOTAL", "RESIDENT_AGE_TOTAL")
    private val entries = ArrayDeque<String>()
    @Synchronized fun record(stage: String, elapsedMs: Long, detail: String = "") {
        if (!stage.matches(Regex("[A-Z_]{2,32}"))) return
        val maxDetail = if (stage in totalStages) 96 else 64
        val suffix = if (detail.length <= maxDetail && detail.matches(Regex("[a-zA-Z0-9_=, -]*"))) detail else ""
        val line = "$stage | ${elapsedMs.coerceIn(0, 600_000)} ms" + if (suffix.isEmpty()) "" else " | $suffix"
        if (stage in totalStages) { totals[stage] = line; return }
        if (entries.size == LIMIT) entries.removeFirst()
        entries.addLast(line)
    }
    @Synchronized fun snapshot(): List<String> = entries.toList() + totals.values
    @Synchronized fun summaries(): List<String> = totals.values.toList()
    @Synchronized fun clearDirectTotals() = totals.clear()
    @Synchronized fun clear() { entries.clear(); totals.clear() }
}
