package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.data.caption.direct.DirectSharedGraphFailure
import mnstudio.apps.mnstreamx.data.caption.direct.DirectSharedRetry
import org.junit.Assert.*
import org.junit.Test

class SerialSharedPolicyTest {
    private val hash = "a".repeat(64)
    private val valid = SerialSharedPolicy.Evidence(SerialSharedPolicy.MODE, 140000, "revision",
        true, true, SerialSharedPolicy.GRAPH_POLICY, true, 1, 1, 180948, 181108, 12, hash, 37601)
    private fun allowed(value: SerialSharedPolicy.Evidence = valid) =
        SerialSharedPolicy.qualifies(value, 140000, "revision", hash, 43631)
    @Test fun matchingCurrentBuildQualifies() { assertTrue(allowed()) }
    @Test fun oldBuildOrRevisionIsRejected() {
        assertFalse(allowed(valid.copy(build = 139401)))
        assertFalse(allowed(valid.copy(revision = "old")))
    }
    @Test fun incompleteOrNonFreshEvidenceIsRejected() {
        assertFalse(allowed(valid.copy(completed = false)))
        assertFalse(allowed(valid.copy(fresh = false)))
        assertFalse(allowed(valid.copy(sampleCount = 11)))
    }
    @Test fun parityAndFingerprintAreRequired() {
        assertFalse(allowed(valid.copy(parity = false)))
        assertFalse(allowed(valid.copy(storeDigest = "b".repeat(64))))
        assertFalse(allowed(valid.copy(storeDigest = "")))
        assertFalse(allowed(valid.copy(graphPolicy = "different")))
    }
    @Test fun multithreadLabResultsCannotActivateLive() {
        for (threads in 2..4) {
            assertEquals(threads, SerialSharedPolicy.threads("${SerialSharedPolicy.MODE}-${threads}t"))
            assertFalse(allowed(valid.copy(threads = threads)))
            assertFalse(allowed(valid.copy(mode = "${SerialSharedPolicy.MODE}-${threads}t")))
        }
        assertEquals(1, SerialSharedPolicy.threads(SerialSharedPolicy.MODE))
        assertNull(SerialSharedPolicy.threads("live"))
        assertNull(SerialSharedPolicy.threads("${SerialSharedPolicy.MODE}-5t"))
        assertFalse(allowed(valid.copy(interThreads = 2)))
    }
    @Test fun invalidOrExcessiveMemoryIsRejected() {
        for (rss in listOf(0L, -1L, 393217L)) assertFalse(allowed(valid.copy(peakRss = rss)))
        assertFalse(allowed(valid.copy(hwm = 393217)))
        assertFalse(allowed(valid.copy(hwm = 1)))
        assertTrue(allowed(valid.copy(peakRss = 393216, hwm = 393216)))
    }
    @Test fun candidateMustNotBeSlowerThanControl() {
        assertTrue(allowed(valid.copy(translationMs = 43631)))
        assertFalse(allowed(valid.copy(translationMs = 43632)))
        assertFalse(allowed(valid.copy(translationMs = 0)))
    }
    @Test fun retryPreservesAlreadyResolvedIndices() {
        assertEquals(listOf(0, 1, 2), DirectSharedRetry.pending(booleanArrayOf(false, false, false)))
        assertEquals(listOf(1), DirectSharedRetry.pending(booleanArrayOf(true, false, true)))
        assertTrue(DirectSharedRetry.pending(booleanArrayOf(true, true)).isEmpty())
    }
    @Test fun cleanupFailureVetoesRetry() {
        assertTrue(DirectSharedRetry.allowed(DirectSharedGraphFailure(IllegalStateException())))
        val suppressed = DirectSharedGraphFailure(IllegalStateException()).apply { addSuppressed(Exception()) }
        assertFalse(DirectSharedRetry.allowed(suppressed))
        val cause = IllegalStateException().apply { addSuppressed(Exception()) }
        assertFalse(DirectSharedRetry.allowed(DirectSharedGraphFailure(cause)))
    }
    @Test fun onlyMatchingFasterTwoThreadEvidenceCanQualifyForTheGuardedTrial() {
        val t2 = valid.copy(mode = "${SerialSharedPolicy.MODE}-2t", threads = 2,
            translationMs = 26612, peakRss = 175000, hwm = 176000)
        fun qualify(e: SerialSharedPolicy.Evidence = t2, baseline: SerialSharedPolicy.Evidence = valid) =
            SerialSharedPolicy.qualifiesT2(e, baseline, 140000, "revision", hash, 43631)
        assertTrue(qualify())
        assertFalse(qualify(t2.copy(translationMs = 36000)))
        assertFalse(qualify(t2.copy(build = 139501)))
        assertFalse(qualify(t2.copy(storeDigest = "b".repeat(64))))
        assertFalse(qualify(t2.copy(parity = false)))
        assertFalse(qualify(t2.copy(threads = 3, mode = "${SerialSharedPolicy.MODE}-3t")))
        assertFalse(qualify(t2.copy(hwm = 200000)))
        assertFalse(qualify(baseline = valid.copy(completed = false)))
    }
}
