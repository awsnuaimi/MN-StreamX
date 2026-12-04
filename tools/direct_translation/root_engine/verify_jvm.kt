package mnstudio.apps.mnstreamx.data.caption.root

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OnnxTensorLike
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import com.google.gson.stream.JsonReader
import kotlinx.coroutines.runBlocking
import mnstudio.apps.mnstreamx.data.caption.MappedCaptionSession
import mnstudio.apps.mnstreamx.data.caption.MarianModelConfig
import java.io.File
import java.nio.LongBuffer

/** Host integration entry point; compile with the actual app sources, Gson and ORT 1.23.2. */
fun main(args: Array<String>) = runBlocking {
    require(args.size == 2)
    val source = File(args[0]); val derived = File(args[1])
    val manifest = RootWeightStore.prepare(source, derived) { println(it) }
    var pieces = 0
    CompactCaptionVocabulary(derived.resolve("vocab.bin"), 65001).use { vocabulary ->
        source.resolve("vocab.json").reader(Charsets.UTF_8).use { reader -> JsonReader(reader).use { json ->
            json.beginObject()
            while (json.hasNext()) {
                val text = json.nextName(); val id = json.nextInt()
                check(vocabulary.id(text) == id && vocabulary.piece(id) == text); pieces++
            }
            json.endObject()
        } }
    }
    val env = OrtEnvironment.getEnvironment(); val config = MarianModelConfig.read(source)
    fun tensor(ids: LongArray) = OnnxTensor.createTensor(env, LongBuffer.wrap(ids), longArrayOf(1, ids.size.toLong()))
    var compared = 0
    RootResidentRuntime(derived, {}).use { runtime ->
        fun pair(name: String, feed: Map<String, OnnxTensorLike>): OrtSession.Result {
            MappedCaptionSession.open(env, source.resolve(name)).use { baseline ->
                val expected = baseline.session.run(feed)
                try {
                    runtime.acquire(name).use { lease -> lease.session.run(feed).use { actual ->
                        check(expected.size() == actual.size())
                        for (output in expected) {
                            val tensor = output.value as OnnxTensor
                            val other = actual.get(output.key).get() as OnnxTensor
                            check(tensor.info.shape.contentEquals(other.info.shape))
                            check(tensor.byteBuffer == other.byteBuffer) { "Tensor differs: $name:${output.key}" }
                            compared++
                        }
                    } }
                    return expected
                } catch (e: Throwable) { expected.close(); throw e }
            }
        }
        tensor(longArrayOf(65000, 25, 16, 492, 0)).use { ids ->
            tensor(LongArray(5) { 1 }).use { mask ->
                pair("encoder_model.onnx", mapOf("input_ids" to ids, "attention_mask" to mask)).use { encoded ->
                    tensor(longArrayOf(config.start)).use { token ->
                        pair("decoder_model.onnx", mapOf("input_ids" to token, "encoder_attention_mask" to mask,
                            "encoder_hidden_states" to encoded.get("last_hidden_state").get() as OnnxTensor)).use { first ->
                            val feed = hashMapOf<String, OnnxTensorLike>("input_ids" to token, "encoder_attention_mask" to mask)
                            runtime.acquire("decoder_with_past_model.onnx").use { lease ->
                                for (name in lease.session.inputNames.filter { it.startsWith("past_key_values.") })
                                    feed[name] = first.get(name.replaceFirst("past_key_values.", "present.")).get() as OnnxTensor
                            }
                            pair("decoder_with_past_model.onnx", feed).close()
                        }
                    }
                }
            }
        }
        runtime.park()
    }
    println("PASS: $pieces vocabulary IDs; $compared bit-identical output tensors; ${manifest.weights.size} shared weights; ${manifest.weights_bytes} store bytes")
}