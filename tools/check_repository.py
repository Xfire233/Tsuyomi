# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0

from __future__ import annotations

import argparse
import json
import os
import re
from pathlib import Path
import subprocess
import sys
from typing import Iterable, Mapping

REPO_ROOT = Path(__file__).resolve().parents[1]
DOCUMENTATION_PATH = Path("DOCUMENTATION.md")
REVIEW_POLICY_PATH = Path("tools/ui_review/review-policy.json")
GRADLE_RESOURCE_RUNNERS = (
    (
        Path("tsuyomi-android/tools/Run-Gradle-Low.bat"),
        ("--max-workers=2", "--no-parallel", "--no-daemon", "resource mode: LOW"),
    ),
    (
        Path("tsuyomi-android/tools/Run-Gradle-High.bat"),
        ("NUMBER_OF_PROCESSORS", "--parallel", "resource mode: HIGH"),
    ),
)
DOCUMENTATION_RESOURCE_FIELDS = (
    "role / purpose",
    "trigger",
    "method",
    "scope / exclusions",
    "completion / stop",
    "lifecycle",
)
REVIEW_POLICY_DOCS = (
    Path("CONTRIBUTING.md"),
    DOCUMENTATION_PATH,
    Path("tsuyomi-android/docs/process/QUALITY_GATES.md"),
    Path("tsuyomi-android/docs/verification/AVD_MATRIX.md"),
    Path("tsuyomi-android/docs/design/UI_ATLAS.md"),
)
SCOPE_ROOTS = {
    "all": None,
    "android": Path("tsuyomi-android"),
    "protocol": Path("tsuyomi-protocol"),
}
FORBIDDEN_PARTS = {
    "build",
    "dist",
    "coverage",
    "reports",
    "test-results",
    "artifacts",
    "screenshots",
    "node_modules",
    ".gradle",
    ".kotlin",
    ".idea",
    ".fleet",
    ".run",
    ".vscode",
    ".externalNativeBuild",
    ".cxx",
    ".local",
    ".claude",
    ".smell-check",
    ".ai",
    ".agents",
    ".cursor",
    ".windsurf",
    ".codex",
    ".gemini",
    ".opencode",
    ".omp",
    ".mnemopi",
}
FORBIDDEN_NAMES = {
    "local.properties",
    "keystore.properties",
    ".mcp.json",
    ".mcp.local.json",
    ".smell-check.toml",
    ".cursorrules",
    ".windsurfrules",
    "AGENTS.md",
    "AGENTS.local.md",
    "CLAUDE.md",
    "CLAUDE.local.md",
    "GEMINI.md",
    "GEMINI.local.md",
    "PowerShellEditorServices.json",
    "g",
    "id_rsa",
    "id_ed25519",
}
FORBIDDEN_SUFFIXES = {
    ".code-workspace",
    ".iml",
    ".hprof",
    ".jks",
    ".keystore",
    ".p12",
    ".pem",
    ".key",
    ".apk",
    ".aab",
    ".hxp",
    ".bundle",
    ".log",
    ".trace",
}
FORBIDDEN_LOCAL_PATHS = {
    Path("TOOLING.md"),
    Path("WORKSPACE.md"),
    Path("tsuyomi-android/tools/Doctor.ps1"),
    Path("tsuyomi-android/tools/avd/Create-ReviewAvds.ps1"),
    Path("tsuyomi-android/tools/avd/Start-CanonicalAvd.ps1"),
}

PUBLIC_HXP_FIXTURES = frozenset({
    Path("tsuyomi-android/source/extension-testkit/fixtures/wenku8/wenku8-fixture.hxp"),
    Path("tsuyomi-android/source/extension-testkit/fixtures/wenku8/malformed-output-fixture.hxp"),
})

RETIRED_ANDROID_PROTOTYPE = Path("tsuyomi-android/prototype/ui-atlas")
RETIRED_ANDROID_PACKAGE = "org.tsuyomi.prototype"


def retired_android_prototype_violations(repo_root: Path = REPO_ROOT) -> list[str]:
    violations: list[str] = []
    retired_root = repo_root / RETIRED_ANDROID_PROTOTYPE
    if retired_root.exists():
        violations.append(f"{RETIRED_ANDROID_PROTOTYPE.as_posix()}: retired prototype must not exist")

    settings_path = repo_root / "tsuyomi-android/settings.gradle.kts"
    if settings_path.is_file() and ":prototype:ui-atlas" in settings_path.read_text(
        encoding="utf-8", errors="ignore"
    ):
        violations.append("tsuyomi-android/settings.gradle.kts: includes retired prototype module")

    android_root = repo_root / "tsuyomi-android"
    if android_root.is_dir():
        for path in android_root.rglob("*"):
            if not path.is_file() or path.suffix not in {".kt", ".java", ".kts", ".xml"}:
                continue
            relative = path.relative_to(android_root)
            if any(part in FORBIDDEN_PARTS or part == "docs" for part in relative.parts):
                continue
            if RETIRED_ANDROID_PACKAGE in path.read_text(encoding="utf-8", errors="ignore"):
                violations.append(
                    f"{path.relative_to(repo_root).as_posix()}: references retired prototype package"
                )
    return violations


def _frozen_profile_screenshot_violations(repo_root: Path) -> list[str]:
    violations: list[str] = []
    android_root = repo_root / "tsuyomi-android"
    if not android_root.is_dir():
        return violations
    for path in android_root.rglob("*.kt"):
        relative = path.relative_to(android_root)
        if "screenshotTest" not in relative.parts or any(
            part in FORBIDDEN_PARTS for part in relative.parts
        ):
            continue
        for block in path.read_text(encoding="utf-8", errors="ignore").split("\n\n"):
            if "@PreviewTest" in block and "eink" in block.lower():
                relative_path = path.relative_to(repo_root).as_posix()
                violations.append(
                    f"{relative_path}: registers routine EINK screenshot evidence while EINK is frozen"
                )
                break
    return violations


def _frozen_profile_instrumentation_violations(repo_root: Path) -> list[str]:
    violations: list[str] = []
    android_root = repo_root / "tsuyomi-android"
    if not android_root.is_dir():
        return violations
    for path in android_root.rglob("*.kt"):
        relative = path.relative_to(android_root)
        if (
            relative.parts[0] != "app"
            or "androidTest" not in relative.parts
            or any(part in FORBIDDEN_PARTS for part in relative.parts)
        ):
            continue
        for block in path.read_text(encoding="utf-8", errors="ignore").split("\n\n"):
            explicit_eink = (
                "DisplayPreference.EINK" in block
                or "DisplayProfile.EINK" in block
                or re.search(r"fun\s+e_?ink", block, re.IGNORECASE) is not None
            )
            if "@Test" in block and explicit_eink and "@Ignore" not in block:
                relative_path = path.relative_to(repo_root).as_posix()
                violations.append(
                    f"{relative_path}: runs routine EINK instrumentation while EINK is frozen"
                )
                break
    return violations


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Reject local or sensitive repository artifacts")
    parser.add_argument("--scope", choices=tuple(SCOPE_ROOTS), default="all")
    parser.add_argument(
        "--commit-range",
        default=None,
        help="Revision range whose commit messages must reject automated attribution, for example BASE..HEAD.",
    )
    return parser.parse_args(argv)


AUTOMATED_ATTRIBUTION_TRAILER = re.compile(r"^co-authored-by:[^\n]*commandcode", re.IGNORECASE | re.MULTILINE)


def automated_attribution_in(message: str) -> bool:
    return bool(AUTOMATED_ATTRIBUTION_TRAILER.search(message))


def commit_range_from_environment(environment: Mapping[str, str]) -> str | None:
    """Resolve the revision range a protected check owns, or None when it is unavailable."""
    event_path = environment.get("GITHUB_EVENT_PATH")
    if event_path and Path(event_path).is_file():
        try:
            event = json.loads(Path(event_path).read_text(encoding="utf-8"))
        except (OSError, ValueError):
            event = {}
        candidates = (
            event.get("pull_request", {}).get("base", {}).get("sha"),
            event.get("before"),
        )
        for candidate in candidates:
            if isinstance(candidate, str) and candidate and set(candidate) != {"0"}:
                return f"{candidate}..HEAD"
    base_ref = environment.get("GITHUB_BASE_REF")
    if base_ref:
        return f"origin/{base_ref}..HEAD"
    return None


def commit_messages(range_spec: str, repo_root: Path = REPO_ROOT) -> list[tuple[str, str]]:
    result = subprocess.run(
        ["git", "-C", str(repo_root), "log", "-z", "--format=%H%x00%B", range_spec],
        check=True,
        capture_output=True,
    )
    fields = result.stdout.decode("utf-8", errors="replace").split("\0")
    return [
        (fields[index].strip(), fields[index + 1])
        for index in range(0, len(fields) - 1, 2)
        if fields[index].strip()
    ]


def automated_attribution_violations(range_spec: str | None, repo_root: Path = REPO_ROOT) -> list[str]:
    if not range_spec:
        return []
    return [
        revision
        for revision, message in commit_messages(range_spec, repo_root)
        if automated_attribution_in(message)
    ]


def git_visible_paths(repo_root: Path = REPO_ROOT) -> list[Path]:
    result = subprocess.run(
        ["git", "-C", str(repo_root), "ls-files", "--cached", "--others", "--exclude-standard", "-z"],
        check=True,
        capture_output=True,
    )
    return [Path(value.decode("utf-8")) for value in result.stdout.split(b"\0") if value]


def paths_in_scope(paths: Iterable[Path], scope: str) -> list[Path]:
    root = SCOPE_ROOTS[scope]
    if root is None:
        return list(paths)
    return [path for path in paths if path.is_relative_to(root)]


def is_public_hxp_fixture(path: Path) -> bool:
    return path in PUBLIC_HXP_FIXTURES


def violates_policy(path: Path) -> bool:
    return (
        any(part in FORBIDDEN_PARTS for part in path.parts)
        or path in FORBIDDEN_LOCAL_PATHS
        or path.name in FORBIDDEN_NAMES
        or (path.suffix.lower() in FORBIDDEN_SUFFIXES and not is_public_hxp_fixture(path))
        or path.name.endswith((".prompt.md", ".run.xml"))
        or ".transcript." in path.name
        or (path.name.startswith(".env") and path.name != ".env.example")
    )


def documentation_inventory_paths(repo_root: Path, paths: Iterable[Path]) -> list[Path]:
    direct_roots = {
        Path("."),
        Path("tsuyomi-android"),
        Path("tsuyomi-protocol"),
        Path("tsuyomi-android/source/quickjs-runtime/src/main/cpp/quickjs-ng"),
    }
    recursive_roots = (Path(".github"), Path("tsuyomi-android/docs"), Path("tsuyomi-protocol/docs"))
    return sorted(
        (
            path for path in paths
            if path.suffix == ".md"
            and (path.parent in direct_roots or any(path.is_relative_to(root) for root in recursive_roots))
            and not violates_policy(path)
            and (repo_root / path).is_file()
        ),
        key=lambda path: path.as_posix(),
    )


def markdown_document_records(text: str) -> list[dict[str, str]]:
    """Read document responsibility tables by named fields, independent of their headings."""
    records: list[dict[str, str]] = []
    headers: list[str] = []
    lines = text.splitlines()
    for index, line in enumerate(lines):
        stripped = line.strip()
        if not stripped.startswith("|"):
            continue
        cells = [cell.strip() for cell in re.split(r"(?<!\\)\|", stripped.strip("|"))]
        normalized = [" ".join(cell.casefold().split()) for cell in cells]
        next_line = lines[index + 1].strip() if index + 1 < len(lines) else ""
        if re.fullmatch(r"\|[\s:|\-]+\|", next_line):
            headers = (
                normalized
                if "document" in normalized and any(field in normalized for field in DOCUMENTATION_RESOURCE_FIELDS)
                else []
            )
            continue
        if not headers or all(re.fullmatch(r":?-+:?", cell) for cell in cells):
            continue
        # Keep missing values empty so responsibility validation reports them;
        # additional named columns are permitted without changing the checker.
        record = {header: cells[index] if index < len(cells) else "" for index, header in enumerate(headers)}
        records.append(record)
    return records


def documentation_governance_violations(
    repo_root: Path = REPO_ROOT, *, candidate_paths: Iterable[Path] | None = None
) -> list[str]:
    registry_path = repo_root / DOCUMENTATION_PATH
    try:
        registry_text = registry_path.read_text(encoding="utf-8")
    except OSError as error:
        return [f"{DOCUMENTATION_PATH.as_posix()}: cannot read documentation registry: {error}"]

    public_files = set(git_visible_paths(repo_root) if candidate_paths is None else candidate_paths)
    violations: list[str] = []
    document_rows: dict[str, list[dict[str, str]]] = {}
    for record in markdown_document_records(registry_text):
        path_cell = record["document"]
        match = re.fullmatch(r"`([^`]+)`", path_cell)
        if match is None:
            violations.append(f"{DOCUMENTATION_PATH.as_posix()}: malformed document path cell {path_cell!r}")
            continue
        relative_text = match.group(1)
        document_rows.setdefault(relative_text, []).append(record)
        missing = [field for field in DOCUMENTATION_RESOURCE_FIELDS if not record.get(field, "").strip()]
        if missing:
            violations.append(
                f"{DOCUMENTATION_PATH.as_posix()}: {relative_text} missing responsibility fields: {', '.join(missing)}"
            )
        relative = Path(relative_text)
        if violates_policy(relative):
            violations.append(f"{DOCUMENTATION_PATH.as_posix()}: registered document is local-only: {relative_text}")
        elif relative not in public_files or not (repo_root / relative).is_file():
            violations.append(f"{DOCUMENTATION_PATH.as_posix()}: registered document is not a public file: {relative_text}")

    for relative_text, rows in document_rows.items():
        if len(rows) > 1:
            violations.append(f"{relative_text}: document has {len(rows)} responsibility rows")
    for relative in documentation_inventory_paths(repo_root, public_files):
        if relative.as_posix() not in document_rows:
            violations.append(f"{relative.as_posix()}: document is not registered in {DOCUMENTATION_PATH.as_posix()}")
    return violations


def gradle_resource_runner_violations(repo_root: Path = REPO_ROOT) -> list[str]:
    violations: list[str] = []
    for relative_runner_path, required_markers in GRADLE_RESOURCE_RUNNERS:
        resource_runner_path = repo_root / relative_runner_path
        try:
            resource_runner_text = resource_runner_path.read_text(encoding="utf-8")
        except OSError as error:
            violations.append(
                f"{relative_runner_path.as_posix()}: cannot read Gradle resource mode runner: {error}"
            )
            continue
        for marker in required_markers:
            if marker not in resource_runner_text:
                violations.append(
                    f"{relative_runner_path.as_posix()}: missing required resource mode marker {marker}"
                )

    return violations


def android_review_policy_violations(repo_root: Path = REPO_ROOT) -> list[str]:
    policy_label = REVIEW_POLICY_PATH.as_posix()
    try:
        policy = json.loads((repo_root / REVIEW_POLICY_PATH).read_text(encoding="utf-8"))
    except OSError as error:
        return [f"{policy_label}: cannot read Android review policy: {error}"]
    except (UnicodeDecodeError, json.JSONDecodeError) as error:
        return [f"{policy_label}: invalid policy JSON: {error}"]
    if not isinstance(policy, dict):
        return [f"{policy_label}: policy must be a JSON object"]

    deferred = policy.get("deferredProfiles")
    if not isinstance(deferred, list) or any(
        not isinstance(item, dict)
        or not isinstance(item.get("profile"), str)
        or not item["profile"].strip()
        or ("status" in item and not isinstance(item["status"], str))
        for item in deferred
    ):
        return [f"{policy_label}: deferredProfiles must be a list of profile records"]

    node_execution = policy.get("nodeExecution")
    dynamic_values = {
        "mode": policy.get("mode"),
        "phase4Milestone": policy.get("phase4Milestone"),
        "nodeExecution.activeStage": node_execution.get("activeStage") if isinstance(node_execution, dict) else None,
    }
    for field, value in dynamic_values.items():
        if not isinstance(value, str) or not value.strip():
            return [f"{policy_label}: {field} must be a nonempty string"]

    violations: list[str] = []
    obsolete_roots = (".agents/skills/tsuyomi-android-review/", "tools/skills/tsuyomi-android-review/")
    for relative in REVIEW_POLICY_DOCS:
        path = repo_root / relative
        if not path.is_file():
            continue
        text = path.read_text(encoding="utf-8")
        for obsolete in obsolete_roots:
            if obsolete in text:
                violations.append(f"{relative.as_posix()}: references obsolete Android review path {obsolete}")
        for value in dynamic_values.values():
            if value in text:
                violations.append(f"{relative.as_posix()}: copies dynamic policy value {value!r} from {policy_label}")

    if any(item["profile"] == "EINK" and item.get("status") == "FROZEN" for item in deferred):
        violations.extend(_frozen_profile_screenshot_violations(repo_root))
        violations.extend(_frozen_profile_instrumentation_violations(repo_root))
    return violations


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    candidate_paths = git_visible_paths()
    paths = paths_in_scope(candidate_paths, args.scope)
    artifact_violations = sorted(path.as_posix() for path in paths if violates_policy(path))
    gradle_violations = gradle_resource_runner_violations()
    documentation_violations = documentation_governance_violations(candidate_paths=candidate_paths)
    prototype_violations = retired_android_prototype_violations()
    review_policy_violations = android_review_policy_violations()
    commit_range = args.commit_range or commit_range_from_environment(os.environ)
    attribution_violations = automated_attribution_violations(commit_range)
    if (
        artifact_violations
        or gradle_violations
        or documentation_violations
        or prototype_violations
        or review_policy_violations
        or attribution_violations
    ):
        if artifact_violations:
            print(f"Forbidden repository artifacts in scope {args.scope}:", file=sys.stderr)
            for violation in artifact_violations:
                print(f"- {violation}", file=sys.stderr)
        if gradle_violations:
            print("Gradle resource runner violations:", file=sys.stderr)
            for violation in gradle_violations:
                print(f"- {violation}", file=sys.stderr)
        if documentation_violations:
            print("Documentation governance violations:", file=sys.stderr)
            for violation in documentation_violations:
                print(f"- {violation}", file=sys.stderr)
        if prototype_violations:
            print("Retired Android prototype violations:", file=sys.stderr)
            for violation in prototype_violations:
                print(f"- {violation}", file=sys.stderr)
        if review_policy_violations:
            print("Android review policy violations:", file=sys.stderr)
            for violation in review_policy_violations:
                print(f"- {violation}", file=sys.stderr)
        if attribution_violations:
            print(f"Automated attribution in {commit_range}:", file=sys.stderr)
            for violation in attribution_violations:
                print(f"- {violation}", file=sys.stderr)
        return 1
    print(f"Repository artifact policy passed for {len(paths)} candidate files in scope {args.scope}.")
    print("Gradle resource runner policy passed.")
    print("Documentation governance policy passed.")
    print("Retired Android prototype policy passed.")
    print("Android review policy passed.")
    print(
        "Automated attribution policy passed."
        if commit_range
        else "Automated attribution policy skipped: no commit range was provided."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
