package mnstudio.apps.mnstreamx.player.caption

import android.os.Bundle
import android.os.Message
import android.os.Messenger
import mnstudio.apps.mnstreamx.domain.caption.CaptionPipelineState
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal

internal object PolishCaptionWire {
    const val START = 1
    const val STOP = 2
    const val AUDIO = 3
    const val READY = 4
    const val ACK = 5
    const val STATE = 6
    const val DONE = 7
    const val LIMIT = 8
    const val MEMORY = 9
    const val MAX_SAMPLES = 80_000
    private val memoryFormat = Regex("stage=(MODEL|RECOGNIZER|RELEASED),heap_mb=[0-9]+,pss_mb=[0-9]+")
    private var lastMemory = emptyList<String>()

    fun send(to: Messenger, type: Int, id: Int, from: Messenger? = null, data: Bundle = Bundle()) {
        val message = Message.obtain(null, type, id, 0)
        message.replyTo = from
        message.data = data
        to.send(message)
    }

    fun state(value: CaptionPipelineState) = Bundle().apply {
        putSerializable("state", value)
        val measurements = CaptionDiagnosticJournal.snapshot()
            .filter { it.startsWith("VOSK_MEMORY |") }.takeLast(3)
            .map { it.substringAfter(" ms | ", "") }
        putStringArrayList("voskMemory", ArrayList(measurements))
    }

    @Suppress("DEPRECATION")
    @Synchronized fun read(data: Bundle): CaptionPipelineState? {
        data.classLoader = CaptionPipelineState::class.java.classLoader
        val value = data.getSerializable("state") as? CaptionPipelineState ?: return null
        val measurements = data.getStringArrayList("voskMemory")?.takeLast(3).orEmpty()
            .filter { it.length <= 64 && memoryFormat.matches(it) }
        if (measurements.isNotEmpty() && measurements != lastMemory) {
            measurements.forEach { CaptionDiagnosticJournal.record("VOSK_MEMORY", 0, it) }
            lastMemory = measurements
        }
        return value
    }
}