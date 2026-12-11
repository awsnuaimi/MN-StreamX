package mnstudio.apps.mnstreamx.data.source.xtream

import mnstudio.apps.mnstreamx.data.model.XtreamChannelDto
import mnstudio.apps.mnstreamx.data.network.HttpClient
import okhttp3.OkHttpClient
import mnstudio.apps.mnstreamx.util.LoadTimings
import mnstudio.apps.mnstreamx.domain.performance.XtreamLiveCapabilities
import mnstudio.apps.mnstreamx.domain.performance.XtreamLiveRoute
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

class XtreamDataSource(client: OkHttpClient? = null) {
    private val http by lazy { XtreamHttpClient(client ?: HttpClient.create()) }

    suspend fun fetchChannels(serverUrl: String, username: String, password: String): List<XtreamChannelDto> {
        val urls = XtreamUrls(serverUrl, username, password)
        val route = XtreamLiveRoute.parse(urls.stream("1", "ts"), urls.channelId("1"))
        val token = route?.let(XtreamLiveCapabilities.registry::begin)
        var blocked = false
        try {
            val output = LoadTimings.measure(LoadTimings.Stage.XTREAM_ACCOUNT) {
                http.read(urls.api(), 256 * 1024) { reader, _ -> XtreamAccountParser.output(reader) }
            }
            val channels = LoadTimings.measure(LoadTimings.Stage.XTREAM_LISTS) {
                coroutineScope {
                    val categories = async {
                        http.read(urls.api("get_live_categories"), 2 * 1024 * 1024) { reader, active ->
                            XtreamParser.categories(reader, active)
                        }
                    }
                    val streams = async {
                        http.read(urls.api("get_live_streams"), 20 * 1024 * 1024) { reader, active ->
                            XtreamParser.channels(reader, urls, output.extension, emptyMap(), active)
                        }
                    }
                    val names = categories.await()
                    streams.await().map { channel ->
                        currentCoroutineContext().ensureActive()
                        channel.copy(categoryName = names[channel.categoryId] ?: channel.categoryName)
                    }
                }
            }
            currentCoroutineContext().ensureActive()
            if (route != null && token != null) {
                XtreamLiveCapabilities.registry.confirm(route, token, output.capabilities)
            }
            return channels
        } catch (error: Exception) {
            blocked = XtreamCapabilityProbe.blocksAutomaticCheck(error)
            throw error
        } finally {
            if (route != null && token != null) XtreamLiveCapabilities.registry.abandon(route, token, blocked)
        }
    }
}
