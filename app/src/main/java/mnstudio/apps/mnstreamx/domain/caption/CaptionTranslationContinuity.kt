package mnstudio.apps.mnstreamx.domain.caption

/** A bounded wall-clock pause before processing fresh audio after a translation deadline. */
class CaptionTranslationContinuity(private val now: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var failures = 0
    private var resumeAt: Long? = null
    val consecutiveDeadlines get() = failures

    fun remainingDelayMillis(): Long = resumeAt?.let { (it - now()).coerceAtLeast(0) } ?: 0L

    fun shouldTranslate(): Boolean = remainingDelayMillis() == 0L

    fun deadline() {
        failures = (failures + 1).coerceAtMost(4)
        resumeAt = now() + failures * 2000L
    }

    fun success() {
        failures = 0
        resumeAt = null
    }

    fun untranslated(text: String, sourceLanguage: String): String {
        val language = sourceLanguage.takeIf { it.matches(Regex("[a-zA-Z]{2,3}")) }
            ?.uppercase() ?: "AUTO"
        return "[$language · untranslated] ${text.trim()}"
    }
}