package mnstudio.apps.mnstreamx.data.caption.direct

import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal

/** Cumulative, bounded live measurements. Graph-open includes its memory checkpoint;
 * these inclusive wall times must not be summed as an end-to-end latency. */
internal object DirectLiveWorkTotals {
    fun record(profile: DirectWorkProfile) {
        val samples = profile.snapshot().associateBy { it.scope.name }
        fun millis(scope: String) = ((samples[scope]?.wallNanos ?: 0L) / 1_000_000L).coerceAtMost(999_999_999_999L)
        fun calls(scope: String) = (samples[scope]?.calls ?: 0L).coerceAtMost(999_999_999L)
        CaptionDiagnosticJournal.record("DIRECT_MT_OPEN_TOTAL", 0,
            "n=${calls("MT_GRAPH_OPEN")},graph_ms=${millis("MT_GRAPH_OPEN")},setup_ms=${millis("MT_ENGINE_SETUP")},check_ms=${millis("MT_CHECK")}")
        CaptionDiagnosticJournal.record("DIRECT_MT_RUN_TOTAL", 0,
            "enc_ms=${millis("ENCODER_RUN")},first_ms=${millis("FIRST_DECODER_RUN")},past_ms=${millis("CACHED_DECODER_RUN")},steps=${calls("CACHED_DECODER_RUN")}")
        CaptionDiagnosticJournal.record("DIRECT_VOCAB_TOTAL", 0,
            "build=${calls("MT_VOCAB_BUILD")},reuse=${calls("MT_VOCAB_REUSE")},build_ms=${millis("MT_VOCAB_BUILD")}")
        CaptionDiagnosticJournal.record("DIRECT_MT_JVM_TOTAL", 0,
            "input_ms=${millis("INPUT_TOKENIZE")},copy_ms=${millis("LOGITS_COPY")},select_ms=${millis("TOKEN_SELECT")},output_ms=${millis("OUTPUT_DECODE")}")
    }
}
