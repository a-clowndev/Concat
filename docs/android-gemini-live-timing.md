# Gemini Live file-transcription timing repair

Baseline: `6a05384`, user observed on the first 0–540 s session:
`Gemini Live tidak mengirim startOffset/endOffset`.

Google's [Live API response reference](https://aistudio.google.com/api-reference/live#BidiGenerateContentTranscription)
defines both offset fields as optional. The [Live Transcription guide](https://aistudio.google.com/docs/live-api/live-transcribe)
documents finalized VERBATIM input transcriptions, manual VAD, a ten-minute session
limit, and no word-level timestamps. A missing offset is not proof of bad credentials
or a broken connection; timestamp interpolation across an entire nine-minute file
would give unreliable editorial cut points.

The adapter explicitly delimits sample-exact, at most 12-second audio activities
inside the existing at most nine-minute WebSocket connection. It chooses a nearby
quiet boundary when possible, streams 100 ms PCM16 frames, and waits for the
authoritative final input transcription after activityEnd before starting another.
Generic turnComplete/generationComplete messages do not constitute a final transcript.
When both native offsets have an unambiguous valid mapping, retain them; otherwise
if offsets are absent or their coordinate system is ambiguous, use the activity's
actual source bounds as **estimated segment timing**. Do not invent word timestamps.
Digital silence whose sent PCM16 would be entirely zero is not transmitted, without
compressing source offsets. A nonzero activity that never receives a final still
fails safely, rather than assuming it was silent.

Session time is budgeted below ten minutes, including finalization overhead; if a
further full activity cannot finish in the budget, commit the confirmed source
prefix and open a new session at the exact remaining sample. Request reservations
remain conservative and are applied once per actual session; earlier valid
checkpoints remain usable, including after quota pause. Invalid supplied timestamps,
unconfirmed text, early/late unexpected finals and disconnects do not commit
an incomplete window. Other provider routes and local fallback policy are unchanged.

Pre-push checks: Kotlin 2.1 with pinned protocol dependencies, actual loopback
WebSocket upgrade/frames and documented text-only final shapes, multiple manual
turns, silence gap and offset preservation, premature/malformed results, cancellation,
disconnect retry, nine-minute cap, early wall-clock rollover, durable partial
checkpoint and quota resume. The actual Google endpoint requires the user's key;
the CI cannot establish real-service behavior without it. Test on one short
spoken clip before a long podcast. Segment timing is not karaoke/word timing.
