package mnstudio.apps.mnstreamx.viewmodel

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import mnstudio.apps.mnstreamx.di.CaptionWorker
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import mnstudio.apps.mnstreamx.ui.state.CaptionUiState
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import javax.inject.Inject
import java.util.Locale

@HiltViewModel
class CaptionViewModel @Inject constructor(private val repository: CaptionRepository,
    @CaptionWorker worker: CoroutineDispatcher, models: CaptionModels, speech: SpeechEngineFactory,
    translators: CaptionTranslatorFactory, private val device: CaptionDevice,
    private val vault: CloudCredentialVault, cloudFactory: CloudCaptionSessionFactory,
    storageCoordinator: CaptionStorageCoordinator = CaptionStorageCoordinator(),
    private val polishRunner: PolishCaptionRunner? = null) : ViewModel() {
    private val state = MutableStateFlow(CaptionUiState())
    val uiState = state.asStateFlow()
    private val pipeline = CaptionPipeline(viewModelScope, worker, models, speech, translators, device, vault, cloudFactory,
        storageCoordinator = storageCoordinator, polishRunner = polishRunner)
    val generated = pipeline.uiState
    private var observe: Job? = null
    private var write: Job? = null
    private var input: CaptionAudioInput? = null
    private var inputKey: String? = null
    private data class ActiveKey(val input: CaptionAudioInput, val media: String, val source: String,
        val target: String, val backend: TranslationBackend, val credentialsRevision: Int)
    private var activeKey: ActiveKey? = null
    private var credentialsRevision = 0
    // DataStore may publish a saved value before save() resumes. Keep the explicit
    // restart as one transaction so that publication cannot consume a one-shot trial twice.
    private var pendingExplicitPolish = false

    init {
        reload()
        val revisionAtStart = credentialsRevision
        viewModelScope.launch {
            val saved = try { vault.read() }
                catch (error: CancellationException) { throw error }
                catch (_: Exception) { null }
            if (revisionAtStart == credentialsRevision) {
                state.value = state.value.copy(cloudConfigured = saved != null,
                    cloudRegion = saved?.region.orEmpty())
            }
        }
    }
    fun saveCloudCredentials(key: String, region: String) {
        if (state.value.cloudSaving) return
        val credential = CloudCredentials(key.trim(), region.trim().lowercase(Locale.ROOT))
        if (!credential.valid()) { state.value = state.value.copy(cloudSaveFailed = true); return }
        state.value = state.value.copy(cloudSaving = true, cloudSaveFailed = false)
        viewModelScope.launch {
            try {
                vault.save(credential)
                credentialsRevision++
                state.value = state.value.copy(cloudSaving = false, cloudSaveFailed = false,
                    cloudConfigured = true, cloudRegion = credential.region)
                reconcile(origin = CaptionStopOrigin.SETTINGS_CHANGE)
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { state.value = state.value.copy(cloudSaving = false, cloudSaveFailed = true) }
        }
    }
    fun deleteCloudCredentials() {
        if (state.value.cloudSaving) return
        state.value = state.value.copy(cloudSaving = true, cloudSaveFailed = false)
        viewModelScope.launch {
            try {
                vault.clear()
                credentialsRevision++
                state.value = state.value.copy(cloudSaving = false, cloudConfigured = false, cloudRegion = "")
                reconcile(origin = CaptionStopOrigin.SETTINGS_CHANGE)
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { state.value = state.value.copy(cloudSaving = false, cloudSaveFailed = true) }
        }
    }
    fun reload() {
        if (observe?.isActive == true) return
        state.value = state.value.copy(readFailed = false)
        observe = viewModelScope.launch {
            try { repository.observe().collect { value ->
                state.value = state.value.copy(settings = value.normalized(), loaded = true, readFailed = false)
                reconcile(origin = CaptionStopOrigin.SETTINGS_CHANGE)
            } } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                pipeline.stop(CaptionStopOrigin.READ_FAILURE); activeKey = null
                state.value = state.value.copy(loaded = false, readFailed = true)
            }
        }
    }
    fun save(value: CaptionSettings) {
        if (!state.value.loaded || state.value.saving || write?.isActive == true) return
        val previous = state.value.settings
        val next = value.normalized()
        val explicitPolish = next.mode == CaptionMode.GENERATED &&
            next.translationBackend == TranslationBackend.OFFLINE_POLISH_VOSK &&
            (previous == next || previous.mode != next.mode || previous.translationBackend != next.translationBackend)
        state.value = state.value.copy(saving = true, saveFailed = false)
        pendingExplicitPolish = explicitPolish
        write = viewModelScope.launch {
            try {
                repository.save(next)
                state.value = state.value.copy(saving = false)
                if (explicitPolish) polishRunner?.arm()
                pendingExplicitPolish = false
                if (explicitPolish && state.value.settings == next) {
                    activeKey = null
                    reconcile(waitForAudio = true, origin = CaptionStopOrigin.EXPLICIT_START)
                }
            }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                pendingExplicitPolish = false
                state.value = state.value.copy(saving = false, saveFailed = true)
                reconcile(origin = CaptionStopOrigin.SETTINGS_CHANGE)
            } finally { pendingExplicitPolish = false }
        }
    }
    fun bind(source: CaptionAudioInput?, key: String?, origin: CaptionStopOrigin = CaptionStopOrigin.INPUT_REBOUND) {
        if (source === input && key == inputKey) return
        input = source; inputKey = key
        reconcile(origin = origin)
    }
    fun retry() {
        if (state.value.settings.translationBackend == TranslationBackend.OFFLINE_POLISH_VOSK) polishRunner?.arm()
        activeKey = null
        reconcile(waitForAudio = true, origin = CaptionStopOrigin.USER_RETRY)
    }
    fun deviceStats(): CaptionDeviceStats? = device.snapshot()
    private fun reconcile(waitForAudio: Boolean = false, origin: CaptionStopOrigin = CaptionStopOrigin.UNKNOWN) {
        if (pendingExplicitPolish) return
        val settings = state.value.settings
        val current = input
        val key = if (state.value.loaded && settings.mode == CaptionMode.GENERATED && current != null && inputKey != null)
            ActiveKey(current, inputKey!!, settings.source, settings.target.tag,
                settings.translationBackend, credentialsRevision) else null
        if (waitForAudio && key == null && state.value.loaded && settings.mode == CaptionMode.GENERATED) {
            activeKey = null
            pipeline.waitForAudio()
            return
        }
        if (key == activeKey) return
        activeKey = key
        if (key == null) pipeline.stop(origin) else pipeline.start(current!!, settings, origin)
    }
    override fun onCleared() { pipeline.stop(CaptionStopOrigin.VIEWMODEL_CLEARED); super.onCleared() }
}