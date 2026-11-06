<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Data architecture

## Ownership boundaries

| State | Owner | Storage | Portable transfer |
|---|---|---|---|
| Books, shelves, ratings, tags | Host | Room | Yes |
| Reading locator and timestamps | Host | Room | Yes |
| Installed extension versions | Host | Room + verified package files | No |
| Publisher keys and capability grants | Host | Room / protected preferences | No |
| UI, reader, and global display preferences | Host | DataStore | Portable subset only; E-ink/device refresh preference is local |
| Source cookies and credentials | Host, source-scoped | protected credential storage | Never |
| Small extension-local state | Host on behalf of extension | quota-bound namespaced storage | No |
| Chapter/image cache | Host | cache/files with bounded metadata | No |
| Import results and warnings | Host | Room audit records | No |

Extensions never own canonical library or progress records. Uninstalling an extension removes executable/package state and its optional source-local storage only after confirmation; books and progress remain dormant.

The global display preference is `auto`, `standard`, or `eInk`. The final2026-10-06 0.5.0 scope is monochrome E-ink, generic optimization and manual redraw only; the old persisted automatic/quality/balanced/fast override is superseded. No unimplemented advanced preference or unused color-panel capability state. Device classification/redraw epoch stay Android-local/derived, not portable. No separate browsing/reader E-ink switches; default E-ink pagination and explicit flow choice do not overwrite Standard requested-flow preference.

## Relational invariants

The initial Room model must enforce these logical keys:

- collection: stable host ID, kind (`manual`, `smart`, or `subscription`), bounded acyclic presentation parent relation, and stable display order;
- manual collection membership: unique `(collectionId, sourceId, remoteBookId)`;
- smart collection rule: one validated versioned AST per collection; evaluated from Room projections and never stored as mutable result membership;
- subscription candidate: unique `(collectionId, sourceId, remoteBookId)` with source-refresh audit state;
- installed extension: unique `(extensionId, version)` with one active version;
- capability grant: unique `(extensionId, publisherKeyId, capability, scope)`;
- source credential partition: unique source/extension ownership, never joined into export queries.

Room row IDs are private implementation details and never appear in protocol documents, extension APIs, or durable file names.

### 0.5.0 local-publication lifecycle — accepted scope 2026-10-06

These invariants govern the local-publication implementation. Room v14 preserves existing remote data and rekeys the shared book state to explicit remote/local identities without destructive fallback; transfer v6 preserves the closed legacy v1–v5 input boundaries.

- Import keeps a complete application-private durable original, independent of later provider availability; no URI-reference mode selected. Originals/indispensable resources are not LRU cache and survive cache clearing or Library unpinning. Android uninstall removes them; archive recovery is defined by ADR0008.
- Portable publication ID and verified byte fingerprint have distinct roles. ADR0009 owns user-confirmed duplicate association/independent copy, not automatic merging. Originals, metadata, rebuildable rendition/index/page plans, remote caches and per-job staging have distinct lifecycles.
- A same-ID format/size/SHA-256 conflict retains the existing original descriptor and availability, including a missing-original reassociation descriptor. Import review reports it independently of the ordinary newer-title/author merge; metadata timestamps never detach admitted originals.
- File admission and Room commit are recoverable stages, not a cross-filesystem ACID transaction. Cancellation, provider failure, insufficient space and process death must preserve existing books and give truthful per-book results; cleanup touches only the job's uncommitted data.
- Two separately confirmed deletes: remove private original/resources while preserving metadata, collections, progress, history and bookmarks as a missing/re-associable publication; or remove that publication's original and all its reading/library state, including independent bookmarks. Neither deletes the provider's original file, another publication, global preferences or remote source data.
- Cancel/invalidate active Reader/import/layout/resource owners before deletion. Recover interrupted file/Room removal consistently; late callbacks cannot recreate deleted books or erase retained state. Missing-original state is not an uninstalled-source error.
- Portable metadata excludes original bytes, paths, provider URIs, credentials and derived layout. Optional original-containing archive is an explicit separate versioned manifest/digest/path/quota-validated recoverable export, not an expanded transfer v5.
- **2026-11-05 consent supersession:** [UI Constitution G-07](../design/UI_CONSTITUTION.md#a-active-constraint-spine) replaces the earlier optional per-book HTTPS permission/default-off state; READER owns resource admission, not a parallel consent rule. Publication ID/original digest and current admitted public origins/resource types still bound all resource work. No source cookie/capability inheritance or portable network authority: backup restore and independent duplicates re-establish current host admission without an added ordinary-use consent barrier. Loss of authority and late callbacks obey the active owner/epoch. This docs-only rule does not implement stored-permission migration/runtime cutover or choose a new media schema/transport/grant model; original/resource deletion and state-preservation safeguards above remain unchanged.
- A verified local original may retain a bounded native admission record beside its private bytes. This derived record stores validated catalog/navigation/resource descriptors and compatibility findings, never chapter prose, executable handles, layout, provider authority or network grants. Bind it to publication identity, original format/size/SHA, parser/normalizer revisions and parse options; validate it before reuse. Stage and atomically publish it through the existing original owner, charge it against the existing private-store budget, and remove it with either original-removal scope. EPUB record v2 distinguishes lazy catalogs from legacy eager catalogs: a declared all-fixed spine persists one canonical reading-unit identity, source segment order and deterministic directory-fragment routing without chapter bodies; anchors and body resource descriptors are admitted only by successful requested-window loads. Runtime windows are bounded and rebuildable, not portable authority. Record v1 remains readable with its original fixed sequence, anchors and semantic revision; writing the current record does not silently reinterpret old progress. Missing, corrupt or obsolete records require catalog re-admission without changing original, identity or reading state, and never justify a whole-book EPUB body scan. Failure preserves user-owned data and is reported truthfully.
- EPUB cover selection prefers the manifest `cover-image` property, then accepts an explicit legacy `meta name="cover"` reference in either supported EPUB version. Both paths use the same admitted resource checks; the first spine image is not an implicit cover. For an already imported EPUB with no cover ID, bounded cover-only recovery may use its verified private original without reimporting or reparsing chapter bodies. Persist the admitted cover resource before conditionally filling only the missing cover ID for that same available original; preserve book identity, original bytes, progress, bookmarks, history and unrelated metadata. Recovery and removal share lifecycle fencing so late work cannot recreate deleted resources or records. Missing-cover results may be reused for the exact original within the bounded process cache, never treating cancellation as a successful absence.

## Transactions

Library actions update local state transactionally. Remote systems cannot share that transaction: each explicitly requested website mutation has its own scoped durable ledger record. Ordinary COPY/ADD/MOVE needs no extra permission; a genuinely destructive effect retains the exact manual confirmation owned by UI Constitution G-07.

The durable actor is `(sourceId, publisher fingerprint, proven real account ID or owned private credential partition)`, never cookie-name equality, package digest, grant fingerprint, encrypted-record revision or live request generation. Carry that actor through insert/conflict/latest/active/retry/UI queries and record-revision CAS. A missing historical owner stays unknown; it is neither attributed to the current actor nor allowed to block a new actor.

`PENDING_USER_ACTION → IN_FLIGHT → CONFIRMED / UNRESOLVED` describes the original operation; cancellation before acceptance is `CANCELLED`. Process recreation retires pending confirmations and records accepted SDK/native work as unresolved, without replay. A fresh complete same-actor read may close an already-unresolved record as `CURRENT_STATE_OBSERVED`, with **prior outcome unknown**: matching and opposite current state both release the lock without claiming the earlier write succeeded. An incomplete first page never proves absence; a pull started before a later write cannot settle that record, and no read settles `IN_FLIGHT`. Capture eligible unresolved record revisions before traversal and CAS those records, or serialize with the existing mutation owner. A later desired-state change is a new explicit intent, not a hidden retry of the old toggle.

Import and background refresh never turn local changes into website writes. Local membership/progress survives remote failure, signer changes and readback recovery.

Transfer and Hikari imports first parse, validate and normalize a redacted review plan; an invalid envelope aborts before mutation, and invalid independent records are skipped without discarding unrelated valid records. Confirmation, original restoration, recovery, explicit retry and abort share the existing application import owner's mutex.

Before publishing `PREPARED`, discover and durably isolate the actual incoming object scope: book metadata and local entries/tags, candidate progress, exact completed-chapter/bookmark/manual-membership rows, target collections/rules/drafts, imported history keys, and only the reader/display preference keys present in the patch. Room persists this scope with the journal and enforces it at the SQLite boundary, including direct DAO and background writes. Original replacement/removal and association enter the existing publication mutation owner before checking that book's import scope. Reads and unrelated objects remain available; an incomplete or failed import is not a global navigation veto.

Large normalized/archive copies stay outside the publication mutation mutex; only final `PREPARED` publication joins it. Original-store recovery preserves live admission and archive-inspection handles while still reclaiming those same orphan jobs after process recreation. A replayed archive resumes only a fingerprint-matching pending promotion and finalizes its exact original receipt after Room metadata commits; a failed metadata merge rolls that promotion back rather than inventing availability.

The Room merge and `PREPARED → ROOM_APPLIED` transition share one transaction with retirement of that session's Room scope; rollback preserves isolation. At `ROOM_APPLIED`, Room objects are usable again and only uncommitted settings remain protected. DataStore checks and commits one **session ID + plan digest** receipt in the same transaction as the preference patch and settings-scope release. Replaying that session after success never overwrites later user settings; a new deliberate import of identical bytes still applies. A legacy digest-only marker is not proof of a particular session's commit: automatic recovery preserves current settings and the journal, and the existing Retry action explicitly discloses that it will reapply the backup settings and may overwrite current values. No default skip-settings action is introduced.

Startup identifies the durable scope before opening ordinary mutation surfaces, then continues recovery in application scope independently of the displayed route. Cancellation propagates and is never readiness success. `PREPARED` may be safely aborted; `ROOM_APPLIED` cannot roll back committed books. Abort releases only the matching session's Room/settings reservations, while failed cleanup remains an auditable retryable state. An original-containing archive is retained beside the normalized private journal with its own digest before `PREPARED`, so interrupted original restoration uses the same isolated session rather than losing its validated input. Orphan pre-publication settings reservations and journal files are reclaimed without discarding a pending session.

## Progress

Canonical progress contains `updatedAt`, stable chapter ID and document revision when known, text anchor, character offset, chapter progression, and whole-book progression. Transfer v6 preserves document revision through Room export/restore; legacy inputs stay closed and do not invent one. Rendered page number and mutable scroll extent are view state only.

Conflict selection follows protocol rules before writing Room. The newer valid `updatedAt` wins, including intentional backward movement. Legacy imports without row timestamps use the backup `createdAt` and retain a reduced-precision warning.

A mounted forum observation commits its canonical book lookup/metadata merge, semantic progress and optional first visit in one Room transaction. Recheck the same captured source/document admission after suspended metadata lookup/write and before transaction completion. Retirement or cancellation rolls back metadata as well as progress/history; a late rejected observation cannot recreate a book or replace its metadata.

## Credentials

Hikari credentials are never imported. New login state is created only by host-controlled WebView or explicit source authentication. Credential values are partitioned by source origin and are unavailable to transfer export, extension enumeration, Room library queries, normal logs, and diagnostics.

The concrete protected-storage implementation must use Android Keystore-backed keys and authenticated encryption. Cryptographic material, aliases, rotation, and recovery behavior are fixed before credential persistence code is added.

Same-publisher compatible package replacement and ordinary owned Cookie/UA evolution retain durable reading identity while live generations still retire and cancel old requests. Account ownership is bound only after a real authenticated account observation; encrypted metadata remains private and is not an authentication result for a new live request.

A signer change uses the existing single package-approval screen with an unselected **transfer session and compatible offline content** or **clear old session** choice, disclosing the union of old/new Cookie-origin scope. Transfer includes Cookie, UA, scope metadata and private partition; clear retires credentials/private cache access only after successful activation. Both retain books and progress, and neither copies code/capability authority. Cancel changes nothing. One short-lived installer rollback journal holds old archive plus protected credential/trust/policy/availability/selection state; activation and recovery share the existing credential/mutation owners. Failure or interruption restores that old state before executable source admission and keeps the journal until recovery completes, not as a permanent session-history vault.


## Cache

Normalized ordinary content, Home, forum pages/indexes/catalogues/spans/boundaries and media bytes use the same durable actor, with request/query, content-contract/verifier and public/private media purpose where relevant. Compatible updates do not strand good offline bytes. Only an admitted installed owner or an explicitly approved signer transfer may bind exact proven old keys/owners; enumerate and read migrated documents, rebind compatible saved forum leases and dependency fingerprints, and copy actual media bytes. Unknown/unscoped historical provenance remains unknown, never adopted into a current actor. A saved-lease rebind permits compatible offline reading only: package/grant/session/credential-generation admission still governs every live request and publication. Caches remain bounded, evictable derived state, never canonical books/progress or portable credentials.
