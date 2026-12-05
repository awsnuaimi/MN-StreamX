package mnstudio.apps.mnstreamx.viewmodel

import androidx.lifecycle.ViewModelStore
import androidx.media3.common.Player
import mnstudio.apps.mnstreamx.ui.component.player.CaptionPlaybackGate
import mnstudio.apps.mnstreamx.player.caption.CaptionAudioTap
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class CaptionViewModelTest {
    private val dispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun cleanup() { store.clear(); Dispatchers.resetMain() }
    private class Repository : CaptionRepository {
        val values = MutableStateFlow(CaptionSettings())
        var failRead = false; var failSave = false; var reads = 0
        var beforeReturn: (suspend () -> Unit)? = null
        var publishLater = false
        var saved: CaptionSettings? = null
        override fun observe() = flow {
            reads++; if (failRead) throw IOException("read")
            emitAll(values)
        }
        override suspend fun save(value: CaptionSettings) {
            if (failSave) throw IOException("save")
            saved = value
            if (!publishLater) values.value = value
            beforeReturn?.invoke()
        }
    }
    private class Input : CaptionAudioInput {
        override val positionUs = 0L
        var closed = false
        override fun open() = CaptionFeed(Channel<AudioWindow>(1)) { closed = true }
    }
    private var modelsRead = 0
    private var enginesClosed = 0
    private val models = object : CaptionModels {
        override suspend fun prepare(progress: (Int) -> Unit): File { modelsRead++; return File("verified") }
    }
    private fun model(repository: Repository, runner: PolishCaptionRunner? = null): CaptionViewModel {
        val speech = SpeechEngineFactory { object : SpeechEngine {
            override suspend fun transcribe(samples: FloatArray, language: String) = SpeechText("en", "hello", 0, 1000)
            override fun cancel() = Unit
            override fun close() { enginesClosed++ }
        } }
        val text = CaptionTranslatorFactory { object : CaptionTranslator {
            override suspend fun prepare(target: String, progress: (Int) -> Unit) = Unit
            override suspend fun translate(text: String) = text
            override fun cancel() = Unit
            override fun close() = Unit
        } }
        return CaptionViewModel(repository, dispatcher, models, speech, text, CaptionDevice { true },
            object : CloudCredentialVault {
                override suspend fun read(): CloudCredentials? = null
                override suspend fun save(value: CloudCredentials) = Unit
                override suspend fun clear() = Unit
            }, CloudCaptionSessionFactory { _, _, _ -> error("unused in offline tests") }, polishRunner = runner)
            .also { store.put("captions", it) }
    }
    @Test fun fortySecondChannelStartupKeepsTheExplicitActivationUntilReadyThenRebufferingKeepsTheWorker() = runTest(dispatcher) {
        val repository = Repository().apply { values.value = CaptionSettings(mode = CaptionMode.GENERATED,
            translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK) }
        val activation = PolishCaptionActivation(); var starts = 0; var cancellations = 0
        val runner = object : PolishCaptionRunner {
            override fun arm() = activation.arm()
            override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings,
                publish: (CaptionPipelineState) -> Unit) {
                if (activation.request() == null) return
                starts++
                try { awaitCancellation() } finally { cancellations++ }
            }
        }
        val vm = model(repository, runner); val gate = CaptionPlaybackGate(); val input = Input()
        fun bind(state: Int) {
            val stop = gate.stopReason(true, true, true, true, state, "same:attempt", "same")
            vm.bind(if (stop == null) input else null, if (stop == null) "same:attempt:0:0" else null,
                stop ?: CaptionStopOrigin.INPUT_REBOUND)
        }
        runCurrent(); bind(Player.STATE_BUFFERING)
        vm.save(repository.values.value); runCurrent()
        repeat(40) { advanceTimeBy(1000); bind(Player.STATE_BUFFERING); runCurrent() }
        assertEquals(CaptionStatus.WAITING_AUDIO, vm.generated.value.progress.status)
        assertEquals(0, starts)
        bind(Player.STATE_READY); runCurrent(); assertEquals(1, starts)
        repeat(5) { bind(Player.STATE_BUFFERING); advanceTimeBy(1000); runCurrent() }
        assertEquals(1, starts); assertEquals(0, cancellations)
        vm.bind(null, null, CaptionStopOrigin.PLAYER_PAUSED); runCurrent()
        assertEquals(1, cancellations)
    }
    @Test fun playbackStopAndInputReplacementReachTheActualPolishWorkerAsDistinctCauses() = runTest(dispatcher) {
        val repository = Repository().apply { values.value = CaptionSettings(mode = CaptionMode.GENERATED,
            translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK) }
        val causes = mutableListOf<CaptionStopOrigin>()
        val runner = object : PolishCaptionRunner {
            override fun arm() = true
            override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings,
                publish: (CaptionPipelineState) -> Unit) {
                try { awaitCancellation() }
                catch (error: CancellationException) { causes += CaptionStopOrigin.from(error); throw error }
            }
        }
        val vm = model(repository, runner); vm.bind(Input(), "same-media"); runCurrent()
        vm.bind(Input(), "same-media", CaptionStopOrigin.INPUT_REBOUND); runCurrent()
        vm.bind(null, null, CaptionStopOrigin.PLAYER_PAUSED); runCurrent()
        assertEquals(listOf(CaptionStopOrigin.INPUT_REBOUND, CaptionStopOrigin.PLAYER_PAUSED), causes)
    }
    @Test fun publishingSavedPolishSettingsBeforeSaveReturnsCannotStartAndCancelAOneShotTrial() = runTest(dispatcher) {
        val repository = Repository()
        val saved = CompletableDeferred<Unit>(); val finish = CompletableDeferred<Unit>()
        repository.beforeReturn = { saved.complete(Unit); finish.await() }
        var starts = 0
        val runner = object : PolishCaptionRunner {
            override fun arm() = true
            override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings,
                publish: (CaptionPipelineState) -> Unit) { starts++; awaitCancellation() }
        }
        val vm = model(repository, runner); vm.bind(Input(), "same-channel"); runCurrent()
        vm.save(CaptionSettings(mode = CaptionMode.GENERATED, translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
        saved.await(); runCurrent()
        assertEquals("no worker may consume activation before the explicit restart commits", 0, starts)
        // Renderer rebinding must respect the same transaction barrier.
        vm.bind(Input(), "same-channel"); runCurrent(); assertEquals(0, starts)
        finish.complete(Unit); runCurrent(); assertEquals(1, starts)
    }
    @Test fun publicationAfterSaveReturnsStillStartsExactlyOneRequestedPolishSession() = runTest(dispatcher) {
        val repository = Repository().apply { publishLater = true }
        var starts = 0; var arms = 0
        val runner = object : PolishCaptionRunner {
            override fun arm(): Boolean { arms++; return true }
            override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings,
                publish: (CaptionPipelineState) -> Unit) { starts++; awaitCancellation() }
        }
        val vm = model(repository, runner); vm.bind(Input(), "same-channel"); runCurrent()
        vm.save(CaptionSettings(mode = CaptionMode.GENERATED, translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
        runCurrent(); assertEquals(0, starts); assertEquals(1, arms)
        repository.values.value = checkNotNull(repository.saved); runCurrent(); assertEquals(1, starts)
    }
    @Test fun fixedPolishInitializationSurvivesFirstTrackMetadataAndEmptyRendererFlushes() = runTest(dispatcher) {
        val repository = Repository().apply { values.value = CaptionSettings(mode = CaptionMode.GENERATED,
            translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK) }
        var starts = 0; var cancelled = 0
        val runner = object : PolishCaptionRunner {
            override fun arm() = true
            override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings,
                publish: (CaptionPipelineState) -> Unit) {
                starts++; publish(CaptionPipelineState(CaptionProgress(CaptionStatus.LOADING)))
                try { awaitCancellation() } finally { cancelled++ }
            }
        }
        val vm = model(repository, runner); val tap = CaptionAudioTap(); runCurrent()
        // Same player/media throughout. This reproduces the binding's existing PCM-epoch contract.
        backgroundScope.launch { tap.epoch.collect { vm.bind(tap, "same-media:$it") } }
        runCurrent(); assertEquals(1, starts)
        tap.sourceLanguage("pl"); runCurrent()
        repeat(3) { tap.discontinuity() }; runCurrent()
        assertEquals(1, starts); assertEquals(0, cancelled)
        assertEquals(CaptionStatus.LOADING, vm.generated.value.progress.status)
    }
    @Test fun aDiscontinuityAfterDeliveredAudioStillInvalidatesOldInference() = runTest(dispatcher) {
        val repository = Repository().apply { values.value = CaptionSettings(mode = CaptionMode.GENERATED,
            translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK) }
        var starts = 0; var cancelled = 0
        val runner = object : PolishCaptionRunner {
            override fun arm() = true
            override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings,
                publish: (CaptionPipelineState) -> Unit) {
                starts++
                try { awaitCancellation() } finally { cancelled++ }
            }
        }
        val vm = model(repository, runner); val tap = CaptionAudioTap(); runCurrent()
        backgroundScope.launch { tap.epoch.collect { vm.bind(tap, "same-media:$it") } }
        runCurrent()
        tap.limitWindow(2000)
        val feed = tap.openBuffered()
        tap.accept(java.nio.ByteBuffer.allocate(64000), 0, PcmFormat(16000, 1, 2))
        tap.discontinuity(); runCurrent()
        assertEquals(2, starts); assertEquals(1, cancelled)
        feed.close()
    }
    @Test fun restoringPolishSettingsWaitsForAnExplicitUserAction() = runTest(dispatcher) {
        val repository = Repository().apply {
            values.value = CaptionSettings(mode = CaptionMode.GENERATED, source = "pl",
                translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)
        }
        var armed = false
        val runner = object : PolishCaptionRunner {
            override fun arm(): Boolean { val changed = !armed; armed = true; return changed }
            override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings,
                publish: (CaptionPipelineState) -> Unit) {
                publish(CaptionPipelineState(CaptionProgress(if (armed) CaptionStatus.LISTENING else CaptionStatus.POLISH_PAUSED)))
            }
        }
        val vm = model(repository, runner)
        vm.bind(Input(), "channel")
        runCurrent()
        assertEquals(CaptionStatus.POLISH_PAUSED, vm.generated.value.progress.status)
        vm.save(repository.values.value.copy(shaded = false))
        runCurrent()
        assertFalse(armed)
        vm.retry()
        runCurrent()
        assertTrue(armed)
        assertEquals(CaptionStatus.LISTENING, vm.generated.value.progress.status)
        assertEquals(0, modelsRead)
    }

    @Test fun selectingTheSavedPolishBackendRestartsAnAlreadyArmedRunner() = runTest(dispatcher) {
        val repository = Repository().apply {
            values.value = CaptionSettings(mode = CaptionMode.GENERATED, source = "pl",
                translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)
        }
        var starts = 0
        var armed = false
        val runner = object : PolishCaptionRunner {
            override fun arm(): Boolean { armed = true; return false }
            override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings,
                publish: (CaptionPipelineState) -> Unit) {
                starts++
                publish(CaptionPipelineState(CaptionProgress(if (armed) CaptionStatus.LISTENING else CaptionStatus.POLISH_PAUSED)))
            }
        }
        val vm = model(repository, runner)
        vm.bind(Input(), "channel")
        runCurrent()
        assertEquals(1, starts)
        vm.save(repository.values.value)
        runCurrent()
        assertEquals(2, starts)
        assertEquals(CaptionStatus.LISTENING, vm.generated.value.progress.status)
        assertEquals(0, modelsRead)
    }

    @Test fun retryFromHomeWaitsForChannelAudioThenStartsTheRequestedSession() = runTest(dispatcher) {
        val repository = Repository().apply {
            values.value = CaptionSettings(mode = CaptionMode.GENERATED, source = "pl",
                translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)
        }
        var armed = false
        var starts = 0
        val runner = object : PolishCaptionRunner {
            override fun arm(): Boolean { armed = true; return true }
            override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings,
                publish: (CaptionPipelineState) -> Unit) {
                starts++
                publish(CaptionPipelineState(CaptionProgress(if (armed) CaptionStatus.LISTENING else CaptionStatus.POLISH_PAUSED)))
            }
        }
        val vm = model(repository, runner)
        runCurrent()
        vm.retry()
        runCurrent()
        assertEquals(CaptionStatus.WAITING_AUDIO, vm.generated.value.progress.status)
        assertEquals(0, starts)
        vm.bind(Input(), "channel")
        runCurrent()
        assertEquals(CaptionStatus.LISTENING, vm.generated.value.progress.status)
        assertEquals(1, starts)
        assertEquals(0, modelsRead)
    }

    @Test fun disabledAndEmbeddedModesNeverLoadModels() = runTest(dispatcher) {
        val repository = Repository(); val model = model(repository)
        model.bind(Input(), "channel"); runCurrent(); assertEquals(0, modelsRead)
        model.save(CaptionSettings(mode = CaptionMode.EMBEDDED)); runCurrent(); assertEquals(0, modelsRead)
        assertTrue(model.uiState.value.loaded)
    }
    @Test fun styleEditsKeepTheRunningEngineButTargetChangesRestartIt() = runTest(dispatcher) {
        val repository = Repository().apply { values.value = CaptionSettings(mode = CaptionMode.GENERATED) }
        val model = model(repository); model.bind(Input(), "channel"); runCurrent(); assertEquals(1, modelsRead)
        model.save(repository.values.value.copy(shaded = false, textSize = CaptionTextSize.LARGE)); runCurrent()
        assertEquals(1, modelsRead); assertEquals(0, enginesClosed)
        model.save(repository.values.value.copy(target = CaptionLanguage.GERMAN)); runCurrent()
        assertEquals(2, modelsRead); assertEquals(1, enginesClosed)
        model.bind(null, null); runCurrent(); assertEquals(2, enginesClosed)
    }
    @Test fun readFailureDoesNotActivateInferenceAndExplicitRetryRecovers() = runTest(dispatcher) {
        val repository = Repository().apply { failRead = true; values.value = CaptionSettings(mode = CaptionMode.GENERATED) }
        val model = model(repository); model.bind(Input(), "channel"); runCurrent()
        assertTrue(model.uiState.value.readFailed); assertEquals(0, modelsRead)
        advanceTimeBy(3000); runCurrent(); assertEquals(1, repository.reads)
        repository.failRead = false; model.reload(); runCurrent()
        assertTrue(model.uiState.value.loaded); assertEquals(1, modelsRead)
        model.bind(null, null); runCurrent()
    }
    @Test fun choosingCloudStopsLocalInferenceWithoutLoadingAnotherModel() = runTest(dispatcher) {
        val repository = Repository().apply { values.value = CaptionSettings(mode = CaptionMode.GENERATED) }
        val model = model(repository)
        model.bind(Input(), "channel"); runCurrent()
        assertEquals(1, modelsRead)
        model.save(repository.values.value.copy(translationBackend = TranslationBackend.CLOUD)); runCurrent()
        assertEquals(1, modelsRead)
        assertEquals(1, enginesClosed)
        assertEquals(CaptionStatus.CLOUD_SETUP_REQUIRED, model.generated.value.progress.status)
        model.bind(null, null); runCurrent()
    }
    @Test fun failedSaveKeepsTheActualSettingAndClearingReleasesInference() = runTest(dispatcher) {
        val repository = Repository().apply { failSave = true }
        val model = model(repository); model.bind(Input(), "channel"); runCurrent()
        model.save(CaptionSettings(mode = CaptionMode.GENERATED)); runCurrent()
        assertTrue(model.uiState.value.saveFailed); assertEquals(CaptionMode.OFF, model.uiState.value.settings.mode)
        assertEquals(0, modelsRead)
        repository.failSave = false; model.save(CaptionSettings(mode = CaptionMode.GENERATED)); runCurrent()
        store.clear(); runCurrent(); assertEquals(1, enginesClosed)
    }
}