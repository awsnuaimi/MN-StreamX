package mnstudio.apps.mnstreamx.data.caption.root

/** Separate from resident trials; explicit T2 candidate validation does not certify live playback. */
internal object SerialSharedPolicy {
    const val MODE = "serial-shared-control"
    const val GRAPH_POLICY = "serial-external-shared-v1"
    const val MAX_RSS_KIB = 384 * 1024L
    const val SAMPLE_COUNT = 12
    fun threads(mode: String): Int? = when (mode) {
        MODE -> 1
        "$MODE-2t" -> 2
        "$MODE-3t" -> 3
        "$MODE-4t" -> 4
        else -> null
    }
    data class Evidence(val mode: String, val build: Long, val revision: String,
        val completed: Boolean, val fresh: Boolean, val graphPolicy: String,
        val parity: Boolean, val threads: Int, val interThreads: Int,
        val peakRss: Long, val hwm: Long, val sampleCount: Int,
        val storeDigest: String, val translationMs: Long)
    fun qualifies(e: Evidence, build: Long, revision: String, digest: String,
        baselineMs: Long): Boolean = e.mode == MODE && e.build == build && e.revision == revision &&
        e.completed && e.fresh && e.graphPolicy == GRAPH_POLICY && e.parity &&
        e.threads == 1 && e.interThreads == 1 && e.peakRss in 1..MAX_RSS_KIB &&
        e.hwm in e.peakRss..MAX_RSS_KIB && e.sampleCount == SAMPLE_COUNT &&
        digest.matches(Regex("[0-9a-f]{64}")) && e.storeDigest == digest &&
        baselineMs > 0 && e.translationMs in 1..baselineMs

    fun qualifiesT2(candidate: Evidence, sharedT1: Evidence, build: Long, revision: String,
        digest: String, originalMs: Long): Boolean {
        if (!qualifies(sharedT1, build, revision, digest, originalMs)) return false
        if (candidate.mode != "$MODE-2t" || candidate.threads != 2) return false
        // The ordinary T1 qualification remains unchanged. Require an additional
        // measurable gain and no material peak-memory regression for the T2 trial.
        return qualifies(candidate.copy(mode = MODE, threads = 1), build, revision, digest,
            sharedT1.translationMs - sharedT1.translationMs / 10) &&
            candidate.hwm <= sharedT1.hwm + 16 * 1024L
    }
}
