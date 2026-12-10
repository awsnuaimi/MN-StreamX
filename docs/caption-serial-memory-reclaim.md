# Reclaim unused native allocator pages before serial MT phase admission

## Device evidence

The v1.1.388.1 playback report identifies the existing serial Polish-to-Arabic
route. It closed and trimmed Vosk (native heap dropped from about 139–143 MiB
to 3–7 MiB) but later refused text work with 272–277 MiB free against a 288 MiB
phase requirement. It resumed after cleanup at 370 MiB, reloaded Vosk and failed
again. The session ended LOW_MEMORY after about 92 seconds, with no ready cues.
The final reported input counters show 16 of 18 received audio seconds discarded
while closing; they are not a cumulative coverage measurement of all retries. The free RAM
shown at report creation (567 MiB) is a later snapshot, not RAM at refusal.

The previous fixture audit confirmed equal MT terminal results for its three
inputs across 18 replays. It did not qualify resident live playback or explain
this serial phase refusal. A 288 MiB serial requirement differs from the lab's
352 MiB maximum sampled PSS; they are different checks.

## Change

The serial engine already closes the encoder session before opening the first
decoder, and closes that decoder session before opening the cached decoder.
It keeps live result tensors under their existing owners. Unlike the other
ONNX translator, the direct serial path did not request native allocator
purging at those boundaries. A closed native allocation may remain cached in
the allocator; the report alone does not establish how many bytes are cached.

`DirectSerialMemoryGate` now permits one purge attempt after a failed admission
at an exact known boundary: initial admission, tokenizer admission, encoder
load, first-decoder load or cached-decoder load. It then reads a new real memory
sample and applies the same checks. This retry happens before opening that
graph, within the same engine call, preserving the already recognized text and
the existing live result owners. It does not rerun ASR to make that one attempt.

The hook is the existing `NativeWhisper.trimMemory()` implementation, which
requests Android allocator purging. It does not close active tensors, unmap
live buffers manually or force Java GC. The direct serial engine is synchronous;
no background inference is running at these callbacks. Ordinary encode/token
callbacks, unknown stage names and zero-reserve checks never invoke the hook.
An Android low-memory signal or missing RSS refuses admission without purging.

The admission budgets remain 256+96 MiB initially, 144+96 MiB for the encoder,
192+96 MiB for decoders and the existing per-token reserve. A larger Android
threshold still replaces the 96 MiB reserve. Free RAM must strictly exceed the
requirement, current RSS must stay at or below 384 MiB, and Android low-memory
must be false. The coroutine/cancellation and 12-second deadline checks run
before reads, before purging and after purging/remeasurement. Trim success alone
never authorizes loading; a worse post-trim sample can still refuse it.

After the complete engine/codec/result/session scope unwinds, a final best-effort
purge releases unused allocator pages on success or failure. Cleanup cannot hide
the primary inference exception. If the hook is unavailable or RAM remains
insufficient, the existing memory failure and bounded recovery behavior remain.
RSS-only refusals now omit the free-RAM recovery budget: a healthy free-RAM
sample cannot certify recovery from an RSS cap, matching the existing recovery
policy's handling of resident RSS/PSS refusals.

## Diagnostics and limits

`DIRECT_RECLAIM_PHASE` records a fixed phase label, whether the purge call
completed, and the wall time of the guard operation (reads plus purge, not
purge-only time). `DIRECT_RECLAIM_FREE` and `DIRECT_RECLAIM_RSS` retain measured
before/after MiB values. Changes can include concurrent system activity; they
are not an allocator-freed-byte measurement. `DIRECT_MEMORY_PHASE` identifies
the refused phase, reserve and fixed reason (FREE/RSS/SYSTEM/INVALID). Existing
DIRECT_MEMORY and UI memory diagnostics remain. No text, URLs, source paths or
identifiers are added. Records retain the journal's existing bounds.

This changes the normal serial live translator, not the lab or resident trial.
Models, weights, graph math, thread counts, input/output token limits, rejection
filters, caption audio queues, player buffering/reconnection and the live gate
are unchanged. Genuine memory shortage can still stop captions. Quality,
coverage and speed improvements are not established by JVM policy tests.

After CI succeeds, install the update and try ordinary Polish-to-Arabic captions
with the same video. Keep button 6 disabled; do not rerun lab 10/11 for this
patch. Share the normal diagnostics after about two minutes, or immediately
after another pause. Look for DIRECT_RECLAIM_* and DIRECT_MEMORY_PHASE rows,
and DIRECT_TOTAL ready counts. The on-device purge effect needs that test.
