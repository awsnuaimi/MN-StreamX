package mnstudio.apps.mnstreamx.domain.model

enum class CaptionMode { OFF, EMBEDDED, GENERATED }
enum class TranslationBackend { OFFLINE, CLOUD, OFFLINE_POLISH_VOSK }
enum class CaptionLanguage(val tag: String, val nativeName: String) {
    ARABIC("ar", "العربية"), ENGLISH("en", "English"), GERMAN("de", "Deutsch"),
    POLISH("pl", "Polski"), HINDI("hi", "हिन्दी");
    companion object {
        fun fromTag(tag: String?): CaptionLanguage? {
            val base = tag?.trim()?.lowercase(java.util.Locale.ROOT)?.replace('_', '-')?.substringBefore('-')
            val normalized = when (base) {
                "ara" -> "ar"; "eng" -> "en"; "deu", "ger" -> "de"; "pol" -> "pl"; "hin" -> "hi"
                else -> base
            }
            return entries.firstOrNull { it.tag == normalized }
        }
    }
}
enum class CaptionTextSize(val sp: Int) { SMALL(22), MEDIUM(28), LARGE(34) }
data class CaptionSettings(val mode: CaptionMode = CaptionMode.OFF,
    val target: CaptionLanguage = CaptionLanguage.ARABIC, val source: String = "auto",
    val textSize: CaptionTextSize = CaptionTextSize.MEDIUM, val shaded: Boolean = true,
    val translationBackend: TranslationBackend = TranslationBackend.OFFLINE) {
    fun normalized() = copy(source = when {
        translationBackend == TranslationBackend.OFFLINE_POLISH_VOSK -> "pl"
        source == "auto" -> "auto"
        else -> CaptionLanguage.fromTag(source)?.tag ?: "auto"
    })
}
data class SpeechText(val language: String, val text: String, val startMillis: Long = 0, val endMillis: Long = 0,
    val languageOnly: Boolean = false)
data class CaptionCue(val text: String, val startUs: Long, val endUs: Long, val producedAtMillis: Long,
    val displayUntilMillis: Long? = null) : java.io.Serializable
enum class CaptionStatus { OFF, EMBEDDED, PREPARING, DOWNLOADING, LOADING, LISTENING, TRANSLATING,
    SLOW_DEVICE, LOW_MEMORY, LOW_STORAGE, MEMORY_PRESSURE, UNAVAILABLE, UNSUPPORTED_LANGUAGE, FAILED, ADAPTING, CLOUD_SETUP_REQUIRED, CLOUD_ERROR,
    TRANSLATION_DELAYED, WAITING_AUDIO, POLISH_PAUSED, POLISH_STOPPED, WAITING_MEMORY }
enum class CaptionWorkerFailure {
    BIND_REJECTED, CONNECT_TIMEOUT, DISCONNECTED, BINDING_DIED, NULL_BINDING,
    INVALID_RESPONSE, AUDIO_ENDED, REQUEST_FAILED, NATIVE_CRASH, JAVA_CRASH, SYSTEM_MEMORY, NOT_RESPONDING
}
enum class CaptionMemoryOrigin { ADMISSION, WORKING_SET, TRIM, LOW_MEMORY_CALLBACK, ALLOCATION }
data class CaptionProgress(val status: CaptionStatus = CaptionStatus.OFF, val percent: Int? = null,
    val availableMb: Long? = null, val requiredMb: Long? = null,
    val stage: CaptionStage? = null, val elapsedMillis: Long? = null, val budgetMillis: Long? = null,
    val systemThresholdMb: Long? = null, val workerFailure: CaptionWorkerFailure? = null,
    val nativeCrash: mnstudio.apps.mnstreamx.domain.caption.CaptionNativeCrash? = null,
    val memoryOrigin: CaptionMemoryOrigin? = null, val trimLevel: Int? = null,
    val systemLowMemory: Boolean? = null) : java.io.Serializable