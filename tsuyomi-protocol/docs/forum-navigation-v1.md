<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Forum navigation v1

`ForumThreadNavigation` is the source-to-host navigation projection for a thread. It is separate from `ReaderDocument`: the document tells the reader how to render one physical thread page; navigation tells the host which source catalogue routes refer to that page and which route must remain selectable.

Each catalogue entry has a stable source `entryId`, source `contentId`, `physicalPage`, source order, label, and role. Multiple alias entries may point to the same physical page/content. Semantic policy is host-owned: direct catalogue selection retains the exact requested entry; automatic previous/next moves between distinct physical pages in source order; non-directional restore chooses the canonical entry when present, otherwise the first alias. The host never fabricates a route absent from source data.

`ownerCatalogue` is a host-derived, optional navigation projection. It is never accepted directly from an unverified HTML link list. The host creates an entry only after a bounded user-initiated build verifies that the resolved target has the expected thread ID, post ID, physical page, owner identity, and nonempty content. It is keyed by the source fingerprint/revision and becomes stale on source content change. Failure, cancellation, partial work, and a result with fewer than two verified entries are not cache successes.

A history-resume locator may request a cross-page load after the navigation projection resolves its semantic post/floor target. A direct route must not be silently redirected to a different page by stale history. Page/floor/order are navigation fallbacks; `postId` remains the semantic reading anchor.

An implicit alias chosen to name a physical reading unit does not own the restored location. Its optional post target applies to explicit entry selection only; semantic resume retains the saved PID/body offset even when the physical page has no canonical entry.

When a direct admitted physical entry is beyond the verified story boundary, the host retains that entry as confirmation intent without fetching its discussion page. The existing reply confirmation rechecks the same source lease and document/display generation, then opens the requested physical target rather than substituting the ordinary story-end boundary tail. Dismissal, cancellation or retirement retains the original document/location and discards the intent. This does not authorize implicit replies or whole-thread discovery.

Source extensions return pure DTOs. The host owns request bounds, URL/origin checks, cancellation, cache admission, diagnostic redaction, derived-index persistence, and rendering.

Host API 1.4 supplies this unchanged projection in the [source-forum-v1 physical-page envelope](source-projections-v1.md#forum-v1-one-initial-get-one-physical-page-parse): the initial page-1 builder/GET/parser returns navigation and content from the same observation. A source envelope forbids `ownerCatalogue`; only the host's independently verified derivation may populate that existing optional field. The wrapper has its own JSON guard and operation budgets without widening this schema or ReaderDocument.