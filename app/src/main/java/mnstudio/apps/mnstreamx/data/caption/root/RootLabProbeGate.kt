package mnstudio.apps.mnstreamx.data.caption.root

import java.util.concurrent.atomic.AtomicLong

/** Serial physical probes, with bounded reuse of a successful snapshot outside the probe lock.
 * A probe may return an earlier expiry (for example the remaining PSS freshness budget).
 * The timestamp precedes the read, so slow probes cannot make old RSS look new. */
internal class RootLabProbeGate(private val reuseMillis: Long, private val now: () -> Long,
    private val active: () -> Unit) {
    data class Stats(val requests: Long, val probes: Long, val reused: Long,
        val failures: Long, val probeMillis: Long, val maxReuseAgeMillis: Long)
    private data class Snapshot(val began: Long, val until: Long)
    init { require(reuseMillis in 0..250) }
    private val lock = Any()
    @Volatile private var last: Snapshot? = null
    private val requests = AtomicLong()
    private val probes = AtomicLong()
    private val reused = AtomicLong()
    private val failures = AtomicLong()
    private val probeMillis = AtomicLong()
    private val maxReuseAge = AtomicLong()

    private fun tryReuse(): Boolean {
        if (reuseMillis == 0L) return false
        active()
        val snapshot = last ?: return false
        val at = now()
        if (at < snapshot.began || at > snapshot.until) return false
        reused.incrementAndGet()
        maxReuseAge.accumulateAndGet(at - snapshot.began) { a, b -> maxOf(a, b) }
        return true
    }

    fun check(forceFresh: Boolean, probe: () -> Long?) {
        requests.incrementAndGet()
        active()
        if (!forceFresh && tryReuse()) return
        synchronized(lock) {
            active()
            if (!forceFresh && tryReuse()) return@synchronized
            val began = now()
            probes.incrementAndGet()
            try {
                val expiry = probe()
                active()
                val capped = if (began > Long.MAX_VALUE - reuseMillis) Long.MAX_VALUE else began + reuseMillis
                last = Snapshot(began, minOf(capped, expiry ?: Long.MAX_VALUE))
            } catch (error: Throwable) {
                last = null
                failures.incrementAndGet()
                throw error
            } finally {
                probeMillis.addAndGet((now() - began).coerceAtLeast(0))
            }
        }
    }

    fun stats() = Stats(requests.get(), probes.get(), reused.get(), failures.get(),
        probeMillis.get(), maxReuseAge.get())
    fun <T> locked(action: () -> T): T = synchronized(lock) { action() }
}