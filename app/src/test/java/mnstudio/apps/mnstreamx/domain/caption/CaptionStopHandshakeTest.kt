package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CaptionStopHandshakeTest {
    @Test fun unbindWaitsForTheServiceToReceiveTheStopOrigin() = runTest {
        val acknowledged = CompletableDeferred<Unit>(); var delivered = false
        launch { delay(25); delivered = true; acknowledged.complete(Unit) }
        CaptionStopHandshake.run(acknowledged, false) { true }
        assertTrue(delivered); assertEquals(25L, testScheduler.currentTime)
    }
    @Test fun deadPeersAndAlreadyFinishedSessionsDoNotAddATimeout() = runTest {
        CaptionStopHandshake.run(CompletableDeferred(), false) { false }
        CaptionStopHandshake.run(CompletableDeferred(), true) { true }
        assertEquals(0L, testScheduler.currentTime)
    }
    @Test fun anOldServiceWithoutAcknowledgementCannotHoldCleanupIndefinitely() = runTest {
        CaptionStopHandshake.run(CompletableDeferred(), false) { true }
        assertEquals(500L, testScheduler.currentTime)
    }
    @Test fun aWrongAcknowledgementCannotReleaseAnotherSession() = runTest {
        val first = CompletableDeferred<Unit>(); val other = CompletableDeferred<Unit>()
        val waiting = async(StandardTestDispatcher(testScheduler)) { CaptionStopHandshake.run(first, false) { true } }
        other.complete(Unit); runCurrent(); assertFalse(waiting.isCompleted)
        first.complete(Unit); waiting.await()
        assertEquals(0L, testScheduler.currentTime)
    }
}