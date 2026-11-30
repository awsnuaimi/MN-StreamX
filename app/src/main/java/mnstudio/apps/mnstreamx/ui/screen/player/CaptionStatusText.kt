package mnstudio.apps.mnstreamx.ui.screen.player

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import mnstudio.apps.mnstreamx.R
import mnstudio.apps.mnstreamx.domain.model.*

@Composable
internal fun captionStatusText(value: CaptionProgress): String {
    if (value.workerFailure == CaptionWorkerFailure.NATIVE_CRASH && value.nativeCrash != null) {
        return stringResource(R.string.caption_native_crash_summary, value.nativeCrash.summary())
    }
    if (value.status == CaptionStatus.POLISH_STOPPED && value.workerFailure != null) {
        return stringResource(when (value.workerFailure) {
            CaptionWorkerFailure.NATIVE_CRASH -> R.string.polish_worker_native_crash
            CaptionWorkerFailure.JAVA_CRASH -> R.string.polish_worker_java_crash
            CaptionWorkerFailure.SYSTEM_MEMORY -> R.string.polish_worker_system_memory
            CaptionWorkerFailure.NOT_RESPONDING -> R.string.polish_worker_not_responding
            CaptionWorkerFailure.BIND_REJECTED -> R.string.polish_worker_bind_rejected
            CaptionWorkerFailure.CONNECT_TIMEOUT -> R.string.polish_worker_connect_timeout
            CaptionWorkerFailure.DISCONNECTED -> R.string.polish_worker_disconnected
            CaptionWorkerFailure.BINDING_DIED -> R.string.polish_worker_binding_died
            CaptionWorkerFailure.NULL_BINDING -> R.string.polish_worker_null_binding
            CaptionWorkerFailure.INVALID_RESPONSE -> R.string.polish_worker_invalid_response
            CaptionWorkerFailure.AUDIO_ENDED -> R.string.polish_worker_audio_ended
            CaptionWorkerFailure.REQUEST_FAILED -> R.string.polish_worker_request_failed
        })
    }
    if (value.status in setOf(CaptionStatus.SLOW_DEVICE, CaptionStatus.ADAPTING) && value.stage != null &&
        value.elapsedMillis != null && value.budgetMillis != null) {
        val stage = stringResource(when (value.stage) {
            CaptionStage.SPEECH -> R.string.caption_stage_speech
            CaptionStage.TRANSLATION -> R.string.caption_stage_translation
            CaptionStage.THROUGHPUT -> R.string.caption_stage_throughput
            CaptionStage.LAG -> R.string.caption_stage_lag
        })
        return stringResource(if (value.status == CaptionStatus.ADAPTING) R.string.caption_adapting_details
            else R.string.caption_slow_details, stage, value.elapsedMillis, value.budgetMillis)
    }
    val available = value.availableMb
    val required = value.requiredMb
    val memoryStage = value.stage?.let { captionStageName(it) } ?: stringResource(R.string.caption_title)
    if (value.status == CaptionStatus.MEMORY_PRESSURE && available != null && value.systemThresholdMb != null) {
        return stringResource(R.string.caption_memory_pressure_details, available, value.systemThresholdMb, memoryStage)
    }
    if (available != null && required != null) {
        val detail = when (value.status) {
            CaptionStatus.LOW_MEMORY -> R.string.caption_low_ram_details
            CaptionStatus.LOW_STORAGE -> R.string.caption_low_storage_details
            else -> null
        }
        if (detail != null) return stringResource(detail, available, required, memoryStage)
    }
    val text = stringResource(when (value.status) {
        CaptionStatus.WAITING_AUDIO -> R.string.polish_worker_waiting_audio
        CaptionStatus.WAITING_MEMORY -> R.string.caption_waiting_memory
        CaptionStatus.POLISH_PAUSED -> R.string.polish_worker_paused
        CaptionStatus.POLISH_STOPPED -> R.string.polish_worker_stopped
        CaptionStatus.OFF -> R.string.caption_off
        CaptionStatus.EMBEDDED -> R.string.caption_embedded
        CaptionStatus.PREPARING -> R.string.caption_checking
        CaptionStatus.DOWNLOADING -> R.string.caption_downloading
        CaptionStatus.LOADING -> R.string.caption_loading
        CaptionStatus.LISTENING -> R.string.caption_listening
        CaptionStatus.TRANSLATING -> R.string.caption_translation_model
        CaptionStatus.SLOW_DEVICE -> R.string.caption_slow
        CaptionStatus.LOW_MEMORY -> R.string.caption_low_memory
        CaptionStatus.LOW_STORAGE -> R.string.caption_low_storage
        CaptionStatus.MEMORY_PRESSURE -> R.string.caption_memory_pressure
        CaptionStatus.UNAVAILABLE -> R.string.caption_unavailable
        CaptionStatus.UNSUPPORTED_LANGUAGE -> R.string.caption_unsupported
        CaptionStatus.FAILED -> R.string.caption_failed
        CaptionStatus.ADAPTING -> R.string.caption_adapting
        CaptionStatus.CLOUD_SETUP_REQUIRED -> R.string.cloud_setup_required
        CaptionStatus.CLOUD_ERROR -> R.string.cloud_connection_error
        CaptionStatus.TRANSLATION_DELAYED -> R.string.caption_translation_delayed
    })
    return if (value.percent != null) "$text ${value.percent}%" else text
}

@Composable
private fun captionStageName(stage: CaptionStage): String = stringResource(when (stage) {
    CaptionStage.SPEECH -> R.string.caption_stage_speech
    CaptionStage.TRANSLATION -> R.string.caption_stage_translation
    CaptionStage.THROUGHPUT -> R.string.caption_stage_throughput
    CaptionStage.LAG -> R.string.caption_stage_lag
})