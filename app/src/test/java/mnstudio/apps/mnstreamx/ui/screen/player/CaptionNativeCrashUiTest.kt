package mnstudio.apps.mnstreamx.ui.screen.player

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import mnstudio.apps.mnstreamx.domain.caption.*
import mnstudio.apps.mnstreamx.domain.model.*
import mnstudio.apps.mnstreamx.domain.repository.*
import mnstudio.apps.mnstreamx.ui.component.common.LocalizedResources
import mnstudio.apps.mnstreamx.ui.theme.IPTVAppTheme
import mnstudio.apps.mnstreamx.viewmodel.CaptionViewModel
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w1280dp-h720dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CaptionNativeCrashUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val store = ViewModelStore()
    @After fun cleanup() { compose.runOnIdle { store.clear() } }

    @Test fun theGermanCaptionDialogShowsTheCrashedStageSignalAndLibrary() {
        val crash = CaptionNativeCrash("VOSK_MODEL", 6, "armeabi-v7a",
            listOf("libvosk.so +0x4321 vosk_model_new"))
        lateinit var vm: CaptionViewModel
        compose.runOnUiThread {
            val repository = object : CaptionRepository {
                private val value = MutableStateFlow(CaptionSettings(mode = CaptionMode.GENERATED,
                    source = "pl", translationBackend = TranslationBackend.OFFLINE_POLISH_VOSK))
                override fun observe() = value
                override suspend fun save(settings: CaptionSettings) { value.value = settings }
            }
            val runner = object : PolishCaptionRunner {
                override fun arm() = true
                override suspend fun run(input: CaptionAudioInput, settings: CaptionSettings,
                    publish: (CaptionPipelineState) -> Unit) {
                    publish(CaptionPipelineState(CaptionProgress(CaptionStatus.POLISH_STOPPED,
                        workerFailure = CaptionWorkerFailure.NATIVE_CRASH, nativeCrash = crash)))
                }
            }
            vm = CaptionViewModel(repository, Dispatchers.IO, object : CaptionModels {
                override suspend fun prepare(progress: (Int) -> Unit): File = error("Unexpected native load")
            }, SpeechEngineFactory { error("Unexpected speech engine") },
                CaptionTranslatorFactory { error("Unexpected translator") }, CaptionDevice { true },
                object : CloudCredentialVault {
                    override suspend fun read(): CloudCredentials? = null
                    override suspend fun save(value: CloudCredentials) = Unit
                    override suspend fun clear() = Unit
                }, CloudCaptionSessionFactory { _, _, _ -> error("Unexpected cloud session") }, polishRunner = runner)
            store.put("captions", vm)
            vm.bind(object : CaptionAudioInput {
                override val positionUs = 0L
                override fun open(): CaptionFeed = error("Unexpected audio capture")
            }, "polish-channel")
        }
        compose.setContent {
            IPTVAppTheme(theme = HomeTheme.RED) {
                LocalizedResources(HomeLanguage.GERMAN) {
                    Surface(Modifier.fillMaxSize()) { PlayerCaptionDialog(vm, null) {} }
                }
            }
        }
        compose.runOnIdle { ShadowDialog.getLatestDialog().window!!.decorView.dispatchWindowFocusChanged(true) }
        compose.waitUntil { vm.generated.value.progress.nativeCrash != null }
        compose.onNodeWithTag("caption-options").performScrollToNode(hasTestTag("caption-native-crash-details"))
        compose.onNodeWithTag("caption-native-crash-details")
            .assertIsDisplayed()
            .assertTextContains("VOSK_MODEL | SIGABRT (6) | armeabi-v7a", substring = true)
            .assertTextContains("libvosk.so", substring = true)
    }
}