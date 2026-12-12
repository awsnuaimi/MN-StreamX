package mnstudio.apps.mnstreamx.player.caption

import android.app.Application
import android.content.*
import android.os.*
import java.io.File
import java.nio.ByteBuffer
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import mnstudio.apps.mnstreamx.BuildConfig
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import mnstudio.apps.mnstreamx.data.caption.root.ResidentLiveRunner
import mnstudio.apps.mnstreamx.data.caption.root.ResidentLiveAttempt
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.CaptionDevice
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], application = Application::class)
@OptIn(ExperimentalCoroutinesApi::class)
class ResidentValidationStartTest {
    @get:Rule val folder = TemporaryFolder()
    private val dispatcher = StandardTestDispatcher()
    private val tap = CaptionAudioTap()
    private val settings = CaptionSettings(mode = CaptionMode.GENERATED, source = "pl",
        translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)
    private val binding by lazy { Binding(folder.root) }
    private val client by lazy { PolishCaptionClient(binding, CaptionDevice { true }) {} }
    private val flag get() = folder.root.resolve("root-caption-lab/resident-live-v1.flag")

    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun cleanup() { Dispatchers.resetMain() }

    // Only the isolated test directory gets a simulated receipt. No model or real service runs.
    private fun armFile(at: Long = System.currentTimeMillis() - 1000): Long {
        flag.parentFile!!.mkdirs()
        flag.writeText("resident-validation-v1:${DirectLabPolicy.REVISION}:${BuildConfig.VERSION_CODE}:$at")
        return at
    }

    private class Binding(private val directory: File) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getNoBackupFilesDir() = directory
        var binds = 0
        var unbinds = 0
        var starts = 0
        var receivedArm = 0L
        private val service = Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                PolishCaptionWire.START -> {
                    starts++
                    receivedArm = message.data.getLong("validationArmMs", 0L)
                    PolishCaptionWire.send(message.replyTo, PolishCaptionWire.DONE, message.arg1,
                        data = PolishCaptionWire.state(CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_STOPPED))))
                }
            }
            true
        })
        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            binds++
            conn.onServiceConnected(ComponentName(this, PolishCaptionService::class.java), service.binder)
            return true
        }
        override fun unbindService(conn: ServiceConnection) { unbinds++ }
    }

    @Test fun noSoundDoesNotStartNativeServiceOrConsumeActivation() = runTest(dispatcher) {
        armFile()
        client.arm()
        val job = launch { client.run(tap, settings) {} }
        advanceTimeBy(4000)
        job.cancel(CaptionStopped(CaptionStopOrigin.BINDING_DISPOSED))
        job.join()
        assertTrue(flag.isFile)
        assertEquals(0, binding.binds)
    }

    private fun TestScope.seconds(count: Int, rate: Int = 16000, frames: Int = rate) {
        val pcm = ByteBuffer.allocate(frames * 2)
        repeat(count) {
            tap.accept(pcm, testScheduler.currentTime * 1000, PcmFormat(rate, 1, 2))
            assertEquals(0, pcm.position())
            advanceTimeBy(1000)
            runCurrent()
        }
    }

    private fun TestScope.pump() {
        repeat(4) { runCurrent(); shadowOf(Looper.getMainLooper()).idle() }
        runCurrent()
    }

    @Test fun stablePcmSendsExactlyOneBoundStartAndNeverReplaysTheProbe() = runTest(dispatcher) {
        val stamp = armFile()
        client.arm()
        val progress = mutableListOf<CaptionStatus>()
        val job = launch { client.run(tap, settings) { progress += it.progress.status } }
        runCurrent()
        assertEquals(CaptionStatus.WAITING_AUDIO, progress.last())
        seconds(4)
        assertEquals(0, binding.binds)
        seconds(1)
        pump()
        job.join()
        assertEquals(1, binding.starts)
        assertEquals(stamp, binding.receivedArm)
        assertEquals(1, binding.unbinds)
        tap.openContinuous().use { assertTrue(it.windows.tryReceive().isFailure) }
    }

    @Test fun cancellingTransientChannelRequiresRetryAndReleasesProbe() = runTest(dispatcher) {
        armFile()
        client.arm()
        val first = launch { client.run(tap, settings) {} }
        runCurrent()
        seconds(3)
        first.cancel(CaptionStopped(CaptionStopOrigin.BINDING_CHANNEL_CHANGED))
        first.join()
        var state: CaptionStatus? = null
        client.run(tap, settings) { state = it.progress.status }
        assertEquals(CaptionStatus.POLISH_PAUSED, state)
        assertTrue(flag.exists())
        assertEquals(0, binding.binds)
        client.arm()
        val second = launch { client.run(tap, settings) {} }
        runCurrent()
        seconds(4)
        assertEquals(0, binding.binds)
        seconds(1)
        pump()
        second.join()
        assertEquals(1, binding.starts)
    }

    @Test fun aFlushAndFormatSwitchEachRestartTheAudioCheck() = runTest(dispatcher) {
        val result = async { tap.awaitValidationAudio() }
        runCurrent()
        seconds(3)
        tap.discontinuity()
        seconds(3)
        assertFalse(result.isCompleted)
        seconds(4, rate = 48000)
        assertFalse(result.isCompleted)
        seconds(1, rate = 48000)
        assertTrue(result.await())
        assertEquals(0L, tap.epoch.value)
    }

    @Test fun sparsePcmAndInitialBurstCannotConsumeAFlag() = runTest(dispatcher) {
        armFile()
        client.arm()
        var last: CaptionStatus? = null
        val job = launch { client.run(tap, settings) { last = it.progress.status } }
        runCurrent()
        seconds(1, frames = 96000)
        advanceTimeBy(2000)
        runCurrent()
        seconds(7, frames = 10)
        advanceTimeBy(2100)
        job.join()
        assertEquals(0, binding.binds)
        assertEquals(CaptionStatus.POLISH_PAUSED, last)
        assertTrue(flag.exists())
    }

    @Test fun newArmDuringProbeDoesNotTransferToAnOldStart() = runTest(dispatcher) {
        val original = armFile()
        client.arm()
        val job = launch { client.run(tap, settings) {} }
        runCurrent()
        seconds(4)
        armFile(original + 10)
        seconds(1)
        job.join()
        assertEquals(0, binding.binds)
        assertTrue(flag.exists())
    }

    @Test fun ordinarySerialAndNonArabicStartsStillBindImmediately() = runTest(dispatcher) {
        client.arm()
        val first = launch { client.run(tap, settings) {} }
        pump()
        first.join()
        assertEquals(1, binding.starts)
        armFile()
        client.arm()
        val next = launch { client.run(tap, settings.copy(target = CaptionLanguage.GERMAN)) {} }
        pump()
        next.join()
        assertEquals(2, binding.starts)
        assertEquals(0L, binding.receivedArm)
        assertTrue(flag.exists())
    }

    @Test fun memoryLossDuringAudioCheckDeniesStartAndKeepsTheActivation() = runTest(dispatcher) {
        var allowed = true
        val guarded = PolishCaptionClient(binding, CaptionDevice { allowed }) {}
        armFile()
        guarded.arm()
        var last: CaptionStatus? = null
        val job = launch { guarded.run(tap, settings) { last = it.progress.status } }
        runCurrent()
        seconds(4)
        allowed = false
        seconds(1)
        job.join()
        assertEquals(0, binding.binds)
        assertEquals(CaptionStatus.LOW_MEMORY, last)
        assertTrue(flag.isFile)
    }

    @Test fun serviceRejectsBothUnstampedAndSupersededStartsBeforeOpeningAnAttempt() = runTest(dispatcher) {
        val stamp = armFile()
        val runner = ResidentLiveRunner(binding)
        assertTrue(runner.enabled(settings))
        for (old in listOf(null, stamp - 1)) {
            val stale = object : CaptionAudioInput by tap, ResidentValidationHandoff {
                override val allowResidentTrial = true
                override val validationArmMs = old
                override fun requestSerialAfterValidation() = error("No handoff for a stale request")
            }
            var last: CaptionStatus? = null
            runner.run(stale) { last = it.progress.status }
            assertEquals(CaptionStatus.POLISH_PAUSED, last)
            assertFalse(flag.parentFile!!.resolve(ResidentLiveAttempt.FILE_NAME).exists())
            assertTrue(flag.isFile)
        }
    }
}
