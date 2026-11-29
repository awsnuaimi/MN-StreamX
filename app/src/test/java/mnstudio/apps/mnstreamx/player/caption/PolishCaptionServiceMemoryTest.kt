package mnstudio.apps.mnstreamx.player.caption

import android.content.Intent
import android.os.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import mnstudio.apps.mnstreamx.IptvApplication
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = IptvApplication::class)
@OptIn(ExperimentalCoroutinesApi::class)
class PolishCaptionServiceMemoryTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var controller: ServiceController<PolishCaptionService>
    private lateinit var service: PolishCaptionService
    private lateinit var client: Messenger
    private val messages = mutableListOf<Pair<Int, CaptionPipelineState?>>()
    private var check = CaptionResourceCheck(true, availableMb = 636, requiredMb = 288, systemThresholdMb = 160, systemLowMemory = false)
    private var preparations = 0

    @Before fun setup() {
        Dispatchers.setMain(dispatcher)
        controller = Robolectric.buildService(PolishCaptionService::class.java).create()
        service = controller.get()
        service.worker = dispatcher
        service.storage = CaptionStorageCoordinator()
        service.device = object : CaptionDevice {
            override fun canRun(target: String) = check.allowed
            override fun assess(target: String) = check
        }
        service.models = object : CaptionModels {
            override suspend fun prepare(progress: (Int) -> Unit): File {
                preparations++
                awaitCancellation()
            }
        }
        service.speech = SpeechEngineFactory { error("No native engine should be opened") }
        service.translators = CaptionTranslatorFactory { error("No translator should be opened") }
        client = Messenger(Handler(Looper.getMainLooper()) { message ->
            messages += message.what to PolishCaptionWire.read(message.data)
            true
        })
    }

    @After fun cleanup() {
        if (::controller.isInitialized) controller.destroy()
        dispatcher.scheduler.runCurrent()
        Dispatchers.resetMain()
    }

    private fun TestScope.pump() {
        repeat(4) { runCurrent(); shadowOf(Looper.getMainLooper()).idle() }
        runCurrent()
    }

    private fun TestScope.start() {
        val endpoint = Messenger(service.onBind(Intent()))
        PolishCaptionWire.send(endpoint, PolishCaptionWire.START, 1, client,
            Bundle().apply { putString("target", "ar") })
        pump()
        assertEquals(1, preparations)
    }

    @Test fun completeTrimWithHealthyRamKeepsTheRealServiceSessionAlive() = runTest(dispatcher) {
        start()
        service.onTrimMemory(80)
        pump()
        assertFalse(messages.any { it.first == PolishCaptionWire.DONE })
        val event = messages.last { it.first == PolishCaptionWire.MEMORY }.second!!.progress
        assertEquals(CaptionMemoryOrigin.TRIM, event.memoryOrigin)
        assertEquals(80, event.trimLevel)
        assertEquals(636L, event.availableMb)
        check = check.copy(allowed = false, failure = CaptionStatus.MEMORY_PRESSURE, availableMb = 130, systemLowMemory = true)
        service.onTrimMemory(80)
        pump()
        val stopped = messages.single { it.first == PolishCaptionWire.DONE }.second!!.progress
        assertEquals(CaptionStatus.MEMORY_PRESSURE, stopped.status)
        assertEquals(CaptionMemoryOrigin.TRIM, stopped.memoryOrigin)
        assertEquals(130L, stopped.availableMb)
        assertEquals(160L, stopped.systemThresholdMb)
        assertEquals(true, stopped.systemLowMemory)
    }

    @Test fun aBackgroundTrimChecksResidentHeadroomUsingTheRealResourcePolicy() = runTest(dispatcher) {
        var available = 636L
        service.device = object : CaptionDevice {
            override fun canRun(target: String) = assess(target).allowed
            override fun assess(target: String) = CaptionResourcePolicy.memory(target,
                available * CaptionResourcePolicy.MIB, 160 * CaptionResourcePolicy.MIB,
                systemLowMemory = false, reserveSystemHeadroom = true)
        }
        start()
        available = 250
        service.onTrimMemory(80)
        pump()
        assertFalse(messages.any { it.first == PolishCaptionWire.DONE })
        val event = messages.last { it.first == PolishCaptionWire.MEMORY }.second!!.progress
        assertEquals(250L, event.availableMb)
        assertEquals(200L, event.requiredMb)
        assertEquals(false, event.systemLowMemory)
    }

    @Test fun runningCriticalStillStopsWithItsMemorySnapshot() = runTest(dispatcher) {
        start()
        service.onTrimMemory(15)
        pump()
        val stopped = messages.single { it.first == PolishCaptionWire.DONE }.second!!.progress
        assertEquals(CaptionStatus.MEMORY_PRESSURE, stopped.status)
        assertEquals(CaptionMemoryOrigin.TRIM, stopped.memoryOrigin)
        assertEquals(15, stopped.trimLevel)
    }

    @Test fun lowMemoryCallbackIsStillAnAuthoritativeStop() = runTest(dispatcher) {
        start()
        service.onLowMemory()
        pump()
        val stopped = messages.single { it.first == PolishCaptionWire.DONE }.second!!.progress
        assertEquals(CaptionStatus.MEMORY_PRESSURE, stopped.status)
        assertEquals(CaptionMemoryOrigin.LOW_MEMORY_CALLBACK, stopped.memoryOrigin)
        assertNull(stopped.trimLevel)
    }
}