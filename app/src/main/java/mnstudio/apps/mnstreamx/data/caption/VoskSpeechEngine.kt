package mnstudio.apps.mnstreamx.data.caption

import android.os.Debug
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.SpeechText
import mnstudio.apps.mnstreamx.domain.repository.SpeechEngine
import mnstudio.apps.mnstreamx.domain.repository.GroupedSpeechEngine
import mnstudio.apps.mnstreamx.domain.repository.TimedSpeech
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
internal class VoskSpeechEngine(private val folder: File, private val modelLanguage: String) : SpeechEngine, GroupedSpeechEngine {
    private val cancelled = AtomicBoolean(false)
    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var decoded = false
    private val decoder = VoskWindowDecoder()
    private var groupProfile = false
    private var groupColdLoad = false
    private var groupFixedMillis = 0L
    private var groupDecodeMillis: Long? = null
    private var flatGroups = 0L
    private var flatAudioMs = 0L
    override val hasResidentWorkingMemory get() = model != null || recognizer != null
    override val lastGroupDecodeMillis get() = groupDecodeMillis
    override val lastGroupFixedMillis: Long? get() = if (groupProfile && groupColdLoad) groupFixedMillis else null
    private fun clock() = System.nanoTime() / 1_000_000L
    private inline fun <T> measured(stage: String, block: () -> T): T {
        val start = clock()
        try { return block() } finally {
            val elapsed = (clock() - start).coerceAtLeast(0L)
            if (groupProfile) groupFixedMillis += elapsed
            CaptionDiagnosticJournal.record("VOSK_PROFILE", elapsed, "stage=$stage")
        }
    }
    // Polish can reject digitally flat input before allocating its native model.
    // Keep the existing eager initialization of other language routes.
    init { if (modelLanguage != "pl") load() }
    internal fun prepareWorkingMemory() {
        check(!cancelled.get())
        load()
    }
    private fun recordFlatInput(audioMs: Long) {
        flatGroups++
        flatAudioMs += audioMs
        CaptionDiagnosticJournal.record("VOSK_INPUT", 0, "reason=flat_pcm,audio_ms=$audioMs")
        recordSignalTotals()
    }
    private fun recordSignalTotals() = CaptionDiagnosticJournal.record("DIRECT_SIGNAL_TOTAL", 0,
        "skipped=$flatGroups,audio_ms=$flatAudioMs")
    private fun load(): Recognizer {
        recognizer?.let { return it }
        if (model == null) CaptionNativeCheckpoint.mark("VOSK_MODEL")
        val candidate = model ?: measured("LOAD") { Model(folder.absolutePath) }.also {
            model = it
            recordMemory("MODEL")
        }
        CaptionNativeCheckpoint.mark("VOSK_RECOGNIZER")
        try {
            return measured("RECOGNIZER") { Recognizer(candidate, 16000f) }.also {
                recognizer = it
                recordMemory("RECOGNIZER")
            }
        }
        catch (error: Throwable) { releaseWorkingMemory(); throw error }
    }
    override val memoryStage get() = when {
        model == null -> if (modelLanguage == "pl") CaptionResourcePolicy.POLISH_VOSK_COLD else CaptionResourcePolicy.VOSK_COLD
        decoded -> CaptionResourcePolicy.LOCAL_WARM
        else -> CaptionResourcePolicy.VOSK_STATE
    }
    override suspend fun transcribe(samples: FloatArray, language: String): SpeechText {
        currentCoroutineContext().ensureActive(); check(!cancelled.get())
        require(language == modelLanguage && samples.size <= 96000)
        if (modelLanguage == "pl" && !VoskPcmSignal.present(samples)) {
            val duration = samples.size * 1000L / 16000
            recordFlatInput(duration)
            return SpeechText(language, "", 0, duration)
        }
        // Model restoration has its own cost after a low-RAM translation handoff.
        // The pipeline measures that cost in total latency and checks cue age.
        val voice = load()
        currentCoroutineContext().ensureActive(); check(!cancelled.get())
        CaptionNativeCheckpoint.mark("VOSK_DECODE")
        val result = decoder.decode(samples, modelLanguage, adapter(voice))
        currentCoroutineContext().ensureActive(); check(!cancelled.get()); decoded = true
        return result
    }
    private fun adapter(voice: Recognizer) = object : VoskWindowRecognizer {
            private fun text(json: String) = JSONObject(json).optString("text")
            override fun reset() { check(!cancelled.get()); voice.reset() }
            override fun accept(samples: ShortArray): String? {
                check(!cancelled.get())
                return if (voice.acceptWaveForm(samples, samples.size)) text(voice.result) else null
            }
            override fun finish(): String { check(!cancelled.get()); return text(voice.finalResult) }
        }
    override suspend fun transcribeGroup(windows: List<AudioWindow>, beforeWindow: () -> Unit): List<TimedSpeech> {
        require(modelLanguage == "pl")
        require(windows.size in 1..DirectGroupPolicy.MAX_WINDOWS &&
            windows.sumOf { it.samples.size.toLong() } <= DirectGroupPolicy.MAX_SAMPLES &&
            windows.all { it.samples.isNotEmpty() })
        currentCoroutineContext().ensureActive(); check(!cancelled.get())
        groupProfile = true
        groupColdLoad = model == null
        groupFixedMillis = 0L
        groupDecodeMillis = null
        if (windows.none { VoskPcmSignal.present(it.samples) }) {
            recordFlatInput(windows.sumOf { it.durationMillis })
            return emptyList()
        }
        recordSignalTotals()
        beforeWindow() // admit cold allocation before loading
        val voice = load()
        CaptionNativeCheckpoint.mark("VOSK_DECODE")
        val decodeStarted = clock()
        val result = decoder.decodeGroup(windows, adapter(voice)) {
            beforeWindow(); check(!cancelled.get())
        }
        currentCoroutineContext().ensureActive(); check(!cancelled.get()); decoded = true
        groupDecodeMillis = (clock() - decodeStarted).coerceAtLeast(0L)
        return result
    }
    override fun cancel() { cancelled.set(true) }
    override fun releaseWorkingMemory() {
        CaptionNativeCheckpoint.mark("VOSK_RELEASE")
        val previous = recognizer; recognizer = null; decoded = false
        try { if (previous != null) measured("CLOSE_RECOGNIZER") { previous.close() } } finally {
            val previousModel = model; model = null
            try { if (previousModel != null) measured("CLOSE_MODEL") { previousModel.close() } } finally {
                // Close releases the objects. Purge also returns allocator-held
                // pages before the pipeline assesses the next inference stage.
                if (previous != null || previousModel != null) {
                    measured("TRIM") { NativeWhisper().trimMemory() }
                    recordMemory("RELEASED")
                }
            }
        }
    }
    private fun recordMemory(stage: String) {
        try {
            CaptionDiagnosticJournal.record("VOSK_MEMORY", 0,
                "stage=$stage,heap_mb=${Debug.getNativeHeapAllocatedSize() / CaptionResourcePolicy.MIB},pss_mb=${Debug.getPss() / 1024}")
        } catch (_: RuntimeException) {
            // Optional diagnostics must not interrupt native resource ownership.
        }
    }
    override fun close() { cancel(); releaseWorkingMemory() }
}