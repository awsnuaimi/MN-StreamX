package mnstudio.apps.mnstreamx.data.caption.root

/** Explicit lab modes only. The live runner keeps the runtime's one-thread default. */
internal object RootLabThreadPolicy {
    const val POLICY = "lab-mt-two-threads-v1"
    const val CONTROL_MODE = "resident-control-2t"
    const val CONTINUOUS_MODE = "continuous-budgeted-2t"
    const val STANDARD_TWO = "continuous-standard-2t"
    const val CONTROL_THREE = "resident-control-3t"
    const val STANDARD_THREE = "continuous-standard-3t"
    const val STANDARD_POLICY = "resident-standard-threads-v1"
    fun standardContinuous(mode: String) = mode == STANDARD_TWO || mode == STANDARD_THREE || RootEndurancePolicy.plan(mode) != null
    fun residentControl(mode: String) = mode == "resident-control" || mode == CONTROL_MODE || mode == CONTROL_THREE

    fun intraOpThreads(mode: String): Int = when (mode) {
        CONTROL_MODE, CONTINUOUS_MODE, STANDARD_TWO, RootLabProbePolicy.MODE, RootLabReplayPolicy.MODE -> 2
        CONTROL_THREE, STANDARD_THREE -> 3
        else -> if (RootEndurancePolicy.plan(mode) != null) 2 else 1
    }

    fun requiredControl(mode: String): String? = when (mode) {
        CONTINUOUS_MODE, STANDARD_TWO, RootLabProbePolicy.MODE, RootLabReplayPolicy.MODE -> CONTROL_MODE
        STANDARD_THREE -> CONTROL_THREE
        "continuous-speech", RootLabMemoryProfile.BUDGETED_MODE -> "resident-control"
        else -> if (RootEndurancePolicy.plan(mode) != null) CONTROL_MODE else null
    }

    fun comparisonReady(mode: String, savedMode: String?, parity: String?, threads: Int?): Boolean {
        val required = requiredControl(mode) ?: return false
        if (savedMode != required || parity != "passed") return false
        // Historical one-thread controls did not record thread count. Candidate controls must.
        val expected = intraOpThreads(mode)
        return if (expected > 1) threads == expected else threads == null || threads == 1
    }
}
