package mnstudio.apps.mnstreamx.data.caption.direct

/** Internal retry marker. A cleanup exception suppressing or replacing it vetoes retry. */
internal class DirectSharedGraphFailure(cause: Throwable) : IllegalStateException("shared-graph-failed", cause)

internal object DirectSharedRetry {
    fun pending(seen: BooleanArray): List<Int> = seen.indices.filterNot { seen[it] }
    fun allowed(error: DirectSharedGraphFailure): Boolean =
        error.suppressed.isEmpty() && error.cause?.suppressed?.isEmpty() == true
}
