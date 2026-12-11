package mnstudio.apps.mnstreamx.data.caption.root

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import mnstudio.apps.mnstreamx.data.caption.CaptionGraphSession
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** One shared mapping, one owner per initializer, three persistent sessions; one MT worker. */
internal class RootResidentRuntime(folder: File, private val checkpoint: (String) -> Unit,
    private val evict: (ByteBuffer, Long, Long) -> Int = SharedWeightsPaging()::evict,
    intraOpThreads: Int = 1, verifyCheck: () -> Unit = {}) : AutoCloseable {
    private val manifest = RootWeightStore.validate(folder, verifyCheck)
    private val lock = ReentrantLock()
    private var mapping: ByteBuffer? = null
    private val weights = mutableListOf<OnnxTensor>()
    private val options = mutableListOf<OrtSession.SessionOptions>()
    private val sessions = linkedMapOf<String, OrtSession>()
    private var closed = false
    private var leased = false
    val sharedBytes get() = manifest.weights_bytes
    val sharedTensors get() = weights.size
    init {
        require(intraOpThreads in 1..3) { "unsupported-thread-count" }
        require(ByteOrder.nativeOrder() == ByteOrder.LITTLE_ENDIAN)
        try {
            mapping = RandomAccessFile(folder.resolve("shared.bin"), "r").use {
                it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()).order(ByteOrder.nativeOrder())
            }
            val env = OrtEnvironment.getEnvironment()
            for (w in manifest.weights) {
                val view = checkNotNull(mapping).duplicate().order(ByteOrder.nativeOrder())
                view.position(w.offset.toInt()); view.limit((w.offset + w.bytes).toInt())
                val slice = view.slice().order(ByteOrder.nativeOrder()); val shape = w.shape.toLongArray()
                val tensor = when (w.dtype) {
                    1 -> OnnxTensor.createTensor(env, slice.asFloatBuffer(), shape)
                    2 -> OnnxTensor.createTensor(env, slice, shape, OnnxJavaType.UINT8)
                    else -> error("unsupported-weight-type")
                }
                weights += tensor
                check(!tensor.ownsBuffer() && tensor.bufferRef.isPresent) { "initializer-copy-refused" }
            }
            for (g in manifest.graphs) {
                checkpoint("resident-open:${g.name}")
                val option = OrtSession.SessionOptions().also(options::add)
                option.setIntraOpNumThreads(intraOpThreads); option.setInterOpNumThreads(1)
                option.setCPUArenaAllocator(false); option.setMemoryPatternOptimization(false)
                option.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
                option.addConfigEntry("session.disable_prepacking", "1")
                option.addConfigEntry("session.intra_op.allow_spinning", "0")
                option.addConfigEntry("session.inter_op.allow_spinning", "0")
                for (binding in g.bindings) option.addInitializer(binding.name, weights[binding.weight_id])
                sessions[g.name] = env.createSession(folder.resolve(g.name).absolutePath, option)
                pages(null)
                checkpoint("resident-loaded:${g.name}")
            }
        } catch (e: Throwable) { try { close() } catch (cleanup: Throwable) { e.addSuppressed(cleanup) }; throw e }
    }
    private fun pages(active: String?) {
        for (w in manifest.weights) if (active == null || active !in w.graphs) {
            check(evict(checkNotNull(mapping), w.offset, w.bytes) == 0) { "page-eviction-unavailable" }
        }
    }
    fun acquire(name: String): CaptionGraphSession {
        lock.lock()
        try {
            check(!closed && !leased && name in sessions) { "invalid-resident-lease" }
            pages(name); checkpoint("resident-stage:$name"); leased = true
            return object : CaptionGraphSession {
                override val session = sessions.getValue(name)
                private var released = false
                override fun close() {
                    if (released) return
                    check(lock.isHeldByCurrentThread) { "wrong-lease-owner" }
                    released = true; leased = false; lock.unlock()
                }
            }
        } catch (e: Throwable) { lock.unlock(); throw e }
    }
    fun park() = lock.withLock { check(!closed && !leased); pages(null) }
    override fun close(): Unit = lock.withLock {
        if (closed) return@withLock
        check(!leased) { "inference-still-active" }; closed = true
        var failure: Throwable? = null
        fun release(owner: AutoCloseable) {
            try { owner.close() } catch (e: Throwable) { if (failure == null) failure = e else failure!!.addSuppressed(e) }
        }
        sessions.values.toList().asReversed().forEach(::release); sessions.clear()
        options.asReversed().forEach(::release); options.clear()
        weights.asReversed().forEach(::release); weights.clear()
        mapping = null // No unsafe manual unmap while ORT may still own a Java buffer view.
        failure?.let { throw it }
    }
}
