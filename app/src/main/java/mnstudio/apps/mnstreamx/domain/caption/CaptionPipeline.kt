package mnstudio.apps.mnstreamx.domain.caption

import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeoutException

class CaptionPipelineState(val progress: CaptionProgress = CaptionProgress(), val cue: CaptionCue? = null,
    val processingMillis: Long? = null, val timing: CaptionTiming? = null,
    val cueSequence: List<CaptionCue> = emptyList()) : java.io.Serializable

/** Serial inference, bounded waiting audio and latency, and generation-checked publication. */
class CaptionPipeline(private val scope: CoroutineScope, private val worker: CoroutineDispatcher,
    private val models: CaptionModels, private val speech: SpeechEngineFactory,
    private val translators: CaptionTranslatorFactory, private val device: CaptionDevice,
    private val cloudVault: CloudCredentialVault? = null,
    private val cloudFactory: CloudCaptionSessionFactory? = null,
    private val now: () -> Long = { System.nanoTime() / 1000000 },
    private val storageCoordinator: CaptionStorageCoordinator? = null,
    private val polishRunner: PolishCaptionRunner? = null,
    private val continuousRunner: ContinuousCaptionRunner? = null) {
    private val state = MutableStateFlow(CaptionPipelineState())
    val uiState = state.asStateFlow()
    @Volatile private var generation = 0L
    private var job: Job? = null
    private val inferenceLock = Mutex()
    @Volatile private var engine: SpeechEngine? = null
    @Volatile private var translator: CaptionTranslator? = null
    @Volatile private var cloudSession: CloudCaptionSession? = null

    fun start(input: CaptionAudioInput, settings: CaptionSettings,
        origin: CaptionStopOrigin = CaptionStopOrigin.NEW_REQUEST): Job {
        stop(origin)
        val token = generation
        fun status(value: CaptionStatus, percent: Int? = null) {
            if (generation == token) state.value = CaptionPipelineState(CaptionProgress(value, percent))
        }
        fun clearRecoveryOnSilence() {
            val current = state.value
            if (generation == token &&
                current.progress.status in setOf(CaptionStatus.ADAPTING, CaptionStatus.TRANSLATION_DELAYED)) {
                state.value = CaptionPipelineState(CaptionProgress(CaptionStatus.LISTENING),
                    current.cue, current.processingMillis, current.timing)
            }
        }
        fun ramAllowed(stage: String, release: (() -> Unit)? = null): Boolean {
            var check = device.assess(stage)
            if (!check.allowed && release != null) { release(); check = device.assess(stage) }
            if (!check.allowed && generation == token) state.value = CaptionPipelineState(CaptionMemoryPressure.progress(check, CaptionMemoryOrigin.WORKING_SET))
            return check.allowed
        }
        val backend = settings.translationBackend
        var source = when {
            backend == TranslationBackend.OFFLINE_POLISH_VOSK -> "pl"
            settings.source == "auto" -> CaptionLanguage.fromTag(input.languageHint)?.tag ?: "auto"
            else -> CaptionLanguage.fromTag(settings.source)?.tag ?: "auto"
        }
        val textTarget = settings.target.tag
        status(CaptionStatus.PREPARING)
        val running = scope.launch {
            val remote = polishRunner
            if (backend == TranslationBackend.OFFLINE_POLISH_VOSK && remote != null) {
                withContext(worker) {
                    inferenceLock.withLock {
                        remote.run(input, settings) { next ->
                            if (generation == token) state.value = next
                        }
                    }
                }
                return@launch
            }
            val admitted = storageCoordinator?.awaitSession() ?: true
            if (!admitted) { status(CaptionStatus.UNAVAILABLE); return@launch }
            try {
                if (settings.translationBackend == TranslationBackend.CLOUD) {
                    val vault = cloudVault
                    val factory = cloudFactory
                    if (vault == null || factory == null) {
                        status(CaptionStatus.CLOUD_SETUP_REQUIRED)
                    } else {
                        withContext(worker) { inferenceLock.withLock {
                            CloudCaptionRunner(vault, factory, now).run(input, settings,
                                { generation == token }, { value -> if (generation == token) state.value = value },
                                { cloudSession = it })
                        } }
                    }
                    return@launch
                }
                withContext(worker) { inferenceLock.withLock {
                    if (!device.supported()) { status(CaptionStatus.UNAVAILABLE); return@withLock }
                    val continuous = continuousRunner
                    if ((input as? ResidentValidationHandoff)?.allowResidentTrial != false && continuous?.enabled(settings) == true) {
                        continuous.run(input) { next -> if (generation == token) state.value = next }
                        return@withLock
                    }
                    if (backend == TranslationBackend.OFFLINE_POLISH_VOSK &&
                        !ramAllowed(models.memoryStage(source, backend))) return@withLock
                    status(CaptionStatus.DOWNLOADING, 0)
                    val model = models.prepare(source, backend) { status(CaptionStatus.DOWNLOADING, it) }
                    currentCoroutineContext().ensureActive()
                    val text = translators.create()
                    translator = text
                    try {
                        text.prepareRoute(source, textTarget) { status(CaptionStatus.DOWNLOADING, it) }
                        var preparedSource = source
                        currentCoroutineContext().ensureActive()
                        if (!ramAllowed(models.memoryStage(source, backend))) return@withLock
                        status(CaptionStatus.LOADING)
                        var voice = speech.open(model)
                        var voiceClosed = false
                        engine = voice
                        try {
                            currentCoroutineContext().ensureActive()
                            val initialWindow = CaptionWorkingSetPolicy.initialWindow(device.snapshot(), backend)
                            val recovery = if (backend == TranslationBackend.OFFLINE_POLISH_VOSK)
                                CaptionWindowRecovery(initialWindow, minimumWindowMillis = CaptionWindowRecovery.MIN_CAPTURE_MILLIS,
                                    keepListeningOnDeadline = true)
                            else CaptionWindowRecovery(initialWindow)
                            val translationContinuity = CaptionTranslationContinuity(now)
                            val polish = backend == TranslationBackend.OFFLINE_POLISH_VOSK
                            val translationCache = if (polish) CaptionTranslationCache() else null
                            input.limitWindow(recovery.windowMillis)
                            val audioFeed = if (polish) input.openBuffered() else input.open()
                            audioFeed.use { feed ->
                                if (polish && text.supportsWindowBatching) {
                                    DirectSpeechScheduler(now).run(feed.windows, input, voice, text, device,
                                        active = { generation == token }, publish = { next ->
                                            if (generation == token) state.value = next
                                        })
                                    return@use
                                }
                                var throughput = CaptionThroughput()
                                // On serial Polish translation routes, a queued batch pays the
                                // cold model handoff once rather than once per short window.
                                val batcher = if (polish && source != textTarget &&
                                    (text.requiresSerialHandoff || !CaptionWorkingSetPolicy.retain(device.snapshot()))) PolishAudioBatcher(feed.windows) else null
                                status(CaptionStatus.LISTENING)
                                while (true) {
                                    // Polish keeps queued speech during recovery instead of consuming it
                                    // only to discard it. The bounded FIFO still limits backlog.
                                    if (polish) delay(translationContinuity.remainingDelayMillis())
                                    val window = withTimeoutOrNull(12000) {
                                        if (batcher != null) batcher.next { input.positionUs }
                                        else feed.windows.receiveCatching().getOrNull()
                                    }
                                    if (window == null) { status(CaptionStatus.UNAVAILABLE); break }
                                    currentCoroutineContext().ensureActive()
                                    if (window.samples.isEmpty()) {
                                        clearRecoveryOnSilence()
                                        continue
                                    }
                                    // A smaller future capture window must not invalidate previously queued PCM.
                                    val oversized = if (polish) window.samples.size > 80_000 else !recovery.accepts(window)
                                    if (window.samples.size < 16000 || oversized ||
                                        CaptionPresentation.tooOld(window, input.positionUs, CaptionPresentation.MAX_WINDOW_LAG_MS)) {
                                        if (window.samples.size >= 16000) CaptionDiagnosticJournal.record(
                                            "CAPTION_SKIP", 0, "reason=stale_or_oversize")
                                        continue
                                    }
                                    if (!polish && source != textTarget && !translationContinuity.shouldTranslate()) {
                                        CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=translation_cooldown")
                                        continue
                                    }
                                    // A parked speech engine needs a fresh compute state. Do not let a
                                    // retained Marian decoder overlap that allocation on low-memory TVs.
                                    val retain = !text.requiresSerialHandoff && CaptionWorkingSetPolicy.retain(device.snapshot())
                                    if (!retain) text.releaseWorkingMemory()
                                    if (!ramAllowed(voice.memoryStage, text::releaseWorkingMemory)) break
                                    val started = now()
                                    val result = try {
                                        voice.transcribe(window.samples, source, false)
                                    } catch (error: CaptionDeadlineException) {
                                        currentCoroutineContext().ensureActive()
                                        if (token != generation) break
                                        if (error.stage != CaptionStage.SPEECH || !recovery.retry()) throw error
                                        // The aborted decoder state may be incomplete. Keep only its model
                                        // weights and request shorter *future* windows, never retry old audio.
                                        voice.recoverAfterDeadline()
                                        input.limitWindow(recovery.windowMillis)
                                        throughput = CaptionThroughput()
                                        if (generation == token) state.value = CaptionPipelineState(CaptionProgress(
                                            CaptionStatus.ADAPTING, stage = error.stage,
                                            elapsedMillis = error.elapsedMillis, budgetMillis = error.budgetMillis))
                                        // After repeated Vosk deadlines, yield with the model
                                        // released while the bounded input keeps fresh audio.
                                        delay(recovery.retryDelayMillis)
                                        continue
                                    }
                                    currentCoroutineContext().ensureActive()
                                    val speechEnded = now()
                                    if (backend == TranslationBackend.OFFLINE_POLISH_VOSK &&
                                        speechEnded - started > window.durationMillis * 2 && recovery.adaptThroughput()) {
                                        input.limitWindow(recovery.windowMillis)
                                        CaptionDiagnosticJournal.record("CAPTION_WINDOW", speechEnded - started,
                                            "reason=speech_cost,millis=${recovery.windowMillis}")
                                    }
                                    if (!result.languageOnly && !CaptionTextQuality.usable(result.text)) {
                                        CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=speech_empty")
                                        clearRecoveryOnSilence()
                                        continue
                                    }
                                    val detected = CaptionLanguage.fromTag(result.language)?.tag
                                    if (detected == null) {
                                        CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=unsupported_language")
                                        status(CaptionStatus.UNSUPPORTED_LANGUAGE); continue
                                    }
                                    if (source == "auto") {
                                        source = detected
                                        if (source != "pl") {
                                            if (engine === voice) engine = null
                                            voice.close(); voiceClosed = true
                                            status(CaptionStatus.DOWNLOADING, 0)
                                            val selected = models.prepare(source) { status(CaptionStatus.DOWNLOADING, it) }
                                            text.prepareRoute(source, textTarget) { status(CaptionStatus.DOWNLOADING, it) }
                                            preparedSource = source
                                            currentCoroutineContext().ensureActive()
                                            if (!ramAllowed(models.memoryStage(source))) break
                                            voice = speech.open(selected); voiceClosed = false; engine = voice
                                            currentCoroutineContext().ensureActive()
                                            throughput = CaptionThroughput()
                                            status(CaptionStatus.LISTENING)
                                            continue
                                        }
                                    }
                                    // Language detection returns metadata only; never translate or publish it.
                                    if (result.languageOnly) {
                                        if (preparedSource != source) {
                                            text.prepareRoute(source, textTarget) { status(CaptionStatus.DOWNLOADING, it) }
                                            preparedSource = source
                                        }
                                        throughput = CaptionThroughput()
                                        status(CaptionStatus.LISTENING)
                                        continue
                                    }
                                    val needsText = detected != textTarget && result.text.isNotBlank()
                                    val cached = if (needsText && detected == "pl") translationCache?.get(result.text) else null
                                    if (needsText && cached == null && !retain) voice.releaseWorkingMemory()
                                    val translationStarted = now()
                                    var delayed = false
                                    val translated = when {
                                        result.text.isBlank() -> ""
                                        detected == textTarget -> result.text
                                        cached != null -> cached
                                        else -> try {
                                            if (preparedSource != detected) {
                                                text.prepareRoute(detected, textTarget) { status(CaptionStatus.DOWNLOADING, it) }
                                                preparedSource = detected
                                            }
                                            text.translate(result.text).also { value ->
                                                if (detected == "pl") translationCache?.remember(result.text, value)
                                            }
                                        } catch (error: CaptionDeadlineException) {
                                            currentCoroutineContext().ensureActive()
                                            if (token != generation) break
                                            if (error.stage != CaptionStage.TRANSLATION) throw error
                                            // One slow Marian request must not kill the live feed.
                                            // Keep the requested language strict: intermediate English
                                            // must never become the subtitle after a missed deadline.
                                            translationContinuity.deadline()
                                            if (recovery.adaptThroughput()) input.limitWindow(recovery.windowMillis)
                                            text.releaseWorkingMemory()
                                            delayed = true
                                            ""
                                        }
                                    }
                                    currentCoroutineContext().ensureActive()
                                    val finished = now()
                                    if (batcher != null && needsText && cached == null) {
                                        batcher.observeCost(finished - started)
                                        CaptionDiagnosticJournal.record("CAPTION_LATENCY",
                                            (finished - started).coerceAtLeast(0),
                                            "audio_ms=${window.durationMillis},speech_ms=${(speechEnded - started).coerceAtLeast(0)},text_ms=${(finished - translationStarted).coerceAtLeast(0)}")
                                    }
                                    CaptionDiagnosticJournal.record("CAPTION_TRANSLATE",
                                        (finished - translationStarted).coerceAtLeast(0),
                                        "required=$needsText,delayed=$delayed")
                                    if (needsText && !delayed && result.text.isNotBlank()) {
                                        translationContinuity.success()
                                    }
                                    val timing = CaptionTiming(window.durationMillis, (speechEnded - started).coerceAtLeast(0),
                                        (finished - translationStarted).coerceAtLeast(0),
                                        (translationStarted - speechEnded).coerceAtLeast(0), (finished - started).coerceAtLeast(0))
                                    if (token != generation) break
                                    if (delayed) {
                                        throughput = CaptionThroughput()
                                        state.value = CaptionPipelineState(CaptionProgress(CaptionStatus.TRANSLATION_DELAYED), timing = timing)
                                        continue
                                    }
                                    val stopped = throughput.assess(window,
                                        if (needsText) timing.speechMillis else timing.totalMillis,
                                        if (needsText) Long.MIN_VALUE else input.positionUs)
                                    if (stopped != null) {
                                        CaptionDiagnosticJournal.record("CAPTION_SLOW", stopped.elapsedMillis ?: 0L,
                                            "stage=${stopped.stage},budget_ms=${stopped.budgetMillis}")
                                        if (recovery.adaptThroughput()) {
                                            input.limitWindow(recovery.windowMillis)
                                            throughput = CaptionThroughput()
                                        }
                                        // Never publish truly stale dialogue. A slow but still
                                        // bounded result, however, is preferable to a blank screen.
                                        if (stopped.stage == CaptionStage.LAG) {
                                            CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=lag")
                                            state.value = CaptionPipelineState(stopped.copy(status = CaptionStatus.ADAPTING),
                                                timing = timing)
                                            continue
                                        }
                                    }
                                    if (!CaptionTextQuality.usable(translated)) {
                                        CaptionDiagnosticJournal.record("CAPTION_SKIP", 0, "reason=translated_empty")
                                        continue
                                    }
                                    if (CaptionPresentation.tooOld(window, input.positionUs, CaptionPresentation.MAX_WINDOW_LAG_MS)) {
                                        CaptionDiagnosticJournal.record("CAPTION_SKIP", (finished - started).coerceAtLeast(0),
                                            "reason=stale_after_decode")
                                        continue
                                    }
                                    recovery.succeeded()
                                    val begin = window.startUs + result.startMillis.coerceIn(0, window.durationMillis) * 1000
                                    val end = window.startUs + result.endMillis.coerceIn(0, window.durationMillis) * 1000
                                    CaptionDiagnosticJournal.record("CAPTION_CUE", timing.totalMillis,
                                        "chars=${translated.length},lang=$detected")
                                    state.value = CaptionPipelineState(
                                        CaptionProgress(CaptionStatus.LISTENING),
                                        CaptionCue(translated.trim().take(2000), begin, maxOf(begin, end), now()),
                                        timing.totalMillis, timing)
                                }
                            }
                        } finally {
                            if (engine === voice) engine = null
                            if (!voiceClosed) { voice.cancel(); voice.close() }
                        }
                    } finally {
                        if (translator === text) translator = null
                        text.cancel(); text.close()
                    }
                } }
            } catch (error: CancellationException) { throw error }
            catch (error: CaptionStorageException) {
                if (generation == token) state.value = CaptionPipelineState(CaptionProgress(CaptionStatus.LOW_STORAGE,
                    availableMb = error.availableBytes.coerceAtLeast(0) / CaptionResourcePolicy.MIB,
                    requiredMb = CaptionResourcePolicy.ceilingMb(error.requiredBytes)))
            }
            catch (error: CaptionAudioWaitException) {
                CaptionDiagnosticJournal.record("RESIDENT_AUDIO_WAIT", error.waitMillis, "wait_ms=${error.waitMillis}")
                if (generation == token) state.value = CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_STOPPED,
                    workerFailure = CaptionWorkerFailure.AUDIO_ENDED))
            }
            catch (error: CaptionDeadlineException) {
                CaptionDiagnosticJournal.record("CAPTION_FAILURE", error.elapsedMillis,
                    "stage=${error.stage},type=deadline")
                if (generation == token) state.value = CaptionPipelineState(CaptionProgress(CaptionStatus.SLOW_DEVICE,
                    stage = error.stage, elapsedMillis = error.elapsedMillis, budgetMillis = error.budgetMillis))
            }
            catch (_: TimeoutException) {
                CaptionDiagnosticJournal.record("CAPTION_FAILURE", 0, "type=timeout")
                status(CaptionStatus.SLOW_DEVICE)
            }
            catch (error: CaptionMemoryException) {
                CaptionDiagnosticJournal.record("CAPTION_FAILURE", 0, "type=memory")
                if (generation == token) state.value = CaptionPipelineState(CaptionMemoryPressure.progress(error.check, CaptionMemoryOrigin.WORKING_SET))
            }
            catch (_: OutOfMemoryError) {
                CaptionDiagnosticJournal.record("CAPTION_FAILURE", 0, "type=oom")
                if (generation == token) state.value = CaptionPipelineState(CaptionProgress(CaptionStatus.LOW_MEMORY,
                    memoryOrigin = CaptionMemoryOrigin.ALLOCATION))
            }
            catch (_: LinkageError) {
                CaptionDiagnosticJournal.record("CAPTION_FAILURE", 0, "type=native_link")
                status(CaptionStatus.UNAVAILABLE)
            }
            catch (error: Exception) {
                CaptionDiagnosticJournal.record("CAPTION_FAILURE", 0,
                    "type=${error.javaClass.simpleName.take(32)}")
                status(if (settings.translationBackend == TranslationBackend.CLOUD) CaptionStatus.CLOUD_ERROR
                    else CaptionStatus.FAILED)
            } finally { storageCoordinator?.endSession() }
        }
        job = running
        return running
    }
    fun waitForAudio() {
        stop(CaptionStopOrigin.WAITING_AUDIO)
        state.value = CaptionPipelineState(CaptionProgress(CaptionStatus.WAITING_AUDIO))
    }

    /** Cancellation never waits for native work on the player thread. */
    fun stop(origin: CaptionStopOrigin = CaptionStopOrigin.UNKNOWN) {
        generation++
        job?.cancel(CaptionStopped(origin)); job = null
        engine?.cancel(); translator?.cancel(); cloudSession?.cancel()
        state.value = CaptionPipelineState()
    }
}
