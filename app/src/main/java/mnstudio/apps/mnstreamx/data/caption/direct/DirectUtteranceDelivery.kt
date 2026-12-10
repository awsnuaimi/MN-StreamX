package mnstudio.apps.mnstreamx.data.caption.direct

/** A result is complete only after every part of its original utterance arrives.
 * Independent native callbacks may arrive out of order (e.g. rejected inputs).
 * Never publish or cache a partial translation, even on a later deadline.
 */
internal class DirectUtteranceDelivery(private val sizes: List<Int>,
    private val delivered: (Int, String) -> Unit) {
    init { require(sizes.size in 1..3 && sizes.all { it >= 0 }) }
    private val parts = sizes.map { arrayOfNulls<String>(it) }
    private val owner = sizes.flatMapIndexed { index, size -> List(size) { index to it } }
    private val done = BooleanArray(sizes.size)
    val complete get() = done.all { it }

    fun deliverEmptyInputs() {
        sizes.indices.filter { sizes[it] == 0 && !done[it] }.forEach { finish(it, "") }
    }

    fun accept(flatIndex: Int, value: String) {
        val (index, part) = owner[flatIndex]
        check(!done[index] && parts[index][part] == null) { "Duplicate direct result" }
        parts[index][part] = value
        if (parts[index].all { it != null }) {
            val values = parts[index].map { checkNotNull(it) }
            finish(index, if (values.any { it.isBlank() }) "" else values.joinToString(" "))
        }
    }

    private fun finish(index: Int, value: String) {
        done[index] = true
        delivered(index, value)
    }
}
