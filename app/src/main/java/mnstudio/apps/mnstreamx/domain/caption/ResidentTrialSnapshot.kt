package mnstudio.apps.mnstreamx.domain.caption

/** Fixed categories and numeric data only. This describes the last saved attempt, not a live process. */
enum class ResidentTrialPhase { STARTING, AUDIO, STOPPED, CANCELLED, FINISHED }
enum class ResidentTrialStage { CONTROLS, ADMISSION, VERIFY, TEXT_LOAD, VOICE_LOAD, WAIT_AUDIO, INFERENCE }
enum class ResidentTrialReason { NONE, MEMORY, LAG, QUEUE, SPEECH_DEADLINE, TEXT_DEADLINE, FAILURE, CANCELLED, AUDIO_WAIT, TIME_LIMIT }
enum class ResidentTrialRefusal { NONE, RSS_LIMIT, PSS_LIMIT, SYSTEM_MEMORY, INVALID_MEMORY, PROJECTED_RSS, PROJECTED_PSS }
data class ResidentTrialSnapshot(val phase: ResidentTrialPhase, val stage: ResidentTrialStage,
    val startedAtMs: Long, val elapsedMs: Long = 0, val reason: ResidentTrialReason = ResidentTrialReason.NONE,
    val consumed: Boolean = false, val pcm: Boolean = false,
    val audioMs: Long = 0, val attempts: Long = 0, val accepted: Long = 0, val rejected: Long = 0,
    val queueDrops: Long = 0, val resets: Long = 0, val missingMs: Long = 0,
    val startAgeMs: Long = 0, val endAgeMs: Long = 0,
    val rssKiB: Long = 0, val hwmKiB: Long = 0, val peakPssKiB: Long = 0,
    val refusal: ResidentTrialRefusal = ResidentTrialRefusal.NONE,
    val buildCode: Long = 0, val stopOrigin: CaptionStopOrigin = CaptionStopOrigin.UNKNOWN,
    val speechMs: Long = 0, val textMs: Long = 0,
    val deadlineKind: CaptionDeadlineKind = CaptionDeadlineKind.NONE,
    val deadlineValue: Long = 0, val deadlineLimit: Long = 0,
    val liveValidation: Boolean = false,
    val segmentationBounded: Boolean = false,
    val naturalCuts: Long = 0, val acousticCuts: Long = 0, val forcedCuts: Long = 0,
    val forcedEmpty: Long = 0, val maxUtteranceMs: Long = 0, val timestampRepairs: Long = 0)
