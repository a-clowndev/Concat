#!/usr/bin/env bash
# Test the release gate without installing an emulator.
set -euo pipefail
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
cp "$(dirname "$0")/smoke-android-ci.sh" "$tmp/"
cat > "$tmp/smoke-android.sh" <<'STUB'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >> calls.log
[[ $1 == --out ]]
if [[ $2 == smoke-android ]]; then
    [[ $3 == --wait && $4 == 60 ]]
    exit "${FAIL_LAUNCH:-0}"
fi
[[ $2 == smoke-android/export && $3 == --no-install && $4 == --export ]]
mkdir -p "$2"
{
    echo "smoke: persistent queue MP4 publication and revision-aware re-export passed"
    echo "smoke: native project archive restore and media relink passed"
    [[ ${DROP_PREVIEW:-0} == 1 ]] || echo "smoke: transient native style preview preserves original project history"
    [[ ${DROP_P0:-0} == 1 ]] || echo "smoke: P0 review and native separate output survive original timeline deletion and close"
    [[ ${DROP_P2:-0} == 1 ]] || echo "smoke: P2 plain native Advanced Edit handoff preserves source format without captions or overlays"
    [[ ${DROP_P3:-0} == 1 ]] || echo "smoke: headless AI Clip batch, saved word correction, native keyframes and durable receipt passed"
    [[ ${DROP_P3:-0} == 1 ]] || echo "smoke: overlapping separate outputs and durable per-moment batch failure passed"
    [[ ${DROP_P4:-0} == 1 ]] || echo "smoke: native multi-slot layout, exact source bindings, two-camera split and reopen passed"
    if [[ ${6:-} == --speech ]]; then
        echo "smoke: real multilingual Whisper model download, Indonesian ASR, ranking and queue export passed"
        [[ ${DROP_SPEAKER:-0} == 1 ]] || echo "smoke: real local speaker inference and ASR metrics persisted"
        [[ ${DROP_SPEAKER:-0} == 1 ]] || echo "smoke: Whisper transcribed a saved source window without its original timeline item"
        [[ ${DROP_BACKGROUND:-0} == 1 ]] || echo "smoke: editor background queue preserves selected source and concurrent native project edits"
        [[ ${DROP_MUX:-0} == 1 ]] || echo "smoke: Android H264/AAC split-track mux and sample preservation passed"
    fi
} > "$2/logcat.txt"
STUB
chmod +x "$tmp/smoke-android.sh"
cd "$tmp"
export RUNNER_TEMP="$tmp"
for api in 30 35; do
    : > calls.log
    bash smoke-android-ci.sh "$api" fake.apk
    [[ $(wc -l < calls.log) == 2 ]]
    if [[ $api == 35 ]]; then
        grep -Fq -- "--speech $RUNNER_TEMP/smoke-asr.mp4" calls.log
    else
        ! grep -Fq -- "--speech" calls.log
    fi
done
for marker in DROP_P0 DROP_P2 DROP_P3 DROP_P4; do
    if env "$marker=1" bash smoke-android-ci.sh 30 fake.apk; then
        echo "missing $marker marker was accepted" >&2; exit 1
    fi
done
if DROP_PREVIEW=1 bash smoke-android-ci.sh 30 fake.apk; then
    echo "missing preview marker was accepted" >&2; exit 1
fi
if DROP_BACKGROUND=1 bash smoke-android-ci.sh 35 fake.apk; then
    echo "missing editor background marker was accepted" >&2; exit 1
fi
if DROP_SPEAKER=1 bash smoke-android-ci.sh 35 fake.apk; then
    echo "missing speaker inference marker was accepted" >&2; exit 1
fi
if DROP_MUX=1 bash smoke-android-ci.sh 35 fake.apk; then
    echo "missing mux marker was accepted" >&2; exit 1
fi
: > calls.log
if FAIL_LAUNCH=1 bash smoke-android-ci.sh 30 fake.apk; then
    echo "failed launch was accepted" >&2; exit 1
fi
[[ $(wc -l < calls.log) == 1 ]]
if bash smoke-android-ci.sh 29 fake.apk; then
    echo "unsupported API was accepted" >&2; exit 1
fi
echo "PASS CI smoke wrapper: API30/API35, speech fixture, required markers, failed launch and invalid API"
