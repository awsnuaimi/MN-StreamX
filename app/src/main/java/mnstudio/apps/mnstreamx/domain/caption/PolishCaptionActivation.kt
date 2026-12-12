package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus

/** Keeps a terminal reason across player rebindings without reloading native models. */
internal class PolishCaptionActivation(private val clockMs: () -> Long = System::currentTimeMillis) {
    private var requestedAtMs = 0L
    private var validationClaimed = false
    private var revision = 0L
    private var enabled = false
    private var terminal = CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_PAUSED))

    @Synchronized fun arm(): Boolean {
        revision++
        requestedAtMs = clockMs()
        validationClaimed = false
        enabled = true
        return true
    }

    @Synchronized fun request(): Long? = if (enabled) revision else null

    /** A saved Polish preference or a second binding cannot spend a new lab activation.
     * This claim belongs to one UI action. Only the service consumes the on-disk flag. */
    @Synchronized fun claimValidation(request: Long, armedAtMs: Long): Boolean {
        if (!enabled || revision != request || validationClaimed ||
            requestedAtMs <= armedAtMs || requestedAtMs > clockMs()) return false
        validationClaimed = true
        return true
    }

    @Synchronized fun paused(): CaptionPipelineState = terminal

    /** An old session cannot consume a retry registered while it was finishing. */
    @Synchronized fun complete(request: Long, result: CaptionPipelineState): Boolean {
        if (revision != request) return false
        enabled = false
        terminal = result
        return true
    }
}
