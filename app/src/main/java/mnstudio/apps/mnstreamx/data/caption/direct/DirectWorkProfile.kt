package mnstudio.apps.mnstreamx.data.caption.direct

/** Bounded lab-only aggregates. Scopes are inclusive and workers may overlap;
 * their times must not be added as an end-to-end duration. No event/text retention. */
internal class DirectWorkProfile(private val nowNanos: () -> Long = System::nanoTime,
    private val cpuNanos: (() -> Long)? = null) {
    enum class Scope {
        SETUP_CHECK, MT_CHECK, ASR_CHECK, MT_ENGINE_SETUP, MT_BUFFER_SETUP, MT_GRAPH_OPEN,
        INPUT_TOKENIZE, ENCODER_RUN, FIRST_DECODER_RUN, CACHED_DECODER_RUN,
        LOGITS_COPY, TOKEN_SELECT, OUTPUT_DECODE, MT_POLL_WAIT, MT_QUEUE_AGE, MT_JOB, MT_PARK,
        ASR_MODEL_LOAD, ASR_ACCEPT, ASR_FINISH, ASR_RESET, ASR_BOUNDARY, MT_VOCAB_BUILD, MT_VOCAB_REUSE
    }
    data class Sample(val scope: Scope, val calls: Long, val failures: Long,
        val wallSamples: Long, val wallNanos: Long, val maxWallNanos: Long,
        val cpuSamples: Long, val cpuNanos: Long, val maxCpuNanos: Long)
    private class Stats {
        var calls = 0L; var failures = 0L
        var wallSamples = 0L; var wall = 0L; var maxWall = 0L
        var cpuSamples = 0L; var cpu = 0L; var maxCpu = 0L
    }
    private val stats = Array(Scope.values().size) { Stats() }
    private fun read(clock: () -> Long): Long? = try { clock() } catch (_: Exception) { null }
    private fun cpu(): Long? = cpuNanos?.let { read(it)?.takeIf { value -> value >= 0 } }
    fun mark(): Long? = read(nowNanos)
    private fun duration(start: Long?, end: Long?): Long? =
        if (start == null || end == null) null else (end - start).takeIf { it >= 0 }
    private fun add(a: Long, b: Long): Long = if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
    @Synchronized private fun record(scope: Scope, wall: Long?, cpu: Long?, failed: Boolean) {
        val row = stats[scope.ordinal]
        row.calls = add(row.calls, 1)
        if (failed) row.failures = add(row.failures, 1)
        if (wall != null) {
            row.wallSamples = add(row.wallSamples, 1); row.wall = add(row.wall, wall)
            row.maxWall = maxOf(row.maxWall, wall)
        }
        if (cpu != null) {
            row.cpuSamples = add(row.cpuSamples, 1); row.cpu = add(row.cpu, cpu)
            row.maxCpu = maxOf(row.maxCpu, cpu)
        }
    }
    fun <T> measure(scope: Scope, work: () -> T): T {
        val began = mark(); val cpuStart = cpu()
        var failed = true
        try {
            val result = work(); failed = false
            return result
        } finally {
            val cpuEnd = cpu(); val ended = mark()
            record(scope, duration(began, ended), duration(cpuStart, cpuEnd), failed)
        }
    }
    /** Wall age since producer emission, not media time, display latency or CPU work. */
    fun elapsedFrom(scope: Scope, began: Long?) = record(scope, duration(began, mark()), null, false)
    @Synchronized fun snapshot(): List<Sample> = Scope.values().mapNotNull { scope ->
        val r = stats[scope.ordinal]
        if (r.calls == 0L) null else Sample(scope, r.calls, r.failures,
            r.wallSamples, r.wall, r.maxWall, r.cpuSamples, r.cpu, r.maxCpu)
    }
}

/** Nullable return values must not run the operation twice through an Elvis fallback. */
internal fun <T> profileWork(profile: DirectWorkProfile?, scope: DirectWorkProfile.Scope, work: () -> T): T =
    if (profile == null) work() else profile.measure(scope, work)
