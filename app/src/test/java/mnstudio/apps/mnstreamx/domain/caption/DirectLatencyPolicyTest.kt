package mnstudio.apps.mnstreamx.domain.caption

import org.junit.Test

class DirectLatencyPolicyTest {
    @Test fun predictedOldWorkIsRejectedBeforeInference() {
        val policy = DirectLatencyPolicy()
        check(policy.admit(0, 12_000_000))
        check(!policy.admit(0, 17_000_000))
        check(!policy.expired(0, 25_000_000))
        check(policy.expired(0, 33_000_000))
    }
    @Test fun adaptsButNeverPermitsUnboundedLag() {
        val policy = DirectLatencyPolicy()
        repeat(30) { policy.observe(60_000) }
        check(policy.maxLagMillis == 36_000L)
        check(policy.expired(0, 37_000_000))
        repeat(30) { policy.observe(2_000) }
        check(policy.maxLagMillis == 24_000L)
        check(policy.admit(0, Long.MIN_VALUE))
    }
    @Test fun summarySurvivesRollingJournal() {
        CaptionDiagnosticJournal.clear()
        CaptionDiagnosticJournal.record("DIRECT_TOTAL", 0, "groups=3,audio_ms=6000,ready=2,stale=1")
        repeat(120) { CaptionDiagnosticJournal.record("VOSK_WINDOW", it.toLong(), "audio_ms=2000") }
        check(CaptionDiagnosticJournal.summaries().single().contains("groups=3"))
        check(CaptionDiagnosticJournal.snapshot().size == 97)
        CaptionDiagnosticJournal.clear()
    }
}