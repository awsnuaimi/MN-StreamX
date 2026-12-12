package mnstudio.apps.mnstreamx.data.caption.root

import android.content.Context
import android.os.Process
import mnstudio.apps.mnstreamx.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mnstudio.apps.mnstreamx.data.caption.NativeWhisper
import mnstudio.apps.mnstreamx.data.caption.PolishVoskModels
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabBundle
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabEngine
import mnstudio.apps.mnstreamx.domain.caption.CaptionAudioInput
import mnstudio.apps.mnstreamx.domain.caption.CaptionAudioWaitException
import mnstudio.apps.mnstreamx.domain.caption.CaptionDeadlineException
import mnstudio.apps.mnstreamx.domain.caption.ContinuousCaptionPcm
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.caption.CaptionMemoryException
import mnstudio.apps.mnstreamx.domain.caption.CaptionPipelineState
import mnstudio.apps.mnstreamx.domain.caption.ContinuousCaptionRunner
import mnstudio.apps.mnstreamx.domain.caption.ContinuousCaptionScheduler
import mnstudio.apps.mnstreamx.domain.caption.ResidentValidationHandoff
import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialPhase
import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialReason
import mnstudio.apps.mnstreamx.domain.caption.ResidentTrialStage
import mnstudio.apps.mnstreamx.domain.caption.CaptionStopOrigin
import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionSettings
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus
import mnstudio.apps.mnstreamx.domain.model.CaptionStage
import java.util.concurrent.Executors

/** Opt-in Polish → Arabic route in :polish_captions. Resources outlive both structured workers.
 * No grammar substitutions, transcript logging, speaker guesses or implicit preference changes. */
class ResidentLiveRunner(private val context: Context) : ContinuousCaptionRunner {
    private val root get() = context.noBackupFilesDir.resolve("root-caption-lab")
    private val gate get() = ResidentLiveGate(root, BuildConfig.VERSION_CODE.toLong())
    override fun enabled(settings: CaptionSettings) = gate.enabled(settings)

    override suspend fun run(input: CaptionAudioInput, publish: (CaptionPipelineState) -> Unit) {
        currentCoroutineContext().ensureActive()
        val arm = (input as? ResidentValidationHandoff)?.validationArmMs
        if (arm != gate.validationArmedAt()) {
            // A stale Binder start must never consume a later activation (including a normal
            // Polish start already in flight when the user clicked Test 26).
            publish(CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_PAUSED)))
            return
        }
        val validation = arm != null
        val attempt = ResidentLiveAttempt(root.resolve(ResidentLiveAttempt.FILE_NAME),
            buildCode = BuildConfig.VERSION_CODE.toLong(), liveValidation = validation)
        attempt.begin()
        val guard = ResidentLiveGuard(context, limits = if (validation) RootLabMemoryProfile.Limits.LIVE_VALIDATION
            else RootLabMemoryProfile.Limits.BUDGETED, observe = attempt::memory)
        var consumed = false
        var timedOut = false
        var serialHandoff = false
        try {
            if (!validation) check(gate.ready()) { "live-trial-controls-required" }
            currentCoroutineContext().ensureActive()
            gate.consume(validation, arm)
            consumed = true
            attempt.consumed(); attempt.stage(ResidentTrialStage.ADMISSION)
            coroutineScope {
                val contextJob = currentCoroutineContext()
                if (validation) {
                    if (Runtime.getRuntime().availableProcessors() < 3)
                        throw ResidentActivationException(mnstudio.apps.mnstreamx.domain.caption.ResidentActivationReason.VALIDATION_CONTROLS)
                    val issue = gate.validationIssue { contextJob.ensureActive() }
                    if (issue != mnstudio.apps.mnstreamx.domain.caption.ResidentActivationReason.NONE)
                        throw ResidentActivationException(issue)
                }
                val monitor = if (validation) launch(Dispatchers.IO) {
                    while (true) { delay(100); guard.check() }
                } else null
                try {
                    guard.check(32)
                    publish(CaptionPipelineState(CaptionProgress(CaptionStatus.LOADING)))
                    val source = context.noBackupFilesDir.resolve("direct-lab/phase5-model")
                    attempt.stage(ResidentTrialStage.VERIFY)
                    DirectLabBundle.verify(source)
                    contextJob.ensureActive()
                    val steps = ResidentStepChecks(validation, { contextJob.ensureActive() }) { fresh ->
                        guard.check(force = fresh)
                    }
                    attempt.stage(ResidentTrialStage.TEXT_LOAD)
                    RootResidentRuntime(root.resolve("shared-v1"), { steps.graph() },
                        intraOpThreads = if (validation) LiveAudioValidationPolicy.THREADS else 1,
                        verifyCheck = { if (validation) { contextJob.ensureActive(); guard.check() } }).use { resident ->
                        CompactCaptionVocabulary(root.resolve("shared-v1/vocab.bin"), 65001).use { vocabulary ->
                            DirectLabEngine(source, resident, vocabulary) { _, _ -> steps.token() }.use { engine ->
                                resident.park(); attempt.stage(ResidentTrialStage.VOICE_LOAD)
                                guard.check(160, projected = true)
                                val folder = context.noBackupFilesDir.resolve("caption-models")
                                    .resolve(PolishVoskModels.bundle.id).resolve(PolishVoskModels.FOLDER)
                                RootVoskVoice(folder).use { voice ->
                                    guard.check()
                                    val sourceVoice = ResidentSpeechVoice(voice, onClause = { count ->
                                        CaptionDiagnosticJournal.record("RESIDENT_BOUNDARIES", 0, "count=$count")
                                    }, bounded = validation, onSegmentation = attempt::segmentation) { guard.check() }
                                    val speech = object : ContinuousCaptionScheduler.Voice {
                                        override fun accept(window: mnstudio.apps.mnstreamx.domain.caption.AudioWindow,
                                            check: () -> Unit, deliver: (ContinuousCaptionScheduler.Segment) -> Unit) {
                                            attempt.audioStarted(); sourceVoice.accept(window, check, deliver)
                                        }
                                        override fun finish(deliver: (ContinuousCaptionScheduler.Segment) -> Unit) = sourceVoice.finish(deliver)
                                    }
                                    Executors.newSingleThreadExecutor { action -> Thread({
                                        Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT + 5); action.run()
                                    }, "caption-resident-text") }.asCoroutineDispatcher().use { dispatcher ->
                                        // Overlay and all existing cue producers use nanoTime's clock domain.
                                        attempt.stage(ResidentTrialStage.WAIT_AUDIO)
                                        CaptionDiagnosticJournal.record("RESIDENT_PCM", 0,
                                            "window_ms=${ContinuousCaptionPcm.WINDOW_MS},tap_capacity=${ContinuousCaptionPcm.TAP_CAPACITY},service_capacity=${ContinuousCaptionPcm.SERVICE_CAPACITY}")
                                        val schedule: suspend () -> Unit = {
                                            ContinuousCaptionScheduler(dispatcher, { System.nanoTime() / 1_000_000 },
                                                snapshot = attempt::metrics).run(input, speech,
                                                ContinuousCaptionScheduler.Text { text, check ->
                                                    steps.deadline = check
                                                    try {
                                                        check(); guard.check(if (validation) LiveAudioValidationPolicy.MT_RESERVE_MIB else 24, projected = true)
                                                        when (val outcome = RootTranslationAttempt.run { reject, deliver ->
                                                            engine.translate(listOf(text), onRejected = { index, reason ->
                                                                kotlin.check(index == 0); reject(reason)
                                                            }) { index, translated, elapsed ->
                                                                kotlin.check(index == 0); deliver(translated, elapsed)
                                                            }
                                                        }) {
                                                            is RootTranslationAttempt.Outcome.Accepted ->
                                                                ContinuousCaptionScheduler.Translation.Accepted(outcome.text)
                                                            is RootTranslationAttempt.Outcome.Rejected ->
                                                                ContinuousCaptionScheduler.Translation.Rejected(outcome.reason)
                                                        }
                                                    } finally {
                                                        steps.deadline = null
                                                        resident.park()
                                                    }
                                                }, publish)
                                        }
                                        if (validation) {
                                            // Timeout is cooperative. Native owners are closed only after both workers join.
                                            timedOut = withTimeoutOrNull(LiveAudioValidationPolicy.DURATION_MS) {
                                                schedule(); false
                                            } ?: true
                                        } else schedule()
                                    }
                                }
                            }
                        }
                    }
                } finally { monitor?.cancel() }
            }
            attempt.end(ResidentTrialPhase.FINISHED,
                if (timedOut) ResidentTrialReason.TIME_LIMIT else ResidentTrialReason.NONE)
            serialHandoff = validation && timedOut
        } catch (e: CancellationException) {
            attempt.end(ResidentTrialPhase.CANCELLED, ResidentTrialReason.CANCELLED, CaptionStopOrigin.from(e))
            throw e
        }
        catch (e: Throwable) {
            // Consumption already removed our flag. A subsequent arm belongs to another request.
            if (!consumed && !validation) runCatching { gate.disable(legacyOnly = true) }
            val reason = when (e) {
                is CaptionMemoryException -> "memory"
                is CaptionAudioWaitException -> "audio_wait"
                is CaptionDeadlineException -> "lag"
                else -> "failure"
            }
            val savedReason = when (e) {
                is CaptionMemoryException -> ResidentTrialReason.MEMORY
                is CaptionAudioWaitException -> ResidentTrialReason.AUDIO_WAIT
                is CaptionDeadlineException -> when (e.stage) {
                    CaptionStage.SPEECH -> ResidentTrialReason.SPEECH_DEADLINE
                    CaptionStage.TRANSLATION -> ResidentTrialReason.TEXT_DEADLINE
                    CaptionStage.THROUGHPUT -> ResidentTrialReason.QUEUE
                    CaptionStage.LAG -> ResidentTrialReason.LAG
                }
                else -> ResidentTrialReason.FAILURE
            }
            if (e is CaptionDeadlineException) {
                attempt.deadline(e)
                CaptionDiagnosticJournal.record("RESIDENT_DEADLINE", e.elapsedMillis.coerceIn(0, 600000),
                    "kind=${e.kind},value=${e.elapsedMillis.coerceIn(0, 999999999999)},limit=${e.budgetMillis.coerceIn(0, 999999999999)}")
            }
            attempt.end(ResidentTrialPhase.STOPPED, savedReason)
            CaptionDiagnosticJournal.record("RESIDENT_STOP", 0, "reason=$reason")
            // Never retry an unknown native failure, a failed close, or cancellation/channel change.
            serialHandoff = validation && consumed && e.suppressed.isEmpty() &&
                (e is CaptionMemoryException || e is CaptionDeadlineException ||
                    e is CaptionAudioWaitException || e is ResidentActivationException)
            if (validation && e.suppressed.isNotEmpty() && e is CaptionMemoryException)
                throw IllegalStateException("resident-validation-cleanup", e)
            throw e
        } finally {
            runCatching { NativeWhisper().trimMemory() }
            if (serialHandoff && currentCoroutineContext()[kotlinx.coroutines.Job]?.isActive == true)
                (input as? ResidentValidationHandoff)?.requestSerialAfterValidation()
        }
    }
}

/** Owned by setup, then the single MT worker. At a validation graph boundary the forced
 * probe includes the routine checks. Never run a second probe immediately beforehand. */
internal class ResidentStepChecks(private val validation: Boolean, private val active: () -> Unit,
    private val probe: (Boolean) -> Unit) {
    var deadline: (() -> Unit)? = null

    fun graph() = checkStep(fresh = validation)
    fun token() = checkStep(fresh = false)

    private fun checkStep(fresh: Boolean) {
        (deadline ?: active).invoke()
        probe(fresh)
    }
}
