package mnstudio.apps.mnstreamx.data.caption.direct

/** Serial shared engine only. A text benchmark permits a guarded T2 trial, not
 * live certification. No access to player CPU/buffer feedback in this service. */
internal class DirectNativeThreadController {
    enum class Reason { ORIGINAL, UNQUALIFIED, CPU, THERMAL, MEMORY, WARMUP, COOLDOWN, BALANCED }
    data class Decision(val threads: Int, val reason: Reason)
    private var stable = 0
    private var selected = 1
    private var cooldown = 0

    fun select(shared: Boolean, qualified: Boolean, processors: Int, thermal: Int?,
        available: Long, threshold: Long, rssKiB: Long, low: Boolean): Decision {
        fun eco(reason: Reason): Decision {
            stable = 0; selected = 1
            return Decision(1, reason)
        }
        if (!shared) return eco(Reason.ORIGINAL)
        if (!qualified) return eco(Reason.UNQUALIFIED)
        if (processors < 4) return eco(Reason.CPU)
        // Android thermal status 0=none, 1=light. Unknown is deliberately T1.
        if (thermal == null || thermal !in 0..1) return eco(Reason.THERMAL)
        val reserve = maxOf(96 * DirectLabPolicy.MIB, threshold)
        // Keep the 192 MiB largest-graph budget plus an additional margin for
        // worker stacks/temporary buffers. Admission and every graph check still
        // use their unchanged limits; this is only an extra T2 eligibility test.
        val extra = (192L + if (selected == 2) 24 else 32) * DirectLabPolicy.MIB
        if (low || threshold < 0 || rssKiB !in 1..(128 * 1024L) ||
            reserve > Long.MAX_VALUE - extra || available <= reserve + extra) return eco(Reason.MEMORY)
        if (cooldown > 0) { cooldown--; return eco(Reason.COOLDOWN) }
        stable = (stable + 1).coerceAtMost(2)
        if (stable < 2) return Decision(1, Reason.WARMUP)
        selected = 2
        return Decision(2, Reason.BALANCED)
    }

    /** Called after a resource/deadline failure, once all native owners unwind. */
    fun backoff() { selected = 1; stable = 0; cooldown = 3 }
}
