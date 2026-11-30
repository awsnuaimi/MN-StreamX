package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.CaptionMemoryOrigin
import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionStage
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus

internal object CaptionMemoryPressure {
    fun callbackProgress(check: CaptionResourceCheck, level: Int?, stage: CaptionStage?) =
        progress(check, if (level == null) CaptionMemoryOrigin.LOW_MEMORY_CALLBACK else CaptionMemoryOrigin.TRIM,
            level).copy(status = if (check.allowed) CaptionStatus.LISTENING else check.failure, stage = stage)

    fun canRecover(progress: CaptionProgress): Boolean =
        progress.status in setOf(CaptionStatus.MEMORY_PRESSURE, CaptionStatus.LOW_MEMORY) &&
            progress.memoryOrigin in setOf(CaptionMemoryOrigin.TRIM, CaptionMemoryOrigin.LOW_MEMORY_CALLBACK,
                CaptionMemoryOrigin.WORKING_SET)

    fun progress(check: CaptionResourceCheck, origin: CaptionMemoryOrigin, level: Int? = null) =
        CaptionProgress(check.failure, availableMb = check.availableMb,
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