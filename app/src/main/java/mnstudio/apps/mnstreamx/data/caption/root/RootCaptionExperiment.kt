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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Explicit synthetic experiment. Does not connect to a player or change caption preferences. */
internal class RootCaptionExperiment(private val context: Context, private val source: File,
    private val derived: File, private val report: JSONObject, private val guard: RootLabGuard) {
    private val work = DirectWorkProfile(cpuNanos = Debug::threadCpuTimeNanos)
    private val timings = RootLabWorkProfile(work)
    private data class Pending(val segment: RootSpeechStream.Segment, val readyNanos: Long?)
    private fun memoryCheck(stage: String, reserve: Long = 0, projected: Boolean = false,
        persist: Boolean = true, scope: Scope = Scope.SETUP_CHECK) = work.measure(scope) {
        guard.check(stage, reserve, projected, persist)
    }
    private fun clock() = SystemClock.elapsedRealtime()
    private fun <T> await(future: Future<T>): T {
        var interrupted = false
        try {
            while (true) try { return future.get() } catch (_: InterruptedException) { interrupted = true }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
    private fun result(key: String, value: Any) = synchronized(report) { report.put(key, value); Unit }
    fun run(mode: String) {
        try { runCore(mode) } finally {
            if (mode == RootLabReplayPolicy.MODE && synchronized(report) { !report.has("capture_phase") })
                RootLabReplayAudit.capturePhase(report)
            timings.writeTo(report)
        }
    }
    private fun runCore(mode: String) {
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
            require(mode in setOf("resident-control", "continuous-speech", RootLabMemoryProfile.BUDGETED_MODE,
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
            }.use { resident ->
                runtimeReady = true
                CompactCaptionVocabulary(derived.resolve("vocab.bin"), 65001).use { vocabulary ->
                    work.measure(Scope.MT_ENGINE_SETUP) {
                        DirectLabEngine(source, resident, vocabulary, work) { stage, _ ->
                            memoryCheck(stage, persist = false, scope = Scope.MT_CHECK)
                        }
                    }.use { engine ->
                        result("initialization_ms", clock() - started)
                        result("shared_bytes", resident.sharedBytes); result("zero_copy_tensors", resident.sharedTensors)
                        if (RootLabThreadPolicy.residentControl(mode)) {
                            controls(engine, samples); compareControls(samples)
                        } else speech(engine, resident, samples, capture)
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
        capture: RootLabReplayCapture? = null) {
        val vosk = context.noBackupFilesDir.resolve("caption-models")
            .resolve(PolishVoskModels.bundle.id).resolve(PolishVoskModels.FOLDER)
        check(vosk.isDirectory) { "install-polish-voice-first" }
        work.measure(Scope.MT_PARK) { resident.park() }
        memoryCheck("vosk-admission", 160, projected = true, scope = Scope.ASR_CHECK)
        work.measure(Scope.ASR_MODEL_LOAD) { RootVoskVoice(vosk) }.use { voice ->
            memoryCheck("vosk-resident", scope = Scope.ASR_CHECK)
            val timeline = clock()
            val intervals = mutableListOf<Pair<Long, Long>>()
            val queue = ArrayBlockingQueue<Pending>(2)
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
            val worker = Executors.newSingleThreadExecutor()
            val future = worker.submit<Unit> {
                try {
                    while (!done.get() || queue.isNotEmpty()) {
                        val pending = work.measure(Scope.MT_POLL_WAIT) { queue.poll(100, TimeUnit.MILLISECONDS) } ?: continue
                        work.elapsedFrom(Scope.MT_QUEUE_AGE, pending.readyNanos)
                        val segment = pending.segment
                        work.measure(Scope.MT_JOB) {
                            memoryCheck("translate-utterance", 24, projected = true, scope = Scope.MT_CHECK)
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
                    if (!queue.offer(Pending(segment, work.mark()))) dropped++
                }
                // No sleep: intentionally stresses throughput; this is not live playback or a sync test.
                repeat(3) { repetition ->
                    for (window in DirectHybridFixture.windows()) {
                        failure.get()?.let { throw it }
                        stream.accept(AudioWindow(window.samples, window.startUs + repetition * 6_000_000L),
                            beforeChunk = { memoryCheck("speech-chunk", persist = false, scope = Scope.ASR_CHECK) }, delivered = ::offer)
                    }
                }
                stream.finish(::offer)
                inputCompleted = true
            } finally {
                val speechEnd = clock()
                result("speech_wall_ms", speechEnd - began)
                result("speech_end_ms", speechEnd - timeline)
                result("speech_model_loads", 1)
                result("audio_ms", stream.audioSamples * 1000 / 16000)
                result("discontinuities", stream.resets); result("missing_pcm_us", stream.gapsUs)
                result("utterance_queue_drops", dropped)
                result("audio_kind", "synthetic-polish-8khz-upsampled-repeat3")
                result("fixture_audio_ms", 18000)
                result("speech_input_completed", inputCompleted)
                done.set(true)
                // Never close Vosk, shared tensors, or sessions while a native worker still runs.
                try { await(future) } finally {
                    worker.shutdown()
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
            if (capture == null) RootTranslationAttempt.requireAccepted(attempts, translated)
        }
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
