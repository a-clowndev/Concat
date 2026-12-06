# Android Speech & Speaker AI Clip P0–P5 — 2026-12-06

Integration branch, based on `7f4808e4`. All existing provider plans, source-relative
timestamps, local ASR cache, native editor and durable queue remain in use.

| Priority | Implementation |
|---|---|
| P0 | All 33 official universal whisper.cpp GGML model variants: Tiny, Base, Small, Medium, Large v1/v2/v3 and Large v3 Turbo, English-only where offered, original weights/Q5/Q8. Sizes, SHA-256 and immutable revisions pinned; heavyweight ASR is opt-in with heuristic available-RAM preflight for AI Clip. |
| P1 | Per uncached local AI Clip ASR run: elapsed time, real-time factor, sampled whole-app PSS and thermal state persisted in review. |
| P2 | Optional local, anonymous speaker diarization using Sherpa-ONNX 2.0.3; segmentation FP32 and ERes2Net embedding models downloaded and verified lazily (~46 MB). 180-second windows, exact 16 kHz PCM, conservative cross-window embedding matching; unidentified/overlapping speech is left unassigned. |
| P3 | Auto/general, Podcast, Interview, Talking head, Gaming, Tutorial, Educational and Custom focus. Auto is transcript-only; Podcast/Interview suggest offline speaker analysis, with an override. Settings are snapshotted per queue job. |
| P4 | Speaker-aware local and remote moment ranking, persisted IDs, optional speaker labels in native captions. No fabricated timestamps for prefixes: labeled captions use utterance-level timing rather than word animation. Labels are anonymous, not names. |
| P5 | Existing visual active-speaker Fancam is augmented using repeated strong mouth-motion/audio correlation for matching a source-local speaker ID to a visible shot-local face track; scene cuts reset association. Without evidence, falls back to existing visual/audio tracking. |

## Evidence before push

- Compared all 33 model IDs, exact sizes, language flags and SHA-256 values with
  the official [whisper.cpp model repository](https://huggingface.co/ggerganov/whisper.cpp).
- Local JVM checks: provider protocols (30), rate gate (6), Live transport (8),
  moment finder (16), speaker pipeline (4), source ranges (4), speech selection
  (19), Fancam (13 scenarios), decorations (28), transcript cache (7), review
  and queue persistence. Android diarization wrapper typechecked against the
  actual upstream Sherpa AAR; ARM64/x86_64 LOAD alignment checked (16 KiB).
- Real Linux CPU inference using verified model files and the official 11 s
  English JFK example, normalized reference text:

| Model | Load (s) | Inference (s) | RTF | Process peak RSS (MiB) | Sample WER |
|---|---:|---:|---:|---:|---:|
| base-q5_1 | 0.301 | 0.966 | 0.088 | 184 | 0% |
| small-q5_1 | 0.408 | 3.688 | 0.335 | 377 | 0% |
| large-v3-turbo-q5_0 | 0.316 | 19.108 | 1.737 | 756 | 0% |

  These describe one host and one short utterance; not Android measurements,
  Indonesian accuracy, or a universal model ranking. The Android review exposes
  real-device metrics; an existing local transcript cache bypasses measurement.
- Real Sherpa Linux inference on upstream 56.86 s `0-four-speakers-zh.wav`
  found four clusters with FP32 segmentation (~6.81 s); INT8 produced five
  (~6.68 s), so FP32 was chosen. Cluster count alone does not measure diarization
  error or accuracy of Indonesian or overlapping speech.

## Acceptance still required

CI smoke API 35 is extended to run the actual local speaker engine and persist
ASR measurements while processing the existing Indonesian speech fixture, before
allowing integration release. The synthesized fixture proves execution, not
speaker recognition accuracy. Full Android/Rust build and JNI runtime are not
available in the local verification environment; wait for CI before claiming
APK acceptance. Test multiple real Indonesian speakers across 180 s boundaries,
overlap, offscreen speakers, scene cuts, silence, interrupted downloads/ranking,
and 9:16 rendering on a physical ARM64 device. Benchmark the same uncached
source with Base Q5, Small Q5, Medium Q5 and Turbo Q5; do not assume larger means
faster or always more accurate. Speaker label captions intentionally trade
word-level effects for correct label timing. Source-local anonymous speaker IDs
are estimates; no voiceprint persists. The optional runtime increases APK size
(the ARM64 native library is ~24 MB uncompressed); model weights are downloaded
only when enabled.

### API 35 JNI regression (build #30)

Both APK builds and API 30 smoke succeeded. API 35 failed during the real
diarization gate with SIGABRT: Sherpa 2.0.3 calls GetMethodID for
`invoke(IIJ)Ljava/lang/Integer;`, but the Kotlin 2.1 invokedynamic lambda
in the app's dex implemented only erased Function3. The full crash artifact
confirmed this exact missing method; it was not a Whisper, model-download,
GPU, or export failure.

A concrete `SpeakerProgressCallback` function class now exposes the required
primitive-argument, boxed-return overload, verifies its ABI before entering JNI,
and preserves progress and cooperative cancellation. Kotlin 2.1.0 with
`-Xlambdas=indy -jvm-target 17` reproduced the missing method in the old
lambda and resolved it with the new class. The focused CI regression checks
the exact signature, progress, and cancellation, and the real API 35 speaker
inference/review persistence gate remains mandatory. APK release acceptance
still requires the new emulator run.
