package mnstudio.apps.mnstreamx.data.caption.root

/** Exactly one terminal outcome per utterance. Expected rejection is data;
 * unexpected native, memory, cancellation or protocol failures still propagate. */
internal object RootTranslationAttempt {
    sealed interface Outcome {
        data class Accepted(val text: String, val elapsedMillis: Long) : Outcome
        data class Rejected(val reason: String) : Outcome
    }
    private val reasons = setOf("input_limit", "repetition", "no_eos", "no_arabic")

    fun requireAccepted(attempts: Int, accepted: Int) {
        check(attempts > 0) { "speech-empty" }
        check(accepted > 0) { "translation-all-rejected" }
    }

    fun run(translate: (reject: (String) -> Unit, deliver: (String, Long) -> Unit) -> Unit): Outcome {
        var outcome: Outcome? = null
        fun complete(value: Outcome) {
            check(outcome == null) { "translation-outcome-duplicate" }
            outcome = value
        }
        translate({ reason ->
            check(reason in reasons) { "translation-rejection-unknown" }
            complete(Outcome.Rejected(reason))
        }, { text, elapsed ->
            check(text.isNotBlank() && elapsed >= 0) { "translation-output-invalid" }
            complete(Outcome.Accepted(text, elapsed))
        })
        return checkNotNull(outcome) { "translation-outcome-missing" }
    }
}