package mnstudio.apps.mnstreamx.data.caption.root

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationReason
import java.io.File

/** Read only private, current-build lab receipts. No transcript ever leaves this gate. */
internal class LiveAudioValidationEvidence(private val root: File, private val build: Long) {
    private val policy = LiveAudioValidationPolicy
    private fun JsonObject.number(name: String): Long = getAsJsonPrimitive(name).let {
        require(it.isNumber && it.asString.matches(Regex("[0-9]{1,15}"))); it.asLong
    }
    private fun JsonObject.bool(name: String): Boolean = getAsJsonPrimitive(name).let {
        require(it.isBoolean); it.asBoolean
    }
    private fun JsonObject.text(name: String): String = getAsJsonPrimitive(name).let {
        require(it.isString); it.asString
    }
    private fun JsonObject.decimal(name: String): Double = getAsJsonPrimitive(name).let {
        require(it.isNumber); it.asDouble.also { value -> require(value.isFinite()) }
    }
    private fun report(mode: String, status: String = "completed", threads: Int = 2): JsonObject {
        val file = root.resolve("$mode.json")
        require(file.isFile && file.length() in 1..131072)
        return file.reader(Charsets.UTF_8).use { JsonParser.parseReader(it).asJsonObject }.also {
            require(build > 0 && it.number("build_code") == build && it.number("schema") == 1L &&
                it.text("kind") == "root-caption-lab" && it.text("revision") == DirectLabPolicy.REVISION &&
                it.text("mode") == mode && it.text("status") == status && it.bool("fresh_process") &&
                !it.bool("weights_changed") && !it.bool("playback_tested") && !it.bool("live_audio_tested") &&
                it.number("mt_intra_op_threads") == threads.toLong() && it.number("mt_inter_op_threads") == 1L &&
                it.number("available_processors") >= 3 && it.text("memory_profile") == "STANDARD" &&
                it.number("rss_limit_kib") == policy.RSS_LIMIT_KIB &&
                policy.memoryWithinLimit(it.number("peak_sampled_rss_kib"), it.number("process_hwm_kib")))
        }
    }
    private fun owners(row: JsonObject): Boolean = listOf("vosk_owner_closed", "audio_input_closed", "mt_engine_closed",
        "vocabulary_owner_closed", "resident_owner_closed", "mt_worker_joined").all { row.bool(it) }
    private fun baseStore(row: JsonObject, digest: String, control: JsonObject) {
        require(row.text("shared_manifest_sha256") == digest && row.number("shared_bytes") == control.number("shared_bytes") &&
            row.number("zero_copy_tensors") == control.number("zero_copy_tensors") &&
            row.text("resident_control_mode") == RootLabThreadPolicy.CONTROL_MODE &&
            row.number("resident_control_translation_ms") == control.number("translation_ms") &&
            row.text("endurance_policy") == "standard-endurance-v1" &&
            row.text("memory_guard_policy") == RootLabProbePolicy.POLICY && !row.bool("live_qualified"))
    }
    private fun endurance(row: JsonObject, paced: Boolean) {
        val metrics = row.getAsJsonObject("endurance_metrics")
        require(row.text("audio_delivery") == if (paced) "paced" else "fast")
        require(row.number("fixture_audio_ms") == policy.DURATION_MS && row.number("expected_pcm_samples") == 4_800_000L &&
            row.number("utterance_queue_drops") == 0L && row.text("stage") == "owners-closed" &&
            row.text("audio_kind") == "synthetic-polish-8khz-upsampled-repeat")
        val p95Age = if (paced) metrics.getAsJsonObject("media_end_to_result").number("p95_ms") else null
        val p95Input = if (paced) metrics.getAsJsonObject("input_lag").number("p95_ms") else null
        val e = LiveAudioValidationPolicy.Endurance(row.number("audio_ms"), row.number("processed_pcm_samples"), metrics.number("offered"),
            metrics.number("completed"), row.number("translation_attempts"), row.number("translated_utterances"),
            row.number("rejected_utterances"), metrics.number("queue_drops"), row.number("peak_sampled_rss_kib"),
            row.number("process_hwm_kib"), row.decimal("combined_rtf"), row.number("endurance_min_available_bytes"),
            row.getAsJsonObject("memory_guard_sampling").number("probe_failures"), row.bool("speech_input_completed"),
            owners(row), row.number("missing_pcm_us"), row.number("discontinuities"), row.number("speech_model_loads"),
            metrics.number("sampled_queue_peak"), metrics.number("queue_capacity"), p95Age, p95Input)
        require(policy.qualifies(e, paced))
        require(row.number("mt_projection_completed_jobs") == e.attempts &&
            row.number("mt_projection_growth_mib") <= policy.MT_RESERVE_MIB + 16L)
        if (paced) require(metrics.getAsJsonObject("media_end_to_result").number("n") == e.accepted &&
            metrics.getAsJsonObject("input_lag").number("n") == 3000L)
    }
    fun issue(checkActive: () -> Unit = {}): ResidentActivationReason {
        val digest = try {
            val manifest = root.resolve("shared-v1/resident-manifest.json")
            require(manifest.length() in 1..256000)
            RootWeightStore.hash(manifest, checkActive)
        } catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { return ResidentActivationReason.SHARED_STORE }
        val control = try {
            val serial = report("serial-control", threads = 1)
            report(RootLabThreadPolicy.CONTROL_MODE).also { row ->
                require(row.text("parity_with_serial") == "passed" && row.text("shared_manifest_sha256") == digest &&
                    row.text("thread_policy") == RootLabThreadPolicy.POLICY && row.number("shared_bytes") > 0 &&
                    row.number("zero_copy_tensors") > 0 && row.number("serial_translation_ms") == serial.number("translation_ms") &&
                    row.number("serial_peak_sampled_rss_kib") == serial.number("peak_sampled_rss_kib") &&
                    row.number("translation_ms") in 1..serial.number("translation_ms"))
                val a = serial.getAsJsonArray("samples"); val b = row.getAsJsonArray("samples")
                require(a.size() == RootCaptionExperiment.TEXTS.size && b.size() == a.size())
                for ((i, source) in RootCaptionExperiment.TEXTS.withIndex()) {
                    val original = a[i].asJsonObject; val candidate = b[i].asJsonObject
                    require(original.text("polish") == source && candidate.text("polish") == source &&
                        original.text("arabic").isNotBlank() && original.text("arabic") == candidate.text("arabic"))
                }
            }
        } catch (_: Exception) { return ResidentActivationReason.VALIDATION_CONTROLS }
        checkActive()
        try {
            for ((mode, paced) in listOf(policy.FAST to false, policy.PACED to true)) {
                val row = report(mode); baseStore(row, digest, control); endurance(row, paced)
            }
        } catch (_: Exception) { return ResidentActivationReason.VALIDATION_ENDURANCE }
        checkActive()
        try {
            val row = report(policy.ABORT, "stopped"); baseStore(row, digest, control)
            require(row.text("stop_reason") == "endurance-test-abort" && row.bool("controlled_abort_triggered") &&
                !row.bool("speech_input_completed") && row.number("processed_pcm_samples") == 192000L &&
                row.number("audio_ms") == 12000L && row.number("speech_model_loads") == 1L && owners(row))
        } catch (_: Exception) { return ResidentActivationReason.VALIDATION_ABORT }
        return ResidentActivationReason.NONE
    }
}
