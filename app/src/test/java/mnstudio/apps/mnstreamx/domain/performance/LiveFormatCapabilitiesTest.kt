package mnstudio.apps.mnstreamx.domain.performance

import org.junit.Assert.*
import org.junit.Test

class LiveFormatCapabilitiesTest {
    private fun id(base: String, user: String, stream: String) = "xtream_" + digest("$base\u0000$user\u0000$stream")
    private fun route(base: String = "https://example.test/panel/", user: String = "test",
        password: String = "secret", stream: String = "9") = requireNotNull(XtreamLiveRoute.parse(
        "${base}live/$user/$password/$stream.ts", id(base, user, stream)))
    @Test fun exactEncodedPathAndChannelIdentityArePreserved() {
        val base = "https://example.test:8443/panel/"
        val url = "${base}live/u%2F%20%2B/p%2F%3F%26/9.ts"
        val channelId = id(base, "u/ +", "9")
        val r = requireNotNull(XtreamLiveRoute.parse(url, channelId))
        assertEquals(url, r.url(LiveStreamFormatHint.TS)); assertEquals(url.removeSuffix(".ts") + ".m3u8", r.url(LiveStreamFormatHint.HLS))
        assertFalse(r.toString().contains("example")); assertFalse(r.toString().contains("p%2F"))
        assertNull(XtreamLiveRoute.parse(url, "m3u_channel"))
        assertNull(XtreamLiveRoute.parse(url + "?output=ts", channelId))
        assertNull(XtreamLiveRoute.parse(url + "#x", channelId))
        assertNull(XtreamLiveRoute.parse(url.replace("/live/", "/movie/"), channelId))
        assertNull(XtreamLiveRoute.parse(url.replace("/9.ts", "/10.ts"), channelId))
    }
    @Test fun usernamesNamedLiveAndSubdirectoriesAreSafe() {
        val r = route("https://example.test/live/panel/", "live", "live")
        assertEquals("https://example.test/live/panel/live/live/live/9.m3u8", r.url(LiveStreamFormatHint.HLS))
    }
    @Test fun capabilitiesAreBoundToAccountAndExpire() {
        var now = 10L; val registry = LiveCapabilityRegistry { now }; val a = route(); val b = route(password = "other")
        assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(a))
        registry.confirm(a, registry.begin(a), LiveFormatCapabilities.BOTH)
        assertEquals(LiveFormatCapabilities.BOTH, registry.lookup(route(stream = "10")))
        assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(b))
        assertNotEquals(a.memoryKey(false), b.memoryKey(false))
        assertNotEquals(a.memoryKey(false), a.memoryKey(true))
        now += LiveCapabilityRegistry.TTL_MS + 1
        assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(a))
    }
    @Test fun freshImportRevokesOldProofAndRejectsLateConfirmation() {
        val registry = LiveCapabilityRegistry { 10L }; val a = route()
        val older = registry.begin(a); registry.confirm(a, older, LiveFormatCapabilities.BOTH)
        val newer = registry.begin(a)
        assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(a))
        registry.confirm(a, older, LiveFormatCapabilities.BOTH)
        assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(a))
        registry.confirm(a, newer, LiveFormatCapabilities.TS_ONLY)
        assertEquals(LiveFormatCapabilities.TS_ONLY, registry.lookup(a))
    }
    @Test fun unknownProbeIsSingleFlightAndCooldownIsAccountBound() {
        var now = 0L; val registry = LiveCapabilityRegistry { now }; val a = route(); val b = route(password = "other")
        val token = requireNotNull(registry.beginProbe(a))
        repeat(100) { assertNull(registry.beginProbe(route(stream = (it + 1).toString()))) }
        assertNull(registry.beginProbe(b))
        registry.endProbe(a, token)
        assertFalse(registry.probeDue(a)); assertTrue(registry.probeDue(b))
        now += LiveCapabilityRegistry.UNKNOWN_RETRY_MS
        assertTrue(registry.probeDue(a))
    }
    @Test fun importSupersedesAnOlderProbeAndOwnsItsProof() {
        val registry = LiveCapabilityRegistry { 0L }; val a = route()
        val probe = requireNotNull(registry.beginProbe(a))
        val imported = registry.begin(a)
        registry.confirm(a, probe, LiveFormatCapabilities.BOTH)
        registry.endProbe(a, probe)
        assertFalse(registry.probeDue(a))
        registry.confirm(a, imported, LiveFormatCapabilities.TS_ONLY)
        assertEquals(LiveFormatCapabilities.TS_ONLY, registry.lookup(a))
        assertFalse(registry.probeDue(a))
    }
    @Test fun failedImportReleasesPendingStateWithoutGrantingPermission() {
        var now = 0L; val registry = LiveCapabilityRegistry { now }; val a = route()
        val token = registry.begin(a)
        registry.abandon(a, token)
        registry.confirm(a, token, LiveFormatCapabilities.BOTH)
        assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(a))
        now += LiveCapabilityRegistry.UNKNOWN_RETRY_MS
        assertNotNull(registry.beginProbe(a))
    }
    @Test fun successfulProbeExpiresAndBlockedProbeRequiresExplicitImport() {
        var now = 0L; val registry = LiveCapabilityRegistry { now }; val a = route()
        val first = requireNotNull(registry.beginProbe(a))
        registry.confirm(a, first, LiveFormatCapabilities.BOTH); registry.endProbe(a, first)
        assertEquals(LiveFormatCapabilities.BOTH, registry.lookup(a))
        now += LiveCapabilityRegistry.TTL_MS + 1
        assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(a))
        val second = requireNotNull(registry.beginProbe(a)); registry.endProbe(a, second, blocked = true)
        now += LiveCapabilityRegistry.TTL_MS * 2
        assertFalse(registry.probeDue(a))
        registry.confirm(a, registry.begin(a), LiveFormatCapabilities.TS_ONLY)
        assertEquals(LiveFormatCapabilities.TS_ONLY, registry.lookup(a))
    }
}
