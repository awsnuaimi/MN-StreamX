package mnstudio.apps.mnstreamx.data.caption.root

import android.content.Context
import android.os.SystemClock
import mnstudio.apps.mnstreamx.data.caption.PolishVoskModels
import mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridFixture
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabBundle
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabEngine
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
    private fun clock() = SystemClock.elapsedRealtime()
    private fun <T> await(future: Future<T>): T {
        var interrupted = false
        try {
            while (true) try { return future.get() } catch (_: InterruptedException) { interrupted = true }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
    private fun result(key: String, value: Any) = synchronized(report) { report.put(key, value); Unit }
    fun run(mode: String) {
        guard.check("admission", 32)
        if (mode == "prepare") {
            kotlinx.coroutines.runBlocking { RootWeightStore.prepare(source, derived) { guard.check(it) } }
            guard.check("prepared"); return
        }
        DirectLabBundle.verify(source)
        val samples = JSONArray(); result("samples", samples)
        val started = clock()
        if (mode == "serial-control") {
            DirectLabEngine(source) { stage, reserve -> guard.check(stage, reserve, persist = stage.startsWith("load:")) }.use { engine ->
                result("initialization_ms", clock() - started)
                controls(engine, samples)
            }
        } else {
            require(mode in setOf("resident-control", "continuous-speech", RootLabMemoryProfile.BUDGETED_MODE))
            check(derived.isDirectory) { "prepare-root-store-first" }
            RootResidentRuntime(derived, { guard.check(it) }).use { resident ->
                CompactCaptionVocabulary(derived.resolve("vocab.bin"), 65001).use { vocabulary ->
                    DirectLabEngine(source, resident, vocabulary) { stage, _ -> guard.check(stage, persist = false) }.use { engine ->
                        result("initialization_ms", clock() - started)
                        result("shared_bytes", resident.sharedBytes); result("zero_copy_tensors", resident.sharedTensors)
                        if (mode == "resident-control") { controls(engine, samples); compareControls(samples) }
                        else { requireControl(); speech(engine, resident, samples) }
                        resident.park(); guard.check("resident-parked")
                    }
                }
            }
        }
        result("wall_ms", clock() - started)
        guard.check("owners-closed")
    }
    private fun controls(engine: DirectLabEngine, samples: JSONArray) {
        val began = clock()
        for (batch in TEXTS.chunked(3)) engine.translate(batch) { index, text, elapsed ->
            synchronized(report) {
                samples.put(JSONObject().put("polish", batch[index]).put("arabic", text).put("group_elapsed_ms", elapsed))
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
    private fun requireControl() {
        check(saved("resident-control")?.optString("parity_with_serial") == "passed") { "run-controls-first" }
    }
    private fun speech(engine: DirectLabEngine, resident: RootResidentRuntime, samples: JSONArray) {
        val vosk = context.noBackupFilesDir.resolve("caption-models")
            .resolve(PolishVoskModels.bundle.id).resolve(PolishVoskModels.FOLDER)
        check(vosk.isDirectory) { "install-polish-voice-first" }
        resident.park(); guard.check("vosk-admission", 160, projected = true)
        RootVoskVoice(vosk).use { voice ->
            guard.check("vosk-resident")
            val timeline = clock()
            val intervals = mutableListOf<Pair<Long, Long>>()
            val queue = ArrayBlockingQueue<RootSpeechStream.Segment>(2)
            val done = AtomicBoolean(); val failure = AtomicReference<Throwable?>()
            val worker = Executors.newSingleThreadExecutor()
            val future = worker.submit<Unit> {
                try {
                    while (!done.get() || queue.isNotEmpty()) {
                        val segment = queue.poll(100, TimeUnit.MILLISECONDS) ?: continue
                        guard.check("translate-utterance", 24, projected = true)
                        val translationStart = clock()
                        engine.translate(listOf(segment.text)) { _, text, elapsed ->
                            synchronized(report) {
                                samples.put(JSONObject().put("polish", segment.text).put("arabic", text)
                                    .put("start_us", segment.startUs).put("end_us", segment.endUs).put("translation_ms", elapsed))
                            }
                        }
                        intervals += translationStart to clock()
                        resident.park()
                    }
                } catch (e: Throwable) { failure.set(e); guard.fail("translation-worker-stopped"); throw e }
            }
            var dropped = 0
            try {
                val stream = RootSpeechStream(voice); val began = clock()
                result("speech_start_ms", began - timeline)
                fun offer(segment: RootSpeechStream.Segment) { if (!queue.offer(segment)) dropped++ }
                // No sleep: intentionally stresses throughput; this is not live playback or a sync test.
                repeat(3) { repetition ->
                    for (window in DirectHybridFixture.windows()) {
                        failure.get()?.let { throw it }
                        stream.accept(AudioWindow(window.samples, window.startUs + repetition * 6_000_000L),
                            beforeChunk = { guard.check("speech-chunk", persist = false) }, delivered = ::offer)
                    }
                }
                stream.finish(::offer)
                val speechEnd = clock()
                result("speech_wall_ms", speechEnd - began)
                result("speech_end_ms", speechEnd - timeline)
                result("speech_model_loads", 1)
                result("audio_ms", stream.audioSamples * 1000 / 16000)
                result("discontinuities", stream.resets); result("missing_pcm_us", stream.gapsUs)
                result("utterance_queue_drops", dropped)
                result("audio_kind", "synthetic-polish-8khz-upsampled-repeat3")
            } finally {
                done.set(true)
                // Never close Vosk, shared tensors, or sessions while a native worker still runs.
                try { await(future) } finally { worker.shutdown() }
                val combined = (clock() - timeline).coerceAtLeast(0L)
                result("combined_wall_ms", combined)
                val audioMillis = synchronized(report) { report.optLong("audio_ms") }
                if (audioMillis > 0) result("combined_rtf", combined.toDouble() / audioMillis)
                val speechStart = synchronized(report) { report.optLong("speech_start_ms") } + timeline
                val speechEnd = synchronized(report) { report.optLong("speech_end_ms") } + timeline
                result("translation_ms", intervals.sumOf { it.second - it.first })
                result("work_interval_overlap_ms", intervals.sumOf {
                    mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridPolicy.overlapMs(speechStart, speechEnd, it.first, it.second)
                })
            }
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