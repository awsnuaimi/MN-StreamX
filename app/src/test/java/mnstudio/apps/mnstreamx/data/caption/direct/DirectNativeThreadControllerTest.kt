package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Assert.*
import org.junit.Test

class DirectNativeThreadControllerTest {
    private val mib = DirectLabPolicy.MIB
    private fun DirectNativeThreadController.pick(free: Long = 400, thermal: Int? = 0,
        qualified: Boolean = true, shared: Boolean = true, cores: Int = 4,
        rss: Long = 50 * 1024, low: Boolean = false, threshold: Long = 64) =
        select(shared, qualified, cores, thermal, free * mib, threshold * mib, rss, low)

    @Test fun requiresTwoConsecutiveHeadroomChecks() {
        val c = DirectNativeThreadController()
        assertEquals(DirectNativeThreadController.Reason.WARMUP, c.pick().reason)
        assertEquals(2, c.pick().threads)
        assertEquals(2, c.pick(free = 313).threads)
        assertEquals(1, c.pick(free = 312).threads)
        assertEquals(1, c.pick().threads)
        assertEquals(2, c.pick().threads)
    }
    @Test fun memoryMarginsNeverRelaxExistingAdmission() {
        val c = DirectNativeThreadController()
        assertEquals(DirectNativeThreadController.Reason.MEMORY, c.pick(free = 320).reason)
        assertEquals(1, c.pick(free = 321).threads)
        assertEquals(2, c.pick(free = 321).threads)
        assertEquals(1, c.pick(free = 500, threshold = 300).threads)
        assertEquals(1, c.pick(low = true).threads)
        assertEquals(1, c.pick(rss = 0).threads)
        assertEquals(1, c.pick(rss = 128 * 1024 + 1L).threads)
        assertEquals(1, c.pick(threshold = -1).threads)
    }
    @Test fun unknownThermalAndUnqualifiedRoutesStayAtOneThread() {
        val c = DirectNativeThreadController()
        repeat(3) {
            assertEquals(DirectNativeThreadController.Reason.THERMAL, c.pick(thermal = null).reason)
            assertEquals(DirectNativeThreadController.Reason.THERMAL, c.pick(thermal = 2).reason)
            assertEquals(DirectNativeThreadController.Reason.UNQUALIFIED, c.pick(qualified = false).reason)
            assertEquals(DirectNativeThreadController.Reason.ORIGINAL, c.pick(shared = false).reason)
            assertEquals(DirectNativeThreadController.Reason.CPU, c.pick(cores = 3).reason)
        }
        assertEquals(1, c.pick().threads)
        assertEquals(2, c.pick(thermal = 1).threads)
        assertEquals(1, c.pick(thermal = 3).threads)
    }
    @Test fun deadlineOrMemoryBackoffRequiresThreeEligibleCyclesAndFreshWarmup() {
        val c = DirectNativeThreadController()
        c.pick(); assertEquals(2, c.pick().threads)
        c.backoff()
        repeat(3) { assertEquals(DirectNativeThreadController.Reason.COOLDOWN, c.pick().reason) }
        assertEquals(DirectNativeThreadController.Reason.WARMUP, c.pick().reason)
        assertEquals(2, c.pick().threads)
    }
    @Test fun lastReportCanTrialTwoThreadsWithoutChangingSingleAdmissionLimits() {
        val c = DirectNativeThreadController()
        assertEquals(1, c.pick(free = 339).threads)
        assertEquals(2, c.pick(free = 366).threads)
        assertEquals(2, c.pick(free = 332).threads)
        assertEquals(1, c.pick(free = 300).threads)
        // 300 MiB can still admit the existing single-input serial route at T1.
        assertTrue(DirectLabPolicy.admitted(300 * mib, 64 * mib, false, 192))
    }
}
