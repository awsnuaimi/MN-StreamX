package mnstudio.apps.mnstreamx.data.caption.root

import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import org.junit.Assert.*
import org.junit.Test

class RootEnduranceLatencyTest {
    private val audioStart = 57_000L

    private fun record(metrics: RootEnduranceMetrics, index: Int, total: Long, accepted: Boolean = true) {
        val mediaEnd = index * 6_000L + 3_510L
        val ready = audioStart + mediaEnd + 807
        metrics.offer(true, 1)
        metrics.begin(ready, ready + 1)
        metrics.finish(ready, audioStart + mediaEnd + total, mediaEnd * 1_000L, audioStart, accepted,
            RootEnduranceMetrics.Stages((mediaEnd + 790) * 1_000L, ready + 1, ready + 108, 407))
    }

    @Test fun splitUsesTheActualUtteranceAndNeverAddsGuardTimeTwice() {
        val metrics = RootEnduranceMetrics(true)
        record(metrics, 0, 2940)
        val snap = metrics.snapshot()
        assertEquals(807L, snap.mediaToEndpoint.p95)
        assertEquals(2133L, snap.endpointLatency.p95)
        val row = snap.slowest.single()
        assertEquals(3510L, row.mediaEndMs)
        assertEquals(790L, row.tailMs)
        assertEquals(17L, row.inputLagMs)
        assertEquals(1L, row.queueMs)
        assertEquals(107L, row.admissionMs)
        assertEquals(2025L, row.translationMs)
        assertEquals(407L, row.mtChecksMs)
        assertEquals(2940L, row.totalMs)
        assertEquals(row.totalMs, row.tailMs + row.inputLagMs + row.queueMs + row.admissionMs + row.translationMs)
    }

    @Test fun slowResultsOutsideTheFirstTwelveStillCountInTheFullP95() {
        val metrics = RootEnduranceMetrics(true)
        // Constructed timings reproduce the reported quantiles without assuming actual per-job timings.
        repeat(47) { record(metrics, it, 2940) }
        record(metrics, 47, 5758)
        record(metrics, 48, 6174)
        record(metrics, 49, 5900)
        val snap = metrics.snapshot()
        assertEquals(50, snap.completed)
        assertEquals(50, snap.mediaEndLatency.count)
        assertEquals(2940L, snap.mediaEndLatency.p50)
        assertEquals(5758L, snap.mediaEndLatency.p95)
        assertEquals(6174L, snap.mediaEndLatency.max)
        assertEquals(3, snap.aboveLimit)
        assertEquals(0, snap.unmatched)
        assertEquals(listOf(49, 50, 48, 1, 2, 3), snap.slowest.map { it.attempt })
        assertEquals(1L, snap.queueAge.max)
        val row = LiveAudioValidationPolicy.Endurance(300000, 4800000, 50, 50, 50, 50, 0,
            0, 338312, 338736, 1.00575, 394706944, 0, true, true, 0, 0, 1, 1, 2,
            snap.mediaEndLatency.p95, 170)
        assertFalse(LiveAudioValidationPolicy.qualifies(row, true))
        assertTrue(LiveAudioValidationPolicy.qualifies(row.copy(p95MediaAgeMs = 4000), true))
        assertFalse(LiveAudioValidationPolicy.qualifies(row.copy(p95MediaAgeMs = 4001), true))
        assertFalse(LiveAudioValidationPolicy.qualifies(row.copy(p95MediaAgeMs = 4000, p95InputLagMs = 2501), true))
    }

    @Test fun inclusiveLimitIsUnchangedAndRejectedAttemptsAreExcluded() {
        val metrics = RootEnduranceMetrics(true)
        repeat(48) { record(metrics, it, 4000) }
        record(metrics, 48, 6200, accepted = false)
        record(metrics, 49, 4001)
        val snap = metrics.snapshot()
        assertEquals(50, snap.completed)
        assertEquals(49, snap.mediaToEndpoint.count)
        assertEquals(49, snap.mediaEndLatency.count)
        assertEquals(4000L, snap.mediaEndLatency.p95)
        assertEquals(1, snap.aboveLimit)
        assertEquals(50, snap.slowest.first().attempt)
        assertFalse(snap.slowest.any { it.attempt == 49 })
        assertEquals(6, snap.slowest.size)
    }

    @Test fun missingOrInconsistentDetailCannotHideAnOverrun() {
        val metrics = RootEnduranceMetrics(true)
        val ready = 2000L
        for (detail in listOf(null, RootEnduranceMetrics.Stages(999999, 2020, 2030, 0),
            RootEnduranceMetrics.Stages(2100000, 2020, 2030, 0),
            RootEnduranceMetrics.Stages(1000000, 1999, 2030, 0),
            RootEnduranceMetrics.Stages(1000000, 2020, 2019, 0),
            RootEnduranceMetrics.Stages(1000000, 2020, 7000, 0))) {
            metrics.finish(ready, 6000L, 1000000L, 0L, true, detail)
        }
        val snap = metrics.snapshot()
        assertEquals(6, snap.unmatched)
        assertEquals(6, snap.aboveLimit)
        assertEquals(5000L, snap.mediaEndLatency.p95)
        assertTrue(snap.slowest.isEmpty())
    }

    @Test fun flushUsesCeilingForFractionalMillisecondMediaTimes() {
        val metrics = RootEnduranceMetrics(true)
        metrics.finish(2005L, 4000L, 999001L, 0L, true, RootEnduranceMetrics.Stages(1000001, 2006, 2010, 0))
        val row = metrics.snapshot().slowest.single()
        assertEquals(1L, row.tailMs)
        assertEquals(1004L, row.inputLagMs)
        assertEquals(3000L, row.totalMs)
    }

    @Test fun fastDeliveryHasNoSyntheticMediaTiming() {
        val metrics = RootEnduranceMetrics(false)
        record(metrics, 0, 6000)
        val snap = metrics.snapshot()
        assertEquals(1, snap.endpointLatency.count)
        assertEquals(0, snap.mediaToEndpoint.count)
        assertEquals(0, snap.aboveLimit)
        assertEquals(0, snap.unmatched)
        assertTrue(snap.slowest.isEmpty())
    }

    @Test fun eachValidationGraphHasOneForcedProbeAndTokensRetainTheirOwnCheck() {
        val events = mutableListOf<String>()
        val steps = ResidentStepChecks(true, { events.add("active") }) { events.add("probe=$it") }
        steps.graph()
        steps.deadline = { events.add("deadline") }
        steps.graph()
        steps.token()
        steps.deadline = null
        steps.graph()
        assertEquals(listOf("active", "probe=true", "deadline", "probe=true",
            "deadline", "probe=false", "active", "probe=true"), events)
        val legacy = mutableListOf<Boolean>()
        val normal = ResidentStepChecks(false, {}, legacy::add)
        normal.graph()
        normal.token()
        assertEquals(listOf(false, false), legacy)
    }

    @Test fun cancellationDeadlinesAndRefusalsAreNeverSwallowedOrRetried() {
        var probes = 0
        val cancelled = java.util.concurrent.CancellationException()
        val refusal = IllegalStateException("guard")
        val steps = ResidentStepChecks(true, { throw cancelled }) { probes++; throw refusal }
        assertSame(cancelled, assertThrows(java.util.concurrent.CancellationException::class.java) { steps.graph() })
        steps.deadline = { error("deadline") }
        assertEquals("deadline", assertThrows(IllegalStateException::class.java) { steps.token() }.message)
        assertEquals(0, probes)
        steps.deadline = {}
        assertSame(refusal, assertThrows(IllegalStateException::class.java) { steps.graph() })
        assertEquals(1, probes)
    }

    @Test fun processCountersRequireAnExactKeyLineAndAKibValue() {
        val status = "Name:\tVmRSS: 88 kB\nRssVmRSS: 11 kB\nVmHWM:\t 338736 kB \r\nVmRSS:  338312\tkB"
        assertEquals(338736L, DirectLabPolicy.memoryKb(status, "VmHWM"))
        assertEquals(338312L, DirectLabPolicy.memoryKb(status, "VmRSS"))
        assertEquals(12L, DirectLabPolicy.memoryKb("VmRSS:\t12 kB\n", "VmRSS"))
        for (row in listOf("0 kB", "-1 kB", "9223372036854775808 kB", "12 MB", "12kB",
            "12 kB extra", "12\n kB", "\n12 kB", "", "kB", "2.5 kB", "1 kB2")) {
            assertNull(row, DirectLabPolicy.memoryKb("VmRSS: $row\nVmRSS: 42 kB\n", "VmRSS"))
        }
        assertNull(DirectLabPolicy.memoryKb("Name: VmRSS: 7 kB\n", "VmRSS"))
        assertNull(DirectLabPolicy.memoryKb("VmRSSX: 9 kB", "VmRSS"))
    }
}
