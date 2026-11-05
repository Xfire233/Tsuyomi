---
name: code-review
description: Review a branch, PR or scoped dirty-worktree packet on request, at lifecycle/downstream risk during implementation, or at final implementation-packet source review; assess Standards and Spec independently without changing or executing the candidate.
---

<!-- SPDX-FileCopyrightText: 2026 Matt Pocock -->
<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: MIT -->

# Code review

Project adaptation of upstream `engineering/code-review`; pinned source and license: [THIRD_PARTY_NOTICES.md](../../../THIRD_PARTY_NOTICES.md). Paths below are repository-root-relative unless linked.

## When to use

Use for requested branch, PR or work-in-progress review, bounded lifecycle/downstream source review during implementation, and final implementation-packet source review before handoff under the repository workflow. Known-owner documentation/workflow changes review only their affected rules and callers; they do not trigger device or new-UI design ceremony.

## Do not use

This is not implementation, runtime verification, human UI approval or release authorization. Review is read-only: no edits, builds, tests, formatters, device operations, publication or Git mutations. Existing CI/runtime receipts may be read but not rerun.

## Required inputs

Identify the requested files/feature, baseline and candidate identity, authority sources and available evidence receipts; derive discoverable inputs before asking the user.

## 1. Pin the review packet

Establish the user's requested files/feature and baseline plus candidate identity before reviewing. For branch/PR review, record the resolved base/head and comparison semantics (direct base or merge-base). For work in progress, include the requested committed, staged, unstaged and untracked content: `HEAD` alone is not the candidate. Record a bounded file inventory and snapshot/diff identity so both passes review the same bytes; preserve unrelated dirty user work. Do not stage, stash, reset or rewrite it.

If a supplied base is invalid, report it. If scope is empty, report that and stop. Infer discoverable scope from the user packet and repository evidence; ask only when materially different candidate boundaries remain. Intervening changes invalidate affected findings: identify them and repin the affected packet rather than silently reviewing mixed snapshots.

Complete this step with a reproducible scope, exclusions and available evidence receipts in the existing Change Packet. Keep one replace-in-place current review snapshot; prior candidate receipts are history, not concurrent live instructions.

## 2. Identify the two authorities

- **Standards:** affected root/component contribution rules and applicable documented coding/architecture constraints, located through `WORKSPACE.md` and `DOCUMENTATION.md`; additionally apply root `AGENTS.md` implementation economy when supplied by the configured integration. Structural smells are labeled judgment calls, not automatic violations or mandates to abstract. Existing policy wins. Reuse lint/check receipts rather than blindly duplicating mechanical lint.
- **Spec:** latest explicit user requirements and the owning active contract, applicable Phase/gate boundaries and acceptance criteria. Fetch a cited issue/spec only when relevant; proposed issue text cannot override authoritative contracts. Surface unresolved authority conflicts instead of treating the lower-authority proposal as binding. If no spec is discoverable, report **Spec: unavailable** rather than inventing one.

Complete when each axis has its own source list and rule-to-scope mapping.

## 3. Run independent read-only passes

Each pass receives the pinned packet and its own authority list, without the other pass's findings. Standards checks concrete rule violations and consequential maintainability risks. Spec checks missing/partial acceptance criteria, incorrect behavior and unrequested scope. Both trace affected callers and actual downstream consumers under [G4's operation-lifetime review](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#g4-independent-technical-review), applying its lifecycle/fixture criteria and early-review timing where relevant. Keep those substantive criteria at G4 rather than copying them into another checklist.

Record runtime evidence applicability through [G5](../../../tsuyomi-android/docs/process/QUALITY_GATES.md#assistant-local-execution-authorization). Source findings or an isolated receipt do not establish the original same-process/order, production runtime or human result; final independent review still covers the completed candidate.

Use two independent reviewers, one per axis, under [TOOLING's task dispatch owner](../../../TOOLING.md#task-dispatch-and-primary-results). If matching native routing, capacity or visibility is unavailable, run sequential, separately labeled Standards and Spec passes and disclose that they were not independently isolated agents. A child reviewer always works inline.

## 4. Report and stop

Keep **Standards** and **Spec** separate. Each actionable finding includes severity, file/line or packet hunk, the governing rule/acceptance criterion, observed evidence, consequence and a bounded recommendation. Distinguish proven defects, judgment calls and unverified hypotheses; omit unsupported claims. Count findings per axis, identify its highest risk and cross-reference overlapping findings without double-presenting one defect.

Complete with both passes accounted for, reviewed scope, evidence level/context and input coverage, unverified runtime behavior and any unavailable authority. “No findings in reviewed scope” is not a runtime pass. Missing evidence blocks only the corresponding conclusion; return a partial-coverage report with the exact missing prerequisite instead of executing checks or modifying the candidate. When reporting delegated review, separate actual reviewer route/isolation, transport status and primary findings: a successful launch or delivery is not a completed review. Return one terminal result or error, never both, and never promote source findings to admission, merge, publication or human approval.
