package mnstudio.apps.mnstreamx.data.caption.root

/** Explicit lab modes only. The live runner keeps the runtime's one-thread default. */
internal object RootLabThreadPolicy {
    const val POLICY = "lab-mt-two-threads-v1"
    const val CONTROL_MODE = "resident-control-2t"
    const val CONTINUOUS_MODE = "continuous-budgeted-2t"

    fun intraOpThreads(mode: String): Int = when (mode) {
        CONTROL_MODE, CONTINUOUS_MODE, RootLabProbePolicy.MODE, RootLabReplayPolicy.MODE -> 2
        else -> 1
    }

    fun requiredControl(mode: String): String? = when (mode) {
        CONTINUOUS_MODE, RootLabProbePolicy.MODE, RootLabReplayPolicy.MODE -> CONTROL_MODE
        "continuous-speech", RootLabMemoryProfile.BUDGETED_MODE -> "resident-control"
        else -> null
    }

    fun comparisonReady(mode: String, savedMode: String?, parity: String?, threads: Int?): Boolean {
        val required = requiredControl(mode) ?: return false
        if (savedMode != required || parity != "passed") return false
        // Historical one-thread controls did not record thread count. Candidate controls must.
        return if (intraOpThreads(mode) == 2) threads == 2 else threads == null || threads == 1
    }
}
