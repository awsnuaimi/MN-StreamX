package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.CaptionSettings

interface PolishCaptionRunner {
    /** Registers a new explicit request, including a retry of an already selected backend. */
    fun arm(): Boolean
    suspend fun run(input: CaptionAudioInput, settings: CaptionSettings, publish: (CaptionPipelineState) -> Unit)
}