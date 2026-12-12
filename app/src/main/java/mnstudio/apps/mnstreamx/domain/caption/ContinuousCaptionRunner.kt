package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.CaptionSettings

/** Optional isolated service route. The default pipeline never enables it implicitly. */
/** Service-only handoff. A retry opens a new feed after the previous worker has joined. */
interface ResidentValidationHandoff {
    val allowResidentTrial: Boolean
    /** Only the explicitly started, audio-checked request carries the Test 26 timestamp. */
    val validationArmMs: Long? get() = null
    fun requestSerialAfterValidation()
}

interface ContinuousCaptionRunner {
    fun enabled(settings: CaptionSettings): Boolean
    suspend fun run(input: CaptionAudioInput, publish: (CaptionPipelineState) -> Unit)
}
