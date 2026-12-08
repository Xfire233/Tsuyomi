<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# ADR 0009: Stable remote identity and `updatedAt` progress conflict resolution

- Status: Accepted
- Date: 2026-08-08

## Problem

Local database IDs, display titles, URLs, layout page numbers, and raw scroll percentages are not stable enough to identify books, chapters, or reading positions across imports, extension updates, and reader modes.

## Constraints

- Extensions may be uninstalled and reinstalled without deleting library records.
- Chapter content and pagination can change.
- Horizontal, vertical, dual-page, and variable-height reply readers need compatible restoration semantics.

## Decision

A remote book is identified by `(sourceId, remoteBookId)`. Local database keys are implementation details. Book identity does not establish private website membership or grant access to account-owned content; [SOURCES](../architecture/SOURCES.md#account-handover-and-source-admission) defines durable source owners. An absent extension leaves the book record dormant while retaining metadata, shelves, tags, rating, and progress.

Progress uses a stable chapter ID when available plus a semantic locator: text anchor, character offset, chapter progression, and whole-book progression in descending precision. Reader implementations persist semantic position rather than treating a rendered page number or mutable scroll extent as canonical.

When two valid progress records conflict, the record with the newer `updatedAt` wins. A numerically later position does not win merely because it is further through the book. Equal timestamps use a deterministic protocol-defined tie break; they are never merged by taking maximum progress.

### Website chapter-history import — accepted 2026-10-12

An ESJZone website-history observation supplies a last-read chapter, but the inspected source provides neither a trustworthy reading timestamp nor an intra-chapter locator. It is not a competing timestamped progress record: fetch time must never be substituted for remote reading time, and chapter order must not establish recency.

Bulk import remains local-first: fill missing local history and leave existing local resume unchanged. Explicit per-book adoption is a local decision, not proof that the website event was newer. For the same admitted document preserve the valid existing intra-chapter locator; otherwise present chapter start honestly when the website provides no finer locator. Adoption can skip a separate confirmation only when local progress is absent, or when one trustworthy complete current directory for that original book contains both the local and website chapters and proves the website chapter is strictly later. Other position-changing adoption requires confirmation. Directory order provides only the shortcut criterion, not recency. Import/adoption never writes to the website.

**Per-entry tolerance — accepted 2026-11-04:** Reading and publishing website History still requires a complete authenticated observation; retain every admitted source entry. Bulk missing-history import may classify an entry as **not imported: chapter not listed in the original directory** only after successfully obtaining and independently admitting that original book's complete directory under the current source/package/grant/credential/owner authority. That entry remains visible with its reason and does not block the other verified entries. A mismatched book identity, failed/incomplete directory request or parsing, authentication/permission failure, retired authority or cancellation is not this soft outcome and still aborts the uncommitted operation. Do not infer another chapter, create an alias or use chapter readability as membership proof.

Commit the verified subset together through the existing protected-history transaction, preserving local-first conflict handling. Report actual imported, existing-local-progress-preserved and unmatched counts; expose the unmatched entry reason, including when no entry is imported. A mixed result is not full-batch success. Explicit per-book adoption still requires a verified member and cannot acknowledge an unmatched chapter as adopted. This supersedes the former requirement that every History target must match before any bulk import can succeed, not complete source reading, directory trust, progress precision or lifecycle fencing. Tests must cover mixed valid/unmatched input, all-unmatched input, existing and repeated local resumes, and fatal/stale/cancelled operations without uncommitted candidate publication.

In the protected transaction, re-read current local progress and revalidate the captured directory, authority and original shortcut decision before applying an adoption without confirmation. If local reading advances or the directory basis retires, do not commit on that stale decision or silently move backward; obtain fresh admission or require confirmation as applicable. Verify missing/local-ahead/local-behind history, same-document locator retention, incomplete or missing directory endpoints, an advance between preparation and commit, and cancelled/stale-source adoption at the existing host history/import seam. These are required behavior checks, not executed evidence or authorization to replay 0.5.0 admission.

Cancellation and authority loss before the protected transaction commits must reject and roll back its candidates. Once an admitted local transaction has committed, later cancellation does not undo that durable change: deliver its Library/Continue Reading invalidation independently of the old source result, while suppressing any stale import/adoption receipt. Keep acquisition cancellable and retain the original operation's cancellation checks through final transaction admission; only committed-change completion may be cancellation-safe.

### 0.5.0 local-publication identity and duplicate intake — accepted 2026-10-06

Remote identity remains unchanged. Local publications require a portable host-generated ID distinct from private Room row IDs, filenames, provider URIs and raw-byte fingerprints. Metadata edits, file renaming, cache rebuild and display-profile changes cannot change it. A fingerprint identifies original bytes, not a unique reading-state owner: independent copies may share identical bytes.

The maintainer selected confirmation on duplicate import, superseding the plan's proposed automatic same-byte association. After verifying matching bytes, offer association with an existing publication or creation of an independent copy; association never resets progress/bookmarks. Multiple matches require an explicit target, not the first match. An independent copy has a new publication ID and independent state. Different bytes/editions/formats remain independent by default; never merge by title or silently replace an original. Missing-original reassociation requires a verified matching fingerprint.

## Rejected alternatives

- Use local row IDs: rejected because they do not survive import or cross-host transfer.
- Use canonical URL alone: rejected because URLs can change while source identity remains stable.
- Keep the furthest numeric progress: rejected because rereads and intentional backward movement are valid.

## Migration impact

Flutter `aid` prefixes are normalized into source IDs and remote IDs. Existing `locatorJson` is preferred; legacy location and progress values are bounded fallbacks. Reader migrations must preserve semantic location across layout modes.

## Verification

- Identity remains stable when titles, URLs, or local row IDs change.
- Progress conformance tests cover newer-backward movement, stale-forward movement, equal timestamps, missing anchors, and chapter-content changes.
- Reader recreation restores the same semantic location within a documented bounded fallback.
