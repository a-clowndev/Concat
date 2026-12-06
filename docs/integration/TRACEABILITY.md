# Concat Android baseline and integration traceability

The reference is GitHub release v0.2.13, tag commit `0fab8e2f1faf861491b720300485034ef6e87ff5`. The ARM64 release APK matched the published SHA256SUMS entry. The Android package is `app.concat.editor`, version code 16777741. Settings reported engine 0.2.13, API 0.2, and Native engine on Galaxy S20 FE SM-G780G. The source checkout for the baseline build is detached at the release tag.

The donor references are `126c9c794aabe4f04f619af761caf9468dea8478` and downloader hotfix `b31f6058ed9847f016862dac949a5e6899c103c7`. Runtime evidence in this directory is from the official release APK. Local build results are tracked separately in the build logs.

| ID | Baseline owner and integration boundary | Required acceptance evidence |
| --- | --- | --- |
| F001 | Android activity and native media import | Gallery multiple selection and incoming share, online 720p preference, resumable downloader controls and categorized failures, native media import |
| F002 | Concat model store and native captions transcription | Tiny/base/small, Indonesian and English plus detection, offline word timing, progress and cancellation, cached repeat and 60-minute source |
| F003 | Transcription pipeline feeding native caption words | Live compatible ASR and Gemini contract, independent provider selection, native word annotations and labeled estimates |
| F004 | Transcript words plus candidate analysis | Local scoring and remote protocol coverage, long overlapping windows, custom prompt, word-index validation and 30/45/60/90-second choices |
| F005 | Android settings and Keystore | Independent ASR and moment chains, ordered failover, per-job selection, encrypted key persistence and endpoint policy |
| F006 | Shared scheduler for every AI HTTP request | Persistent quotas, alias bucket sharing, FIFO, zero-limit semantics, adaptive chunk budget, retry headers, cooldown and cancellation |
| F007 | Gemini parser and chunk checkpoints | Regression for reversed and regressing times, empty annotations, 100–120s fragments, 400/429, word preservation and same-model fallback |
| F008 | Native editor entry and persisted moment drafts | Candidate metadata, top-N, correction, preview, trim and reopen into editable clips |
| F009 | Native caption lanes and word timing | Seven presets, existing styles, word correction, karaoke and keyword highlights, preview/export parity and visibility |
| F010 | Native transforms and keyframes | Local face detection, smoothed shot-aware portrait reframe and full-frame fallback reflected in export |
| F011 | Native clip transforms and keyframes | Multi-face selection, bidirectional target tracking, hold on ambiguity, zoom, undo and reopen |
| F012 | Native editor without ASR stage | Scrub long source, precise trim/nudge, zoom and 720p/1080p export with source audio |
| F013 | Native overlay/media tracks | Gallery, media bin and stock sources, matched keyword placement, transition and editable clips with original audio |
| F014 | Native text, shapes, effects, transitions and transforms | Independent toggles, editable placement, undo and preview/export parity |
| F015 | Android foreground processing with durable job state | Priority, pause/resume/retry/cancel/delete, recovery after process death or reboot, staged checkpoints and retained exports |
| F016 | Review and export through the existing project system | Manual and automatic top-N flows, native timeline generation and optional export with editable results |
| F017 | Native timeline and export contracts | Timeline picker, active timeline alternative, batch progress/cancel/retry, no duplicate outputs and original formats |
| F018 | Android share, MediaStore and project reopening | Result playback, thumbnail, sharing, gallery, draft, timeline reopen and re-export |
| F019 | Settings diagnostics through the shared scheduler | Consent for test request, actual model/status/chunk/timestamp, safe copy, quota and retry |

## Original Android feature inventory

| Area | Existing behavior in v0.2.13 | Source owner |
| --- | --- | --- |
| Projects | Recent projects, search, new project, aspect and FPS, auto-captions and text-to-speech entry points, project cards and project management | ProjectsScreen.kt |
| Editor and transport | Native preview surface, timeline, clip selection, playback and fullscreen, scrub, undo/redo, save/close, rename, cover and resolution controls | EditorScreen.kt, Timeline.kt, EditorViewModel.kt, Cover.kt |
| Media | Native photo/video picker up to 50 sources, overlay picker up to 10, audio picker, clip replacement and audio import | EditorScreen.kt, EditorViewModel.kt, ConcatApi.kt |
| Clip edits | Trim, split, speed, volume, mute, fades, delete, duplicate, opacity, flip, animation, crop, mask, freeze, reverse, replace and reset transform | EditorScreen.kt, Panels.kt, ClipLook.kt, EditorViewModel.kt |
| Composition | Background, aspect, transitions, catalogue effects/filters/adjustment, overlays and stickers | EditorScreen.kt, Catalogue.kt, Stickers.kt, Panels.kt |
| Text and speech | Native text, voiceover, text-to-speech, native Whisper transcription, editable caption words and model management | Captions.kt, Speech.kt, Voiceover.kt, SettingsScreen.kt, ModelStore.kt |
| Export | Presets, native render progress and cancel, output publishing via MediaStore and Android share | Sheets.kt, ExportManager.kt, ExportService.kt |
| Persistence and engine | Rust editor project document, JSON API, engine events, NativeEngineBridge, SurfaceView renderer, release engine validation | ConcatApi.kt, NativeEngineBridge.kt, concat-api, concat-mobile |

## Verification to date

- The installed `base.apk` was pulled from the S20 FE and matched the official downloaded APK byte for byte.
- S20 FE screenshots captured Projects, New project, Settings, the editor, native Auto captions, the timeline with the repository’s two-second media fixture, and the original export presets.
- The donor JVM suite at `b31f6058ed9847f016862dac949a5e6899c103c7` exited successfully with 54 passing checks covering ASR and timestamp recovery, queue and runner, rate limits, Fancam, link policy, and yt-dlp seed policy. These checks exercise the donor.
- Concat's wire API already supports `AddTimeline`. Android presents the active timeline through `ProjectView`. Multi-timeline integration should expose the existing document commands through the Android UI and use the same document for batch export.
- A 720p export of the two-second fixture reached `Exported` and reported `Saved to Movies/Concat` on the official APK. The device evidence includes the resulting export screen.

## Integration baseline decision

Concat Android v0.2.13 is the integration baseline. The v0.2.12 Slint application is a historical comparison for UI changes. The original v0.2.13 Compose home, editor, and native feature set define the preservation contract.

The add-ons branch `a-clowndev/Concat:integration/main-multi-klip-addons` is a source reference. Its Fancam and local Auto Clip changes are `24916eb9` and `e6d0faa6`. Commit `5f4363e2` adds ARM64 prerelease publishing. Its upstream parent `d23fe5b1` is 76 commits past the release tag; port the add-ons onto the release instead of taking its Android source wholesale. A dry-run patch check maps the conflicts to the Android dependency block and the editor tool-panel wiring. The native timeline insert and wire hunks apply to the release source.

On v0.2.13, the original toolbar's Background panel offers a timeline-level Blur at fixed amount 0.6. The selected-clip Canvas and softness controls from v0.2.12 are historical behavior.
