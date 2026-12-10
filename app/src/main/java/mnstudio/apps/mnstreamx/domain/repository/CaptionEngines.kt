package mnstudio.apps.mnstreamx.domain.repository

import mnstudio.apps.mnstreamx.domain.model.SpeechText
import mnstudio.apps.mnstreamx.domain.model.CaptionExitReport
import mnstudio.apps.mnstreamx.domain.caption.CaptionResourceCheck
import mnstudio.apps.mnstreamx.domain.caption.CaptionResourcePolicy
import mnstudio.apps.mnstreamx.domain.model.TranslationBackend
import java.io.File

interface SpeechEngine : AutoCloseable {
    suspend fun transcribe(samples: FloatArray, language: String): SpeechText
    suspend fun transcribe(samples: FloatArray, language: String, translateToEnglish: Boolean): SpeechText = transcribe(samples, language)
    suspend fun transcribe(samples: FloatArray, language: String, target: String): SpeechText =
        transcribe(samples, language, false)
    val memoryStage: String get() = CaptionResourcePolicy.SPEECH
    fun releaseWorkingMemory() = Unit
    fun recoverAfterDeadline() = releaseWorkingMemory()
    fun cancel()
    override fun close()
}
/** Optional streaming support; only the direct Polish route calls this API. */
interface GroupedSpeechEngine {
    /** False when an input gate completed without allocating native speech state. */
    val hasResidentWorkingMemory: Boolean get() = true
    /** Last successful native group: decode excludes loading and closing. */
    val lastGroupDecodeMillis: Long? get() = null
    /** Setup + release measured for the current group, read after release. */
    val lastGroupFixedMillis: Long? get() = null
    suspend fun transcribeGroup(windows: List<mnstudio.apps.mnstreamx.domain.caption.AudioWindow>,
        beforeWindow: () -> Unit): List<TimedSpeech>
}
data class TimedSpeech(val text: String, val startUs: Long, val endUs: Long)
fun interface SpeechEngineFactory { suspend fun open(model: File): SpeechEngine }
interface CaptionModels {
    suspend fun prepare(progress: (Int) -> Unit): File
    suspend fun prepare(source: String, progress: (Int) -> Unit): File = prepare(progress)
    suspend fun prepare(source: String, backend: TranslationBackend, progress: (Int) -> Unit): File =
        prepare(source, progress)
    fun memoryStage(source: String): String = CaptionResourcePolicy.SPEECH
    fun memoryStage(source: String, backend: TranslationBackend): String = memoryStage(source)
}
interface CaptionTranslator : AutoCloseable {
    val requiresSerialHandoff: Boolean get() = false
    /** Independent utterances, with output order identical to input order. */
    val supportsWindowBatching: Boolean get() = false
    suspend fun translateBatch(texts: List<String>): List<String> = texts.map { translate(it) }
    suspend fun download(target: String, progress: (Int) -> Unit) = Unit
    suspend fun prepare(target: String, progress: (Int) -> Unit)
    suspend fun prepareRoute(source: String, target: String, progress: (Int) -> Unit) = prepare(target, progress)
    suspend fun translate(text: String): String
    fun releaseWorkingMemory() = Unit
    fun cancel()
    override fun close()
}
/** Optional ordered-independent results from a single serial native batch.
 * Each input index is reported once, including rejected inputs (empty text).
 * Callbacks are synchronous on the calling coroutine; a failed batch may have
 * already delivered a valid prefix. Never retain the callback after returning.
 */
interface ProgressiveCaptionTranslator {
    suspend fun translateProgressively(texts: List<String>, delivered: (Int, String) -> Unit)
}
fun interface CaptionTranslatorFactory { fun create(): CaptionTranslator }
data class CaptionDeviceStats(val abi: String, val cores: Int, val totalMemoryMb: Long, val availableMemoryMb: Long,
    val availableStorageMb: Long? = null, val lastExit: CaptionExitReport? = null)
fun interface CaptionDevice {
    fun canRun(target: String): Boolean
    fun supported(): Boolean = true
    fun assess(target: String): CaptionResourceCheck = CaptionResourceCheck(canRun(target),
        availableMb = snapshot()?.availableMemoryMb)
    fun snapshot(): CaptionDeviceStats? = null
}
