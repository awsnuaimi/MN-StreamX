package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.data.caption.direct.DirectWorkProfile
import mnstudio.apps.mnstreamx.data.caption.direct.DirectWorkProfile.Scope
import org.json.JSONArray
import org.json.JSONObject

/** Fixed report keys only. Snapshot once after workers join; no per-token JSON or disk writes. */
internal class RootLabWorkProfile(val work: DirectWorkProfile) {
    fun voice(delegate: RootSpeechRecognizer): RootSpeechRecognizer = object : RootSpeechRecognizer {
        override fun accept(pcm: ShortArray) = work.measure(Scope.ASR_ACCEPT) { delegate.accept(pcm) }
        override fun finish() = work.measure(Scope.ASR_FINISH) { delegate.finish() }
        override fun reset() = work.measure(Scope.ASR_RESET) { delegate.reset() }
        override fun boundary() = work.measure(Scope.ASR_BOUNDARY) { delegate.boundary() }
    }
    fun writeTo(report: JSONObject) {
        // Never hold the report lock while acquiring the collector lock.
        val rows = JSONArray()
        for (row in work.snapshot()) rows.put(JSONObject().put("scope", row.scope.name)
            .put("calls", row.calls).put("failures", row.failures)
            .put("wall_samples", row.wallSamples).put("wall_total_ms", row.wallNanos / 1_000_000.0)
            .put("wall_max_ms", row.maxWallNanos / 1_000_000.0)
            .put("cpu_samples", row.cpuSamples).put("thread_cpu_total_ms", row.cpuNanos / 1_000_000.0)
            .put("thread_cpu_max_ms", row.maxCpuNanos / 1_000_000.0))
        val value = JSONObject().put("schema", 1).put("clock", "nanoTime")
            .put("cpu_clock", "threadCpuTimeNanos").put("current_thread_only", true)
            .put("inclusive_scopes", true).put("workers_can_overlap", true)
            .put("instrumented", true).put("regions", rows)
        synchronized(report) { report.put("work_profile", value) }
    }
}