package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Test

class DirectHybridPolicyTest {
    private fun memory(rss: Long = 160, hwm: Long = rss, available: Long = 850,
        threshold: Long = 64, low: Boolean = false) = DirectHybridPolicy.Memory(
        rss * 1024, hwm * 1024, available * DirectLabPolicy.MIB,
        threshold * DirectLabPolicy.MIB, low)

    @Test fun permitsSerialWithSufficientMemory() {
        check(DirectHybridPolicy.refusal(memory(), 256) == null)
    }
    @Test fun refusesProjectedOverlapBeforeSecondWorker() {
        check(DirectHybridPolicy.refusal(memory(220), 192, true) == "projected-rss")
    }
    @Test fun projectedLimitIncludesConcurrentGrowthReserve() {
        check(DirectHybridPolicy.refusal(memory(176), 192, true) == null)
        check(DirectHybridPolicy.refusal(memory(177), 192, true) == "projected-rss")
    }
    @Test fun reportedContinuousSpeechCheckpointCannotAdmitTranslation() {
        val measured = DirectHybridPolicy.Memory(374612, 376252, 535293952, 0, false)
        check(DirectHybridPolicy.refusal(measured, 24, true) == "projected-rss")
        check(measured.rssKiB + (24 + DirectHybridPolicy.OVERLAP_RESERVE_MIB) * 1024 == 415572L)
    }
    @Test fun doesNotIgnoreProcessHighWaterMark() {
        check(DirectHybridPolicy.refusal(memory(100, 385)) == "rss-limit")
    }
    @Test fun rejectsMissingOrInconsistentMeasurements() {
        check(DirectHybridPolicy.refusal(memory(0)) == "invalid-memory")
        check(DirectHybridPolicy.refusal(memory(160, 159)) == "invalid-memory")
    }
    @Test fun respectsSystemMemoryPressureAndThreshold() {
        check(DirectHybridPolicy.refusal(memory(low = true)) == "system-memory")
        check(DirectHybridPolicy.refusal(memory(available = 351, threshold = 160), 192) == "system-memory")
        check(DirectHybridPolicy.refusal(memory(available = 353, threshold = 160), 192) == null)
    }
    @Test fun computesActualWorkerIntervalIntersection() {
        check(DirectHybridPolicy.overlapMs(0, 100, 30, 150) == 70L)
        check(DirectHybridPolicy.overlapMs(0, 100, 100, 200) == 0L)
        check(DirectHybridPolicy.overlapMs(100, 200, 0, 99) == 0L)
    }
    @Test fun syntheticFixtureIsBoundedAndDeterministic() {
        val first = DirectHybridFixture.windows()
        val second = DirectHybridFixture.windows()
        check(first.size == 3 && first.sumOf { it.durationMillis } == 6000L)
        check(first.map { it.startUs } == listOf(0L, 2_000_000L, 4_000_000L))
        check(first.zip(second).all { (a, b) -> a.samples.contentEquals(b.samples) })
        check(first.flatMap { it.samples.asIterable() }.any { kotlin.math.abs(it) > .05f })
        check(first.all { window -> window.samples.all { it in -1f..1f } })
    }
}