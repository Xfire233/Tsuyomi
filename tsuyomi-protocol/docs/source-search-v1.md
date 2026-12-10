<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Source search v1 (Host API 1.3, protocol 0.3)

This is a live, read-only source-wire contract, not a durable response, cursor or transfer format. Its schema is [`source-search-v1.schema.json`](../schemas/source-search-v1.schema.json); semantic admission below is additionally REQUIRED. Existing closed signed manifest v1 and local-unsigned manifest v2 negotiate through `hostApi` and their verified entry module. No manifest capability or package-format widening is introduced.

## Named exports and immutable compatibility

```ts
getSearchDescriptorV1(): SearchDescriptor
buildSearchRequestV1(request: SearchRequest): NetworkRequest | SearchFailure
parseSearchStepV1(html: string, finalUrl: string, request: SearchRequest,
                  step: 0 | 1): SearchStep
```

The descriptor is pure and network-free. A host that supports [Search V2](source-search-v2.md) negotiates that descriptor first. If neither V2 nor V1 is declared, aggregate search is **search-upgrade-required**, not an empty result or fabricated keyword capability. Only the native missing-function result indicates absence; exceptions, nulls and malformed descriptors are visible failures. Legacy-only packages remain installable for their existing nonsearch operations. Deployed `buildSearchRequest(query,page)`, `buildAuthorSearchRequest(author,page)` and `parseSearch` signatures and historical replay fixtures remain immutable.

```ts
type SearchKind = "keyword" | "title" | "fullText" | "tag" | "author" | "bookId" | "bookUrl";
type SearchDescriptor = {
  schemaVersion: 1; sourceId: string; queryKinds: SearchKind[];
  filters: Array<{
    id: string; label: string; scope: "common" | "source";
    options: Array<{value: string; label: string}>; defaultValue: string;
  }>;
  authorRequiresId: boolean; directoryAvailable: boolean;
};
type SearchRequest = {
  schemaVersion: 1; sourceId: string; requestId: string; kind: SearchKind;
  value: string; authorId: string | null; filters: Record<string,string>;
  cursor: string | null;
};
type SearchPage = {
  schemaVersion: 1; sourceId: string; requestId: string;
  items: BookSummary[]; nextCursor: string | null;
};
type SearchFailure = {
  kind: "error"; code: "invalid-input" | "cursor-expired" | "rate-limited";
};
type SearchStep = {kind: "page"; page: SearchPage}
                | {kind: "request"; request: NetworkRequest}
                | SearchFailure;
```

Every object is closed. Failure arms carry **no** message, raw HTML, URL, token, stack or extra field. Unknown codes/fields are malformed source responses. Admitted codes remain distinguishable typed input, expired-continuation and rate-limit failures; none means empty or exhausted. Unexpected JavaScript throws remain runtime failures, not source-domain errors.

## Bounds and identity

- New descriptor/build/step/page JSON is at most **256 KiB UTF-8**, with at most **16** nested object/array containers. Duplicate JSON object keys, including escaped equivalents, are rejected before parsing.
- Source IDs match the existing qualified source grammar and are at most 128 characters. Descriptor/request/page source must equal the exact admitted package; page `requestId` must equal the current host page attempt.
- Query kinds are unique and nonempty. At most 16 unique filter IDs, each with 1–32 unique options. IDs/values are 1–64 ASCII `[A-Za-z0-9._-]`; labels are 1–128 Unicode code points. Every default is a member.
- The only initial common filter is `period`, with exactly `all,day,week,month,year` and default `all`. These meanings are identical across adapters; common relevance sorting is forbidden. Source filters are source-qualified by the host. `all` is neutral and is omitted from compiled common constraints; unsupported nonneutral common constraints exclude a source visibly.
- `requestId` and nonnull `authorId` are 1–128 ASCII `[A-Za-z0-9._:-]`. Query value is nonblank and 1–512 Unicode code points. Filters have at most 16 entries and every selection is an exact descriptor option. Author IDs are legal only for author kind; `authorRequiresId` requires author capability and a nonnull ID for author requests.
- A cursor is null or nonblank, 1–1024 **UTF-8 bytes**, opaque and memory-only. Page has at most 100 summaries, no duplicate `(sourceId,remoteBookId)` identities. Null continuation means exhausted; an empty page with a distinct nonnull cursor does not. Missing continuation evidence is a parser failure. The host detects repeated-cursor cycles and admits at most 2000 items/4 MiB normalized results with an explicit capped state.
- Book summary retains existing `sourceId,remoteBookId,title,author,coverUrl,canonicalUrl` and optional `remoteTargetId`; optional `authorReference` is closed `{sourceId,id:null|string,name}`. Its source equals the summary source, name is nonblank/1–256 code points, and nonnull ID uses the author-ID grammar. Sources requiring IDs cannot emit a name-only reference. Wenku8 supports name-only references; Yamibo supplies actual UID; ESJ plain author text is not actionable.
- Canonical/cover URLs are bounded absolute HTTPS URLs admitted against the package's declared network origins; no credentials or fragments. Direct book ID/URL requests require one explicit source. Each adapter recognizes only its canonical URL/ID grammar before constructing a GET, never transports arbitrary user URLs or falls back to keyword search. Source-specific combinations not supported by a website return `invalid-input` instead of silently dropping conditions.

## Bounded execution and recovery

`NetworkRequest` retains the [existing network grammar](hxp-host-api-v1.md#request), but v1 search accepts only GET, without a form/body. Every source-directed GET passes the existing independent origin/header/cookie/referrer/response/deadline checks and at most five redirects. Sources may express legacy structured query encoding; query/queryEncoding remain mutually required.

The host overrides source cache mode to **network-only**, discards semantic cache keys, and performs no raw-cache lookup, default write or `rememberLastGood`. There is no automatic retry of transient or non-challenge failures. For an eligible un-leased foreground `GET` step (excluding one-use snapshot resume and signed native policy reads) whose direct native response classifies as `session-required` or `verification-required`, the host may perform a single `network-only` fetch through its serialized user-verified browser `GET` transport when permitted for that source, invoking its challenge-revocation callback and falling through to the paused manual-verification handle whenever sign-in or verification is still required (or returning the verified response's truthful classification failure). At most **two extension-directed steps** per page attempt are admitted: a parser request arm is legal only after step 0. Physical HTTP redirects do not consume extension steps.

For `classifyPage(html,finalUrl,"search-v1",null,null)`, supported results are `ok`; `session-required`/`login-required`; `session-expired` (expired cursor when the original request carries one, otherwise session required); `verification-required`; `cursor-expired`/`expired-cursor`; `rate-limited`; `invalid-input`; and `malformed`/`parse-error`. Unknown values are malformed. HTTP 429 remains a rate-limit failure. Legacy classifier interpretation is unchanged.

An authentication/verification failure retains an SDK-owned live paused handle containing the exact admitted GET, step index, original typed request and unique handle ID. Inspection performs no transport. Its representation is redacted; it has no serializer. User verification resumes **that exact step** through the existing one-use snapshot gateway. If resumed step 0 yields step 1, only the original native gateway executes the remaining GET; the consumed snapshot is never used twice. Step-1 verification failure creates a fresh step-1 handle, never a reconstruction of step 0. Resume consumes the handle before suspension; foreign, consumed, superseded and closed handles fail explicitly. New page invocation and client close retire prior handles; the host additionally retires the exact client on query/package/trust/credential changes and rechecks the lease after suspensions and after acquiring the shared source network lane.

Durable offline results come only from the host's validated, exact-intent/package/credential normalized store. Raw pages, search IDs, cursors, paused GETs, token URLs and recovery handles never enter saved state, history, logs or durable transport cache. Restoration does not request or revive continuation; the user may explicitly re-search.

## Detail compatibility

Existing Detail parsing additionally admits optional summary `authorReference` and `directoryAvailable`. Missing directory metadata on legacy packages defaults to `true`. A modern client uses the validated descriptor's `directoryAvailable`, never a missing directory-export exception. Packages providing only real metadata Detail declare `false`; hosts omit directory/reading controls rather than manufacture chapters. Packages providing a real complete directory declare `true`; full-reader Wenku8 retains its reader behavior. Search conformance does not establish full plugin or Reader parity.

## Conformance

`fixtures/search` includes valid descriptor/request/page/two-step/error arms, closed-shape failures and schema-valid semantic attacks. `test/search.test.mjs` checks schema, membership, qualified identity/author binding, URL admission, UTF-8 cursor limits, byte ceilings and two-step failure semantics. Android SDK consumer tests additionally exercise the actual native client, cache bypass, malformed exports and exact one-use paused-step recovery. Run `node --test test/search.test.mjs` in the protocol component; downstream commands are documented with the SDK.
