package mnstudio.apps.mnstreamx.data.caption.direct

import java.nio.FloatBuffer
import kotlin.random.Random
import mnstudio.apps.mnstreamx.data.caption.MarianGreedySelection
import mnstudio.apps.mnstreamx.domain.caption.CaptionDiagnosticJournal
import org.junit.Test

class DirectSerialHotPathTest {
    @Test fun arraySelectionMatchesExistingBufferForTiesAndHistory() {
        val random = Random(37)
        repeat(300) {
            val vocabulary = 2 + random.nextInt(1, 150)
            val values = FloatArray(vocabulary + 5) { random.nextInt(-8, 9).toFloat() }
            val history = List(random.nextInt(0, 25)) { random.nextInt(vocabulary).toLong() }
            // A small vocabulary can ban all valid IDs. Compare the failures as well.
            val old = runCatching { MarianGreedySelection.choose(FloatBuffer.wrap(values), vocabulary, 0, 1, history) }
            val new = runCatching { MarianGreedySelection.choose(values, vocabulary, 0, 1, history) }
            check(old.getOrNull() == new.getOrNull())
            check(old.exceptionOrNull()?.javaClass == new.exceptionOrNull()?.javaClass)
        }
    }
    @Test fun nonFiniteScoresStillRejectEvenIfTheyWouldNotWin() {
        for (invalid in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY)) {
            val scores = floatArrayOf(0f, 4f, 3f, invalid)
            check(runCatching { MarianGreedySelection.choose(scores, 4, 0, 2, emptyList()) }.exceptionOrNull() is IllegalArgumentException)
        }
    }
    @Test fun cacheLayoutPreservesExactNamesOrderAndOwners() {
        val names = listOf("encoder_attention_mask", "past_key_values.0.encoder.key", "input_ids",
            "past_key_values.0.decoder.value", "past_key_values.1.encoder.value", "past_key_values.1.decoder.key")
        val actual = DirectCacheBindings.compile(names)
        val expected = names.filter { it.startsWith("past_key_values.") }.map {
            DirectCacheBindings.Binding(it, it.replaceFirst("past_key_values.", "present."), it.contains(".encoder."))
        }
        check(actual == expected)
        check(DirectCacheBindings.compile(listOf("input_ids")).isEmpty())
    }
    @Test fun liveTotalsPersistAndIncludeFailedNativeAttemptWithoutText() {
        CaptionDiagnosticJournal.clear()
        try {
            var now = 0L
            val profile = DirectWorkProfile({ now })
            profile.measure(DirectWorkProfile.Scope.MT_GRAPH_OPEN) { now += 10_000_000 }
            profile.measure(DirectWorkProfile.Scope.MT_ENGINE_SETUP) { now += 4_000_000 }
            runCatching { profile.measure(DirectWorkProfile.Scope.CACHED_DECODER_RUN) { now += 3_000_000; error("secret") } }
            DirectLiveWorkTotals.record(profile)
            val rows = CaptionDiagnosticJournal.summaries()
            check(rows.contains("DIRECT_MT_OPEN_TOTAL | 0 ms | n=1,graph_ms=10,setup_ms=4,check_ms=0"))
            check(rows.contains("DIRECT_MT_RUN_TOTAL | 0 ms | enc_ms=0,first_ms=0,past_ms=3,steps=1"))
            check(rows.none { it.contains("secret") })
            repeat(120) { CaptionDiagnosticJournal.record("TEST_EVENT", 0) }
            check(CaptionDiagnosticJournal.summaries() == rows)
        } finally { CaptionDiagnosticJournal.clear() }
    }
}
