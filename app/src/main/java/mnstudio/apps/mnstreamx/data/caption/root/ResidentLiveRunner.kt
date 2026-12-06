package mnstudio.apps.mnstreamx.data.caption.root

import android.content.Context
import android.os.Process
import mnstudio.apps.mnstreamx.BuildConfig
import kotlinx.coroutines.CancellationException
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
        val contextJob = currentCoroutineContext()
        val attempt = ResidentLiveAttempt(root.resolve(ResidentLiveAttempt.FILE_NAME), buildCode = BuildConfig.VERSION_CODE.toLong())
        attempt.begin()
        val guard = ResidentLiveGuard(context, attempt::memory)
        try {
            check(gate.ready()) { "live-trial-controls-required" }
            gate.consume()
            attempt.consumed(); attempt.stage(ResidentTrialStage.ADMISSION)
            guard.check(32)
            publish(CaptionPipelineState(CaptionProgress(CaptionStatus.LOADING)))
            val source = context.noBackupFilesDir.resolve("direct-lab/phase5-model")
            attempt.stage(ResidentTrialStage.VERIFY)
            DirectLabBundle.verify(source)
            contextJob.ensureActive()
            var beforeStep: () -> Unit = { contextJob.ensureActive(); guard.check() }
            attempt.stage(ResidentTrialStage.TEXT_LOAD)
            RootResidentRuntime(root.resolve("shared-v1"), { beforeStep() }).use { resident ->
                CompactCaptionVocabulary(root.resolve("shared-v1/vocab.bin"), 65001).use { vocabulary ->
                    DirectLabEngine(source, resident, vocabulary) { _, _ -> beforeStep() }.use { engine ->
                        resident.park(); attempt.stage(ResidentTrialStage.VOICE_LOAD)
                        guard.check(160, projected = true)
                        val folder = context.noBackupFilesDir.resolve("caption-models")
                            .resolve(PolishVoskModels.bundle.id).resolve(PolishVoskModels.FOLDER)
                        RootVoskVoice(folder).use { voice ->
                            guard.check()
                            val sourceVoice = ResidentSpeechVoice(voice, onClause = { count ->
                                CaptionDiagnosticJournal.record("RESIDENT_BOUNDARIES", 0, "count=$count")
                            }) { guard.check() }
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
                                ContinuousCaptionScheduler(dispatcher, { System.nanoTime() / 1_000_000 },
                                    snapshot = attempt::metrics).run(input, speech,
                                    ContinuousCaptionScheduler.Text { text, check ->
                                        beforeStep = { check(); guard.check() }
                                        try {
                                            check(); guard.check(24, projected = true)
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
                                            resident.park()
                                            beforeStep = { contextJob.ensureActive(); guard.check() }
                                        }
                                    }, publish)
                            }
                        }
                    }
                }
            }
            attempt.end(ResidentTrialPhase.FINISHED, ResidentTrialReason.NONE)
        } catch (e: CancellationException) {
            attempt.end(ResidentTrialPhase.CANCELLED, ResidentTrialReason.CANCELLED, CaptionStopOrigin.from(e))
            throw e
        }
        catch (e: Throwable) {
            // After a controlled failure the next caption start uses the established serial route.
            runCatching { gate.disable() }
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
            throw e
        } finally { runCatching { NativeWhisper().trimMemory() } }
    }
}