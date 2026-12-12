package mnstudio.apps.mnstreamx.data.caption.root

import android.content.Context
import android.os.Debug
import android.os.SystemClock
import mnstudio.apps.mnstreamx.BuildConfig
import mnstudio.apps.mnstreamx.data.caption.PolishVoskModels
import mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridFixture
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabBundle
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabEngine
import mnstudio.apps.mnstreamx.data.caption.direct.DirectWorkProfile
import mnstudio.apps.mnstreamx.data.caption.direct.DirectWorkProfile.Scope
import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Explicit synthetic experiment. Does not connect to a player or change caption preferences. */
internal class RootCaptionExperiment(private val context: Context, private val source: File,
    private val derived: File, private val report: JSONObject, private val guard: RootLabGuard,
    private val wavInput: (() -> InputStream)? = null) {
    private val work = DirectWorkProfile(cpuNanos = Debug::threadCpuTimeNanos)
    private val timings = RootLabWorkProfile(work)
    private data class Pending(val segment: RootSpeechStream.Segment, val readyNanos: Long?, val readyMillis: Long,
        val consumedUs: Long)
    // Only the single translation worker contributes, from dequeue to result. These checks are
    // already included in admission and translation durations, never add them to the total.
    private var traceMtChecks = false
    private var mtChecksMs = 0L
    private fun memoryCheck(stage: String, reserve: Long = 0, projected: Boolean = false,
        persist: Boolean = true, scope: Scope = Scope.SETUP_CHECK) = work.measure(scope) {
        if (scope == Scope.MT_CHECK && traceMtChecks) {
            val began = clock()
            try { guard.check(stage, reserve, projected, persist) } finally { mtChecksMs += clock() - began }
        } else guard.check(stage, reserve, projected, persist)
    }
    private fun clock() = SystemClock.elapsedRealtime()
    private fun <T> await(future: Future<T>): T {
        var interrupted = false
        try {
            while (true) try { return future.get() } catch (_: InterruptedException) { interrupted = true }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
    private fun result(key: String, value: Any) = synchronized(report) { report.put(key, value); Unit }
    private fun <T : AutoCloseable, R> T.tracked(label: String, enabled: Boolean, block: (T) -> R): R =
        if (enabled) enduranceUse({ result(label, true) }, block) else use(block)
    fun run(mode: String) {
        try { runCore(mode) } finally {
            if (mode == RootLabReplayPolicy.MODE && synchronized(report) { !report.has("capture_phase") })
                RootLabReplayAudit.capturePhase(report)
            timings.writeTo(report)
        }
    }
    private fun runCore(mode: String) {
        val endurance = RootEndurancePolicy.plan(mode)
        if (endurance != null) {
            result("endurance_policy", "standard-endurance-v1")
            result("deadline_ms", endurance.deadlineMillis)
            result("live_qualified", false)
        }
        val capture = if (mode == RootLabReplayPolicy.MODE) RootLabReplayCapture() else null
        if (capture != null) {
            result("audit_purpose", "translation-consistency"); result("throughput_qualified", false)
            result("replay_completed", false)
        }
        result("decoder_io_policy", mnstudio.apps.mnstreamx.data.caption.direct.DirectDecoderBuffers.POLICY)
        val sharedThreads = SerialSharedPolicy.threads(mode)
        val mtThreads = sharedThreads ?: RootLabThreadPolicy.intraOpThreads(mode)
        result("mt_intra_op_threads", mtThreads); result("mt_inter_op_threads", 1)
        val processors = Runtime.getRuntime().availableProcessors()
        result("available_processors", processors)
        if (RootLabThreadPolicy.standardContinuous(mode) || mode == RootLabThreadPolicy.CONTROL_THREE) {
            check(processors >= mtThreads) { "unsupported-thread-count" }
            result("live_qualified", false)
        }
        if (sharedThreads != null) result("thread_policy", "serial-shared-lab-v1")
        else if (RootLabThreadPolicy.standardContinuous(mode) || mode == RootLabThreadPolicy.CONTROL_THREE)
            result("thread_policy", RootLabThreadPolicy.STANDARD_POLICY)
        else if (mtThreads == 2) result("thread_policy", RootLabThreadPolicy.POLICY)
        memoryCheck("admission", 32)
        if (mode == "prepare") {
            kotlinx.coroutines.runBlocking { RootWeightStore.prepare(source, derived) { memoryCheck(it) } }
            memoryCheck("prepared"); return
        }
        DirectLabBundle.verify(source)
        // Refuse the combined candidate before loading models if its own text comparison is missing.
        RootLabThreadPolicy.requiredControl(mode)?.let { requireControl(mode, it) }
        val samples = JSONArray(); result("samples", samples)
        val started = clock()
        if (mode == "serial-control") {
            work.measure(Scope.MT_ENGINE_SETUP) {
                DirectLabEngine(source, work) { stage, reserve ->
                    memoryCheck(stage, reserve, persist = stage.startsWith("load:"), scope = Scope.MT_CHECK)
                }
            }.use { engine ->
                result("initialization_ms", clock() - started)
                controls(engine, samples)
            }
        } else if (sharedThreads != null) {
            // Compare verified app-owned derivatives in isolation. No live playback
            // or thread activation here; the service checks the completed T1 evidence separately.
            val baseline = saved("serial-control")
            check(baseline != null && baseline.optLong("build_code") == BuildConfig.VERSION_CODE.toLong() &&
                baseline.optBoolean("fresh_process") && baseline.optInt("mt_intra_op_threads") == 1 &&
                baseline.optInt("mt_inter_op_threads") == 1) { "run-controls-first" }
            check(derived.isDirectory) { "prepare-root-store-first" }
            memoryCheck("shared-store-verify", 32)
            val verifyStarted = clock()
            val manifest = RootWeightStore.validate(derived)
            val digest = RootWeightStore.hash(derived.resolve("resident-manifest.json"))
            if (sharedThreads > 1) {
                // Compare only after the current-build, single-thread shared control passed.
                val sharedBaseline = saved(SerialSharedPolicy.MODE)
                check(sharedBaseline != null && sharedBaseline.optLong("build_code") == BuildConfig.VERSION_CODE.toLong() &&
                    sharedBaseline.optString("parity_with_serial") == "passed" &&
                    sharedBaseline.optBoolean("fresh_process") && sharedBaseline.optInt("mt_intra_op_threads") == 1 &&
                    sharedBaseline.optInt("mt_inter_op_threads") == 1 &&
                    sharedBaseline.optString("shared_manifest_sha256") == digest) { "run-controls-first" }
                result("shared_t1_translation_ms", sharedBaseline.optLong("translation_ms"))
                result("shared_t1_peak_rss_kib", sharedBaseline.optLong("peak_sampled_rss_kib"))
            }
            result("shared_manifest_sha256", digest)
            result("shared_verify_ms", clock() - verifyStarted)
            result("graph_policy", SerialSharedPolicy.GRAPH_POLICY)
            result("shared_bytes", manifest.weights_bytes)
            result("live_qualified", false)
            memoryCheck("shared-store-verified", 32)
            val engineStarted = clock()
            work.measure(Scope.MT_ENGINE_SETUP) {
                DirectLabEngine(source, null, null, work, derived, intraOpThreads = sharedThreads) { stage, reserve ->
                    memoryCheck(stage, reserve, persist = stage.startsWith("load:"), scope = Scope.MT_CHECK)
                }
            }.use { engine ->
                result("initialization_ms", clock() - engineStarted)
                controls(engine, samples)
            }
            compareControls(samples)
        } else {
            require(endurance != null || mode in setOf("resident-control", "continuous-speech", RootLabMemoryProfile.BUDGETED_MODE,
                RootLabThreadPolicy.CONTROL_MODE, RootLabThreadPolicy.CONTINUOUS_MODE, RootLabProbePolicy.MODE,
                RootLabReplayPolicy.MODE, RootLabThreadPolicy.STANDARD_TWO, RootLabThreadPolicy.CONTROL_THREE,
                RootLabThreadPolicy.STANDARD_THREE))
            check(derived.isDirectory) { "prepare-root-store-first" }
            // Bind the new strict-memory continuous experiments to matching
            // resident (not serial-external) controls from this build and store.
            if (RootLabThreadPolicy.standardContinuous(mode) || RootLabThreadPolicy.residentControl(mode)) {
                val digest = RootWeightStore.hash(derived.resolve("resident-manifest.json"))
                result("shared_manifest_sha256", digest)
                if (RootLabThreadPolicy.standardContinuous(mode)) {
                    val control = saved(checkNotNull(RootLabThreadPolicy.requiredControl(mode)))
                    check(control != null && control.optLong("build_code") == BuildConfig.VERSION_CODE.toLong() &&
                        control.optBoolean("fresh_process") && control.optInt("mt_inter_op_threads") == 1 &&
                        control.optString("shared_manifest_sha256") == digest &&
                        control.optString("memory_profile") == "STANDARD" &&
                        control.optLong("rss_limit_kib") == SerialSharedPolicy.MAX_RSS_KIB &&
                        control.optLong("peak_sampled_rss_kib") in 1..SerialSharedPolicy.MAX_RSS_KIB &&
                        control.optLong("process_hwm_kib") in control.optLong("peak_sampled_rss_kib")..SerialSharedPolicy.MAX_RSS_KIB &&
                        control.getJSONArray("samples").length() == TEXTS.size) { "run-controls-first" }
                    result("resident_control_mode", control.optString("mode"))
                    result("resident_control_translation_ms", control.optLong("translation_ms"))
                    result("live_qualified", false)
                }
                if (mode == RootLabThreadPolicy.CONTROL_THREE || mode == RootLabThreadPolicy.CONTROL_MODE) {
                    val baseline = saved("serial-control")
                    check(baseline != null && baseline.optLong("build_code") == BuildConfig.VERSION_CODE.toLong() &&
                        baseline.optBoolean("fresh_process")) { "run-controls-first" }
                }
            }
            var runtimeReady = false
            work.measure(Scope.MT_ENGINE_SETUP) {
                RootResidentRuntime(derived, { stage ->
                    memoryCheck(stage, scope = if (runtimeReady) Scope.MT_CHECK else Scope.SETUP_CHECK)
                }, intraOpThreads = mtThreads)
            }.tracked("resident_owner_closed", endurance != null) { resident ->
                runtimeReady = true
                CompactCaptionVocabulary(derived.resolve("vocab.bin"), 65001).tracked("vocabulary_owner_closed", endurance != null) { vocabulary ->
                    work.measure(Scope.MT_ENGINE_SETUP) {
                        DirectLabEngine(source, resident, vocabulary, work) { stage, _ ->
                            memoryCheck(stage, persist = false, scope = Scope.MT_CHECK)
                        }
                    }.tracked("mt_engine_closed", endurance != null) { engine ->
                        result("initialization_ms", clock() - started)
                        result("shared_bytes", resident.sharedBytes); result("zero_copy_tensors", resident.sharedTensors)
                        if (RootLabThreadPolicy.residentControl(mode)) {
                            controls(engine, samples); compareControls(samples)
                        } else speech(engine, resident, samples, capture, endurance)
                        work.measure(Scope.MT_PARK) { resident.park() }; memoryCheck("resident-parked")
                    }
                }
            }
        }
        if (capture != null) {
            // Both the producer/worker and all concurrent native owners have closed before replay.
            val captureMillis = RootLabReplayAudit.capturePhase(report)
            val captured = capture.finish()
            memoryCheck("capture-owners-closed")
            val replayMillis = RootLabReplayAudit(source, derived, report, guard, work).run(captured)
            result("translation_ms", captureMillis + replayMillis)
        }
        result("wall_ms", clock() - started)
        memoryCheck("owners-closed")
        if (endurance != null) writeEnduranceAssessment(endurance)
    }
    private fun controls(engine: DirectLabEngine, samples: JSONArray) {
        val began = clock()
        for (batch in TEXTS.chunked(3)) work.measure(Scope.MT_JOB) {
            engine.translate(batch) { index, text, elapsed ->
                synchronized(report) {
                    samples.put(JSONObject().put("polish", batch[index]).put("arabic", text).put("group_elapsed_ms", elapsed))
                }
            }
        }
        result("translation_ms", clock() - began)
    }
    private fun saved(mode: String): JSONObject? = runCatching {
        val file = context.noBackupFilesDir.resolve("root-caption-lab/$mode.json")
        require(file.length() in 1..65536)
        JSONObject(file.readText(Charsets.UTF_8)).also {
            require(it.getString("status") == "completed" && it.getString("mode") == mode &&
                it.getString("revision") == mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy.REVISION)
            if (mode == RootLabThreadPolicy.CONTROL_MODE) require(it.optInt("schema") == 1 &&
                it.optString("kind") == "root-caption-lab" && it.optBoolean("fresh_process") &&
                it.optString("thread_policy") == RootLabThreadPolicy.POLICY)
        }
    }.getOrNull()
    private fun compareControls(samples: JSONArray) {
        val baseline = saved("serial-control")
        if (baseline == null) { result("parity_with_serial", "baseline-missing"); return }
        val previous = baseline.getJSONArray("samples")
        val same = previous.length() == samples.length() && (0 until samples.length()).all { i ->
            previous.getJSONObject(i).getString("polish") == samples.getJSONObject(i).getString("polish") &&
                previous.getJSONObject(i).getString("arabic") == samples.getJSONObject(i).getString("arabic")
        }
        result("parity_with_serial", if (same) "passed" else "different")
        result("serial_translation_ms", baseline.optLong("translation_ms"))
        result("serial_peak_sampled_rss_kib", baseline.optLong("peak_sampled_rss_kib"))
        check(same) { "control-output-mismatch" }
    }
    private fun requireControl(mode: String, controlMode: String) {
        val comparison = saved(controlMode)
        val threads = comparison?.takeIf { it.has("mt_intra_op_threads") }?.optInt("mt_intra_op_threads")
        check(RootLabThreadPolicy.comparisonReady(mode, comparison?.optString("mode"),
            comparison?.optString("parity_with_serial"), threads)) { "run-controls-first" }
    }
    private fun speech(engine: DirectLabEngine, resident: RootResidentRuntime, samples: JSONArray,
        capture: RootLabReplayCapture? = null, plan: RootEndurancePolicy.Plan? = null) {
        if (plan == null) speechCore(engine, resident, samples, capture, null, null)
        else {
            val audio = if (plan.natural) RootWavAudio.open(wavInput?.invoke() ?: error("endurance-wav-unavailable"))
                else RootRepeatedAudio(plan.seconds)
            audio.tracked("audio_input_closed", true) { speechCore(engine, resident, samples, null, plan, it) }
        }
    }
    private fun speechCore(engine: DirectLabEngine, resident: RootResidentRuntime, samples: JSONArray,
        capture: RootLabReplayCapture?, plan: RootEndurancePolicy.Plan?, audio: RootEnduranceAudio?) {
        val vosk = context.noBackupFilesDir.resolve("caption-models")
            .resolve(PolishVoskModels.bundle.id).resolve(PolishVoskModels.FOLDER)
        check(vosk.isDirectory) { "install-polish-voice-first" }
        work.measure(Scope.MT_PARK) { resident.park() }
        memoryCheck("vosk-admission", 160, projected = true, scope = Scope.ASR_CHECK)
        work.measure(Scope.ASR_MODEL_LOAD) { RootVoskVoice(vosk) }.tracked("vosk_owner_closed", plan != null) { voice ->
            memoryCheck("vosk-resident", scope = Scope.ASR_CHECK)
            val timeline = clock()
            val intervals = mutableListOf<Pair<Long, Long>>()
            val queue = ArrayBlockingQueue<Pending>(RootEndurancePolicy.QUEUE_CAPACITY)
            val metrics = plan?.let { RootEnduranceMetrics(it.paced) }
            val audioStart = timeline
            if (plan != null && audio != null) {
                result("audio_delivery", if (plan.paced) "paced" else "fast")
                result("audio_kind", if (plan.natural) "local-wav-pcm16-mono-16khz" else "synthetic-polish-8khz-upsampled-repeat")
                result("fixture_audio_ms", audio.sampleCount * 1000 / 16000)
                result("expected_pcm_samples", audio.sampleCount)
                result("speech_input_completed", false)
                result("mt_projection_growth_mib", RootEndurancePolicy.MT_RESERVE_MIB + 16)
            }
            val done = AtomicBoolean(); val failure = AtomicReference<Throwable?>()
            var attempts = 0
            var translated = 0
            var rejected = 0
            val rejectionCounts = linkedMapOf<String, Int>()
            val rejectionRows = JSONArray()
            fun attemptProgress() = synchronized(report) {
                report.put("translation_attempts", attempts).put("translated_utterances", translated)
                    .put("rejected_utterances", rejected).put("translation_rejection_counts",
                        JSONObject().apply { rejectionCounts.forEach { (reason, count) -> put(reason, count) } })
                    .put("translation_rejections", rejectionRows)
                    .put("sample_rows_omitted", (translated - samples.length()).coerceAtLeast(0))
                    .put("rejection_rows_omitted", (rejected - rejectionRows.length()).coerceAtLeast(0))
            }
            result("translation_outcome", "running")
            attemptProgress()
            traceMtChecks = plan?.paced == true
            val worker = Executors.newSingleThreadExecutor()
            val future = worker.submit<Unit> {
                try {
                    while (!done.get() || queue.isNotEmpty()) {
                        val pending = work.measure(Scope.MT_POLL_WAIT) { queue.poll(100, TimeUnit.MILLISECONDS) } ?: continue
                        work.elapsedFrom(Scope.MT_QUEUE_AGE, pending.readyNanos)
                        val dequeuedAt = clock()
                        metrics?.begin(pending.readyMillis, dequeuedAt)
                        mtChecksMs = 0L
                        val segment = pending.segment
                        work.measure(Scope.MT_JOB) {
                            memoryCheck("translate-utterance", if (plan == null) 24 else RootEndurancePolicy.MT_RESERVE_MIB,
                                projected = true, scope = Scope.MT_CHECK)
                            val translationStart = clock()
                            attempts++
                            attemptProgress()
                            val outcome = try { RootTranslationAttempt.run { reject, deliver ->
                                engine.translate(listOf(segment.text), onRejected = { index, reason ->
                                    check(index == 0) { "translation-output-index" }
                                    reject(reason)
                                }) { index, text, elapsed ->
                                    check(index == 0) { "translation-output-index" }
                                    deliver(text, elapsed)
                                }
                            } } finally { intervals += translationStart to clock() }
                            capture?.outcome(segment, outcome)
                            metrics?.finish(pending.readyMillis, clock(), segment.endUs, audioStart,
                                outcome is RootTranslationAttempt.Outcome.Accepted,
                                if (traceMtChecks) RootEnduranceMetrics.Stages(pending.consumedUs, dequeuedAt,
                                    translationStart, mtChecksMs) else null)
                            synchronized(report) {
                                when (outcome) {
                                    is RootTranslationAttempt.Outcome.Accepted -> {
                                        translated++
                                        if (samples.length() < 12) samples.put(JSONObject().put("polish", segment.text)
                                            .put("arabic", outcome.text).put("status", "accepted")
                                            .put("start_us", segment.startUs).put("end_us", segment.endUs)
                                            .put("translation_ms", outcome.elapsedMillis))
                                    }
                                    is RootTranslationAttempt.Outcome.Rejected -> {
                                        rejected++
                                        rejectionCounts[outcome.reason] = (rejectionCounts[outcome.reason] ?: 0) + 1
                                        if (rejectionRows.length() < 12) rejectionRows.put(JSONObject().put("reason", outcome.reason)
                                            .put("source_chars", segment.text.length)
                                            .put("start_us", segment.startUs).put("end_us", segment.endUs)
                                            .put("translation_ms", (clock() - translationStart).coerceAtLeast(0)))
                                    }
                                }
                                attemptProgress()
                            }
                            work.measure(Scope.MT_PARK) { resident.park() }
                            if (plan != null) memoryCheck("translation-complete", scope = Scope.MT_CHECK)
                        }
                    }
                } catch (e: Throwable) { failure.set(e); guard.fail("translation-worker-stopped"); throw e }
            }
            var dropped = 0
            val stream = RootSpeechStream(timings.voice(voice))
            val began = clock()
            var inputCompleted = false
            try {
                result("speech_start_ms", began - timeline)
                fun offer(segment: RootSpeechStream.Segment) {
                    capture?.offer(segment)
                    // The fixture and WAV both start at zero. Capture the producer cursor before
                    // enqueuing, as ASR can process more audio while MT is working.
                    val consumedUs = stream.audioSamples * 1_000_000L / 16_000L
                    val accepted = queue.offer(Pending(segment, work.mark(), clock(), consumedUs))
                    if (!accepted) dropped++
                    metrics?.offer(accepted, queue.size)
                }
                if (plan == null || audio == null) {
                    // Original 18-second smoke test remains unchanged.
                    repeat(3) { repetition ->
                        for (window in DirectHybridFixture.windows()) {
                            failure.get()?.let { throw it }
                            stream.accept(AudioWindow(window.samples, window.startUs + repetition * 6_000_000L),
                                beforeChunk = { memoryCheck("speech-chunk", persist = false, scope = Scope.ASR_CHECK) }, delivered = ::offer)
                        }
                    }
                } else {
                    var lastProgress = audioStart
                    while (true) {
                        failure.get()?.let { throw it }
                        memoryCheck("speech-chunk", persist = false, scope = Scope.ASR_CHECK)
                        val window = audio.next() ?: break
                        val endUs = window.startUs + window.samples.size * 1_000_000L / 16000
                        if (plan.paced) {
                            val target = audioStart + RootEndurancePolicy.releaseMillis(endUs)
                            while (clock() < target) {
                                failure.get()?.let { throw it }
                                memoryCheck("speech-chunk", persist = false, scope = Scope.ASR_CHECK)
                                Thread.sleep((target - clock()).coerceIn(1, 100))
                            }
                        }
                        stream.accept(window, beforeChunk = {
                            memoryCheck("speech-chunk", persist = false, scope = Scope.ASR_CHECK)
                        }, delivered = ::offer)
                        metrics?.chunk(clock(), audioStart, endUs)
                        if (plan.abortAtMs != null && stream.audioSamples * 1000 / 16000 >= plan.abortAtMs) {
                            result("controlled_abort_triggered", true)
                            error("endurance-test-abort")
                        }
                        if (clock() - lastProgress >= 1000) {
                            result("audio_ms", stream.audioSamples * 1000 / 16000)
                            result("utterance_queue_drops", dropped)
                            lastProgress = clock()
                        }
                    }
                }
                stream.finish(::offer)
                inputCompleted = audio == null || stream.audioSamples == audio.sampleCount
            } catch (e: Throwable) {
                if (plan != null) guard.fail(RootLabFailure.reason(e))
                throw e
            } finally {
                val speechEnd = clock()
                result("speech_wall_ms", speechEnd - began)
                result("speech_end_ms", speechEnd - timeline)
                result("speech_model_loads", 1)
                result("audio_ms", stream.audioSamples * 1000 / 16000)
                result("discontinuities", stream.resets); result("missing_pcm_us", stream.gapsUs)
                result("utterance_queue_drops", dropped)
                if (plan == null) {
                    result("audio_kind", "synthetic-polish-8khz-upsampled-repeat3")
                    result("fixture_audio_ms", 18000)
                } else result("processed_pcm_samples", stream.audioSamples)
                result("speech_input_completed", inputCompleted)
                done.set(true)
                // Never close Vosk, shared tensors, or sessions while a native worker still runs.
                try { await(future) } finally {
                    worker.shutdown()
                    if (plan != null) result("mt_worker_joined", future.isDone)
                    val combined = (clock() - timeline).coerceAtLeast(0L)
                    result("combined_wall_ms", combined)
                    val audioMillis = synchronized(report) { report.optLong("audio_ms") }
                    if (audioMillis > 0) result("combined_rtf", combined.toDouble() / audioMillis)
                    result("translation_ms", intervals.sumOf { it.second - it.first })
                    val speechStart = synchronized(report) { report.optLong("speech_start_ms") } + timeline
                    result("work_interval_overlap_ms", intervals.sumOf {
                        mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridPolicy.overlapMs(speechStart, speechEnd, it.first, it.second)
                    })
                    attemptProgress()
                    metrics?.let { result("endurance_metrics", it.snapshot().toReport()) }
                    result("translation_outcome", when {
                        attempts == 0 -> "no_speech"
                        translated + rejected != attempts -> "interrupted"
                        translated == 0 -> "all_rejected"
                        rejected > 0 -> "partial"
                        else -> "accepted"
                    })
                }
            }
            // Rejections are the subject of this audit, including an all-rejected capture.
            if (capture == null && plan == null) RootTranslationAttempt.requireAccepted(attempts, translated)
        }
    }
    private fun writeEnduranceAssessment(plan: RootEndurancePolicy.Plan) = synchronized(report) {
        val metrics = report.getJSONObject("endurance_metrics")
        val attempts = report.optInt("translation_attempts")
        val accepted = report.optInt("translated_utterances")
        val complete = report.optBoolean("speech_input_completed") &&
            report.optLong("processed_pcm_samples") == report.optLong("expected_pcm_samples") &&
            report.optLong("missing_pcm_us") == 0L && report.optInt("discontinuities") == 0
        val queueComplete = metrics.optInt("queue_drops") == 0 && metrics.optInt("offered") == attempts &&
            metrics.optInt("completed") == attempts && accepted + report.optInt("rejected_utterances") == attempts
        val memory = report.optLong("process_hwm_kib") in 1..SerialSharedPolicy.MAX_RSS_KIB
        report.put("endurance_assessment", JSONObject().put("pcm_complete", complete)
            .put("queue_complete", queueComplete).put("memory_within_limit", memory)
            .put("memory_target_320_mib_met", report.optLong("process_hwm_kib") in 1..(320 * 1024L))
            .put("acceptance_ratio", if (attempts > 0) accepted.toDouble() / attempts else JSONObject.NULL)
            .put("fast_rtf_target_0_8_met", if (!plan.paced) report.optDouble("combined_rtf", 99.0) <= 0.8 else JSONObject.NULL)
            .put("linguistic_quality_verified", false).put("live_qualified", false))
        Unit
    }
    companion object {
        val TEXTS = listOf(
            "Dzień dobry, jak się masz?", "Dzisiaj będzie padał deszcz.", "Nie wiem, co się stało.",
            "Pociąg odjeżdża za pięć minut.", "Proszę poczekać, zaraz wrócę.",
            "Wczoraj rozmawialiśmy o tym problemie, ale nadal nie znaleźliśmy rozwiązania.",
            "Nie otwieraj drzwi, dopóki nie wrócę.", "Czy możesz powtórzyć ostatnie zdanie?",
            "Spotkamy się jutro o godzinie ósmej.", "Nie kupiłem biletu, ponieważ pociąg był opóźniony.",
            "To nie jest prawda. Musimy sprawdzić informacje.", "Jeśli masz czas, porozmawiajmy o tym po pracy.")
    }
}
