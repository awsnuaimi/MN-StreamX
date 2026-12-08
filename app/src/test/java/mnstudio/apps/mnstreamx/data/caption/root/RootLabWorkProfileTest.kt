package mnstudio.apps.mnstreamx.data.caption.root

import android.app.Application
import mnstudio.apps.mnstreamx.data.caption.direct.DirectWorkProfile
import mnstudio.apps.mnstreamx.data.caption.direct.DirectWorkProfile.Scope
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30, 34], manifest = Config.NONE, application = Application::class)
class RootLabWorkProfileTest {
    @Test fun timingWrapperPreservesContinuousStreamSegmentsAndPcmCoverage() {
        class Voice : RootSpeechRecognizer {
            var accepts = 0
            override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? {
                accepts++
                return if (accepts % 10 == 0) RootSpeechRecognizer.Endpoint("fixed") else null
            }
            override fun finish() = RootSpeechRecognizer.Endpoint("")
            override fun reset() = Unit
        }
        val reference = RootSpeechStream(Voice())
        val work = DirectWorkProfile()
        val delegate = Voice()
        val measured = RootSpeechStream(RootLabWorkProfile(work).voice(delegate))
        val expected = mutableListOf<RootSpeechStream.Segment>()
        val actual = mutableListOf<RootSpeechStream.Segment>()
        repeat(3) { index ->
            val window = mnstudio.apps.mnstreamx.domain.caption.AudioWindow(FloatArray(32000) { .1f }, index * 2_000_000L)
            reference.accept(window, delivered = expected::add)
            measured.accept(window, delivered = actual::add)
        }
        reference.finish(expected::add); measured.finish(actual::add)
        assertEquals(expected, actual); assertEquals(60, delegate.accepts)
        assertEquals(reference.audioSamples, measured.audioSamples)
        assertEquals(reference.resets, measured.resets); assertEquals(reference.gapsUs, measured.gapsUs)
        assertEquals(60L, work.snapshot().single { it.scope == Scope.ASR_ACCEPT }.calls)
    }
    @Test fun wrapperPreservesPcmIdentityEndpointsNullsAndLifecycle() {
        var clock = 0L; var resets = 0; var input: ShortArray? = null
        val endpoint = RootSpeechRecognizer.Endpoint("private-fixture-text", .1, .2)
        val delegate = object : RootSpeechRecognizer {
            override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? {
                input = pcm; clock += 5; return if (pcm[0] == 0.toShort()) null else endpoint
            }
            override fun finish() = endpoint.also { clock += 2 }
            override fun reset() { resets++; clock += 1 }
            override fun boundary() = endpoint.also { clock += 3 }
        }
        val work = DirectWorkProfile({ clock })
        val wrapper = RootLabWorkProfile(work).voice(delegate)
        val pcm = shortArrayOf(1)
        assertSame(endpoint, wrapper.accept(pcm)); assertSame(pcm, input)
        assertNull(wrapper.accept(shortArrayOf(0)))
        assertSame(endpoint, wrapper.boundary()); assertSame(endpoint, wrapper.finish())
        wrapper.reset(); assertEquals(1, resets)
        val calls = work.snapshot().associateBy { it.scope }
        assertEquals(2L, calls.getValue(Scope.ASR_ACCEPT).calls)
        assertEquals(10L, calls.getValue(Scope.ASR_ACCEPT).wallNanos)
        assertEquals(1L, calls.getValue(Scope.ASR_FINISH).calls)
    }
    @Test fun nativeVoiceErrorsKeepTheirIdentityAndAreCounted() {
        val failure = IllegalStateException("native")
        val work = DirectWorkProfile({ 0 })
        val delegate = object : RootSpeechRecognizer {
            override fun accept(pcm: ShortArray): RootSpeechRecognizer.Endpoint? = throw failure
            override fun finish(): RootSpeechRecognizer.Endpoint = throw failure
            override fun reset() = Unit
        }
        val voice = RootLabWorkProfile(work).voice(delegate)
        assertSame(failure, assertThrows(IllegalStateException::class.java) { voice.accept(shortArrayOf(1)) })
        assertEquals(1L, work.snapshot().single().failures)
    }
    @Test fun reportIsBoundedContainsNoTranscriptAndPreservesExistingFields() {
        var clock = 0L
        val work = DirectWorkProfile({ clock })
        repeat(1000) { work.measure(Scope.MT_CHECK) { clock += 1_000_000 } }
        val report = JSONObject().put("status", "completed").put("translation_outcome", "partial")
        RootLabWorkProfile(work).writeTo(report)
        val profile = report.getJSONObject("work_profile")
        assertEquals(1, profile.getInt("schema")); assertTrue(profile.getBoolean("inclusive_scopes"))
        assertTrue(profile.getBoolean("workers_can_overlap")); assertTrue(profile.getBoolean("instrumented"))
        val regions = profile.getJSONArray("regions")
        assertEquals(1, regions.length())
        val check = regions.getJSONObject(0)
        assertEquals("MT_CHECK", check.getString("scope")); assertEquals(1000L, check.getLong("calls"))
        assertEquals(1000.0, check.getDouble("wall_total_ms"), .00001)
        assertEquals(0L, check.getLong("cpu_samples"))
        assertEquals("completed", report.getString("status")); assertEquals("partial", report.getString("translation_outcome"))
        assertFalse(profile.toString().contains("private-fixture-text"))
        assertTrue(profile.toString().length < 2048)
    }
}