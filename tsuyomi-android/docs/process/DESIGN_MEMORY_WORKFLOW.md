<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Design decision authority

## Purpose

Design decisions must be recoverable from the repository. The owning versioned contract is binding within its domain; executable evidence records what was proved. Issues can describe proposed work or link to decisions, and private notes can aid recall, but neither supplies product authority or approval.

Raw prompts, full private transcripts, credentials, source content and local automation state are not public design records.

## Authority ownership

- Product-visible Android UI: [UI Constitution](../design/UI_CONSTITUTION.md).
- UI evidence: [UI Atlas](../design/UI_ATLAS.md) and the [Review Graph catalog](../../../tools/ui_review/review-node-catalog.json); these prove behavior but cannot invent it.
- Scope and implementation prerequisites: owning Phase documents; actual approvals remain separate gate/checkpoint outcomes.
- Domain, security, protocol, persistence and migration invariants: owning ADR, protocol or architecture contract.
- Repository process and release evidence: owning process document in the [documentation registry](../../../DOCUMENTATION.md).

The latest explicit user correction wins immediately over conflicting repository text; the old text does not remain binding while awaiting an edit. Persist the correction in its owning authority before or together with dependent implementation. Historical provenance remains history; mark affected superseded text where needed so one active interpretation remains.

## Design-intake transaction

Treat every explicit requirement, correction, rejection, approval or supersession as one transaction:

1. **Capture** — normalize surface, state, trigger, visible result, forbidden alternative, rationale and superseded decision.
2. **Reconcile** — check the current owning authority and affected supersession evidence for conflicts; consult history only when needed to resolve a material disagreement. Do not implement parallel interpretations or recursively reload historical campaigns.
3. **Persist authority** — update the owning versioned contract before or together with implementation that depends on the decision; do not defer the correction until session end.
4. **Make executable** — update the affected repository review obligation and highest observable regression seam. Gesture and state-machine requirements require behavior tests; visual geometry requires device/layout evidence.

The repository decision is incomplete if it exists only in chat, a private note, an issue, historical review material, or a screenshot. The owning contract and applicable regression evidence must carry binding decisions.

## Deferred work

When future work needs a public record, reuse the owning issue where possible and describe the agreed scope, observable acceptance criteria, and unresolved decisions. Distinguish a proposal, worktree implementation, pending human approval, and integration into the intended baseline. Publishing or labeling an issue does not grant approval or authorize external effects.

## Repository-first recovery

Start from the requested scope, the observed checkout and its immutable base or candidate input, and the owning contract. Read the affected Phase, ADR, process and evidence sections; consult history only when needed for provenance or to resolve a material disagreement.

When sources disagree, use:

```text
current explicit user direction
> owning active repository contract
> accepted ADR/Phase/gate/process boundary
> code and executable evidence
> proposed work or historical and private records (context only)
```

Check the current authority and applicable immutable receipt against the observed worktree and runtime facts. If an active conflict remains, pause only actions or claims that depend on the disputed rule until one owning rule and its regression evidence are reconciled.

A fresh checkout recovers versioned rules, not private artifacts, accounts, devices or dirty-worktree state. Report genuinely unavailable facts rather than reconstructing them. Missing evidence blocks only the actions that depend on it; accepting a prior artifact still requires linked evidence and separate approval where applicable.

Do not repeat completed installation, publication, approval, signing or device effects merely to recover context. Current execution scope, continuous grants and historical one-shot permissions are governed by [G5](QUALITY_GATES.md#assistant-local-execution-authorization), not by old records.

## Optional local handoff

Private notes may aid continuity but are neither necessary for contribution nor proof of current state or authorization. Keep them outside version control and rely on observable repository facts for shared decisions.
