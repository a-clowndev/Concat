# Concat Android roadmap P1–P4 (additive)
Source roadmap: Klip Multi AI HANDOFF, integration/concat-first-ai-clipper. Concat's original editor, project format, and main branch are retained.

- P1: foreground ownership handoff, durable queue, smoke diagnostics, native media merge recognizes negative AAC priming timestamps and preserves a common A/V time origin. Run 18 passed both APK builds, API 30 smoke, and API 35 queue export and archive; API 35 failed in split-track AAC fixture. The timestamp fix addresses that failure; the next run must pass both API levels.
- P2: per-moment Quick Edit style overrides, native style sample, shared and per-clip settings, caption corrections, native separate-project advanced editing. The original review playback remains available; the native style sample is a still, not a simulated motion preview.
- P3: versioned editorial presets, custom prompts, duration/score/weights, local transcript ranking proxies, provider-grounded captions and hashtags, score rationale, and opt-in indexed middle-cut or hook reorder. Native output uses real editable source ranges and per-range timed captions. No automatic editorial cut is applied without review. Offline ranking is heuristic; it does not claim visual understanding or compute AI-generated post copy.
- P4: reusable render recipes, named and versioned saves, canvas background, source audio level, per-source overrides, canonical link deduplication, multi-source queue, review-first default. Existing native template and timeline tools remain available. Recipes are not arbitrary multi-slot template automation: automatic two-camera podcast and arbitrary slot binding are not implemented.

Tests: existing standalone rank/review/provider/queue tests plus strategy snapshots, output style persistence, frame-grid slice planning, caption remapping, and native smoke for editorial hook reorder and volume. Both Android architecture builds and emulator smoke remain release gates. No green result is assumed until Actions completes.

## Verification — run 19
- Source commit: 57a86bc28b1b8837334b8bf32b057c7c0c3c9eb6.
- [Actions run 47648018406](https://github.com/a-clowndev/Concat/actions/runs/47648018406): ARM64 and x86_64 APK builds, 16 KB alignment, standalone JVM tests (24/24 AI protocol checks), API 30 and API 35 native smoke, release publication all passed.
- API 35 log explicitly confirms split H.264/AAC sample preservation, multilingual Whisper model download, Indonesian speech recognition, ranking, queue MP4 export/re-export, and archive restore. API 30 and 35 headless native batch smoke includes accepted hook reorder and per-segment audio volume assertions.
- [ARM64 prerelease with APK and SHA256SUMS](https://github.com/a-clowndev/Concat/releases/tag/android-addons-57a86bc28b1b-47648018406-1). CI preview signing key; installation over existing differently signed builds is not guaranteed. No physical S20 FE/S24 FE run was performed.
