package mnstudio.apps.mnstreamx.data.source.xtream

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mnstudio.apps.mnstreamx.data.network.HttpClient
import mnstudio.apps.mnstreamx.data.network.HttpResponseFailure
import mnstudio.apps.mnstreamx.domain.performance.LiveCapabilityRegistry
import mnstudio.apps.mnstreamx.domain.performance.LiveStreamFormatHint
import mnstudio.apps.mnstreamx.domain.performance.PerformanceJournal
import mnstudio.apps.mnstreamx.domain.performance.PerformanceStage
import mnstudio.apps.mnstreamx.domain.performance.XtreamLiveCapabilities
import mnstudio.apps.mnstreamx.domain.performance.XtreamLiveRoute
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** Account-only proof from the already selected, canonical Xtream route. Never downloads lists.
 * The route is not logged, and redirects are not followed with account credentials. */
internal class XtreamCapabilityProbe(
    client: OkHttpClient = HttpClient.create(),
    private val registry: LiveCapabilityRegistry = XtreamLiveCapabilities.registry
) {
    private val http = XtreamHttpClient(client.newBuilder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(5, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS).build())

    suspend fun refresh(route: XtreamLiveRoute) {
        val token = registry.beginProbe(route) ?: return
        var blocked = false
        try {
            val url = accountUrl(route) ?: return
            val output = PerformanceJournal.measure(PerformanceStage.XTREAM_CAPABILITY_CHECK) {
                http.read(url, 256 * 1024) { reader, _ -> XtreamAccountParser.output(reader) }
            }
            currentCoroutineContext().ensureActive()
            registry.confirm(route, token, output.capabilities)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            // No automatic repeat after explicit access denial or rate limiting, until a fresh import
            // (or a new process). Never interpret a failed request as alternate-format permission.
            blocked = blocksAutomaticCheck(error)
        } finally {
            registry.endProbe(route, token, blocked)
        }
    }

    companion object {
        val shared by lazy { XtreamCapabilityProbe() }

        internal fun blocksAutomaticCheck(error: Throwable): Boolean =
            generateSequence(error) { it.cause }.take(8).any {
                it is XtreamAccountRejected || (it is HttpResponseFailure && it.status in setOf(401, 403, 429))
            }

        internal fun accountUrl(route: XtreamLiveRoute): HttpUrl? = try {
            val raw = route.url(LiveStreamFormatHint.TS)
            val stream = raw?.toHttpUrlOrNull()
            if (stream == null || stream.pathSegments.size < 4) null else {
                val segments = stream.pathSegments
                val base = stream.newBuilder().apply {
                    repeat(4) { removePathSegment(segments.lastIndex - it) }
                    addPathSegment("")
                }.build()
                val user = segments[segments.size - 3]
                val password = segments[segments.size - 2]
                val id = segments.last().removeSuffix(".ts")
                val urls = XtreamUrls(base.toString(), user, password)
                val canonical = urls.stream(id, "ts")
                val reconstructed = XtreamLiveRoute.parse(canonical, urls.channelId(id))
                if (canonical != raw || reconstructed?.accountKey != route.accountKey) null else urls.api()
            }
        } catch (_: Exception) { null }
    }
}
