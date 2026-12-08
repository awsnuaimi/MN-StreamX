package mnstudio.apps.mnstreamx.data.caption.direct

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import mnstudio.apps.mnstreamx.data.caption.MarianGreedySelection
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.LongBuffer
import java.util.Base64

/** Real JNI tests, in androidTest so local Gradle unit tests do not load Android JNI.
 * Also executable against the pinned desktop ORT binary for ownership/API verification. */
class DirectDecoderBuffersDeviceTest {
    @get:Rule val temporary = TemporaryFolder()
    private val env get() = OrtEnvironment.getEnvironment()
    private fun <T> session(model: String = VALID, work: (OrtSession) -> T): T {
        val file = temporary.newFile()
        file.writeBytes(Base64.getDecoder().decode(model))
        return OrtSession.SessionOptions().use { options ->
            options.setIntraOpNumThreads(1); options.setInterOpNumThreads(1)
            options.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.NO_OPT)
            env.createSession(file.absolutePath, options).use(work)
        }
    }
    private fun choose(session: OrtSession, id: Long, history: List<Long>): MarianGreedySelection.Choice =
        OnnxTensor.createTensor(env, LongBuffer.wrap(longArrayOf(id)), longArrayOf(1, 1)).use { input ->
            session.run(mapOf("input_ids" to input)).use { result ->
                MarianGreedySelection.choose((result.get("logits").get() as OnnxTensor).floatBuffer,
                    1000, 0, 999, history)
            }
        }

    @Test fun nativeTokensAndRepetitionDecisionsMatchOrdinaryOutputs() = session { session ->
        DirectDecoderBuffers(env, 1000).use { buffers ->
            for (history in listOf(emptyList(), listOf(1L, 2L, 1L, 2L), listOf(42L, 42L, 42L))) {
                for (id in listOf(1L, 2L, 42L, 998L)) {
                    val expected = choose(session, id, history)
                    val step = buffers.run(session, emptyMap(), id, 0, 999, history)
                    step.result.use {
                        assertEquals(expected, step.choice)
                        assertEquals(2, it.size())
                        assertEquals(id + 1, (it.get("cache").get() as OnnxTensor).longBuffer.get(0))
                    }
                }
            }
        }
    }
    @Test fun resultClosureDoesNotOwnPinnedLogitsAndLaterRunsReuseTheTensor() = session { session ->
        DirectDecoderBuffers(env, 1000).use { buffers ->
            val first = buffers.run(session, emptyMap(), 11, 0, 999, emptyList())
            val logits = first.result.get("logits").get() as OnnxTensor
            assertFalse(first.result.isResultOwner(0))
            assertTrue(first.result.isResultOwner(1))
            first.result.close()
            assertFalse(logits.isClosed)
            val second = buffers.run(session, emptyMap(), 99, 0, 999, emptyList())
            second.result.use { assertSame(logits, it.get("logits").get()); assertEquals(99L, second.choice.token) }
        }
    }
    @Test fun earlierCacheRemainsIndependentWhilePinnedLogitsAreOverwritten() = session { session ->
        DirectDecoderBuffers(env, 1000).use { buffers ->
            val first = buffers.run(session, emptyMap(), 11, 0, 999, emptyList())
            first.result.use { firstResult ->
                val oldCache = firstResult.get("cache").get() as OnnxTensor
                val second = buffers.run(session, emptyMap(), 99, 0, 999, emptyList())
                second.result.use { assertEquals(100L, (it.get("cache").get() as OnnxTensor).longBuffer.get(0)) }
                assertEquals(12L, oldCache.longBuffer.get(0))
            }
        }
    }
    @Test fun invalidScoresAreRejectedAndAFollowingRunOverwritesAllScratch() = session(INVALID) { bad ->
        session { good ->
            DirectDecoderBuffers(env, 1000).use { buffers ->
                assertThrows(IllegalArgumentException::class.java) { buffers.run(bad, emptyMap(), 7, 0, 999, emptyList()) }
                val result = buffers.run(good, emptyMap(), 33, 0, 999, emptyList())
                result.result.use { assertEquals(33L, result.choice.token) }
            }
        }
    }
    @Test fun wrongInputSchemaDoesNotLeaveTheOwnerBusy() = session { session ->
        DirectDecoderBuffers(env, 1000).use { buffers ->
            assertThrows(IllegalArgumentException::class.java) { buffers.run(session, emptyMap(), 1000, 0, 999, emptyList()) }
            val result = buffers.run(session, emptyMap(), 12, 0, 999, emptyList())
            result.result.use { assertEquals(12L, result.choice.token) }
        }
    }
    @Test fun absentLogitsAreAFatalSchemaFault() = session(MISSING) { session ->
        DirectDecoderBuffers(env, 1000).use { buffers ->
            val failure = assertThrows(DirectEngineFailure::class.java) { buffers.run(session, emptyMap(), 7, 0, 999, emptyList()) }
            assertEquals(DirectEngineFault.OUTPUT_MISSING, failure.fault)
        }
    }
    @Test fun closureIsIdempotentAndPreventsFurtherNativeRuns(): Unit = session { session ->
        val buffers = DirectDecoderBuffers(env, 1000)
        val first = buffers.run(session, emptyMap(), 12, 0, 999, emptyList())
        val logits = first.result.get("logits").get() as OnnxTensor
        first.result.close(); buffers.close(); buffers.close()
        assertTrue(logits.isClosed)
        assertThrows(IllegalStateException::class.java) { buffers.run(session, emptyMap(), 12, 0, 999, emptyList()) }
    }
    @Test fun vocabularyAllocationIsBounded() {
        assertThrows(IllegalArgumentException::class.java) { DirectDecoderBuffers(env, 999) }
        assertThrows(IllegalArgumentException::class.java) { DirectDecoderBuffers(env, 100001) }
    }
    @Test fun optionalProfilingPreservesNativeChoicesAndCountsOneRun() = session { session ->
        val profile = DirectWorkProfile()
        val expected = choose(session, 42, emptyList())
        DirectDecoderBuffers(env, 1000, profile).use { buffers ->
            val step = buffers.run(session, emptyMap(), 42, 0, 999, emptyList())
            step.result.use { assertEquals(expected, step.choice) }
        }
        val rows = profile.snapshot().associateBy { it.scope }
        for (scope in listOf(DirectWorkProfile.Scope.CACHED_DECODER_RUN,
            DirectWorkProfile.Scope.LOGITS_COPY, DirectWorkProfile.Scope.TOKEN_SELECT)) {
            assertEquals(1L, rows.getValue(scope).calls)
            assertEquals(0L, rows.getValue(scope).failures)
            assertEquals(1L, rows.getValue(scope).wallSamples)
        }
    }
    companion object {
        private const val VALID = "CAg6gwIKQAoJaW5wdXRfaWRzCgVkZXB0aAoGdmFsdWVzEgZsb2dpdHMiBk9uZUhvdCoUCgRheGlzGP///////////wGgAQIKHAoJaW5wdXRfaWRzCgNvbmUSBWNhY2hlIgNBZGQSF2RlY29kZXItYnVmZmVyLWNvbnRyYWN0Kg0QBzoC6AdCBWRlcHRoKhYIAhABIggAAODAAADgQEIGdmFsdWVzKgwIARAHOgEBQgNvbmVaGwoJaW5wdXRfaWRzEg4KDAgHEggKAggBCgIIAWIdCgZsb2dpdHMSEwoRCAESDQoCCAEKAggBCgMI6AdiFwoFY2FjaGUSDgoMCAcSCAoCCAEKAggBQgQKABAN"
        private const val MISSING = "CAg6gwIKQAoJaW5wdXRfaWRzCgVkZXB0aAoGdmFsdWVzEgZzY29yZXMiBk9uZUhvdCoUCgRheGlzGP///////////wGgAQIKHAoJaW5wdXRfaWRzCgNvbmUSBWNhY2hlIgNBZGQSF2RlY29kZXItYnVmZmVyLWNvbnRyYWN0Kg0QBzoC6AdCBWRlcHRoKhYIAhABIggAAODAAADgQEIGdmFsdWVzKgwIARAHOgEBQgNvbmVaGwoJaW5wdXRfaWRzEg4KDAgHEggKAggBCgIIAWIdCgZzY29yZXMSEwoRCAESDQoCCAEKAggBCgMI6AdiFwoFY2FjaGUSDgoMCAcSCAoCCAEKAggBQgQKABAN"
        private const val INVALID = "CAg6gwIKQAoJaW5wdXRfaWRzCgVkZXB0aAoGdmFsdWVzEgZsb2dpdHMiBk9uZUhvdCoUCgRheGlzGP///////////wGgAQIKHAoJaW5wdXRfaWRzCgNvbmUSBWNhY2hlIgNBZGQSF2RlY29kZXItYnVmZmVyLWNvbnRyYWN0Kg0QBzoC6AdCBWRlcHRoKhYIAhABIggAAMB/AADgQEIGdmFsdWVzKgwIARAHOgEBQgNvbmVaGwoJaW5wdXRfaWRzEg4KDAgHEggKAggBCgIIAWIdCgZsb2dpdHMSEwoRCAESDQoCCAEKAggBCgMI6AdiFwoFY2FjaGUSDgoMCAcSCAoCCAEKAggBQgQKABAN"
    }
}