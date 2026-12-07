package mnstudio.apps.mnstreamx.domain.performance

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class LiveFormatPolicyTest {
    private val ts = LiveStreamFormatHint.TS
    private val hls = LiveStreamFormatHint.HLS
    private val both = LiveFormatCapabilities.BOTH
    private val content = LiveFormatReason.CONTENT
    private fun policy(original: LiveStreamFormatHint = ts, caps: LiveFormatCapabilities = both,
        preferred: LiveStreamFormatHint? = null) = LiveFormatPolicy(original, caps, preferred)
    private fun error(p: LiveFormatPolicy, at: Long, reason: LiveFormatReason? = content,
        retryable: Boolean = true, status: Int? = null, after: Long = 0, validated: Boolean = true,
        allowed: Boolean = true) = p.error(reason, retryable, status, after, validated, allowed, at)
    private fun retry(p: LiveFormatPolicy, caps: LiveFormatCapabilities = both, validated: Boolean = true,
        claim: () -> Boolean = { true }) = p.prepare(caps, true, validated, claim)
    private fun twoErrors(p: LiveFormatPolicy, reason: LiveFormatReason = content) {
        assertFalse(error(p, 1_000, reason)); assertTrue(error(p, 30_000, reason))
    }

    @Test fun missingOrSingleFormatDoesNotAuthorizeAlternate() {
        assertEquals(LiveFormatCapabilities.UNKNOWN, LiveFormatCapabilities.explicit(null))
        assertEquals(LiveFormatCapabilities.UNKNOWN, LiveFormatCapabilities.explicit(emptyList()))
        assertEquals(LiveFormatCapabilities.TS_ONLY, LiveFormatCapabilities.explicit(listOf("ts")))
        assertEquals(LiveFormatCapabilities.HLS_ONLY, LiveFormatCapabilities.explicit(listOf("m3u8")))
        assertEquals(both, LiveFormatCapabilities.explicit(listOf("ts", "m3u8")))
        for (caps in listOf(LiveFormatCapabilities.UNKNOWN, LiveFormatCapabilities.TS_ONLY)) {
            val p = policy(caps = caps, preferred = hls)
            twoErrors(p)
            assertEquals(ts, retry(p, caps)); assertEquals(0, p.snapshot().switches)
        }
    }
    @Test fun oneErrorDoesNotSwitchAndTwoErrorsUseExistingRetry() {
        val p = policy()
        assertFalse(error(p, 1000)); assertEquals(ts, retry(p))
        assertTrue(error(p, 2000)); assertEquals(ts, p.current)
        assertEquals(hls, retry(p)); assertEquals(1, p.snapshot().switches)
        assertEquals(content, p.snapshot().reason); assertTrue(p.snapshot().mixed)
    }
    @Test fun sourceEndedAndWindowErrorAreDistinctSignals() {
        val p = policy()
        error(p, 1_000, content); error(p, 2_000, LiveFormatReason.SOURCE_ENDED)
        assertEquals(ts, retry(p))
        error(p, 3_000, LiveFormatReason.SOURCE_ENDED)
        assertEquals(hls, retry(p))
        val q = policy(hls); twoErrors(q, LiveFormatReason.BEHIND_WINDOW)
        assertEquals(ts, retry(q))
        val r = policy(); error(r, 1_000, LiveFormatReason.BEHIND_WINDOW); error(r, 2_000, LiveFormatReason.BEHIND_WINDOW)
        assertEquals(ts, retry(r))
    }
    @Test fun blockedHttpAndServerWaitNeverSwitch() {
        for (status in listOf(401, 403, 429, 458, 503)) {
            val p = policy(); twoErrors(p)
            assertFalse(error(p, 31_000, status = status, after = 30_000))
            assertEquals(ts, retry(p)); assertEquals(0, p.snapshot().switches)
        }
        val p = policy(); twoErrors(p)
        assertFalse(error(p, 31_000, after = 10_000)); assertEquals(ts, retry(p))
    }
    @Test fun genericIoWatchdogAndPermanentErrorsNeverSwitch() {
        for (permanent in listOf(false, true)) {
            val p = policy(); twoErrors(p)
            assertFalse(error(p, 31_000, reason = if (permanent) content else null, retryable = !permanent))
            assertEquals(ts, retry(p))
        }
    }
    @Test fun noSwitchAfterNetworkOrPlaybackPermissionChange() {
        val p = policy(); twoErrors(p); p.networkChanged(); assertEquals(ts, retry(p))
        twoErrors(p); p.permissionLost(); assertEquals(ts, retry(p))
        twoErrors(p); assertEquals(ts, retry(p, validated = false))
        assertEquals(LiveFormatBlock.NETWORK, p.snapshot().blocker)
        val q = policy(); assertFalse(error(q, 1_000, allowed = false)); assertFalse(error(q, 2_000, validated = false))
        assertEquals(ts, retry(q))
    }
    @Test fun twoErrorsMustBeCloseAndSameType() {
        val p = policy(); error(p, 1_000); error(p, 301_001)
        assertEquals(ts, retry(p)); error(p, 302_000, LiveFormatReason.SOURCE_ENDED)
        assertEquals(ts, retry(p))
    }
    @Test fun cooldownAndOneSwitchPreventOscillation() {
        val p = policy(); twoErrors(p); assertEquals(ts, retry(p) { false })
        assertEquals(LiveFormatBlock.COOLDOWN, p.snapshot().blocker)
        error(p, 31_000); assertEquals(hls, retry(p)); error(p, 32_000); error(p, 33_000)
        assertEquals(hls, retry(p)); assertEquals(LiveFormatBlock.LIMIT, p.snapshot().blocker)
        assertEquals(1, p.snapshot().switches)
    }
    @Test fun revokedPermissionRestoresOriginalWithoutFurtherAlternateTrial() {
        val p = policy(preferred = hls); assertEquals(hls, p.current)
        assertEquals(ts, retry(p, LiveFormatCapabilities.UNKNOWN))
        assertEquals(LiveFormatReason.CAPABILITY_LOST, p.snapshot().reason)
        p.updateCapabilities(both); twoErrors(p); assertEquals(ts, retry(p))
    }
    @Test fun learnedPreferenceRequiresExplicitPermissionAndSupportedFormat() {
        assertEquals(hls, policy(preferred = hls).current)
        assertEquals(ts, policy(preferred = LiveStreamFormatHint.DASH).current)
        assertEquals(ts, policy(caps = LiveFormatCapabilities.UNKNOWN, preferred = hls).current)
        assertEquals(LiveStreamFormatHint.UNKNOWN, policy(LiveStreamFormatHint.UNKNOWN, preferred = hls).current)
    }
    @Test fun progressNeedsTwoMinutesOfContinuousValidatedOutput() {
        val p = policy(); error(p, 1_000)
        for (t in 1..120) assertFalse(p.progress(t * 1000L, true))
        assertTrue(p.progress(121_000, true)); p.memoryQueued(true)
        assertFalse(p.progress(122_000, true)); assertTrue(p.snapshot().learned)
        assertTrue(error(p, 123_000)); assertEquals(hls, retry(p))
    }
    @Test fun interruptedAndUnvalidatedProgressDoesNotLearn() {
        val p = policy()
        repeat(100) { assertFalse(p.progress(it * 1000L, true)) }; p.interrupted()
        repeat(100) { assertFalse(p.progress(101_000 + it * 1000L, true)) }
        assertFalse(p.progress(203_000, false))
        assertFalse(p.progress(400_000, true)); assertFalse(p.snapshot().learned)
    }
    @Test fun latePermissionCanBeUsedWithoutReloadingTheCurrentStream() {
        val p = policy(caps = LiveFormatCapabilities.UNKNOWN)
        assertTrue(p.updateCapabilities(both)); assertEquals(ts, p.current)
        twoErrors(p); assertEquals(hls, retry(p))
    }
    @Test fun formatMemoryRoundTripBoundsAndExpiry() {
        val key = "a".repeat(64); val now = 123456789L
        val value = LiveFormatPreference(hls, now)
        val bytes = ByteArrayOutputStream().also { LiveFormatMemoryCodec.write(it, mapOf(key to value)) }.toByteArray()
        assertEquals(mapOf(key to value), LiveFormatMemoryCodec.read(ByteArrayInputStream(bytes)))
        assertTrue(LiveFormatMemoryCodec.fresh(value, now + LiveFormatMemoryCodec.TTL_MS))
        assertFalse(LiveFormatMemoryCodec.fresh(value, now - 1))
        assertFalse(LiveFormatMemoryCodec.fresh(value, now + LiveFormatMemoryCodec.TTL_MS + 1))
        assertTrue(runCatching { LiveFormatMemoryCodec.read(ByteArrayInputStream(bytes + byteArrayOf(0))) }.isFailure)
        assertTrue(runCatching { LiveFormatMemoryCodec.write(ByteArrayOutputStream(), mapOf("not-a-hash" to value)) }.isFailure)
        val full = (1..128).associate { it.toString(16).padStart(64, '0') to value }
        val output = ByteArrayOutputStream(); LiveFormatMemoryCodec.write(output, full)
        assertTrue(output.size() <= LiveFormatMemoryCodec.MAX_BYTES)
        assertEquals(full, LiveFormatMemoryCodec.read(ByteArrayInputStream(output.toByteArray())))
    }
    @Test fun cooldownIsChannelScopedAndBoundedInTime() {
        val c = LiveFormatCooldown(); val a = "a".repeat(64); val b = "b".repeat(64)
        assertTrue(c.claim(a, 1000)); assertFalse(c.claim(a, 2000)); assertTrue(c.claim(b, 2000))
        assertTrue(c.claim(a, 1000 + LiveFormatCooldown.COOLDOWN_MS))
    }
    @Test fun mixedFormatDoesNotPoisonS2AndRetainsInterruption() {
        var now = 0L; var submitted = false
        val id = requireNotNull(StabilityIdentity.from("https://example.test/live/a/b/1.ts", "test", false))
        val sink = StabilityMemorySink { _, _, _ -> submitted = true; true }
        val session = LivePlaybackHealthSession({ now }, stabilityIdentity = id, memorySink = sink)
        val p = policy(); session.formatSelection(p.snapshot()); session.firstFrame(); session.observeOutput(true)
        now += 1000; session.buffering(0)
        twoErrors(p); retry(p); session.formatSelection(p.snapshot()); session.retry()
        now += 2000; session.bufferEnded(); session.observeOutput(true); session.finish()
        assertFalse(submitted); val result = session.snapshot()
        assertEquals(StabilityMemoryStatus.SKIPPED, result.stabilityMemory?.status)
        assertEquals(1, result.interruptionCount); assertEquals(LivePlaybackInterruptionOutcome.RECOVERED, result.interruptions.single().outcome)
        assertEquals(hls, result.formatDetail?.current)
    }
}