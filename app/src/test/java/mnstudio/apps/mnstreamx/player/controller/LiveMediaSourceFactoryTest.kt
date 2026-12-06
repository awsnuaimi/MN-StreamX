package mnstudio.apps.mnstreamx.player.controller

import android.app.Application
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
import mnstudio.apps.mnstreamx.data.network.HttpClient
import mnstudio.apps.mnstreamx.domain.performance.*
import okhttp3.*
import okhttp3.mockwebserver.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34],application = Application::class)
@androidx.annotation.OptIn(UnstableApi::class)
class LiveMediaSourceFactoryTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private fun read(
        server: MockWebServer,
        path: String,
        trace: LiveStartupTrace,
        requests: LivePlaybackRequests = LivePlaybackRequests()
    ): String {
        val source = LiveMediaSourceFactory.dataSource(context, trace, requests).createDataSource()
        try {
            source.open(DataSpec(Uri.parse(server.url(path).toString())))
            val bytes = ByteArray(64);val output = java.io.ByteArrayOutputStream()
            while (true) {
                val count = source.read(bytes,0,bytes.size)
                if (count == -1) break
                output.write(bytes,0,count)
            }
            return output.toString("UTF-8")
        } finally { source.close() }
    }

    @Test fun liveUsesTheSharedPoolAndKeepsBroadcastCallsUnlimitedWithoutMutatingApiTimeouts() {
        val api = HttpClient.create();val live = LiveMediaSourceFactory.client
        assertSame(api.connectionPool,live.connectionPool)
        assertNotSame(api.dispatcher,live.dispatcher)
        assertEquals(0,live.callTimeoutMillis)
        assertEquals(8_000,live.connectTimeoutMillis);assertEquals(8_000,live.readTimeoutMillis)
        assertEquals(90_000,api.callTimeoutMillis);assertEquals(20_000,api.connectTimeoutMillis)
        assertFalse(live.followSslRedirects)
    }

    @Test fun successfulTransfersReuseConnectionsAndRecordResponseAndFirs