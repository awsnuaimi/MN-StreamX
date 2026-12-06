package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.delay
import mnstudio.apps.mnstreamx.domain.model.CaptionMemoryOrigin
import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus

/** Recover against the refused phase as well as cold speech admission, after worker cleanup. */
internal class CaptionMemoryRecovery(
    private val assess: () -> CaptionResourceCheck,
    private val pause: suspend () -> Unit = { delay(3_000) }
) {
    data class Result(val ready: Boolean, val progress: CaptionProgress)

    suspend fun await(interruption: CaptionProgress): Result {
        // RSS/PSS guards do not supply a free-RAM budget. A speech-only check cannot
        // establish their recovery, nor authorize a consumed resident trial to restart.
        val refusedBudget = interruption.requiredMb?.takeIf { it > 0 }
            ?: return Result(false, interruption)
        var consecutive = 0
        var latest = interruption
        repeat(10) {
            pause()
            val speech = assess()
            val required = maxOf(refusedBudget, speech.requiredMb ?: 0)
            val available = speech.availableMb
            val ready = speech.allowed && speech.systemLowMemory != true &&
                available != null && available > required
            val phase = if ((speech.requiredMb ?: 0) > refusedBudget) speech.stage else interruption.stage
            val check = speech.copy(allowed = ready, requiredMb = required, stage = phase,
                failure = if (speech.systemLowMemory == true) CaptionStatus.MEMORY_PRESSURE else speech.failure)
            latest = CaptionMemoryPressure.progress(check, interruption.memoryOrigin ?: CaptionMemoryOrigin.ADMISSION)
            if (ready) {
                if (++consecutive == 2) return Result(true, latest)
            } else consecutive = 0
        }
        return Result(false, latest)
    }
}