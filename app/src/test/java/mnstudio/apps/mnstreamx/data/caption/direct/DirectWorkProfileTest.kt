package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CancellationException

class DirectWorkProfileTest {
    private val stage = DirectWorkProfile.Scope.TOKEN_SELECT
    @Test fun previousEngineConstructorSignaturesRemainAvailable() {
        DirectLabEngine::class.java.getDeclaredConstructor(java.io.File::class.java, Function2::class.java)
        DirectLabEngine::class.java.getDeclaredConstructor(java.io.File::class.java,
            mnstudio.apps.mnstreamx.data.caption.root.RootResidentRuntime::class.java,
            mnstudio.apps.mnstreamx.data.caption.root.CompactCaptionVocabulary::class.java, Function2::class.java)
    }
    @Test fun nullResultsAndDisabledProfilingExecuteTheOperationExactlyOnce() {
        var calls = 0
        val work = DirectWorkProfile({ 0 })
        assertNull(profileWork(work, stage) { calls++; null })
        assertNull(profileWork(null, stage) { calls++; null })
        assertEquals(2, calls); assertEquals(1L, work.snapshot().single().calls)
    }
    @Test fun measuresActualWallAndCurrentThreadCpuWithoutEstimatingTheDifference() {
        var wall = 0L; var cpu = 0L
        val work = DirectWorkProfile({ wall }, { cpu })
        assertEquals(17, work.measure(stage) { wall += 20_000_000; cpu += 3_000_000; 17 })
        val sample = work.snapshot().single()
        assertEquals(1L, sample.wallSamples); assertEquals(20_000_000L, sample.wallNanos)
        assertEquals(1L, sample.cpuSamples); assertEquals(3_000_000L, sample.cpuNanos)
        assertEquals(0L, sample.failures)
    }
    @Test fun rethrowsTheSameNativeOrCancellationFailureAndRecordsTheAttempt() {
        for (error in listOf(IllegalStateException("native"), CancellationException("cancelled"))) {
            var clock = 0L
            val work = DirectWorkProfile({ clock })
            val actual = assertThrows(error.javaClass) { work.measure(stage) { clock = 9; throw error } }
            assertSame(error, actual)
            assertEquals(1L, work.snapshot().single().failures)
            assertEquals(9L, work.snapshot().single().wallNanos)
        }
    }
    @Test fun brokenDiagnosticClocksCannotPreventOrRepeatWork() {
        val work = DirectWorkProfile({ throw IllegalStateException("clock") }, { throw UnsupportedOperationException() })
        var calls = 0
        assertEquals(7, work.measure(stage) { calls++; 7 })
        assertEquals(1, calls)
        val sample = work.snapshot().single()
        assertEquals(1L, sample.calls); assertEquals(0L, sample.failures)
        assertEquals(0L, sample.wallSamples); assertEquals(0L, sample.cpuSamples)
    }
    @Test fun failedClockReadDoesNotMaskTheOperationFailure() {
        val expected = IllegalArgumentException("operation")
        val work = DirectWorkProfile({ throw IllegalStateException("clock") })
        assertSame(expected, assertThrows(IllegalArgumentException::class.java) { work.measure(stage) { throw expected } })
        assertEquals(1L, work.snapshot().single().failures)
    }
    @Test fun backwardsTimeIsUnavailableRatherThanAFalseZeroDuration() {
        var wall = 10L; var cpu = 20L
        val work = DirectWorkProfile({ wall }, { cpu })
        work.measure(stage) { wall = 1; cpu = 2 }
        val sample = work.snapshot().single()
        assertEquals(0L, sample.wallSamples); assertEquals(0L, sample.cpuSamples)
    }
    @Test fun nanoTimeCanCrossItsSignedOriginWithoutLosingAValidInterval() {
        var clock = Long.MAX_VALUE - 4
        val work = DirectWorkProfile({ clock })
        work.measure(stage) { clock = Long.MIN_VALUE + 5 }
        assertEquals(10L, work.snapshot().single().wallNanos)
    }
    @Test fun queueAgeUsesTheSameWallClockAndNeverPretendsToBeCpuWork() {
        var clock = 100L
        val work = DirectWorkProfile({ clock }, { 10 })
        val mark = work.mark(); clock = 175
        work.elapsedFrom(DirectWorkProfile.Scope.MT_QUEUE_AGE, mark)
        val sample = work.snapshot().single()
        assertEquals(75L, sample.wallNanos); assertEquals(0L, sample.cpuSamples)
    }
    @Test fun inclusiveParentScopesRemainSeparateFromTheirChildren() {
        var clock = 0L
        val work = DirectWorkProfile({ clock })
        work.measure(DirectWorkProfile.Scope.MT_JOB) {
            clock = 2
            work.measure(stage) { clock = 5 }
            clock = 9
        }
        val samples = work.snapshot().associateBy { it.scope }
        assertEquals(9L, samples.getValue(DirectWorkProfile.Scope.MT_JOB).wallNanos)
        assertEquals(3L, samples.getValue(stage).wallNanos)
    }
    @Test fun snapshotsDoNotChangeWhenLaterCallsArriveAndDoNotResetTotals() {
        val work = DirectWorkProfile({ 0 })
        work.measure(stage) {}
        val previous = work.snapshot()
        work.measure(stage) {}
        assertEquals(1L, previous.single().calls); assertEquals(2L, work.snapshot().single().calls)
    }
    @Test fun totalsSaturateRatherThanWrappingIntoNegativeReportValues() {
        var clock = 0L
        val work = DirectWorkProfile({ clock })
        repeat(2) { clock = 0; work.measure(stage) { clock = Long.MAX_VALUE } }
        assertEquals(Long.MAX_VALUE, work.snapshot().single().wallNanos)
    }
    @Test fun concurrentWorkersDoNotLoseCallsOrRetainPerEventRows() {
        val work = DirectWorkProfile()
        val start = CountDownLatch(1); val error = AtomicReference<Throwable?>()
        val workers = List(3) { Thread {
            try { start.await(); repeat(200) { work.measure(stage) {} } }
            catch (e: Throwable) { error.set(e) }
        }.also { it.start() } }
        start.countDown(); workers.forEach { it.join(5000); assertFalse(it.isAlive) }
        error.get()?.let { throw it }
        assertEquals(1, work.snapshot().size)
        assertEquals(600L, work.snapshot().single().calls)
    }
}