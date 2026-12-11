package mnstudio.apps.mnstreamx.data.source.xtream

import kotlinx.coroutines.runBlocking
import mnstudio.apps.mnstreamx.domain.performance.LiveCapabilityRegistry
import mnstudio.apps.mnstreamx.domain.performance.LiveFormatCapabilities
import mnstudio.apps.mnstreamx.domain.performance.XtreamLiveRoute
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class XtreamCapabilityProbeTest {
    @Test fun oneAccountOnlyRequestPreservesCredentialsAndDoesNotRepeat() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val urls = XtreamUrls(server.url("/panel/").toString(), "u+ &", "p/a?+&#%")
            val route = requireNotNull(XtreamLiveRoute.parse(urls.stream("9", "ts"), urls.channelId("9")))
            val registry = LiveCapabilityRegistry { 0L }
            val probe = XtreamCapabilityProbe(OkHttpClient(), registry)
            server.enqueue(MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active","allowed_output_formats":["ts","m3u8"]}}"""))
            probe.refresh(route); probe.refresh(route)
            assertEquals(1, server.requestCount)
            val request = requireNotNull(server.takeRequest().requestUrl)
            assertEquals("/panel/player_api.php", request.encodedPath)
            assertEquals("u+ &", request.queryParameter("username")); assertEquals("p/a?+&#%", request.queryParameter("password"))
            assertNull(request.queryParameter("action")); assertEquals(LiveFormatCapabilities.BOTH, registry.lookup(route))
        }
    }
    @Test fun noRedirectAndNoPermissionOnDeniedOrMissingProof() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            var now = 0L; val registry = LiveCapabilityRegistry { now }
            val urls = XtreamUrls(server.url("/").toString(), "user", "secret")
            val route = requireNotNull(XtreamLiveRoute.parse(urls.stream("9", "ts"), urls.channelId("9")))
            val probe = XtreamCapabilityProbe(OkHttpClient(), registry)
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", server.url("/other").toString()))
            probe.refresh(route)
            assertEquals(1, server.requestCount); assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(route))
            now += LiveCapabilityRegistry.UNKNOWN_RETRY_MS
            server.enqueue(MockResponse().setBody("""{"user_info":{"auth":1,"status":"Active"}}"""))
            probe.refresh(route); assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(route))
            now += LiveCapabilityRegistry.UNKNOWN_RETRY_MS
            server.enqueue(MockResponse().setResponseCode(429))
            probe.refresh(route); now += LiveCapabilityRegistry.TTL_MS * 2
            probe.refresh(route); assertEquals(3, server.requestCount)
            assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(route))
        }
    }
    @Test fun inactiveAccountDoesNotGetAutomaticPermissionOrFurtherProbes() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            var now = 0L; val registry = LiveCapabilityRegistry { now }
            val urls = XtreamUrls(server.url("/").toString(), "user", "secret")
            val route = requireNotNull(XtreamLiveRoute.parse(urls.stream("9", "ts"), urls.channelId("9")))
            val probe = XtreamCapabilityProbe(OkHttpClient(), registry)
            server.enqueue(MockResponse().setBody("""{"user_info":{"auth":0,"status":"Disabled","allowed_output_formats":["ts","m3u8"]}}"""))
            probe.refresh(route); now += LiveCapabilityRegistry.TTL_MS * 2
            probe.refresh(route); assertEquals(1, server.requestCount)
            assertEquals(LiveFormatCapabilities.UNKNOWN, registry.lookup(route))
        }
    }
}
