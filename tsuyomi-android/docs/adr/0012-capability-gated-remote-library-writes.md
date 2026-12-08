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

Transport acceptance is the cancellation boundary, not evidence that the site received a write. Proven pre-accept cancellation is `CANCELLED`. Only independent readback satisfying the original write's account, target and effect can confirm it. An ambiguous post-accept outcome stays `UNRESOLVED`, without automatic resend. A later observation may record `CURRENT_STATE_OBSERVED` against the original record version, target and account; it cannot confirm causation or settle other books or `IN_FLIGHT` writes.

Each pull/target/write/reconciliation sequence captures one immutable exact session and authority context; later stages never borrow a replacement foreground client. Overlapping pulls fence snapshot publication, and target lookup failures remain typed rather than empty success. After durable mutation begin, every suspending host lookup and lease recheck is inside the cancellation/error settlement region. Proven pre-accept cancellation revokes its token and settles `CANCELLED`, including availability, policy and local-selection lookups; it cannot leave an unrecoverable pending operation. Once transport was accepted, cancellation preserves `UNRESOLVED` and requires explicit reconciliation instead of claiming rollback.

Batch REMOVE is a sequence of individually authorized writes, not a new capability. At confirmation freeze the eligible targets, source, proven account/partition, package, grant and enablement revision. Bind modern-source items to that bounded session proof (allow only response changes attributable to this batch), legacy items to the same live client. Recheck at one-use token acquisition, actual transport acceptance and final commit for each item. Stop before the next write on external session change, redirect, revocation, cancellation or ambiguous outcome; never enqueue offline. Token issuance and `IN_FLIGHT` alone do not establish transmission. Report local effects, verified website outcomes, unresolved writes and unattempted items separately and only while their owner remains visible.

Host API 1.4 companion favorites reuse this exact-operation admission, G-07 consent and reconciliation rather than a second website-write system. An exact signed companion policy chooses default stable-site-account identity or the explicitly versioned credential-bound mode in `source-policy-v1`; a missing website UID is never fabricated from a nickname or credential HMAC. Fresh recognized authenticated complete state, native credential/package/grant/owner fences, one native-only token preflight/mutation and independent readback remain mandatory. Current-site evidence establishes the advertised operation during integration review; an arbitrary runtime evidence digest cannot enable a write. Website-only ADD/REMOVE never changes local Library membership, organization or progress. Durable acceptance and settlement retain their captured authority across cancellation/process recreation; reconciliation is an explicit read-only observation, never an automatic repeated toggle.

**Private favorites reads.** The [UI Constitution §6.3a](../design/UI_CONSTITUTION.md#63a-on-device-and-source-search-account-and-website-reads) reuses the installed publisher and effective read grant plus the persistent per-source `favoritesPullEnabled` choice (initially enabled). Disabling it retains isolated cache and retires the current read revision. Re-enabling permits a newly admitted read, including a freshness-eligible refresh; it never resumes a queued pull or verification from the old revision. Routine navigation, compatible package updates and same-session renewal need no new consent. The option is not identity or membership evidence and neither gates chapter checks nor authorizes a website write.

## Rejected alternatives

- Pull-only forever: rejected because users requested direct supported website operations; operation consent follows G-07 rather than a blanket writeback opt-in.
- Treat read/network access as intent for a website mutation: rejected because exact direct operation/target intent and signed operation admission are independent of read access; destructive consent follows G-07.
- Trigger website writes from login or migration: rejected because local state transitions are not intent for an external mutation. G-07's removal of an ordinary-operation consent setting does not authorize dispatch from either event.
- Per-refresh confirmation, a second receipt, or a short TTL: rejected because disclosed source approval and the persisted favorites setting already express the user's read choice. Reconfirming it on routine navigation would conflate permission, current authentication and the freshness of observed membership.

## Migration impact

The operation-consent cutover removes persisted ADD/REMOVE/MOVE switches and first-import prompt receipts from the domain, Room policy table, installer synchronization and UI. Room 17→18 retains source enablement, favorites-pull choices and their revisions, plus package/publisher/grant identity; it leaves durable pending/in-flight/unresolved reconciliation records intact. Transfer import neither disables ordinary ADD nor initiates a website write. Old permission receipts are not migrated into destructive authority.

Favorites pulls retain prior opt-outs and effective-grant identity. The read preference needs no new consent receipt. The separate multi-owner mirror migration is governed by [DATA](../architecture/DATA.md); retained mirror data is not write authorization.

COPY and ADD execute the selected destination; website-only ADD, including Wenku8, never pins locally. For ordinary website MOVE, selecting the target commits on Standard; E-ink retains target confirmation. Destructive effects always require explicit consent. A single REMOVE names the book and website effect. For local batch removal the extra website option is initially unchecked and offered only for a fixed, wholly removable set on one site and one confirmed account. Show the site, safely displayable account and count. The user's local action keeps its original meaning even if no website write is permitted; consent cannot be reused for other targets.

Existing remote-library behavior seams cover direct COPY/ADD/MOVE, destructive cancellation, wrong-operation/target rejection, one-use token and credential/package fences, pre/post-accept cancellation, truthful partial/ambiguous outcomes and zero implicit writes. Implementation is not runtime evidence; focused regression and changed-artifact acceptance remain separately recorded by their owners.
