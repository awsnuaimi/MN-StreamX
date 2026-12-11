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
import java.util.concurrent.atomic.AtomicReference

/** Explicit root-lab memory profiles, separate from Android's Java heap limit. */
internal class RootLabGuard(context: Context, private val report: JSONObject, private val save: () -> Unit) {
    private val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val started = SystemClock.elapsedRealtime()
    private val failure = AtomicReference<String?>()
    private var finished = false
    private val rows = JSONArray().also { report.put("checkpoints", it) }
    private var peak = 0L
    private var lastSaved = 0L
    private val mode = report.optString("mode")
    private val endurance = RootEndurancePolicy.plan(mode)
    private val projection = endurance?.let { RootEnduranceProjection() }
    private var minAvailable = Long.MAX_VALUE
    private val deadlineMillis = RootEndurancePolicy.deadlineMillis(mode)
    private val limits = RootLabMemoryProfile.forMode(mode)
    private val pssSampler = RootPssSampler(SystemClock::elapsedRealtime, Debug::getPss,
        intervalMillis = RootLabProbePolicy.pssInterval(mode))
    private val probes = RootLabProbeGate(RootLabProbePolicy.reuseMillis(mode),
        SystemClock::elapsedRealtime, ::ensureActive)
    fun fail(reason: String) { failure.compareAndSet(null, reason) }
    private fun ensureActive() {
        failure.get()?.let { error(it) }
        check(!Thread.currentThread().isInterrupted) { "cancelled" }
        if (RootLabProbePolicy.usesReuse(mode) && SystemClock.elapsedRealtime() - started >= deadlineMillis) {
            fail("deadline"); error("deadline")
        }
    }
    fun check(stage: String, reserveMiB: Long = 0, projected: Boolean = false, persist: Boolean = true) {
        val fresh = RootLabProbePolicy.requiresFresh(stage, reserveMiB, projected, persist) ||
            SystemClock.elapsedRealtime() - started >= deadlineMillis
        probes.check(fresh) { readFull(stage, reserveMiB, projected, persist) }
    }
    private fun readFull(stage: String, reserveMiB: Long, projected: Boolean, persist: Boolean): Long? = synchronized(report) {
        val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
        val status = File("/proc/self/status").readText()
        val rss = DirectLabPolicy.memoryKb(status, "VmRSS") ?: 0
        val rawHwm = DirectLabPolicy.memoryKb(status, "VmHWM") ?: 0
        // /proc counters are sampled independently during concurrent allocations.
        val hwm = if (rawHwm > 0) maxOf(rawHwm, rss) else 0
        peak = maxOf(peak, rss)
        val effectiveReserve = if (stage == "translate-utterance" && projection != null)
            maxOf(reserveMiB, projection.extraMiB()) else reserveMiB
        projection?.sample(rss, hwm)
        if (stage == "translation-complete") projection?.finish()
        if (stage == "translate-utterance") projection?.begin(rss, hwm)
        if (projection != null) {
            minAvailable = minOf(minAvailable, info.availMem)
            report.put("endurance_min_available_bytes", minAvailable)
                .put("mt_projection_growth_mib", projection.extraMiB() + DirectHybridPolicy.OVERLAP_RESERVE_MIB)
                .put("mt_observed_growth_max_kib", projection.maxGrowthKiB)
                .put("mt_projection_completed_jobs", projection.completedJobs)
        }
        val pssSampleBeganAt = SystemClock.elapsedRealtime()
        val pss = if (limits.pssKiB != null) pssSampler.sample(force = projected || persist) else null
        val reason = if (SystemClock.elapsedRealtime() - started >= deadlineMillis) "deadline" else
            RootLabMemoryProfile.refusal(limits,
                DirectHybridPolicy.Memory(rss, hwm, info.availMem, info.threshold, info.lowMemory),
                pss?.kiB, effectiveReserve, projected)
        // Publish refusals before report/file work for concurrent fast-path checks to observe.
        if (reason != null) fail(reason)
        report.put("peak_sampled_rss_kib", peak).put("process_hwm_kib", hwm)
        if (pss != null) report.put("peak_sampled_pss_kib", pss.peakKiB)
            .put("pss_probe_count", pss.probes).put("pss_probe_total_ms", pss.probeMillis)
            .put("pss_min_interval_ms", pssSampler.intervalMillis).put("pss_forced_probe_count", pss.forcedProbes)
        val now = SystemClock.elapsedRealtime()
        writeProbeStats()
        if (endurance != null && (persist || reason != null) && rows.length() >= 60) {
            rows.remove(12) // preserve admission/initialization and the latest checkpoints
            report.put("checkpoints_rolled", report.optLong("checkpoints_rolled") + 1)
        }
        if ((persist || reason != null) && (rows.length() < (if (endurance != null) 60 else 150) || reason != null)) {
            report.put("stage", stage)
            val row = JSONObject().put("stage", stage).put("rss_kib", rss).put("hwm_kib", rawHwm)
                .put("pss_kib", pss?.kiB ?: Debug.getPss()).put("available_bytes", info.availMem)
                .put("system_threshold_bytes", info.threshold).put("system_low_memory", info.lowMemory)
                .put("reserve_mib", effectiveReserve).put("projected", projected).put("elapsed_ms", now - started)
            if (projected) row.put("growth_reserve_mib", DirectHybridPolicy.OVERLAP_RESERVE_MIB)
                .put("projected_rss_kib", rss + (effectiveReserve + DirectHybridPolicy.OVERLAP_RESERVE_MIB) * 1024)
            if (pss != null) {
                row.put("pss_sample_age_ms", pss.ageMillis)
                if (projected) row.put("projected_pss_kib",
                    pss.kiB + (effectiveReserve + DirectHybridPolicy.OVERLAP_RESERVE_MIB) * 1024)
            }
            if (reason != null) row.put("refusal", reason)
            rows.put(row)
        }
        if (reason != null || now - lastSaved >= 5000 || (persist &&
                (endurance == null || stage == "admission" || stage == "owners-closed"))) { lastSaved = now; save() }
        if (reason != null) error(reason)
        pss?.let { pssSampleBeganAt + (RootLabProbePolicy.PSS_MAX_AGE_MS - it.ageMillis).coerceAtLeast(0) }
    }
    private fun writeProbeStats() {
        if (!RootLabProbePolicy.usesReuse(mode)) return
        val stats = probes.stats()
        report.put("memory_guard_policy", RootLabProbePolicy.POLICY)
            .put("memory_guard_sampling", JSONObject().put("snapshot_reuse_limit_ms", RootLabProbePolicy.reuseMillis(mode))
                .put("pss_reuse_age_limit_ms", RootLabProbePolicy.PSS_MAX_AGE_MS)
                .put("periodic_interval_ms", 100).put("requests", stats.requests)
                .put("physical_probes", stats.probes).put("coalesced_checks", stats.reused)
                .put("probe_failures", stats.failures).put("physical_probe_total_ms", stats.probeMillis)
                .put("max_reused_snapshot_age_ms", stats.maxReuseAgeMillis))
    }
    fun finish() = probes.locked { finished = true; synchronized(report) { writeProbeStats() } }
    fun poll() = probes.locked {
        if (finished) return@locked
        try { check("periodic", persist = false) }
        catch (_: Exception) { fail("guard-stopped") }
    }
}
