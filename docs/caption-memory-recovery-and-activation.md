# Caption memory recovery and resident activation

Source: successful build 371, commit `be6c280c0f2156d30630318fd3ea989036f2f9fa`.

## Evidence and scope

The report from the Android 30 / 1336 MiB device shows repeated direct text admission refusals:
338, 329 and 333 MiB available against a 352 MiB phase budget. RSS at those checks was
41–51 MiB. Android's low-memory flag was false. These are controlled admission refusals,
not evidence of an allocation crash or a memory leak. The free RAM in the report header
was sampled later and cannot replace the admission measurements.

Each refusal was followed by a pause/resume and another Vosk load. The client previously
used only `POLISH_VOSK_COLD` to judge recovery, although text translation had refused a
larger budget. Passing the speech check could therefore restart the same failing work.

The report also contains `RESIDENT_LAST | state=NOT_RECORDED`. This does not establish
whether activation was refused, an attempt was cancelled, or a receipt could not be read.
It does not confirm the previously suggested resident-to-serial fallback explanation.

## Recovery change

`CaptionMemoryRecovery` retains the refused phase's required free-RAM budget and also
checks current cold-speech admission. Both must pass for two consecutive samples,
three seconds apart. The maximum wait remains ten samples / thirty seconds. The
number of bounded memory restarts remains two. A missing available-RAM measurement or
an active Android low-memory signal cannot be treated as recovery.

Resume diagnostics now use the successful current sample instead of repeating the old
refusal's available-RAM value. On timeout, the report retains the larger applicable
budget and its stage.

A guard refusal without a free-RAM budget, such as a resident RSS/PSS refusal, is returned
without an automatic cold-speech-only restart. A free-RAM check cannot establish that an
independent RSS/PSS limit has recovered. This also prevents that refusal from silently
consuming a one-shot resident activation and automatically retrying the serial route.

No admission budgets, RSS/PSS limits, playback reserves, model weights, PCM settings,
translation deadlines, or live-TV recovery behavior are relaxed by this patch. It does
not make a memory-limited device capable of meeting the original translation budget.

## Activation evidence

Button 6 now records its outcome separately from a worker attempt. A refusal names the
missing or invalid comparison/control, lost input, rejected translations, insufficient
speed, exceeded memory limit, missing shared store, or a write failure. The lab displays
a fixed German explanation. Successful activation and consumption remain distinct.

The diagnostic export adds:

```text
RESIDENT_ACTIVATION | state=REFUSED,reason=BUDGETED_CONTROL_MISSING
RESIDENT_ACTIVATION_BUILD | version_code=...
RESIDENT_ACTIVATION_AT | at=...
```

These are only categories, a build number and a timestamp. They contain no dialogue,
URLs, accounts, exception messages or device identifiers. A saved activation is not a
claim that a worker is still running. The independent last-worker receipt remains intact.
Old installations without an activation receipt remain readable.

The validation conditions for button 6 are unchanged. Controls must succeed on the
same device; a successful control from another television does not activate this one.
A refused reactivation clears an earlier pending flag. Receipt writes are atomic; if
the success receipt cannot be saved, enabling fails instead of displaying success.

## Validation and practical test

The targeted build compiles real caption runtime sources, the client, the service, the
lab activity and the diagnostic collector. Generated BuildConfig constants and the
unchanged Hilt qualifier declaration are supplied as build-time fixtures. Production
and JVM test sources compile in separate modules using Kotlin 1.9.24, JVM target 17,
friend paths and warnings as errors. No native model inference is performed by these
checks. Verification receipts accompanying the delivery identify executed test scopes.
They do not represent a complete APK, lint or native build.

After applying all delivered files and building, try button 6 once. If refused, share
the new activation lines; the rejection reason is now available without starting a
worker. If enabled, close the lab and start Polish-to-Arabic captions once. If the test
stops, share the ordinary report immediately. If it continues, test a dialogue channel
for five to ten minutes. Do not copy the ZIP's validation logs into the application.