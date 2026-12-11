#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0
set -euo pipefail

usage() {
    echo 'Usage: bash tools/ci-android.sh {plan|build|device} [base] [head] | {pilot|release}' >&2
    exit 2
}

fail() {
    echo "Android CI: $*" >&2
    exit 1
}

repo=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
cd "$repo"
lane=${1:-}
case "$lane" in
    plan|build|device) (( $# <= 3 )) || usage ;;
    pilot|release) (( $# == 1 )) || usage ;;
    *) usage ;;
esac
[[ $(uname -s) == Linux ]] || fail 'this entry point requires a Linux host.'

# A plan must describe the checkout that Gradle will actually read. The local
# isolated checkout may contain a tracked/untracked overlay: select the full
# matrix rather than risk omitting overlay changes from a commit-only diff.
if [[ $lane == plan || $lane == build || $lane == device ]]; then
    base=${2:-}
    head=${3:-HEAD}
    revision=$(git rev-parse --verify --end-of-options "$head^{commit}")
    [[ $revision == "$(git rev-parse HEAD)" ]] || fail "head $head is not the checked-out commit."
    dirty=$(git status --porcelain --untracked-files=normal)
    if [[ -n $dirty ]]; then
        echo 'Android CI: dirty checkout; selecting the full Android plan.' >&2
        base=''
    fi
    plan_command=(python3 tools/android_ci_plan.py --base "$base" --head "$revision")
    if [[ $lane == plan ]]; then
        if [[ -n ${GITHUB_OUTPUT:-} ]]; then
            plan_command+=(--github-output "$GITHUB_OUTPUT")
        fi
        exec "${plan_command[@]}"
    fi
    plan=$("${plan_command[@]}")
    printf '%s\n' "$plan"
    if [[ $lane == build ]]; then
        build_tasks=$(python3 -c 'import json, sys; print(json.load(sys.stdin)["build_tasks"])' <<< "$plan")
        [[ -n $build_tasks ]] || { echo 'Android CI: no build tasks selected.'; exit 0; }
        read -r -a tasks <<< "$build_tasks"
    else
        device_needed=$(python3 -c 'import json, sys; print(json.load(sys.stdin)["device_needed"])' <<< "$plan")
        [[ $device_needed == true ]] || { echo 'Android CI: no instrumentation tasks selected.'; exit 0; }
    fi
fi

: "${ANDROID_HOME:?Set ANDROID_HOME to the Linux Android SDK}"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
packages=('platforms;android-37.0' 'build-tools;36.0.0' 'ndk;28.2.13676358' 'cmake;3.22.1' platform-tools)
if [[ $lane == device || $lane == pilot ]]; then
    image=$(python3 -c 'import json, sys; print(json.load(sys.stdin)["system_image"])' < tools/android_api29_profile.json)
    packages+=(emulator "$image")
fi
missing=()
for package in "${packages[@]}"; do
    [[ -f "$ANDROID_HOME/${package//;/\/}/package.xml" ]] || missing+=("$package")
done
if (( ${#missing[@]} != 0 )); then
    "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$ANDROID_HOME" --install "${missing[@]}"
fi

java -version
python3 --version
case "$lane" in
    device)
        mode=high
        if [[ ${GITHUB_ACTIONS:-} == true ]]; then
            mode=ci
        fi
        exec python3 tools/android_api29.py --mode "$mode" --linux-ci --base "$base" --head HEAD
        ;;
    pilot)
        [[ -r /dev/kvm && -w /dev/kvm ]] || fail 'the managed-device pilot requires read/write access to /dev/kvm.'
        "$ANDROID_HOME/emulator/emulator" -accel-check
        tasks=(--max-workers=1 :app:tsuyomiPixel6Api29DebugAndroidTest
            -Pandroid.testInstrumentationRunnerArguments.class=org.tsuyomi.android.SourceRemoteLibraryPullInstrumentedTest)
        ;;
    release)
        tasks=(:app:assembleRelease)
        ;;
esac
cd tsuyomi-android
./gradlew --no-daemon --console=plain --dependency-verification strict "${tasks[@]}"
if [[ $lane == release ]]; then
    sha256sum app/build/outputs/apk/release/app-release-unsigned.apk
fi
