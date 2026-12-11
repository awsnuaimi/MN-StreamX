package mnstudio.apps.mnstreamx.data.caption.root

import com.google.gson.Gson
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import mnstudio.apps.mnstreamx.data.caption.CaptionProto as P
import mnstudio.apps.mnstreamx.data.caption.OnnxExternalWeights
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabBundle
import mnstudio.apps.mnstreamx.data.caption.direct.DirectLabPolicy
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/** Lossless derivative of the verified model. Call only while holding the model-tree lock. */
internal object RootWeightStore {
    const val ALIGN = 16384L
    data class Weight(val id: Int, val dtype: Int, val shape: List<Long>, val offset: Long,
        val bytes: Long, val sha256: String, val graphs: MutableList<String>)
    data class Binding(val name: String, val weight_id: Int)
    data class Graph(val name: String, val source_sha256: String, val sha256: String,
        val bytes: Long, val bindings: List<Binding>)
    data class Manifest(val schema: Int = 1, val kind: String = "mnx-root-shared-weights",
        val numeric_transform: String = "none", val graphs: List<Graph>, val weights: List<Weight>,
        val weights_bytes: Long, val weights_sha256: String, val vocabulary_sha256: String)
    private val names get() = DirectLabPolicy.graphs.keys.toList()
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
    fun hash(file: File, checkActive: () -> Unit = {}): String =
        RandomAccessFile(file, "r").use { hash(it, 0, it.length(), checkActive) }
    private fun hash(file: RandomAccessFile, offset: Long, size: Long, checkActive: () -> Unit = {}): String {
        val digest = MessageDigest.getInstance("SHA-256"); file.seek(offset)
        transfer(file, size) { b, n -> checkActive(); digest.update(b, 0, n) }
        return hex(digest.digest())
    }
    private fun transfer(file: RandomAccessFile, size: Long, consume: (ByteArray, Int) -> Unit) {
        require(size >= 0)
        var left = size; val buffer = ByteArray(65536)
        while (left > 0) {
            check(!Thread.currentThread().isInterrupted) { "cancelled" }
            val n = file.read(buffer, 0, minOf(left, buffer.size.toLong()).toInt())
            check(n > 0); consume(buffer, n); left -= n
        }
    }
    private fun integer(bytes: ByteArray): Long {
        var n = 0L
        require(bytes.size in 1..10)
        bytes.forEachIndexed { index, b ->
            require(index != 9 || b.toInt() and 255 <= 1)
            n = n or ((b.toLong() and 127) shl (index * 7))
        }
        return n
    }
    private fun shape(fields: List<P.Field>): List<Long> = fields.filter { it.number == 1 }.flatMap { f ->
        if (f.wire == 0) listOf(integer(f.value)) else {
            require(f.wire == 2)
            val dimensions = mutableListOf<Long>(); var start = 0
            for (i in f.value.indices) if (f.value[i].toInt() and 128 == 0) {
                dimensions += integer(f.value.copyOfRange(start, i + 1)); start = i + 1
            }
            require(start == f.value.size); dimensions
        }
    }
    fun byteSize(dtype: Int, shape: List<Long>): Long {
        var size = when (dtype) { 1 -> 4L; 2 -> 1L; else -> error("unsupported-weight-type") }
        require(shape.size in 1..8)
        for (dim in shape) { require(dim in 1..1000000 && size <= Int.MAX_VALUE / dim); size *= dim }
        return size
    }
    suspend fun prepare(source: File, target: File, checkpoint: (String) -> Unit): Manifest {
        DirectLabBundle.verify(source)
        if (target.exists()) return validate(target)
        val parent = checkNotNull(target.parentFile)
        check(parent.isDirectory || parent.mkdirs())
        require(parent.usableSpace > 384 * DirectLabPolicy.MIB) { "insufficient-storage" }
        val staging = parent.resolve("${target.name}.incoming")
        check(!staging.exists() || staging.deleteRecursively()); check(staging.mkdir())
        try {
            val weights = mutableListOf<Weight>(); val graphs = mutableListOf<Graph>()
            val known = HashMap<String, Weight>()
            RandomAccessFile(staging.resolve("shared.bin"), "rw").use { store ->
                for (name in names) {
                    currentCoroutineContext().ensureActive(); checkpoint("prepare:$name")
                    val temporary = staging.resolve("single.onnx"); val data = staging.resolve("single.bin")
                    OnnxExternalWeights.export(source.resolve(name), temporary, data)
                    require(temporary.length() in 1..4_000_000)
                    val model = P.fields(temporary.readBytes()); val graph = model.single { it.number == 7 }
                    val bindings = mutableListOf<Binding>()
                    RandomAccessFile(data, "r").use { input ->
                        val rows = P.fields(graph.value).map { field ->
                            if (field.number != 5) field.bytes else {
                                val tensor = P.fields(field.value)
                                val ext = tensor.filter { it.number == 13 }.associate { entry ->
                                    val kv = P.fields(entry.value)
                                    P.text(kv, 1).single() to P.text(kv, 2).single()
                                }
                                if (ext.isEmpty()) field.bytes else {
                                    require(ext.keys == setOf("location", "offset", "length") && ext["location"] == data.name)
                                    val offset = ext.getValue("offset").toLong(); val length = ext.getValue("length").toLong()
                                    val dtype = integer(tensor.single { it.number == 2 }.value).toInt()
                                    val dims = shape(tensor)
                                    require(length == byteSize(dtype, dims) && length >= 65536 && offset >= 0 && offset <= input.length() - length)
                                    val sha = hash(input, offset, length); val key = "$dtype:$dims:$sha"
                                    val weight = known.getOrPut(key) {
                                        val position = ((store.length() + ALIGN - 1) / ALIGN) * ALIGN
                                        store.setLength(position); store.seek(position); input.seek(offset)
                                        transfer(input, length) { b, n -> store.write(b, 0, n) }
                                        Weight(weights.size, dtype, dims, position, length, sha, mutableListOf()).also(weights::add)
                                    }
                                    if (name !in weight.graphs) weight.graphs.add(name)
                                    bindings += Binding(P.text(tensor, 8).single(), weight.id)
                                    val replacement = tensor.filter { it.number != 13 && it.number != 14 }.map { it.bytes }.toMutableList()
                                    for ((keyName, value) in listOf("location" to "shared.bin", "offset" to weight.offset.toString(), "length" to length.toString()))
                                        replacement += P.message(13, P.string(1, keyName) + P.string(2, value))
                                    replacement += P.integer(14, 1)
                                    P.message(5, P.join(replacement))
                                }
                            }
                        }
                        staging.resolve(name).writeBytes(P.join(model.map { if (it === graph) P.message(7, P.join(rows)) else it.bytes }))
                    }
                    check(temporary.delete() && data.delete())
                    val output = staging.resolve(name)
                    graphs += Graph(name, DirectLabPolicy.graphs.getValue(name).sha256, hash(output), output.length(), bindings)
                }
                store.setLength((store.length() + ALIGN - 1) / ALIGN * ALIGN)
                store.fd.sync()
            }
            CompactCaptionVocabulary.build(source.resolve("vocab.json"), staging.resolve("vocab.bin"), 65001)
            val store = staging.resolve("shared.bin")
            val manifest = Manifest(graphs = graphs, weights = weights, weights_bytes = store.length(), weights_sha256 = hash(store), vocabulary_sha256 = hash(staging.resolve("vocab.bin")))
            staging.resolve("resident-manifest.json").writeText(Gson().toJson(manifest), Charsets.UTF_8)
            validate(staging); currentCoroutineContext().ensureActive()
            check(staging.renameTo(target)) { "cannot-publish-root-store" }
            return manifest
        } finally { if (staging.exists()) staging.deleteRecursively() }
    }
    fun validate(folder: File, checkActive: () -> Unit = {}): Manifest {
        checkActive()
        val file = folder.resolve("resident-manifest.json")
        require(file.length() in 1..256000)
        val m = file.reader(Charsets.UTF_8).use { Gson().fromJson(it, Manifest::class.java) }
        require(m.schema == 1 && m.kind == "mnx-root-shared-weights" && m.numeric_transform == "none")
        require(m.graphs.map { it.name } == names && m.weights.size in 1..512)
        val data = folder.resolve("shared.bin")
        require(m.weights_bytes in 1..200_000_000 && data.length() == m.weights_bytes && hash(data, checkActive) == m.weights_sha256)
        var end = 0L
        RandomAccessFile(data, "r").use { input ->
            m.weights.forEachIndexed { i, w ->
                require(w.id == i && w.offset % ALIGN == 0L && w.offset >= end && w.bytes == byteSize(w.dtype, w.shape))
                require(w.bytes >= 65536 && w.offset <= data.length() - w.bytes && w.graphs.isNotEmpty() && w.graphs.distinct().size == w.graphs.size && w.graphs.all { it in names })
                require(hash(input, w.offset, w.bytes, checkActive) == w.sha256)
                end = w.offset + w.bytes
            }
        }
        for (g in m.graphs) {
            require(g.source_sha256 == DirectLabPolicy.graphs.getValue(g.name).sha256)
            require(g.bytes in 1..4_000_000 && folder.resolve(g.name).length() == g.bytes && hash(folder.resolve(g.name), checkActive) == g.sha256)
            require(g.bindings.map { it.name }.distinct().size == g.bindings.size && g.bindings.isNotEmpty())
            require(g.bindings.all { it.weight_id in m.weights.indices && g.name in m.weights[it.weight_id].graphs })
        }
        for (w in m.weights) require(w.graphs.toSet() == m.graphs.filter { g -> g.bindings.any { it.weight_id == w.id } }.map { it.name }.toSet())
        require(hash(folder.resolve("vocab.bin"), checkActive) == m.vocabulary_sha256)
        return m
    }
}
