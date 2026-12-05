package mnstudio.apps.mnstreamx.domain.performance

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream

/** Fixed-size, versioned private format; rejects corrupted or oversized records. */
internal object StabilityLedgerCodec {
    const val MAX_BYTES = 32 * 1024
    private val keyPattern = Regex("[a-f0-9]{64}")
    fun read(input: InputStream): StabilityLedgerState {
        val data = DataInputStream(input)
        require(data.readInt() == 0x4D4E5332 && data.readInt() == 1)
        val count = data.readInt().also { require(it in 0..StabilityLedger.MAX_PROFILES) }
        val profiles = buildMap {
            repeat(count) {
                val key = data.readUTF().also { require(keyPattern.matches(it)) }
                val points = data.readDouble().also { require(it.isFinite() && it in 0.0..100.0) }
                val observed = data.readLong().also { require(it in 0..3_600_000L) }
                val at = data.readLong().also { require(it >= 0) }
                require(put(key, StabilityRisk(points, observed, at)) == null)
            }
        }
        val events = List(data.readInt().also { require(it in 0..StabilityLedger.MAX_SERVER_EVENTS) }) {
            val endpoint = data.readUTF().also { require(keyPattern.matches(it)) }
            val channel = data.readUTF().also { require(keyPattern.matches(it)) }
            StabilityServerEvent(endpoint, channel, data.readLong().also { require(it >= 0) })
        }
        require(events.distinctBy { it.endpoint to it.channel }.size == events.size)
        val offline = data.readLong().also { require(it >= -1L) }.takeIf { it >= 0L }
        require(data.read() == -1)
        return StabilityLedgerState(profiles, events, offline)
    }
    fun write(output: OutputStream, state: StabilityLedgerState) {
        require(state.profiles.size <= StabilityLedger.MAX_PROFILES && state.serverEvents.size <= StabilityLedger.MAX_SERVER_EVENTS)
        val data = DataOutputStream(output)
        data.writeInt(0x4D4E5332); data.writeInt(1)
        data.writeInt(state.profiles.size)
        state.profiles.forEach { (key, risk) ->
            data.writeUTF(key); data.writeDouble(risk.points); data.writeLong(risk.observedMs); data.writeLong(risk.updatedAt)
        }
        data.writeInt(state.serverEvents.size)
        state.serverEvents.forEach { event ->
            data.writeUTF(event.endpoint); data.writeUTF(event.channel); data.writeLong(event.at)
        }
        data.writeLong(state.offlineAt ?: -1L)
        data.flush()
    }
}