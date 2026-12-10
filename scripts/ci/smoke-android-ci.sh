#!/usr/bin/env bash
# Called within the emulator runner. The runner executes script-input lines
# separately, so a multiline if/else in workflow YAML cannot work reliably.
set -euo pipefail
if [[ $# != 2 || ( "$1" != 30 && "$1" != 35 ) ]]; then
    echo "usage: $0 {30|35} APK" >&2
    exit 2
fi
api=$1
apk=$2
smoke="$(dirname "$0")/smoke-android.sh"
"$smoke" --out smoke-android --wait 60 "$apk"
args=(--out smoke-android/export --no-install --export src/crates/concat-media/fixtures/picture-starts-late.mov)
if [[ $api == 35 ]]; then
    args+=(--speech "${RUNNER_TEMP:?}/smoke-asr.mp4")
fi
"$smoke" "${args[@]}" "$apk"
log=smoke-android/export/logcat.txt
require_marker() {
    if ! grep -Fq -- "$1" "$log"; then
        echo "Required emulator smoke marker missing: $1" >&2
        return 1
    fi
}
if [[ $api == 35 ]]; then
    require_marker "smoke: real multilingual Whisper model download, Indonesian ASR, ranking and queue export passed"
    require_marker "smoke: real local speaker inference and ASR metrics persisted"
    require_marker "smoke: Whisper transcribed a saved source window without its original timeline item"
    require_marker "smoke: editor background queue preserves selected source and concurrent native project edits"
    require_marker "smoke: Android H264/AAC split-track mux and sample preservation passed"
fi
require_marker "smoke: persistent queue MP4 publication and revision-aware re-export passed"
require_marker "smoke: native project archive restore and media relink passed"
require_marker "smoke: transient native style preview preserves original project history"
require_marker "smoke: P0 review and native separate output survive original timeline deletion and close"
require_marker "smoke: P2 plain native Advanced Edit handoff preserves source format without captions or overlays"
require_marker "smoke: headless AI Clip batch, saved word correction, native keyframes and durable receipt passed"
require_marker "smoke: overlapping separate outputs and durable per-moment batch failure passed"
require_marker "smoke: native multi-slot layout, exact source bindings, two-camera split and reopen passed"
