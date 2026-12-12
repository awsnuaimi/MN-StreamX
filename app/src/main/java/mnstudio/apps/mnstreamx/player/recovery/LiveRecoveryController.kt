package mnstudio.apps.mnstreamx.player.recovery

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPhase
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryPolicyEvent
import mnstudio.apps.mnstreamx.domain.performance.LiveOutputProbe
import mnstudio.apps.mnstreamx.domain.performance.LiveReadStallPolicy
import mnstudio.apps.mnstreamx.domain.performance.LiveWatchdogBlocker
import mnstudio.apps.mnstreamx.domain.model.LiveRecoveryState

internal sealed interface PlaybackConnection {
    data object Unknown : PlaybackConnection
    data object Offline : PlaybackConnection
    data class Online(val networkHandle: Long, val validated: Boolean = false) : PlaybackConnection
}

/** All events run on the player application thread. Only one retry or watchdog is pending. */
internal class LiveRecoveryController(
    private val scope: CoroutineScope,
    private val onState: (LiveRecoveryState) -> Unit,
    private val retry: () -> Unit,
    private val onTimeout: () -> Unit,
    private val canRetry: () -> Boolean,
    private val nowMs: () -> Long,
    private val onPolicyEvent: (LiveRecoveryPolicyEvent) -> Unit = {},
    private val autoReconnect: () -> Boolean = { true }
) {
    private var active = false
    var playbackEstablished = false
        private set
    private var connection: PlaybackConnection = PlaybackConnection.Unknown
    private var attempts = 0
    private var retryPending = false
    private var retryNotBeforeMs = 0L
    private var pendingRetryAtMs: Long? = null
    private var networkChangedAtMs: Long? = null
    private var expediteNextRetry = false
    private var timer: Job? = null
    private var timerDeadlineMs = 0L
    private var establishedStallSinceMs: Long? = null
    private var stablePlayback: Job? = null
    private val outputProbe = LiveOutputProbe()
    private var suspectPending = false
    private var stableElapsed = false
    private var windowPriorityUsed = false
    private var starvationRecoveryUsed = false
    var state = LiveRecoveryState()
        private set
    val hasPlayedOrRetried: Boolean get() = playbackEstablished || attempts > 0

    fun reset() {
        close()
        active = true
    }

    fun close() {
        active = false
        playbackEstablished = false
        cancelTimers()
        attempts = 0
        windowPriorityUsed = false
        starvationRecoveryUsed = false
        retryPending = false
        retryNotBeforeMs = 0
        pendingRetryAtMs = null
        networkChangedAtMs = null
        expediteNextRetry = false
        publish(LiveRecoveryPhase.NONE)
    }

    fun suspendForBackground() {
        connection = PlaybackConnection.Unknown
        if (!active) return
        active = false
        playbackEstablished = false
        if (state.phase == LiveRecoveryPhase.CONNECTING) {
            // Releasing the player interrupts the active attempt before it can report progress.
            retryPending = true
            pendingRetryAtMs = nowMs()
        }
        cancelTimers()
        networkChangedAtMs = null
        expediteNextRetry = false
    }

    /** Returns true when recovery still owns the source or a permanent error needs user action. */
    fun resume(): Boolean {
        active = true
        playbackPermissionChanged()
        return retryPending || state.phase == LiveRecoveryPhase.FAILED
    }

    fun playbackPermissionChanged() {
        if (!active) return
        if (!canRetry()) {
            suspendRecovery()
        } else if (retryPending && timer == null) {
            schedule(expedited = expediteNextRetry && recentlyChangedNetwork())
        }
    }

    fun error(retryable: Boolean, retryAfterMs: Long = 0L, behindLiveWindow: Boolean = false) {
        if (!active) return
        cancelTimers()
        pendingRetryAtMs = null
        retryPending = retryable && autoReconnect()
        if (retryPending) {
            val now = nowMs()
            retryNotBeforeMs = maxOf(retryNotBeforeMs, now + retryAfterMs.coerceIn(0L, Long.MAX_VALUE - now))
            // One expedited fresh-source attempt per recovery epoch. Never bypass a server cooldown,
            // offline waiting, permissions, or the capped backoff on repeated failures.
            if (behindLiveWindow && playbackEstablished && state.phase == LiveRecoveryPhase.NONE &&
                !windowPriorityUsed && connection != PlaybackConnection.Offline && canRetry() &&
                retryNotBeforeMs <= now) {
                windowPriorityUsed = true
                pendingRetryAtMs = now + NETWORK_RETRY_DELAY_MS
                onPolicyEvent(LiveRecoveryPolicyEvent.WINDOW_PRIORITY)
            }
            playbackPermissionChanged()
        } else {
            publish(LiveRecoveryPhase.FAILED)
        }
    }

    private fun suspendRecovery() {
        cancelTimers()
        if (state.phase != LiveRecoveryPhase.FAILED) publish(LiveRecoveryPhase.NONE)
    }

    fun networkChanged(value: PlaybackConnection) {
        val previous = connection
        if (value == previous) return
        connection = value
        if (!active || !canRetry() || !autoReconnect()) return

        when (value) {
            PlaybackConnection.Offline -> {
                resetStability()
                if (autoReconnect() && (state.isRecovering || timer != null)) {
                    waitForNetwork()
                }
            }
            is PlaybackConnection.Online -> {
                val usableChange = previous == PlaybackConnection.Offline ||
                    (previous is PlaybackConnection.Online && (previous.networkHandle != value.networkHandle ||
                        (!previous.validated && value.validated)))
                if (usableChange || state.phase == LiveRecoveryPhase.WAITING_NETWORK) {
                    networkChangedAtMs = nowMs()
                    expediteNextRetry = true
                    onUsableNetworkChange()
                }
            }
            PlaybackConnection.Unknown -> Unit
        }
    }

    private fun onUsableNetworkChange() {
        when (state.phase) {
            LiveRecoveryPhase.WAITING_NETWORK, LiveRecoveryPhase.SCHEDULED -> schedule(expedited = true)
            LiveRecoveryPhase.CONNECTING, LiveRecoveryPhase.NONE -> {
                if (timer != null) watchForProgress(NETWORK_HANDOVER_TIMEOUT_MS)
            }
            else -> Unit
        }
    }

    fun waitIfOffline(): Boolean {
        if (!active || !autoReconnect() || !canRetry() || connection != PlaybackConnection.Offline) return false
        waitForNetwork()
        return true
    }

    private fun waitForNetwork() {
        cancelTimers()
        retryPending = true
        publish(LiveRecoveryPhase.WAITING_NETWORK)
        // A missing default-network callback must not leave a live channel waiting forever.
        scheduleRetryAt(nowMs() + maxOf(OFFLINE_RETRY_DELAY_MS, retryBackoffMs()))
    }

    fun awaitingPlayback(outputSuspect: Boolean = false) {
        if (!active || !canRetry()) return
        if (outputSuspect && playbackEstablished && state.phase == LiveRecoveryPhase.NONE) {
            suspectPending = true
            if (outputProbe.sample(nowMs(), false) == LiveOutputProbe.Observation.CONFIRMED) {
                resetStability()
            }
        } else resetStability()
        // Watchdog still starts at the FIRST missed sample; only the stability reset is filtered.
        when (state.phase) {
            LiveRecoveryPhase.NONE -> if (!waitIfOffline() && timer == null) {
                val timeoutMs = when {
                    recentlyChangedNetwork() -> NETWORK_HANDOVER_TIMEOUT_MS
                    playbackEstablished -> ESTABLISHED_STALL_TIMEOUT_MS
                    else -> STALL_TIMEOUT_MS
                }
                watchForProgress(timeoutMs)
                if (timeoutMs == ESTABLISHED_STALL_TIMEOUT_MS) establishedStallSinceMs = nowMs()
            }
            LiveRecoveryPhase.CONNECTING -> if (timer == null) watchForProgress(CONNECT_TIMEOUT_MS)
            else -> Unit
        }
    }

    /** Optional shortening ONLY of the established-playback watchdog, not the retry timer.
     * Never touches startup, offline wait, CONNECTING, network handover, or server cooldown. */
    fun considerReadStall(qualified: Boolean): LiveWatchdogBlocker =
        considerEstablishedStall(qualified, LiveRecoveryPolicyEvent.READ_STALL_WATCHDOG)

    fun considerBufferIntegrity(qualified: Boolean): LiveWatchdogBlocker =
        considerEstablishedStall(qualified, LiveRecoveryPolicyEvent.BUFFER_INTEGRITY_WATCHDOG)

    /** At most one extra early deadline for allocator starvation per user selection.
     * Same existing watchdog, permission, validated network, backoff and cooldown checks. */
    fun considerBufferStarvation(qualified: Boolean): LiveWatchdogBlocker {
        if (starvationRecoveryUsed) return LiveWatchdogBlocker.NOT_QUALIFIED
        val result = considerEstablishedStall(qualified, LiveRecoveryPolicyEvent.BUFFER_STARVATION_WATCHDOG)
        if (result == LiveWatchdogBlocker.EARLY_REQUESTED) starvationRecoveryUsed = true
        return result
    }

    private fun considerEstablishedStall(qualified: Boolean, event: LiveRecoveryPolicyEvent): LiveWatchdogBlocker {
        if (!qualified) return LiveWatchdogBlocker.NOT_QUALIFIED
        if (!active) return LiveWatchdogBlocker.NOT_ACTIVE
        if (!canRetry() || !autoReconnect()) return LiveWatchdogBlocker.PERMISSION
        if (!playbackEstablished) return LiveWatchdogBlocker.NOT_ESTABLISHED
        if (state.phase != LiveRecoveryPhase.NONE) return LiveWatchdogBlocker.RECOVERY_PHASE
        if (timer == null) return LiveWatchdogBlocker.NO_TIMER
        if (retryPending) return LiveWatchdogBlocker.RETRY_PENDING
        if ((connection as? PlaybackConnection.Online)?.validated != true) return LiveWatchdogBlocker.NETWORK
        val now = nowMs()
        val since = establishedStallSinceMs ?: return LiveWatchdogBlocker.NO_STALL_CLOCK
        if (now < retryNotBeforeMs) return LiveWatchdogBlocker.SERVER_WAIT
        if (now - since < LiveReadStallPolicy.MIN_STALL_MS) return LiveWatchdogBlocker.STALL_AGE
        if (timerDeadlineMs <= now + 1L) return LiveWatchdogBlocker.DEADLINE
        watchForProgress(1L)
        onPolicyEvent(event)
        return LiveWatchdogBlocker.EARLY_REQUESTED
    }

    /** Only playback progress can complete an attempt. Media3 can report READY before playback. */
    fun playbackAdvanced() {
        if (!active || !canRetry() ||
            (state.phase != LiveRecoveryPhase.NONE && state.phase != LiveRecoveryPhase.CONNECTING)) return
        playbackEstablished = true
        cancelTimer()
        // Playback progress supersedes an offline report if Android missed the return event.
        if (state.phase == LiveRecoveryPhase.CONNECTING && connection == PlaybackConnection.Offline) {
            connection = PlaybackConnection.Unknown
        }
        publish(LiveRecoveryPhase.NONE)
        suspectPending = false
        outputProbe.reset()
        if (stableElapsed) {
            completeStability()
        } else if (attempts > 0 && stablePlayback == null && connection != PlaybackConnection.Offline) {
            stablePlayback = scope.launch {
                delay(STABLE_PLAYBACK_MS)
                stablePlayback = null
                if (!active || !canRetry() || connection == PlaybackConnection.Offline ||
                    state.phase != LiveRecoveryPhase.NONE) {
                    resetStability()
                } else if (suspectPending) {
                    // Do not reset the retry count until actual progress returns.
                    stableElapsed = true
                } else completeStability()
            }
        }
    }

    private fun completeStability() {
        stableElapsed = false
        attempts = 0
        retryNotBeforeMs = 0
        windowPriorityUsed = false
        onPolicyEvent(LiveRecoveryPolicyEvent.STABLE_RESET)
        publish(LiveRecoveryPhase.NONE)
    }

    fun resetStability() {
        stablePlayback?.cancel()
        stablePlayback = null
        stableElapsed = false
        suspectPending = false
        outputProbe.reset()
    }

    private fun schedule(expedited: Boolean) {
        if (connection == PlaybackConnection.Offline) {
            waitForNetwork()
            return
        }
        val backoffMs = if (expedited) NETWORK_RETRY_DELAY_MS else retryBackoffMs()
        val deadlineMs = nowMs() + backoffMs
        val savedDeadlineMs = pendingRetryAtMs
        val retryAt = if (expedited && savedDeadlineMs != null) {
            minOf(deadlineMs, savedDeadlineMs)
        } else {
            savedDeadlineMs ?: deadlineMs
        }
        scheduleRetryAt(retryAt)
        publish(LiveRecoveryPhase.SCHEDULED, nextAttemptNumber(), pendingRetryAtMs)
    }

    private fun nextAttemptNumber(): Int = attempts + if (attempts == Int.MAX_VALUE) 0 else 1

    private fun retryBackoffMs(): Long = RETRY_DELAYS_MS[attempts.coerceAtMost(RETRY_DELAYS_MS.lastIndex)]

    private fun scheduleRetryAt(deadlineMs: Long) {
        val retryAtMs = maxOf(deadlineMs, retryNotBeforeMs)
        runAt(retryAtMs) {
            attempts = nextAttemptNumber()
            retryPending = false
            pendingRetryAtMs = null
            expediteNextRetry = false
            publish(LiveRecoveryPhase.CONNECTING)
            watchForProgress(CONNECT_TIMEOUT_MS)
            retry()
        }
        pendingRetryAtMs = timerDeadlineMs
    }

    private fun recentlyChangedNetwork(): Boolean {
        val changedAt = networkChangedAtMs ?: return false
        return nowMs() - changedAt < NETWORK_HANDOVER_WINDOW_MS
    }

    private fun watchForProgress(timeoutMs: Long) {
        runAt(nowMs() + timeoutMs, onTimeout)
    }

    private fun runAt(deadlineMs: Long, action: () -> Unit) {
        if (timer != null && timerDeadlineMs <= deadlineMs) return
        cancelTimer()
        timerDeadlineMs = deadlineMs
        timer = scope.launch {
            delay((deadlineMs - nowMs()).coerceAtLeast(1L))
            timer = null
            if (canRetry()) action() else suspendRecovery()
        }
    }

    private fun cancelTimer() {
        timer?.cancel()
        timer = null
        establishedStallSinceMs = null
    }

    private fun cancelTimers() {
        cancelTimer()
        resetStability()
    }

    private fun publish(
        phase: LiveRecoveryPhase,
        attempt: Int = attempts,
        retryAtElapsedRealtimeMs: Long? = null
    ) {
        val next = LiveRecoveryState(phase, attempt, retryAtElapsedRealtimeMs)
        if (next != state) {
            state = next
            onState(next)
        }
    }

    companion object {
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val STALL_TIMEOUT_MS = 30_000L
        private const val ESTABLISHED_STALL_TIMEOUT_MS = 15_000L
        const val STABLE_PLAYBACK_MS = 15_000L
        private const val NETWORK_HANDOVER_TIMEOUT_MS = 8_000L
        private const val NETWORK_HANDOVER_WINDOW_MS = 15_000L
        private const val NETWORK_RETRY_DELAY_MS = 1_000L
        private const val OFFLINE_RETRY_DELAY_MS = 15_000L
        private val RETRY_DELAYS_MS = longArrayOf(1_000L, 3_000L, 7_000L, 15_000L, 30_000L)
    }
}
