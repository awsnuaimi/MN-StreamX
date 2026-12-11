package mnstudio.apps.mnstreamx.ui.screen.home

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.flow.first
import mnstudio.apps.mnstreamx.domain.performance.PerformanceJournal
import mnstudio.apps.mnstreamx.domain.performance.PerformanceOutcome
import mnstudio.apps.mnstreamx.domain.performance.PerformanceSpans
import mnstudio.apps.mnstreamx.domain.performance.PerformanceStage
import mnstudio.apps.mnstreamx.util.LoadTimings

/** Foreground Home readiness, not Activity age or CPU time. Cancel an unfinished sample
 * on navigation/background; empty/error/source-selection UI can be ready too. */
@Composable
internal fun HomeEntryTiming(ready: Boolean) {
    val owner = LocalLifecycleOwner.current
    val spans = remember(owner) { PerformanceSpans(PerformanceJournal.recorder) }
    val activityTicket = remember(owner) { LoadTimings.activityTicket() }
    val currentReady = rememberUpdatedState(ready)
    LaunchedEffect(owner, spans) {
        var completed = false
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            if (completed) return@repeatOnLifecycle
            val ticket = spans.start(PerformanceStage.HOME_ENTRY_READY)
            try {
                snapshotFlow { currentReady.value }.first { value ->
                    if (!value) false else {
                        withFrameNanos { }; withFrameNanos { }
                        currentReady.value && owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                    }
                }
                if (spans.finish(ticket)) {
                    completed = true
                    LoadTimings.homeDrawn(activityTicket)
                }
            } finally {
                // No-op after completion; aborted foreground samples are not successful timings.
                spans.finish(ticket, PerformanceOutcome.CANCELLED)
            }
        }
    }
}
