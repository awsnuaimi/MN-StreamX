package mnstudio.apps.mnstreamx.data.caption.direct

import mnstudio.apps.mnstreamx.data.caption.PackedMarianVocabulary

/** One verified model per live translator. Immutable managed arrays only; no native handles.
 * Clear on route change, memory refusal, low headroom, or translator close. */
internal class DirectVocabularyCache {
    private var value: PackedMarianVocabulary? = null
    @Synchronized fun acquire(build: () -> PackedMarianVocabulary,
        onReuse: () -> Unit = {}): PackedMarianVocabulary {
        value?.let { onReuse(); return it }
        return build().also { value = it }
    }
    @Synchronized fun clear() { value = null }
    @Synchronized fun hasValue(): Boolean = value != null

    companion object {
        /** Retention is more conservative than the speech gate, not a replacement for it. */
        fun retain(available: Long, threshold: Long, low: Boolean): Boolean {
            val reserve = maxOf(32 * DirectLabPolicy.MIB, threshold.coerceAtLeast(0))
            val allocation = 232 * DirectLabPolicy.MIB // Polish speech estimate 216 + extra 16 MiB.
            return !low && reserve <= Long.MAX_VALUE - allocation && available > reserve + allocation
        }
    }
}
