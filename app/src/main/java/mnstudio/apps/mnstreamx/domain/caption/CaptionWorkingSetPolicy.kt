package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.repository.CaptionDeviceStats
import mnstudio.apps.mnstreamx.domain.model.TranslationBackend

/** Conservative opt-in to retaining both inference stages; unknown/32-bit TVs stay serial. */
internal object CaptionWorkingSetPolicy {
    fun retain(stats: CaptionDeviceStats?): Boolean = stats != null &&
        stats.abi in setOf("arm64-v8a", "x86_64") && stats.totalMemoryMb >= 3072 && stats.availableMemoryMb >= 1024
    fun initialWindow(stats: CaptionDeviceStats?, backend: TranslationBackend = TranslationBackend.OFFLINE): Int =
        if (backend == TranslationBackend.OFFLINE_POLISH_VOSK && !retain(stats)) 2000
        else if (stats == null) 5000 else 3500
}