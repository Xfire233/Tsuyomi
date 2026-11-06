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

The operation-consent cutover removes persisted ADD/REMOVE/MOVE switches and first-import prompt receipts from the domain, Room policy table, installer synchronization and UI. Room 17→18 retains source enablement, favorites-pull choices and their revisions, plus package/publisher/grant identity; it leaves durable pending/in-flight/unresolved reconciliation records intact. Transfer import neither disables ordinary ADD nor initiates a website write. Old permission receipts are not migrated into destructive authority.

COPY and ordinary ADD/MOVE execute the explicitly selected action/target without a permission dialog. REMOVE retains a fresh confirmation naming the exact book and website effect; it never saves reusable approval. A genuinely destructive MOVE requires the equivalent exact-effect confirmation, not a blanket MOVE switch. Current supported shelf MOVE only changes organization and does not destroy independently held content.

Existing remote-library behavior seams cover direct COPY/ADD/MOVE, destructive cancellation, wrong-operation/target rejection, one-use token and credential/package fences, pre/post-accept cancellation, truthful partial/ambiguous outcomes and zero implicit writes. Implementation is not runtime evidence; focused regression and changed-artifact acceptance remain separately recorded by their owners.
