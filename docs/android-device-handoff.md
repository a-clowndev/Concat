# Concat Android — physical-device QA & development handoff

Last checkpoint: 2026-12-06 (Asia/Jakarta).

## 1. Scope and source of truth

- Repository: https://github.com/a-clowndev/Concat
- Work only on `integration/main-multi-klip-addons` (or a reviewable child branch). Do not force-push, reset, delete, or overwrite upstream `main`.
- Upstream baseline: `d23fe5b18fe584fe893668fceba3168c183d54c7`.
- Fancam commit: `24916eb97b5464907e2c07d674dbdefd25d49d09`.
- Auto Clip + Fancam restored application source: `e6d0faa6161f35bc7abad064ba383024cad048ec`.
- Automatic APK prerelease publishing commit: `5f4363e2d368a5cf025538665925847d5b0f826a`. The handoff document itself is documentation only; no application code is changed.
- **Add features to the existing Concat Android app.** Keep the original home, native Compose editor, timeline, project format, export settings and native editing tools. Add-ons use the same project/engine/timeline and are not a replacement editor or a second application.
- Preserve user's projects, media, signing keys and account settings. Do not silently bypass membership, access controls, or provider authentication.

## 2. CI and APK

- https://github.com/a-clowndev/Concat/releases
- Release-enabled workflow: https://github.com/a-clowndev/Concat/actions/runs/47619687019 (at handoff, queued behind build 47619432598; publication not yet confirmed).
- `.github/workflows/mobile.yml` builds ARM64 and x86_64. ARM64 is the phone APK; x86_64 is an internal emulator smoke build, not a phone APK. Successful API 30/35 smoke and ARM64 native library alignment checks gate release.
- Releases have non-`v*` tag names `android-addons-<12-char-source-sha>-<run-id>-<attempt>`, an ARM64 `.apk` asset and `SHA256SUMS.txt`. They are prereleases. Fetch an existing successful release for the exact application source being tested. Never assume a pending workflow produced an APK.
- The previous recovered source was reported to have passed both CI builds and API 30/35 launch/export smoke tests before the original fork was deleted; logs for deleted runs may not be accessible. The physical ARM64 test remains outstanding.
- Existing debug/CI signer is generated per build. Do not assume APKs can update each other, or uninstall an installed app on signature mismatch. Compare certificates, check version, and use the same existing signing key via authorized secrets when available. No new keystore should overwrite an existing key. A separate test target/device is acceptable after confirming data isolation; do not change production app ID simply to get an install to pass.
- The original upstream release workflow and `main` must stay unchanged.

## 3. Connect the actual Android phone (Codex local)

Target device, if available: user's Samsung Galaxy S20 FE SM-G780G (ARM64, Android 13); discover properties instead of assuming. Codex running locally on a computer with Android SDK platform-tools and ADB access can operate a connected authorized phone. Cloud Codex does not automatically see local USB devices. Do not claim a physical test from an emulator.

1. Enable Developer Options and USB debugging on the phone. Connect via USB data cable, unlock, and accept the computer's RSA authorization. Alternatively Android Wireless debugging: pair and connect using the actual IP/ports displayed on the phone, only on a trusted network.
2. Inspect `adb devices -l`. If no device or unauthorized/offline, document the blocker and request only the necessary on-device confirmation. If multiple devices are attached, select the intended serial explicitly. Do not test a different person's device.
3. Run preflight (no app data changes):

```bash
git clone --branch integration/main-multi-klip-addons https://github.com/a-clowndev/Concat.git
cd Concat
git status --short
git log -3 --oneline
adb devices -l
# Set ANDROID_SERIAL to the chosen device serial from the preceding command.
adb shell getprop ro.product.model
adb shell getprop ro.build.version.sdk
adb shell getprop ro.product.cpu.abilist
adb shell pm path app.concat.editor
```

Use an exact, verified release tag and download only its ARM64 APK and checksum to a staging directory:

```bash
# TAG must be an existing successful prerelease, verified against its source and CI.
gh release view "$TAG" --repo a-clowndev/Concat
mkdir -p /tmp/concat-qa-apk
gh release download "$TAG" --repo a-clowndev/Concat --dir /tmp/concat-qa-apk --pattern 'Concat-*-android-arm64.apk' --pattern 'SHA256SUMS.txt'
(cd /tmp/concat-qa-apk && sha256sum -c SHA256SUMS.txt)
```

Verify `apksigner verify --print-certs <apk>` and app package/version/ABI. If package `app.concat.editor` already exists, pull its base APK to a local temporary directory with `adb shell pm path` / `adb pull` and compare certificates using apksigner. Do not collect other apps' data. Do not use `adb uninstall`, `pm clear`, factory reset, root, signature bypass, downgrade, or destructive backup/restore. If signer differs, report BLOCKED and keep prior projects. If signer matches or app absent, use `adb install -r <apk>`, verify successful install and inspect package metadata. Don't blanket grant permissions on the user's phone; exercise runtime prompts and accept only task-relevant permissions.

## 4. Testing rules and evidence

- Read `AGENTS.md` and existing tests/source first; do not replace Concat with a generated UI. Use app-owned native screens and real interactions.
- Use a dedicated disposable QA project and controlled synthetic/self-owned fixtures, not user's existing projects. Video fixtures: portrait and landscape, speech (Indonesian and English), no-speech/silent, rotated, trimmed, two test faces with known movement (consenting actors or properly licensed test material), brief occlusion, edge of frame. Keep a manifest of duration, fps, resolution, exact expected times and origin. If unavailable, mark coverage BLOCKED; do not invent detections.
- Automate via ADB / UIAutomator (or Appium if already available). Read live UI tree and screenshots, use semantic labels and bounds, not blindly guessed screen coordinates. A manual tap is not the default test strategy. Capture screenshots, UI dumps, logcat, exit codes and actual exported files. Record exact source SHA, tag, signer fingerprint, OS/API/ABI, device model, fixture hashes and expected vs observed results. Mask device identifiers and private contents before sharing.
- Existing `scripts/ci/smoke-android.sh` is useful for launch regression, but it force-stops the app, enlarges and clears global logcat, and installs with `-r -g` by default. On a personally used phone prefer a non-clearing bounded logcat capture and a targeted launch, or use `--no-install` only on an isolated QA device after checking effects. Its `--export` path requires an internal APK built with `-Psmoke=true`; **do not run it against the shipping release APK or mistake it for a full native UI export test**. Use an actual UI-driven export on the release APK.
- For screenshots: `adb exec-out screencap -p` (save local file); for hierarchy: `adb shell uiautomator dump /sdcard/concat-qa-window.xml` then pull only that file; for launch/crash evidence include bounded logcat filtered to app/process and ANR/native crashes. Never upload credentials, personal project content, or raw device properties to a public repo.
- Store evidence on the local machine in an ignored QA output directory, with a machine-readable matrix (case ID, fixture, expected, observed, PASS/FAIL/BLOCKED/NOT_IMPLEMENTED, artifact paths, build SHA). Commit only sanitized summaries/repro steps and tests. Screenshots are not proof of function: check saved changes and exported pixels/audio when relevant.
- Verify only the exact case tested; no blanket percentages or 100% claims. An emulator pass is not an ARM64 phone pass, screen present is not feature complete, and exported MP4 must decode successfully. A missing feature is NOT_IMPLEMENTED, not FAIL or PASS. For reproducible defects, fix root cause on the integration branch, add regression test, rerun affected and nearby tests, commit narrowly, and retest the exact replacement APK. Do not commit or publish a broken release.
- User must authorize any destructive change, app data deletion or actions affecting real projects; otherwise continue autonomous QA.

## 5. Prioritized physical device acceptance matrix

| ID | Required action | Pass criterion |
| --- | --- | --- |
| P0-01 | Install exact verified ARM64 APK | Signature and ABI compatible; install successful; no existing project loss |
| P0-02 | Open app, wait 60 seconds, background/resume | Native home opens; no Java/native crash, ANR or missing native libraries |
| P0-03 | Create disposable project, open editor, navigate toolbar/settings | Original Concat native home and timeline; no replacement UI, missing existing controls or navigation regression |
| P0-04 | Import real test MP4, play, scrub, trim, split, undo/redo | Correct media preview, timeline duration and edits; no hang or crash |
| P0-05 | Save, close, reopen and resume after restart | Test project, media paths, edits and keyframes persist; unrelated projects unchanged |
| P0-06 | Export a short native timeline through release UI | Actual playable MP4; ffprobe validates resolution, duration, fps and audio; no frozen UI or ANR |
| AC-01 | Select local normal-speed video, open Auto Clip | Add-on is reachable inside native editor; original tools still available |
| AC-02 | Download/select local speech model; Auto/Indonesian/English | State/progress/completion correct; actual speech timestamps/text checked against fixture; model reuse |
| AC-03 | Find moments with 15/30/45/60s and 1–6 limit | Bounded timestamp ranges, ranks and count; no overlap/out-of-bounds, graceful no moments |
| AC-04 | Select subset, append to existing native timeline | Exactly selected ranges map to source offsets/frame boundaries; no overwrite of existing timeline; persistence and undo verified |
| AC-05 | Trim source, try silent, too short and unsupported-speed inputs, cancel analysis | Correct source alignment, useful error/no-result state, no invalid or partial insertion |
| AC-06 | Export appended clip(s) through native export | Output content/order, duration and audio correspond to selected moments; decode/playback verified |
| FC-01 | Choose eligible local 1x clip, frame and face in Fancam | Face options visible; selected person correct; no-face case reports gracefully |
| FC-02 | Apply 1x/1.25x/2x zoom tracking; confirm/cancel | Native keyframes applied to selected clip only; cancellation leaves transform intact |
| FC-03 | Face moves, multiple faces, brief occlusion, frame edges; export | Target stays in frame within expected transform; bounded coordinates, stable motion, output visually verified |
| FC-04 | Undo/redo, save/reopen, ineligible rotated/cropped/masked/speed clips | Correct keyframe persistence and reject unsupported inputs without modifying clip |
| REG-01 | Native text/audio/captions/effects/overlay and export | Pre-existing editor functionality still works; no UI regression |
| REG-02 | Rotate/resume, permission denied/retry, offline local features, low storage where safe | Graceful behavior/no ANR; no corruption or loss of project |

Test actual device and emulator independently. Record runtime/thermal constraints of long video tests without forcing unsafe temperatures. Retest with relevant project aspect ratios. No need to collect personal media.

## 6. What is implemented vs backlog (as of application source checkpoint)

Implemented at source level (physical proof pending):
- Auto Clip: `AutoClipAddon.kt`, `AutoClipRanges.kt`, `MomentFinder.kt`. Local transcription through native caption service, model selection/download, language Auto/ID/EN, 15/30/45/60s, 1–6 moments, local heuristic scores, selection and atomic `addMomentRanges` append to native timeline. Not an LLM-based service or separate timelines.
- Fancam: `FancamAddon.kt`, `ai/FaceTracking.kt`, `ai/FancamTrack.kt`. ML Kit face selection, tracking and native transform keyframes, zoom 1–2x, confirmation/undo. Eligible local normal-speed clips 0.5–600s with geometry limitations; standalone flow and robust real-device behavior are not established.
- Existing focused local tests: `android-native/tests/AutoClipRangesTest.kt`, `MomentFinderTest.kt`, `FancamTrackTest.kt`; native wire and command changes in `src/crates/concat-api/src/wire.rs` and `src/crates/concat-doc/src/commands/{clips,mod}.rs`.

Not yet implemented / incomplete:
1. URL download/import/media bin/share integration using permitted sources.
2. Configurable remote ASR and LLM providers (OpenAI-compatible, Gemini, Anthropic where applicable), secure API key persistence, custom model/prompt, connectivity/health/error handling, priority/failover. Real provider tests only with authorized user credentials; no secrets in logs or git.
3. Timestamp validation, chunk recovery/checkpoints, retries, FIFO rate limiting for RPM/TPM/RPD, backoff and 429; persistent workflow/foreground work and cancellation/restart.
4. Full moment review: thumbnail/preview/title/reason/score, editable trim, separate native projects/timelines where appropriate.
5. Auto Reframe, enhanced Fancam direct entry flow, smooth tracking/multiple subjects/occlusion, actual export verification.
6. Auto Caption word highlights and requested seven styling presets on native timeline. Original caption feature already exists; extend it rather than replace.
7. B-roll from local media and properly licensed Pixabay integration, decorations/auto zoom, titles, emoji, progress, watermark, transitions using existing Concat primitives.
8. Manual and automatic top 1/3/6 end-to-end pipeline and batch export/results management.
9. Long-lived release signing and upgrade verification, with project retention. Never commit a private key.

Do not mark missing items verified because their UI or a stub exists. Prioritize P0 regression and current add-ons on the real device before expanding features. Continue remaining tasks only in the user's authorized scope; preserve app design and update handoff with actual current state.

## 7. Reporting/checkpoints

Use a concise status table and include the exact release link, test evidence, unresolved blockers, original UI regressions, defects fixed, and commit SHA. Distinguish physical ARM64, emulator, unit and CI checks. Keep working autonomously on independent tests/fixes; ask only when truly blocked by device authorization, protected credentials, or risk to user data.

## 8. Physical Auto Clip checkpoint

On the S20 FE SM-G780G (SDK 37, arm64-v8a), a locally built debug APK with the native engine imported a synthetic 91.917-second video, downloaded Tiny English from the app, and ran local Whisper. The first run reproduced a ranking failure: segment 9 had start and end both at 14.95 seconds. The fix accepts point segments inside real candidate spans and preserves their words. The focused harness passed 11 moment checks and 4 source-range checks.

The rebuilt APK ranked two moments. Appending the first increased the timeline from 01:31 to 02:02. The second candidate stayed available in the same review. Appending it without reranking or retranscribing increased the timeline to 02:38, and the UI marked the second candidate as added. This verifies consecutive appends within one review session. It does not verify restoring the review after process death, reopening the final timeline, or exporting it. The APK was locally debug-signed; CI production signing and release APKs require separate verification.

Remaining F001–F019 work is tracked in section 6. Continue on this branch and test each completed feature on the physical device before marking it done.

## 9. P0 review & contrast checkpoint (after Codex's physical checkpoint)

- Native review cards now include local rank, title derived from transcript, explicit heuristic reason, engine filmstrip thumbnails, native timeline start/end and bounded playback, and trim within the original candidate. The existing Concat editor/native timeline remains the only editor.
- Completed transcription, candidates, trim, ranking options and appended clip receipts are atomically stored in private app storage per project. Exact native clip IDs determine added status after undo/redo or reopen. A write-ahead append plan is matched against actual project clips after interruption; ambiguous matches require explicit recovery rather than blindly appending twice.
- The Material theme and dark tool panels now explicitly provide foreground content color. The review uses native contrast tokens; measured primary/secondary/status text pairs on the chosen surfaces all exceed 4.5:1. Visual confirmation on a device is still required.
- Focused JVM verification (local): MomentFinder 11 checks, AutoClipRanges 4 checks, AutoClipReview 19 checks (trim, preview frame mapping, receipt identity, all/none/ambiguous append matching, atomic persistence/invalid file and undo/redo availability). These checks are wired into mobile CI. They do not test actual Android UI, codec playback or process-death behavior on a real phone.
- P0 device acceptance still required: check text contrast on actual screens, review real filmstrips, play/trim every candidate, append and undo/redo, close and reopen the project, kill/relaunch, and export the real added clips. Verify real MP4 duration and content and ensure existing projects remain untouched.
- Previous build #5 for commit 8fd7af3 completed both ABIs, both emulator smoke runs and prerelease publication. The subsequent P0 build is separate; do not claim its APK is ready until CI passes.

## 10. P1 provider / P2 quota checkpoint

- P0 CI #6 (47623678209) completed arm64 and x86_64 builds, API 30/35 launch/export smoke and prerelease publication. This does not verify the review workflow on a physical device.
- ASR and moment provider plans are independently configurable. Local is the default; remote use requires confirmation. HTTPS endpoints, route ordering, optional explicit local fallback, custom model and ranking prompt, encrypted credentials (Android Keystore), synthetic connectivity test and per-model quota controls.
- Remote ASR consumes bounded source-stream PCM decoded by the native engine, using the selected clip's exact normal-speed source range. Local Whisper is unchanged. Remote results retain the winning provider label; remote quota pauses do not silently move to another provider. Checkpoint files are scoped to a random analysis token and a digest of audio/route/model/language; resumed work can reuse completed chunks.
- Fresh loopback JVM tests: 23 provider/protocol/timestamp/checkpoint cases and 6 rate-limit cases passed. Added to mobile CI. Real provider calls and Android native decode still require APK/device tests; no credentials were used. Cleartext LAN HTTP is not enabled in the Android settings build.
- Persistent multi-job foreground workflow/notification, direct URL import, Fancam/reframe enhancements, captions/decorations, separate outputs and end-to-end batch export are still outstanding. Do not mark these complete from this checkpoint alone.

## 11. P2–P5 candidate checkpoint

- CI #7 (47624821997) for 96031bf completed both ABIs, provider/rate tests, both emulator smoke jobs and publication. P2–P5 is a distinct candidate, not verified by #7.
- Analysis job: process-wide foreground-service lease and notification cancel, explicit resume from persisted audio chunk checkpoint, editor remains open while its source is being read. One active analysis at a time; no invisible background auto-start after process death. Provider-level FIFO/quotas remain independent.
- Import: direct HTTPS media URL (1 GB maximum, bounded redirects/size, partial transfer cleanup) and Android text sharing with confirmation. This is not a YouTube/streaming-page extractor or an authentication bypass.
- Home retains the existing actions and adds Auto Clip, Fancam and Import link. Fancam quick entry creates a portrait project, imports a chosen video, selects it and opens the normal editor. Auto Reframe suggests a large central face using the native Fancam tracker; it does not claim active-speaker recognition.
- Native captions reuse stored actual timed speech and trim/rebase to output; existing attached captions are skipped. Seven built-in Concat presets; generic Gemini source is labeled estimated timing. No artificial timing for missing word data in the review.
- Separate outputs use frame-aligned source ranges in newly created native projects, preserving original timeline. Manual selected moments, automatic Top 1/3/6 from source or ranked transcript, serial native export using last export choice. Receipts record saved projects and published output URI; existing identical-range outputs are reused. A stopped batch leaves completed projects intact. Partial project creation or publication interrupted before receipt may leave a project or media file for manual review rather than deleting it.
- Optional title, watermark, gentle zoom, local B-roll or manual Pixabay selection for separate outputs. Pixabay search is user-initiated, 24-hour response cache, one consciously selected clip downloaded at a time with source metadata, no mass extraction. Source API / stock rights still require user verification of particular assets. No credentials used for testing.
- Latest fresh JVM checks passed: moment/caption 16, range 4, review 19, Fancam geometry (seven reported groups), direct link/stock 14. Provider 23 + rate 6 were passed in #7. Added media tests to mobile CI and expanded emulator smoke to exercise native PCM decode, separate clip range, timed caption lane, keyframes, save/reopen, unchanged original and export.
- Remaining acceptance: Android P2–P5 full build/smoke, actual device integration with local/remote provider, share picker, Fancam vs multiple faces, caption render fidelity, B-roll and batch top 1/3/6 export with audio. Persistent multi-project workflow across process death is not automatic, active-speaker detection, generic website/YouTube extractor, automated stock insertion, full decorations (emoji/progress/transitions) and long-lived signing are not implemented in this checkpoint.

## 12. P5 resume and decorations checkpoint

- Saved automatic Top 1/3/6 intent persists through ASR/ranking. Saved batch intent contains exact candidate identities and chosen decoration/export options; the prior trim remains locked while an incomplete batch exists. Resume is explicit (no unsolicited remote calls after a process restart). Clearing the plan does not remove any project or export.
- Completed output receipts include a decoration fingerprint and MediaStore URI; retry reuses identical saved projects, checks published media is still available, and skips extant exports. A changed decoration configuration creates a new independent project. Partial native project creation interrupted before its receipt can still leave a separate project rather than overwrite another.
- Progress shape, emoji/sticker text, opening/closing opacity/audio fade and result play/share actions use native project commands and user-initiated Android intents. The emulator smoke is extended to include bounded muted B-roll and progress shape before save/reopen and rendering. Emoji glyph availability depends on the device/font; no active-speaker claim or arbitrary source website extraction. Full automatic cross-project queue and physical device acceptance remain outstanding.
- Local review tests expanded to 25 checks, including exact pending-batch and automatic-intent restart round trips and decoration fingerprint difference. Tester must verify resume from interrupted ASR, ranking, and a partially published Top 6 on the real phone.

## 13. YouTube link import (follow-up to physical screenshot)

- Earlier import supported only a direct HTTPS media file: the photo of a shortened YouTube URL was an expected unsupported-source error, not a timeline failure. A separate opt-in YouTube resolver now normalizes one watch/short/shortened URL and keeps the existing direct-file downloader and editor unchanged. The user confirms download permission before any YouTube request; no cookies, authentication, restricted videos, playlists, live streams, remote executable components or automatic self-update.
- Bundled youtubedl-android 0.18.1 selects only a complete HTTPS MP4 containing audio and video (maximum 1080p if that format is actually available, 1 GiB); no separate FFmpeg package, because its nested WebP libraries fail 16 KB alignment. MediaExtractor checks both tracks before native timeline import. The updated page-alignment audit examines every embedded ELF in the packaged Python archive instead of waiving its checks.
- Local verification: 27 media test checks passed (including URL normalization and rejecting invalid YouTube URLs); the downloader compiled against the actual Android SDK and pinned AAR classes. The Python archive's 140 arm64 and 142 x86_64 ELF binaries plus the outer executable libraries all passed the 16 KB check. CI also runs the bundled resolver offline with --version before the native export smoke test. An authorized live video download and import must still be verified on a real phone; the bundled extractor may need an upstream update if YouTube changes its service. No network request was made to the photographed video.
- P5 build #9 (47626834036) passed both APK builds, API 30/35 native export and publication prior to this change.

## 14. Speech-model and feature parity re-audit

- Direct comparison with the previous Android app's source at 1174cf0 confirms substantial remaining workflow gaps; see [Android AI Clip parity audit](android-ai-clip-parity-audit.md) for the 30-item source-level matrix and dependency-ordered backlog.
- Auto Clip, native Captions and Settings already shared Concat's application-scoped ModelStore, native `models.list/download` and `captions.transcribe` (whisper-rs/whisper.cpp). Before this change, Auto Clip omitted the download state/error UI and could select an English-only model even for Indonesian; native Captions omitted Indonesian in its UI and hid language choices with English-only models.
- Added Tiny/Base/Small multilingual Q5_1 models to the authoritative native registry, retaining full models. Official SHA256 pinned at ggerganov/whisper.cpp revision c521a4b02f422512d734391fdf08bb08c0862f68; sizes 32,152,673 / 59,707,625 / 190,085,487 bytes. Unlike copying the previous app's private files or engine, these are ordinary checked downloads through Concat's own model store.
- The existing native ModelPicker and shared transfer status now show size, percent, bytes, ready/unpacking and errors in all three entry points. Language appears before model choice; "Bahasa Indonesia" always appears in the list; Indonesian phone locale starts with id. Auto and non-English require multilingual; English-only remains usable by explicitly choosing English. Remote adapters preserve Auto/ID/EN; local supports the original additional language choices. Local fallback requires a compatible installed model at start.
- Local focused selection tests: 12 passed. Locale inventory check returned 0 (other locales use English fallback for the endonym). Native registry assertions added to both Android emulator smoke runs. Actual new model download and Indonesian ASR accuracy on ARM64 still need device verification.

## Android preview catalogue audit — 2026-12-07 (Jakarta)

Baseline evidence: the Android `PackageTileSmall` used a single flat brush
(upstream #914); `PackageTile` in All used initials. Neither consumed the
existing renderer cards. The upstream desktop embeds the JPEGs via its build
script. The Android screenshot with no selected clip is not a rendering
failure: applying effects must still require a clip (except transitions).

| Surface | Source finding | Candidate change / disposition |
|---|---|---|
| Effects (47 visual packages) | 47 bundled 360×360 JPEGs, not displayed on Android | Original card images in both shelf and All |
| Filters (57) | Same missing artwork connection | Same |
| Transitions (28) | Same missing artwork connection | Same, still frame of a real transition |
| Audio effects (25) | No renderer cards by design | Waveform glyph, not a misleading video sample |
| Template gallery and caption style cards | Already consume real posters/style frames; absent art was an empty box | Honest fallback icon only when art is unavailable |
| AI Clip review moment thumbnails | API 26 always returned null despite minSdk 26; a recycled state could briefly show another moment | API 26 unscaled-frame fallback with bounded output and keyed state; icon on failure |
| Stickers | All 15 engine shape IDs have corresponding drawn paths | No change |
| Projects, timeline, AI Clip output, cover | Existing file/frame/peak paths and fallback behavior | Not diagnosed as missing-asset bugs; actual device behavior unverified |
| Mask and animation choices | Text chips rather than thumbnails | UX enhancement, not a broken artwork binding |
| Title/text presets | Desktop has 45 text preset files; Android text panel is a manual style editor | Separate feature/parity work, not patched in thumbnail scope |
| Live preview on user's source | Bundled artwork is a representative still, not a preview of the currently selected source frame | Dynamic/animated preview is separate engine work; not simulated |

Packaging uses the original shared cards directory, no copies or new
dependencies. Cards load incrementally on the IO dispatcher with an 8 MiB
decoded bitmap cache. Unknown visual packages and audio get type icons;
the catalogue's application callbacks, project data, effect parameters and
export path are unchanged. The mobile workflow verifies every original card
inside the actual APK, byte-for-byte, on both ABIs before publication.

Local evidence: all 132 original JPEGs decoded successfully (360×360);
manifest inventory matched 47 effects, 57 filters, 28 transitions; packaging
validator accepted a complete ZIP fixture and rejected missing, altered and
duplicate asset fixtures. Those ZIP fixtures are not built APKs. Local Gradle
compilation could not start because the wrapper distribution download failed
with Network is unreachable. Actual APK assembly and runtime must therefore
be verified separately by CI/device.

Physical/emulator acceptance checks: offline open an empty project and browse
Effects, Filters, Transitions and All; images are visible but non-transition
apply actions remain disabled without a clip. Import/select a video; apply
and remove effects, filter and transition as before; verify selected border,
undo/redo and rendered output. Scroll the catalogue repeatedly, switch
categories, select audio (waveform icons), reopen a project and check template,
caption and AI Clip review thumbnails. Check API 26 if available; a missing
media source must show an icon rather than a stale frame. Do not infer
real-device or engine-rendering success from the asset validator alone.
