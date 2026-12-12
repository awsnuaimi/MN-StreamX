package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException

/** Fixed, content-free cancellation provenance. Codes are stable private-IPC values. */
enum class CaptionStopOrigin(val code: Int) {
    UNKNOWN(0), NEW_REQUEST(1), EXPLICIT_START(2), USER_RETRY(3), SETTINGS_CHANGE(4),
    WAITING_AUDIO(5), READ_FAILURE(6), VIEWMODEL_CLEARED(7), TIMEOUT(8),
    INPUT_REBOUND(10), BINDING_DISPOSED(11), HOME_HOST_DISPOSED(12),
    BINDING_CHANNEL_CHANGED(13), BINDING_PLAYER_CHANGED(14), BINDING_AUDIO_CHANGED(15),
    BINDING_LIFECYCLE_CHANGED(16), BINDING_MODEL_CHANGED(17),
    PLAYER_MISSING(20), AUDIO_MISSING(21), PLAYER_PAUSED(22), PLAYER_IDLE(23), PLAYER_ENDED(24),
    MEDIA_MISSING(25), MEDIA_MISMATCH(26), LIFECYCLE_STOPPED(27), PLAYER_NOT_READY(28),
    CLIENT_STOP(40), CLIENT_FINISHED(41), CLIENT_FAILURE(42), CLIENT_CANCELLED(43),
    SERVICE_REPLACED(50), SERVICE_UNBOUND(51), SERVICE_DESTROYED(52), SERVICE_FINISHED(53),
    REPLY_FAILED(54), BINDER_DIED(55), TRIM_MEMORY(56), LOW_MEMORY_CALLBACK(57),
    IPC_INVALID_RESPONSE(60), IPC_DISCONNECTED(61), IPC_BINDING_DIED(62), IPC_NULL_BINDING(63);

    companion object {
        fun fromCode(code: Int): CaptionStopOrigin = entries.firstOrNull { it.code == code } ?: UNKNOWN
        /** Coroutine wrappers may retain the original cancellation in their cause chain. */
        fun from(error: Throwable): CaptionStopOrigin {
            var current: Throwable? = error
            var timeout = false
            repeat(12) {
                val value = current ?: return if (timeout) TIMEOUT else UNKNOWN
                if (value is CaptionStopped) return value.origin
                if (value is TimeoutCancellationException) timeout = true
                val next = value.cause
                if (next === value) return if (timeout) TIMEOUT else UNKNOWN
                current = next
            }
            return if (timeout) TIMEOUT else UNKNOWN
        }
    }
}

/** Carries no media key, channel name, transcript or exception message from a provider. */
class CaptionStopped(val origin: CaptionStopOrigin) : CancellationException("caption:${origin.name}")
