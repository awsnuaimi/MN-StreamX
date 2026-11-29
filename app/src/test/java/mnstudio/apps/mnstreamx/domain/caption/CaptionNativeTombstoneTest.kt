package mnstudio.apps.mnstreamx.domain.caption

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream
import mnstudio.apps.mnstreamx.domain.model.*
import org.junit.Assert.*
import org.junit.Test

class CaptionNativeTombstoneTest {
    private fun varint(value: Long): ByteArray {
        val output = ByteArrayOutputStream()
        var rest = value
        while (rest > 127) {
            output.write((rest.toInt() and 127) or 128)
            rest = rest ushr 7
        }
        output.write(rest.toInt())
        return output.toByteArray()
    }
    private fun number(field: Int, value: Long) = varint(field.toLong() shl 3) + varint(value)
    private fun message(field: Int, value: ByteArray) =
        varint((field.toLong() shl 3) or 2) + varint(value.size.toLong()) + value
    private fun text(field: Int, value: String) = message(field, value.toByteArray())
    private fun frame(library: String, function: String) =
        message(4, number(1, 0x4321) + text(4, function) + text(6, library))
    private fun thread(id: Long, frames: ByteArray) =
        message(16, number(1, id) + message(2, number(1, id) + frames))

    @Test fun readsOnlySymbolsFromTheCrashedThread() {
        val trace = number(6, 42) + message(10, number(1, 6)) +
            text(14, "terminating due to std::bad_alloc") +
            thread(17, frame("/system/lib/libc.so", "unrelated")) +
            thread(42, frame("/system/lib/libc.so", "abort") +
                frame("/data/app/private/base.apk!/lib/arm/libvosk.so", "vosk_model_new"))
        val result = CaptionNativeTombstone.parse(trace)
        assertEquals(6, result.signal)
        assertTrue(result.allocationFailure)
        assertEquals(listOf("libc.so +0x4321 abort", "libvosk.so +0x4321 vosk_model_new"), result.frames)
        assertFalse(result.toString().contains("private"))
        assertFalse(result.toString().contains("unrelated"))
    }

    @Test fun keepsTheSignalWhenTheTailIsTruncated() {
        val trace = message(10, number(1, 4)) + message(16, ByteArray(100))
        val result = CaptionNativeTombstone.parse(trace.copyOf(trace.size - 30))
        assertEquals(4, result.signal)
        assertTrue(result.frames.isEmpty())
    }

    @Test fun skipsUnknownFieldsAndSupportsReorderedThreadMaps() {
        val trace = thread(9, frame("libmnx-whisper.so", "translate")) +
            message(20, byteArrayOf(1, 2, 3)) + message(10, number(1, 11)) + number(6, 9)
        val result = CaptionNativeTombstone.parse(trace)
        assertEquals(11, result.signal)
        assertEquals("libmnx-whisper.so +0x4321 translate", result.frames.single())
    }

    @Test fun malformedAndOversizedInputsStayBounded() {
        for (bytes in listOf(byteArrayOf(-1, -1), ByteArray(30) { -128 },
            byteArrayOf(0), byteArrayOf(10, -1, -1, -1, -1, -1, -1, -1, -1, -1, 2),
            ByteArray(CaptionNativeTombstone.MAX_BYTES + 1))) {
            assertEquals(CaptionNativeTombstone.Details(), CaptionNativeTombstone.parse(bytes))
        }
        val input = object : ByteArrayInputStream(ByteArray(CaptionNativeTombstone.MAX_BYTES + 100)) {
            var consumed = 0
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                val read = super.read(bytes, offset, count)
                if (read > 0) consumed += read
                return read
            }
        }
        CaptionNativeTombstone.read(input)
        assertEquals(CaptionNativeTombstone.MAX_BYTES, input.consumed)
    }

    @Test fun nativeDetailsSurviveTheRealCaptionStateSerialization() {
        val crash = CaptionNativeCrash("VOSK_MODEL", 6, "armeabi-v7a", listOf("libvosk.so +0x4321 vosk_model_new"), true)
        val state = CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_STOPPED,
            workerFailure = CaptionWorkerFailure.NATIVE_CRASH, nativeCrash = crash))
        val output = ByteArrayOutputStream()
        ObjectOutputStream(output).use { it.writeObject(state) }
        val restored = ObjectInputStream(ByteArrayInputStream(output.toByteArray())).use {
            it.readObject() as CaptionPipelineState
        }
        assertEquals(crash, restored.progress.nativeCrash)
        assertTrue(crash.report().contains("SIGABRT (6)"))
    }

    @Test fun aLargeBacktraceIsLimitedToTwelveFrames() {
        val frames = (1..40).map { frame("libvosk.so", "function$it") }.reduce(ByteArray::plus)
        val result = CaptionNativeTombstone.parse(number(6, 42) + thread(42, frames))
        assertEquals(12, result.frames.size)
    }
}