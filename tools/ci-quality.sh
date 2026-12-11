#!/usr/bin/env bash
# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0

set -euo pipefail

if [[ $# != 1 ]]; then
    printf 'Usage: bash tools/ci-quality.sh {repository|protocol|extensions}\n' >&2
    exit 2
fi

CDPATH= cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.."

case "$1" in
    repository)
        python3 -m reuse lint
        python3 -m unittest tools/check_repository_test.py
        python3 -m unittest tools/android_ci_plan_test.py
        python3 tools/check_repository.py
        python3 -m unittest discover -s .agents/skills/tsuyomi-android-review/scripts -p '*_test.py'
        ;;
    protocol)
        cd ./tsuyomi-protocol
        npm ci
        npm test
        git diff --exit-code -- package-lock.json
        ;;
    extensions)
        cd ./tsuyomi-android/source/extension-testkit/fixtures
        (
            cd ./wenku8
            sha256sum --check wenku8-fixture.sha256
        )
        python3 - <<'PY'
import hashlib
import json
from pathlib import Path

manifest = json.loads(Path("provenance.json").read_text(encoding="utf-8"))
for name, expected in manifest["files"].items():
    actual = hashlib.sha256(Path(name).read_bytes()).hexdigest()
    if actual != expected:
        raise SystemExit(f"Pinned replay digest mismatch: {name}")
print(f"Verified {len(manifest['files'])} pinned replay inputs")
PY
        ;;
    *)
        printf 'Unknown quality gate: %s\n' "$1" >&2
        exit 2
        ;;
esac
