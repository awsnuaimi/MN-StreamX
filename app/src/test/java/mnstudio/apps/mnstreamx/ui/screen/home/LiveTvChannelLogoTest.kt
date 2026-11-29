package mnstudio.apps.mnstreamx.ui.screen.home

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import coil.Coil
import coil.EventListener
import coil.ImageLoader
import coil.annotation.ExperimentalCoilApi
import coil.request.ErrorResult
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import mnstudio.apps.mnstreamx.domain.model.Channel
import mnstudio.apps.mnstreamx.domain.model.HomeAppearance
import mnstudio.apps.mnstreamx.domain.model.HomeLanguage
import mnstudio.apps.mnstreamx.ui.presentation.LiveChannelRow
import mnstudio.apps.mnstreamx.ui.state.*
import mnstudio.apps.mnstreamx.ui.theme.IPTVAppTheme
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w960dp-h540dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@OptIn(ExperimentalCoilApi::class)
class LiveTvChannelLogoTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val server = MockWebServer()
    private val client = OkHttpClient.Builder().callTimeout(5, TimeUnit.SECONDS).build()
    private lateinit var loader: ImageLoader
    private val images = ConcurrentHashMap<String, ByteArray>()
    private val paths = CopyOnWriteArrayList<String>()
    private val errors = CopyOnWriteArrayList<String>()
    @Volatile private var serveCatalog = false
    private lateinit var imageBytes: ByteArray
    private var visible by mutableStateOf(true)
    private val colors = HomeTvPalettes.forMode(true)
    private var row by mutableStateOf(LiveChannelRow("test", "Test channel", listOf(
        Channel("hd", "Test HD", streamUrl = "https://synthetic.invalid/live"),
    )))

    @Before fun setup() {
        imageBytes = png()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path.orEmpty()
                paths.add(path)
                val bytes = images[path] ?: imageBytes.takeIf { serveCatalog }
                    ?: return MockResponse().setResponseCode(404)
                return MockResponse().setHeader("Content-Type", "image/png")
                    .setBody(Buffer().write(bytes))
            }
        }
        server.start()
        // Each test owns its loader. Cache reuse is covered by AppImageLoaderTest.
        loader = ImageLoader.Builder(compose.activity.applicationContext)
            .okHttpClient(client).memoryCache(null).diskCache(null)
            // The pixel assertion below draws into a software Canvas.
            .allowHardware(false).crossfade(false)
            .eventListener(object : EventListener {
                override fun onError(request: ImageRequest, result: ErrorResult) {
                    errors.add("${request.data}: ${result.throwable}")
                }
            }).build()
        Coil.setImageLoader(loader)
    }

    @After fun finish() {
        try {
            // Dispose AsyncImage requests before shutting down their loader/server.
            compose.runOnIdle { visible = false }
            compose.waitForIdle()
        } finally {
            try {
                if (::loader.isInitialized) loader.shutdown()
                Coil.reset()
            } finally {
                client.dispatcher.cancelAll()
                try { server.shutdown() } finally {
                    client.dispatcher.executorService.shutdownNow()
                    client.connectionPool.evictAll()
                }
            }
        }
    }

    private fun png(): ByteArray {
        val bitmap = Bitmap.createBitmap(96, 48, Bitmap.Config.ARGB_8888)
        return ByteArrayOutputStream().use { output ->
            try {
                bitmap.eraseColor(android.graphics.Color.rgb(0, 200, 80))
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
                output.toByteArray()
            } finally { bitmap.recycle() }
        }
    }

    private fun good(path: String) { images[path] = imageBytes }
    private fun url(path: String) = server.url(path).toString()
    private fun setLogo(url: String?) {
        row = row.copy(variants = listOf(row.variants.first().copy(logoUrl = url)))
    }
    private fun qualities(first: String, second: String) {
        val base = row.variants.first()
        row = row.copy(variants = listOf(
            base.copy(id = "fhd", logoUrl = url(first)),
            base.copy(id = "hd", logoUrl = url(second)),
        ))
    }
    private fun board(show: Boolean = true, preferred: String? = null) {
        compose.setContent {
            MaterialTheme { if (visible) LiveTvChannelLogo(row, preferred, colors, show) }
        }
    }
    private fun exists(tag: String) =
        compose.onAllNodesWithTag(tag, true).fetchSemanticsNodes().isNotEmpty()
    private fun await(message: String, condition: () -> Boolean) {
        try { compose.waitUntil(10_000, condition) } catch (error: Throwable) {
            throw AssertionError("$message; HTTP paths=$paths; image errors=$errors", error)
        }
    }
    private fun loaded(key: String = "test") {
        await("Logo $key must load") {
            exists("live-logo-loaded-$key") ||
                (errors.isNotEmpty() && !exists("live-logo-loading-$key"))
        }
        assertTrue("Logo $key did not decode; HTTP paths=$paths; image errors=$errors",
            exists("live-logo-loaded-$key"))
        compose.onNodeWithTag("live-logo-fallback-$key", true).assertDoesNotExist()
    }
    private fun failed(expectedRequests: Int) {
        await("Failed logos must leave the TV icon") {
            // Read semantics even before the request arrives to pump Android's main looper.
            val loading = exists("live-logo-loading-test")
            paths.size == expectedRequests && !loading
        }
        compose.onNodeWithTag("live-logo-fallback-test", true).assertExists()
    }

    @Test fun providerLogoIsActuallyDecodedAndDrawnWithoutAChannelLetter() {
        good("/logo.png"); setLogo(url("/logo.png")); board(); loaded()
        compose.onNodeWithText("T").assertDoesNotExist()
        compose.runOnIdle {
            val view = compose.activity.findViewById<View>(android.R.id.content)
            val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            try {
                view.draw(Canvas(image))
                val pixel = image.getPixel(24, 16)
                assertTrue(android.graphics.Color.green(pixel) > 150)
                assertTrue(android.graphics.Color.red(pixel) < 60)
            } finally { image.recycle() }
        }
    }
    @Test fun missingLogosUseATvIconAndNeverLetters() {
        board()
        compose.onNodeWithTag("live-logo-fallback-test", true).assertExists()
        compose.onNodeWithText("T").assertDoesNotExist()
        assertEquals(0, server.requestCount)
    }
    @Test fun aFailedLogoKeepsTheIconInsteadOfBreakingTheRow() {
        setLogo(url("/missing.png")); board(); failed(1)
        assertEquals(listOf("/missing.png"), paths.toList())
    }
    @Test fun disablingLogosDoesNotStartANetworkRequest() {
        setLogo(url("/not-requested.png")); board(show = false)
        compose.onNodeWithTag("live-logo-fallback-test", true).assertExists()
        assertEquals(0, server.requestCount)
    }
    @Test fun qualityFallbackUsesOnlyTheSameChannelFamily() {
        good("/valid.png"); qualities("/broken.png", "/valid.png")
        board(preferred = "fhd"); loaded()
        assertEquals(listOf("/broken.png", "/valid.png"), paths.toList())
    }
    @Test fun aCorruptImageFallsBackToTheNextQuality() {
        images["/corrupt.png"] = "invalid PNG".toByteArray()
        good("/valid.png"); qualities("/corrupt.png", "/valid.png")
        board(preferred = "fhd"); loaded()
        assertEquals(listOf("/corrupt.png", "/valid.png"), paths.toList())
        assertEquals(1, errors.size)
    }
    @Test fun allFailedQualitiesStopAfterEachDistinctUrl() {
        qualities("/missing-fhd.png", "/missing-hd.png")
        board(preferred = "fhd"); failed(2)
        assertEquals(listOf("/missing-fhd.png", "/missing-hd.png"), paths.toList())
        assertEquals(2, errors.size)
    }
    @Test fun aLargeCatalogLoadsOnlyVisibleLogosAndTheNextVisibleWindow() {
        serveCatalog = true
        val catalog = (0 until 200).map {
            Channel("$it", "Synthetic $it HD", logoUrl = url("/$it.png"),
                streamUrl = "https://synthetic.invalid/$it")
        }
        val state = HomeUiState(channels = catalog, visibleChannels = catalog,
            isLoading = false, browseScope = "scope")
        compose.setContent {
            IPTVAppTheme { if (visible) {
                LiveTvBrowser(state, HomeAppearance(language = HomeLanguage.GERMAN),
                    HomeLabels(HomeLanguage.GERMAN), HomeGuideState(), 1, CaptionUiState(),
                    {}, {}, {}, {}, {}, true, { _, _ -> }, {}, {}, Modifier.fillMaxSize(),
                    projectionDispatcher = Dispatchers.Main.immediate)
            } }
        }
        loaded("0")
        assertTrue("Offscreen catalog must stay unloaded", server.requestCount in 1..12)
        compose.onNodeWithTag("live-channel-list").performScrollToIndex(100)
        loaded("100")
        assertTrue("Only two visible windows may request images", server.requestCount <= 28)
    }
    @Test fun aNewLogoUrlCanRecoverFromAMissingLogo() {
        board()
        compose.onNodeWithTag("live-logo-fallback-test", true).assertExists()
        good("/changed.png")
        compose.runOnIdle { setLogo(url("/changed.png")) }
        loaded()
        assertEquals(listOf("/changed.png"), paths.toList())
    }
}