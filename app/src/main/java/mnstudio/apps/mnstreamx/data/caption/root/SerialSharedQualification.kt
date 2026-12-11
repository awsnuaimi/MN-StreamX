package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import org.json.JSONObject
import java.io.File

internal object SerialSharedQualification {
    fun report(root: File, mode: String): JSONObject {
        val file = root.resolve("$mode.json")
        require(file.isFile && file.length() in 1..65536)
        return JSONObject(file.readText(Charsets.UTF_8)).also {
            require(it.optInt("schema") == 1 && it.optString("kind") == "root-caption-lab" &&
                it.optString("mode") == mode && it.optString("status") == "completed" &&
                it.optString("revision") == DirectLabPolicy.REVISION && it.optBoolean("fresh_process"))
        }
    }
    private fun evidence(row: JSONObject, count: Int) = SerialSharedPolicy.Evidence(
        row.optString("mode"), row.optLong("build_code"), row.optString("revision"),
        row.optString("status") == "completed", row.optBoolean("fresh_process"),
        row.optString("graph_policy"), row.optString("parity_with_serial") == "passed",
        row.optInt("mt_intra_op_threads"), row.optInt("mt_inter_op_threads"),
        row.optLong("peak_sampled_rss_kib"), row.optLong("process_hwm_kib"), count,
        row.optString("shared_manifest_sha256"), row.optLong("translation_ms"))

    /** Called only after validate succeeded under the same model-tree lock. */
    fun qualifyTwo(root: File, build: Long, checkActive: () -> Unit = {}): Boolean {
        checkActive()
        val original = report(root, "serial-control")
        val t1 = report(root, SerialSharedPolicy.MODE)
        val t2 = report(root, "${SerialSharedPolicy.MODE}-2t")
        val a = t1.getJSONArray("samples"); val b = t2.getJSONArray("samples")
        if (a.length() != SerialSharedPolicy.SAMPLE_COUNT || b.length() != a.length()) return false
        for (i in 0 until a.length()) {
            val x = a.getJSONObject(i); val y = b.getJSONObject(i)
            if (x.getString("polish") != y.getString("polish") ||
                x.getString("arabic").isBlank() || x.getString("arabic") != y.getString("arabic")) return false
        }
        val digest = RootWeightStore.hash(root.resolve("shared-v1/resident-manifest.json"), checkActive)
        checkActive()
        return original.optLong("build_code") == build &&
            t2.optString("thread_policy") == "serial-shared-lab-v1" &&
            t2.optLong("shared_bytes") == t1.optLong("shared_bytes") &&
            t2.optLong("shared_t1_translation_ms") == t1.optLong("translation_ms") &&
            t2.optLong("shared_t1_peak_rss_kib") == t1.optLong("peak_sampled_rss_kib") &&
            SerialSharedPolicy.qualifiesT2(evidence(t2, b.length()), evidence(t1, a.length()),
                build, DirectLabPolicy.REVISION, digest, original.optLong("translation_ms"))
    }

    fun validate(root: File, build: Long, checkActive: () -> Unit = {}): File {
        val shared = report(root, SerialSharedPolicy.MODE)
        val original = report(root, "serial-control")
        require(original.optLong("build_code") == build && original.optInt("mt_intra_op_threads") == 1 &&
            original.optInt("mt_inter_op_threads") == 1 &&
            original.optLong("peak_sampled_rss_kib") in 1..SerialSharedPolicy.MAX_RSS_KIB &&
            original.optLong("process_hwm_kib") in original.optLong("peak_sampled_rss_kib")..SerialSharedPolicy.MAX_RSS_KIB)
        val a = original.getJSONArray("samples"); val b = shared.getJSONArray("samples")
        require(a.length() == SerialSharedPolicy.SAMPLE_COUNT && b.length() == a.length())
        for (i in 0 until a.length()) {
            val old = a.getJSONObject(i); val candidate = b.getJSONObject(i)
            require(old.getString("polish") == RootCaptionExperiment.TEXTS[i] &&
                old.getString("polish") == candidate.getString("polish") &&
                old.getString("arabic").isNotBlank() && old.getString("arabic") == candidate.getString("arabic"))
        }
        val folder = root.resolve("shared-v1")
        val manifest = folder.resolve("resident-manifest.json")
        require(manifest.isFile && manifest.length() in 1..256000)
        checkActive()
        val digest = RootWeightStore.hash(manifest, checkActive)
        val evidence = SerialSharedPolicy.Evidence(shared.optString("mode"), shared.optLong("build_code"),
            shared.optString("revision"), shared.optString("status") == "completed", shared.optBoolean("fresh_process"),
            shared.optString("graph_policy"), shared.optString("parity_with_serial") == "passed",
            shared.optInt("mt_intra_op_threads"), shared.optInt("mt_inter_op_threads"),
            shared.optLong("peak_sampled_rss_kib"), shared.optLong("process_hwm_kib"), b.length(),
            shared.optString("shared_manifest_sha256"), shared.optLong("translation_ms"))
        require(SerialSharedPolicy.qualifies(evidence, build, DirectLabPolicy.REVISION, digest,
            original.optLong("translation_ms")))
        checkActive()
        val validated = RootWeightStore.validate(folder, checkActive)
        require(shared.optLong("shared_bytes") == validated.weights_bytes)
        checkActive()
        return folder
    }
}
