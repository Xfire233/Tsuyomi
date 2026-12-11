# SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
# SPDX-License-Identifier: Apache-2.0

from pathlib import Path
import json
import subprocess
import tempfile
import unittest

from tools import check_repository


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

    def test_versioned_project_skills_are_the_only_agents_exception(self) -> None:
        self.assertFalse(
            check_repository.violates_policy(Path(".agents/skills/tsuyomi-android-review/SKILL.md"))
        )
        self.assertTrue(check_repository.violates_policy(Path(".agents/session.json")))
        self.assertTrue(
            check_repository.violates_policy(Path(".agents/skills/example/node_modules/dependency.js"))
        )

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

    def test_frozen_eink_profile_rejects_registered_screenshot_evidence(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            policy = root / ".agents/skills/tsuyomi-android-review/review-policy.json"
            policy.parent.mkdir(parents=True)
            policy.write_text(
                json.dumps({"deferredProfiles": [{"profile": "EINK", "status": "FROZEN"}]}),
                encoding="utf-8",
            )
            preview = root / "tsuyomi-android/feature/example/src/screenshotTest/kotlin/EInkPreview.kt"
            preview.parent.mkdir(parents=True)
            preview.write_text(
                '@PreviewTest\n@Preview(name = "eink")\n@Composable\nfun EInkScreenshot() = Unit',
                encoding="utf-8",
            )

            violations = check_repository.frozen_profile_screenshot_violations(root)
            preview.write_text(
                '@Preview(name = "eink")\n@Composable\nfun EInkScreenshot() = Unit',
                encoding="utf-8",
            )
            restored = check_repository.frozen_profile_screenshot_violations(root)

        self.assertEqual(1, len(violations))
        self.assertEqual([], restored)

    def test_live_repository_has_no_frozen_profile_screenshot_evidence(self) -> None:
        self.assertEqual([], check_repository.frozen_profile_screenshot_violations())

    def test_frozen_eink_profile_requires_ignored_instrumentation(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            policy = root / ".agents/skills/tsuyomi-android-review/review-policy.json"
            policy.parent.mkdir(parents=True)
            policy.write_text(
                json.dumps({"deferredProfiles": [{"profile": "EINK", "status": "FROZEN"}]}),
                encoding="utf-8",
            )
            test = root / "tsuyomi-android/app/src/androidTest/kotlin/EInkJourneyTest.kt"
            test.parent.mkdir(parents=True)
            test.write_text(
                "@Test\nfun e_ink_journey() { use(DisplayPreference.EINK) }",
                encoding="utf-8",
            )

            violations = check_repository.frozen_profile_instrumentation_violations(root)
            test.write_text(
                '@Ignore("frozen profile")\n@Test\nfun e_ink_journey() { use(DisplayPreference.EINK) }',
                encoding="utf-8",
            )
            ignored = check_repository.frozen_profile_instrumentation_violations(root)

        self.assertEqual(1, len(violations))
        self.assertEqual([], ignored)

    def test_live_repository_has_no_frozen_profile_instrumentation(self) -> None:
        self.assertEqual([], check_repository.frozen_profile_instrumentation_violations())

class ToolingGovernanceTest(unittest.TestCase):
    @staticmethod
    def resource_row(resource: str, owner: str = "owner") -> str:
        return (
            f"| `{resource}` | {owner} | trigger | preconditions | method | output | "
            "exclude | fallback | health | scope | complete |"
        )

    def create_valid_registry(self, root: Path) -> Path:
        tooling = root / "TOOLING.md"
        native_rows = tuple(self.resource_row(resource) for resource in check_repository.TOOLING_NATIVE_RESOURCES)
        skill_rows = (
            *(self.resource_row(resource) for resource in check_repository.TOOLING_USER_SKILLS),
            self.resource_row("example", "Project: `.agents/skills/example`"),
        )
        mcp_rows = tuple(self.resource_row(resource) for resource in check_repository.TOOLING_MCP_RESOURCES)
        tooling.write_text(
            "\n".join(
                (
                    "# Integration registry",
                    "## Built-ins",
                    "| Resource | Owner | Trigger | Preconditions | Method | Output | Do not use | Fallback | Health check | Scope | Completion |",
                    "|---|---|---|---|---|---|---|---|---|---|---|",
                    *native_rows,
                    "## Capabilities",
                    "| Skill | Owner | Trigger | Preconditions | Method | Output | Do not use | Fallback | Health check | Scope | Completion |",
                    "|---|---|---|---|---|---|---|---|---|---|---|",
                    *skill_rows,
                    "## Servers",
                    "| Server | Owner/state | Trigger | Preconditions | Method | Output | Do not use | Fallback | Health check | Scope | Completion |",
                    "|---|---|---|---|---|---|---|---|---|---|---|",
                    *mcp_rows,
                )
            ),
            encoding="utf-8",
        )
        documentation = root / "DOCUMENTATION.md"
        document_rows = (
            "| `TOOLING.md` | purpose | trigger | method | scope | complete | active |",
            "| `DOCUMENTATION.md` | purpose | trigger | method | scope | complete | active |",
            "| `.agents/skills/example/SKILL.md` | purpose | trigger | method | scope | complete | active |",
        )
        documentation.write_text(
            "\n".join(
                (
                    "# Document owners",
                    "| Document | Role / purpose | Trigger | Method | Scope / exclusions | Completion / stop | Lifecycle |",
                    "|---|---|---|---|---|---|---|",
                    *document_rows,
                )
            ),
            encoding="utf-8",
        )
        skill = root / ".agents" / "skills" / "example" / "SKILL.md"
        skill.parent.mkdir(parents=True)
        skill.write_text(
            "---\nname: example\ndescription: Example.\n---\n"
            "## When to use\nUse it.\n## Do not use\nDo not misuse it.\n"
            "## Required inputs\nRead inputs.\n",
            encoding="utf-8",
        )
        (skill.parent / "review-policy.json").write_text(
            json.dumps(
                {
                    "mode": "runtime-mode",
                    "phase4Milestone": "runtime milestone",
                    "nodeExecution": {"activeStage": "RUNTIME_STAGE"},
                }
            ),
            encoding="utf-8",
        )
        for relative_runner_path, required_markers in check_repository.GRADLE_RESOURCE_RUNNERS:
            resource_runner = root / relative_runner_path
            resource_runner.parent.mkdir(parents=True, exist_ok=True)
            resource_runner.write_text("\n".join(required_markers), encoding="utf-8")
        return skill

    def test_valid_project_skill_registry_passes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            self.assertEqual([], check_repository.tooling_governance_violations(root))

    def test_gradle_resource_runner_requires_both_modes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            high_runner_path, _ = check_repository.GRADLE_RESOURCE_RUNNERS[1]
            runner = root / high_runner_path
            runner.write_text(
                runner.read_text(encoding="utf-8").replace("--parallel", ""),
                encoding="utf-8",
            )
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(any("missing required resource mode marker" in violation for violation in violations))

    def test_each_tool_family_requires_its_canonical_record(self) -> None:
        for resource, family in (("read", "native tool"), ("android-cli", "Skill"), ("context7", "MCP")):
            with self.subTest(resource=resource):
                with tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    self.create_valid_registry(root)
                    tooling = root / "TOOLING.md"
                    tooling.write_text(
                        tooling.read_text(encoding="utf-8").replace(self.resource_row(resource), ""),
                        encoding="utf-8",
                    )
                    violations = check_repository.tooling_governance_violations(root)
                    self.assertTrue(any(f"`{resource}` is missing its {family} record" in item for item in violations))

    def test_resource_requires_every_responsibility_field(self) -> None:
        fields = ("owner", "trigger", "preconditions", "method", "output", "do not use", "fallback", "health check", "scope", "completion")
        for resource in ("read", "android-cli", "context7"):
            for index, field in enumerate(fields, 1):
                with self.subTest(resource=resource, field=field):
                    with tempfile.TemporaryDirectory() as directory:
                        root = Path(directory)
                        self.create_valid_registry(root)
                        tooling = root / "TOOLING.md"
                        row = self.resource_row(resource)
                        cells = row.split("|")
                        cells[index + 1] = " "
                        tooling.write_text(tooling.read_text(encoding="utf-8").replace(row, "|".join(cells)), encoding="utf-8")
                        violations = check_repository.tooling_governance_violations(root)
                        self.assertTrue(any(f"`{resource}`" in item and f"record is incomplete: {field}" in item for item in violations))

    def test_new_resource_needs_only_one_complete_record(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            tooling = root / "TOOLING.md"
            row = self.resource_row("new-capability")
            tooling.write_text(tooling.read_text(encoding="utf-8") + "\n" + row, encoding="utf-8")
            self.assertEqual([], check_repository.tooling_governance_violations(root))
            tooling.write_text(tooling.read_text(encoding="utf-8").replace(row, row.replace("| scope | complete |", "| scope | |")), encoding="utf-8")
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(any("`new-capability` MCP record is incomplete: completion" in item for item in violations))

    def test_duplicate_resource_records_are_rejected_across_families(self) -> None:
        for resource in ("read", "android-cli", "context7", "example"):
            with self.subTest(resource=resource):
                with tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    self.create_valid_registry(root)
                    tooling = root / "TOOLING.md"
                    tooling.write_text(tooling.read_text(encoding="utf-8") + "\n" + self.resource_row(resource), encoding="utf-8")
                    violations = check_repository.tooling_governance_violations(root)
                    self.assertTrue(any(f"`{resource}` has 2 canonical resource records" in item for item in violations))

    def test_registry_layout_is_not_an_authority_constraint(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            for filename in ("TOOLING.md", "DOCUMENTATION.md"):
                path = root / filename
                changed = []
                for line in path.read_text(encoding="utf-8").splitlines():
                    if line.startswith("#"):
                        changed.append("### Renamed navigation")
                    elif line.startswith("|"):
                        cells = [cell.strip() for cell in line.strip("|").split("|")]
                        # Move the identity column, reorder responsibility fields,
                        # and permit an extra, optionally empty metadata column.
                        cells = list(reversed(cells))
                        extra = "---" if set(cells) == {"---"} else "Notes" if cells[-1] in {"Resource", "Skill", "Server", "Document"} else ""
                        changed.append("| " + " | ".join((*cells, extra)) + " |")
                    else:
                        changed.append(line)
                path.write_text("\n".join(changed), encoding="utf-8")
            self.assertEqual([], check_repository.tooling_governance_violations(root))
            self.assertEqual([], check_repository.documentation_governance_violations(root))

    def test_canonical_locations_table_is_not_a_responsibility_registry(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            tooling = root / "TOOLING.md"
            locations = "\n".join(
                (
                    "## Installation locations",
                    "| Resource | User scope | Tsuyomi project scope | Rule |",
                    "|---|---|---|---|",
                    "| Session instructions | user instructions | project instructions | Durable project rules stay versioned |",
                    "| Skills | user Skills | project Skills | One canonical directory |",
                    "| MCP | user configuration | project configuration | Shared definitions stay with their owner |",
                    "| Local continuity/evidence | none | ignored local evidence | Transient and non-authoritative |",
                    "",
                )
            )
            tooling.write_text(locations + tooling.read_text(encoding="utf-8"), encoding="utf-8")
            self.assertEqual([], check_repository.tooling_governance_violations(root))

    def test_partial_responsibility_table_still_requires_all_fields(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            tooling = root / "TOOLING.md"
            partial = "\n| Resource | Owner |\n|---|---|\n| partial-capability | one owner |\n"
            tooling.write_text(tooling.read_text(encoding="utf-8") + partial, encoding="utf-8")
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(
                any(
                    "`partial-capability` native tool record is incomplete:" in item
                    and "trigger" in item and "scope" in item and "completion" in item
                    for item in violations
                )
            )

    def test_missing_named_column_is_not_hidden_by_an_extra_column(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            tooling = root / "TOOLING.md"
            tooling.write_text(
                tooling.read_text(encoding="utf-8").replace("| Scope | Completion |", "| Notes | Completion |"),
                encoding="utf-8",
            )
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(any("`read` native tool record is incomplete: scope" in item for item in violations))
            documentation = root / "DOCUMENTATION.md"
            documentation.write_text(
                documentation.read_text(encoding="utf-8").replace("| Completion / stop |", "| Notes |"),
                encoding="utf-8",
            )
            violations = check_repository.documentation_governance_violations(root)
            self.assertTrue(any("TOOLING.md missing responsibility fields: completion / stop" in item for item in violations))

    def test_project_skill_requires_a_record_not_a_prose_mention(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            tooling = root / "TOOLING.md"
            tooling.write_text(
                tooling.read_text(encoding="utf-8").replace(self.resource_row("example", "Project: `.agents/skills/example`"), ".agents/skills/example"),
                encoding="utf-8",
            )
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(any("example/SKILL.md: project Skill is not registered" in item for item in violations))

    def test_new_project_skill_is_discovered_without_a_parallel_inventory(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            example = self.create_valid_registry(root)
            new_skill = root / ".agents/skills/new-skill/SKILL.md"
            new_skill.parent.mkdir(parents=True)
            new_skill.write_text(example.read_text(encoding="utf-8").replace("name: example", "name: new-skill"), encoding="utf-8")
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(any("new-skill/SKILL.md: project Skill is not registered" in item for item in violations))
            tooling = root / "TOOLING.md"
            row = self.resource_row("new-skill", "Project: `.agents/skills/new-skill`")
            tooling.write_text(
                tooling.read_text(encoding="utf-8").replace(self.resource_row("example", "Project: `.agents/skills/example`"), row + "\n" + self.resource_row("example", "Project: `.agents/skills/example`")),
                encoding="utf-8",
            )
            self.assertEqual([], check_repository.tooling_governance_violations(root))

    def test_project_skill_owner_cannot_drift_from_its_canonical_path(self) -> None:
        for replacement in ("`.agents/skills/missing`", "`~/.agents/skills/example`", "unowned"):
            with self.subTest(owner=replacement):
                with tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    self.create_valid_registry(root)
                    tooling = root / "TOOLING.md"
                    tooling.write_text(
                        tooling.read_text(encoding="utf-8").replace("`.agents/skills/example`", replacement),
                        encoding="utf-8",
                    )
                    violations = check_repository.tooling_governance_violations(root)
                    self.assertTrue(any("canonical owner" in item or "stale or mismatched project Skill owner" in item for item in violations))

    def test_skill_name_must_match_directory(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            skill = self.create_valid_registry(root)
            skill.write_text(skill.read_text(encoding="utf-8").replace("name: example", "name: other"), encoding="utf-8")
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(any("must match directory" in violation for violation in violations))

    def test_skill_cannot_copy_dynamic_policy_values(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            skill = self.create_valid_registry(root)
            skill.write_text(skill.read_text(encoding="utf-8") + "runtime-mode\n", encoding="utf-8")
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(any("copies dynamic policy value" in violation for violation in violations))

    def test_governed_documents_cannot_copy_policy_owner_values(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            (root / "WORKSPACE.md").write_text("RUNTIME_STAGE\n", encoding="utf-8")
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(any("WORKSPACE.md: copies dynamic policy value" in item for item in violations))

    def test_skill_cannot_copy_dynamic_policy_fields(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            skill = self.create_valid_registry(root)
            skill.write_text(skill.read_text(encoding="utf-8") + "activeNodeCount\n", encoding="utf-8")
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(any("copies dynamic policy field activeNodeCount" in item for item in violations))

    def test_obsolete_skill_path_is_rejected_in_governed_docs(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            (root / "WORKSPACE.md").write_text("tools/skills/tsuyomi-android-review/SKILL.md", encoding="utf-8")
            violations = check_repository.tooling_governance_violations(root)
            self.assertTrue(any("obsolete Skill path" in violation for violation in violations))

    def test_live_repository_tooling_governance_passes(self) -> None:
        self.assertEqual([], check_repository.tooling_governance_violations())

    def test_valid_document_registry_passes(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            self.assertEqual([], check_repository.documentation_governance_violations(root))

    def test_document_requires_all_responsibility_fields(self) -> None:
        fields = ("role / purpose", "trigger", "method", "scope / exclusions", "completion / stop", "lifecycle")
        row = "| `TOOLING.md` | purpose | trigger | method | scope | complete | active |"
        for index, field in enumerate(fields, 1):
            with self.subTest(field=field):
                with tempfile.TemporaryDirectory() as directory:
                    root = Path(directory)
                    self.create_valid_registry(root)
                    registry = root / "DOCUMENTATION.md"
                    cells = row.split("|")
                    cells[index + 1] = " "
                    registry.write_text(registry.read_text(encoding="utf-8").replace(row, "|".join(cells)), encoding="utf-8")
                    violations = check_repository.documentation_governance_violations(root)
                    self.assertTrue(any(f"TOOLING.md missing responsibility fields: {field}" in item for item in violations))

    def test_unregistered_document_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            (root / "NEW.md").write_text("# Unregistered\n", encoding="utf-8")
            violations = check_repository.documentation_governance_violations(root)
            self.assertTrue(any("NEW.md: document is not registered" in violation for violation in violations))

    def test_environment_agent_instructions_are_not_registered_documents(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            (root / "AGENTS.md").write_text("# Environment instructions\n", encoding="utf-8")
            self.assertEqual([], check_repository.documentation_governance_violations(root))

    def test_duplicate_document_responsibility_is_rejected(self) -> None:
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.create_valid_registry(root)
            registry = root / "DOCUMENTATION.md"
            registry.write_text(registry.read_text(encoding="utf-8") + "\n| `TOOLING.md` |\n", encoding="utf-8")
            violations = check_repository.documentation_governance_violations(root)
            self.assertTrue(any("TOOLING.md: document has 2 responsibility rows" in violation for violation in violations))

    def test_live_repository_documentation_governance_passes(self) -> None:
        self.assertEqual([], check_repository.documentation_governance_violations())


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
