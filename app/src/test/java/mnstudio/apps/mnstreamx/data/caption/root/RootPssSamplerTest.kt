package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.*
import org.junit.Test

class RootPssSamplerTest {
    @Test fun cachedReadsAvoidAProbeOnEveryDecoderToken() {
        var clock = 0L
        var calls = 0
        val sampler = RootPssSampler({ clock }, { calls++; 123L })
        assertEquals(123L, sampler.sample().kiB)
        clock = 99
        assertEquals(99L, sampler.sample().ageMillis)
        assertEquals(1, calls)
        clock = 100
        assertEquals(0L, sampler.sample().ageMillis)
        assertEquals(2, calls)
    }
    @Test fun projectedAdmissionCanForceAFreshSample() {
        var calls = 0
        val sampler = RootPssSampler({ 0 }, { ++calls * 100L })
        assertEquals(100L, sampler.sample().kiB)
        assertEquals(200L, sampler.sample(force = true).kiB)
        assertEquals(2, calls)
    }
    @Test fun peakSurvivesLowerLaterReadings() {
        var reading = 200L
        val sampler = RootPssSampler({ 0 }, { reading })
        assertEquals(200L, sampler.sample().peakKiB)
        reading = 100
        val sample = sampler.sample(force = true)
        assertEquals(100L, sample.kiB)
        assertEquals(200L, sample.peakKiB)
    }
    @Test fun probeCostAndCountAreReportedWithoutInventingTiming() {
        var clock = 0L
        val sampler = RootPssSampler({ clock }, { clock += 7; 100L })
        sampler.sample()
        val sample = sampler.sample(force = true)
        assertEquals(2L, sample.probes)
        assertEquals(14L, sample.probeMillis)
        assertEquals(0L, sample.ageMillis)
    }
    @Test fun unavailablePssIsLeftForAdmissionToReject() {
        val sampler = RootPssSampler({ 0 }, { 0 })
        assertEquals(0L, sampler.sample().kiB)
    }
    @Test fun slowProbesAreNotRepeatedByEveryHundredMillisecondPoll() {
        var clock = 0L
        var reads = 0
        val sampler = RootPssSampler({ clock }, { reads++; clock += 87; 300L },
            intervalMillis = RootPssSampler.STEADY_INTERVAL_MS)
        sampler.sample()
        val ended = clock
        repeat(4) { index ->
            clock = ended + (index + 1) * 100L
            val cached = sampler.sample()
            assertEquals(1, reads)
            assertEquals((index + 1) * 100L, cached.ageMillis)
        }
        clock = ended + 500
        val fresh = sampler.sample()
        assertEquals(2, reads); assertEquals(174L, fresh.probeMillis)
        assertEquals(0L, fresh.ageMillis)
    }
    @Test fun explicitCheckpointsRemainFreshInsideTheLongerRoutineInterval() {
        var clock = 0L; var reads = 0
        val sampler = RootPssSampler({ clock }, { ++reads * 100L },
            intervalMillis = RootPssSampler.STEADY_INTERVAL_MS)
        sampler.sample(); clock = 1
        val forced = sampler.sample(force = true)
        assertEquals(200L, forced.kiB); assertEquals(1L, forced.forcedProbes)
        clock = 2
        assertEquals(200L, sampler.sample().kiB)
        assertEquals(2, reads)
    }
    @Test fun aBackwardClockForcesANewReadingInsteadOfExtendingTheCache() {
        var clock = 500L; var reads = 0
        val sampler = RootPssSampler({ clock }, { ++reads * 100L }, 500)
        sampler.sample(); clock = 100
        assertEquals(200L, sampler.sample().kiB); assertEquals(2, reads)
    }
    @Test fun aBadReadingCannotKeepTheOldHealthyValue() {
        var reading = 200L
        val sampler = RootPssSampler({ 0 }, { reading }, 500)
        sampler.sample(); reading = 0
        assertEquals(0L, sampler.sample(force = true).kiB)
    }
    @Test fun samplingIntervalsAreBounded() {
        assertThrows(IllegalArgumentException::class.java) { RootPssSampler({ 0 }, { 1 }, 99) }
        assertThrows(IllegalArgumentException::class.java) { RootPssSampler({ 0 }, { 1 }, 1001) }
    }
    @Test fun aFreshCheckpointStillRejectsPssAboveTheExistingBudget() {
        var reading = 300 * 1024L
        val sampler = RootPssSampler({ 0 }, { reading }, 500)
        sampler.sample(); reading = 360 * 1024L
        val fresh = sampler.sample(force = true)
        val memory = mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridPolicy.Memory(
            400 * 1024L, 400 * 1024L, 600 * 1048576L, 64 * 1048576L, false)
        assertEquals("pss-limit", RootLabMemoryProfile.refusal(RootLabMemoryProfile.Limits.BUDGETED,
            memory, fresh.kiB))
    }
    @Test fun theSamePollingAndCheckpointScheduleSpendsLessTimeInSlowPssReads() {
        fun run(interval: Long): RootPssSampler.Sample {
            var clock = 0L
            val sampler = RootPssSampler({ clock }, { clock += 87; 300L }, interval)
            repeat(180) { tick ->
                clock = tick * 100L
                sampler.sample(force = tick % 60 == 0)
            }
            return sampler.sample()
        }
        val old = run(100); val current = run(RootPssSampler.STEADY_INTERVAL_MS)
        assertEquals(3L, old.forcedProbes); assertEquals(old.forcedProbes, current.forcedProbes)
        assertTrue(current.probes < old.probes)
        assertTrue(current.probeMillis < old.probeMillis)
    }
}