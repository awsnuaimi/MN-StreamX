package mnstudio.apps.mnstreamx.data.caption.root

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class RootLabReplayCaptureTest {
    private fun segment(text: String = "dzień dobry", start: Long = 150000) =
        RootSpeechStream.Segment(text, start, start + 3000000)
    private val rejected = RootTranslationAttempt.Outcome.Rejected("repetition")
    private fun failure(capture: RootLabReplayCapture, reason: String) =
        assertEquals(reason, assertThrows(IllegalStateException::class.java) { capture.finish() }.message)

    @Test fun rejectedSourceAndAcceptedSourceAreRetainedExactlyAcrossWorkerHandoff() {
        val capture = RootLabReplayCapture()
        val first = segment("  dzień\n dobry  ")
        val second = segment("  rozmawiamy o pogodę ", 6_390_000)
        capture.offer(first); capture.offer(second)
        val worker = Executors.newSingleThreadExecutor()
        try {
            worker.submit<Unit> {
                capture.outcome(second, RootTranslationAttempt.Outcome.Accepted("عن الطقس", 123))
                capture.outcome(first, rejected)
            }.get(2, TimeUnit.SECONDS)
        } finally { worker.shutdownNow() }
        val values = capture.finish()
        assertEquals(first.text, values[0].input.text); assertEquals(second.text, values[1].input.text)
        assertEquals(first.startUs, values[0].input.startUs); assertEquals(first.endUs, values[0].input.endUs)
        assertEquals(RootLabReplayPolicy.Terminal.Rejected("repetition"), values[0].terminal)
        assertEquals(RootLabReplayPolicy.Terminal.Accepted("عن الطقس"), values[1].terminal)
    }

    @Test fun queueDropsCannotSilentlyRemoveARecognizedInputFromTheAudit() {
        val capture = RootLabReplayCapture()
        val first = segment(); val dropped = segment(start = 6_390_000)
        capture.offer(first); capture.offer(dropped); capture.outcome(first, rejected)
        failure(capture, "fixture-replay-incomplete")
    }

    @Test fun aBoundedObserverDoesNotInterruptTheProducerOnOverflow() {
        val capture = RootLabReplayCapture()
        repeat(1000) { n ->
            val value = segment(start = n * 1000L)
            capture.offer(value); capture.outcome(value, rejected)
        }
        failure(capture, "fixture-replay-input-limit")
    }

    @Test fun oversizeTextIsRefusedAfterCaptureWithoutTruncation() {
        val capture = RootLabReplayCapture()
        val value = segment("x".repeat(513))
        capture.offer(value); capture.outcome(value, rejected)
        failure(capture, "fixture-replay-invalid")
    }

    @Test fun structurallyEqualButUnqueuedSegmentsCannotAcquireAnotherInputsOutcome() {
        val capture = RootLabReplayCapture()
        val queued = segment(); capture.offer(queued)
        capture.outcome(queued.copy(), rejected)
        failure(capture, "fixture-replay-ambiguous")
    }

    @Test fun duplicateOutcomesAndDuplicateIntervalsAreExplicitAuditFailures() {
        val duplicateOutcome = RootLabReplayCapture(); val first = segment()
        duplicateOutcome.offer(first); duplicateOutcome.outcome(first, rejected); duplicateOutcome.outcome(first, rejected)
        failure(duplicateOutcome, "fixture-replay-ambiguous")
        val duplicateInterval = RootLabReplayCapture(); val second = first.copy(text = "another hypothesis")
        duplicateInterval.offer(first); duplicateInterval.offer(second)
        duplicateInterval.outcome(first, rejected); duplicateInterval.outcome(second, rejected)
        failure(duplicateInterval, "fixture-replay-ambiguous")
    }

    @Test fun emptyAndInvalidTimeCapturesCannotClaimACompletedAudit() {
        failure(RootLabReplayCapture(), "fixture-replay-empty")
        val capture = RootLabReplayCapture(); val invalid = segment(start = 18_000_000)
        capture.offer(invalid); capture.outcome(invalid, rejected)
        failure(capture, "fixture-replay-invalid")
    }
}
