package mnstudio.apps.mnstreamx.data.caption.direct

/** Fixed codes only; strict text controls still fail instead of accepting rejected output. */
internal enum class DirectRejectionReason(val wire: String) {
    REPETITION("repetition"), NO_EOS("no_eos"), NO_ARABIC("no_arabic")
}
internal class DirectTranslationRejected(val reason: DirectRejectionReason) :
    IllegalStateException("translation-${reason.wire.replace('_', '-')}") {
    val reportCode get() = "translation-${reason.wire.replace('_', '-')}"
}

/** Decoder wiring faults are fatal, distinct from a rejected utterance. */
internal enum class DirectEngineFault(val code: String) {
    OUTPUT_MISSING("decoder-output-missing"), OUTPUT_TYPE("decoder-output-type"),
    ENCODER_STATE("decoder-encoder-state"), CACHE_STATE("decoder-cache-state"),
    INPUT_SCHEMA("decoder-input-schema")
}
internal class DirectEngineFailure(val fault: DirectEngineFault) : IllegalStateException(fault.code)