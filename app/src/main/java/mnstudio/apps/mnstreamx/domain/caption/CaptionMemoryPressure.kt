package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.CaptionMemoryOrigin
import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus

internal object CaptionMemoryPressure {
    /** Running-critical levels end before UI_HIDDEN. Background levels use a fresh RAM check. */
    fun stopOnTrim(level: Int, check: CaptionResourceCheck): Boolean =
        level in 15 until 20 || !check.allowed

    fun progress(check: CaptionResourceCheck, origin: CaptionMemoryOrigin, level: Int? = null,
        status: CaptionStatus = check.failure) = CaptionProgress(status, availableMb = check.availableMb,
        requiredMb = check.requiredMb, stage = check.stage, systemThresholdMb = check.systemThresholdMb,
        memoryOrigin = origin, trimLevel = level, systemLowMemory = check.systemLowMemory)

    fun record(progress: CaptionProgress, action: String) {
        val origin = progress.memoryOrigin ?: return
        CaptionDiagnosticJournal.record("CAPTION_MEMORY_SOURCE", 0,
            "source=${origin.name},action=$action,level=${progress.trimLevel ?: -1}")
        CaptionDiagnosticJournal.record("CAPTION_MEMORY_RAM", 0,
            "free=${progress.availableMb ?: -1},required=${progress.requiredMb ?: -1}")
        CaptionDiagnosticJournal.record("CAPTION_MEMORY_SYSTEM", 0,
            "threshold=${progress.systemThresholdMb ?: -1},stage=${progress.stage?.name ?: "UNKNOWN"},low=${progress.systemLowMemory ?: "UNKNOWN"}")
    }
}