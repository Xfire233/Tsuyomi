<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# ADR 0012: Capability-gated remote library writes

- Status: Accepted
- Date: 2026-08-08

## Problem

Hikari Novel Plus can optionally add or remove website favorites and move Wenku8 entries between remote shelves. These operations mutate external user data and need exact effect/target admission and truthful settlement. Actual destruction, not the presence of a write or the verb MOVE alone, determines destructive authorization under [UI Constitution G-07](../design/UI_CONSTITUTION.md#a-active-constraint-spine).

## Constraints

- Remote library APIs differ by source and can change without notice.
- Import, login checks, WebView closure, local deletion, and ordinary refresh must never cause implicit remote mutation.
- Users need to understand which source and operation they authorize.

## Decision

Protocol v1 supports explicit remote-library write capabilities. A manifest declares the supported operations from `add`, `remove`, and `move`. Installation or update presents these operations separately from read-only network access. Adding an operation, changing its signed canonical request policy, increasing its resource policy, changing its applicable origin, or changing the trusted publisher is a capability escalation requiring approval.

**2026-11-05 consent supersession:** G-07 alone owns operation consent and supersedes this ADR's former default-off writeback/ADD/MOVE enablement and first-use receipt requirements. Ordinary non-destructive ADD/MOVE needs no additional app-specific permission or confirmation; destructive effects, including destructive MOVE and REMOVE, retain explicit manual authorization naming intent, effect and target. UI actions state when they affect the website and identify the destination remote shelf when applicable. Exact signed-policy, package integrity, effective-grant identity and credential admission remain mandatory; the installation/update/publisher-trust boundary above is distinct and not reconsidered or settled by this operation-consent correction. This binding desired rule is documentation only: protocol/producer/consumer cutover and runtime settings/receipt migration are not implemented here.

Only a direct user library action may initiate a remote write. Host API 1.1 requires the host to mint an immutable operation context carrying the exact signed method/origin/path/referrer/redirect policy and a complete parameter grammar: values are canonical fixed literals or typed host bindings, never extension-chosen operation/folder/mode/target values. A declared read cursor is omitted iff host input is absent and otherwise appears exactly once with the canonical non-empty host-issued cursor; this conditional-presence rule is signed/fingerprinted. Native transport validates the policy before every initial or redirect request. `add` additionally requires a one-use reconciliation token bound to source, book, package/version, capability grant and owner generation. Backup import, login-state checks, WebView completion, background refresh, extension installation, local data migration and read/search/detail/chapter contexts cannot trigger it. Failure leaves local and remote states explicitly reported rather than pretending they are synchronized.

Transport acceptance is the cancellation linearization point. Proven pre-accept cancellation is `CANCELLED`; only a typed `applied` / `already-present` result is `CONFIRMED`; every other post-accept result is `UNRESOLVED`.

Each pull/target/write/reconciliation sequence captures one immutable exact session and authority context; later stages never borrow a replacement foreground client. Overlapping pulls fence snapshot publication, and target lookup failures remain typed rather than empty success. After durable mutation begin, every suspending host lookup and lease recheck is inside the cancellation/error settlement region. Proven pre-accept cancellation revokes its token and settles `CANCELLED`, including availability, policy and local-selection lookups; it cannot leave an unrecoverable pending operation. Once transport was accepted, cancellation preserves `UNRESOLVED` and requires explicit reconciliation instead of claiming rollback.

Host API 1.4 companion favorites reuse this exact-operation admission, G-07 consent and reconciliation rather than a second website-write system. An exact signed companion policy chooses default stable-site-account identity or the explicitly versioned credential-bound mode in `source-policy-v1`; a missing website UID is never fabricated from a nickname or credential HMAC. Fresh recognized authenticated complete state, native credential/package/grant/owner fences, one native-only token preflight/mutation and independent readback remain mandatory. Current-site evidence establishes the advertised operation during integration review; an arbitrary runtime evidence digest cannot enable a write. Website-only ADD/REMOVE never changes local Library membership, organization or progress. Durable acceptance and settlement retain their captured authority across cancellation/process recreation; reconciliation is an explicit read-only observation, never an automatic repeated toggle.

## Rejected alternatives

- Pull-only forever: rejected because users requested direct supported website operations; operation consent follows G-07 rather than a blanket writeback opt-in.
- Treat read/network access as intent for a website mutation: rejected because exact direct operation/target intent and signed operation admission are independent of read access; destructive consent follows G-07.
- Trigger website writes from login or migration: rejected because local state transitions are not intent for an external mutation. G-07's removal of an ordinary-operation consent setting does not authorize dispatch from either event.

## Migration impact

**Historical Phase 3 scope/evidence, not current consent authority:** the following default-off and approval-setting receipts describe that delivered slice. Their conflicting operation-consent requirements are superseded by G-07 and the 2026-11-05 Decision amendment; package trust/capability admission, scope boundaries and historical results are retained, not claimed as new cutover evidence.

Phase 3 ports only the public typed Wenku8 fixture read/add path: explicit remote-favourites pull plus default-off, direct-user, add-only writeback. ESJZone, remote remove/move/folder actions and all automatic or bidirectional synchronization remain later Phase 4 scope. Legacy writeback settings are not imported or enabled automatically.

- A package without the declared operation, exact approved policy/context or exact one-use token cannot invoke it; native transport records zero calls. Adding/changing an operation policy during update blocks until approved, while a same-publisher policy-identical update preserves the explicit setting.
- Writeback is off after fresh install, transfer import and Hikari import, and all updates except a preserving update.
- Phase 3 covers remote-favourites read, add, grant denial, malicious read-context/redirect attempts, lifecycle linearization, pre/post-accept cancellation, partial/ambiguous failure, source/API change and zero-implicit-write paths. Later Phase 4 evidence covers remove and move.

Current cutover obligations remain pending: reconcile the affected protocol/schema/fixtures and signed producer/host consumers before runtime activation; migrate obsolete operation-consent settings/receipts without treating them as destructive authority or discarding durable unresolved attempts. Existing remote-library behavior seams must cover ordinary ADD/MOVE without extra consent, exact manual authorization for destructive MOVE/REMOVE, wrong-operation/target rejection, single-use token and credential/package fences, pre/post-accept cancellation, truthful partial/ambiguous outcomes and zero implicit writes. No new automatic-retry model or verification result is selected by this documentation edit.
