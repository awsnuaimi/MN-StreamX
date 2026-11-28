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
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import mnstudio.apps.mnstreamx.data.caption.CaptionDeviceInfo
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.CaptionDevice

internal class PolishCaptionClient(
    private val context: Context,
    private val memory: CaptionDevice = CaptionDeviceInfo(context, reserveSystemHeadroom = true)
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
        val startedAt = System.currentTimeMillis()
        val result = try {
            val check = memory.assess(CaptionResourcePolicy.POLISH_VOSK_COLD)
            if (check.allowed) Link(input, settings.target.tag, sequence.incrementAndGet(), publish).execute()
            else CaptionPipelineState(CaptionProgress(check.failure, availableMb = check.availableMb,
                requiredMb = check.requiredMb, stage = check.stage, systemThresholdMb = check.systemThresholdMb))
        } catch (error: CancellationException) { throw error }
        catch (_: OutOfMemoryError) { CaptionPipelineState(CaptionProgress(CaptionStatus.LOW_MEMORY)) }
        catch (error: Exception) {
            CaptionDiagnosticJournal.record("CAPTION_POLISH_FAILURE", 0, "type=" + error.javaClass.simpleName.take(32))
            stopped(CaptionWorkerFailure.REQUEST_FAILED)
        }
        val reported = withContext(Dispatchers.IO) { describeExit(result, startedAt) }
        currentCoroutineContext().ensureActive()
        if (activation.complete(request, reported)) {
            CaptionDiagnosticJournal.record("CAPTION_POLISH_END", 0,
                "status=" + reported.progress.status.name)
            reported.progress.workerFailure?.let {
                CaptionDiagnosticJournal.record("CAPTION_POLISH_SERVICE", 0, "reason=" + it.name)
            }
            publish(reported)
        }
    }

    private fun describeExit(result: CaptionPipelineState, startedAt: Long): CaptionPipelineState {
        val reason = result.progress.workerFailure
        if (Build.VERSION.SDK_INT < 30 ||
            reason !in setOf(CaptionWorkerFailure.DISCONNECTED, CaptionWorkerFailure.BINDING_DIED)) return result
        return try {
            val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return result
            val exit = manager.getHistoricalProcessExitReasons(context.packageName, 0, 12)
                .filter { it.processName == context.packageName + ":polish_captions" && it.timestamp >= startedAt }
                .maxByOrNull { it.timestamp } ?: return result
            val detail = when (exit.reason) {
                ApplicationExitInfo.REASON_LOW_MEMORY -> CaptionWorkerFailure.SYSTEM_MEMORY
                ApplicationExitInfo.REASON_CRASH_NATIVE -> CaptionWorkerFailure.NATIVE_CRASH
                ApplicationExitInfo.REASON_CRASH -> CaptionWorkerFailure.JAVA_CRASH
                ApplicationExitInfo.REASON_ANR -> CaptionWorkerFailure.NOT_RESPONDING
                else -> return result
            }
            stopped(detail)
        } catch (_: Exception) { result }
    }

    private fun stopped(reason: CaptionWorkerFailure) =
        CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_STOPPED, workerFailure = reason))

    private inner class Link(
        private val input: CaptionAudioInput,
        private val target: String,
        private val id: Int,
        private val publish: (CaptionPipelineState) -> Unit
    ) : ServiceConnection {
        private val connected = CompletableDeferred<Unit>()
        private val ready = CompletableDeferred<Unit>()
        private val done = CompletableDeferred<CaptionPipelineState>()
        private val acks = Channel<Unit>(Channel.CONFLATED)
        private val closed = AtomicBoolean(false)
        @Volatile private var remote: Messenger? = null
        private val main = Handler(Looper.getMainLooper())
        private val death = IBinder.DeathRecipient { main.post { disconnected(CaptionWorkerFailure.DISCONNECTED) } }
        private val local = Messenger(Handler(Looper.getMainLooper()) { message ->
            if (!closed.get() && !done.isCompleted && message.arg1 == id) {
                try {
                    when (message.what) {
                        PolishCaptionWire.READY -> ready.complete(Unit)
                        PolishCaptionWire.LIMIT -> input.limitWindow(message.data.getInt("millis").coerceIn(2000, 5000))
                        PolishCaptionWire.ACK -> acks.trySend(Unit)
                        PolishCaptionWire.STATE -> {
                            val state = PolishCaptionWire.read(message.data)
                            if (state == null) disconnected(CaptionWorkerFailure.INVALID_RESPONSE) else publish(state)
                        }
                        PolishCaptionWire.DONE -> done.complete(PolishCaptionWire.read(message.data)
                            ?: stopped(CaptionWorkerFailure.INVALID_RESPONSE))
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
                PolishCaptionWire.send(peer, PolishCaptionWire.START, id, local, Bundle().apply { putString("target", target) })
                connected.complete(Unit)
            } catch (_: RemoteException) { disconnected(CaptionWorkerFailure.DISCONNECTED) }
        }
        override fun onServiceDisconnected(name: ComponentName) = disconnected(CaptionWorkerFailure.DISCONNECTED)
        override fun onBindingDied(name: ComponentName) = disconnected(CaptionWorkerFailure.BINDING_DIED)
        override fun onNullBinding(name: ComponentName) = disconnected(CaptionWorkerFailure.NULL_BINDING)
        private fun disconnected(reason: CaptionWorkerFailure) {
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
                    ready.await()
                    val peer = remote ?: return@launch
                    input.open().use { feed ->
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
            } finally {
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    closed.set(true)
                    remote?.let { peer ->
                        try { PolishCaptionWire.send(peer, PolishCaptionWire.STOP, id, local) }
                        catch (_: RemoteException) { /* Already disconnected. */ }
                        try { peer.binder.unlinkToDeath(death, 0) }
                        catch (_: NoSuchElementException) { /* Binder died before registration. */ }
                    }
                    if (bound) context.unbindService(this@Link)
                }
            }
        }
    }
}