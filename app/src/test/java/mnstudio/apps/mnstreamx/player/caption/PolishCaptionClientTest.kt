package mnstudio.apps.mnstreamx.player.caption

import android.app.Application
import android.content.*
import android.os.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import mnstudio.apps.mnstreamx.data.caption.CaptionNativeCrashFiles
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.*
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.CaptionDevice
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class PolishCaptionClientTest {
    private val dispatcher = StandardTestDispatcher()
    private val settings = CaptionSettings(mode = CaptionMode.GENERATED, source = "pl",
        translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)
    private fun memoryDevice(allowed: () -> Boolean) = object : CaptionDevice {
        override fun canRun(target: String) = allowed()
        override fun assess(target: String) = CaptionResourceCheck(allowed(),
            availableMb = if (allowed()) 600 else 100, requiredMb = 280, stage = CaptionStage.SPEECH)
    }
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun cleanup() { Dispatchers.resetMain() }

    private class Input : CaptionAudioInput {
        val frames = Channel<AudioWindow>(Channel.CONFLATED)
        var closed = false
        var windowMillis = 5000
        override val positionUs = 100_000L
        override fun limitWindow(millis: Int) { windowMillis = millis }
        override fun open() = CaptionFeed(frames) { closed = true }
    }

    private class Binding : ContextWrapper(RuntimeEnvironment.getApplication()) {
        var allowed = true
        var binds = 0
        var unbinds = 0
        var flags = 0
        lateinit var connection: ServiceConnection
        private val component = ComponentName(this, PolishCaptionService::class.java)
        var target: String? = null
        var crashToken: String? = null
        var audio = 0
        var acknowledgeStop = true
        var stopOrigin: CaptionStopOrigin? = null
        private var id = 0
        private lateinit var client: Messenger
        val service = Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                PolishCaptionWire.START -> {
                    id = message.arg1
                    client = message.replyTo
                    target = message.data.getString("target")
                    crashToken = message.data.getString("crashToken")
                    PolishCaptionWire.send(client, PolishCaptionWire.STATE, id,
                        data = PolishCaptionWire.state(CaptionPipelineState(CaptionProgress(CaptionStatus.LISTENING))))
                    PolishCaptionWire.send(client, PolishCaptionWire.READY, id)
                }
                PolishCaptionWire.AUDIO -> {
                    check(requireNotNull(message.data.getShortArray("pcm")).size <= PolishCaptionWire.MAX_SAMPLES)
                    audio++
                    PolishCaptionWire.send(client, PolishCaptionWire.ACK, message.arg1)
                }
                PolishCaptionWire.STOP -> {
                    stopOrigin = PolishCaptionWire.stopOrigin(message.data)
                    if (acknowledgeStop) stopAck()
                }
            }
            true
        })

        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            binds++
            this.flags = flags
            connection = conn
            return allowed
        }
        override fun unbindService(conn: ServiceConnection) { unbinds++ }
        fun connect() = connection.onServiceConnected(component, service.binder)
        fun disconnect() = connection.onServiceDisconnected(component)
        fun stopAck(idOffset: Int = 0) = PolishCaptionWire.send(client, PolishCaptionWire.STOP_ACK, id + idOffset)
        fun failNullBinding() = connection.onNullBinding(component)
        fun memoryEvent(progress: CaptionProgress) =
            PolishCaptionWire.send(client, PolishCaptionWire.MEMORY, id,
                data = PolishCaptionWire.state(CaptionPipelineState(progress)))
        fun finish(state: CaptionPipelineState) =
            PolishCaptionWire.send(client, PolishCaptionWire.DONE, id, data = PolishCaptionWire.state(state))
        fun limitWindow(millis: Int) = PolishCaptionWire.send(client, PolishCaptionWire.LIMIT, id,
            data = Bundle().apply { putInt("millis", millis) })
    }

    @Test fun aShorterWorkerWindowPassesThroughTheServiceProtocolWithinSafeBounds() = runTest(dispatcher) {
        val context = Binding()
        val input = Input()
        val client = PolishCaptionClient(context, CaptionDevice { true })
        client.arm()
        val job = launch { client.run(input, settings) {} }
        pump()
        context.connect()
        pump()
        context.limitWindow(1500)
        pump()
        assertEquals(1500, input.windowMillis)
        context.limitWindow(0)
        pump()
        assertEquals(1500, input.windowMillis)
        context.limitWindow(Int.MAX_VALUE)
        pump()
        assertEquals(5000, input.windowMillis)
        job.cancelAndJoin()
    }

    private fun TestScope.pump() {
        repeat(4) {
            runCurrent()
            shadowOf(Looper.getMainLooper()).idle()
        }
        runCurrent()
    }

    @Test fun callerCancellationReachesTheServiceBeforeUnbindAndOnlyItsOwnAckReleasesIt() = runTest(dispatcher) {
        val context = Binding().apply { acknowledgeStop = false }
        val client = PolishCaptionClient(context, CaptionDevice { true })
        client.arm()
        val job = launch { client.run(Input(), settings) {} }
        pump(); context.connect(); pump()
        job.cancel(CaptionStopped(CaptionStopOrigin.PLAYER_PAUSED)); pump()
        assertEquals(CaptionStopOrigin.PLAYER_PAUSED, context.stopOrigin)
        assertEquals(0, context.unbinds)
        context.stopAck(1); pump()
        assertEquals(0, context.unbinds)
        context.stopAck(); pump(); job.join()
        assertEquals(1, context.unbinds)
    }

    @Test fun retryCreatesANewBindingAndTransfersAudio() = runTest(dispatcher) {
        val context = Binding()
        val input = Input()
        val client = PolishCaptionClient(context, CaptionDevice { true })
        val states = mutableListOf<CaptionPipelineState>()
        client.run(input, settings, states::add)
        assertEquals(CaptionStatus.POLISH_PAUSED, states.last().progress.status)
        assertEquals(0, context.binds)
        client.arm()
        val job = launch { client.run(input, settings, states::add) }
        pump()
        context.connect()
        pump()
        assertEquals("ar", context.target)
        assertEquals(CaptionStatus.LISTENING, states.last().progress.status)
        assertEquals(0, context.flags and Context.BIND_WAIVE_PRIORITY)
        assertTrue(context.flags and Context.BIND_AUTO_CREATE != 0)
        assertTrue(context.flags and Context.BIND_NOT_FOREGROUND != 0)
        assertTrue(context.flags and Context.BIND_NOT_PERCEPTIBLE != 0)
        input.frames.send(AudioWindow(FloatArray(32_000) { 0.5f }, 0))
        pump()
        assertEquals(1, context.audio)
        context.disconnect()
        pump()
        job.join()
        assertEquals(CaptionWorkerFailure.DISCONNECTED, states.last().progress.workerFailure)
        assertTrue(input.closed)
        assertEquals(1, context.unbinds)

        // Automatic player rebindings keep the cause and wait for the user's next retry.
        client.run(input, settings, states::add)
        assertEquals(CaptionWorkerFailure.DISCONNECTED, states.last().progress.workerFailure)
        assertEquals(1, context.binds)
        client.arm()
        val retry = launch { client.run(Input(), settings, states::add) }
        pump()
        assertEquals(2, context.binds)
        context.connect()
        pump()
        assertEquals(CaptionStatus.LISTENING, states.last().progress.status)
        context.finish(CaptionPipelineState(CaptionProgress(CaptionStatus.LOW_STORAGE, availableMb = 10, requiredMb = 100)))
        pump()
        retry.join()
        assertEquals(CaptionStatus.LOW_STORAGE, states.last().progress.status)
        assertEquals(2, context.unbinds)
    }

    @Test fun anAcceptedTrimEventIsLoggedWithoutReplacingTheRunningCaptionState() = runTest(dispatcher) {
        CaptionDiagnosticJournal.clear()
        try {
            val context = Binding()
            val client = PolishCaptionClient(context, CaptionDevice { true })
            var state = CaptionPipelineState()
            client.arm()
            val job = launch { client.run(Input(), settings) { state = it } }
            pump()
            context.connect()
            pump()
            context.memoryEvent(CaptionMemoryPressure.callbackProgress(
                CaptionResourceCheck(true, availableMb = 636, requiredMb = 288, systemThresholdMb = 160),
                15, null))
            pump()
            assertTrue(job.isActive)
            assertEquals(CaptionStatus.LISTENING, state.progress.status)
            assertTrue(CaptionDiagnosticJournal.snapshot().any {
                it.contains("source=TRIM,action=continue,level=15")
            })
            context.disconnect()
            pump()
            job.join()
        } finally { CaptionDiagnosticJournal.clear() }
    }

    @Test fun runtimePressureClosesAudioAndOnlyRestartsAfterTwoHealthyChecks() = runTest(dispatcher) {
        val context = Binding()
        val input = Input()
        var enoughMemory = true
        val client = PolishCaptionClient(context, memoryDevice { enoughMemory })
        var state = CaptionPipelineState()
        client.arm()
        val job = launch { client.run(input, settings) { state = it } }
        pump()
        context.connect()
        pump()
        enoughMemory = false
        context.finish(pressure())
        pump()
        assertTrue(input.closed)
        assertEquals(CaptionStatus.WAITING_MEMORY, state.progress.status)
        assertEquals(1, context.unbinds)
        advanceTimeBy(3000); pump()
        enoughMemory = true
        advanceTimeBy(3000); pump()
        enoughMemory = false
        advanceTimeBy(3000); pump()
        enoughMemory = true
        advanceTimeBy(3000); pump()
        assertEquals(1, context.binds)
        advanceTimeBy(3000); pump()
        assertEquals(2, context.binds)
        context.connect()
        pump()
        input.frames.send(AudioWindow(FloatArray(32_000), 100_000L))
        pump()
        assertEquals(1, context.audio)
        assertEquals(CaptionStatus.LISTENING, state.progress.status)
        job.cancelAndJoin()
        assertEquals(2, context.unbinds)
    }

    @Test fun persistentPressureEndsRecoveryWithoutRebinding() = runTest(dispatcher) {
        val context = Binding()
        var availableMb = 615L
        val device = object : CaptionDevice {
            override fun canRun(target: String) = assess(target).allowed
            override fun assess(target: String) = CaptionResourcePolicy.memory(target,
                availableMb * CaptionResourcePolicy.MIB, 64 * CaptionResourcePolicy.MIB,
                false, reserveSystemHeadroom = true)
        }
        val client = PolishCaptionClient(context, device)
        var state = CaptionPipelineState()
        client.arm()
        val job = launch { client.run(Input(), settings) { state = it } }
        pump()
        context.connect()
        pump()
        availableMb = 100
        context.finish(pressure())
        pump()
        assertEquals(CaptionStatus.WAITING_MEMORY, state.progress.status)
        advanceTimeBy(30_001); pump()
        job.join()
        assertEquals(CaptionStatus.LOW_MEMORY, state.progress.status)
        assertEquals(100L, state.progress.availableMb)
        assertEquals(280L, state.progress.requiredMb)
        assertEquals(1, context.binds)
        assertEquals(1, context.unbinds)
    }

    private fun pressure() = CaptionPipelineState(CaptionProgress(CaptionStatus.MEMORY_PRESSURE,
        memoryOrigin = CaptionMemoryOrigin.TRIM, systemLowMemory = true, trimLevel = 15,
        availableMb = 40, requiredMb = 72, stage = CaptionStage.SPEECH))

    @Test fun artworkIsReleasedBeforeTheFirstMemoryAssessmentOnTheTelevision() = runTest(dispatcher) {
        val context = Binding()
        var artworkReleased = false
        val device = object : CaptionDevice {
            override fun canRun(target: String) = assess(target).allowed
            override fun assess(target: String): CaptionResourceCheck {
                assertTrue(artworkReleased)
                return CaptionResourcePolicy.memory(target, 304 * CaptionResourcePolicy.MIB,
                    64 * CaptionResourcePolicy.MIB, false, reserveSystemHeadroom = true)
            }
        }
        val client = PolishCaptionClient(context, device) { artworkReleased = true }
        var state = CaptionPipelineState()
        client.arm()
        val job = launch { client.run(Input(), settings) { state = it } }
        pump()
        assertEquals(1, context.binds)
        context.connect()
        pump()
        assertEquals(CaptionStatus.LISTENING, state.progress.status)
        job.cancelAndJoin()
    }

    @Test fun initialMemoryRefusalWaitsForStableRecoveryBeforeOpeningAudio() = runTest(dispatcher) {
        val context = Binding()
        val input = Input()
        var allowed = false
        val client = PolishCaptionClient(context, memoryDevice { allowed })
        var state = CaptionPipelineState()
        client.arm()
        val job = launch { client.run(input, settings) { state = it } }
        pump()
        assertEquals(CaptionStatus.WAITING_MEMORY, state.progress.status)
        assertEquals(0, context.binds)
        advanceTimeBy(3000); pump()
        allowed = true
        advanceTimeBy(3000); pump()
        assertEquals(0, context.binds)
        advanceTimeBy(3000); pump()
        assertEquals(1, context.binds)
        context.connect()
        pump()
        assertEquals(CaptionStatus.LISTENING, state.progress.status)
        job.cancelAndJoin()
    }

    @Test fun cancellationDuringAdmissionDoesNotOpenAServiceLater() = runTest(dispatcher) {
        val context = Binding()
        val client = PolishCaptionClient(context, memoryDevice { false })
        client.arm()
        val job = launch { client.run(Input(), settings) {} }
        pump()
        job.cancelAndJoin()
        advanceTimeBy(30_001); pump()
        assertEquals(0, context.binds)
        assertEquals(0, context.unbinds)
    }

    @Test fun memoryRefusalRetainsItsNumbersAfterAPlayerRebinding() = runTest(dispatcher) {
        val context = Binding()
        val device = object : CaptionDevice {
            override fun canRun(target: String) = false
            override fun assess(target: String) = CaptionResourceCheck(false,
                availableMb = 200, requiredMb = 512, systemThresholdMb = 180)
        }
        val client = PolishCaptionClient(context, device)
        val states = mutableListOf<CaptionPipelineState>()
        client.arm()
        client.run(Input(), settings, states::add)
        client.run(Input(), settings, states::add)
        assertEquals(CaptionStatus.LOW_MEMORY, states.last().progress.status)
        assertEquals(200L, states.last().progress.availableMb)
        assertEquals(512L, states.last().progress.requiredMb)
        assertEquals(0, context.binds)
    }

    @Test fun textMemoryRefusalCannotRestartJustBecauseSpeechWouldFit() = runTest(dispatcher) {
        val context = Binding()
        val device = object : CaptionDevice {
            override fun canRun(target: String) = true
            override fun assess(target: String) = CaptionResourceCheck(true, availableMb = 333,
                requiredMb = 280, stage = CaptionStage.SPEECH)
        }
        val client = PolishCaptionClient(context, device); client.arm()
        var state = CaptionPipelineState()
        val job = launch { client.run(Input(), settings) { state = it } }
        pump(); context.connect(); pump()
        context.finish(CaptionPipelineState(CaptionProgress(CaptionStatus.LOW_MEMORY,
            availableMb = 333, requiredMb = 352, stage = CaptionStage.TRANSLATION,
            memoryOrigin = CaptionMemoryOrigin.WORKING_SET)))
        pump(); advanceTimeBy(30_001); pump(); job.join()
        assertEquals(1, context.binds); assertEquals(352L, state.progress.requiredMb)
        assertEquals(CaptionStatus.LOW_MEMORY, state.progress.status)
    }

    @Test fun rejectedBindingAndTimeoutHaveDifferentReasons() = runTest(dispatcher) {
        val context = Binding().apply { allowed = false }
        val client = PolishCaptionClient(context, CaptionDevice { true })
        var state = CaptionPipelineState()
        client.arm()
        client.run(Input(), settings) { state = it }
        assertEquals(CaptionWorkerFailure.BIND_REJECTED, state.progress.workerFailure)
        assertEquals(0, context.unbinds)
        context.allowed = true
        client.arm()
        val job = launch { client.run(Input(), settings) { state = it } }
        pump()
        assertEquals(CaptionStatus.PREPARING, state.progress.status)
        advanceTimeBy(30_001)
        pump()
        job.join()
        assertEquals(CaptionWorkerFailure.CONNECT_TIMEOUT, state.progress.workerFailure)
        assertEquals(1, context.unbinds)
    }

    @Test fun aNullBinderCompletesTheRequestWithoutWaitingForAudio() = runTest(dispatcher) {
        val context = Binding()
        val client = PolishCaptionClient(context, CaptionDevice { true })
        var state = CaptionPipelineState()
        client.arm()
        val job = launch { client.run(Input(), settings) { state = it } }
        pump()
        context.failNullBinding()
        pump()
        job.join()
        assertEquals(CaptionWorkerFailure.NULL_BINDING, state.progress.workerFailure)
        assertEquals(1, context.unbinds)
    }

    private fun nativeRecord() = ByteBuffer.allocate(168).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(byteArrayOf(77, 78, 88, 67, 82, 49, 0, 0))
        putInt(7); putInt(1); putInt(101); putInt(8)
        putLong(0x1234); putLong(0)
        put("libmnx-whisper.so".toByteArray().copyOf(64)); put(ByteArray(64))
    }.array()

    @Test @Config(sdk = [30])
    fun android11UsesTheNativeRecordWhenSystemSignalAndTraceAreUnavailable() = runTest(dispatcher) {
        val context = Binding()
        val client = PolishCaptionClient(context, CaptionDevice { true })
        var state = CaptionPipelineState()
        client.arm()
        val job = launch { client.run(Input(), settings) { state = it } }
        pump(); context.connect(); pump()
        val file = checkNotNull(CaptionNativeCrashFiles.resolve(context, context.crashToken))
        file.writeBytes(nativeRecord())
        context.disconnect(); pump(); job.join()
        assertEquals(CaptionWorkerFailure.NATIVE_CRASH, state.progress.workerFailure)
        val crash = checkNotNull(state.progress.nativeCrash)
        assertEquals(7, crash.signal)
        assertEquals("BERGAMOT_TRANSLATE", crash.stage)
        assertEquals(listOf("libmnx-whisper.so +0x1234 pc"), crash.frames)
        assertTrue(CaptionDiagnosticJournal.snapshot().any { it.contains("status=RECORDED,version=1") })
        assertFalse(file.exists())
    }

    @Test fun anEarlierRunCannotSupplyTheNewWorkersCrashRecord() = runTest(dispatcher) {
        val context = Binding()
        val earlier = CaptionNativeCrashFiles(context)
        val file = checkNotNull(CaptionNativeCrashFiles.resolve(context, earlier.token))
        try {
            file.writeBytes(nativeRecord())
            val client = PolishCaptionClient(context, CaptionDevice { true })
            var state = CaptionPipelineState()
            client.arm()
            val job = launch { client.run(Input(), settings) { state = it } }
            pump(); context.connect(); pump()
            assertNotEquals(earlier.token, context.crashToken)
            context.disconnect(); pump(); job.join()
            assertEquals(CaptionWorkerFailure.DISCONNECTED, state.progress.workerFailure)
            assertNull(state.progress.nativeCrash)
        } finally { earlier.clear() }
    }


    @Test fun partialAndInvalidNativeWritesDoNotBecomeCrashReports() = runTest(dispatcher) {
        val context = Binding()
        val client = PolishCaptionClient(context, CaptionDevice { true })
        for (bytes in listOf(nativeRecord().copyOf(32), nativeRecord().copyOf(169), ByteArray(168))) {
            var state = CaptionPipelineState()
            client.arm()
            val job = launch { client.run(Input(), settings) { state = it } }
            pump(); context.connect(); pump()
            val file = checkNotNull(CaptionNativeCrashFiles.resolve(context, context.crashToken))
            file.writeBytes(bytes)
            context.disconnect(); pump(); job.join()
            assertEquals(CaptionWorkerFailure.DISCONNECTED, state.progress.workerFailure)
            assertNull(state.progress.nativeCrash)
            assertFalse(file.exists())
        }
    }

    @Test fun cancellingARequestDeletesItsPrivateNativeRecord() = runTest(dispatcher) {
        val context = Binding()
        val client = PolishCaptionClient(context, CaptionDevice { true })
        client.arm()
        val job = launch { client.run(Input(), settings) {} }
        pump(); context.connect(); pump()
        val file = checkNotNull(CaptionNativeCrashFiles.resolve(context, context.crashToken))
        file.writeBytes(ByteArray(0))
        job.cancel(); pump(); job.join()
        assertFalse(file.exists())
        assertEquals(1, context.unbinds)
    }

}