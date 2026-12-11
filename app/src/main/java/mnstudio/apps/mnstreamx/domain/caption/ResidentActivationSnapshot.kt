package mnstudio.apps.mnstreamx.domain.caption

enum class ResidentActivationState { ENABLED, CONSUMED, DISABLED, REFUSED }
enum class ResidentActivationReason {
    NONE, RESIDENT_CONTROL_MISSING, RESIDENT_CONTROL_INVALID, PARITY,
    BUDGETED_CONTROL_MISSING, BUDGETED_CONTROL_INVALID, INPUT, TRANSLATION,
    SPEED, MEMORY, SHARED_STORE, IO, VALIDATION_CONTROLS, VALIDATION_ENDURANCE, VALIDATION_ABORT
}
/** Records a button action, independently of whether a caption worker ever started. */
data class ResidentActivationSnapshot(val state: ResidentActivationState,
    val reason: ResidentActivationReason, val atMs: Long, val buildCode: Long)
