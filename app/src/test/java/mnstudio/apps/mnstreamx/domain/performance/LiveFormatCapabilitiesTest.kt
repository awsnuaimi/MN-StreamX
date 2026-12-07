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
}