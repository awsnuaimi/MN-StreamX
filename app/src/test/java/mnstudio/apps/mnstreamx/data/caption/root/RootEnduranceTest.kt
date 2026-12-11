package mnstudio.apps.mnstreamx.data.caption.root

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import mnstudio.apps.mnstreamx.data.caption.direct.DirectHybridPolicy
import org.junit.Assert.*
import org.junit.Test

class RootEnduranceTest {
    @Test fun onlyExplicitModesGetLongerDeadlinesAndTwoThreads() {
        assertEquals(7, RootEndurancePolicy.plans.size)
        for (plan in RootEndurancePolicy.plans) {
            assertEquals(plan, RootEndurancePolicy.plan(plan.mode))
            assertEquals(2, RootLabThreadPolicy.intraOpThreads(plan.mode))
            assertEquals(RootLabThreadPolicy.CONTROL_MODE, RootLabThreadPolicy.requiredControl(plan.mode))
            assertTrue(RootLabThreadPolicy.comparisonReady(plan.mode, RootLabThreadPolicy.CONTROL_MODE, "passed", 2))
            assertFalse(RootLabThreadPolicy.comparisonReady(plan.mode, RootLabThreadPolicy.CONTROL_THREE, "passed", 3))
            assertEquals(393216L, RootLabMemoryProfile.forMode(plan.mode).rssKiB)
            assertEquals(100L, RootLabProbePolicy.reuseMillis(plan.mode))
            assertTrue(plan.deadlineMillis > plan.seconds * 1000L)
            assertEquals(plan.deadlineMillis + 30000L, RootEndurancePolicy.watchdogMillis(plan.mode))
        }
        assertNull(RootEndurancePolicy.plan("endurance-fast-60-extra"))
        assertEquals(180000L, RootEndurancePolicy.deadlineMillis("continuous-speech"))
        assertEquals(240000L, RootEndurancePolicy.watchdogMillis("continuous-speech"))
        assertEquals(0L, RootLabProbePolicy.reuseMillis("continuous-speech"))
    }
    @Test fun repeatedFixtureHasExactSamplesAndContinuousTimeForFiveMinutes() {
        RootRepeatedAudio(300).use { audio ->
            var samples = 0L; var chunks = 0
            while (true) {
                val window = audio.next() ?: break
                assertEquals(samples * 1_000_000L / 16000, window.startUs)
                assertEquals(1600, window.samples.size)
                samples += window.samples.size; chunks++
            }
            assertEquals(4_800_000L, samples); assertEquals(3000, chunks)
            assertEquals(audio.sampleCount, samples); assertNull(audio.next())
        }
    }
    @Test fun fiveMinuteInputPreservesRecognizerContinuityAndFinalizesOnce() {
        var accepted = 0; var finalized = 0; var resets = 0
        val recognizer = object : RootSpeechRecognizer {
            override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? { accepted++; return null }
            override fun finish(): RootSpeechRecognizer.Endpoint { finalized++; return RootSpeechRecognizer.Endpoint("koniec") }
            override fun reset() { resets++ }
        }
        val stream = RootSpeechStream(recognizer)
        val segments = mutableListOf<RootSpeechStream.Segment>()
        RootRepeatedAudio(300).use { audio ->
            while (true) stream.accept(audio.next() ?: break, delivered = segments::add)
        }
        stream.finish(segments::add)
        assertEquals(3000, accepted); assertEquals(1, finalized); assertEquals(0, resets)
        assertEquals(4_800_000L, stream.audioSamples); assertEquals(0L, stream.gapsUs)
        assertEquals(300_000_000L, segments.single().endUs)
    }
    @Test fun newStopReasonsRemainExplicitWithoutPrivateMessages() {
        for (reason in listOf("endurance-test-abort", "endurance-wav-format", "endurance-wav-duration",
            "endurance-wav-truncated", "endurance-wav-unavailable", "endurance-metric-limit")) {
            assertEquals(reason, RootLabFailure.reason(java.util.concurrent.ExecutionException(IllegalStateException(reason))))
        }
        assertEquals("IllegalArgumentException", RootLabFailure.reason(IllegalArgumentException("private-path")))
    }
    private fun wav(samples: Int = 960000, rate: Int = 16000, channels: Int = 1,
        writtenSamples: Int = samples, extraChunk: Boolean = false): ByteArray {
        val out = ByteArrayOutputStream()
        DataOutputStream(out).use { d ->
            fun u16(n: Int) { d.writeByte(n); d.writeByte(n shr 8) }
            fun u32(n: Int) { u16(n); u16(n shr 16) }
            d.writeBytes("RIFF"); u32(36 + samples * 2 + if (extraChunk) 10 else 0); d.writeBytes("WAVE")
            if (extraChunk) { d.writeBytes("JUNK"); u32(1); d.writeByte(5); d.writeByte(0) }
            d.writeBytes("fmt "); u32(16); u16(1); u16(channels); u32(rate)
            u32(rate * 2 * channels); u16(channels * 2); u16(16)
            d.writeBytes("data"); u32(samples * 2)
            repeat(writtenSamples) { u16(if (it % 2 == 0) -32768 else 32767) }
        }
        return out.toByteArray()
    }
    @Test fun wavStreamsSignedPcmAndSkipsPaddedMetadata() {
        RootWavAudio.open(ByteArrayInputStream(wav(extraChunk = true))).use { source ->
            assertEquals(960000L, source.sampleCount)
            val first = checkNotNull(source.next())
            assertEquals(0L, first.startUs); assertEquals(-1f, first.samples[0], 0f)
            assertEquals(32767f / 32768, first.samples[1], 0f)
            assertEquals(100000L, checkNotNull(source.next()).startUs)
            repeat(598) { assertNotNull(source.next()) }
            assertNull(source.next())
        }
    }
    @Test fun wavRejectsWrongRateStereoAndDuration() {
        for (data in listOf(wav(rate = 8000, writtenSamples = 0), wav(channels = 2, writtenSamples = 0),
            wav(samples = 959999, writtenSamples = 0), wav(samples = 4800001, writtenSamples = 0))) {
            assertThrows(IllegalStateException::class.java) { RootWavAudio.open(ByteArrayInputStream(data)) }
        }
    }
    @Test fun wavRejectsTruncationInHeaderOrPcm() {
        assertEquals("endurance-wav-truncated", assertThrows(IllegalStateException::class.java) {
            RootWavAudio.open(ByteArrayInputStream(byteArrayOf(82, 73))) }.message)
        RootWavAudio.open(ByteArrayInputStream(wav(writtenSamples = 1599))).use { source ->
            assertEquals("endurance-wav-truncated", assertThrows(IllegalStateException::class.java) { source.next() }.message)
        }
    }
    @Test fun exactClockAndLatencySemantics() {
        assertEquals(100L, RootEndurancePolicy.releaseMillis(100000))
        assertEquals(101L, RootEndurancePolicy.releaseMillis(100001))
        val metrics = RootEnduranceMetrics(true)
        metrics.offer(true, 1); metrics.offer(false, 2)
        metrics.begin(1000, 1100); metrics.finish(1000, 1400, 900000, 0, true)
        metrics.chunk(130, 0, 100000)
        val result = metrics.snapshot()
        assertEquals(2, result.offered); assertEquals(1, result.completed); assertEquals(1, result.dropped)
        assertEquals(2, result.queuePeak); assertEquals(100L, result.queueAge.p95)
        assertEquals(400L, result.endpointLatency.p95); assertEquals(500L, result.mediaEndLatency.p95)
        assertEquals(30L, result.inputLag.p95)
    }
    @Test fun fastModeNeverReportsMediaDisplayLatencyOrRejectedResultsAsAcceptedLatency() {
        val metrics = RootEnduranceMetrics(false)
        metrics.offer(true, 1); metrics.begin(0, 100); metrics.finish(0, 200, 1000000, 0, false)
        metrics.chunk(100, 0, 1000000)
        val snap = metrics.snapshot()
        assertEquals(1, snap.completed); assertEquals(0, snap.endpointLatency.count)
        assertEquals(0, snap.mediaEndLatency.count); assertEquals(0, snap.inputLag.count)
        assertNull(snap.mediaEndLatency.p95)
    }
    @Test fun measuredGrowthNeverReducesInitialReserveAndIgnoresHistoricalHwm() {
        val projection = RootEnduranceProjection()
        assertEquals(48L, projection.extraMiB())
        projection.begin(250 * 1024L, 330 * 1024L)
        projection.sample(270 * 1024L, 330 * 1024L); projection.finish()
        assertEquals(20 * 1024L, projection.maxGrowthKiB); assertEquals(48L, projection.extraMiB())
        projection.begin(250 * 1024L, 330 * 1024L)
        projection.sample(260 * 1024L, 335 * 1024L); projection.finish()
        assertEquals(85 * 1024L, projection.maxGrowthKiB); assertEquals(77L, projection.extraMiB())
        assertEquals(2, projection.completedJobs)
        val memory = DirectHybridPolicy.Memory(300 * 1024L, 335 * 1024L, 600 * 1048576L, 64 * 1048576L, false)
        assertEquals("projected-rss", DirectHybridPolicy.refusal(memory, projection.extraMiB(), true))
    }
    @Test fun controlledCloseReportsOnlySuccessfulClosureAndKeepsPrimaryFailure() {
        val primary = IllegalStateException("endurance-test-abort")
        val secondary = IllegalArgumentException("close-failed")
        var reported = false
        val owner = AutoCloseable { throw secondary }
        val caught = assertThrows(IllegalStateException::class.java) {
            owner.enduranceUse({ reported = true }) { throw primary }
        }
        assertSame(primary, caught); assertSame(secondary, caught.suppressed.single()); assertFalse(reported)
        val ok = AutoCloseable { }
        assertThrows(IllegalStateException::class.java) { ok.enduranceUse({ reported = true }) { throw primary } }
        assertTrue(reported)
    }
}
