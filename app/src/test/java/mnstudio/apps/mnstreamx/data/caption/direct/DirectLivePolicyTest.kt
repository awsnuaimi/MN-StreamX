package mnstudio.apps.mnstreamx.data.caption.direct

import org.junit.Assert.*
import org.junit.Test

class DirectLivePolicyTest {
    @Test fun onlyInstalledPolishArabicUsesDirectRoute() {
        assertTrue(DirectLivePolicy.select("pl", "ar", true))
        assertFalse(DirectLivePolicy.select("pl", "ar", false))
        assertFalse(DirectLivePolicy.select("pl", "en", true))
        assertFalse(DirectLivePolicy.select("en", "ar", true))
    }

    @Test fun preservesEveryWordAndOrderAcrossGroups() {
        val words = (1..55).map { "słowo$it" }
        val chunks = DirectLivePolicy.chunks(words.joinToString("  "))
        assertEquals(words, chunks.flatMap { it.split(' ') })
        assertEquals(1, chunks.size)
    }

    @Test fun preservesSentenceBoundaries() {
        assertEquals(listOf("Dzień dobry!", "Jak się masz?", "Dobrze."),
            DirectLivePolicy.chunks("Dzień dobry! Jak się masz? Dobrze."))
        assertTrue(DirectLivePolicy.chunks("   ").isEmpty())
    }

    @Test fun groupSizeAdaptsToMemoryAndAvailableText() {
        val mib = DirectLabPolicy.MIB
        assertEquals(3, DirectLivePolicy.groupSize(5, 600 * mib, 200 * 1024L))
        assertEquals(2, DirectLivePolicy.groupSize(2, 600 * mib, 200 * 1024L))
        assertEquals(2, DirectLivePolicy.groupSize(5, 450 * mib, 280 * 1024L))
        assertEquals(1, DirectLivePolicy.groupSize(5, 400 * mib, 280 * 1024L))
        assertEquals(1, DirectLivePolicy.groupSize(5, 600 * mib, 350 * 1024L))
        assertEquals(1, DirectLivePolicy.groupSize(1, 600 * mib, 200 * 1024L))
    }

    @Test fun oversizedInputsFailRatherThanTruncating() {
        assertTrue(runCatching { DirectLivePolicy.chunks("a".repeat(2001)) }.isFailure)
        assertEquals(listOf("a".repeat(101)), DirectLivePolicy.chunks("a".repeat(101)))
    }
    @Test fun recognizerBoundariesAreNotFlattenedIntoOneSentence() {
        assertEquals(listOf("nie wiem", "tak wrócę"), DirectLivePolicy.chunks("nie wiem\ntak wrócę"))
        assertEquals(listOf("nie wiem", "tak wrócę"), DirectLivePolicy.chunks("nie wiem\r\n\r\ntak wrócę"))
        assertEquals(listOf("nie wiem co się stało"), DirectLivePolicy.chunks("nie wiem   co się stało"))
    }

    @Test fun subjectAndVerbStayTogetherBeyondTheOldTwelveWordBoundary() {
        val text = "Jutro po śniadaniu w naszym nowym dużym budynku szkolnym moja kochana mama znajdzie salę."
        assertEquals(listOf(text), DirectLivePolicy.chunks(text))
    }

    @Test fun longGrammaticalContextsAreNotCutAtOneHundredCharacters() {
        val text = "Moja starsza siostra pojechała dzisiaj do naszego starego domu rodzinnego i opowiedziała nam całą historię."
        assertTrue(text.length > 100)
        assertEquals(listOf(text), DirectLivePolicy.chunks(text))
    }

}