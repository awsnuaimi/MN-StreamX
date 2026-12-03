package mnstudio.apps.mnstreamx.data.caption.direct

import android.app.ActivityManager
import android.content.Context
import android.os.Debug
import android.os.SystemClock
import kotlinx.coroutines.runBlocking
import mnstudio.apps.mnstreamx.data.caption.PolishVoskModels
import mnstudio.apps.mnstreamx.data.caption.VoskSpeechEngine
import mnstudio.apps.mnstreamx.domain.caption.AudioWindow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.Future
import java.util.concurrent.ExecutorService

/** Explicit, isolated lab only. No preference or flag enables overlapping live captions. */
internal class DirectHybridLab(context: Context, private val folder: File,
    private val save: (JSONObject) -> Unit) {
    private val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val vosk = context.noBackupFilesDir.resolve("caption-models")
        .resolve(PolishVoskModels.bundle.id).resolve(PolishVoskModels.FOLDER)
    private fun now() = SystemClock.elapsedRealtime()
    private data class Work(val text: String, val start: Long, val end: Long, val cpu: Long) {
        val wall get() = end - start
    }
    private data class Result(val speech: Work, val translation: Work)
    private class Stop(val reason: String) : IllegalStateException(reason)

    /** Serialize checkpoint writes across both workers; periodic samples are in-memory
     * unless refusing, so no filesystem write on every 500ms poll. */
    private inner class Guard(private val report: JSONObject, private val row: JSONObject) {
        private val started = now()
        private var stopped: String? = null
        private var peak = 0L
        private var peakPss = 0L
        private var minAvailable = Long.MAX_VALUE
        private var stage = "admission"
        private val checkpoints = JSONArray()
        init { row.put("checkpoints", checkpoints) }

        @Synchronized fun abort(reason: String) { if (stopped == null) stopped = reason }

        @Synchronized fun ensureRunning() { stopped?.let { throw Stop(it) } }

        @Synchronized fun check(next: String, extra: Long = 0, projected: Boolean = false,
            persist: Boolean = true) {
            stopped?.let { throw Stop(it) }
            if (Thread.currentThread().isInterrupted) { abort("interrupted"); throw Stop("interrupted") }
            val info = ActivityManager.MemoryInfo().also(manager::getMemoryInfo)
            val raw = File("/proc/self/status").readText()
            val rss = DirectLabPolicy.memoryKb(raw, "VmRSS") ?: 0L
            val hwm = DirectLabPolicy.memoryKb(raw, "VmHWM") ?: 0L
            peak = maxOf(peak, rss)
            minAvailable = minOf(minAvailable, info.availMem)
            if (persist) peakPss = maxOf(peakPss, Debug.getPss())
            val failure = if (now() - started >= DirectHybridPolicy.MODE_TIMEOUT_MS) "deadline"
                else DirectHybridPolicy.refusal(DirectHybridPolicy.Memory(rss, hwm,
                    info.availMem, info.threshold, info.lowMemory), extra, projected)
            if (persist || failure != null) stage = next
            row.put("peak_sampled_rss_kib", peak).put("peak_sampled_pss_kib", peakPss)
                .put("process_hwm_kib", hwm).put("min_available_bytes", minAvailable)
                .put("last_stage", stage)
            report.put("stage", stage).put("peak_rss_kib", maxOf(report.optLong("peak_rss_kib"), hwm))
            if ((persist || failure != null) && checkpoints.length() < 180) {
                checkpoints.put(JSONObject().put("stage", next).put("rss_kib", rss)
                    .put("process_hwm_kib", hwm).put("available_bytes", info.availMem)
                    .put("reserve_mib", extra).put("projected", projected).put("elapsed_ms", now() - started))
                if (failure != null) row.put("stop_reason", failure)
                save(report)
            } else if (failure != null) {
                row.put("stop_reason", failure)
                save(report)
            }
            if (failure != null) { abort(failure); throw Stop(failure) }
        }

        fun poll() {
            try { check("periodic", persist = false) }
            catch (_: Stop) { /* Observed by both workers at their next checkpoint. */ }
            catch (_: Exception) { abort("measurement-error") }
        }
    }

    private fun openVoice(guard: Guard, projected: Boolean): VoskSpeechEngine {
        guard.check("vosk-load", DirectHybridPolicy.VOSK_RESERVE_MIB, projected)
        // Keep model loading outside speech_decode_ms for comparable lab timings.
        return VoskSpeechEngine(vosk, "pl").also { it.prepareWorkingMemory() }
    }

    private fun speech(voice: VoskSpeechEngine, windows: List<AudioWindow>, guard: Guard): Work {
        guard.check("speech-start")
        val start = now()
        val cpu = SystemClock.currentThreadTimeMillis()
        val text = runBlocking {
            voice.transcribeGroup(windows) { guard.check("speech-window") }.joinToString(" ") { it.text }
        }
        val work = Work(text, start, now(), SystemClock.currentThreadTimeMillis() - cpu)
        guard.check("speech-done")
        return work
    }

    private fun openText(guard: Guard, projected: Boolean): DirectLabEngine {
        guard.check("tokenizer", 64, projected)
        var previous = ""
        var lastSample = Long.MIN_VALUE
        return DirectLabEngine(folder) { stage, extra ->
            guard.ensureRunning()
            val stamp = now()
            val changed = stage != previous
            if (changed || lastSample == Long.MIN_VALUE || stamp - lastSample >= 250L) {
                previous = stage; lastSample = stamp
                guard.check("onnx-$stage", extra, projected && extra > 0, persist = changed)
            }
        }
    }

    private fun translate(engine: DirectLabEngine, guard: Guard): Work {
        guard.check("translation-start")
        val start = now()
        val cpu = SystemClock.currentThreadTimeMillis()
        var output = ""
        engine.translate(listOf(DirectHybridFixture.TEXT)) { _, text, _ -> output = text }
        val work = Work(output, start, now(), SystemClock.currentThreadTimeMillis() - cpu)
        guard.check("translation-done")
        check(output.isNotBlank()) { "Empty translation" }
        return work
    }

    /** Join even if the activity worker was interrupted. Native owners must not be
     * released while the other worker still runs. The outer isolated watchdog is
     * responsible for a hung native call. */
    private fun <T> await(future: Future<T>): T {
        var interrupted = false
        try {
            while (true) {
                try { return future.get() }
                catch (_: InterruptedException) { interrupted = true }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }

    private fun stopSampler(sampler: ExecutorService) {
        sampler.shutdown()
        var interrupted = false
        try {
            while (true) {
                try { if (sampler.awaitTermination(1, TimeUnit.SECONDS)) return }
                catch (_: InterruptedException) { interrupted = true }
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }

    private fun runMode(mode: String, windows: List<AudioWindow>, guard: Guard): Result = when (mode) {
        "serial" -> {
            val speech = openVoice(guard, false).use { speech(it, windows, guard) }
            guard.check("vosk-released")
            val translation = openText(guard, false).use { translate(it, guard) }
            Result(speech, translation)
        }
        "tokenizer-retained" -> {
            // No ONNX graph is open while Vosk is resident in this mode.
            openText(guard, false).use { engine ->
                val speech = openVoice(guard, true).use { speech(it, windows, guard) }
                guard.check("vosk-released")
                Result(speech, translate(engine, guard))
            }
        }
        "overlap" -> openVoice(guard, false).use { voice ->
            // Require headroom before the second heavy worker even starts.
            guard.check("overlap-admission", DirectHybridPolicy.ONNX_RESERVE_MIB, true)
            val executor = Executors.newSingleThreadExecutor()
            try {
                val future = executor.submit<Work> {
                    try { openText(guard, true).use { translate(it, guard) } }
                    catch (e: Throwable) { guard.abort("translation-worker-failed"); throw e }
                }
                val speech = try { speech(voice, windows, guard) }
                catch (e: Throwable) {
                    guard.abort("speech-worker-failed")
                    // Wait for ONNX ownership to end before freeing Vosk or trimming native pages.
                    // The activity watchdog terminates only this lab process if a native call hangs.
                    try { await(future) } catch (_: Exception) { }
                    throw e
                }
                Result(speech, await(future))
            } finally { executor.shutdown() }
        }
        else -> error("Unknown mode")
    }

    fun run(): JSONObject {
        val rows = JSONArray()
        val report = JSONObject().put("schema", 2).put("kind", "hybrid-lab")
            .put("status", "running").put("revision", DirectLabPolicy.REVISION)
            .put("policy", "serial-baseline/tokenizer-retained/guarded-overlap/no-live")
            .put("rss_limit_kib", DirectHybridPolicy.RSS_LIMIT_KIB)
            .put("audio_tested", false).put("audio_kind", "synthetic-polish-8khz-upsampled")
            .put("audio_ms", DirectHybridFixture.AUDIO_MS).put("playback_tested", false)
            .put("comparison", "fixed-independent-speech-and-text-jobs; caller-thread-cpu; one-trial-per-mode")
            .put("live_audio_tested", false).put("stage", "verify").put("modes", rows)
        save(report)
        try {
            DirectLabBundle.verify(folder)
            check(vosk.resolve("am/final.mdl").isFile && vosk.resolve("conf/model.conf").isFile) {
                "Polish speech model missing"
            }
            val windows = DirectHybridFixture.windows()
            var baseline: Result? = null
            var overlapCompleted = false
            for (mode in listOf("serial", "tokenizer-retained", "overlap")) {
                val row = JSONObject().put("mode", mode).put("status", "running")
                rows.put(row)
                val guard = Guard(report, row)
                val sampler = Executors.newSingleThreadScheduledExecutor()
                val start = now()
                try {
                    guard.check("mode-$mode", 256)
                    sampler.scheduleWithFixedDelay({ guard.poll() }, 500, 500, TimeUnit.MILLISECONDS)
                    val result = runMode(mode, windows, guard)
                    guard.check("mode-released")
                    stopSampler(sampler)
                    guard.check("mode-finished")
                    val reference = baseline
                    row.put("status", "completed").put("wall_ms", now() - start)
                        .put("speech_decode_ms", result.speech.wall).put("speech_cpu_ms", result.speech.cpu)
                        .put("translation_ms", result.translation.wall).put("translation_cpu_ms", result.translation.cpu)
                        .put("compute_overlap_ms", DirectHybridPolicy.overlapMs(result.speech.start, result.speech.end,
                            result.translation.start, result.translation.end))
                        .put("speech_chars", result.speech.text.length).put("translation_chars", result.translation.text.length)
                        .put("speech_same_as_serial", reference == null || reference.speech.text == result.speech.text)
                        .put("translation_same_as_serial", reference == null || reference.translation.text == result.translation.text)
                    if (mode == "serial") { baseline = result; report.put("audio_tested", true) }
                    if (mode == "overlap") overlapCompleted = true
                } catch (e: Exception) {
                    stopSampler(sampler)
                    val cause = (e as? java.util.concurrent.ExecutionException)?.cause ?: e
                    row.put("status", "stopped").put("wall_ms", now() - start)
                        .put("error", (cause as? Stop)?.reason ?: cause.javaClass.simpleName)
                } finally {
                    stopSampler(sampler)
                    save(report)
                }
                // A failed baseline is not a valid reference. No risky trial follows it.
                if (mode == "serial" && baseline == null) break
                // Do not attempt another mode after a real memory breach or deadline.
                if (row.optString("status") == "stopped" && row.optString("error") != "projected-rss") break
            }
            report.put("status", if (baseline == null) "stopped" else if (overlapCompleted) "completed" else "serial-only")
        } catch (e: Exception) {
            report.put("status", "stopped").put("error", e.javaClass.simpleName)
        } finally { save(report) }
        return report
    }
}