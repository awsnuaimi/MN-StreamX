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
}