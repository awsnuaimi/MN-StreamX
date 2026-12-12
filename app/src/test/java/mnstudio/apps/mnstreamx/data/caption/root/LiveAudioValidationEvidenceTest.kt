package mnstudio.apps.mnstreamx.data.caption.root

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationReason
import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialPhase
import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialReason
import mnstudio.apps.mnstreamx.domain.model.CaptionSettings
import mnstudio.apps.mnstreamx.domain.model.TranslationBackend
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LiveAudioValidationEvidenceTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root
    private val build = 139901L
    private val policy = LiveAudioValidationPolicy
    private fun save(mode: String, row: JsonObject) = root.resolve("$mode.json").writeText(row.toString())
    private fun edit(mode: String, change: (JsonObject) -> Unit) {
        val row = JsonParser.parseString(root.resolve("$mode.json").readText()).asJsonObject
        change(row); save(mode, row)
    }
    private fun common(mode: String, threads: Int = 2, status: String = "completed") = JsonObject().apply {
        addProperty("schema", 1); addProperty("kind", "root-caption-lab"); addProperty("mode", mode)
        addProperty("revision", DirectLabPolicy.REVISION); addProperty("status", status); addProperty("build_code", build)
        addProperty("fresh_process", true); addProperty("weights_changed", false); addProperty("playback_tested", false)
        addProperty("live_audio_tested", false); addProperty("mt_intra_op_threads", threads)
        addProperty("mt_inter_op_threads", 1); addProperty("available_processors", 4); addProperty("memory_profile", "STANDARD")
        addProperty("rss_limit_kib", 393216); addProperty("peak_sampled_rss_kib", 341992); addProperty("process_hwm_kib", 343216)
    }
    private fun samples() = JsonArray().apply { RootCaptionExperiment.TEXTS.forEach { text -> add(JsonObject().apply {
        addProperty("polish", text); addProperty("arabic", "نص الاختبار")
    }) } }
    private fun owners(row: JsonObject) = listOf("vosk_owner_closed", "audio_input_closed", "mt_engine_closed",
        "vocabulary_owner_closed", "resident_owner_closed", "mt_worker_joined").forEach { row.addProperty(it, true) }
    private fun prepare(): ResidentLiveGate {
        val manifest = root.resolve("shared-v1/resident-manifest.json").apply { parentFile!!.mkdirs(); writeText("test manifest") }
        val digest = RootWeightStore.hash(manifest)
        save("serial-control", common("serial-control", 1).apply {
            addProperty("translation_ms", 44913); add("samples", samples())
        })
        save(RootLabThreadPolicy.CONTROL_MODE, common(RootLabThreadPolicy.CONTROL_MODE).apply {
            addProperty("parity_with_serial", "passed"); addProperty("shared_manifest_sha256", digest)
            addProperty("thread_policy", RootLabThreadPolicy.POLICY); addProperty("shared_bytes", 111149056)
            addProperty("zero_copy_tensors", 100); addProperty("serial_translation_ms", 44913)
            addProperty("serial_peak_sampled_rss_kib", 341992); addProperty("translation_ms", 17316); add("samples", samples())
        })
        fun shared(row: JsonObject) = row.apply {
            addProperty("shared_manifest_sha256", digest); addProperty("shared_bytes", 111149056)
            addProperty("zero_copy_tensors", 100); addProperty("resident_control_mode", RootLabThreadPolicy.CONTROL_MODE)
            addProperty("resident_control_translation_ms", 17316); addProperty("endurance_policy", "standard-endurance-v1")
            addProperty("memory_guard_policy", RootLabProbePolicy.POLICY); addProperty("live_qualified", false); owners(this)
        }
        for (mode in listOf(policy.FAST, policy.PACED)) {
            val paced = mode == policy.PACED
            save(mode, shared(common(mode)).apply {
                addProperty("audio_delivery", if (paced) "paced" else "fast")
                addProperty("audio_kind", "synthetic-polish-8khz-upsampled-repeat"); addProperty("stage", "owners-closed")
                addProperty("fixture_audio_ms", 300000); addProperty("expected_pcm_samples", 4800000)
                addProperty("audio_ms", 300000); addProperty("processed_pcm_samples", 4800000); addProperty("utterance_queue_drops", 0)
                addProperty("translation_attempts", 50); addProperty("translated_utterances", if (paced) 49 else 50)
                addProperty("rejected_utterances", if (paced) 1 else 0); addProperty("combined_rtf", if (paced) 1.01433 else .45186)
                addProperty("endurance_min_available_bytes", 336134144); addProperty("speech_input_completed", true)
                addProperty("missing_pcm_us", 0); addProperty("discontinuities", 0); addProperty("speech_model_loads", 1)
                addProperty("mt_projection_completed_jobs", 50); addProperty("mt_projection_growth_mib", 68)
                add("memory_guard_sampling", JsonObject().apply { addProperty("probe_failures", 0) })
                add("endurance_metrics", JsonObject().apply {
                    addProperty("offered", 50); addProperty("completed", 50); addProperty("queue_drops", 0)
                    addProperty("sampled_queue_peak", 1); addProperty("queue_capacity", 2)
                    add("media_end_to_result", JsonObject().apply { addProperty("n", 49); addProperty("p95_ms", 3921) })
                    add("input_lag", JsonObject().apply { addProperty("n", 3000); addProperty("p95_ms", 173) })
                })
            })
        }
        save(policy.ABORT, shared(common(policy.ABORT, status = "stopped")).apply {
            addProperty("stop_reason", "endurance-test-abort"); addProperty("controlled_abort_triggered", true)
            addProperty("speech_input_completed", false); addProperty("processed_pcm_samples", 192000)
            addProperty("audio_ms", 12000); addProperty("speech_model_loads", 1)
        })
        return ResidentLiveGate(root, build)
    }
    @Test fun oneShotBuildBoundTokenDoesNotNeedLegacyBudgetedControl() {
        val gate = prepare()
        assertEquals(ResidentActivationReason.NONE, gate.validationIssue())
        assertFalse(gate.ready())
        gate.enableValidation(); assertTrue(gate.validationArmed())
        assertTrue(gate.enabled(CaptionSettings(translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)))
        assertFalse(ResidentLiveGate(root, build + 100).validationArmed())
        gate.consume(true); assertFalse(gate.validationArmed())
        assertThrows(IllegalStateException::class.java) { gate.consume(true) }
    }
    @Test fun staleReportsCannotArmAndRefusalClearsPriorToken() {
        val gate = prepare(); gate.enableValidation()
        edit(policy.PACED) { it.addProperty("build_code", build - 100) }
        assertEquals(ResidentActivationReason.VALIDATION_ENDURANCE, gate.validationIssue())
        assertThrows(ResidentActivationException::class.java) { gate.enableValidation() }
        assertFalse(gate.validationArmed())
    }
    @Test fun changedManifestRefusesControl() {
        val gate = prepare(); root.resolve("shared-v1/resident-manifest.json").appendText("changed")
        assertEquals(ResidentActivationReason.VALIDATION_CONTROLS, gate.validationIssue())
    }
    @Test fun incompleteAbortRefuses() {
        val gate = prepare(); edit(policy.ABORT) { it.addProperty("mt_worker_joined", false) }
        assertEquals(ResidentActivationReason.VALIDATION_ABORT, gate.validationIssue())
    }
    @Test fun mutatedControlTextRefuses() {
        val gate = prepare(); edit(RootLabThreadPolicy.CONTROL_MODE) {
            it.getAsJsonArray("samples")[0].asJsonObject.addProperty("arabic", "مختلف")
        }
        assertEquals(ResidentActivationReason.VALIDATION_CONTROLS, gate.validationIssue())
    }
    @Test fun validationReceiptSurvivesLegacyReaderCompatibilityAndShowsTimeLimit() {
        val file = root.resolve(ResidentLiveAttempt.FILE_NAME)
        ResidentLiveAttempt(file, buildCode = build, liveValidation = true).apply {
            begin(); consumed(); audioStarted(); end(ResidentTrialPhase.FINISHED, ResidentTrialReason.TIME_LIMIT)
        }
        val saved = checkNotNull(ResidentLiveAttempt.read(file))
        assertTrue(saved.liveValidation); assertEquals(ResidentTrialReason.TIME_LIMIT, saved.reason)
        ResidentLiveAttempt(file).begin(); assertFalse(checkNotNull(ResidentLiveAttempt.read(file)).liveValidation)
    }

    @Test fun aStaleWorkerCannotClaimOrDisableAReplacementValidation() {
        val gate = prepare()
        gate.enableValidation()
        val armedAt = requireNotNull(gate.validationArmedAt())
        assertThrows(IllegalStateException::class.java) { gate.consume(true, armedAt - 1) }
        assertThrows(IllegalStateException::class.java) { gate.consume(true, null) }
        assertThrows(IllegalStateException::class.java) { gate.consume(false, null) }
        gate.disable(legacyOnly = true)
        assertEquals(armedAt, gate.validationArmedAt())
        gate.consume(true, armedAt)
        assertNull(gate.validationArmedAt())
    }
}
