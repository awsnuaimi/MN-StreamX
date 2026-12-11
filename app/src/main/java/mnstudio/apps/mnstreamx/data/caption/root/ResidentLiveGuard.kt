package mnstudio.apps.mnstreamx.data.caption.root

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.SystemClock
import mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridPolicy
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.caption.CaptionMemoryException
import mnstudio.apps.mnstreamx.domain.caption.CaptionResourceCheck
import mnstudio.apps.mnstreamx.domain.model.CaptionStage
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus
import java.io.File

/** Cooperative native checkpoints, independent RSS/PSS/system limits, no transcript or disk log. */
internal class ResidentLiveGuard(context: Context,
    private val limits: RootLabMemoryProfile.Limits = RootLabMemoryProfile.Limits.BUDGETED,
    private val observe: (Long, Long, Long, String?) -> Unit = { _, _, _, _ -> }) {
    private val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val pss = RootPssSampler(SystemClock::elapsedRealtime, Debug::getPss,
        intervalMillis = RootPssSampler.STEADY_INTERVAL_MS)
    private var lastProbe = Long.MIN_VALUE
    private var lastLog = Long.MIN_VALUE
    private var stopped: CaptionResourceCheck? = null
    @Synchronized fun check(extraMiB: Long = 0, projected: Boolean = false, force: Boolean = false) {
        stopped?.let { throw CaptionMemoryException(it) }
        val now = SystemClock.elapsedRealtime()
        val reuseMs = if (limits == RootLabMemoryProfile.Limits.LIVE_VALIDATION) 100 else 250
        if (!force && !projected && extraMiB == 0L && lastProbe != Long.MIN_VALUE && now - lastProbe < reuseMs) return
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val status = File("/proc/self/status").readText()
        val rss = DirectLabPolicy.memoryKb(status, "VmRSS") ?: 0
        val rawHwm = DirectLabPolicy.memoryKb(status, "VmHWM") ?: 0
        val sample = pss.sample(force = projected || force)
        lastProbe = SystemClock.elapsedRealtime()
        val refusal = RootLabMemoryProfile.refusal(limits,
            DirectHybridPolicy.Memory(rss, if (rawHwm > 0) maxOf(rawHwm, rss) else 0,
                info.availMem, info.threshold, info.lowMemory), sample.kiB, extraMiB, projected)
        observe(rss, rawHwm, sample.peakKiB, refusal)
        if (lastLog == Long.MIN_VALUE || now - lastLog >= 4000 || refusal != null) {
            lastLog = now
            CaptionDiagnosticJournal.record("RESIDENT_MEMORY", 0,
                "rss_mb=${rss / 1024},pss_mb=${sample.kiB / 1024},hwm_mb=${rawHwm / 1024},peak_pss_mb=${sample.peakKiB / 1024}")
        }
        if (refusal != null) CaptionDiagnosticJournal.record("RESIDENT_GUARD", 0,
            "reason=${refusal.replace('-', '_')}")
        if (refusal != null) throw CaptionMemoryException(CaptionResourceCheck(false,
            if (info.lowMemory) CaptionStatus.MEMORY_PRESSURE else CaptionStatus.LOW_MEMORY,
            availableMb = info.availMem / DirectLabPolicy.MIB,
            stage = CaptionStage.TRANSLATION, systemThresholdMb = info.threshold / DirectLabPolicy.MIB,
            systemLowMemory = info.lowMemory).also { stopped = it })
    }
}
