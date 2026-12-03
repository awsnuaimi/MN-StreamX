package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.Test

class DirectGroupPolicyTest {
    @Test fun startsConservativeThenTrialsFour() {
        val policy = DirectGroupPolicy()
        check(policy.windows == 3)
        repeat(3) { policy.observe(6000, 15000, true, true) }
        check(policy.windows == 4)
        check(policy.prediction(8000) == 18500L)
    }
    @Test fun measuredFixedCostUnlocksTrialBlockedByLinearPrediction() {
        val policy = DirectGroupPolicy()
        repeat(3) { policy.observe(6000, 20000, true, true, 4500) }
        check(policy.prediction(8000) == 25166L)
        check(policy.windows == 4)
    }
    @Test fun noTrialWhenEvenAffinePredictionExceedsBudget() {
        val policy = DirectGroupPolicy()
        repeat(3) { policy.observe(6000, 23000, true, true, 4500) }
        check(policy.prediction(8000) > 26000L)
        check(policy.windows == 3)
    }
    @Test fun slowerTrialBacksOffAndDoesNotImmediatelyRetry() {
        val policy = DirectGroupPolicy()
        repeat(3) { policy.observe(6000, 15000, true, true) }
        repeat(3) { policy.observe(8000, 24000, true, true) }
        check(policy.windows == 3)
        repeat(6) { policy.observe(6000, 14000, true, true) }
        check(policy.windows == 3)
    }
    @Test fun measuredImprovementCanUnlockSix() {
        val policy = DirectGroupPolicy()
        repeat(3) { policy.observe(6000, 12000, true, true) }
        repeat(3) { policy.observe(8000, 14000, true, true) }
        check(policy.windows == 6)
        policy.observe(12000, 30000, true, true)
        check(policy.windows == 4)
    }
    @Test fun insufficientFreshWindowsBackOffAndPartialGroupsCannotPromote() {
        val policy = DirectGroupPolicy()
        repeat(10) { policy.observe(2000, 1000, false, true) }
        check(policy.windows == 3)
        repeat(3) { policy.observe(6000, 15000, true, true) }
        policy.admissionLimited(); policy.admissionLimited()
        check(policy.windows == 3)
    }
    @Test fun neverRaiseLagCeilingForLargerGroups() {
        val latency = DirectLatencyPolicy()
        check(!latency.admit(0, 10_000_000, 24_000))
        check(latency.admit(0, 5_000_000, 24_000))
        check(!latency.admit(0, 0, 36_000))
    }
    @Test fun sixWindowQueueIsBoundedAndFifo() = runBlocking {
        val input = Channel<AudioWindow>(8)
        val windows = (0..7).map { AudioWindow(FloatArray(32000), it * 2_000_000L) }
        windows.forEach { input.send(it) }; input.close()
        val queue = DirectSpeechWindows(input)
        check(queue.next(6) == windows.take(6))
        check(queue.next(6) == windows.drop(6))
        check(queue.next(6) == null)
    }
    @Test fun exactAudioAccountingCountsSamplesNotNominalWindowLength() {
        val accounting = CaptionAudioAccounting()
        val short = AudioWindow(FloatArray(16000), 0)
        val full = AudioWindow(FloatArray(32000), 1_000_000L)
        accounting.receive(short); accounting.receive(full); accounting.undelivered(short)
        check(accounting.snapshot() == CaptionAudioAccounting.Snapshot(2, 3000, 1, 1000))
        accounting.undelivered(full)
        check(accounting.snapshot() == CaptionAudioAccounting.Snapshot(2, 3000, 2, 3000))
    }
    @Test fun exactAudioAccountingIncludesShortWindowsAndQueueOverflow() {
        val accounting = CaptionAudioAccounting()
        val channel = CaptionAudioBuffer.direct(accounting::undelivered)
        repeat(9) { index ->
            val window = AudioWindow(FloatArray(if (index == 0) 16000 else 32000), index * 2_000_000L)
            accounting.receive(window)
            check(channel.trySend(window).isSuccess)
        }
        check(accounting.snapshot() == CaptionAudioAccounting.Snapshot(9, 17000, 1, 1000))
        channel.cancel()
        check(accounting.snapshot() == CaptionAudioAccounting.Snapshot(9, 17000, 9, 17000))
    }
}