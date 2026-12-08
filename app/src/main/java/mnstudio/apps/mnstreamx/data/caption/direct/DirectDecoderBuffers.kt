package mnstudio.apps.mnstreamx.data.caption.direct

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxTensorLike
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import mnstudio.apps.mnstreamx.data.caption.MarianGreedySelection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** One MT worker owns these fixed-shape buffers. Close only after all of its Results.
 * ORT Results do not own pinned outputs. Earlier logits are intentionally overwritten;
 * encoder/decoder cache tensors remain independent, ordinary Result-owned outputs. */
internal class DirectDecoderBuffers(env: OrtEnvironment, private val vocabulary: Int) : AutoCloseable {
    data class Step(val result: OrtSession.Result, val choice: MarianGreedySelection.Choice)
    private val tokenData = ByteBuffer.allocateDirect(java.lang.Long.BYTES)
        .order(ByteOrder.nativeOrder()).asLongBuffer()
    private val scoreData = ByteBuffer.allocateDirect(checkedBytes(vocabulary))
        .order(ByteOrder.nativeOrder()).asFloatBuffer()
    private val scoreReader = scoreData.asReadOnlyBuffer()
    private val scores = FloatBuffer.allocate(vocabulary)
    private val busy = AtomicBoolean()
    private var closed = false
    private var token: OnnxTensor? = null
    private var logits: OnnxTensor? = null
    private var previousSession: OrtSession? = null
    private var requested = emptySet<String>()
    init {
        try {
            token = OnnxTensor.createTensor(env, tokenData, longArrayOf(1, 1))
            logits = OnnxTensor.createTensor(env, scoreData, longArrayOf(1, 1, vocabulary.toLong()))
            check(!checkNotNull(token).ownsBuffer() && !checkNotNull(logits).ownsBuffer()) {
                "decoder-buffer-copy-refused"
            }
        } catch (e: Throwable) {
            try { close() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
            throw e
        }
    }
    fun run(session: OrtSession, inputs: Map<String, OnnxTensorLike>, inputId: Long,
        pad: Long, start: Long, history: List<Long>): Step {
        check(busy.compareAndSet(false, true)) { "decoder-buffer-in-use" }
        try {
            check(!closed) { "decoder-buffer-closed" }
            require("input_ids" !in inputs)
            require(inputId in 0 until vocabulary.toLong())
            tokenData.put(0, inputId)
            val feed = HashMap(inputs)
            feed["input_ids"] = checkNotNull(token)
            if (feed.keys != session.inputNames) throw DirectEngineFailure(DirectEngineFault.INPUT_SCHEMA)
            if (previousSession !== session) {
                if ("logits" !in session.outputNames) throw DirectEngineFailure(DirectEngineFault.OUTPUT_MISSING)
                requested = session.outputNames.filterTo(linkedSetOf()) { it != "logits" }
                previousSession = session
            }
            val output = checkNotNull(logits)
            val result = session.run(feed, requested, mapOf("logits" to output))
            try {
                check(result.get("logits").orElse(null) === output) { "decoder-pinned-output-mismatch" }
                // Bulk-copy into the same heap scratch each step. getFloatBuffer() would
                // allocate and copy a fresh vocabulary-sized heap buffer on every token.
                scoreReader.position(0)
                scoreReader.get(scores.array())
                return Step(result, MarianGreedySelection.choose(scores, vocabulary, pad, start, history))
            } catch (e: Throwable) {
                try { result.close() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }
                throw e
            }
        } finally { busy.set(false) }
    }
    override fun close() {
        check(busy.compareAndSet(false, true)) { "decoder-buffer-in-use" }
        try {
            if (closed) return
            closed = true
            previousSession = null; requested = emptySet()
            try { logits?.close() } finally { token?.close() }
            logits = null; token = null
        } finally { busy.set(false) }
    }
    companion object {
        const val POLICY = "reused-token-pinned-logits-v1"
        private fun checkedBytes(vocabulary: Int): Int {
            require(vocabulary in 1000..100000)
            return vocabulary * java.lang.Float.BYTES
        }
    }
}