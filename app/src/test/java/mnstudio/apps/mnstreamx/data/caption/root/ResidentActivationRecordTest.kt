package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.domain.caption.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResidentActivationRecordTest {
    @get:Rule val folder = TemporaryFolder()
    @Test fun aButtonRefusalIsReadableWithoutAnyWorkerAttempt() {
        val value = ResidentActivationSnapshot(ResidentActivationState.REFUSED,
            ResidentActivationReason.BUDGETED_CONTROL_MISSING, 1796500000000, 137101)
        ResidentActivationRecord.write(folder.root, value)
        assertEquals(value, ResidentActivationRecord.read(folder.root))
        assertFalse(folder.root.resolve(ResidentLiveAttempt.FILE_NAME).exists())
    }
    @Test fun incompleteAndUntrustedRecordsFailClosed() {
        val file = folder.root.resolve(ResidentActivationRecord.FILE_NAME)
        for (text in listOf("{}", "not json", "{\"schema\":2}",
            "{\"schema\":1,\"state\":\"private-text\",\"reason\":\"NONE\",\"at_ms\":0,\"build_code\":0}")) {
            file.writeText(text); assertNull(ResidentActivationRecord.read(folder.root))
        }
    }
    @Test fun aFailedWriteDoesNotReplaceThePreviousCompleteRecord() {
        val value = ResidentActivationSnapshot(ResidentActivationState.ENABLED, ResidentActivationReason.NONE, 1, 2)
        ResidentActivationRecord.write(folder.root, value)
        val blocked = folder.newFile("not-a-directory")
        assertTrue(runCatching { ResidentActivationRecord.write(blocked, value) }.isFailure)
        assertEquals(value, ResidentActivationRecord.read(folder.root))
        assertFalse(folder.root.listFiles()!!.any { it.name.endsWith(".incoming") })
    }
}