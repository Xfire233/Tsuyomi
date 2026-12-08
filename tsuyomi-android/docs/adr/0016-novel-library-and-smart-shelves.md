<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# ADR 0016: Many-to-many novel library shelves and deterministic smart collections

- Status: Accepted
- Date: 2026-08-08

## Problem

A novel reader needs manual organization, continue-reading views, update triage, source/author/tag discovery, rating-based selection, and eventually source subscription shelves. Hikari's one-class bookshelf arrangement and preference-JSON smart shelf evaluation do not give stable multi-shelf membership, transactional behavior, efficient filtering, or a clean source-extension boundary.

## Research basis

- Mihon stores categories independently and models library membership as a many-to-many relation with indexed foreign keys; category behavior and update filters are separated from source implementations.
- Hikari already has valuable smart conditions (tag, source, section, author, title, update, rating, date), nested all/any groups, subscription `replace`/`incremental`, and new-item markers.
- Hikari's smart folders and memberships reside in settings JSON and are evaluated from UI/controller paths. Those mechanisms are not carried forward.

No code is adopted. Mihon is Apache-2.0; any later source adoption requires the normal notice process.

## Decision

The host library uses typed collections with stable host IDs:

- `manual`: user-created shelves with explicit many-to-many book membership;
- `smart`: a local, deterministic rule over host-owned book projection data;
- `subscription`: an explicit source-discovery intent plus an observed-candidate ledger.

Collection hierarchy is presentation-only: parent collections group navigation without altering membership. System projections have immutable identities and query definitions; the [UI Constitution](../design/UI_CONSTITUTION.md#a-active-constraint-spine) owns presentation. Continue Reading and Read Later are fixed Library tabs, not duplicate movable root nodes; recent-reading and update data are used by existing projections rather than separate root nodes. Only Read Later accepts explicit membership writes. Manual collection presentation depth is capped at two levels. A confirmed drop-to-create operation atomically creates the named manual collection and both pinned memberships.

A smart rule is a versioned, bounded AST: `all`, `any`, `not`, and typed predicates over identity, manual membership, normalized tags/facets, book metadata, rating, dates, progress, authorized unresolved update state, and dormant state. Human text predicates use normalized Room data. There is no arbitrary SQL, JavaScript, regular expression, source HTML, or network condition in a smart rule.

Smart membership is computed from Room projections and is never stored as a mutable duplicate list. Room invalidation re-evaluates affected collection flows after a transaction. Rule schema validation limits AST depth, node count, term size, and supported fields before persistence; unknown rule versions are read-only/disabled rather than guessed.

Smart evaluation includes both local pins and the currently displayable owner-scoped website members, without changing either membership. As specified in [SHELVES](../architecture/SHELVES.md#smart-rule-language), the app supplies active scope to the database, not a credential dependency. A connection-local TEMP table preserves the existing bind budget and keeps scope out of the stored AST. Owner-generation invalidation and transaction invalidation both matter; a result computed for a retired owner cannot be published.

A subscription collection is not a remote write target and does not run automatically in Phase 0–3. A direct user refresh invokes a declared extension discovery operation and records candidates using stable source identity, first/last seen timestamps, source-response completeness, and `isNew`. `incremental` retains earlier candidates; `replace` removes only candidates absent from a successful, complete response. A failed, cancelled, or incomplete response never removes candidates. Subscription candidates are local-only until direct user promotion to library membership; subscriptions never write remote data.

## Rejected alternatives

- One mutable `classId` per book: rejected because books legitimately belong to several shelves and it conflates placement with source ownership.
- Persist smart result IDs as canonical membership: rejected because results become stale and duplicate database query semantics.
- Restrict smart results to pins or implicitly pin all matched favorites: rejected because the former requires needless copying to use smart rules and the latter changes root membership and export selection without user intent.
- Add one pair of source/owner binds per readable mirror to the compiled rule: rejected because an existing valid rule may already use its full 900-parameter budget.
- Execute arbitrary user rules or extension code against the host database: rejected for security, performance, portability, and migration reasons.
- Silent scheduled source refresh: rejected by the local-first policy; it can create unexpected network activity and source-side load.
- Treat a smart collection as a remote favorite folder: rejected because local organization and website mutation must remain separate.

## Migration impact

Hikari manual folders map to manual collections and explicit memberships. Compatible local smart conditions map into the typed rule AST. Unsupported conditions and all subscription source queries import as disabled drafts with warnings; neither source enabling nor remote synchronization occurs. Existing subscription `replace`/`incremental` semantics are retained only after a source declares a compatible discovery contract.

Room v21 uses owner-qualified membership without rewriting saved rules or reducing their parameter budget. Apply [SHELVES](../architecture/SHELVES.md#smart-rule-language) and [DATA](../architecture/DATA.md#room-v21-owner-scoped-website-state) for first-observation and missing-value semantics; neither fabricate a website join date nor migrate mirror membership into the local Library.

## Verification

- Foreign-key, unique-membership, collection-cycle, sort-order, and system-collection tests cover the relational invariants.
- Rule parser/compiler tests cover validity limits, all/any/not precedence, normalized text matching, time boundaries, and source update invalidation.
- A source refresh proves complete replace, incomplete response, incremental merge, duplicate identity, new-marker clearing, cancellation, and no implicit remote write.
- System-projection verification distinguishes immutable definitions from their current presentation; only Read Later accepts membership writes.
- Folder-drop verification proves cancel is a no-op and confirm atomically creates the named collection with both memberships.
- E-ink and standard profiles expose the same collection actions through explicit pagination and non-color-only update state.
- The Room smart-query seam must cover active-owner change, no readable mirrors, duplicate local/remote membership, local added-time precedence, unknown atom negation, scoped updates, and a saved 900-argument rule after cancellation and physical connection reuse.
