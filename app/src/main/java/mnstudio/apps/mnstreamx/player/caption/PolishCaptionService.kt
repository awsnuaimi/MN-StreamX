package mnstudio.apps.mnstreamx.player.caption

import android.app.Service
import android.content.Intent
import android.os.*
import dagger.hilt.android.AndroidEntryPoint
import mnstudio.apps.mnstreamx.data.caption.CaptionNativeCheckpoint
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLiveTranslator
import mnstudio.apps.mnstreamx.data.caption.root.ResidentLiveRunner
import kotlinx.coroutines.*
import mnstudio.apps.mnstreamx.di.CaptionWorker
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import javax.inject.Inject

@AndroidEntryPoint
class PolishCaptionService : Service() {
    @Inject @CaptionWorker lateinit var worker: CoroutineDispatcher
    @Inject lateinit var models: CaptionModels
    @Inject lateinit var speech: SpeechEngineFactory
    @Inject lateinit var translators: CaptionTranslatorFactory
    @Inject lateinit var device: CaptionDevice
    @Inject lateinit var storage: CaptionStorageCoordinator
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val main = Handler(Looper.getMainLooper())
    private val endpoint = Messenger(Handler(Looper.getMainLooper(), ::receive))
    private val pipeline by lazy {
        CaptionPipeline(scope, worker, models, speech,
            CaptionTranslatorFactory { DirectLiveTranslator(this, translators.create()) },
            device, storageCoordinator = storage, continuousRunner = ResidentLiveRunner(this))
    }
    private var active: Session? = null

    private inner class Session(val id: Int, val client: Messenger, direct: Boolean,
        override val allowResidentTrial: Boolean,
        override val validationArmMs: Long?) : CaptionAudioInput, ResidentValidationHandoff {
        @Volatile private var serialAfterValidation = false
        override fun requestSerialAfterValidation() { serialAfterValidation = true }
        fun shouldReturnToSerial() = serialAfterValidation
        private var totalDropped = 0L
        val accounting = CaptionAudioAccounting()
        @Volatile private var continuousPcm = false
        val frames by lazy {
            when {
                continuousPcm -> CaptionAudioBuffer.continuousService(accounting::undelivered)
                direct -> CaptionAudioBuffer.direct(accounting::undelivered)
                else -> CaptionAudioBuffer.polish(accounting::undelivered)
            }
        }
        val death = IBinder.DeathRecipient { main.post { if (active === this) stopSession(origin = CaptionStopOrigin.BINDER_DIED) } }
        var observer: Job? = null
        var memoryStop: CaptionProgress? = null
        private var lastPerformanceAt = Long.MIN_VALUE
        @Volatile override var positionUs: Long = Long.MIN_VALUE
        override fun limitWindow(millis: Int) = reply(PolishCaptionWire.LIMIT,
            Bundle().apply { putInt("millis", millis) })
        override fun open(): CaptionFeed = feed(continuous = false)
        override fun openContinuous(): CaptionFeed = feed(continuous = true)
        private fun feed(continuous: Boolean): CaptionFeed {
            // Choose the bounded queue before READY lets the client send its first PCM packet.
            continuousPcm = continuous
            val channel = frames
            reply(PolishCaptionWire.READY, Bundle().apply { putBoolean("continuousPcm", continuous) })
            return CaptionFeed(channel) { channel.close() }
        }
        fun receive(pcm: ShortArray, startUs: Long) {
            fun offer(window: AudioWindow) {
                accounting.receive(window)
                if (frames.trySend(window).isFailure) accounting.sendFailed(window)
            }
            if (continuousPcm) ContinuousCaptionPcm.receive(pcm, startUs, ::offer)
            else offer(AudioWindow(FloatArray(pcm.size) { pcm[it] / 32768f }, startUs))
        }
        fun flushAudioDrops() {
            val (snapshot, discard) = synchronized(accounting) { accounting.snapshot() to accounting.discardSnapshot() }
            val count = snapshot.dropped - totalDropped
            if (count > 0) CaptionDiagnosticJournal.record("DIRECT_AUDIO_DROP", 0, "count=$count")
            totalDropped = snapshot.dropped
            CaptionDiagnosticJournal.record("DIRECT_AUDIO_TOTAL", 0, "count=$totalDropped")
            CaptionDiagnosticJournal.record("DIRECT_INPUT_TOTAL", 0,
                "received=${snapshot.received},received_ms=${snapshot.receivedMs},drop_ms=${snapshot.droppedMs}")
            CaptionDiagnosticJournal.record("DIRECT_DISCARD_TOTAL", 0,
                "active_ms=${discard.activeMs},closing_ms=${discard.closingMs},send_fail_ms=${discard.sendFailMs}")
        }
        fun acknowledge() {
            val now = SystemClock.elapsedRealtime()
            // Piggyback on existing ACKs: even when every cue expires, the host
            // receives bounded diagnostics without additional Binder messages.
            if (lastPerformanceAt == Long.MIN_VALUE || now - lastPerformanceAt >= 4000L) {
                lastPerformanceAt = now
                flushAudioDrops()
                reply(PolishCaptionWire.ACK, PolishCaptionWire.performance())
            } else reply(PolishCaptionWire.ACK)
        }
        fun reply(what: Int, data: Bundle = Bundle()) {
            try { PolishCaptionWire.send(client, what, id, data = data) }
            catch (_: RemoteException) { main.post { if (active === this) stopSession(origin = CaptionStopOrigin.REPLY_FAILED) } }
        }
    }

    override fun onCreate() {
        super.onCreate()
        CaptionNativeCheckpoint.attach(this)
    }

    override fun onBind(intent: Intent): IBinder = endpoint.binder

    private fun receive(message: Message): Boolean {
        val sender = message.replyTo ?: return true
        if (message.what == PolishCaptionWire.START) {
            val target = CaptionLanguage.fromTag(message.data.getString("target")) ?: return true
            // Superseded clients must also receive a terminal result.
            stopSession(CaptionProgress(CaptionStatus.POLISH_STOPPED), CaptionStopOrigin.SERVICE_REPLACED)
            val session = Session(message.arg1, sender, target == CaptionLanguage.ARABIC &&
                noBackupFilesDir.resolve("direct-lab/phase5-model").exists(),
                allowResidentTrial = !message.data.getBoolean("serialOnly", false),
                validationArmMs = message.data.getLong("validationArmMs", 0L).takeIf { it > 0L })
            try { sender.binder.linkToDeath(session.death, 0) } catch (_: RemoteException) { return true }
            active = session
            CaptionDiagnosticJournal.clearDirectTotals()
            CaptionNativeCheckpoint.configure(this, message.data.getString("crashToken"))
            val settings = CaptionSettings(mode = CaptionMode.GENERATED, source = "pl", target = target,
                translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)
            val running = pipeline.start(session, settings)
            session.observer = scope.launch {
                pipeline.uiState.collect { session.reply(PolishCaptionWire.STATE, PolishCaptionWire.state(it)) }
            }
            scope.launch {
                running.join()
                if (active === session) {
                    val result = session.memoryStop?.let { CaptionPipelineState(it) } ?: pipeline.uiState.value
                    session.accounting.beginClosing()
                    session.frames.cancel()
                    session.flushAudioDrops()
                    session.reply(PolishCaptionWire.DONE, PolishCaptionWire.state(result).apply {
                        // This runs only after the inference job (including native owners) has joined.
                        putBoolean("residentValidationFallback", session.shouldReturnToSerial())
                    })
                    stopSession(origin = CaptionStopOrigin.SERVICE_FINISHED)
                }
            }
            return true
        }
        val session = active ?: return true
        if (message.arg1 != session.id || sender.binder != session.client.binder) return true
        when (message.what) {
            PolishCaptionWire.STOP -> {
                stopSession(origin = PolishCaptionWire.stopOrigin(message.data))
                // Acknowledge only after the pipeline received the typed cancellation.
                session.reply(PolishCaptionWire.STOP_ACK)
            }
            PolishCaptionWire.AUDIO -> {
                val pcm = message.data.getShortArray("pcm")
                if (session.memoryStop == null && pcm != null && pcm.size <= PolishCaptionWire.MAX_SAMPLES) {
                    session.positionUs = message.data.getLong("position")
                    session.receive(pcm, message.data.getLong("start"))
                }
                session.acknowledge()
            }
        }
        return true
    }

    private fun stopSession(reason: CaptionProgress? = null, origin: CaptionStopOrigin = CaptionStopOrigin.UNKNOWN) {
        val previous = active ?: return
        active = null
        previous.observer?.cancel()
        previous.accounting.beginClosing()
        // Mark the structured job first; closing PCM must not win with a generic channel cancellation.
        pipeline.stop(origin)
        previous.frames.cancel()
        if (reason != null) {
            previous.flushAudioDrops()
            previous.reply(PolishCaptionWire.DONE, PolishCaptionWire.state(CaptionPipelineState(reason)))
        }
        try { previous.client.binder.unlinkToDeath(previous.death, 0) }
        catch (_: NoSuchElementException) { /* Parent already died. */ }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        checkMemoryCallback(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        checkMemoryCallback(null)
    }

    private fun checkMemoryCallback(trimLevel: Int?) {
        val session = active ?: return
        if (session.memoryStop != null) return
        // A trim event can describe the previous state of the system or this process's priority.
        val check = device.assess(CaptionResourcePolicy.LOCAL_WARM)
        val progress = CaptionMemoryPressure.callbackProgress(check, trimLevel, pipeline.uiState.value.progress.stage)
        if (progress.status == CaptionStatus.LISTENING) {
            session.reply(PolishCaptionWire.MEMORY, PolishCaptionWire.state(CaptionPipelineState(progress)))
            return
        }
        // Report DONE only after running.join() so the next attempt cannot race native cleanup.
        session.memoryStop = progress
        session.observer?.cancel()
        session.accounting.beginClosing()
        pipeline.stop(if (trimLevel == null) CaptionStopOrigin.LOW_MEMORY_CALLBACK else CaptionStopOrigin.TRIM_MEMORY)
        session.frames.cancel()
    }
    override fun onUnbind(intent: Intent): Boolean { stopSession(origin = CaptionStopOrigin.SERVICE_UNBOUND); return false }
    override fun onDestroy() { stopSession(origin = CaptionStopOrigin.SERVICE_DESTROYED); scope.cancel(); super.onDestroy() }
}
