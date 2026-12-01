package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Assert.*
import org.junit.Test

class DirectLabPolicyTest {
    @Test fun lowMemorySignalAlwaysVetoes() {
        assertFalse(DirectLabPolicy.admitted(1024 * DirectLabPolicy.MIB, 0, true, 256))
    }
    @Test fun reserveIsNotCountedTwice() {
        val mib = DirectLabPolicy.MIB
        assertFalse(DirectLabPolicy.admitted(352 * mib, 64 * mib, false, 256))
        assertTrue(DirectLabPolicy.admitted(353 * mib, 64 * mib, false, 256))
        assertFalse(DirectLabPolicy.admitted(380 * mib, 128 * mib, false, 256))
    }
    @Test fun tokenBudgetMatchesHost() {
        assertEquals(16, DirectLabPolicy.tokenLimit(1))
        assertEquals(32, DirectLabPolicy.tokenLimit(10))
        assertEquals(48, DirectLabPolicy.tokenLimit(192))
        assertTrue(runCatching { DirectLabPolicy.tokenLimit(193) }.isFailure)
    }
    @Test fun memoryCountersUseKiB() {
        val raw = "Name:\tmnx\nVmRSS:\t123456 kB\nVmHWM: 234567 kB\n"
        assertEquals(123456L, DirectLabPolicy.memoryKb(raw, "VmRSS"))
        assertEquals(234567L, DirectLabPolicy.memoryKb(raw, "VmHWM"))
        assertNull(DirectLabPolicy.memoryKb("VmRSS: 123 MB", "VmRSS"))
        assertNull(DirectLabPolicy.memoryKb(raw, "VmSize"))
    }
    @Test fun onlyAuditedGraphsAndBoundedMetadataAllowed() {
        assertEquals(3, DirectLabPolicy.graphs.size)
        assertEquals(52761711L, DirectLabPolicy.limit("encoder_model.onnx"))
        assertEquals(65536L, DirectLabPolicy.limit("manifest.json"))
        assertFalse("../manifest.json" in DirectLabPolicy.names)
        assertTrue(runCatching { DirectLabPolicy.limit("../manifest.json") }.isFailure)
    }
}