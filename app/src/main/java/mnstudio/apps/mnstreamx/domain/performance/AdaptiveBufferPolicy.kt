package mnstudio.apps.mnstreamx.domain.performance

/** Values are media time at 1x; the byte target remains unchanged in all profiles. */
enum class LiveBufferProfile(val startMs: Int, val minMs: Int, val maxMs: Int,
    val resumeMs: Int, val repeatMs: Int, val frequentMs: Int) {
    NORMAL(500, 8_000, 20_000, 3_000, 5_000, 8_000),
    HIGH(1_500, 12_000, 25_000, 5_000, 8_000, 10_000),
    MAXIMUM(3_000, 15_000, 30_000, 8_000, 10_000, 12_000)
}

enum class BufferDecisionReason {
    UNIDENTIFIED, MEMORY_LOADING, NO_EVIDENCE, LEARNED_NORMAL, LEARNED_WEAK, RESOURCE_GUARD,
    NO_RECORD, EXPIRED, CLOCK_ROLLBACK, INSUFFICIENT_EVIDENCE, INCONCLUSIVE_SCORE, MANUAL
}

enum class BufferResourceBlocker { UNAVAILABLE, SYSTEM_LOW, AVAILABLE_RAM, HEAP_HEADROOM }

data class LiveBufferDecisionSnapshot(val priorScore: Int?, val requested: LiveBufferProfile,
    val effective: LiveBufferProfile, val reason: BufferDecisionReason, val downgraded: Boolean,
    val initial: LiveBufferProfile = effective, val resourceBlocker: BufferResourceBlocker? = null)

internal data class BufferResources(val availableBytes: Long, val lowThresholdBytes: Long,
    val lowMemory: Boolean, val heapHeadroomBytes: Long) {
    fun blocker(): BufferResourceBlocker? = when {
        lowMemory -> BufferResourceBlocker.SYSTEM_LOW
        availableBytes < maxOf(384 * MIB,
            lowThresholdBytes.coerceIn(0L, Long.MAX_VALUE - 128 * MIB) + 128 * MIB) -> BufferResourceBlocker.AVAILABLE_RAM
        heapHeadroomBytes < 32 * MIB -> BufferResourceBlocker.HEAP_HEADROOM
        else -> null
    }
    fun allowsAdaptive(): Boolean = blocker() == null
    companion object { const val MIB = 1024L * 1024 }
}

/** One decision per channel selection. Player thread reads an immutable volatile snapshot.
 *  Only the owner on the application thread may downgrade it. Never upgrades in-place. */
internal class AdaptiveBufferDecision private constructor(initial: LiveBufferDecisionSnapshot) {
    @Volatile private var value = initial
    fun snapshot() = value
    fun profile() = value.effective
    fun checkResources(resources: BufferResources?) {
        val current = value
        if (current.effective != LiveBufferProfile.NORMAL && resources?.allowsAdaptive() != true) {
            value = current.copy(effective = LiveBufferProfile.NORMAL,
                reason = BufferDecisionReason.RESOURCE_GUARD, downgraded = true,
                resourceBlocker = if (resources == null) BufferResourceBlocker.UNAVAILABLE else resources.blocker())
        }
    }

    companion object {
        fun select(identified: Boolean, learned: StabilityMemoryResult?, resources: BufferResources?,
            manual: LiveBufferProfile? = null): AdaptiveBufferDecision {
            val requested = manual ?: when (learned?.recommendation) {
                StabilityRecommendation.HIGH -> LiveBufferProfile.HIGH
                StabilityRecommendation.MAXIMUM -> LiveBufferProfile.MAXIMUM
                else -> LiveBufferProfile.NORMAL
            }
            val reason = when {
                manual != null -> BufferDecisionReason.MANUAL
                !identified -> BufferDecisionReason.UNIDENTIFIED
                learned == null -> BufferDecisionReason.MEMORY_LOADING
                learned.recommendation == StabilityRecommendation.UNKNOWN -> when (learned.lookupReason) {
                    StabilityLookupReason.NO_RECORD -> BufferDecisionReason.NO_RECORD
                    StabilityLookupReason.EXPIRED -> BufferDecisionReason.EXPIRED
                    StabilityLookupReason.CLOCK_ROLLBACK -> BufferDecisionReason.CLOCK_ROLLBACK
                    StabilityLookupReason.INSUFFICIENT_EVIDENCE -> BufferDecisionReason.INSUFFICIENT_EVIDENCE
                    StabilityLookupReason.INCONCLUSIVE_SCORE -> BufferDecisionReason.INCONCLUSIVE_SCORE
                    else -> BufferDecisionReason.NO_EVIDENCE
                }
                requested == LiveBufferProfile.NORMAL -> BufferDecisionReason.LEARNED_NORMAL
                else -> BufferDecisionReason.LEARNED_WEAK
            }
            val chosen = if (identified || manual != null) requested else LiveBufferProfile.NORMAL
            val blocked = chosen != LiveBufferProfile.NORMAL && resources?.allowsAdaptive() != true
            val initial = if (blocked) LiveBufferProfile.NORMAL else chosen
            return AdaptiveBufferDecision(LiveBufferDecisionSnapshot(learned?.score?.takeIf { identified }, chosen,
                initial, if (blocked) BufferDecisionReason.RESOURCE_GUARD else reason, blocked,
                resourceBlocker = if (!blocked) null else if (resources == null) BufferResourceBlocker.UNAVAILABLE else resources.blocker()))
        }
    }
}

/** Adaptive loader uses its own hysteresis; normal delegates to Media3 unchanged. */
internal object AdaptiveBufferLoading {
    fun shouldLoad(bufferedUs: Long, speed: Float, bytes: Int, byteTarget: Int,
        profile: LiveBufferProfile, wasLoading: Boolean): Boolean {
        // A small playable floor prevents a byte-target deadlock for high bitrate streams.
        if (bufferedUs < 500_000L) return true
        if (bytes >= byteTarget) return false
        val maxUs = profile.maxMs * 1_000L
        val minUs = (profile.minMs * 1_000L * maxOf(speed, 1f)).toLong().coerceAtMost(maxUs)
        return when {
            bufferedUs < minUs -> true
            bufferedUs >= maxUs -> false
            else -> wasLoading
        }
    }
}