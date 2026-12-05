package mnstudio.apps.mnstreamx.data.caption.root

import android.content.Context
import android.os.Process
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mnstudio.apps.mnstreamx.data.caption.NativeWhisper
import mnstudio.apps.mnstreamx.data.caption.PolishVoskModels
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabBundle
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabEngine
import mnstudio.apps.mnstreamx.domain.caption.CaptionAudioInput
import mnstudio.apps.mnstreamx.domain.caption.CaptionDeadlineException
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import mnstudio.apps.mnstreamx.domain.caption.CaptionMemoryException
import mnstudio.apps.mnstreamx.domain.caption.CaptionPipelineState
import mnstudio.apps.mnstreamx.domain.caption.ContinuousCaptionRunner
import mnstudio.apps.mnstreamx.domain.caption.ContinuousCaptionScheduler
import mnstudio.apps.mnstreamx.domain.model.CaptionProgress
import mnstudio.apps.mnstreamx.domain.model.CaptionSettings
import mnstudio.apps.mnstreamx.domain.model.CaptionStatus
import java.util.concurrent.Executors

/** Opt-in Polish → Arabic route in :polish_captions. Resources outlive both structured workers.
 * No grammar substitutions, transcript logging, speaker guesses or implicit preference changes. */
class ResidentLiveRunner(private val context: Context) : ContinuousCaptionRunner {
    private val root get() = context.noBackupFilesDir.resolve("root-caption-lab")
    private val gate get() = ResidentLiveGate(root)
    override fun enabled(settings: CaptionSettings) = gate.enabled(settings)

    override suspend fun run(input: CaptionAudioInput, publish: (CaptionPipelineState) -> Unit) {
        val contextJob = currentCoroutineContext()
        val guard = ResidentLiveGuard(context)
        try {
            check(gate.ready()) { "live-trial-controls-required" }
            gate.consume()
            guard.check(32)
            publish(CaptionPipelineState(CaptionProgress(CaptionStatus.LOADING)))
            val source = context.noBackupFilesDir.resolve("direct-lab/phase5-model")
            DirectLabBundle.verify(source)
            contextJob.ensureActive()
            var beforeStep: () -> Unit = { contextJob.ensureActive(); guard.check() }
            RootResidentRuntime(root.resolve("shared-v1"), { beforeStep() }).use { resident ->
                CompactCaptionVocabulary(root.resolve("shared-v1/vocab.bin"), 65001).use { vocabulary ->
                    DirectLabEngine(source, resident, vocabulary) { _, _ -> beforeStep() }.use { engine ->
                        resident.park(); guard.check(160, projected = true)
                        val folder = context.noBackupFilesDir.resolve("caption-models")
                            .resolve(PolishVoskModels.bundle.id).resolve(PolishVoskModels.FOLDER)
                        RootVoskVoice(folder).use { voice ->
                            guard.check()
                            val speech = ResidentSpeechVoice(voice) { guard.check() }
                            Executors.newSingleThreadExecutor { action -> Thread({
                                Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT + 5); action.run()
                            }, "caption-resident-text") }.asCoroutineDispatcher().use { dispatcher ->
                                // Overlay and all existing cue producers use nanoTime's clock domain.
                                ContinuousCaptionScheduler(dispatcher, { System.nanoTime() / 1_000_000 }).run(input, speech,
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
        } catch (e: CancellationException) { throw e }
        catch (e: Throwable) {
            // After a controlled failure the next caption start uses the established serial route.
            runCatching { gate.disable() }
            val reason = when (e) {
                is CaptionMemoryException -> "memory"
                is CaptionDeadlineException -> "lag"
                else -> "failure"
            }
            CaptionDiagnosticJournal.record("RESIDENT_STOP", 0, "reason=$reason")
            throw e
        } finally { runCatching { NativeWhisper().trimMemory() } }
    }
}