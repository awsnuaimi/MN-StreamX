package mnstudio.apps.mnstreamx.player.caption

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import mnstudio.apps.mnstreamx.BuildConfig
import mnstudio.apps.mnstreamx.data.caption.root.ResidentLiveGate
import mnstudio.apps.mnstreamx.data.caption.CaptionDeviceInfo
import mnstudio.apps.mnstreamx.data.caption.CaptionNativeCheckpoint
import mnstudio.apps.mnstreamx.data.caption.CaptionNativeCrashFiles
import mnstudio.apps.mnstreamx.data.image.AppImageLoader
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.CaptionDevice

internal class PolishCaptionClient(
    private val context: Context,
    private val memory: CaptionDevice = CaptionDeviceInfo(context, reserveSystemHeadroom = true),
    private val releaseArtwork: () -> Unit = AppImageLoader::releaseMemory
) : PolishCaptionRunner {
    private val activation = PolishCaptionActivation()
    private val sequence = AtomicInteger()
    override fun arm() = activation.arm()

    override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings, publish: (CaptionPipelineState) -> Unit) {
        val request = activation.request()
        if (request == null) {
            publish(activation.paused())
            return
        }
        publish(CaptionPipelineState(CaptionProgress(CaptionStatus.PREPARING)))
        val startedNanos = System.nanoTime()
        val startedAt = System.currentTimeMillis()
        val capture = CaptionNativeCrashFiles(context)
        try {
            val result = try {
                runWithMemoryRecovery(input, settings.target.tag, publish, capture.token, request)
            } catch (error: CancellationException) { throw error }
            catch (_: OutOfMemoryError) { CaptionPipelineState(CaptionProgress(CaptionStatus.LOW_MEMORY,
                memoryOrigin = CaptionMemoryOrigin.ALLOCATION)) }
            catch (error: Exception) {
                CaptionDiagnosticJournal.record("CAPTION_POLISH_FAILURE", 0, "type=" + error.javaClass.simpleName.take(32))
                stopped(CaptionWorkerFailure.REQUEST_FAILED)
            }
            val reported = withContext(Dispatchers.IO) { describeExit(result, startedAt, capture) }
            currentCoroutineContext().ensureActive()
            if (activation.complete(request, reported)) {
                CaptionMemoryPressure.record(reported.progress, "stop")
                CaptionDiagnosticJournal.record("CAPTION_POLISH_END", (System.nanoTime() - startedNanos) / 1_000_000,
                    "status=" + reported.progress.status.name)
                reported.progress.workerFailure?.let {
                    CaptionDiagnosticJournal.record("CAPTION_POLISH_SERVICE", 0, "reason=" + it.name)
                }
                publish(reported)
            }
        } finally { capture.clear() }
    }

    private suspend fun runWithMemoryRecovery(input: CaptionAudioInput, target: String,
        publish: (CaptionPipelineState) -> Unit, crashToken: String, request: Long): CaptionPipelineState {
        // This runs on the caption worker. Never do disk I/O or suspend the playback thread.
        val gate = if (target == CaptionLanguage.ARABIC.tag)
            ResidentLiveGate(context.noBackupFilesDir.resolve("root-caption-lab"), BuildConfig.VERSION_CODE.toLong())
            else null
        val arm = gate?.validationArmedAt()
        fun pause(reason: String): CaptionPipelineState {
            CaptionDiagnosticJournal.record("RESIDENT_START", 0, "reason=$reason")
            return CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_PAUSED))
        }
        if (arm != null) {
            if (!activation.claimValidation(request, arm)) return pause("EXPLICIT_START_REQUIRED")
            if (input !is CaptionAudioTap) return pause("NO_PLAYER_TAP")
        }
        if (!CaptionWorkingSetPolicy.retain(memory.snapshot())) {
            withContext(Dispatchers.Main.immediate) { releaseArtwork() }
        }
        val admission = memory.assess(CaptionResourcePolicy.POLISH_VOSK_COLD)
        if (!admission.allowed) {
            if (admission.failure !in setOf(CaptionStatus.LOW_MEMORY, CaptionStatus.MEMORY_PRESSURE)) {
                return CaptionPipelineState(CaptionMemoryPressure.progress(admission, CaptionMemoryOrigin.ADMISSION))
            }
            val progress = CaptionMemoryPressure.progress(admission, CaptionMemoryOrigin.ADMISSION)
            CaptionMemoryPressure.record(progress, "wait")
            publish(CaptionPipelineState(progress.copy(status = CaptionStatus.WAITING_MEMORY)))
            val recovery = waitForMemory(progress)
            if (!recovery.ready) return CaptionPipelineState(recovery.progress)
            publish(CaptionPipelineState(CaptionProgress(CaptionStatus.PREPARING)))
        }

        var serialOnly = false
        suspend fun start(): CaptionPipelineState {
            currentCoroutineContext().ensureActive()
            if (!serialOnly && (gate?.validationArmedAt() != arm || activation.request() != request))
                return pause("REQUEST_CHANGED")
            if (!serialOnly && arm != null && input is CaptionAudioTap) {
                publish(CaptionPipelineState(CaptionProgress(CaptionStatus.WAITING_AUDIO)))
                try {
                    if (!input.awaitValidationAudio()) return pause("AUDIO_NOT_STABLE")
                } catch (e: CancellationException) {
                    CaptionDiagnosticJournal.record("RESIDENT_START", 0, "cancel=" + CaptionStopOrigin.from(e).name)
                    throw e
                }
                currentCoroutineContext().ensureActive()
                publish(CaptionPipelineState(CaptionProgress(CaptionStatus.PREPARING)))
                if (gate.validationArmedAt() != arm || activation.request() != request)
                    return pause("REQUEST_CHANGED")
                // Recheck headroom after the audio wait, immediately before starting the service.
                val fresh = memory.assess(CaptionResourcePolicy.POLISH_VOSK_COLD)
                if (!fresh.allowed) return CaptionPipelineState(
                    CaptionMemoryPressure.progress(fresh, CaptionMemoryOrigin.ADMISSION))
            }
            val link = Link(input, target, sequence.incrementAndGet(), publish, crashToken, serialOnly,
                if (serialOnly) null else arm)
            val result = link.execute()
            if (!serialOnly && link.validationFallback && !CaptionMemoryPressure.canRecover(result.progress)) {
                // The old PCM feed is closed by execute(); never reopen it within that Binder session.
                serialOnly = true
                currentCoroutineContext().ensureActive()
                val check = memory.assess(CaptionResourcePolicy.POLISH_VOSK_COLD)
                if (!check.allowed) return CaptionPipelineState(CaptionMemoryPressure.progress(check, CaptionMemoryOrigin.ADMISSION))
                publish(CaptionPipelineState(CaptionProgress(CaptionStatus.PREPARING)))
                return Link(input, target, sequence.incrementAndGet(), publish, crashToken, true).execute()
            }
            if (link.validationFallback) serialOnly = true
            return result
        }
        var result = start()
        repeat(MAX_MEMORY_RESTARTS) {
            val progress = result.progress
            if (!CaptionMemoryPressure.canRecover(progress)) return result
            CaptionMemoryPressure.record(progress, "pause")
            publish(CaptionPipelineState(progress.copy(status = CaptionStatus.WAITING_MEMORY)))
            val recovery = waitForMemory(progress)
            if (!recovery.ready) return CaptionPipelineState(recovery.progress)
            CaptionMemoryPressure.record(recovery.progress, "resume")
            publish(CaptionPipelineState(CaptionProgress(CaptionStatus.PREPARING)))
            result = start()
        }
        return result
    }

    private suspend fun waitForMemory(interruption: CaptionProgress) =
        CaptionMemoryRecovery(assess = { memory.assess(CaptionResourcePolicy.POLISH_VOSK_COLD) }).await(interruption)

    private fun describeExit(result: CaptionPipelineState, startedAt: Long, capture: CaptionNativeCrashFiles): CaptionPipelineState {
        val reason = result.progress.workerFailure
        if (reason !in setOf(CaptionWorkerFailure.DISCONNECTED, CaptionWorkerFailure.BINDING_DIED)) return result
        val recorded = capture.read()
        CaptionDiagnosticJournal.record("CAPTION_NATIVE_CAPTURE", 0,
            if (recorded != null) "status=RECORDED,version=1" else "status=NO_RECORD,version=1")
        if (recorded != null) CaptionDiagnosticJournal.record("CAPTION_NATIVE_CODE", 0, "code=" + recorded.code)
        if (Build.VERSION.SDK_INT < 30) return recorded?.let {
            nativeStopped(CaptionNativeCrash(it.stage, it.signal, abi(), it.frames))
        } ?: result
        return try {
            val exit = if (Build.VERSION.SDK_INT >= 30) {
                val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                try { manager?.getHistoricalProcessExitReasons(context.packageName, 0, 12)
                    ?.filter { it.processName == context.packageName + ":polish_captions" && it.timestamp >= startedAt }
                    ?.maxByOrNull { it.timestamp } } catch (_: RuntimeException) { null }
            } else null
            val detail = if (recorded != null) CaptionWorkerFailure.NATIVE_CRASH else when (exit?.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> CaptionWorkerFailure.SYSTEM_MEMORY
                ApplicationExitInfo.REASON_CRASH_NATIVE -> CaptionWorkerFailure.NATIVE_CRASH
                ApplicationExitInfo.REASON_CRASH -> CaptionWorkerFailure.JAVA_CRASH
                ApplicationExitInfo.REASON_ANR -> CaptionWorkerFailure.NOT_RESPONDING
                else -> return result
            }
            if (detail != CaptionWorkerFailure.NATIVE_CRASH) return stopped(detail)
            val trace = if (Build.VERSION.SDK_INT >= 31 && exit?.reason == ApplicationExitInfo.REASON_CRASH_NATIVE &&
                (recorded == null || exit.pid == recorded.pid)) {
                try { exit.traceInputStream?.use(CaptionNativeTombstone::read) }
                catch (_: OutOfMemoryError) { null }
                catch (_: Exception) { null }
            } else null
            val crash = CaptionNativeCrash(
                stage = recorded?.stage ?: try { CaptionNativeCheckpoint.read(exit?.processStateSummary) }
                    catch (_: RuntimeException) { "UNKNOWN" },
                signal = trace?.signal?.takeIf { it > 0 } ?: recorded?.signal ?: exit?.status ?: 0,
                abi = abi(),
                frames = trace?.frames?.takeIf { it.isNotEmpty() } ?: recorded?.frames.orEmpty(),
                allocationFailure = trace?.allocationFailure == true
            )
            nativeStopped(crash)
        } catch (_: Exception) { result }
    }

    private fun abi() = (if (android.os.Process.is64Bit()) Build.SUPPORTED_64_BIT_ABIS
        else Build.SUPPORTED_32_BIT_ABIS).firstOrNull() ?: "unknown"

    private fun nativeStopped(crash: CaptionNativeCrash): CaptionPipelineState {
        CaptionDiagnosticJournal.record("CAPTION_NATIVE_CRASH", 0, "signal=" + crash.signal + ",stage=" + crash.stage)
        CaptionDiagnosticJournal.record("CAPTION_NATIVE_ABI", 0, "abi=" + crash.abi)
        crash.frames.take(8).forEach { frame ->
            CaptionDiagnosticJournal.record("CAPTION_NATIVE_FRAME", 0,
                frame.replace(Regex("[^a-zA-Z0-9_=, -]"), "_").take(64))
        }
        return CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_STOPPED,
            workerFailure = CaptionWorkerFailure.NATIVE_CRASH, nativeCrash = crash))
    }

    private fun stopped(reason: CaptionWorkerFailure) =
        CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_STOPPED, workerFailure = reason))

    private companion object {
        const val MAX_MEMORY_RESTARTS = 2
    }

    private inner class Link(
        private val input: CaptionAudioInput,
        private val target: String,
        private val id: Int,
        private val publish: (CaptionPipelineState) -> Unit,
        private val crashToken: String,
        private val serialOnly: Boolean = false,
        private val validationArmMs: Long? = null
    ) : ServiceConnection {
        @Volatile var validationFallback = false; private set
        private val connected = CompletableDeferred<Unit>()
        private val ready = CompletableDeferred<Boolean>()
        private val stopAcknowledged = CompletableDeferred<Unit>()
        private val serverFinished = AtomicBoolean(false)
        private val done = CompletableDeferred<CaptionPipelineState>()
        private val acks = Channel<Unit>(Channel.CONFLATED)
        private val closed = AtomicBoolean(false)
        private val stopOrigin = AtomicReference<CaptionStopOrigin?>(null)
        @Volatile private var remote: Messenger? = null
        private val main = Handler(Looper.getMainLooper())
        private val death = IBinder.DeathRecipient { main.post { disconnected(CaptionWorkerFailure.DISCONNECTED) } }
        private val local = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (message.what == PolishCaptionWire.STOP_ACK && message.arg1 == id) {
                stopAcknowledged.complete(Unit)
            } else if (!closed.get() && !done.isCompleted && message.arg1 == id) {
                try {
                    when (message.what) {
                        PolishCaptionWire.READY -> ready.complete(message.data.getBoolean("continuousPcm", false))
                        PolishCaptionWire.LIMIT -> input.limitWindow(
                            message.data.getInt("millis").coerceIn(CaptionWindowRecovery.MIN_CAPTURE_MILLIS, 5000))
                        PolishCaptionWire.ACK -> {
                            PolishCaptionWire.readPerformance(message.data)
                            acks.trySend(Unit)
                        }
                        PolishCaptionWire.MEMORY -> PolishCaptionWire.read(message.data)?.let {
                            CaptionMemoryPressure.record(it.progress, "continue")
                        }
                        PolishCaptionWire.STATE -> {
                            val state = PolishCaptionWire.read(message.data)
                            if (state == null) disconnected(CaptionWorkerFailure.INVALID_RESPONSE) else publish(state)
                        }
                        PolishCaptionWire.DONE -> {
                            serverFinished.set(true)
                            val state = PolishCaptionWire.read(message.data)
                            validationFallback = !serialOnly && state != null && message.data.getBoolean("residentValidationFallback", false)
                            done.complete(state ?: stopped(CaptionWorkerFailure.INVALID_RESPONSE))
                        }
                    }
                } catch (_: RuntimeException) { disconnected(CaptionWorkerFailure.INVALID_RESPONSE) }
            }
            true
        })

        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            if (closed.get() || done.isCompleted || remote != null) return
            val peer = Messenger(binder)
            remote = peer
            try {
                binder.linkToDeath(death, 0)
                PolishCaptionWire.resetPerformance()
                PolishCaptionWire.send(peer, PolishCaptionWire.START, id, local, Bundle().apply {
                    putString("target", target); putString("crashToken", crashToken); putBoolean("serialOnly", serialOnly)
                    if (validationArmMs != null) putLong("validationArmMs", validationArmMs)
                })
                connected.complete(Unit)
            } catch (_: RemoteException) { disconnected(CaptionWorkerFailure.DISCONNECTED) }
        }
        override fun onServiceDisconnected(name: ComponentName) = disconnected(CaptionWorkerFailure.DISCONNECTED)
        override fun onBindingDied(name: ComponentName) = disconnected(CaptionWorkerFailure.BINDING_DIED)
        override fun onNullBinding(name: ComponentName) = disconnected(CaptionWorkerFailure.NULL_BINDING)
        private fun disconnected(reason: CaptionWorkerFailure) {
            val origin = when (reason) {
                CaptionWorkerFailure.INVALID_RESPONSE -> CaptionStopOrigin.IPC_INVALID_RESPONSE
                CaptionWorkerFailure.DISCONNECTED -> CaptionStopOrigin.IPC_DISCONNECTED
                CaptionWorkerFailure.BINDING_DIED -> CaptionStopOrigin.IPC_BINDING_DIED
                CaptionWorkerFailure.NULL_BINDING -> CaptionStopOrigin.IPC_NULL_BINDING
                else -> CaptionStopOrigin.CLIENT_FAILURE
            }
            stopOrigin.compareAndSet(null, origin)
            done.complete(stopped(reason))
            connected.complete(Unit)
        }

        suspend fun execute(): CaptionPipelineState = coroutineScope {
            val intent = Intent(context, PolishCaptionService::class.java)
            // Retain a live service binding while keeping playback above native caption work.
            val flags = Context.BIND_AUTO_CREATE or Context.BIND_NOT_FOREGROUND or Context.BIND_NOT_PERCEPTIBLE
            var bound = false
            try {
                withContext(Dispatchers.Main.immediate) { bound = context.bindService(intent, this@Link, flags) }
                if (!bound) return@coroutineScope stopped(CaptionWorkerFailure.BIND_REJECTED)
                if (withTimeoutOrNull(30_000) { connected.await() } == null)
                    return@coroutineScope stopped(CaptionWorkerFailure.CONNECT_TIMEOUT)
                val audio = launch {
                    val continuous = ready.await()
                    val peer = remote ?: return@launch
                    (if (continuous) input.openContinuous() else input.openBuffered()).use { feed ->
                        for (window in feed.windows) {
                            if (window.samples.size > PolishCaptionWire.MAX_SAMPLES) continue
                            val data = Bundle().apply {
                                putShortArray("pcm", CaptionPcm16.shorts(window.samples, 0, window.samples.size))
                                putLong("start", window.startUs)
                                putLong("position", input.positionUs)
                            }
                            try { PolishCaptionWire.send(peer, PolishCaptionWire.AUDIO, id, local, data) }
                            catch (_: RemoteException) { disconnected(CaptionWorkerFailure.DISCONNECTED); return@launch }
                            acks.receive()
                        }
                        done.complete(stopped(CaptionWorkerFailure.AUDIO_ENDED))
                    }
                }
                try { done.await() } finally { audio.cancelAndJoin() }
            } catch (error: CancellationException) {
                val origin = CaptionStopOrigin.from(error).takeUnless { it == CaptionStopOrigin.UNKNOWN }
                    ?: CaptionStopOrigin.CLIENT_CANCELLED
                stopOrigin.compareAndSet(null, origin)
                throw error
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    closed.set(true)
                    remote?.let { peer ->
                        CaptionStopHandshake.run(stopAcknowledged, serverFinished.get()) {
                            try {
                                PolishCaptionWire.send(peer, PolishCaptionWire.STOP, id, local,
                                    PolishCaptionWire.stopData(stopOrigin.get() ?: CaptionStopOrigin.CLIENT_FINISHED))
                                true
                            } catch (_: RemoteException) { false }
                        }
                        try { peer.binder.unlinkToDeath(death, 0) }
                        catch (_: NoSuchElementException) { /* Binder died before registration. */ }
                    }
                    if (bound) context.unbindService(this@Link)
                }
            }
        }
    }
}
