package mnstudio.apps.mnstreamx.domain.caption

import kotlinx.coroutines.Deferred
import kotlinx.coroutines.withTimeoutOrNull

/** A bounded teardown handshake: let the service receive the stop cause before unbinding it.
 * Run from the caller's NonCancellable cleanup context. No startup or inference delay is added. */
object CaptionStopHandshake {
    const val ACK_TIMEOUT_MS = 500L
    suspend fun run(acknowledged: Deferred<Unit>, alreadyFinished: Boolean, send: () -> Boolean) {
        if (!send() || alreadyFinished) return
        withTimeoutOrNull(ACK_TIMEOUT_MS) { acknowledged.await() }
    }
}