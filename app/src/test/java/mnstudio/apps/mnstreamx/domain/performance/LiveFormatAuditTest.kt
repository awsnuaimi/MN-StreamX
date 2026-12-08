package mnstudio.apps.mnstreamx.domain.performance

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import org.junit.Assert.*
import org.junit.Test

class LiveFormatAuditTest {
    private val ts = LiveStreamFormatHint.TS
    private val hls = LiveStreamFormatHint.HLS
    private val both = LiveFormatCapabilities.BOTH
    private val content = LiveFormatReason.CONTENT

    @Test fun twoMatchingErrorsSwitchThenOutputResumesAndCanLearn() {
        var wall = 1_000L
        val events = mutableListOf<FormatAuditEvent>()
        val audit = LiveFormatAudit({ wall }, events::add)
        val policy = LiveFormatPolicy(ts, both, null)
        fun error(at: Long) {
            wall = at
            policy.error(content, true, null, 0, true, true, at)
            audit.error(policy.snapshot(), content, 3003)
        }
        error(1_000)
        assertEquals(ts, policy.prepare(both, true, true) { true })
        error(2_000)
        val before = policy.snapshot()
        assertEquals(content, before.pending)
        assertEquals(hls, policy.prepare(both, true, true) { true })
        audit.blocked(before, policy.snapshot())
        wall = 3_000; audit.start(ts, hls, content)
        wall = 4_000; audit.progress(); audit.progress()
        assertEquals(listOf(FormatAuditKind.ERROR, FormatAuditKind.ERROR,
            FormatAuditKind.STARTED, FormatAuditKind.OUTPUT_RESUMED), events.map { it.kind })
        assertEquals(events[2].trialAtMs, events[3].trialAtMs)
        assertEquals(content, events[1].pending)
        assertEquals(2, events[1].eligibleErrors)
        assertTrue(policy.snapshot().mixed)
        var earned = false
        for (now in 4_000L..124_000L step 1_000L) if (policy.progress(now, true)) earned = true
        assertTrue(earned)
        assertFalse(policy.progress(125_000, true))
    }

    @Test fun differentErrorCategoriesDoNotAuthorizeSwitch() {
        val p = LiveFormatPolicy(ts, both, null)
        p.error(LiveFormatReason.SOURCE_ENDED, true, null, 0, true, true, 1_000)
        p.prepare(both, true, true) { true }
        p.error(content, true, null, 0, true, true, 2_000)
        assertNull(p.snapshot().pending)
        assertEquals(ts, p.prepare(both, true, true) { true })
    }

    @Test fun pendingDecisionRejectedByCooldownIsRecordedWithoutStartingTrial() {
        val p = LiveFormatPolicy(ts, both, null)
        p.error(content, true, null, 0, true, true, 1_000)
        p.error(content, true, null, 0, true, true, 2_000)
        val before = p.snapshot()
        assertEquals(ts, p.prepare(both, true, true) { false })
        val events = mutableListOf<FormatAuditEvent>()
        LiveFormatAudit({ 3_000L }, events::add).blocked(before, p.snapshot())
        assertEquals(FormatAuditKind.BLOCKED, events.single().kind)
        assertEquals(LiveFormatBlock.COOLDOWN, events.single().blocker)
        assertEquals(hls, events.single().to)
    }

    @Test fun failedAndCancelledTrialsHaveOneOutcomeEach() {
        var now = 1L
        val events = mutableListOf<FormatAuditEvent>()
        val a = LiveFormatAudit({ now++ }, events::add)
        a.start(ts, hls, content); a.failed(3003); a.cancel(); a.progress()
        a.start(hls, ts, LiveFormatReason.CAPABILITY_LOST); a.cancel(); a.failed(2002)
        a.start(ts, ts, LiveFormatReason.ORIGINAL)
        assertEquals(listOf(FormatAuditKind.STARTED, FormatAuditKind.FAILED,
            FormatAuditKind.STARTED, FormatAuditKind.CANCELLED), events.map { it.kind })
        assertEquals(3003, events[1].code)
        assertEquals(events[2].trialAtMs, events[3].trialAtMs)
    }

    @Test fun historyKeepsNewest32AndRoundTripsEnumsWithoutKeys() {
        var events = emptyList<FormatAuditEvent>()
        for (i in 1..100) events = FormatAuditCodec.append(events,
            FormatAuditEvent(i.toLong(), FormatAuditKind.MEMORY_WRITE, ts, ts, disk = FormatDiskState.VERIFIED))
        val bytes = ByteArrayOutputStream().also { FormatAuditCodec.write(it, events) }.toByteArray()
        assertEquals(32, events.size)
        assertEquals(100L, events.first().atMs)
        assertEquals(69L, events.last().atMs)
        assertTrue(bytes.size <= FormatAuditCodec.MAX_BYTES)
        assertEquals(events, FormatAuditCodec.read(ByteArrayInputStream(bytes)))
        assertFalse(String(bytes, Charsets.ISO_8859_1).contains("https://"))
    }

    @Test fun corruptOrTrailingHistoryRejected() {
        val valid = ByteArrayOutputStream().also { FormatAuditCodec.write(it, emptyList()) }.toByteArray()
        for (bad in listOf(valid.copyOf(3), valid + byteArrayOf(1), byteArrayOf(0, 0, 0, 0, 0, 0, 0, 0))) {
            assertTrue(runCatching { FormatAuditCodec.read(ByteArrayInputStream(bad)) }.isFailure)
        }
    }

    @Test fun watchdogReasonsRetainOriginalQualification() {
        val load = LiveLoadObservation(10_000, 10, true, 500)
        val read = LiveTransportDetail(bodyActive = true, pendingReads = 1, pendingReadMs = 8_000, openGapMs = 8_000)
        fun result(buffer: Long = 500, buffering: Boolean = true, now: Long = 10_000,
            observation: LiveLoadObservation? = load, transport: LiveTransportDetail? = read) =
            LiveReadStallPolicy.blocker(ts, buffering, true, buffer, now, observation, transport)
        assertEquals(LiveWatchdogBlocker.QUALIFIED, result())
        assertEquals(LiveWatchdogBlocker.NOT_BUFFERING, result(buffering = false))
        assertEquals(LiveWatchdogBlocker.BUFFER, result(buffer = 954_460))
        assertEquals(LiveWatchdogBlocker.STALE_LOAD_SAMPLE, result(now = 13_000))
        assertEquals(LiveWatchdogBlocker.READ_AGE, result(transport = read.copy(pendingReadMs = 7_999)))
        assertEquals(LiveWatchdogBlocker.READ_COUNT, result(transport = read.copy(pendingReads = 2)))
        assertEquals(LiveWatchdogBlocker.NO_LOAD_SAMPLE, result(observation = null))
    }

    @Test fun watchdogCountsAreFrozenAfterFinish() {
        val session = LivePlaybackHealthSession({ 0L })
        session.watchdogSample(LiveWatchdogBlocker.READ_AGE)
        session.watchdogSample(LiveWatchdogBlocker.READ_AGE)
        session.finish()
        session.watchdogSample(LiveWatchdogBlocker.EARLY_REQUESTED)
        assertEquals(mapOf(LiveWatchdogBlocker.READ_AGE to 2), session.snapshot().watchdogBlockers)
    }
}