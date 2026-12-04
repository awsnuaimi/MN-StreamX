# Shared resident caption engine — experimental Android nucleus

The existing live pipeline spends more time processing audio than the audio lasts. In the 1.1.344.1 report, 1,242 seconds of timed audio required 2,880.194 seconds of processing (RTF 2.319). A newer queue cannot recover that missing throughput. Continuous recognition and lower translation residency are prerequisites for testing actual overlap.

## What the code changes

The pinned PL→AR graphs contain 233,769,288 bytes of large initializer data, but only 111,123,364 unique bytes when dtype, dimensions and SHA-256 are included in identity. The compiler stores every trained value unchanged in one 111,149,056-byte, 16KiB-aligned file. All operators, the full 65,001-token vocabulary and decoding policy are retained.

One mapping owns the immutable data. The same zero-copy `OnnxTensor` initializer is attached to each graph that uses it. Three sessions remain open. Before a graph runs, native `madvise(MADV_DONTNEED)` discards only complete file pages belonging to weights that graph does not use; parking discards all inactive weight pages. Page faults reload those original bytes on demand. This trades bounded I/O for residency without repeated graph construction.

The compact vocabulary uses primitive offsets and an open-addressed index over UTF-8 bytes. It preserves global Marian IDs; target SentencePiece IDs cannot substitute for them. The original source and target SentencePiece processors remain in use.

`RootSpeechStream` preserves recognizer context across contiguous PCM windows. It emits native endpoint results, flushes only at true end of input, and resets after a timestamp discontinuity. It discards unfinished speech across missing PCM instead of joining disconnected audio. An acoustic endpoint does not guarantee a grammatically complete sentence.

The synthetic Android experiment keeps Vosk and the new MT runtime resident together and uses two workers with a bounded queue of two utterances. Native owners close only after the translation worker has joined. `work_interval_overlap_ms` measures overlapping wall-time intervals; it does not prove simultaneous kernel execution or real-time playback.

## Evidence available before TV testing

Linux CPU, ORT 1.23.2, three interleaved fresh processes per mode, fixed order seed 917, 12 identical Polish text controls per process:

| Median | Existing serial | Resident | Resident with page eviction |
| --- | ---: | ---: | ---: |
| Initialization + translation | 1733.19 ms | 1145.88 ms | 1199.98 ms |
| Translation after initialization | 1620.36 ms | 790.00 ms | 809.01 ms |
| Peak sampled RSS | 203.19 MiB | 174.79 MiB | 152.82 MiB |

All translated strings matched across all nine runs. These are small host experiments, exclude Vosk/playback and do not predict Android TV timing. The paged engine has a higher one-time initialization cost; its sessions can then serve multiple jobs.

Actual Kotlin integration, using the original pinned model and the real Linux ORT Java/JNI runtime:

- All 65,001 vocabulary IDs and pieces matched the original JSON.
- 39 encoder/decoder/cache output tensors matched byte for byte.
- 100 unique shared weight tensors were created without ORT-owned buffer copies.
- The streaming on-device compiler produced and validated a 111,149,056-byte shared store.
- 48 targeted JVM tests passed, including 15 new tests.
- Six real-ORT Python sharing, integrity and lifetime tests passed.
- All 47 existing host tooling tests passed after installing CMake and Ninja in the test environment.
- New Kotlin files compiled with Kotlin 1.9.24 against Android API 34, Vosk 0.3.47 and the actual ORT Android 1.23.2 API. Isolated compilation substituted only the existing share helper, Polish-model catalog constants and the Keep annotation; it did not compile the whole Compose/Hilt application.
- The new JNI paging source compiled on Linux with `-Wall -Wextra -Werror` and ran in the real Kotlin integration.

A full Android Gradle build, Android NDK link and ARMv7 execution have not been performed here.

## Run on the TV

Build the supplied sources using the existing Build APK workflow. The existing pinned direct PL→AR bundle and Polish Vosk model must already be installed. No replacement model download is needed.

Stop playback and generated captions. Open Settings → Captions → **Neuen Untertitelkern testen** (Arabic: اختبار محرك الترجمة الجديد). Use the four numbered actions in order. **Close this test page and reopen it between actions**; each action runs in a fresh isolated process.

1. Prepare the shared store. It needs approximately 106MiB permanent storage and temporary working space; admission requires 384MiB free storage. Hash checks and compilation can take time.
2. Run the serial text control. Share its report, then close the page.
3. Run the resident text control. It automatically compares all 12 results with the saved serial control. Share its report, then close the page.
4. Run continuous synthetic speech plus translation. This is admitted only after exact text parity passes. Share its report.

The process retains a 384MiB experimental RSS/HWM cap, system-memory checks, periodic sampling and a watchdog. This cap is an application precaution, distinct from Android's 192MiB Java heap limit. Projected admission and polling are safeguards, not proof that a native allocation can never transiently exceed a limit.

The activity has its own process and task. Closing a running test terminates that test process; an independent marker preserves cancellation/deadline information without waiting for a native worker lock. Model-tree locking prevents import/deletion while native resources use the files. Derived files live outside the immutable original model directory.

Reports contain fixed/synthetic text and measurements, without live audio, credentials or channel identifiers. The synthetic stream runs as fast as possible; queue drops in that stress test do not directly measure drops during real-time playback.

## What remains unproven

This nucleus is exposed as an independent experiment. The default live caption route still uses the established engine. ARMv7 parity, co-resident memory, sustained real-time factor and video/caption synchronization need TV results before live activation.

Lossless storage preserves the trained model's semantic errors too. The Polish “today it will rain” control has produced Arabic “it will rain tonight” from clean text, independently of Vosk. Better context can address one source of errors; a storage/runtime change cannot repair a learned mistranslation. The screenshots without synchronized audio do not establish which stage produced each semantic error.

## Reproduce the host checks

Use Python 3.11+ with `onnx==1.17.0`, `onnxruntime==1.23.2`, `numpy==1.26.4`, `sentencepiece==0.2.0`. Models are not included in the patch.

```bash
python -m unittest discover -s tools/direct_translation/root_engine -p 'test_*.py' -v
python tools/direct_translation/root_engine/audit.py --source /path/to/verified-model --derived /path/to/new-shared-store --report /path/to/root-audit.json --trials 3
```

The audit uses separate subprocesses, verifies identical outputs and refuses silent initializer copies. `verify_jvm.kt` is the integration entry point for compiling alongside the actual Kotlin sources and the matching Java dependencies; it requires the JNI paging bridge built for the host. Normal app JVM tests are under `app/src/test/.../data/caption/root`.