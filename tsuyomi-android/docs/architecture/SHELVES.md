<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Library shelves and smart collections

## Terms

One host book record is keyed by `BookIdentity`: `(sourceId, remoteBookId)` for a remote book or a portable publication ID for a local book. A collection is a named host Library view. A website mirror is an owner-scoped observation of website membership and folders, not a local collection or a second catalogue. The same remote book can be pinned locally and belong to more than one account's retained mirrors without acquiring multiple book identities.

| Collection kind | Membership source | Behavior |
|---|---|---|
| System | fixed host query | Continue reading and Read Later are fixed Library tabs; only Read Later accepts direct membership writes |
| Manual | `collection_book` many-to-many relation | create, reorder, nest for presentation, multi-select add/remove |
| Smart | validated local rule compiled to Room query | create, edit, observe live result; no stored result list |
| Subscription | source discovery intent + observed candidate ledger | data model only; direct user refresh after compatible source contract |

A book may belong to any number of manual collections. Parent/child collections arrange navigation only; a child does not inherit its parent's predicate or membership.

## Tables and invariants

```text
collection(id, kind, name, parentId?, displayOrder, ruleVersion?, createdAt, updatedAt)
collection_book(collectionId, bookIdentity, addedAt, displayOrder)
smart_rule(collectionId, version, astJson, compiledProjectionVersion)
subscription(collectionId, mode, sourceScope, queryJson, enabled=false)
subscription_candidate(collectionId, bookIdentity, firstSeenAt, lastSeenAt, isNew, lastSuccessfulRunId)
collection_refresh_run(id, collectionId, startedAt, completedAt?, completeness, outcome)
```

- `collection_book` is unique on `(collectionId, BookIdentity)`; creating a manual membership pins the book in the same transaction.
- Creating a manual folder from Detail uses one stable draft. Create the folder, establish any missing local book record, join it and pin it atomically. A failed attempt must leave no partial folder or pin; cancellation before submission writes nothing. This local operation never issues a website mutation.
- Manual collection ordering is stable and repaired transactionally after moves/deletes.
- Parent graph is acyclic and presentation depth is capped at two levels.
- System projections have fixed host identities and query definitions and cannot be renamed, deleted, hidden or reordered. Continue reading and Read Later are fixed tabs rather than root content nodes; only Read Later accepts direct membership writes. Recent-reading and dormant-source semantics remain available to local sort, recommendation, filter and smart-rule owners instead of separate system nodes.
- Smart collections cannot receive direct membership writes.
- Candidate deletion in replace mode requires a completed run marked complete.
- Source uninstall makes related book rows dormant; it does not delete collection relations.
- The Library root projection is a typed ordered sequence of books, local collections and source website-mirror roots. A book identity appears at most once. Rule sorts keep structural nodes first and sort only the book range; custom/manual order alone may intermix all root types.
- Every installed website-library-capable source and every retained source with local mirror state contributes exactly one default-visible mirror-root identity. That node can hold the current owner's projection or an unavailable state; its existence does not expose inactive accounts. Remote folders never become Library-root identities.
- Local annotations and Read Later outlive the root pin. Synchronizing a website mirror never inserts `library_entries`. An explicit rating, local tag or Read Later action creates an unpinned entry as needed without clearing an existing pin. Explicit local pinning, copying to the local root, or adding to a local manual collection creates or promotes an entry to `local_pin=1`; none of those actions writes to the website or prompts to add to website favorites. Explicit website-favorite ADD (across all sources, including Wenku8, ESJZone and Yamibo) offers an explicit `同时加入本地书架` checkbox checked by default when the book is not already locally pinned; confirming with it checked pins locally alongside the website ADD (on `CONFIRMED` website ADD for readback-capable modern sources, or after an admitted non-throwing `addRemoteLibrary` acceptance for legacy SDK sources without independent write readback, reported as `UNRESOLVED` pending refresh verification), while unchecking performs a website-only ADD. If the website ADD is rejected, cancelled, or fails before acceptance, the two effects stay truthful: never fabricate website membership and never execute the paired local pin (already locally pinned books remain untouched).
- A confirmed root unpin atomically clears the pin and direct manual memberships only. Rating, tags, Read Later, metadata, progress/completion, history, cache and website state remain. Removing from a manual collection only removes the selected membership; removing from Read Later only clears its flag. Re-pinning preserves annotations and retained local context. A mirror-only book offers no local unpin action. Local actions remain available without website write permission.
- Only a pin puts a book directly in the root book range or permits a manual membership. Read Later and Continue Reading remain independent host projections. Search, tag and smart queries consume currently displayable membership without materializing additional pins; merely retaining a book or local entry is not membership.
- Continue Reading uses durable actual Reader visits independently of pin, Read Later and completion. Admitting a real Reader document records a visit and retains its book identity/metadata; Detail/source browsing, cache work, preload and failed admission do not record visits. The projection deduplicates by BookIdentity, defaults to latest visit and includes completed and unpinned books. Existing valid durable Reader progress may seed historical continuity, never metadata-only rows. Visit timestamps and progress are separate: a revisit need not move the locator, and preview/cancel cannot advance either as a committed read.
- Portable export/import follows [DATA's Transfer v6 selection](DATA.md#transfer-v6-selection), including independent bookmarks and retained non-pins. Website mirror membership does not make a book or shelf portable.

### Active projections and return

The resumed destination owns the read. Register Room invalidation before the initial snapshot; merge overlapping changes and re-read affected dependencies rather than letting a suspended read clear newer work. Reader saves remain independent durable transactions. No hidden Library refresh or event replay is required: returning, resuming and restoring after process loss read the selected page again, preserving the caller tab, sort and viewport. Pager neighbours do not request their own lists. Detail needs folder destinations and grouping, not history, mirror books or global counts. Search, tags, rule editing and update settings request the deduplicated catalogue explicitly.

During a Detail or Reader round trip, only the caller’s still-admitted page may remain visible on return while it is read again. A known commit must update or invalidate affected rows and counts before they can be used again, even if its origin was cancelled after commit. A failed reread may retain valid rows, never a removed member or another account’s data. An unknown count is not zero. Retained website display never confers copy or write authority.

Only an open folder reads members. Aggregate manual counts by relation and count visible closed smart folders with the same rule, authorized owners, update scopes and instant used for open results. Re-evaluate time predicates at their next boundary, clock changes and resume. Group mirror targets in one pass; partial evidence has unknown counts, not zero. Batch visible card reconciliation by source and durable owner; do not reuse it for live operations or readback. On retirement immediately withdraw private projections, counts, markers, artwork and reports, including mirror-only smart results, and reject late publication. Keep independent local pins, history and Read Later.

## Website mirror projection and actions

Use the current readable, unfrozen owner binding for the requested source, not the active Browse selection. The common Library screen hosts the local root, website binding and website groups using the same card/slot and book identity. All entries to a binding share that projection and retain the caller's return path. Preserve structure-first rule sorts, usable fallback artwork, source-specific refresh notices, pending reconciliation, offline/stale and reverification/calibration states, and measured E-ink pagination under the [UI Constitution](../design/UI_CONSTITUTION.md#a-active-constraint-spine). Remove old routes only once their behavior has migrated.

Retained bytes, display admission and current membership alignment are distinct. Same-session cold restore may show an admitted cache; after interactive handover, show no previous owner's private metadata, counts, covers, directory or reports. Selecting a proved prior account does not align its stale mirror: synchronize that account before treating it as current. An unverified account is unavailable, not an empty website shelf. Valid cache shows first; automatic refresh becomes eligible after 30 minutes for favorites and 15 minutes for Detail. Cache reads and coalescing retain the same owner and intent; manual refresh bypasses age only, and offline use sends no request. Pausing favorites pulls keeps retained data, never relaxes isolation and does not pause independent Detail reads or chapter checking. Detail is canonical regardless of entry, not a shelf-specific copy; folder chapter checks do not batch-refresh synopsis or covers.

Website list evidence has distinct effects; the storage and reconciliation rules are in [DATA](DATA.md#room-v21-owner-scoped-website-state):

- Unbound controlled-browser preview is transient and may show the positives actually read. Bound partial observations can add/update only positives under the same current owner when source, account, page generation, policy and operation still match at publication. The user may explicitly retain available book information locally; neither preview nor partial evidence authorizes native mirror COPY, protected History import, absence-based deletion or live writes. Discard uncommitted observations after cancel, retirement or handover.
- Complete same-owner traversal proves absence only after verified per-page membership, target routes and a continuous, non-cycling pagination chain through the terminal page; only the terminal page needs the completion marker. An intermediate empty page with a valid next page is not an empty shelf. An admitted structurally valid empty first page with no next page can clear that owner's mirror; login, malformed/partial or cross-owner results cannot. No replacement affects independent local state.
- Exact admitted mutation readback is distinct from a snapshot. It confirms only its own original write; later state observations can reconcile eligible unresolved records without proving the earlier outcome.

Destination handling distinguishes local membership from website state. Drag and multi-select cannot write across sources or accounts. Removing within a website folder means explicitly unfavoriting on that website, not unpinning locally. Moving between website groups requires the current action and actual MOVE authority; Standard target selection submits and E-ink retains target confirmation. Visible behavior and consent stay with the UI Constitution; transport uses [ADR 0012](../adr/0012-capability-gated-remote-library-writes.md#decision).

A local bulk-removal confirmation may separately offer website unfavorite, unchecked by default, only when every target is removable for the same active source/account. Name the site, safe account label and count. Freeze the selected set, commit only the selected local effect transactionally and do not silently widen it to root unpinning. If checked, execute website effects serially. Bind a bounded session proof, package, grant, source-enable revision, owner/partition and exact targets at confirmation; legacy clients must retain their admitted live client. Each write needs its own token, ledger and independent readback. Recheck the captured controller and live authority at token acquisition, physical acceptance and final commit; a Cookie check or matching owner hash alone is insufficient. Continue only across response changes proven to be caused by this batch, never by recapturing an arbitrary current session. Stop starting writes after stale authority, cancellation, redirect or an unknown outcome; never queue offline or automatically resend. Distinguish local completion, verified website outcome, `UNRESOLVED` (possibly submitted) and `NOT_ATTEMPTED`; report only the currently authorized owner's details and counts.

## Smart rule language

The persisted rule is a typed AST, not executable text:

```text
All([ SourceIn, Any([TagContains, AuthorContains]), Not(IsDormantSource) ])
```

Initial predicate set:

- `SourceIn(sourceIds)`;
- `InManualCollection(collectionIds)`;
- `TagContains(all|any, normalizedTags)` and `FacetIn(sourceId, facetIds)`;
- `TitleContains(terms)` and `AuthorContains(terms)` over normalized Room book metadata;
- `StatusIn(ongoing|completed|hiatus|cancelled|unknown)`;
- `RatingBetween(min,max)`;
- `AddedWithin`, `LastReadWithin`, `MetadataUpdatedWithin`;
- `ProgressIn(unstarted|reading|finished)`;
- `HasUnresolvedUpdate` and `IsDormantSource`.

The compiler validates depth, node count, term size, version and the existing 900-rule-parameter budget. Evaluation is parameterized SQL over Room, not executable rule text or an extension call. Results come from locally pinned books **or** currently displayable website members, deduplicated by `BookIdentity`; inclusion is not a local membership write. Resolve book identity and source predicates from the shared book, not an optional local entry. Use normalized local tags and admitted remote tag matches. `HasUnresolvedUpdate` only sees an authorized result scope from [DATA](DATA.md#scoped-chapter-update-persistence).

The app supplies the current readable `(source_id, durable_owner)` set and generation; the database module does not depend on security. Join the nonfrozen, in-scope remote membership as outer-visible `active_rm` alongside the optional `le` row. Effective added time is `COALESCE(le.added_at_epoch_second, active_rm.first_observed_at_epoch_second)`; an existing local entry supplies its local time, and genuinely unknown times stay NULL. Nullable atoms (e.g. rating and dates) evaluate to false on unknown input **before** `All`/`Any`/`Not` composition, so a single negation of such an atom is true. Sort is separate from the rule.

Load the readable owner set into a SQLite TEMP table rather than spending the saved rule's 900 binds. A TEMP table belongs to the physical connection, not the transaction. In one reserved connection and query operation, initialize it empty, populate this query's scope, execute and fully consume results, then clear before release. Do not share it with concurrent queries or switch connections. Reinitialize on every use even after cancellation, rollback or failed cleanup; a stale scope must not be observed. Recheck ownership generation before publication; discard retired results. Empty or multi-source scope must work even for a saved rule using all 900 parameters.

## Chapter-update scope

`UpdateCoordinator` checks chapters, never synchronizes favorites, mutates a website or fills book metadata. Global `include_remote_favorites` defaults on and adds eligible currently aligned mirror members to independent local pins; the per-source favorites-pull setting is separate. Dedupe local and mirror eligibility by `BookIdentity` per run. Frozen, excluded and disabled mirrors do not participate. Report genuine prerequisite and probe failures without fabricating book candidates or failing unrelated sources. An owner-qualified, currently aligned and displayable retained mirror may contribute candidates without foreground custody, but membership never grants native credentials, login, WebView recovery or writes. A retired account does not cancel independently eligible local pins.

A scoped entry scans only its requested sources. Reuse an active run's progress only when it actually covers that scope and its owner bindings match; otherwise report busy. Apply admission when claiming, including any re-claim inside `startSession`, resuming, merging, probing, committing and publishing reports. [DATA](DATA.md#scoped-chapter-update-persistence) owns the durable lease/session and result scope. Source availability alone does not imply `updateCheck`: a capable ESJZone can participate, while a Yamibo package without it is skipped at capture as unsupported without starting QuickJS for an empty workload. Keep real failures distinct. Pace each source initially at an injectable, tunable 400 ms between book probes; rate limiting stops the remaining probes for that source for this run, not other sources.

### Cutover regression seams (required, not executed)

- Shelf, smart-query and Transfer projection: mirror 50 books with three explicit pins; the root does not flatten the mirror and export does not select untouched members. Rate/tag/mark Read Later without pinning; add to a manual shelf and verify it pins. Cover continuous first observation, local-date precedence, unknown-rating/date negation, dual membership dedupe, empty and multi-source owner scopes, 900-bind saved rules and cancellation with connection reuse.
- Production mirror/detail and update routes: verify cache-first/offline and 30/15-minute freshness, independent pull and update choices, source-limited/coalesced update scope, unsupported and rate-limited sources, distinct local/remote action effects and correct origin return. Cover both modern and legacy batch paths: owned evolution permits the next write; external switch before the second write stops it and removes A's report; first write accepted without readback is unresolved and the second was not attempted.

## Source subscription collections

A subscription is an explicit discovery query. Its source scope, keyword/tags/author/facet inputs, and request rate are validated against the installed extension's declared discovery contract. It is not a generic remote query blob.

```text
user refresh
→ source extension discovery request
→ typed CandidatePage { items, complete, next? }
→ run audit
→ candidate ledger
→ collection UI
→ user explicitly adds selected candidate to library
```

`incremental` only adds/updates seen candidates. `replace` removes stale candidates after a complete successful refresh. New badges clear only when the user views the collection or explicitly marks them read. A subscription refresh never changes source website favorites, local manual shelves, or library membership without user action.

Phase 3 implements system, manual, and smart collections. Subscription execution waits for the source discovery API after the Wenku8 read path is stable.

## Hikari migration

- Folder records become manual collections; legacy one-folder placement becomes one explicit membership.
- Simple tag/source/author/title/update/rating/date rules migrate to the AST.
- Legacy `section` maps only when the source provides a stable normalized facet; otherwise it becomes a disabled draft warning.
- Legacy subscription membership and sync metadata are imported for audit only; no remote query or source configuration is enabled.
- User-created folder cover file paths are discarded; visual covers are reselected locally.

## UI and E-ink

Collection list/result state is a single `StateFlow` per screen. Multi-select and paging commands are explicit. In E-ink profile, collection paging/reorder/refresh use stable fixed chrome and textual state; swipe-only gestures, animated result replacement, and color-only new/update badges are prohibited.
