package mnstudio.apps.mnstreamx.data.caption.root

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.SystemClock
import mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridPolicy
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Explicit root-lab memory profiles, separate from Android's Java heap limit. */
internal class RootLabGuard(context: Context, private val report: JSONObject, private val save: () -> Unit) {
    private val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val started = SystemClock.elapsedRealtime()
    private var failure: String? = null
    private var finished = false
    private val rows = JSONArray().also { report.put("checkpoints", it) }
    private var peak = 0L
    private var lastSaved = 0L
    private val limits = RootLabMemoryProfile.forMode(report.optString("mode"))
    private val pssSampler = RootPssSampler(SystemClock::elapsedRealtime, Debug::getPss,
        intervalMillis = RootPssSampler.STEADY_INTERVAL_MS)
    @Synchronized fun fail(reason: String) { if (failure == null) failure = reason }
    @Synchronized fun check(stage: String, reserveMiB: Long = 0, projected: Boolean = false, persist: Boolean = true) = synchronized(report) {
        failure?.let { error(it) }
        check(!Thread.currentThread().isInterrupted) { "cancelled" }
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val status = File("/proc/self/status").readText()
        val rss = DirectLabPolicy.memoryKb(status, "VmRSS") ?: 0
        val rawHwm = DirectLabPolicy.memoryKb(status, "VmHWM") ?: 0
        // /proc counters are sampled independently during concurrent allocations.
        val hwm = if (rawHwm > 0) maxOf(rawHwm, rss) else 0
        peak = maxOf(peak, rss)
        val pss = if (limits.pssKiB != null) pssSampler.sample(force = projected || persist) else null
        val reason = if (SystemClock.elapsedRealtime() - started >= 180000) "deadline" else
            RootLabMemoryProfile.refusal(limits,
                DirectHybridPolicy.Memory(rss, hwm, info.availMem, info.threshold, info.lowMemory),
                pss?.kiB, reserveMiB, projected)
        report.put("peak_sampled_rss_kib", peak).put("process_hwm_kib", hwm)
        if (pss != null) report.put("peak_sampled_pss_kib", pss.peakKiB)
            .put("pss_probe_count", pss.probes).put("pss_probe_total_ms", pss.probeMillis)
            .put("pss_min_interval_ms", pssSampler.intervalMillis).put("pss_forced_probe_count", pss.forcedProbes)
        val now = SystemClock.elapsedRealtime()
        if ((persist || reason != null) && (rows.length() < 150 || reason != null)) {
            report.put("stage", stage)
            val row = JSONObject().put("stage", stage).put("rss_kib", rss).put("hwm_kib", rawHwm)
                .put("pss_kib", pss?.kiB ?: Debug.getPss()).put("available_bytes", info.availMem)
                .put("system_threshold_bytes", info.threshold).put("system_low_memory", info.lowMemory)
                .put("reserve_mib", reserveMiB).put("projected", projected).put("elapsed_ms", now - started)
            if (projected) row.put("growth_reserve_mib", DirectHybridPolicy.OVERLAP_RESERVE_MIB)
                .put("projected_rss_kib", rss + (reserveMiB + DirectHybridPolicy.OVERLAP_RESERVE_MIB) * 1024)
            if (pss != null) {
                row.put("pss_sample_age_ms", pss.ageMillis)
                if (projected) row.put("projected_pss_kib",
                    pss.kiB + (reserveMiB + DirectHybridPolicy.OVERLAP_RESERVE_MIB) * 1024)
            }
            if (reason != null) row.put("refusal", reason)
            rows.put(row)
        }
        if (persist || reason != null || now - lastSaved >= 5000) { lastSaved = now; save() }
        if (reason != null) { failure = reason; error(reason) }
    }
    @Synchronized fun finish() { finished = true }
    @Synchronized fun poll() {
        if (finished) return
        try { check("periodic", persist = false) }
        catch (_: Exception) { fail("guard-stopped") }
    }
}