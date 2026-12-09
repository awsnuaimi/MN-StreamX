package mnstudio.apps.mnstreamx.player.controller

import android.content.Context
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import mnstudio.apps.mnstreamx.data.network.HttpClient
import mnstudio.apps.mnstreamx.domain.performance.LiveStartupTrace
import mnstudio.apps.mnstreamx.domain.performance.LiveTransferMeter
import mnstudio.apps.mnstreamx.domain.performance.PerformanceStage
import mnstudio.apps.mnstreamx.player.recovery.LiveRecoveryErrors
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Dispatcher
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Response

/** Live-only transport. Reuses the API connection pool without imposing its finite call timeout. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object LiveMediaSourceFactory {
    internal val client by lazy {
        HttpClient.create().newBuilder()
            .dispatcher(Dispatcher())
            .connectTimeout(8,TimeUnit.SECONDS)
            .readTimeout(8,TimeUnit.SECONDS)
            .callTimeout(0,TimeUnit.MILLISECONDS)
            .followSslRedirects(false)
            .build()
    }

    fun dataSource(context: Context, trace: LiveStartupTrace, requests: LivePlaybackRequests): DataSource.Factory {
        val http = OkHttpDataSource.Factory(requests.client)
            .setUserAgent(System.getProperty("http.agent") ?: Util.getUserAgent(context,"MN StreamX"))
        // The listener belongs to this media source, never to a mutable global current channel.
        // Observe actual read invocations, not just silence between transfer callbacks.
        // Delegation preserves open/close, transfer listeners, URI and response headers.
        val observedHttp = DataSource.Factory {
            val upstream = http.createDataSource()
            val meter = requests.transferMeter
            if (meter == null) upstream else object : DataSource by upstream {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (length <= 0) return upstream.read(buffer, offset, length)
                    val start = meter.readStarted()
                    return try { upstream.read(buffer, offset, length) }
                    finally { meter.readFinished(start) }
                }
            }
        }
        return DefaultDataSource.Factory(context, observedHttp).setTransferListener(object : TransferListener {
            override fun onTransferInitializing(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) = Unit
            override fun onTransferStart(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                if (isNetwork) {
                    requests.transferMeter?.start()
                    trace.reached(PerformanceStage.LIVE_HTTP_OPEN)
                }
            }
            override fun onBytesTransferred(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean, bytesTransferred: Int) {
                if (isNetwork && bytesTransferred > 0) {
                    requests.transferMeter?.bytes(bytesTransferred)
                    trace.networkBytes(SystemClock.elapsedRealtime())
                }
            }
            override fun onTransferEnd(source: DataSource, dataSpec: DataSpec, isNetwork: Boolean) {
                if (isNetwork) requests.transferMeter?.end()
            }
        })
    }

    fun create(context: Context, trace: LiveStartupTrace, requests: LivePlaybackRequests) =
        DefaultMediaSourceFactory(dataSource(context, trace, requests)).setLoadErrorHandlingPolicy(LiveLoadErrorPolicy)
}

/** Owns the HTTP calls of one media source through the end of their response bodies. */
internal class LivePlaybackRequests(
    baseClient: OkHttpClient = LiveMediaSourceFactory.client,
    val transferMeter: LiveTransferMeter? = null
) {
    private val lock = Any()
    // This map already owned each live call; add only its timing, no URL or headers.
    private class CallTiming(val startedAt: Long, var headersSeen: Boolean = false, var lastHeadersAt: Long? = null)
    private val activeCalls = mutableMapOf<Call, CallTiming>()
    private fun nowMs() = System.nanoTime() / 1_000_000L
    private var retired = false

    val client = baseClient.newBuilder()
        .eventListener(object : EventListener() {
            override fun callStart(call: Call) {
                val cancel = synchronized(lock) {
                    if (retired) true else {
                        activeCalls[call] = CallTiming(nowMs())
                        false
                    }
                }
                if (cancel) call.cancel()
            }

            override fun responseHeadersEnd(call: Call, response: Response) {
                synchronized(lock) {
                    val timing = activeCalls[call] ?: return
                    val now = nowMs()
                    timing.lastHeadersAt = now
                    if (!timing.headersSeen) {
                        timing.headersSeen = true
                        transferMeter?.responseHeaders(now - timing.startedAt)
                    }
                }
            }

            override fun callEnd(call: Call) = remove(call, true)

            override fun callFailed(call: Call, ioe: IOException) = remove(call, false)

            private fun remove(call: Call, completed: Boolean) {
                synchronized(lock) {
                    val timing = activeCalls.remove(call) ?: return
                    val now = nowMs()
                    if (!timing.headersSeen) transferMeter?.endedWithoutHeaders(now - timing.startedAt)
                    else if (completed) timing.lastHeadersAt?.let { transferMeter?.afterHeadersCompleted(now - it) }
                    Unit
                }
            }
        })
        .build()

    fun cancel() {
        val calls = synchronized(lock) {
            if (retired) return
            retired = true
            activeCalls.keys.toList().also { activeCalls.clear() }
        }
        transferMeter?.close()
        calls.forEach(Call::cancel)
    }
}

/** Let the live session handle selected HTTP retries and server cooldowns. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object LiveLoadErrorPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getRetryDelayMsFor(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Long =
        if (requiresSessionRecovery(loadErrorInfo)) C.TIME_UNSET else super.getRetryDelayMsFor(loadErrorInfo)

    override fun getFallbackSelectionFor(
        fallbackOptions: LoadErrorHandlingPolicy.FallbackOptions,
        loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo
    ): LoadErrorHandlingPolicy.FallbackSelection? =
        if (requiresSessionRecovery(loadErrorInfo)) null else super.getFallbackSelectionFor(fallbackOptions, loadErrorInfo)

    private fun requiresSessionRecovery(loadErrorInfo: LoadErrorHandlingPolicy.LoadErrorInfo): Boolean {
        val http = loadErrorInfo.exception as? HttpDataSource.InvalidResponseCodeException ?: return false
        return LiveRecoveryErrors.shouldDeferHttpRetry(http)
    }
}