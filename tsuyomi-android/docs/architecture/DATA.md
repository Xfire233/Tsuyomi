<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Data architecture

## Ownership boundaries

| State | Owner | Storage | Portable transfer |
|---|---|---|---|
| Shared book catalogue | Host | Room `books` | Only books selected by the portable export rules below |
| Local entries, manual memberships, ratings and tags | Host | Room | Portable subset only |
| Reading locator and timestamps | Host | Room | Yes |
| Website mirror bindings, targets, memberships, protected observations and write reconciliation | Host, durable owner-scoped | Room | Never |
| Chapter-update policy, sessions, comparison baselines, unresolved chapters and undo | Host, scoped by candidate and read authority | Room | Never |
| Installed extension versions | Host | Room + verified package files | No |
| Publisher keys and capability grants | Host | Room / protected preferences | No |
| UI, reader, and global display preferences | Host | DataStore | Portable subset only; E-ink/device refresh preference is local |
| Source cookies and credentials | Host, source-scoped | protected credential storage | Never |
| Small extension-local state | Host on behalf of extension | quota-bound namespaced storage | No |
| Disposable cover/image cache | Host | `StorageRoot.CACHE` (`cover-*`, `128 MiB` / `4,000` entries LRU per partition) | No |
| Explicit offline chapter/forum illustrations | Host | `StorageRoot.NO_BACKUP` (`offline-cover-*`, `512 MiB` / `16,000` entries non-evicting per partition) | No |
| Import results and warnings | Host | Room audit records | No |

Extensions never own canonical library or progress records. Uninstalling an extension removes executable/package state and its optional source-local storage only after confirmation; books and progress remain dormant.

The global display preference is `auto`, `standard`, or `eInk`. The final2026-10-06 0.5.0 scope is monochrome E-ink, generic optimization and manual redraw only; the old persisted automatic/quality/balanced/fast override is superseded. No unimplemented advanced preference or unused color-panel capability state. Device classification/redraw epoch stay Android-local/derived, not portable. No separate browsing/reader E-ink switches; default E-ink pagination and explicit flow choice do not overwrite Standard requested-flow preference.

## Relational invariants

Room enforces these logical keys:

- collection: stable host ID, kind (`manual`, `smart`, or `subscription`), bounded acyclic presentation parent relation, and stable display order;
- manual collection membership: unique `(collectionId, BookIdentity)` and only valid for a locally pinned book;
- smart collection rule: one validated versioned AST per collection; evaluated from Room projections and never stored as mutable result membership;
- subscription candidate: unique `(collectionId, BookIdentity)` with source-refresh audit state;
- installed extension: unique `(extensionId, version)` with one active version;
- capability grant: unique `(extensionId, publisherKeyId, capability, scope)`;
- source credential partition: unique source/extension ownership, never joined into export queries.

Room row IDs are private implementation details and never appear in protocol documents, extension APIs, or durable file names.

### Library reads

Select ordered identities and read their book, local entry, availability, progress and normalized-order tags in one Room snapshot. Batches must preserve the selection order and full identity, not the order of an `IN` query or a remote ID alone. Never multiply a book by its tags, shelves or ledger records. Continue Reading orders explicit visits by second, nanosecond and identity; only valid progress substitutes for a missing visit. Neither completion nor unpinning erases a visit, and metadata alone cannot create one.

Count direct manual memberships of pinned books, including zero for an empty folder. Smart counts use the [same rules](SHELVES.md#smart-rule-language), evaluated at the same instant and under the same readable mirror and update scopes as entries, without loading the matching books. Day windows include the boundary second; the next possible change is the following second. Re-evaluate on clock changes and restore. Owner and scope batches do not consume any of the 900 rule parameters. Clear connection-local scope before and after use, including reuse after rollback. Invalidation signals prompt a fresh read; they neither grant authority nor replace revalidation before publication.

Batch reconciliation reads only within one source and durable actor. For each requested remote book return the most recently inserted active intent, otherwise the most recently inserted record, with its own operation, target, evidence and revision. Omit misses and unknown actors. A newer terminal record or a later wall clock cannot hide an active intent. This display lookup is not mutation admission or independent readback.

### Room v21: owner-scoped website state

`books` is a shared catalogue keyed by `BookIdentity`; a row proves neither local pin nor website membership. Local organization is defined in [SHELVES](SHELVES.md#tables-and-invariants). The v20→v21 cutover makes the mirror binding the authority for persisted mirror ownership and retires the single-slot `legacy-mirror-owner`:

| Record | Key |
|---|---|
| Mirror binding | `(source_id, durable_owner)` |
| Mirror target | `(source_id, durable_owner, target_id)` |
| Mirror member | `(source_id, durable_owner, remote_book_id)` |
| `protected_source_observations` | `(source_id, durable_owner, kind)` for favorites, history, display evidence, completeness and target pointers |

Targets and members reference their composite binding; members separately reference the shared book. A member can name a target before an observed target row exists. Protected observations do not require a binding: History and confirmed-write pointers can exist before the first shelf pull. Binding alignment is nullable; a matching owner without an alignment proof does not establish current membership.

Reads, writes, freezes, prefix deletion, snapshot restoration and exact-target membership checks carry the same owner. A persisted binding does not grant live authority. Use the current ownership and handover state from [SOURCES](SOURCES.md#account-handover-and-source-admission); no snapshot from an unknown, inactive or unaligned owner serves as current membership after handover. Store partial same-owner sightings as positive additions/updates only. Replace members and supersede older target pointers only on admitted complete same-owner coverage. An admitted positive member is known present; absence is known only from the applicable complete observation or a qualified exact-target fact. Missing actor or completeness proof is unknown, not complete. Display permission does not imply native COPY authority or authorize a website write.

`first_observed_at_epoch_second` means the host's first observation of that owner's membership, not the date the site added the book. Preserve it for continuous membership across complete replacement; backfill only known observation times and retain NULL where unknown. Removal from one owner's snapshot does not delete another owner's mirror, the shared book, local entries/memberships, progress, bookmarks, tags or downloads.

### v20 backfill and owner moves

Backfill old mirror and protected rows only when `legacy-mirror-owner` or `favorites-actor` supplies provable, non-conflicting provenance for those rows. Retain unknown rows in isolation; the account logged in at upgrade is not historical evidence. Proven same-identity promotion and explicitly approved signer transfer move the applicable binding, targets, members, protected observations, `favorite-target:<owner>:*` pointers, ledger references and proven cache bytes together. Do not overwrite an existing destination snapshot or union two snapshots into fabricated complete evidence. Isolate conflicts for the next complete same-account synchronization. Do not transfer undisclosed dormant accounts or revive a retired write token. A new interactive login is not an owner move.

For the v20 conversion, a protected actor must match the Favorites publication's full authority and observation time. A conflicting marker or display stamp leaves that projection unowned. Frozen v20 targets can be leftovers from earlier owners; their names stay quarantined. The v20 member update clock does not prove the first sighting.

A target pointer is attributable only when its exact source, owner, book and publication stamp match a native confirmed reconciliation record with captured credential and identity-mode evidence. Literal positives from list sightings and ACK-only pointers remain unowned. Preserve legacy ledger rows without treating their `CONFIRMED` state as readback evidence. A legacy ACK could have added or removed a member or changed its target in place: quarantine the affected owner projection when a same-owner or unattributed ACK could survive the latest proven complete publication. An older ACK is superseded only by an explicitly complete, later publication, not by a legacy marker or partial snapshot; a same-second clock tie does not prove ordering. Independently attributable History remains usable. Quarantine scopes are excluded from normal Room queries and mutations.

Finish identity recovery, owner and observation migration, and scoped update-ledger migration before the new shelf, smart-query and update consumers read them. From the first Room v21 or new credential-envelope write, recovery is forward-only; an older APK must not reopen upgraded data. Recovery of an uncommitted package activation is a separate boundary (see [Credentials](#credentials)). This is the target cutover contract, not an applied migration or acceptance record.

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

Library actions update local state transactionally. Remote systems cannot share that transaction: each explicitly requested website mutation has its own durable ledger record. [ADR 0012](../adr/0012-capability-gated-remote-library-writes.md#decision) owns operation admission; UI Constitution G-07 owns consent.

The durable actor uses the existing `source-owner-v1` identity: `(sourceId, publisher fingerprint, proven real account ID or owned private credential partition)`, never cookie-name equality, package digest, grant fingerprint, encrypted-record revision or live request generation. Carry that actor through insert/conflict/latest/active/retry/UI queries and record-revision CAS. A missing historical owner stays unknown; it is neither attributed to the current actor nor allowed to block a new actor.

`PENDING_USER_ACTION → IN_FLIGHT → CONFIRMED / UNRESOLVED` describes the original operation; cancellation before acceptance is `CANCELLED`. Token acquisition or `IN_FLIGHT` alone does not prove the site received a write. Only the admitted original write's independent readback can record `CONFIRMED`. Process recreation retires pending confirmations and records accepted SDK/native work as unresolved without replay. A later complete same-actor read may settle an already-unresolved exact target as `CURRENT_STATE_OBSERVED`, with **prior outcome unknown**: matching and opposite current state both release the lock without claiming the earlier write succeeded. Capture eligible unresolved record revisions before traversal and CAS those records, or serialize with the existing mutation owner. A weak observation, a pull started before a later write, an unrelated target, and a read of an `IN_FLIGHT` record cannot settle it. A later desired-state change is a new explicit intent, not a hidden retry of the old toggle.

Import and background refresh never turn local changes into website writes. Local membership/progress survives remote failure, signer changes and readback recovery.

Transfer and Hikari imports first parse, validate and normalize a redacted review plan; an invalid envelope aborts before mutation, and invalid independent records are skipped without discarding unrelated valid records. Confirmation, original restoration, recovery, explicit retry and abort share the existing application import owner's mutex.

Before publishing `PREPARED`, discover and durably isolate the actual incoming object scope: book metadata and local entries/tags, candidate progress, exact completed-chapter/bookmark/manual-membership rows, target collections/rules/drafts, imported history keys, and only the reader/display preference keys present in the patch. Room persists this scope with the journal and enforces it at the SQLite boundary, including direct DAO and background writes. Original replacement/removal and association enter the existing publication mutation owner before checking that book's import scope. Reads and unrelated objects remain available; an incomplete or failed import is not a global navigation veto.

Large normalized/archive copies stay outside the publication mutation mutex; only final `PREPARED` publication joins it. Original-store recovery preserves live admission and archive-inspection handles while still reclaiming those same orphan jobs after process recreation. A replayed archive resumes only a fingerprint-matching pending promotion and finalizes its exact original receipt after Room metadata commits; a failed metadata merge rolls that promotion back rather than inventing availability.

The Room merge and `PREPARED → ROOM_APPLIED` transition share one transaction with retirement of that session's Room scope; rollback preserves isolation. At `ROOM_APPLIED`, Room objects are usable again and only uncommitted settings remain protected. DataStore checks and commits one **session ID + plan digest** receipt in the same transaction as the preference patch and settings-scope release. Replaying that session after success never overwrites later user settings; a new deliberate import of identical bytes still applies. A legacy digest-only marker is not proof of a particular session's commit: automatic recovery preserves current settings and the journal, and the existing Retry action explicitly discloses that it will reapply the backup settings and may overwrite current values. No default skip-settings action is introduced.

Startup identifies the durable scope before opening ordinary mutation surfaces, then continues recovery in application scope independently of the displayed route. Cancellation propagates and is never readiness success. `PREPARED` may be safely aborted; `ROOM_APPLIED` cannot roll back committed books. Abort releases only the matching session's Room/settings reservations, while failed cleanup remains an auditable retryable state. An original-containing archive is retained beside the normalized private journal with its own digest before `PREPARED`, so interrupted original restoration uses the same isolated session rather than losing its validated input. Orphan pre-publication settings reservations and journal files are reclaimed without discarding a pending session.

### Transfer v6 selection

The existing closed Transfer v6 shape and closed v1–v5 inputs do not change. Select books with local entries (pinned or retained non-pins), independent bookmarks, or local publication identity as before. Carry existing portable progress, completed chapters and annotations for the selected books. A catalogue row observed only through the mirror is not an export candidate. Export manual shelves and valid pinned memberships, never website mirror bindings/folders or smart results as portable manual shelves. An imported non-pin does not unpin an existing book; pinned manual membership remains required. Neither export nor import carries account/owner state, credentials, mirror data, protected observations, write reconciliation, update sessions/ledger/schedule or cache bytes. An explicit original-containing archive remains the separate format in [ADR 0008](../adr/0008-backup-and-flutter-import.md).

## Progress

Canonical progress contains `updatedAt`, stable chapter ID and document revision when known, text anchor, character offset, chapter progression, and whole-book progression. Transfer v6 preserves document revision through Room export/restore; legacy inputs stay closed and do not invent one. Rendered page number and mutable scroll extent are view state only.

Conflict selection follows protocol rules before writing Room. The newer valid `updatedAt` wins, including intentional backward movement. Legacy imports without row timestamps use the backup `createdAt` and retain a reduced-precision warning.

A mounted forum observation commits its canonical book lookup/metadata merge, semantic progress and optional first visit in one Room transaction. Equal merged metadata needs no book write; the observation still follows the same progress, visit and admission checks. Recheck the same captured source/document admission after suspended metadata lookup/write and before transaction completion. Retirement or cancellation rolls back metadata as well as progress/history; a late rejected observation cannot recreate a book or replace its metadata.

Website History is an owner-scoped source observation, not timestamped local progress. Its guarded adoption, including same-document locator retention and transaction-current validation against local progress, is specified by [ADR 0009](../adr/0009-stable-identity-and-progress.md#decision). A favorites observation or a foreground preview does not authorize protected history import.

## Credentials

Hikari credentials are never imported. New login state is created only by host-controlled WebView or explicit source authentication. Credential values are partitioned by source origin and are unavailable to transfer export, extension enumeration, Room library queries, normal logs, and diagnostics.

The concrete protected-storage implementation must use Android Keystore-backed keys and authenticated encryption. Cryptographic material, aliases, rotation, and recovery behavior are fixed before credential persistence code is added.

Same-publisher compatible package replacement and ordinary owned Cookie/UA evolution retain durable reading identity while live generations still retire and cancel old requests. Account ownership is bound only after a real authenticated account observation; encrypted metadata remains private and is not an authentication result for a new live request.

A signer change reuses the [single installer activation decision](../adr/0006-signed-extension-distribution.md#decision) and the existing explicit transfer/clear choice. Preserve recoverable old archive and protected credential/trust/policy/availability/selection state on activation entry, and persist an authenticated transfer intent (installation identity, old/new publishers, disclosed and approved active owner, progress) before commit. Package-byte replacement and `activePackage` are not commit points: `finishActivation()` successfully clearing the rollback journal is. Before that point restore the old package and state without rewriting destination Room/cache data. After it, recover forward only. At startup resolve the installer journal first, then resume the intent for the committed installation using the same owner boundaries: Room, normalized content/forum caches and compatible aliases, covers, then credential ownership. Those steps are idempotent; publish READY atomically only after completion. The intent tracks progress, not a second rollback decision. Clear retires old access without handing it to the new publisher; books and local progress remain in either case. Neither choice copies code or capability authority.

Decode a legacy `.owner` envelope with the complete legacy AAD, `partition.aad() + "durable-owner:$custody".encodeToByteArray()`. Verify its embedded publisher and owner, then atomically replace it with v2 bound to source/origin and publisher. A requested publisher mismatch is not file corruption and cannot delete a valid envelope. Credential lifecycle and account handover remain owned by [SOURCES](SOURCES.md#cookie-and-webview-lifecycle) and [ADR 0018](../adr/0018-keystore-aead-source-credentials.md#decision).

## Cache

Normalized ordinary content, Home, forum pages/indexes/catalogues/spans/boundaries and media bytes use the same durable actor, with request/query, content-contract/verifier and public/private media purpose where relevant. Compatible updates do not strand good offline bytes. Only an admitted installed owner or an explicitly approved signer transfer may bind exact proven old keys/owners; enumerate and read migrated documents, rebind compatible saved forum leases and dependency fingerprints, and copy actual media bytes. Unknown/unscoped historical provenance remains unknown, never adopted into a current actor. A saved-lease rebind permits compatible offline reading only: package/grant/session/credential-generation admission still governs every live request and publication. Caches remain bounded, evictable derived state, never canonical books/progress or portable credentials.

Normalized Detail and Directory record `fetchedAtEpochMillis` independently. Missing times in legacy envelopes are unknown; do not borrow shared `books.metadata_updated_at` or one payload's freshness for the other. A refresh failure does not replace an independently readable cache entry. [SOURCES](SOURCES.md#network-cache-and-diagnostics) owns admission of those reads.

## Scoped chapter-update persistence

The [candidate contract](SHELVES.md#chapter-update-scope) decides **what to check**. Result scope records **whose authority the read actually used**. A read under A belongs to A even for a local pin; only proven account-independent reads use a shared public scope. Do not turn unknown authority into public authority. B can check the same local pin afresh using only B's own or proven public baseline; local eligibility never exposes A's private titles, chapters or update state.

| v21 object | Persistence and visibility |
|---|---|
| `update_sessions` / `update_session_items` | Persist requested source scope and owner binding with the queue. Keep each item's eligibility basis separate from its actual result scope. Derive latest visible session, progress, reasons, titles, totals, pages and load-more from one authorized set. Retire stale mirror eligibility on handover; independently eligible local items must be re-admitted under current read authority, never replayed with the retired credentials or baseline. Close a queue with no executable items so it cannot hold the lease indefinitely. |
| `update_baselines` / `unresolved_updates` | Key by `(source_id, remote_book_id, result_scope)`; compare and write each probe only under its actual proven read scope. The first trusted baseline is silent; later trusted appends merge exact unresolved IDs. An ambiguous change does not silently rebase. Smart rules, badges, and exact completion reconciliation consume the same authorized scope. Locator position alone cannot consume a chapter update. |
| `update_ignore_undos` | Bind undo to original scope and ledger version; recheck current authority at transaction commit for ignore, undo and exact completion. An expired or retired token cannot restore another account's data. |

Completed report rows remain readable after a same-owner session renewal when the current result scope and any required mirror audience still match. Pending progress, claims, commits and Undo still require the current live generation.

`include_remote_favorites` is stored independently of source pull policy and defaults to on. Until T1–T4 acceptance, the production update runtime supplies no mirror eligibility, so the preference does not expand background discovery. Where no scope-proven title is available, the update report uses the remote book ID instead of relabeling shared catalog metadata.

Classify v20 rows only from proven provenance; preserve the rest as `LEGACY_UNOWNED`, outside active projections. Unknown, local candidacy and public result scope are distinct, never encoded as the same empty string. Revalidate the active generation within the host's existing source publication/retirement synchronization boundary before commit. A SQL filter, stored owner ID or earlier in-memory snapshot is insufficient to fence a race at commit or republish a retired report.

### Cutover regression seams (required, not executed)

- At Room migration/recovery and installed-source publication, exercise proven and unknown v20 rows, A/B sharing a book, partial versus complete (including proven empty) snapshots, first-observed retention, unresolved writes and target pointers. Interrupt promotion and signer activation around the installer commit and at the Room/cache/cover stages; prove old-state rollback only before commit, idempotent forward recovery after it, and no visible half-migrated ownership, undisclosed-account transfer or token revival.
- At the Room update store and production update journey, queue A then switch to B before claim/reclaim and during probing. Include a pinned book whose directory under A has a chapter absent under B. B can start a fresh check without inheriting A's baseline, badge, report counts/titles or undo; stale mixed queues settle without blocking unrelated sources. Prove scope-filtered ignore, undo and completion at the same owning commit seam.
