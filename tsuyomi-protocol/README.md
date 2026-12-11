<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Tsuyomi Protocol

Platform-neutral contracts shared by Tsuyomi hosts and source tooling:

- portable transfer data (`tsuyomi-transfer` v6 output with strict v1–v6 input);
- reading locators and progress merge rules;
- `.hxp` extension manifests and package integrity, including optional integrity-covered strict static monochrome SVG `display.icon` assets (`1..16,384` bytes, defined in [`hxp-manifest-v1.md`](docs/hxp-manifest-v1.md#optional-monochrome-display-icon));
- signed read-only `hxp-update-check-v2` requests, normalized complete chapter evidence, and append-only admission fixtures;
- versioned [source search v1](docs/source-search-v1.md) descriptors, typed intent/page/error arms, bounded two-step `network-only` GET execution (with an optional single `network-only` fetch through the host's serialized user-verified browser `GET` transport when an eligible un-leased foreground `GET` step is challenged) and exact paused-step recovery (Host API 1.3);
- explicit [search-v2](docs/source-search-v2.md) semantic GET/read-only POST negotiation and purpose-preserving passive media, with revision-2 generic policy and trusted raw-body source parsing; published v1 stays immutable;
- authenticated [source-policy-v1](docs/source-policy-v1.md) companion admission and native desired-state favorite operations; separately versioned [Home-v2, account/history/favorites/forum-v1 and negotiated forum page V2](docs/source-projections-v1.md) projections (Host API 1.4), including credential-owned read-only nullable account IDs, bounded two-GET post resolution and same-response typed selected catalogue provenance, retaining every earlier closed contract;
- complete selected-source forum V2 catalogues up to 4096 candidates (Host API minimum 1.5.0 for policies above 256), with immutable V1 limited to 256 and smaller 1.4 policies still compatible; authored display order and the full next-start chain do not require eager chapter-target fetching;
- separately negotiated [forum page V3](schemas/source-forum-v3.schema.json) (Host API minimum 1.6.0), preserving physical listed document order while carrying an independent producer-owned all-author chapter chronology; immutable V1/V2 packages remain legal within their declared Host API ranges;
- deterministic fixtures and conformance suites.

The protocol contains no Android, iOS, Compose, SwiftUI, or database-specific API. `hikari_novel_backup` is a legacy Flutter import format, not a Tsuyomi output format.

Protocol package metadata is independently versioned at **0.4.0**; Host API **1.4.0** is a compatibility floor, not the protocol package version. The companion is the exact authenticated `assets/source-policy-v1.json` asset on existing signed-v1 or manually imported local-unsigned-v2 HXP packages. Its publication does not grant website writes: dedicated-account current-site evidence and host verifier/install/trust/activation/transport admission are required. Synthetic fixtures declare no ESJZone/Yamibo write policy or live compatibility.
The companion can also declare [host-only public book URL recognition](docs/source-policy-v1.md#host-only-public-book-url-recognition): a closed numeric path/query grammar prevents private browser URLs from reaching JavaScript before the unchanged BOOK_URL lookup proves source/book identity. It creates no GET, browser or ordinary transport grant.


The current transfer shape is [`tsuyomi-transfer-v6.schema.json`](schemas/tsuyomi-transfer-v6.schema.json). It replaces implicit remote book IDs with explicit `remote` or `local` identities. Local records preserve a portable publication UUID, format, original size/SHA-256, optional cover resource ID and TXT normalization choices; they never carry original bytes, provider paths, URI grants or network permission. Bookmark documents must belong to their enclosing book. A metadata-only restore without independently verified original bytes is a missing, re-associable publication, not an offline-ready book.

V6 progress may carry its document `revision` (a non-empty string of at most 256 characters), preserving semantic reading positions through metadata/archive recovery. Same-ID original fingerprint conflicts retain the destination's original association independently of newer ordinary metadata; transfer timestamps do not authorize replacement of original bytes.

Unreleased V6 remote books preserve optional `coverPurpose:"public"|"source-authenticated"` alongside an HTTPS `coverUrl`; absence means source-authenticated legacy provenance. Emit purpose only with an actual cover. Old V1–V5 shapes stay immutable and decode covers as source-authenticated. A restore never relabels old private cached bytes public or grants network/source credentials; local books cannot carry remote cover purpose. Public/media URL exfiltration trust and purpose-preserving cache isolation follow the source media owner. Unreleased `tsuyomi-transfer-v6.schema.json` also extends the portable Reader theme enum with six additional keys (`sepia`, `mistBlue`, `blushPaper`, `warmNight`, `midnightBlue`, `custom`, for 11 total themes), keeping v1–v5 closed to the original five keys.

V1–v5 remain closed, remote-only input contracts; their identities and chapter-start/bookmark migration rules remain unchanged. See [`transfer-v5.md`](docs/transfer-v5.md), [`transfer-v4.md`](docs/transfer-v4.md), [`transfer-v2.md`](docs/transfer-v2.md) and [`transfer-v1.md`](docs/transfer-v1.md) for those legacy boundaries. Reader source-wire contracts are documented in [`reader-document-v1.md`](docs/reader-document-v1.md); source packages cannot manufacture host-owned local identities or resource grants. See also [`forum-navigation-v1.md`](docs/forum-navigation-v1.md), [`hxp-manifest-v1.md`](docs/hxp-manifest-v1.md), [`hxp-host-api-v1.md`](docs/hxp-host-api-v1.md), [`hxp-package-v1.md`](docs/hxp-package-v1.md) and [`tsuyomi-repository-v1.md`](docs/tsuyomi-repository-v1.md).
