package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CaptionStopOriginTest {
    @Test fun fixedCodesRoundTripAndUnknownCodesNeverBecomeAValidCaller() {
        assertEquals(CaptionStopOrigin.entries.size, CaptionStopOrigin.entries.map { it.code }.toSet().size)
        CaptionStopOrigin.entries.forEach { assertEquals(it, CaptionStopOrigin.fromCode(it.code)) }
        assertEquals(CaptionStopOrigin.UNKNOWN, CaptionStopOrigin.fromCode(-1))
        assertEquals(CaptionStopOrigin.UNKNOWN, CaptionStopOrigin.fromCode(Int.MAX_VALUE))
    }
    @Test fun nestedCoroutineWrappersRetainTheOriginalStopRequestWithoutReadingMessages() {
        val cause = CaptionStopped(CaptionStopOrigin.PLAYER_IDLE)
        val wrapper = CancellationException("private URL or dialogue").apply { initCause(cause) }
        assertEquals(CaptionStopOrigin.PLAYER_IDLE, CaptionStopOrigin.from(wrapper))
        assertEquals(CaptionStopOrigin.UNKNOWN, CaptionStopOrigin.from(CancellationException("PLAYER_IDLE")))
    }
    @Test fun unknownAndCyclicCausesRemainUnknown() {
        val first = IllegalStateException("private"); val second = IllegalStateException("private")
        first.initCause(second); second.initCause(first)
        assertEquals(CaptionStopOrigin.UNKNOWN, CaptionStopOrigin.from(first))
    }
    @Test fun aRealCoroutineTimeoutIsRecognizedWithoutItsMessage() = runTest {
        val failure = runCatching { withTimeout(1) { delay(10) } }.exceptionOrNull()
        assertEquals(CaptionStopOrigin.TIMEOUT, CaptionStopOrigin.from(checkNotNull(failure)))
    }
}