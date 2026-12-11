package mnstudio.apps.mnstreamx.data.caption.root

/** A separate lab candidate; no production or existing-mode cadence is changed. */
internal object RootLabProbePolicy {
    const val MODE = "continuous-budgeted-2t-probe"
    const val POLICY = "bounded-memory-snapshot-reuse-v1"
    const val REUSE_MS = 250L
    const val EARLY_PSS_MS = 350L
    const val PSS_MAX_AGE_MS = RootPssSampler.STEADY_INTERVAL_MS

    fun usesReuse(mode: String): Boolean = mode == MODE || mode == RootLabReplayPolicy.MODE || RootEndurancePolicy.plan(mode) != null
    fun reuseMillis(mode: String): Long = if (RootEndurancePolicy.plan(mode) != null) 100L else if (usesReuse(mode)) REUSE_MS else 0L
    fun pssInterval(mode: String): Long =
        if (usesReuse(mode)) EARLY_PSS_MS else RootPssSampler.STEADY_INTERVAL_MS

    fun requiresFresh(stage: String, reserveMiB: Long, projected: Boolean, persist: Boolean): Boolean =
        stage == "periodic" || reserveMiB != 0L || projected || persist
}
