---
name: tsuyomi-android-review
description: Select affected evidence for Android UI or review-infrastructure changes; settled low-risk fixes use their known owner, broader impact uses UI-R1, and human approval stays separate.
---
<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Tsuyomi Android review workflow

This is the repository's optional assistant execution procedure and a directly readable evidence guide. Contributors do not need OMP, Claude Code, user-scoped Skills, MCP servers, private accounts or the maintainer's named devices. The installed-Skill/tool-dispatch and session resource rules below apply to configured assistant sessions; ordinary contributors may use equivalent IDE, SDK and test tools while preserving the same contracts, policy-selected evidence and human approval boundaries. Local AVD names are examples; record the actual device and required physical geometry.

## When to use

Use this Skill for Android UI, navigation, interaction, accessibility, display-profile, screenshot or review-infrastructure changes. Choose the matching entry below, not every UI-R pass. [G0/G4](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#g0-plan-and-execution-authorization) owns risk-selected planning and independent source review; this Skill adds no fixed dual-agent or full-graph ceremony. Impact reports identify evidence obligations, not permission to execute devices.

## Do not use

- Do not invoke it for non-UI domain work that does not affect a reviewed surface or review infrastructure.
- Do not treat it as product authority, Phase scope, implementation authorization, human approval, or permission to replace a canonical APK.
- Do not duplicate a successful Gradle, Android CLI, Journey, layout, screenshot, or human evidence owner with another tool.

## Required inputs

Choose the entry branch before loading platform or design tools:

- **Workflow-only** — edits to review instructions, policy, catalog, scripts or tooling dispatch with no product UI change: read `review-policy.json` and affected infrastructure, use scoped [UI-R1](#ui-r1--detect-before-building) against the actual change baseline, record its affected-rule result and stop. Do not force full graph for a workflow edit. No `android-cli`, Gradle, device, production-APK or design-source ceremony; downstream obligations do not authorize execution.
- **Settled low-risk UI with a known owner** — read only affected `UI_CONSTITUTION.md` / `UI_ATLAS.md` sections, current policy, relevant catalog nodes, implementation and existing coverage. Use G5's direct affected-node/state/evidence mapping in one concise scope/endpoint/result summary; no mandatory G0 plan packet, UI-R1 report, full graph, creative exploration or extra independent-review round. Choose necessary targeted proof, preserving Android/API 29 behavior, accessibility and any explicit contract/Phase/human requirements. Risk follows actual boundaries, not changed-line count.
- **Shared/cross-surface or uncertain UI impact** — use UI-R0/UI-R1 to resolve affected nodes and evidence; full impact accounting is reserved for genuinely global/unknown scope or an explicit full-review request. Known accepted behavior does not require competing visual directions.
- **Visible creation, material reshape or unresolved design** — use affected UI inputs and the [mandatory design source stack](#mandatory-ui-design-source-stack) with its competing-direction loop, plus impact-selected evidence. Only this branch needs creative exploration.

[`QUALITY_GATES.md` G5](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization) owns execution authorization, proof/context equivalence, continuous scope and lifecycle/approval boundaries for all branches. Read the installed `android-cli` Skill only when an Android platform/docs, SDK, IDE, AVD or device operation is actually needed; matching source files alone do not require it.

`review-node-catalog.json` alone owns node identities and required states. Never copy that catalog into another checklist.

## Mandatory UI design source stack

Visible creation, material reshaping or unresolved design uses the following sources together. Settled minor fixes and workflow-only changes bypass this stack, retaining their affected contract/evidence obligations:

1. `UI_CONSTITUTION.md`, `review-policy.json`, and the standalone Review Graph catalog define product intent, profile selection and evidence requirements; owning gates record authorization/approval.
2. Claude Code official `frontend-design` supplies an intentional visual direction, differentiation, composition, and self-critique.
3. Google `android/skills` and current Android documentation supply Compose, Material 3, accessibility, adaptive-layout, edge-to-edge, and testing correctness.
4. This Skill owns Tsuyomi implementation review on policy-selected devices, evidence routing, and human handoff.
5. Community skills may provide candidate tactics only after their source, maintenance, install count, repository reputation, security report, and full `SKILL.md` are reviewed.

For product guidance, use this precedence. Local assistant execution instead follows the latest explicit maintainer direction and the owning `QUALITY_GATES.md` authorization boundary; the source stack never grants extra tests, device work or approval.

```text
human review + UI_CONSTITUTION
> executable profile policy and Review Graph contracts
> official Android platform/component guidance
> Tsuyomi runtime/evidence rules
> frontend-design creative direction
> reviewed community suggestions
```

`frontend-design` is web-oriented. Reuse its purpose, tone, differentiation, hierarchy, controlled-density, and deliberate-detail reasoning. Do not import web-only defaults into Android: no forced non-Roboto font, CSS effects, hover-only behavior, custom cursors, gratuitous gradients, or animation-heavy spectacle. Use real Material 3 Compose controls, platform navigation behavior, semantic tokens, accessibility semantics, and Android performance constraints.

### Required design-to-review loop

Before implementing visible creation, material reshape or an unresolved design:

1. Read the affected Constitution, production evidence specification and catalog nodes; reuse the known-owner inputs rather than loading unrelated surfaces.
2. Read the official Claude `frontend-design` skill and the applicable official Android skills or docs.
3. State two compact design directions. Critique both against the user request, Tsuyomi identity, information density, touch ergonomics, accessibility, implementation cost, and the current active-profile policy. Select one direction; do not blend incompatible ideas.
4. For Material 3 Expressive, default to **Foundational** intensity. Permit at most one deliberate hero moment on a screen, preserve standard navigation and labels, and use semantic `MaterialTheme` roles rather than hard-coded visual tokens.
5. Keep iteration off a frozen human target. A separately owned iteration device is usable only within the gate-authorized scope; overlapping review does not authorize creating another AVD. The shared online candidate runs only on an explicitly designated dedicated-test-account device, without permission to replace the daily canonical. Resolve serial by actual AVD name; serial numbers are not ownership. Match the designated profile's physical geometry, orientation and baseline font scale before visual evidence.
6. Verify the actual changed production surface: interaction, semantics/layout, PNG at 1:1 where visual judgment matters, relevant state restoration, and the exact API 29 window. Screenshot assertions never prove behavior.
7. Hand off the exact production APK/build identity, evidence and pending human-only claims. Deployment is not approval.

### Project-filtered Google guidance

Apply these rules when relevant:

- Material components first: use `androidx.compose.material3` controls and canonical component behavior. Custom drawing is for product-specific visuals, not replacements for existing buttons, icon buttons, navigation, dialogs, sheets, menus, or progress controls.
- Accessibility: preserve visible labels; use Material icons for general actions/status; target at least 48dp for touch interactions; prefer semantic Compose test matchers and use `testTag` only when semantics cannot identify an element simply.
- Motion: honor the system animation scale and provide an instant/reduced-motion path. Motion must communicate state or continuity. New profile-specific motion decisions are forbidden for every profile currently deferred by policy.
- Adaptive density: choose a minimum usable card width from the content and available window, then derive columns from measured width. Verify compact phone behavior first; do not force Navigation 3, multi-pane migration, or experimental Grid/MediaQuery APIs into this project without an independent need and compatibility review.
- Edge-to-edge: use `Scaffold`/Material inset handling or one explicit inset strategy, pass list insets through `contentPadding`, consume propagated insets, verify IME visibility, and never double-apply IME or safe-drawing padding.
- Testing ownership: behavior tests prove actions and state restoration; screenshots prove appearance; layout/semantics prove bounds and accessibility structure; device evidence proves system bars, IME, drag/drop, and other real-window behavior.
- Canonical defaults: when adopting or migrating a Material component, begin with current official defaults and samples. Do not reproduce an obsolete screenshot by overriding correct platform behavior.

Do not adopt the official Compose Styles skill as part of selective Expressive work: the authorized compileSdk37/toolchain migration satisfies a build prerequisite, not authorization for additional alpha/experimental UI APIs. The Constitution's graduated-API and single-family boundaries still apply. The official Wear Compose Material 3 skill is Wear-only; its APIs, curved layouts, scaffolds, and tokens do not apply to this phone reader. Its reusable process principle is limited to checking canonical component samples before changing component behavior.

Community Material 3/Expressive skills are advisory. Currently accepted cross-checks are: Foundational intensity, no more than one hero moment per screen, standard navigation preserved, labels retained, semantic tokens, reduced-motion support, 48dp touch targets, and contrast verification. Dynamic color, shape morphing, spring motion, and expressive component substitutions are opt-in decisions, not defaults for Tsuyomi.

### Skill discovery and adoption

Use the installed `find-skills` skill for open-ecosystem discovery and Android CLI for the official Google catalog. Search results are leads, never authority. Before installing or embedding a skill:

1. Read its complete `SKILL.md` and the specific references that would enter this workflow.
2. Prefer official sources; otherwise record install count, repository stars/maintenance, license, and security assessment.
3. Extract only rules compatible with the precedence above. Never make a third-party skill a runtime or build dependency.
4. Keep the distilled project rules in this section rather than requiring every contributor to install the same community skill.

## Policy boundary

`review-policy.json` is the single machine-readable source for current mode, active/deferred profiles, execution stages, node prefixes, actual-online requirements, direct-change exceptions, and resume conditions.

This Skill defines the stable procedure, not a copy of the policy's current mode, counts, profile partition or prefix lists. Read current policy once for the affected branch and reuse it while unchanged. Formal UI-R1/evidence records identify its SHA-256 and applicable selections; direct known-owner fixes record affected nodes/states without generating a full execution matrix.

The policy selects evidence obligations; it does not grant local execution, Phase implementation, human approval, merge/release permission or deferred-profile readiness. Apply the owning [local authorization boundary](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization) before commands or test additions/extensions. Active profiles, initial-restoration mode and `UI-R1` accounting do not override it or the Constitution's E-ink pause/major-UI trigger. Retained restoration obligations may be deferred without being passed; unexecuted required evidence remains `PENDING`. Approval outcomes remain in the owning gate/checkpoint, not this Skill or an agent-written handoff.

## Invariants

- Gradle Wrapper owns build, compiler, lint, unit, instrumentation, screenshot tests, dependencies, and CI correctness.
- Production Composables, strings, state owners, screenshot tests and instrumentation are the only current review surface. A second fixture UI or in-app review application is forbidden.
- Android CLI owns official docs, AVD lifecycle, APK deployment, layout inspection/diff, and PNG capture.
- Android Studio is escalation for targeted IDE diagnostics, Layout Inspector, debugger, profiler, Preview, and human visual judgment—not a second build/deploy path.
- UIAutomator2 is fallback input/system-UI automation. Never duplicate an Android CLI screenshot or successful hierarchy.
- AI may visit nodes, attach evidence, and write only a `PENDING` draft. AI never sets `humanReviewedAt`, `approvedAt`, `ACCEPT`, or goldens.
- One obligation has one evidence owner: static screenshot assertion, structure/layout, behavioral test, Journey, or human-only review. Never prove the same fact five ways.

### Local API 29 CI preflight

When a separately authorized diagnostic/admission task needs local API 29 automation, follow [G5 execution/context and failure boundaries](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization). [Android CONTRIBUTING](../../../tsuyomi-android/CONTRIBUTING.md#local-api-29-runner), the original runner/help and `tools/android_api29_profile.json` own commands, resource flags, image/runtime preparation and receipts. Complete that original context and its owned cleanup; a focused pass is not full admission, and missing evidence does not trigger a focused-to-adjacent/full ladder.

HIGH is a resource choice, not runner/AVD permission; LOW has no local runner or prepare-only path. Hosted protected evidence remains independent. The disposable automation AVD cannot replace a canonical or human target; preserve actual input/environment/process/order and limits instead of claiming host equivalence from shared inputs. G5 owns any required separate admission and its local-first/publication boundary, not another preflight procedure here.

## Fast review path

### Native edit loop — no formal evidence

When authorized IDE assistance answers the current edit question, use the smallest interactive feedback loop:

1. Run only the current mapped test method, or a class already explicitly authorized for that proof, from the editor gutter; do not launch an unrelated suite.
2. Use production Compose Preview, Live Edit/Apply Changes, editor analysis, profiler or Layout Inspector only for the current question. [G5's diagnostic boundary](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#tier-1--fast-edit-loop) owns ordinary stage logs versus targeted debugger use; debugger/JDI attachment is not a routine prerequisite.
3. Select only the exact authorized tasks from checked-in `tsuyomi-android/.run/` configurations or the Gradle tool window. A saved app JVM-test or assemble+lint configuration is not permission to run the whole configuration; do not add another permanent configuration for a one-off module task.
4. Android Studio output is iteration feedback. Gradle still owns compiler, lint and test proof; Layout Inspector does not replace behavioral instrumentation or accessibility review.

### UI-R0 — Reconcile

Use UI-R0 when UI-R1 or formal runtime evidence is selected; the settled low-risk branch above may select known affected nodes directly without a report.

1. For UI-R1, prefer an exact previous report/baseline. Otherwise it derives a content-hash baseline from Git `origin/main`, then `main`; use `--base-ref=<checkpoint-or-target>` when the actual change starts elsewhere. Missing baselines may cause conservative full impact accounting, never full execution; do not invoke cold-start full accounting merely to document a known small fix.
2. Reuse current policy and record the applicable node stages, profiles and online requirements in the existing summary/report; do not create a second matrix or per-node receipts.
3. Confirm applicable catalog schema/version and contracts. Record exact production build ID/locale only for relevant build/device evidence; workflow-only reports and source-only selection do not require producing an APK.
4. Before an authorized deployment, preflight only the designated AVD: size, density, API, orientation, locale, font scale and profile must match the contract. Report drift rather than repair/recreate/substitute a device outside the grant.

### UI-R1 — Detect before building

When the entry branch selects UI-R1, run from the monorepo root with the actual change baseline. These commands are not required for a settled low-risk known-owner fix:

```text
python .agents/skills/tsuyomi-android-review/scripts/r1_change_detection.py \
  --baseline .local/ai-reviews/<previous-r1>.json \
  --output .local/ai-reviews/r1-<run-id>.json

python .agents/skills/tsuyomi-android-review/scripts/r1_change_detection.py \
  --base-ref=<change-packet-checkpoint-or-target> \
  --output .local/ai-reviews/r1-<run-id>.json
```

Omit both baseline options only when the default `origin/main`/`main` merge-base is the correct change-packet boundary. For a requested complete AI review, add `--force-full-review`.

UI-R1 compares content hashes, recomputes the production review build ID, applies the profile policy, and selects Review Graph nodes. It never edits review progress.

Rules:

- Shared contracts/theme/scaffold, catalog schema or genuinely unknown Android changes can expand impact accounting conservatively where their actual effects warrant it, not assistant execution authorization. A known low-risk contract clarification does not itself mandate full graph; use G5's affected-path branch.
- Historical design records and review procedures select `X06`; module/file mappings select the owning surface family, and cross-cutting `X*` nodes are added only for named capabilities.
- Workflow-only changes stop after their scoped UI-R1 report: no `android-cli`, Gradle, emulator, APK, layout, PNG or design-source work. A conservative full report is impact accounting, not another acceptance round or runtime proof.
- Empty scope never upgrades pending review state.
- `--force-full-review` means every current catalog node is impact-accounted. Policy-required runtime/actual-online lanes remain completion obligations, but commands stay within the gate-authorized mapping; required lanes not executed stay `PENDING` and block finalization rather than trigger an automatic matrix.

### UI-R2 — One build, one deploy, evidence by owner

When direct affected-node selection or UI-R1 identifies necessary runtime evidence and that execution is authorized by the owning gate:
Before changing a device display, bind its serial to `adb -s <serial> emu avd name` and record `adb -s <serial> shell wm size` **both physical and override** values. The active profile requires the prescribed *physical* size; `wm size` overrides cannot make a differently sized AVD equivalent. For a temporary narrow/large-type pass, restore the recorded pre-pass override (`wm size reset` if none, otherwise the exact prior override) and verify it again. Never infer restoration from a screenshot or hard-code `1080x2400`: an override of 1080x2400 on a physical 1080x1920 Pixel 2 previously left the bottom and right of the host emulator unclickable. Before a human touch handoff, verify real mouse input on the affected lower/right controls; ADB-injected taps and Windows hit tests cannot prove emulator mouse mapping.

1. Build the affected production `online` APK once; it uses debug signing and the real transport. CI owns its separate deterministic fixture/test targets. Workflow-only edits do not require an APK build or device pass; an explicit deployment request is separate runtime scope.
2. Deploy once to the explicitly authorized dedicated-account device, using Android CLI delta install/run. Preserve app data and signing identity. Do not replace the existing daily canonical or install/run fixture-cleaning instrumentation on the shared candidate.
3. Account for every affected current-stage node/state obligation, but execute only changed/directly coupled claims in the authorized mapping. Choose the lowest existing evidence seam per claim; neither this list nor a missing test authorizes test additions/extensions, another PNG or an extra run:
   - deterministic static geometry/copy → existing screenshot assertion;
   - bounds, semantics, focusability, or overlap → `android layout --diff`;
   - changed transition/persistence → focused instrumentation or Journey;
   - visual judgment → one Android CLI PNG;
   - qualitative experience → human-only pending item.
4. Batch deterministic route/state launches only as state selection. They do not prove that a visible user control reaches the route.
5. For visual batches, generate a contact sheet, inspect every frame there, then inspect changed, suspicious, high-risk, modal, and Reader frames at 1:1.
6. Write an AI `PENDING` draft and leave control `PAUSED`.

Primary production commands:

```text
tsuyomi-android/gradlew.bat -p tsuyomi-android \
  :app:assembleOnline --console=plain --dependency-verification strict

android install --use-delta-install \
  --apks=tsuyomi-android/app/build/outputs/apk/online/app-online.apk \
  --device=<designated-test-account-serial>

android run \
  --apks=tsuyomi-android/app/build/outputs/apk/online/app-online.apk \
  --device=<designated-test-account-serial> \
  --activity=org.tsuyomi.android.MainActivity

android layout --device=<designated-test-account-serial> --diff --pretty -o=.local/<node>-layout.json
android screen capture --device=<designated-test-account-serial> -o=.local/<node>.png
```

Bounded fallback:

- If `android layout --diff` fails, retry one full `android layout`.
- If the full layout also fails while the device remains healthy, record the CLI failure and use one UIAutomator2 hierarchy. Do not loop retries or capture a duplicate screenshot.
- Do not run `android describe` in the edit/review loop. It resolves the whole Android project model rather than proving the changed behavior; use Gradle tasks and known APK paths.
- Deterministic fixture seams in `org.tsuyomi.android.fixture` remain CI regression or bounded failure-diagnosis tools, not another acceptance round. Never run credential-clearing fixture/live-test setup on the shared candidate. Real task-flow checks start at visible production controls.

### UI-R3 — Journeys only for changed transitions

Select only already-authorized Journeys whose transition, persistence, input or high-risk contract changed. Their presence below does not authorize a run. Established candidates are:

- `L01-layout-selection`
- `S02-search-single-submit`
- `B01-detail-reader-return`
- `B03-seek-cancel`
- `B03-seek-commit`
- `X01-process-restoration`
- `M02-settings-persistence`

Each action is one interaction or one assertion, executed in order. A failure marks remaining actions `SKIPPED`; never rewrite the Journey to obtain a pass. Hash normalized interaction traces separately from PNG bytes.

Journeys selected by `actualOnlineRequirements.nodePrefixes` use the policy-required production package and real host controllers/storage/navigation/live service on the shared candidate. `controlledFixtureReplayOwner=ci` assigns signed replay to the existing local/hosted CI, not this Journey pass. Redact credentials, cookies, verification answers, private content and raw WebView payloads. Fixture-only evidence never closes an actual-online node.

### UI-R4 — Human handoff

After selected automation finishes, stop further input and background state changes and freeze the single designated retained human target: exact installed APK SHA-256, source/build, device/profile, route/state and reusable test session. Follow the owning gate's temporary-device cleanup rules; do not leave a disposable automation AVD as a second review target. Record remaining qualitative items as `PENDING`; do not repeat already proven operations merely for handoff. Human-only judgments include long-reading comfort, Reader seek feel, TalkBack experience, trust/destructive wording and visual/brand quality.

Qualitative and full-matrix items for every deferred or paused profile scope remain explicitly deferred and unpassed. They are not prerequisites for continuing separately authorized Standard/local-reading verification. A major-UI impact assessment does not resume paused improvement or full restoration. When the policy's explicit restoration resume trigger is satisfied, retained physical-device and human evidence requirements become mandatory again for that completion/readiness claim, not automatic local execution; any required but unexecuted item remains `PENDING`.

### UI-R4.1 — Production-device human review

Human review uses the exact installed production APK SHA-256, build ID, route, state, active profile and evidence already produced by UI-R2/UI-R3. Approval is recorded only in the owning gate/checkpoint; an ignored local handoff may carry transient review notes, not approval authority. There is no in-app reviewer, bridge daemon or app-private approval channel.

Use one explicitly designated retained dedicated-account `online` candidate sequentially for automation then human review, under the owning gate's authorization/lifecycle rules. Overlapping iteration does not authorize an extra development AVD or a second acceptance lane.

Deploying successive builds to the designated working AVD during the authorized verification sequence does not require approval for each install. Once the human candidate is frozen, do not replace its APK or change its review state until the owner explicitly resumes iteration. Preserve application data, signing identity and encrypted source-scoped sessions. The dedicated Wenku8 test account may use normal WebView login automation and transient private credential input; other accounts remain manual. Challenges pause for the human. Never embed credentials in hosted CI, public source or APKs, never export them to evidence, and never treat login permission as website-write permission. Do not use credential-clearing `LiveWebViewVerificationInstrumentedTest` setup on this candidate. Restarted reusable sessions do not require another login unless expired or challenged.

For AVD inventory, recipes, optional creation helpers and display-state restoration, use [`AVD_MATRIX.md`](../../../tsuyomi-android/docs/verification/AVD_MATRIX.md#assistant-device-ownership-and-cleanup) under [G5's execution/lifecycle ownership](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization), not another local setup algorithm. Never recreate canonical devices or apply force/replacement flags to another owner's AVD. A claimed touch handoff still needs actual human mouse input on affected lower/right controls; injected taps do not prove mouse acceptance.


## Tool ownership and escalation

| Need | Owner | Escalate only when |
|---|---|---|
| Build/static correctness | Gradle | CI is the required environment or local host is blocked |
| Official guidance | `android docs search/fetch` | direct official URL is already known |
| Deploy/AVD/layout/PNG | Android CLI | documented command fails while device remains healthy |
| Input/system surface | layout coordinates, then UIAutomator2 | Android CLI cannot perform the interaction |
| Human approval record | owning gate/checkpoint only; ignored local handoff carries transient notes, not approval | cross-host evidence transfer needs an explicitly authorized channel |
| Kotlin diagnostics | compiler/lint/LSP | `android studio analyze-file` answers a remaining targeted IDE question |
| Runtime composition | Android Studio Layout Inspector/debugger/profiler | layout/trace cannot expose the state |
| Final qualitative verdict | human | never delegated to AI |

Run `android studio check` once per IDE-assisted session. Successful compiler/lint output is not a reason to analyze every changed Kotlin file.

### Android Studio acceleration, not review transport

- Embedded Running Devices + Layout Inspector is the best interactive supplement for hierarchy, attributes, overlap, recomposition and reference-image overlays. It does not carry human comments or replace canonical Android CLI evidence.
- Compose Preview, Animation Preview and Compose UI Check should preflight isolated components, accessibility and adaptive-layout issues before device review. They do not prove navigation, persistence, system bars or real-window behavior.
- Live Edit can shorten pure composable function-body iteration on an explicitly authorized API 30+ development AVD; this does not authorize a new device. The API 29 review recipe does not support Live Edit. Live Edit state is not an exact APK and never supplies final evidence; rebuild and verify the exact designated API 29 APK within the authorized scope.
- Gemini Transform UI / Match UI can propose Preview diffs, but it is a separate cloud-assisted editor, not the Tsuyomi review authority or OMP comment channel. Use only when explicitly requested and review every diff.
- Google Journeys may exercise a pre-installed APK without adopting a new AGP test-suite integration. A build-toolchain upgrade does not authorize replacing existing Journey ownership. Keep the changed-transition-only rule; AI vision navigation is evidence for the selected Journey, not human qualitative approval.

## Known host failures

- Windows `CreateProcess error=206` in `validateDebugScreenshotTest` is a host/classpath-launch failure. Use any already-authorized screenshot compilation evidence, record the blocked validation exactly once and let CI/another authorized supported host own the golden result; the failure does not authorize another compile/run or identical retries.
- A failed Android CLI layout does not invalidate a successful Android CLI PNG. Record the capabilities separately.

## Scope selection

Execution scope and proof/context equivalence come only from [G5](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization); diagnosis follows its [bounded failure owner](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#bounded-failure-escalation). Use the entry branch above and the live `review-policy.json` to select review obligations, not a second command-scope list. Required but unexecuted evidence remains `PENDING`; no report, resource mode, test presence or failure automatically widens execution.

`requiresDeviceProfiles` reports obligations, not permission. `conditionalDeviceProfiles` requires the Constitution's major-UI trigger and affected-path assessment before E-ink functional evidence is applicable. Direct deferred-profile edits use only the policy's minimal direct-change exception; they do not resume paused improvement or full restoration. Deferred/frozen routine registrations stay ignored; skipped inapplicable incremental evidence is never a pass of retained restoration exits. Full impact accounting, including `--force-full-review`, cannot override the pause or authorize a matrix. Retained restoration and physical-human exits remain deferred and unpassed until their explicit resume/completion conditions and execution authorization are satisfied.

Actual-online obligations use the policy-required production package and real host state/storage/navigation/live flows; signed deterministic replay stays with CI. Neither fixture-only evidence nor a second acceptance walkthrough can close an actual-online node. Human qualitative items remain `PENDING` under UI-R4/UI-R4.1 and the owning gate.

## Evidence and handoff

Use one concise summary per affected endpoint, referencing existing test output and necessary captures under [G5's evidence rules](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#g5-verification), not per-key/focus receipt files or routine whole-database hashes. Identify immutable source/baseline or build/artifact inputs, applicable policy/catalog facts, command, observed result, fallbacks and limits; process/order facts are required where the claim depends on them. Device identity and installed APK facts apply only to actual device evidence; workflow-only reports must not imply a build, deployment or runtime pass. Distinguish source/compile, isolated/retained-union/same-process, production and human claims. Required unexecuted evidence and qualitative human items remain `PENDING`.

Store generated evidence under ignored `.local/` or `tsuyomi-android/build/`. Version control contains only stable contracts, this skill/policy, schemas, tests, and concise Phase or checkpoint decisions.
