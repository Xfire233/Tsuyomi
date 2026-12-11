<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Tsuyomi production UI evidence specification

## Purpose

This document defines how production Android UI obligations are proved. It does not define product behavior, duplicate the Review Graph catalog, select active profiles, or grant approval.

Unique owners:

| Fact | Owner |
|---|---|
| Product-visible UI behavior | [UI Constitution](UI_CONSTITUTION.md) |
| Review node IDs, states, operations and checks | [Review Graph catalog](../../../tools/ui_review/review-node-catalog.json) |
| Current profiles, stages and online lanes | [Review policy](../../../tools/ui_review/review-policy.json) |
| Review execution and authorization | [UI-R1 below](#ui-r1-impact-report) and [Quality Gates G4](../process/QUALITY_GATES.md#g4-independent-technical-review) / [G5](../process/QUALITY_GATES.md#g5-verification) |
| Device recipes and evidence fields | [AVD Matrix](../verification/AVD_MATRIX.md) |
| Phase scope and authorization conditions | [Phase 4](../phases/PHASE_4.md) |

A successful test or screenshot is evidence only. Human review, implementation authorization, canonical replacement, remote writes, merge and release remain separate decisions.

## Production-only review surface

The temporary `:prototype:ui-atlas` application was retired after its adopted behavior, fixtures and regression seams moved to production modules. New UI work uses production Composables, production strings, production state owners, production screenshot tests and production instrumentation. A second fixture UI or review application is prohibited.

Historical Atlas screenshots, exports and design plans remain provenance only. They cannot become current product authority or approval evidence.

## Review Graph

The standalone catalog contains 28 stable nodes:

- `L01–L08`: Library.
- `B01–B03`: Book and Reader.
- `S01–S04`: Source surfaces.
- `M01–M07`: More/settings/data.
- `X01–X06`: cross-cutting capabilities.

Do not copy node operations or checklists into other documents. [G5's affected-change proof](../process/QUALITY_GATES.md#tier-2--affected-change-proof) owns direct affected-node selection for settled low-risk fixes and when to use UI-R1. Conservative full impact accounting is not execution permission or a pass of retained restoration obligations.

### UI-R1 impact report

When G5 selects UI-R1, run it from the repository root with Python 3.11+ and the actual comparison baseline:

```sh
python tools/ui_review/r1_change_detection.py --base-ref origin/main --output .local/ai-reviews/r1.json
```

Replace `origin/main` with the actual checkpoint or target ref; use `--baseline .local/ai-reviews/previous-r1.json` instead if that report is the exact prior input. Omit the baseline options only when the default `origin/main` or `main` merge-base is correct. Use `--force-full-review` only for explicitly requested full impact accounting.

The report identifies the source baseline, build ID, policy hash, affected nodes and evidence lanes without changing review progress. For review-infrastructure changes without product UI changes, record the scoped impact and stop without a product build or device pass. Selected but unexecuted required evidence remains `PENDING`; a report is not runtime proof or approval.

## Evidence ownership

One observable claim has one owner:

| Claim | Evidence owner |
|---|---|
| Pure logic or state transition | JVM/contract test |
| Android lifecycle, Room, navigation, gesture or process restoration | Focused instrumentation/Journey |
| Deterministic static geometry or copy | Production screenshot assertion |
| Bounds, semantics, focusability or overlap | Android CLI layout tree/diff or equivalent SDK/IDE inspection |
| System bars, IME, drag/drop or real-window composition | Isolated AVD interaction plus one native-size PNG when visual judgment matters |
| Long-reading comfort, trust, wording quality, brand judgment or TalkBack experience | Human review |

Do not run a Journey, screenshot, hierarchy dump and manual replay to prove the same deterministic fact. Use another owner only when the first owner lacks the required capability or reports a concrete failure.

Reuse existing test output and necessary endpoint images in the concise path/result summary selected by [G0/G5](../process/QUALITY_GATES.md#g0-plan-and-execution-authorization). Prove the actual changed endpoint: a reading failure reaches body and relevant images, not just HTTP200 or Detail. Distinct consumers need their own affected endpoint coverage; one E2E is neither a universal cap nor a reason to require unrelated evidence. G5 owns the exceptions for affected-data/global integrity investigation and targeted debugging; routine per-key/focus receipt files, whole-database hashes and default debugger/JDI attachment are not UI evidence obligations.

In the Library smart-rule Journeys, reopen the saved collection only when its clickable row is visible in Library Search; the matching text in the editable draft is not evidence that the row is ready.

## Shared online candidate

When production-device evidence is required and authorized, use one explicitly designated dedicated-test-account, online debug-signed candidate under [G5's execution and lifecycle boundary](../process/QUALITY_GATES.md#assistant-local-execution-authorization). Automation owns it first; hand off exact source/build and installed APK identity, then freeze it for changed qualitative human items. Human review stays `PENDING` until explicitly completed. CI fixture, migration, security and screenshot evidence stays on disposable CI devices, not a second fixture walkthrough or visual round. Never clear credentials or wipe the shared candidate; overlapping iteration does not authorize another AVD or repurposing a canonical device.

## Production state inventory

Each selected Review Graph node declares its required states. Evidence covers only changed or contract-required states, not every state on every edit. At minimum, select from:

- loading/content/empty/error;
- offline/refreshing;
- selection/mutation/unresolved;
- modal/input/focus;
- process recreation where persisted state or work ownership changed.

A screenshot never proves reachability or state transition. A test that only forwards fields, checks source text or asserts implementation plumbing is not evidence.

Reader preview evidence follows UI_CONSTITUTION A.1/§14 and the current version-plan checkpoints. EINK removes its special preview path and shares Standard's existing mounted body; no separate overlay/canvas/render/window is allowed. Normal reading and ordinary Standard page-turn animations retain their existing behavior. During PAGED/DUAL seeking, the same ReaderPageSpread draws directly without retaining outgoing AnimatedContent composition. Existing mounted Reader/rich-content and engine seams retain visible target/release consistency, zero hold writes, cancel/Back origin and epoch fencing; assertions tied to removed special surfaces do not define the current contract. Immediate-replacement evidence observes the first frame and continuously retargeted held input, cancellation and release; settled static equality or a delayed assertion cannot prove absence of transient overlap. An instrumentation APK that only compiled is not an executed-test result. Chapter-only seek, read-only single-page position and deliberate Standard edge gestures remain. Rejected special-preview observations stay historical; corrected-path receipts and remaining CI, human-quality and physical-panel limits stay scoped at the owning checkpoint. This evidence procedure grants no execution or restoration permission.

Boundary evidence preserves declared protocol chapter/threadPage kind; declared threadPage always wins. A fresh legacy shape may carry explicit CHAPTER provenance only after classified chapter operation, parseChapter and exact identity/content admission; raw/default legacy decoding remains UNKNOWN. Local sections explicitly admit CHAPTER. Old normalized UNKNOWN caches remain readable offline but edge-ineligible, never promoted from lookup path or refetched merely for eligibility. Viewport endpoint or absent Post blocks cannot prove completion. Require admitted CHAPTER and actual edge geometry independently; no forum-pagination/completeness guarantee beyond protocol/operation admission.

B02 ruby evidence follows UI_CONSTITUTION §14 item9: exercise equal, nested and adjacent annotations through the shared native measurement/drawing seam, traverse every oversized-cluster continuation, and verify canonical body offsets, inline actions and truthful restore precision. Compare measured geometry with actual mounted output; codec round-trip alone cannot establish annotation visibility. Existing single-ruby presentation remains a coupled regression, not a new visual baseline. Keep the authorized device/suite boundary and paused full-EINK restoration distinct from this changed-content evidence.


## Active Standard device

Choose the active profile from the [review policy](../../../tools/ui_review/review-policy.json) and use the [AVD Matrix portrait baseline](../verification/AVD_MATRIX.md#policy-选择的竖屏基线). Record actual physical size, density, orientation, locale and font scale before capture. An AVD name or a temporary size override cannot substitute for the declared physical geometry. Landscape, split-screen, large-font and forced-window checks are additional affected-state evidence.

E-ink execution follows the current pause/major-UI boundary in `UI_CONSTITUTION.md` and the selection in `review-policy.json`. Active means available for conditional assessment, not mandatory independent validation: without a major UI change affecting E-ink, skip its functional verification. A qualifying change selects only necessary authorized affected evidence, not full restoration. Frozen profiles retain only their allowed direct-change checks; an E-ink source change alone cannot bypass the current trigger. Historical initial-restoration exits remain deferred and unpassed, not current Standard/local-reading execution prerequisites; an E-ink completion/readiness claim still requires scope-bound physical-device and human evidence. No skipped check becomes a pass.

## Evidence record

Reuse one formal device record for the affected path, linking existing output and captures rather than creating a receipt per node/key/focus. Apply [G5's evidence/context rules](../process/QUALITY_GATES.md#g5-verification); only actual device evidence needs these device fields:

- immutable Git/candidate input, including the selected worktree snapshot when applicable;
- APK/application ID and SHA-256 when installed;
- selected node/state/profile;
- device/AVD name, serial at execution time, API, size, density, orientation, locale and font scale;
- exact command or Journey;
- observed result/limits and primary artifact path/hash (no routine database-content hash);
- evidence owner;
- unresolved human-only item.

Generated layouts, screenshots, traces and reports stay under ignored `.local/` or build output. Version control keeps only stable contracts, catalog/policy, regression tests and concise Phase/checkpoint outcomes.

## Human boundary

AI may select scope, execute permitted automation, attach evidence and draft a `PENDING` result. AI must not set human review timestamps, approve visual quality, accept a node, replace a canonical APK, perform a production website write, merge or release.
