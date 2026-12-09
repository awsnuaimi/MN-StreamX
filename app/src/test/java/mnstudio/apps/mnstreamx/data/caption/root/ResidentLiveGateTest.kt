package mnstudio.apps.mnstreamx.data.caption.root

import com.google.gson.JsonObject
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import mnstudio.apps.mnstreamx.domain.model.CaptionSettings
import mnstudio.apps.mnstreamx.domain.model.CaptionLanguage
import mnstudio.apps.mnstreamx.domain.model.TranslationBackend
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationReason
import mnstudio.apps.mnstreamx.domain.caption.ResidentActivationState
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResidentLiveGateTest {
    @get:Rule val folder = TemporaryFolder()
    private val settings = CaptionSettings(translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)
    private fun report(mode: String) = JsonObject().apply {
        addProperty("schema", 1); addProperty("kind", "root-caption-lab"); addProperty("mode", mode)
        addProperty("status", "completed"); addProperty("fresh_process", true)
        addProperty("revision", DirectLabPolicy.REVISION)
    }
    private fun trial() = report("continuous-budgeted").apply {
        addProperty("memory_profile", "BUDGETED"); addProperty("rss_limit_kib", 458752)
        addProperty("pss_limit_kib", 360448); addProperty("speech_input_completed", true)
        addProperty("speech_model_loads", 1); addProperty("missing_pcm_us", 0); addProperty("discontinuities", 0)
        addProperty("utterance_queue_drops", 0); addProperty("rejected_utterances", 0)
        addProperty("translated_utterances", 3); addProperty("translation_attempts", 3)
        addProperty("translation_outcome", "accepted"); addProperty("audio_ms", 18000)
        addProperty("combined_rtf", 0.47544444444444445)
        addProperty("process_hwm_kib", 443008); addProperty("peak_sampled_rss_kib", 441324)
        addProperty("peak_sampled_pss_kib", 326936)
    }
    private fun prepare(value: JsonObject = trial()): ResidentLiveGate {
        val root = folder.root
        root.resolve("resident-control.json").writeText(report("resident-control").apply {
            addProperty("parity_with_serial", "passed")
        }.toString())
        root.resolve("continuous-budgeted.json").writeText(value.toString())
        root.resolve("shared-v1").mkdir()
        root.resolve("shared-v1/shared.bin").writeBytes(byteArrayOf(1))
        root.resolve("shared-v1/vocab.bin").writeBytes(byteArrayOf(1))
        return ResidentLiveGate(root)
    }
    @Test fun successOnlyMakesOptInAvailableAndNeverEnablesItByItself() {
        val gate = prepare(); assertTrue(gate.ready()); assertFalse(gate.enabled(settings))
        gate.enable(); assertTrue(gate.enabled(settings))
        assertFalse(gate.enabled(settings.copy(target = CaptionLanguage.GERMAN)))
        assertFalse(gate.enabled(settings.copy(translationBackend = TranslationBackend.CLOUD)))
        gate.disable(); assertFalse(gate.enabled(settings))
    }
    @Test fun aStoppedOrPartialTrialCannotActivateTheRoute() {
        val gate = prepare(trial().apply { addProperty("status", "stopped") })
        assertFalse(gate.ready()); assertTrue(runCatching { gate.enable() }.isFailure)
    }
    @Test fun activationIsConsumedBeforeNativeWorkAndCannotCauseACrashRestartLoop() {
        val gate = prepare(); gate.enable(); gate.consume()
        assertFalse(gate.enabled(settings))
        assertTrue(runCatching { gate.consume() }.isFailure)
    }
    @Test fun memoryViolationCannotActivateEvenWithCompletedStatus() {
        assertFalse(prepare(trial().apply { addProperty("process_hwm_kib", 458753) }).ready())
    }
    @Test fun lostAudioIsNotAValidSpeedResult() {
        assertFalse(prepare(trial().apply { addProperty("utterance_queue_drops", 1) }).ready())
    }
    @Test fun incompatibleRevisionCannotActivateTheRoute() {
        assertFalse(prepare(trial().apply { addProperty("revision", "different") }).ready())
    }
    @Test fun malformedReportAndFlagFailClosed() {
        val gate = prepare()
        folder.root.resolve("continuous-budgeted.json").writeText("{}")
        folder.root.resolve("resident-live-v1.flag").writeText("on")
        assertFalse(gate.ready()); assertFalse(gate.enabled(settings))
    }
    @Test fun parityIsRequired() {
        val gate = prepare()
        folder.root.resolve("resident-control.json").writeText(report("resident-control").apply {
            addProperty("parity_with_serial", "different")
        }.toString())
        assertFalse(gate.ready())
    }
    @Test fun missingControlsRecordARefusalWithoutClaimingThatTheWorkerRan() {
        val gate = ResidentLiveGate(folder.root, 137101)
        val error = assertThrows(ResidentActivationException::class.java) { gate.enable() }
        assertEquals(ResidentActivationReason.RESIDENT_CONTROL_MISSING, error.reason)
        val saved = checkNotNull(ResidentActivationRecord.read(folder.root))
        assertEquals(ResidentActivationState.REFUSED, saved.state)
        assertEquals(error.reason, saved.reason); assertEquals(137101L, saved.buildCode)
        assertFalse(gate.enabled(settings))
        assertFalse(folder.root.resolve(ResidentLiveAttempt.FILE_NAME).exists())
    }
    @Test fun budgetedControlMustExistOnThisDeviceAndItsRefusalIsSpecific() {
        val gate = prepare()
        folder.root.resolve("continuous-budgeted.json").delete()
        val error = assertThrows(ResidentActivationException::class.java) { gate.enable() }
        assertEquals(ResidentActivationReason.BUDGETED_CONTROL_MISSING, error.reason)
    }
    @Test fun speedMemoryAndLostSpeechRemainIndependentRejections() {
        val gate = prepare()
        for ((key, value, reason) in listOf(
            Triple("combined_rtf", 0.81, ResidentActivationReason.SPEED),
            Triple("process_hwm_kib", 458753, ResidentActivationReason.MEMORY),
            Triple("missing_pcm_us", 1, ResidentActivationReason.INPUT))) {
            folder.root.resolve("continuous-budgeted.json").writeText(trial().apply { addProperty(key, value) }.toString())
            assertEquals(reason, assertThrows(ResidentActivationException::class.java) { gate.enable() }.reason)
        }
    }
    @Test fun enabledConsumedAndDisabledAreDistinctFromAnInferenceResult() {
        val gate = prepare()
        gate.enable()
        assertEquals(ResidentActivationState.ENABLED, ResidentActivationRecord.read(folder.root)?.state)
        gate.consume()
        assertEquals(ResidentActivationState.CONSUMED, ResidentActivationRecord.read(folder.root)?.state)
        gate.disable()
        assertEquals(ResidentActivationState.DISABLED, ResidentActivationRecord.read(folder.root)?.state)
    }
    @Test fun refusedReactivationCannotLeaveAnOldFlagArmed() {
        val gate = prepare(); gate.enable()
        folder.root.resolve("continuous-budgeted.json").delete()
        assertThrows(ResidentActivationException::class.java) { gate.enable() }
        assertFalse(gate.enabled(settings))
        assertEquals(ResidentActivationState.REFUSED, ResidentActivationRecord.read(folder.root)?.state)
    }
    @Test fun successfulTwoThreadLabArchivesCannotOverrideLegacyLiveEligibility() {
        val gate = prepare(trial().apply { addProperty("combined_rtf", 1.1635) })
        folder.root.resolve("${RootLabThreadPolicy.CONTROL_MODE}.json").writeText(
            report(RootLabThreadPolicy.CONTROL_MODE).apply {
                addProperty("parity_with_serial", "passed"); addProperty("mt_intra_op_threads", 2)
            }.toString())
        folder.root.resolve("${RootLabThreadPolicy.CONTINUOUS_MODE}.json").writeText(trial().apply {
            addProperty("mode", RootLabThreadPolicy.CONTINUOUS_MODE)
            addProperty("mt_intra_op_threads", 2); addProperty("combined_rtf", 0.4)
        }.toString())
        folder.root.resolve("${RootLabProbePolicy.MODE}.json").writeText(trial().apply {
            addProperty("mode", RootLabProbePolicy.MODE)
            addProperty("mt_intra_op_threads", 2); addProperty("combined_rtf", 0.4)
        }.toString())
        folder.root.resolve("${RootLabReplayPolicy.MODE}.json").writeText(trial().apply {
            addProperty("mode", RootLabReplayPolicy.MODE)
            addProperty("mt_intra_op_threads", 2); addProperty("combined_rtf", 0.4)
            addProperty("replay_completed", true); addProperty("classification", "CONSISTENT")
        }.toString())
        assertEquals(ResidentActivationReason.SPEED, gate.issue())
        assertEquals(ResidentActivationReason.SPEED,
            assertThrows(ResidentActivationException::class.java) { gate.enable() }.reason)
        assertFalse(gate.enabled(settings))
        folder.root.resolve("resident-control.json").delete()
        assertEquals(ResidentActivationReason.RESIDENT_CONTROL_MISSING, gate.issue())
    }
}
