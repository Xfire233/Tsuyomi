#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

fail() { printf 'Linux CI: %s\n' "$*" >&2; exit 1; }

if (( $# != 0 )); then
    printf 'Usage: bash tools/ci-linux.sh\n'
    [[ $# == 1 && $1 == --help ]] && exit 0
    exit 2
fi

[[ $(uname -s) == Linux && $(uname -m) == x86_64 && -r /etc/os-release ]] ||
    fail 'use x86_64 Ubuntu 24.04 with native Linux tools.'
. /etc/os-release
[[ ${ID:-} == ubuntu && ${VERSION_ID:-} == 24.04 ]] || fail 'use Ubuntu 24.04, not a substitute distribution.'
[[ ! -v GITHUB_ACTIONS && ! -v GITHUB_OUTPUT ]] || fail 'use a local shell without GITHUB_ACTIONS or GITHUB_OUTPUT.'

CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."
[[ $(git rev-parse --show-toplevel) == "$(pwd -P)" ]] && git rev-parse --verify HEAD >/dev/null &&
    git ls-files --error-unmatch -- tsuyomi-android/gradlew tsuyomi-protocol/package-lock.json >/dev/null ||
    fail 'use a Git checkout of the monorepo, not a source archive.'
[[ -x tsuyomi-android/gradlew ]] || fail 'the checked-in Linux Gradle wrapper must be executable.'

[[ $(python3 -c 'import sys; print(sys.platform, *sys.version_info[:2])') == 'linux 3 12' ]] ||
    fail 'activate the Linux Python 3.12 environment.'
[[ $(python3 -c 'from importlib.metadata import version; print(version("reuse"))') == 6.2.0 ]] ||
    fail 'install reuse==6.2.0 in the active Python 3.12 environment.'
[[ $(node -p '[process.platform, process.arch, process.version].join(" ")') == 'linux x64 v22.23.5' ]] ||
    fail 'put Linux x64 Node.js 22.23.5 on PATH for the host checks.'
node_bin=$(dirname -- "$(realpath -- "$(command -v node)")")
[[ $(realpath -- "$(command -v npm)") == "$(realpath -- "$node_bin/npm")" && $(npm --version) == 10.9.9 ]] ||
    fail 'use npm 10.9.9 from the Node.js 22.23.5 installation.'

: "${JAVA_HOME:?Set JAVA_HOME to the Linux x64 Temurin JDK 17.0.19+10}"
for option in JAVA_OPTS JDK_JAVA_OPTIONS JAVA_TOOL_OPTIONS _JAVA_OPTIONS GRADLE_OPTS; do
    [[ -z ${!option:-} ]] || fail "unset $option to avoid overriding the CI JVM."
done
jdk=$("$JAVA_HOME/bin/java" -XshowSettings:properties -version 2>&1) || fail 'JAVA_HOME does not launch a Linux JDK.'
for setting in 'java.vendor = Eclipse Adoptium' 'java.runtime.version = 17.0.19+10' 'os.name = Linux' 'os.arch = amd64'; do
    grep -Fxq "    $setting" <<< "$jdk" || fail 'JAVA_HOME must be Linux x64 Temurin JDK 17.0.19+10.'
done
[[ $(realpath -- "$(command -v java)") == "$(realpath -- "$JAVA_HOME/bin/java")" &&
    $("$JAVA_HOME/bin/javac" -version) == 'javac 17.0.19' ]] || fail 'use the same Temurin JDK in JAVA_HOME and on PATH.'

export GRADLE_USER_HOME="${GRADLE_USER_HOME:-$HOME/.cache/tsuyomi-linux-ci/gradle}"
for override in "$GRADLE_USER_HOME"/{gradle.properties,init.gradle,init.gradle.kts,init.d} \
    tsuyomi-android/{local.properties,gradle/gradle-daemon-jvm.properties}; do
    [[ ! -e $override ]] || fail "use an isolated checkout and Gradle home without $override."
done

: "${ANDROID_HOME:?Set ANDROID_HOME to a writable Linux Android SDK}"
cmdline_tools="$ANDROID_HOME/cmdline-tools/latest/bin"
[[ -d $ANDROID_HOME && -w $ANDROID_HOME && -x $cmdline_tools/avdmanager && -x $cmdline_tools/sdkmanager ]] ||
    fail 'install Linux SDK command-line tools under a writable ANDROID_HOME/cmdline-tools/latest.'
[[ ! -e $ANDROID_HOME/platform-tools/adb.exe && ! -e $ANDROID_HOME/emulator/emulator.exe ]] ||
    fail 'use a Linux-only SDK; the shared runner also recognizes .exe tool names.'
"$cmdline_tools/sdkmanager" --sdk_root="$ANDROID_HOME" --version || fail 'Linux sdkmanager could not start.'
[[ -c /dev/kvm && -r /dev/kvm && -w /dev/kvm ]] || fail 'the full API 29 lane requires read/write access to /dev/kvm.'

bash tools/ci-quality.sh repository
bash tools/ci-quality.sh protocol
bash tools/ci-quality.sh extensions
bash tools/ci-android.sh plan
bash tools/ci-android.sh build
exec bash tools/ci-android.sh device
