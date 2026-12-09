package mnstudio.apps.mnstreamx.data.caption.root

import android.os.SystemClock
import mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridPolicy
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabEngine
import mnstudio.apps.mnstreamx.data.caption.direct.DirectWorkProfile
import mnstudio.apps.mnstreamx.data.caption.direct.DirectWorkProfile.Scope
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Vosk and the concurrent MT owner must be closed before opening replay owners.
 * One owner per configuration, sequential attempts, identical complete input strings. */
internal class RootLabReplayAudit(private val source: File, private val derived: File,
    private val report: JSONObject, private val guard: RootLabGuard, private val work: DirectWorkProfile) {
    private fun check(stage: String, reserve: Long = 0, projected: Boolean = false,
        persist: Boolean = false) = work.measure(Scope.MT_CHECK) { guard.check(stage, reserve, projected, persist) }
    private fun result(key: String, value: Any) = synchronized(report) { report.put(key, value); Unit }
    private fun terminal(value: RootLabReplayPolicy.Terminal): JSONObject = when (value) {
        is RootLabReplayPolicy.Terminal.Accepted -> JSONObject().put("status", "accepted")
            .put("output_chars", value.text.length).put("output_sha256", RootLabReplayPolicy.sha256(value.text))
        is RootLabReplayPolicy.Terminal.Rejected -> JSONObject().put("status", "rejected").put("reason", value.reason)
    }

    fun run(captured: List<RootLabReplayPolicy.Captured>): Long {
        RootLabReplayPolicy.validate(captured.map { it.input })
        val inputs = JSONArray()
        captured.forEachIndexed { index, capture ->
            val input = capture.input
            inputs.put(JSONObject().put("input", index + 1).put("polish", input.text)
                .put("source_chars", input.text.length).put("source_sha256", RootLabReplayPolicy.sha256(input.text))
                .put("start_us", input.startUs).put("end_us", input.endUs).put("capture", terminal(capture.terminal)))
        }
        result("fixture_inputs", inputs)
        result("audit_purpose", "translation-consistency")
        result("throughput_qualified", false)
        result("replay_repetitions", RootLabReplayPolicy.REPEATS)
        result("replay_thread_order", JSONArray(RootLabReplayPolicy.THREADS))
        result("replay_completed", false)
        result("replay_expected_attempts", captured.size * RootLabReplayPolicy.THREADS.size * RootLabReplayPolicy.REPEATS)
        val rows = JSONArray(); result("replay_rows", rows)
        val outcomes = ArrayList<RootLabReplayPolicy.Row>()
        var translationMillis = 0L
        for (threads in RootLabReplayPolicy.THREADS) {
            check("replay-owner-admission:${threads}t", DirectHybridPolicy.ONNX_RESERVE_MIB, projected = true, persist = true)
            work.measure(Scope.MT_ENGINE_SETUP) {
                RootResidentRuntime(derived, { stage ->
                    // Fresh phase measurements without one checkpoint row per replay graph.
                    check("replay:$stage", projected = true)
                }, intraOpThreads = threads)
            }.use { resident ->
                CompactCaptionVocabulary(derived.resolve("vocab.bin"), 65001).use { vocabulary ->
                    work.measure(Scope.MT_ENGINE_SETUP) {
                        DirectLabEngine(source, resident, vocabulary, work) { stage, _ -> check("replay:$stage") }
                    }.use { engine ->
                        for (pass in 1..RootLabReplayPolicy.REPEATS) captured.forEachIndexed { index, capture ->
                            check("replay-utterance", 24, projected = true)
                            val began = SystemClock.elapsedRealtime()
                            val outcome = work.measure(Scope.MT_JOB) {
                                RootTranslationAttempt.run { reject, deliver ->
                                    engine.translate(listOf(capture.input.text), onRejected = { outputIndex, reason ->
                                        kotlin.check(outputIndex == 0) { "translation-output-index" }; reject(reason)
                                    }) { outputIndex, text, elapsed ->
                                        kotlin.check(outputIndex == 0) { "translation-output-index" }; deliver(text, elapsed)
                                    }
                                }
                            }
                            val elapsed = (SystemClock.elapsedRealtime() - began).coerceAtLeast(0)
                            translationMillis += elapsed
                            val value = RootLabReplayPolicy.terminal(outcome)
                            outcomes += RootLabReplayPolicy.Row(index + 1, threads, pass, value)
                            synchronized(report) {
                                rows.put(terminal(value).put("input", index + 1).put("mt_intra_op_threads", threads)
                                    .put("repeat", pass).put("translation_ms", elapsed)
                                    .put("matches_capture", value == capture.terminal))
                                report.put("replay_attempts", outcomes.size)
                            }
                            work.measure(Scope.MT_PARK) { resident.park() }
                        }
                    }
                }
            }
            check("replay-owner-closed:${threads}t", persist = true)
        }
        val summary = RootLabReplayPolicy.summarize(captured, outcomes)
        val comparisons = JSONArray()
        summary.inputs.forEach { value ->
            comparisons.put(JSONObject().put("input", value.input).put("single_thread_distinct", value.singleDistinct)
                .put("two_threads_distinct", value.doubleDistinct).put("stable_within_configurations", value.stable)
                .put("configurations_match", value.threadsMatch).put("capture_matches_all_replays", value.captureMatches))
        }
        result("audit_summary", JSONObject().put("classification", summary.classification)
            .put("stable_within_configurations", summary.stable).put("configurations_match", summary.threadsMatch)
            .put("capture_matches_all_replays", summary.captureMatches).put("inputs", comparisons))
        result("replay_translation_ms", translationMillis)
        result("replay_completed", true)
        return translationMillis
    }

    companion object {
        private val CAPTURE_FIELDS = listOf("samples", "translation_outcome", "translation_attempts", "translated_utterances",
            "rejected_utterances", "translation_rejection_counts", "translation_rejections", "sample_rows_omitted",
            "rejection_rows_omitted", "speech_start_ms", "speech_wall_ms", "speech_end_ms", "speech_model_loads",
            "audio_ms", "discontinuities", "missing_pcm_us", "utterance_queue_drops", "audio_kind", "fixture_audio_ms",
            "speech_input_completed", "combined_wall_ms", "combined_rtf", "translation_ms", "work_interval_overlap_ms")

        /** Keep capture measurements labeled; the whole audit has no throughput RTF. */
        fun capturePhase(report: JSONObject): Long = synchronized(report) {
            val phase = JSONObject().put("throughput_qualified", false).put("diagnostic_observer", true)
                .put("mt_intra_op_threads", 2).put("baseline_mode", RootLabProbePolicy.MODE)
            for (key in CAPTURE_FIELDS) if (report.has(key)) phase.put(key, report.remove(key))
            report.put("capture_phase", phase)
            phase.optLong("translation_ms")
        }
    }
}
