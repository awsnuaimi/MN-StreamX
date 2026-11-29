package mnstudio.apps.mnstreamx.data.caption

import org.junit.Assert.*
import org.junit.Test

class CaptionNativeCheckpointTest {
    @Test fun aKnownCheckpointSurvivesTheExitSummary() {
        assertEquals("VOSK_MODEL", CaptionNativeCheckpoint.read("MNX1:VOSK_MODEL".toByteArray()))
        assertEquals("BERGAMOT_UNPACK", CaptionNativeCheckpoint.read("MNX1:BERGAMOT_UNPACK".toByteArray()))
    }

    @Test fun unknownAndOlderSummariesAreNotMisattributed() {
        for (summary in listOf(null, "VOSK_MODEL".toByteArray(), "MNX1:other".toByteArray(), ByteArray(129))) {
            assertEquals("UNKNOWN", CaptionNativeCheckpoint.read(summary))
        }
    }
}