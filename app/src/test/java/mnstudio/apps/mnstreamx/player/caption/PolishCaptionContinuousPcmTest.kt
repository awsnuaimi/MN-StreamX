package mnstudio.apps.mnstreamx.player.caption

import android.app.Application
import android.content.ComponentName
import android.content.ContextWrapper
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Messenger
import java.nio.ByteBuffer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import mnstudio.apps.mnstreamx.domain.caption.PcmFormat
import mnstudio.apps.mnstreamx.domain.model.CaptionMode
import mnstudio.apps.mnstreamx.domain.model.CaptionSettings
import mnstudio.apps.mnstreamx.domain.model.TranslationBackend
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
class PolishCaptionContinuousPcmTest {
    private val dispatcher = StandardTestDispatcher()
    @Before fun setup() { Dispatchers.setMain(dispatcher) }
    @After fun cleanup() { Dispatchers.resetMain() }

    private class Binding(private val continuous: Boolean?) : ContextWrapper(RuntimeEnvironment.getApplication()) {
        lateinit var connection: ServiceConnection
        val packets = mutableListOf<ShortArray>()
        var unbound = false
        private val component = ComponentName(this, PolishCaptionService::class.java)
        private val service = Messenger(Handler(Looper.getMainLooper()) { message ->
            when (message.what) {
                PolishCaptionWire.START -> {
                    val data = Bundle().apply { continuous?.let { putBoolean("continuousPcm", it) } }
                    PolishCaptionWire.send(message.replyTo, PolishCaptionWire.READY, message.arg1, data = data)
                }
                PolishCaptionWire.AUDIO -> {
                    packets += checkNotNull(message.data.getShortArray("pcm"))
                    PolishCaptionWire.send(message.replyTo, PolishCaptionWire.ACK, message.arg1)
                }
                PolishCaptionWire.STOP ->
                    PolishCaptionWire.send(message.replyTo, PolishCaptionWire.STOP_ACK, message.arg1)
            }
            true
        })
        override fun bindService(intent: Intent, conn: ServiceConnection, flags: Int): Boolean {
            connection = conn; return true
        }
        override fun unbindService(conn: ServiceConnection) { unbound = true }
        fun connect() = connection.onServiceConnected(component, service.binder)
    }

    private fun TestScope.pump() {
        repeat(5) { runCurrent(); shadowOf(Looper.getMainLooper()).idle() }
        runCurrent()
    }

    @Test fun residentReadySelectsAContinuousFeedAndTransfersRealQuietSamplesThroughMessenger() = runTest(dispatcher) {
        val binding = Binding(true); val input = CaptionAudioTap().apply { limitWindow(2000) }
        val client = PolishCaptionClient(binding, CaptionDevice { true })
        client.arm()
        val job = launch { client.run(input, CaptionSettings(mode = CaptionMode.GENERATED,
            translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)) {} }
        pump(); binding.connect(); pump()
        input.accept(ByteBuffer.allocate(64000), 0, PcmFormat(16000, 1, 2)); pump()
        assertEquals(4, binding.packets.size)
        assertTrue(binding.packets.all { packet -> packet.size == 8000 && packet.all { it == 0.toShort() } })
        job.cancel(); pump(); job.join(); assertTrue(binding.unbound)
    }

    @Test fun batchAndLegacyReadyKeepTheirExistingEmptySilenceMarkers() = runTest(dispatcher) {
        for (policy in listOf(false, null)) {
            val binding = Binding(policy); val input = CaptionAudioTap().apply { limitWindow(2000) }
            val client = PolishCaptionClient(binding, CaptionDevice { true })
            client.arm()
            val job = launch { client.run(input, CaptionSettings(mode = CaptionMode.GENERATED,
                translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK)) {} }
            pump(); binding.connect(); pump()
            input.accept(ByteBuffer.allocate(64000), 0, PcmFormat(16000, 1, 2)); pump()
            assertTrue(binding.packets.single().isEmpty())
            job.cancel(); pump(); job.join(); assertTrue(binding.unbound)
        }
    }
}