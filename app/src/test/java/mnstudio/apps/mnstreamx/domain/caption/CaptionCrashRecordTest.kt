package mnstudio.apps.mnstreamx.domain.caption

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class CaptionCrashRecordTest {
    private fun record(signal: Int = 7, stage: Int = 8, pid: Int = 101,
        name: String = "libmnx-whisper.so"): ByteArray =
        ByteBuffer.allocate(CaptionCrashRecord.SIZE).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(byteArrayOf(77, 78, 88, 67, 82, 49, 0, 0))
            putInt(signal); putInt(1); putInt(pid); putInt(stage)
            putLong(0x1234); putLong(0x5678)
            put(name.toByteArray().copyOf(64)); put("libc.so".toByteArray().copyOf(64))
        }.array()

    @Test fun nativeLayoutPreservesSignalStageAndRelativeFrames() {
        val parsed = checkNotNull(CaptionCrashRecord.parse(record()))
        assertEquals(7, parsed.signal); assertEquals(1, parsed.code); assertEquals(101, parsed.pid)
        assertEquals("BERGAMOT_TRANSLATE", parsed.stage)
        assertEquals(listOf("libmnx-whisper.so +0x1234 pc", "libc.so +0x5678 lr"), parsed.frames)
    }
    @Test fun incompleteUnrecognizedAndOversizedRecordsAreRejected() {
        for (bytes in listOf(ByteArray(0), record().copyOf(167), record().copyOf(169), ByteArray(168)))
            assertNull(CaptionCrashRecord.parse(bytes))
    }
    @Test fun signalsStagesAndProcessIdsAreValidated() {
        assertNull(CaptionCrashRecord.parse(record(signal = 9)))
        assertNull(CaptionCrashRecord.parse(record(stage = 10)))
        assertNull(CaptionCrashRecord.parse(record(pid = 0)))
        assertEquals("SIGFPE (8)", CaptionNativeCrash(signal = 8).summary().split(" | ")[1])
    }
    @Test fun pathsAndArbitraryTextCannotEnterTheCrashReport() {
        assertNull(CaptionCrashRecord.parse(record(name = "/data/private/token")))
        assertNull(CaptionCrashRecord.parse(record(name = "http:credential")))
        assertNull(CaptionCrashRecord.parse(record(name = "x".repeat(64))))
    }
}