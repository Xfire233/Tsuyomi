<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# HXP Host API v1: network boundary

This document freezes the network portion of Host API v1. It is normative for Android hosts and HXP extensions once Phase 0 conformance fixtures are added. It does not grant a source API or a WebView object to extension code.

## Invocation

Extension code calls the asynchronous host method:

```ts
host.network.request(request: NetworkRequest): Promise<NetworkResponse>
```

The host independently verifies the active extension identity, manifest capability grant, runtime-lane cancellation state, and every field below. An extension must not rely on an unchecked client-side validation result.

## Request

```ts
type NetworkRequest = {
  url: string; // absolute HTTPS URL; origin must be manifest capabilities.network.origins
  method: "GET" | "HEAD" | "POST";
  headers?: Record<string, string>; // allowlisted end-to-end headers only
  query?: Array<{ name: string; value: string }>; // ordered host-serialized URL query; duplicates allowed
  queryEncoding?: "utf-8" | "gb18030" | "big5-hkscs"; // required exactly when query is present
  form?: Record<string, string>; // POST only, UTF-8 application/x-www-form-urlencoded
  utf8Body?: string; // POST only; mutually exclusive with form
  referrerUrl?: string; // optional HTTPS URL in the same manifest allowlist
  decode: "auto" | "utf-8" | "gb18030" | "big5-hkscs";
  cache: "default" | "network-only" | "validate" | "offline-only";
  semanticCacheKey?: string; // GET/HEAD only; 1–160 [A-Za-z0-9._:-] chars
};
```

`query` and `queryEncoding` are mutually required. The host encodes each bounded key/value with `application/x-www-form-urlencoded` rules in declaration order, appends the result to a query-free, fragment-free `url`, then applies normal origin and request-length validation. This permits signed extensions to describe legacy GET forms without embedding source-specific charset tables in the isolated runtime. `form` keys/values and `utf8Body` are bounded by the manifest request/CPU ceilings and a host hard cap of 64 KiB before encoding. Hosts must reject NUL header names/values and invalid UTF-8. Hosts supply and protect `User-Agent`, `Cookie`, `Host`, `Origin`, `Referer`, `Content-Length`, connection, proxy, `Sec-*`, and `Set-Cookie` headers; extensions cannot set or observe them. `referrerUrl` is validated and serialized by the host, or rejected.

The host follows at most five redirects. Each redirect must resolve to a declared HTTPS origin; otherwise the request fails with `NETWORK_REDIRECT_DISALLOWED`. POST redirect behavior follows the HTTP method rules but a resulting non-idempotent request is never cached. `semanticCacheKey` is namespaced by extension ID and active extension version; it exists only to unify source-declared equivalent GET/HEAD aliases.

`decode: auto` chooses BOM, then a syntactically valid HTTP charset, then UTF-8. Explicit decode is for legacy sources and is included in cache identity. A host must use a deterministic decoder and reject unsupported/malformed sequences according to its documented replacement policy.

## Response

```ts
type NetworkResponse = {
  status: number;                 // 100–599; HTTP status is a successful transport response
  finalUrl: string;               // allowed HTTPS URL after redirect validation
  headers: {
    contentType?: string;
    etag?: string;
    lastModified?: string;
  };
  text: string;                   // decoded, bounded by capabilities.network.maxResponseBytes
  decodeUsed: "utf-8" | "gb18030" | "big5-hkscs";
  cache: "fresh" | "validated" | "stale-offline" | "miss" | "bypassed";
  diagnosticId: string;
};
```

The response never exposes raw response headers, cookies, peer/TLS data, an OkHttp response, a stream, a WebView, Android objects, or another extension's cache. A host may return `NETWORK_RESPONSE_LIMIT` before allocating a body beyond its limit.

`offline-only` returns a `stale-offline` response only when a permitted cached record exists. The extension/parser must preserve that state when deciding whether metadata is current. A raw response enters only host-private transport cache; a normalized document cache entry is admitted only after its parsed protocol DTO validates.

## Failures

The promise rejects with one `HostApiError`:

```ts
type HostApiError = {
  code:
    | "NETWORK_INVALID_REQUEST"
    | "NETWORK_DISALLOWED_ORIGIN"
    | "NETWORK_HEADER_DISALLOWED"
    | "NETWORK_BODY_LIMIT"
    | "NETWORK_RESPONSE_LIMIT"
    | "NETWORK_TIMEOUT"
    | "NETWORK_CANCELLED"
    | "NETWORK_DNS"
    | "NETWORK_CONNECT"
    | "NETWORK_TLS"
    | "NETWORK_REDIRECT_LIMIT"
    | "NETWORK_REDIRECT_DISALLOWED"
    | "NETWORK_OFFLINE_MISS"
    | "NETWORK_DECODE"
    | "NETWORK_RATE_LIMITED"
    | "SESSION_REQUIRED"
    | "VERIFICATION_REQUIRED";
  diagnosticId: string;
  retryAfterMs?: number; // only NETWORK_RATE_LIMITED, bounded and advisory
  remediation?: "retry" | "open-login" | "open-verification" | "check-network" | "none";
};
```

Failure text is host-localized for users. Diagnostic detail is redacted: it contains no cookie, authorization, request body, raw HTML, secret query value, or JavaScript stack trace. Ordinary HTTP error statuses remain `NetworkResponse` so the extension can parse a documented source error page safely. The closed native update mode instead recognizes known HTTP failures as the existing bounded host failure types only after exact destination and network-only response checks; their raw private envelopes never reach JavaScript.

`SESSION_REQUIRED` and `VERIFICATION_REQUIRED` do not open a browser. The feature layer can offer a direct user action to start the manifest-approved controlled WebView flow. Completion, cache refresh, imports, and login checks are read-only.

## Optional source Home projection v1

An extension with signed `capabilities.home.enabled: true` may export `buildHomeRequest(cursor, selectedFilters)` and `parseHome(html, cursor, selectedFilters)`. The host calls these entry points only after an explicit user load, filter-apply, or next-page action. Route entry, restoration, login return, and process recreation perform no implicit Home request.

`parseHome` returns a platform-neutral `SourceHomePage` with `schemaVersion: 1`, one bounded title, at most 16 named filters, at most 16 named sections, at most four optional typed feature destinations, and at most 100 normalized book summaries across the page. Filter, section, and feature IDs use `[A-Za-z0-9._-]`; selected filter values must name declared options. A feature destination contains only bounded display text plus an opaque normalized filter selection that the host may explicitly load and cache; it cannot carry a URL, layout instruction, executable action, or browser state. An incomplete page carries one opaque bounded `nextCursor`. Book summaries use stable source/book identity, title, optional author/cover reference, and canonical Detail URL. Raw HTML, arbitrary URLs, layout instructions, executable UI, cookies, tokens, and browser state are invalid projection fields.

The host owns Material layout, current filter selection, paging commands, cover admission, restoration, local actions, and navigation to canonical Detail. A source Home is read-only: its network request cannot imply website mutation, and the capability does not authorize remote-library writes.

## Remote-library read and target discovery

A source with `capabilities.remoteLibrary.read = true` may export `buildRemoteLibraryRequest(cursor)` / `parseRemoteLibrary(html)` for bounded book pagination and `buildRemoteLibraryTargetsRequest()` / `parseRemoteLibraryTargets(html)` for bounded destination discovery. These are separate host operations. The active manifest must contain exact signed `policies.read` and `policies.targets` request grammars; a generic network call or one operation context used on the other surface is rejected before transport.

`parseRemoteLibraryTargets` returns the source ID plus a nonempty, duplicate-free list of bounded `{targetId, displayName,parentId?,kind}` records. The source must fail closed when the response contains no recognized target evidence. Hosts never synthesize default, favorites, or finished targets. Target IDs remain opaque website identities and become valid MOVE inputs only after the matching signed MOVE policy and explicit user action are independently satisfied.

## Optional Detail metadata and author search

`parseDetail(html, remoteBookId)` may include `lastUpdatedDate: string | null` in the normalized Detail result. A non-null value is a valid ISO calendar date (`YYYY-MM-DD`) describing the source's last content update, not a fetch timestamp or local reading event. Source adapters normalize their labelled metadata and return null when no valid date is available. The host preserves this field in its normalized Detail cache; older results without the field remain valid. Source HTML, timezone guesses and device-local clock fallbacks are not part of this value.

A source may export `buildAuthorSearchRequest(author, page = 1)` alongside `buildSearchRequest(query, page = 1)`. It returns the same bounded, host-validated `NetworkRequest`; responses use the existing `parseSearch(html, finalUrl)` normalized result contract. This entry point represents author matching, never title matching. A user activating a Detail author link authorizes one read-only request bound to that source; it grants neither website writes nor background retries. Missing entry points fail visibly rather than silently falling back to title search. Manual verification, explicit retry and offline-cache lookup retain the exact applied author query and request identity. This additive entry point does not introduce advanced filter descriptors or search-v2 negotiation.

### Versioned aggregate search (Host API 1.3)

Maintained production search uses the separately versioned [source-search-v1 contract](source-search-v1.md), negotiated by the existing manifest Host API range and named exports. The preceding legacy signatures remain immutable compatibility entry points, not a parallel production route. V1 introduces a pure descriptor, exact typed request/page identity and closed failure arms with at most two GET-only steps. Every step retains this network boundary, but raw search cache reads/default writes/last-good retention and automatic verified-GET fallback are forbidden; user verification resumes the exact SDK-owned paused step once. Optional qualified author references and descriptor-owned directory availability preserve legacy reader defaults.

### Authenticated companion operations (Host API 1.4)

The separately versioned [source-policy-v1](source-policy-v1.md) fixed-path asset and [source projections](source-projections-v1.md) add Home-v2, account/history/flat-favorites/forum-v1 with negotiated page-v2, and native desired-state favorite operations. The asset must be authenticated and admitted by verifier, installer, trust, activation and transport before any named modern export executes. It does not widen the preceding legacy signatures, search-v1, ordinary network headers/bodies or remote-library targeted policies. Read-only history/favorites allow a required null site account ID only under a separate fresh recognized account-status proof bound to the exact native credential-authority HMAC and current package/grant/owner/lease; never synthesize site IDs or reconcile remote membership across credentials. Forum navigation and physical content come from one initial physical-page-1 GET and the parser selected by authenticated `forum.pageVersion`: `parseForumPageV1` or `parseForumPageV2`, under the [negotiated page contract](source-projections-v1.md#negotiated-forum-page-v2-one-selected-raw-catalogue-source). Post jumps instead require an unresolved `resolvedPhysicalPage:null` findpost GET, `parseForumPostResolutionV1` exact thread/PID/page admission, then a second GET with fresh request ID, retained original PID target and typed resolved page; that selected page parser verifies both actual page and PID. A findpost HTTP redirect is never followed; the host passes its single same-origin `Location` to the resolution parser as observed evidence only. At most two explicit GET steps, no recursive/arbitrary-URL/fallback fetch. Favorite confirmation still requires a REAL stable site account ID, exact same-observation complete state proof and independent fresh readback, not read-only account ownership or a mutation success string.

Every companion protected surface, including templated path families, shared read referrer paths and preflight/state/verification routes, is denied as an ordinary target/redirect regardless of method/query/body. The companion's optional closed version-1 `nativeReads` can authorize an exact SDK-captured Home/Detail/directory/chapter/forum GET context on a co-located initial path; account/history/favorites retain their own native contexts. The SDK must bind the named operation, immutable host inputs and exact expanded rule before transport. An unrelated independently admitted ordinary request may carry the exact immutable same-origin root Referer header declared by a read rule, but cannot fetch that protected root or another protected target/redirect; aliases and arbitrary referrer changes do not gain native context. Native secret insertion does not grant extensions Authorization, tokens, cookies or raw preflight responses. Every protected read is network-only without raw cache/last-good or automatic browser retry. Missing grants/exports fail visibly; no modern-to-legacy fallback exists.

### Complete large forum catalogues (Host API 1.5)

Host API 1.5.0 adds a bounded complete-candidate envelope of 4096 for authenticated `forum.pageVersion:2`, still limited by the policy's actual `maxCandidates`. A policy requesting more than 256 candidates must declare manifest Host API minimum 1.5.0 so older hosts reject it through ordinary package compatibility admission. V1's immutable ceiling remains 256; existing smaller Host API 1.4 policies and V1 inputs retain their declared-range compatibility. The required explicit page version, request/resolution/boundary entry points, wire shape and private normalized-cache format do not change.

Every V2 authored row, exact PID, selected owner-source provenance and chronological `nextStartPid` edge is retained; exceeding a bound is capped, never truncation or a false `candidatesComplete`. Enlarged shared Reader pages require admitted selected-source metadata, and engine/cache admission additionally requires the existing verifier-2 lease. Boundary availability alone is not wire-version evidence. Cached evidence is re-admitted under current signed limits after compatible lease rebinding. The default candidate budget stays 256; distinct-page ledger 256, selected-span cap 128, post/raw-output-normalized-byte/memory/deadline bounds and selected-only target resolution remain unchanged. No continuation cursor or all-target prefetch is introduced.

### Independent forum chapter chronology (Host API 1.6)

Host API 1.6.0 adds authenticated `forum.pageVersion:3`, exactly `parseForumPageV3` and the closed [source-forum-v3](../schemas/source-forum-v3.schema.json) page envelope. Every V3 policy declares manifest minimum at least 1.6.0, including small catalogues, so an older host rejects before activation. The host retains one supported-version owner for verifier, install/consent/restoration and catalog compatibility. V1/V2 packages stay legal whenever their existing declared range admits the current host; no new upper bound or wire mutation is introduced.

V3 preserves V2 fields/bounds and adds required `postOrder:string[]`: a bounded exact permutation of every canonical document Post ID, all authors including empty/nonowner delimiters, in producer-owned chapter chronology. Physical `document.blocks` retain listed order. IDs remain opaque to the host; only the producer interprets site chronology. The host validates membership/uniqueness, checks an exact successor delimiter before owner/body filtering, and binds V3 order to cache verifier 3. Earlier cache evidence cannot be silently upgraded. The [page contract](source-projections-v1.md#negotiated-forum-page-v3-independent-producer-chronology) owns details. Request/resolution/boundary wires, candidate/page/post/byte/depth/deadline budgets and the selected-only fetch rule remain unchanged.


## Signed update check v2

An extension declaring `capabilities.updateCheck.version: 2` exports `buildUpdateCheckV2Request(remoteBookId)` and `parseUpdateCheckV2(html, remoteBookId)`. The legacy form resolves to the exact manifest GET origin/path/query/referrer and retains its legacy operation context. The closed `nativeRouting:{version:1}` form requires `update.check` in the authenticated companion: its ENTIRE read rule equals exactly one directory read, and the SDK captures the exact book and full native lease before invoking JS. It sends only the existing protected native context through the existing native single-handoff transport. Physical `nativeAcceptance` rechecks the complete required own-data-function export union and captured lease after TLS validation and immediately before HTTP bytes; missing native support is typed unsupported, never ordinary transport fallback. The host checks exact final URL and BYPASSED transport before recognizing known HTTP failures as bounded native failures, and projects any declared public response view before `classifyPage` or the update parser sees a successful response. Both forms are network-only, bodyless and redirect-free, keep the existing update-v2 proof below, and never fall back to ordinary directory/same-origin transport. Changed query/path/header/referrer, cache reuse, write endpoints, missing exports or stale/cancelled/revoked leases cannot publish. The host's existing archive lifecycle and credential-directory owners surround the short network-free durable commit, with exact captured authority/cancellation admission before its evidence writes and after its last staged write; retirement rolls those writes back together. This does not authorize website writes or modify their grant, proof, readback or confirmation requirements.

The parser returns only `{ sourceId, remoteBookId, complete: true, order: "source", chapters: [{ chapterId, title }], lastUpdatedDate }`. `complete: true` is emitted only after a source adapter has admitted a complete closed source-directory document and its canonical directory container; `order: "source"` declares canonical source order. The host requires both exact assertions, so future adapters cannot imply completeness from a merely nonempty list. The chapter list is duplicate-free; URLs, HTML, chapter body text, cookies and server metadata are forbidden. `lastUpdatedDate` is an optional labelled ISO source date and remains null when absent or invalid. The Android adapter owns a bounded opaque anchor over source, book, and ordered chapter IDs; titles are current display metadata rather than identity. Its first accepted check is `UNCHANGED` with a real anchor and no delta; an `UPDATED` result is admitted only when the new full chapter-ID sequence reproduces the anchor's exact prior ordered prefix, with all extra chapter IDs as the delta. Reordered, shortened, missing or unmatched prior evidence is `UNAVAILABLE`, never silently rebased.

## WebView and credentials

This method does not expose a WebView or cookies. A separate host-controlled UI flow may transfer declared-origin request-cookie pairs to the source credential partition after user completion or the host's visible foreground automatic renewal of a non-interactive site check. It must clear the process-global WebView cookie store before and after each serialized session, disable third-party cookies and local-file/content access, and expose no JavaScript bridge/message channel. Every login and interactive challenge requires user interaction; extensions can neither request nor observe automatic renewal.

## Conformance minimum

Phase 0 fixtures must prove: origin and redirect rejection; header/body/response limits; each decoder; semantic alias cache isolation; offline stale marker; cancellation; error redaction; no extension cookie observation; and no implicit WebView/remote-write transition.
