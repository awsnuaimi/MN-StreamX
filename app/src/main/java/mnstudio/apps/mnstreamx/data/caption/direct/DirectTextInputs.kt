package mnstudio.apps.mnstreamx.data.caption.direct

/** Complete utterances, bounded by the actual prefix + pieces + EOS contract.
 * Original slots survive an independently rejected neighbour. No native graphs
 * or tensors are allocated by this preflight. */
internal object DirectTextInputs {
    private const val MAX_TOKENS = 192
    data class Input(val index: Int, val ids: LongArray)

    fun prepare(texts: List<String>, encode: (String) -> LongArray,
        onRejected: ((Int, String) -> Unit)? = null): List<Input> {
        require(texts.size in 1..DirectLabPolicy.MAX_GROUP)
        val accepted = ArrayList<Input>(texts.size)
        for ((index, text) in texts.withIndex()) {
            val ids = try {
                encode(text).also { require(it.size in 2..MAX_TOKENS) { "Caption token budget exceeded" } }
            } catch (error: IllegalArgumentException) {
                if (onRejected == null) throw error
                onRejected(index, "input_limit")
                continue
            }
            accepted.add(Input(index, ids))
        }
        return accepted
    }
}