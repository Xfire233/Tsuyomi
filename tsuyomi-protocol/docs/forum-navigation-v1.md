<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Forum navigation v1

`ForumThreadNavigation` is the source-to-host navigation projection for a thread. It is separate from `ReaderDocument`: the document tells the reader how to render one physical thread page; navigation tells the host which source catalogue routes refer to that page and which route must remain selectable.

Each catalogue entry has a stable source `entryId`, source `contentId`, `physicalPage`, source order, label, and role. Multiple alias entries may point to the same physical page/content. Semantic policy is host-owned: direct catalogue selection retains the exact requested entry; automatic previous/next moves between distinct physical pages in source order; non-directional restore chooses the canonical entry when present, otherwise the first alias. The host never fabricates a route absent from source data.

`ownerCatalogue` remains a host-owned optional navigation projection, never a source-supplied verified flag. Under the unreleased Host API 1.4 lazy forum-v2 contract, the host admits complete normalized candidate metadata and the explicit source-owned next-start chain without fetching every target body; chapter selection resolves and checks only that interval. Authored display order stays separate from declared chronology. Inconsistent selected endpoints affect only that chapter, not the whole directory or physical reading. Null next does not prove story end. See the [owning v2 boundary and legacy-cache rules](source-projections-v1.md#host-only-verified-catalogue-spans-and-adoption). Source identity/fingerprint, cancellation and owner/current-lease fences remain authoritative.

A history-resume locator may request a cross-page load after the navigation projection resolves its semantic post/floor target. A direct route must not be silently redirected to a different page by stale history. Page/floor/order are navigation fallbacks; `postId` remains the semantic reading anchor.

An implicit alias chosen to name a physical reading unit does not own the restored location. Its optional post target applies to explicit entry selection only; semantic resume retains the saved PID/body offset even when the physical page has no canonical entry.

A deliberate direct physical/reply entry opens that exact admitted target under the current source lease and document generation without a second app-specific confirmation. Ordinary story-end advance does not implicitly enter replies. Cancellation/retirement preserves the current document/location; no deliberate entry authorizes unrelated targets, writes or locator changes.

Source extensions return pure DTOs. The host owns request bounds, URL/origin checks, cancellation, cache admission, diagnostic redaction, derived-index persistence, and rendering.

Host API 1.4 carries this navigation shape in its versioned physical-page envelopes; source envelopes still forbid `ownerCatalogue`. The host derives metadata navigation and selected verified spans under the [current projection contract](source-projections-v1.md), with distinct bounded wrapper/Reader guards. Published forum-v1 remains readable; absent next-boundary metadata produces typed catalogue upgrade-required rather than a whole-thread rejection.