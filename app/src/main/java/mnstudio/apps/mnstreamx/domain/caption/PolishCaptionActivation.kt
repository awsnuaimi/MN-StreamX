package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus

/** Keeps a terminal reason across player rebindings without reloading native models. */
internal class PolishCaptionActivation {
    private var revision = 0L
    private var enabled = false
    private var terminal = CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_PAUSED))

    @Synchronized fun arm(): Boolean {
        revision++
        enabled = true
        return true
    }

    @Synchronized fun request(): Long? = if (enabled) revision else null

    @Synchronized fun paused(): CaptionPipelineState = terminal

    /** An old session cannot consume a retry registered while it was finishing. */
    @Synchronized fun complete(request: Long, result: CaptionPipelineState): Boolean {
        if (revision != request) return false
        enabled = false
        terminal = result
        return true
    }
}