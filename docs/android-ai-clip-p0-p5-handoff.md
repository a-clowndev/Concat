# Android AI Clip P0–P5 remediation — 2026-12-06

Branch: `integration/main-multi-klip-addons`; baseline `fb31cc6`. These changes are additive to Concat's existing editor, not a replacement UI. The upstream/main branch is not modified.

## Implemented behavior and evidence

| Priority | Changes | Evidence / remaining acceptance |
|---|---|---|
| P0 | Independent atomic result history, native document + manifest revision fingerprint for exported receipts, native exact rational source format for new queue source/clip projects, saved Compose setup and retry config, quota errors mapped to durable PAUSED, persisted URI references compared by URI, repository-key signing when configured | JVM review and queue regressions pass. Native re-export, restored receipt and source probe are exercised in expanded CI smoke. Old generated projects are not forcibly reconfigured. Signing continuity needs the actual previous signing certificate/configured key; never uninstall to update. |
| P1 | Preview over a real source still (estimated composite, not an exact rendered playback), transcript/token and approved stock-tag matching for B-roll, dominant-face switching with hysteresis, job detail panel, permitted HTTPS MP4 or MP4+M4A download/merge with pinned FFmpeg | Local decoration and face geometry tests pass. Live visual composition and real network YouTube/Pixabay media remain device/credential-dependent; no protected or login downloads. Dominant face is visual, not speaker diarization. |
| P2 | Shared multilingual Whisper and quota state retained; actual tiny Q5_1 Indonesian model download + local transcribe + ranking + queue render fixture added to API 35 CI | Model registry and routing tests passed locally. Actual model download and ASR need successful emulator run. |
| P3 | 171 English/Indonesian resource keys for AI Clip setup, review, options and stock picker; native palette, explicit high-contrast sample overlays; Android 13+ notification request for queue and native analysis | Resource references validated against English and Indonesian. Physical layout/font scaling and contrast review still need real device acceptance. Dynamic diagnostics may remain English. |
| P4 | Last-known-good queue snapshot backup and corrupt-file preservation; bounded native project ZIP backup with referenced bin media and new-folder restore/relink, conservative opt-in staging cleanup (older than 24 hours, reference scan), free-space prechecks | Queue recovery unit test passed; archive round-trip added to emulator smoke. Archives cover native project and referenced media, not account secrets, provider credentials or whole application settings; external custom fonts may require reinstallation. |
| P5 | Existing native CI smoke extended with real persistent render queue, MP4 publication, native edit/re-export verifying changed receipt, native archive restore, and real offline Whisper pipeline with generated Indonesian speech on API 35 | 11 JVM test suites executed successfully using available cached Kotlin compiler. Android CI must run on updated commit. ARM64 physical testing and live remote credential smoke not available in this environment. |

## Reproduction / next verification

CI `.github/workflows/mobile.yml` builds ARM64 and x86_64 and requires native Android emulator API 30/35 smoke before publishing the integration preview. API 35 generates a spoken Indonesian fixture with espeak-ng and FFmpeg, then downloads and invokes native Whisper with no external AI credentials. Run `scripts/ci/smoke-android.sh --export <fixture> --speech <spoken-fixture> <smoke-apk>` on an emulator for the full path. Actual successful smoke log markers: persistent queue MP4/re-export; native project archive restore; real multilingual Whisper Indonesian ASR/rank/queue export. Do not count these as passed until observed.

Physical device: install only with matching signing certificate, retain existing projects; select a landscape 59.94 fps input, verify Original canvas/rate, rotate setup, queue two jobs, download local tiny multilingual, transcribe Bahasa Indonesia, edit a result and re-export, verify MP4 differs, confirm history after New analysis, and archive/restore. Try pause/force-stop/resume and screen-off execution. Remote providers, Pixabay and YouTube require user-authorized sources/credentials.

## P2–P5 follow-up after independent Review Moments (baseline `c6163f1`)

The P1 review route had only thumbnails, selection and batch output. It did not expose the existing moment edit, transcript correction, editorial or template controls. This follow-up makes that route the primary review workflow without introducing a second native editor or changing `main`.

| Priority / acceptance | Implementation | Pre-push evidence and limits |
|---|---|---|
| P2: preview, trim, optional Quick Edit, native Advanced Edit | Raw source-window playback without a native timeline; explicit trim fields/reset; per-moment title/word corrections and style control; optional style preview collapsed; new analyses default to source canvas/rate with no generated captions, titles, templates or overlays. Prior saved choices remain unchanged. Advanced Edit creates/reuses the exact selected native project and opens it only after the completed batch has been saved and released. | Fresh JVM checks: source offset bounds, invalid range rejection, plain options, selected-only and all-selected draft semantics. Native smoke now asserts the Advanced Edit callback resolves the completed separate project, no decoration/caption tracks and original dimensions/rate. Runtime marker must be observed in new CI. Raw playback is an approximate Android preview, not frame-accurate native rendering. |
| P3: editorial controls | Score reasons, post text/hashtags with copy, explicit AI cut/reorder choices; rerank retained transcript using configured provider/strategy, target and count; incompatible trim/fixed-layout choices block output until reset. Existing generated projects remain untouched. | JVM rank/provider tests and pure compatibility/caption remapping checks; existing native editorial hook/volume smoke is now a required gate. Remote production credentials and UI interaction still need acceptance. |
| P4: templates and batch | Optional shared render settings include existing reusable recipes, native layouts, camera slots, B-roll gallery and Pixabay selection; missing bound assets disable project creation/export; batch outputs reuse native project engine. Shared reset does not erase individual overrides. | Recipe/source bindings and queue persistence JVM checks pass; native template/dual-angle and native batch/re-export markers required for release. Real stock/download credentials, physical device layout, and user-created templates still need device testing. |
| P5: evidence-gated release | Existing P0 recovery, new clean Advanced Edit handoff, headless edited batch and multi-slot/two-camera native runtime assertions are mandatory on API 30 and 35; missing-marker negative regressions prevent publication. | Fresh 12/12 standalone JVM suites passed, including 24/24 AI protocols, 6 quota cases, 44 queue checks; 5/5 ELF check tests; wrapper negative tests passed; EN/ID resource references validated (556 each, none missing). Full Compose debug compile was attempted locally with SDK 35/Gradle 8.12, but the environment could not resolve Android Gradle Plugin 8.7.3; the new commit needs the normal GitHub Actions build/smoke. |

Device acceptance (S20 FE / Android): open an archived review after removing the original clip, play/trim without append, choose a single moment, Quick Edit without captions or title, return and Advanced Edit in Concat; verify native timeline contains the expected source slice, canvas and rate; edit/save/close and confirm the same review returns. Enable captions and style on a second moment, export and compare; rerank with local and an authorized remote route; bind a real native template/two-camera layout, export and reopen; interrupt and resume a batch. Test narrow-screen layout, permissions, backgrounding, and APK upgrade with matching certificate. No physical-device PASS or live provider PASS is claimed.

## Follow-up: audited defects and background editor analysis

- Preserve the stable candidate ID when a manual trim changes chronological order. Regression checks compare each multi-moment plan against its own single-moment plan at 24/25/30/29.97/60 FPS with a nonzero source offset.
- A malformed saved project-review pointer/snapshot no longer prevents reset or replacement: preserve the unreadable pointer separately, retain its referenced analysis file, then publish the new pointer. Tests cover replacement and reset; normal storage errors are not silently discarded.
- Evaluate proposed cut/reorder choices against the actual output FPS and source window. Validate every planned slice before persisting a new batch; invalid trims remain editable. Overlapping selected ranges get an actionable error instead of a generic requirement failure.
- Editor analysis and incomplete transcript resume now submit to the existing process-owned foreground queue after saving/closing the native editor. The persistent PROJECT job stores the exact selected source clip/window, absolute asset path, review UUID and configuration. A new analysis creates its own independent review; retries retain its ID and source, and previously resolved gallery/link reviews are pinned before later analyses replace the project pointer.
- Manual background analysis transcribes and ranks for Review Moments (no forced export); automatic mode still exports as configured. Minimize returns to Projects without cancelling. Only the source project and active output project are reserved; other projects can be created/opened/edited. Export remains serialized with the queue. Android process death recovers active jobs as paused with durable checkpoints; no claim of continuing after force-stop.
- Fresh local evidence: all 12 standalone JVM suites, including trim identity/corrupt review/frame validation and persisted PROJECT source/review/restart tests; Kotlin syntax and EN/ID generated-resource references; smoke-wrapper missing-marker negative check. API35 must additionally demonstrate a real editor-origin source window and simultaneous edit of a different native project using the queue worker. Full Android compilation/emulator smoke and physical device/live provider acceptance remain release checks, not inferred from unit results.

## Gemini Live activity timeout follow-up (2026-12-07)

Reported: Sesi audio 0–281 detik: Gemini Live timeout menunggu hasil final
aktivitas. The existing adapter waits for the authoritative VERBATIM
`inputTranscription`, not `turnComplete`. A single missing final previously
discarded the entire current session, including already-finalized activities.
That behavior is confirmed in the old code; the actual Google-side reason for
the missing final in the user's recording is not established.

- Wait up to 35 seconds after activityEnd (previously 20), below the session
  wall-clock cap. Close the stalled socket; do not attach late finals to a
  different activity.
- Return and durably checkpoint the validated prefix, then reconnect for
  exactly the unconfirmed source interval. Retry the same interval once;
  after another timeout split the failing interval down to smaller activities
  (half, with a floor of 3 seconds unless already shorter). At most two final
  retries at a given offset; recover normal session sizing after the repair.
- Keep rate-gate reservations per actual request, no model switch, no inferred
  transcript, no assumption that silence/no interim equals success, and no
  invented word timestamps. Missing-final errors identify the actual pending
  activity span and whether interim text was received, without logging text
  or keys. Subsequent manual retry of the same job uses its saved checkpoint.
- Local regression coverage: real loopback WebSocket drops the final after a
  confirmed activity or from the first activity; fresh socket retries only
  pending samples. Bounded split, repeated failure, checkpoint and resume
  tested. Fresh JVM verification: 15/15 Live, 30/30 provider, 6/6 quota
  tests. Existing cancellation, connection, PCM and 9-minute cap tests pass. Actual Google API/device acceptance is
  separate: retry the reported 281-second recording and compare finalized
  content; do not treat missing final as a successful transcription.

## Gemini Live GoAway / transport rollover (2026-12-08 Asia/Jakarta)

Reported: Sesi audio 0–540 detik: Gemini Live meminta sesi ditutup;
potongan ini belum selesai. The source range describes the requested window,
not the second when the connection was closed. Google documents GoAway as
advance notice with a remaining connection lifetime (`timeLeft`):
https://ai.google.dev/gemini-api/docs/live-session and
https://ai.google.dev/api/live. The previous adapter threw immediately on
this notice; the final-timeout recovery did not preserve its confirmed prefix.

- Observe GoAway on the listener, stop starting new activities, and let the
  current activity finish only within the remaining safe connection time.
  A missing/invalid deadline is treated conservatively. Close the old socket
  before reconnecting.
- On notice expiry, abrupt transport closure, or wall-budget exhaustion,
  retain only previously accepted finals and exact digital silence; validate
  and save that prefix and reconnect at its exact end. No interim text,
  fabricated timestamps, model fallback, or skipping unfinished audio.
  Zero-progress transport failures still receive only one automatic reconnect.
  Existing final-timeout split/retry and quota-pause behavior remains intact.
- Fresh JVM evidence: 19/19 Live tests (four new real loopback WebSocket
  GoAway/closure regressions), 30/30 provider tests, 6/6 quota tests.
  The last successful APK workflow observed before this commit was #33
  (`acc487df`); the timeout fix `496b854` had no recorded workflow run.
  Verify the exact new commit's workflow independently. Actual Google Live
  behavior on the reported recording and physical Android device has not
  been verified.
