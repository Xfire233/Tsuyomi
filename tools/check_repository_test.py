# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0

from pathlib import Path
import json
import os
import subprocess
import sys
import tempfile
import unittest

from tools import check_repository


def write_file(root: Path, relative: str, text: str) -> Path:
    path = root / relative
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(text, encoding="utf-8")
    return path


def write_review_policy(root: Path, *, frozen_eink: bool = False) -> Path:
    return write_file(
        root,
        "tools/ui_review/review-policy.json",
        json.dumps({
            "mode": "current-review-mode",
            "phase4Milestone": "Current milestone instructions.",
            "nodeExecution": {"activeStage": "CURRENT_REVIEW_STAGE"},
            "deferredProfiles": [{"profile": "EINK", "status": "FROZEN"}] if frozen_eink else [],
        }),
    )


class RepositoryPolicyTest(unittest.TestCase):
    def test_component_scopes_select_only_the_requested_tree(self) -> None:
        paths = [
            Path("tsuyomi-android/app/src/main/kotlin/App.kt"),
            Path("tsuyomi-protocol/schemas/host-api.json"),
            Path("README.md"),
        ]

        self.assertEqual([paths[0]], check_repository.paths_in_scope(paths, "android"))
        self.assertEqual([paths[1]], check_repository.paths_in_scope(paths, "protocol"))
        self.assertEqual(paths, check_repository.paths_in_scope(paths, "all"))

    def test_only_explicit_public_hxp_fixtures_are_allowed(self) -> None:
        self.assertFalse(
            check_repository.violates_policy(Path("tsuyomi-android/source/extension-testkit/fixtures/wenku8/wenku8-fixture.hxp"))
        )
        self.assertFalse(
            check_repository.violates_policy(Path("tsuyomi-android/source/extension-testkit/fixtures/wenku8/malformed-output-fixture.hxp"))
        )
        self.assertTrue(check_repository.violates_policy(Path("tsuyomi-android/source/extension-testkit/fixtures/other/malformed-output-fixture.hxp")))
        self.assertTrue(check_repository.violates_policy(Path("tsuyomi-android/source/extension-testkit/fixtures/wenku8/private.hxp")))
        self.assertTrue(check_repository.violates_policy(Path("tsuyomi-android/source/extension-testkit/fixtures/other/wenku8-fixture.hxp")))

    def test_public_review_tools_and_evidence_assets_are_allowed(self) -> None:
        for path in (
            "tools/ui_review/review-policy.json",
            "tools/ui_review/review-node-catalog.json",
            "tools/ui_review/r1_change_detection.py",
            "tools/ui_review/r1_report_test.py",
            "tsuyomi-android/tools/Run-Gradle-Low.bat",
            "tsuyomi-android/tools/Run-Gradle-High.bat",
            "tsuyomi-android/docs/phases/PHASE_1/assets/review.png",
            "tsuyomi-android/core/ui/src/screenshotTestDebug/reference/golden.png",
        ):
            with self.subTest(path=path):
                self.assertFalse(check_repository.violates_policy(Path(path)))

    def test_local_agent_and_sensitive_artifacts_are_rejected(self) -> None:
        rejected = [
            Path("tsuyomi-android/.local/report.json"),
            Path("tsuyomi-protocol/AGENTS.md"),
            Path("tsuyomi-protocol/.env.production"),
            Path("tsuyomi-android/release.jks"),
            Path("session.transcript.json"),
        ]

        self.assertTrue(all(check_repository.violates_policy(path) for path in rejected))
        self.assertFalse(check_repository.violates_policy(Path("tsuyomi-protocol/.env.example")))

    def test_retired_android_prototype_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            retired = root / "tsuyomi-android/prototype/ui-atlas"
            retired.mkdir(parents=True)
            settings = root / "tsuyomi-android/settings.gradle.kts"
            settings.write_text('include(":prototype:ui-atlas")', encoding="utf-8")
            source = root / "tsuyomi-android/app/src/main/kotlin/App.kt"
            source.parent.mkdir(parents=True)
            source.write_text("package org.tsuyomi.prototype.app", encoding="utf-8")

            violations = check_repository.retired_android_prototype_violations(root)

        self.assertTrue(any("retired prototype must not exist" in item for item in violations))
        self.assertTrue(any("includes retired prototype module" in item for item in violations))
        self.assertTrue(any("references retired prototype package" in item for item in violations))

    def test_live_repository_has_no_retired_android_prototype(self) -> None:
        self.assertEqual([], check_repository.retired_android_prototype_violations())


class ReviewPolicyTest(unittest.TestCase):
    def test_frozen_eink_profile_rejects_registered_screenshot_evidence(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            write_review_policy(root, frozen_eink=True)
            preview_body = '@Preview(name = "eink")\n@Composable\nfun EInkScreenshot() = Unit'
            preview = write_file(
                root,
                "tsuyomi-android/feature/example/src/screenshotTest/kotlin/EInkPreview.kt",
                "@PreviewTest\n" + preview_body,
            )

            violations = check_repository.android_review_policy_violations(root)
            self.assertEqual(
                [f"{preview.relative_to(root).as_posix()}: registers routine EINK screenshot evidence while EINK is frozen"],
                violations,
            )
            write_review_policy(root)
            self.assertEqual([], check_repository.android_review_policy_violations(root))
            write_review_policy(root, frozen_eink=True)
            preview.write_text(preview_body, encoding="utf-8")
            self.assertEqual([], check_repository.android_review_policy_violations(root))

    def test_frozen_eink_profile_requires_ignored_instrumentation(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            write_review_policy(root, frozen_eink=True)
            test = write_file(
                root,
                "tsuyomi-android/app/src/androidTest/kotlin/EInkJourneyTest.kt",
                "@Test\nfun e_ink_journey() { use(DisplayPreference.EINK) }",
            )

            self.assertEqual(
                [f"{test.relative_to(root).as_posix()}: runs routine EINK instrumentation while EINK is frozen"],
                check_repository.android_review_policy_violations(root),
            )
            test.write_text(
                '@Ignore("frozen profile")\n@Test\nfun e_ink_journey() { use(DisplayPreference.EINK) }',
                encoding="utf-8",
            )
            self.assertEqual([], check_repository.android_review_policy_violations(root))

    def test_missing_public_policy_does_not_fall_back_to_local_copy(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            public = write_review_policy(root)
            write_file(root, ".agents/skills/tsuyomi-android-review/review-policy.json", public.read_text(encoding="utf-8"))
            public.unlink()

            violations = check_repository.android_review_policy_violations(root)
            self.assertEqual(1, len(violations))
            self.assertTrue(violations[0].startswith("tools/ui_review/review-policy.json: cannot read Android review policy:"))

    def test_invalid_public_policy_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            policy_path = write_review_policy(root)
            policy = json.loads(policy_path.read_text(encoding="utf-8"))
            cases = (
                ("{", "invalid policy JSON:"),
                ("[]", "policy must be a JSON object"),
                (json.dumps(policy | {"deferredProfiles": ["EINK"]}), "deferredProfiles must be a list of profile records"),
                (json.dumps(policy | {"nodeExecution": []}), "nodeExecution.activeStage must be a nonempty string"),
            )
            for content, reason in cases:
                with self.subTest(reason=reason):
                    policy_path.write_text(content, encoding="utf-8")
                    violations = check_repository.android_review_policy_violations(root)
                    self.assertEqual(1, len(violations))
                    self.assertTrue(violations[0].startswith(f"tools/ui_review/review-policy.json: {reason}"))

    def test_public_owning_doc_cannot_copy_current_policy_values(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            write_review_policy(root)
            relative = "tsuyomi-android/docs/process/QUALITY_GATES.md"
            values = ("current-review-mode", "Current milestone instructions.", "CURRENT_REVIEW_STAGE")
            write_file(root, relative, "\n".join(values))

            self.assertEqual(
                [f"{relative}: copies dynamic policy value {value!r} from tools/ui_review/review-policy.json" for value in values],
                check_repository.android_review_policy_violations(root),
            )

    def test_obsolete_review_path_is_rejected_in_public_owning_doc(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            write_review_policy(root)
            write_file(root, "CONTRIBUTING.md", "Use `.agents/skills/tsuyomi-android-review/SKILL.md`.\n")
            self.assertEqual(
                ["CONTRIBUTING.md: references obsolete Android review path .agents/skills/tsuyomi-android-review/"],
                check_repository.android_review_policy_violations(root),
            )

    def test_live_repository_review_policy_passes(self) -> None:
        self.assertEqual([], check_repository.android_review_policy_violations())


class DocumentationGovernanceTest(unittest.TestCase):
    def setUp(self) -> None:
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        subprocess.run(["git", "init", "-q", str(self.root)], check=True)
        self.registry = write_file(
            self.root,
            "DOCUMENTATION.md",
            "# Document owners\n"
            "| Document | Role / purpose | Trigger | Method | Scope / exclusions | Completion / stop | Lifecycle |\n"
            "|---|---|---|---|---|---|---|\n"
            "| `DOCUMENTATION.md` | registry | trigger | read | docs | registered | active |\n"
            "| `README.md` | entry | trigger | read | public | oriented | active |\n",
        )
        write_file(self.root, "README.md", "# Public entry point\n")

    def test_registry_layout_is_not_an_authority_constraint(self) -> None:
        self.registry.write_text(
            "### Renamed navigation\n"
            "| Lifecycle | Method | Document | Role / purpose | Scope / exclusions | Trigger | Completion / stop | Notes |\n"
            "|---|---|---|---|---|---|---|---|\n"
            "| active | read | `DOCUMENTATION.md` | registry | docs | trigger | registered | |\n"
            "| active | read | `README.md` | entry | public | trigger | oriented | |\n",
            encoding="utf-8",
        )
        self.assertEqual([], check_repository.documentation_governance_violations(self.root))

    def test_document_requires_all_responsibility_fields(self) -> None:
        fields = ("role / purpose", "trigger", "method", "scope / exclusions", "completion / stop", "lifecycle")
        original = self.registry.read_text(encoding="utf-8")
        row = "| `README.md` | entry | trigger | read | public | oriented | active |"
        for index, field in enumerate(fields, 1):
            with self.subTest(field=field):
                cells = row.split("|")
                cells[index + 1] = " "
                self.registry.write_text(original.replace(row, "|".join(cells)), encoding="utf-8")
                violations = check_repository.documentation_governance_violations(self.root)
                self.assertTrue(any(f"README.md missing responsibility fields: {field}" in item for item in violations))

    def test_missing_named_column_is_not_hidden_by_an_extra_column(self) -> None:
        self.registry.write_text(
            self.registry.read_text(encoding="utf-8").replace("| Completion / stop |", "| Notes |"),
            encoding="utf-8",
        )
        violations = check_repository.documentation_governance_violations(self.root)
        self.assertTrue(any("README.md missing responsibility fields: completion / stop" in item for item in violations))

    def test_unregistered_document_is_rejected(self) -> None:
        write_file(self.root, "tsuyomi-android/docs/design/NEW.md", "# Unregistered\n")
        violations = check_repository.documentation_governance_violations(self.root)
        self.assertEqual(["tsuyomi-android/docs/design/NEW.md: document is not registered in DOCUMENTATION.md"], violations)

    def test_duplicate_document_responsibility_is_rejected(self) -> None:
        self.registry.write_text(
            self.registry.read_text(encoding="utf-8") + "| `README.md` | entry | trigger | read | public | oriented | active |\n",
            encoding="utf-8",
        )
        violations = check_repository.documentation_governance_violations(self.root)
        self.assertEqual(["README.md: document has 2 responsibility rows"], violations)

    def test_registered_local_document_is_rejected_even_if_retained(self) -> None:
        self.registry.write_text(
            self.registry.read_text(encoding="utf-8") + "| `TOOLING.md` | local | trigger | read | private | complete | active |\n",
            encoding="utf-8",
        )
        expected = ["DOCUMENTATION.md: registered document is local-only: TOOLING.md"]
        self.assertEqual(expected, check_repository.documentation_governance_violations(self.root))
        write_file(self.root, "TOOLING.md", "# Local setup\n")
        self.assertEqual(expected, check_repository.documentation_governance_violations(self.root))

    def test_live_repository_documentation_governance_passes(self) -> None:
        self.assertEqual([], check_repository.documentation_governance_violations())

    def test_ignored_local_setup_changes_nothing_until_force_added(self) -> None:
        repo = check_repository.REPO_ROOT
        for relative in (".gitignore", "tsuyomi-android/.gitignore", "tools/check_repository.py"):
            write_file(self.root, relative, (repo / relative).read_text(encoding="utf-8"))
        for name in ("Run-Gradle-Low.bat", "Run-Gradle-High.bat"):
            relative = f"tsuyomi-android/tools/{name}"
            write_file(self.root, relative, (repo / relative).read_text(encoding="utf-8"))
        write_review_policy(self.root)
        env = {key: value for key, value in os.environ.items() if key not in {"GITHUB_EVENT_PATH", "GITHUB_BASE_REF"}}

        def check() -> subprocess.CompletedProcess[str]:
            return subprocess.run(
                [sys.executable, "tools/check_repository.py"],
                cwd=self.root,
                env=env,
                capture_output=True,
                text=True,
                encoding="utf-8",
            )

        clean = check()
        self.assertEqual(0, clean.returncode, clean.stderr)

        local_files = {
            "AGENTS.md": "# Local session rules\n",
            "CLAUDE.md": "# Local assistant rules\n",
            "TOOLING.md": "Not a public tooling registry.\n",
            "WORKSPACE.md": "CURRENT_REVIEW_STAGE\n",
            ".agents/skills/tsuyomi-android-review/SKILL.md": "current-review-mode\n",
            ".agents/skills/tsuyomi-android-review/review-policy.json": "not JSON\n",
            ".omp/session.json": "{}\n",
            ".mnemopi/snapshot.json": "{}\n",
            ".mcp.local.json": "{}\n",
            ".smell-check.toml": "# Local setup\n",
            ".vscode/settings.json": "{}\n",
            "Tsuyomi.code-workspace": "{}\n",
            "tsuyomi-android/PowerShellEditorServices.json": "{}\n",
            "tsuyomi-android/.run/Tsuyomi - Fast App Compile.run.xml": "<configuration />\n",
            "tsuyomi-android/tools/Doctor.ps1": "# Local helper\n",
            "tsuyomi-android/tools/avd/Create-ReviewAvds.ps1": "# Local helper\n",
            "tsuyomi-android/tools/avd/Start-CanonicalAvd.ps1": "# Local helper\n",
            "tsuyomi-android/docs/verification/review.prompt.md": "# Local review prompt\n",
            "tsuyomi-android/reports/window.xml": "<window />\n",
            "tsuyomi-android/app/test-results/results.xml": "<testsuite />\n",
            "artifacts/receipt.json": "{}\n",
            "tsuyomi-android/screenshots/window.png": "local screenshot\n",
            "review.transcript.json": "{}\n",
        }
        for relative, text in local_files.items():
            write_file(self.root, relative, text)
        retained = check()
        self.assertEqual(0, retained.returncode, retained.stderr)
        self.assertEqual(clean.stdout, retained.stdout)

        subprocess.run(["git", "add", "--force", "--", *local_files], cwd=self.root, check=True)
        forced = check()
        self.assertEqual(1, forced.returncode, forced.stderr)
        self.assertEqual(
            ["Forbidden repository artifacts in scope all:", *(f"- {relative}" for relative in sorted(local_files))],
            forced.stderr.splitlines(),
        )


class GradleResourceRunnerTest(unittest.TestCase):
    def test_high_runner_requires_parallel_mode(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            low = "tsuyomi-android/tools/Run-Gradle-Low.bat"
            high = "tsuyomi-android/tools/Run-Gradle-High.bat"
            repo = check_repository.REPO_ROOT
            write_file(root, low, (repo / low).read_text(encoding="utf-8"))
            write_file(root, high, (repo / high).read_text(encoding="utf-8").replace("--parallel", ""))
            self.assertEqual(
                [f"{high}: missing required resource mode marker --parallel"],
                check_repository.gradle_resource_runner_violations(root),
            )


class CommitAttributionTest(unittest.TestCase):
    def test_automated_attribution_trailer_is_rejected(self) -> None:
        self.assertTrue(
            check_repository.automated_attribution_in(
                "fix: something\n\nCo-authored-by: CommandCodeBot <noreply@commandcode.ai>\n"
            )
        )
        self.assertTrue(
            check_repository.automated_attribution_in(
                "Co-authored-by: commandcodebot <noreply@commandcode.ai>"
            )
        )
        self.assertFalse(
            check_repository.automated_attribution_in(
                "fix: something\n\nCo-authored-by: Char Siu <zyb2333@qq.com>\n"
            )
        )
        self.assertFalse(check_repository.automated_attribution_in("fix: something"))
        self.assertFalse(
            check_repository.automated_attribution_in("docs: record that commandcode was removed")
        )

    def test_commit_range_resolution_uses_the_ci_environment(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            event = Path(directory) / "event.json"
            event.write_text(
                json.dumps({"pull_request": {"base": {"sha": "a" * 40}}}), encoding="utf-8"
            )
            self.assertEqual(
                "a" * 40 + "..HEAD",
                check_repository.commit_range_from_environment({"GITHUB_EVENT_PATH": str(event)}),
            )
        self.assertEqual(
            "origin/main..HEAD",
            check_repository.commit_range_from_environment({"GITHUB_BASE_REF": "main"}),
        )
        self.assertIsNone(check_repository.commit_range_from_environment({}))

    def test_only_commits_inside_the_range_are_checked(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            subprocess.run(["git", "init", "-q", str(root)], check=True)
            for key, value in (("user.email", "t@example.com"), ("user.name", "T")):
                subprocess.run(["git", "-C", str(root), "config", key, value], check=True)
            (root / "a.txt").write_text("a", encoding="utf-8")
            subprocess.run(["git", "-C", str(root), "add", "a.txt"], check=True)
            subprocess.run(["git", "-C", str(root), "commit", "-q", "-m", "first"], check=True)
            base = subprocess.run(
                ["git", "-C", str(root), "rev-parse", "HEAD"],
                check=True,
                capture_output=True,
            ).stdout.decode().strip()
            (root / "b.txt").write_text("b", encoding="utf-8")
            subprocess.run(["git", "-C", str(root), "add", "b.txt"], check=True)
            subprocess.run(
                [
                    "git", "-C", str(root), "commit", "-q",
                    "-m", "second",
                    "-m", "Co-authored-by: CommandCodeBot <noreply@commandcode.ai>",
                ],
                check=True,
            )

            violations = check_repository.automated_attribution_violations(f"{base}..HEAD", root)

            self.assertEqual(1, len(violations))
            self.assertEqual([], check_repository.automated_attribution_violations("HEAD..HEAD", root))
            self.assertEqual([], check_repository.automated_attribution_violations(None, root))


if __name__ == "__main__":
    unittest.main()
