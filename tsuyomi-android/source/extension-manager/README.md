<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Extension manager SDK

`SourceExtensionClient` orchestrates one exact verified package. The normative [source search v1 contract](../../../tsuyomi-protocol/docs/source-search-v1.md) and its schema own wire fields/limits; the platform-neutral Kotlin DTOs and constructors live in `shared:source-contract` (`SourceSearchContracts.kt`). Closed signed-v1/local-unsigned-v2 manifests are unchanged. `HxpArchiveVerifier.SUPPORTED_HOST_API_VERSION` owns the current Host API **1.4.0**, shared by verifier and trust-registry defaults and application catalog compatibility. Earlier packages remain compatible when their declared Host API range contains 1.4.0.

## Search consumer API

```kotlin
suspend fun searchDescriptor(): SourceSearchDescriptor?
suspend fun searchPage(request: SourceSearchRequest): SourceSearchPage
fun pausedSearch(requestId: String): PausedSourceSearch?
suspend fun resumeSearchPage(
    paused: PausedSourceSearch,
    snapshotGateway: HostNetworkGateway,
): SourceSearchPage

suspend fun SourceExtensionClient.Companion.open(
    packageInfo: VerifiedHxpPackage,
    gateway: HostNetworkGateway,
    verifiedGet: HostNetworkGateway? = null,
    searchAdmission: suspend (SourceSearchRequest) -> Unit = {},
    nativeReadLease: suspend (SourcePolicyNativeReadOperation, String, SourceChapter?) -> SourceReadLease =
        { _, _, _ -> throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED) },
    favoriteWriteAdmission: (suspend (SourceFavoriteWriteLease) -> Unit)? = null,
): SourceExtensionClient
```

Only native `MISSING_FUNCTION` gives a null descriptor. Malformed/failed exports remain visible failures; a v1 search attempted on a legacy-only package raises `SEARCH_UPGRADE_REQUIRED`. Legacy public search/author-search signatures remain for immutable consumers and historical tests, not a second maintained production route.

V1 enforces GET, network-only transport and no raw cache/last-good/fallback path. Descriptor/build/step results use the existing strict JSON preflight with a smaller search envelope; page admission validates exact request/source identity, normalized URL grants, qualified authors and bounded continuation. `INVALID_SEARCH_INPUT`, `SEARCH_CURSOR_EXPIRED` and `RATE_LIMITED` preserve admitted closed failure arms and search classifications. Unexpected JavaScript throws remain `EXTENSION_RUNTIME_FAILURE`; malformed arms remain `MALFORMED_SOURCE_RESPONSE`.

`searchAdmission` is supplied by the host's exact source/package/trust/credential/query lease. It runs before construction, after response/parse suspensions, and through the gateway after acquiring the process-shared source lane. The host must retire/close this dedicated client when that lease is no longer current; it must never borrow or close a foreground Reader/Home client for aggregate search.

Ordinary read methods accept an optional suspending `admission` callback for the host's captured logical operation. The application supplies its original source-option revision before queueing and retains it across dependent reads; an off/on cycle cannot renew that operation. SDK and gateway checks cover shared-lane entry, physical hops, response handling, raw-cache insertion and parsed-result delivery. Local/offline cache ownership remains separate from permission to fetch new bytes. Accepted legacy mutation execution does not borrow this read callback or lose its required settlement path.

Host consumers may call `SourceReadLease.admit()` to invoke that lease's original captured admission callback. This rechecks existing custody; it does not recapture authority, mint a replacement lease, or renew a retired operation.

History import passes its originally captured native Cookie custody and original operation admission through each dependent `directory` read. `directory` forwards that custody to the existing gateway alongside its independently validated native Directory request context, so complete accepted response Cookie evolution belongs to the import rather than an unrelated ordinary response. It never recaptures custody after a directory, relabels a saved observation, or relaxes foreign-response/credential retirement; missing-only import and explicit adoption retain their existing atomic publication rules.

## Exact verification recovery

`PausedSourceSearch` exposes the original typed `request`, exact admitted `networkRequest`, `step` (0 or 1) and unique `handleId`. It is SDK-created, identity-equal, redacted and nonserializable. Inspection does no transport. The host binds its manual verification action to this exact package/GET and supplies the existing one-use verified snapshot gateway on explicit completion. `resumeSearchPage` consumes the matching handle before suspension; foreign, consumed, superseded or closed handles raise `SEARCH_RECOVERY_EXPIRED`.

Only the paused GET runs through the snapshot bridge. A remaining original step runs once on the client's native gateway under the same lease. A second-step authentication/verification failure leaves a fresh second-step handle, not a restarted bootstrap. Starting a new page or closing the client retires its prior handle. No raw page, cursor, token URL or handle is persisted by this SDK; offline results are the host's bounded cursor-free normalized metadata store.

Protected policy search collisions and direct native Detail lookups do **not** create paused snapshot handles. A verified browser snapshot cannot mint native transport authority. The exact-step recovery above remains unchanged for ordinary/non-policy #66 searches.

Home's ordinary `beginHomeV2` continuation requires the original SDK client and full same-authority lease. Saved and explicit selections go directly to the producer's real selected request; there is no hidden default/dependency request or host option-proof cache. The trusted producer owns site options and rejects invalid selections; the host validates the actual normalized filter/selection echo and signed request authority. `renewHomeV2(currentLease, originalContinuation, readVerification)` consumes the exact SDK-minted, successfully classified GET failure once, under unchanged source/package/grant and independently admitted current authority. Only renewal uses its frozen approved request instead of calling a reopened producer's volatile builder; exact signed request/redirect equality is required before transport. POST reads retain manual completion without automatic GET replay. The host retains the pending continuation before renewal so another challenge remains owned by the exact failed page.

The failure snapshot includes the actual selected first page or continuation, never an unpublished prerequisite probe. A null `originalContinuation` matches only the capability's actual page-1/null-cursor/empty-history snapshot; it cannot import arbitrary cursors. Native reads and their verified continuation share one bounded transient retry/deadline budget. Fresh parsing remains bound to the actual response and current source owner; neither renewal nor account-fact reuse revives retired execution.

Detail parsing preserves optional source-qualified author references. Directory applicability is descriptor-owned for modern packages, defaults to the previous reader behavior (`true`) for legacy packages and does not probe missing directory exports. A metadata-only package declares false; a package providing a real directory declares true. This SDK change does not itself implement or claim any source's full website/Reader parity.

## Authenticated companion policy admission

The normative [source-policy-v1](../../../tsuyomi-protocol/docs/source-policy-v1.md) and [source-projections-v1](../../../tsuyomi-protocol/docs/source-projections-v1.md) own Host API 1.4 admission and operation semantics. `HxpArchiveVerifier` admits the integrity/signature-bound `assets/source-policy-v1.json` under existing signed trust or exact local unsigned consent. It rejects aliases, malformed/oversized/deep/duplicate-key/unknown policy JSON, incompatible Host API floors, source/origin mismatches and unavailable typed bindings. The unreleased revision-2 cutover removes site-specific extraction slots and native site parsers; it does not silently reinterpret old development policy declarations. Absent companions retain historical behavior.
History and flat-favorites require an admitted account parser contract, not a separate account HTTP prerequisite. A current real authenticated account observation can be reused under the same complete authority; otherwise the requested list's actual response supplies its own account observation. Every normalized list page must retain that account identity. Nullable IDs remain honest and never become a nickname, credential HMAC or mutation authorization.
Optional `nativeReads` retains closed SDK operation tags with exact signed method, request/body/header/redirect grammar and captured native inputs. Site syntax and endpoint interpretation belong to the trusted producer. Protected transport still checks independently admitted contexts at every hop and final publication; request co-location does not grant ordinary egress, arbitrary header insertion or another operation's captured authority.
Reserved referrer paths are protected egress destinations, not blanket bans on header reuse. Unrelated independently admitted ordinary search GET/POST may retain a read rule's exact immutable same-origin root Referer; the actual target and every redirect must still be unreserved. Query/encoding/foreign referrer aliases cannot create that exception or a native read context, and the protected root itself remains unavailable to ordinary transport.


`VerifiedHxpPackage.sourcePolicy` carries the single immutable typed `SourcePolicyV1`; nested collections are immutable. `effectiveCapabilities` reports separate account/history/flat-read/add/remove/forum scopes and forum modes/catalogue discovery. `sourcePolicy.requiredExports` declares the modern exports the SDK activation owner must check, without legacy fallback. This is structural client activation, not mutation activation: an original signed or exact-consented unsigned writer-declaring archive can open and read under its independently admitted native read leases without `favoriteWriteAdmission` or a native single-handoff writer transport. The verified policy, declared scopes and install-review grants remain intact; opening grants no write-sequence stage. `effectiveGrantFingerprint` is non-null for companions and covers publisher identity (or unsigned exact archive identity), the closed manifest capabilities/resource limits and the entire normalized policy using RFC 8785 canonicalization with array order preserved.

`PreparedExtensionInstall` exposes `effectiveCapabilities`, `changedOperationScopes`, `policyChanged` and bounded forum `resourceLimitIncreases`, alongside exact-package approval. The complete grant and canonical policy participate in install review and live execution admission. Installation never executes a website write. Deliberate ADD/MOVE need no additional app permission; destructive removal retains its exact user confirmation. At `setFavorite`, native execution requires signed publisher identity, a physical single-handoff gateway, the captured action token/write lease and host `favoriteWriteAdmission` with durable acceptance recording. Every claimed action settles noncancellably, including pre-accept denial with null result. Read-only clients omit write admission instead of supplying a fake grant or no-op denial owner.
Local unsigned-to-unsigned replacement may keep the same semantic version only when the complete archive SHA-256 differs. It still reaches the original capability/policy review and requires fresh exact-file consent before activation. Same-byte replay, signed equal-version replay, repository version ordering and signed/unsigned identity-transition guards are unchanged.

Native route-only deltas are reviewed independently of added capabilities: canonical ordered route arrays (including array positions, inputs, filters, referrer, redirects and fixed non-secret Accept) map `home.read` to `source-home:read`, forum page/resolution to `source-forum:read`, and Detail/directory/chapter to `source-content:read`. The last is an explicit install-review scope, not a new effective runtime capability or ordinary transport permission. A route change still changes the full fingerprint and requires exact approval; a policy-identical signed version update does not manufacture a route delta.
Optional `recognizedBookUrls` is immutable host-only public URL recognition, not a network rule or source export. Its closed origin/decorated-numeric-segment/ordered-query grammar admits exactly one canonical numeric book ID, rejects ambiguity and credential/write path-family overlap, and participates in the complete fingerprint and `source-content:read` review delta. Policy BOOK_URL lookup rejects private/token/aliased URLs before JavaScript, then captures the recognized book ID under current native DETAIL authority and matches the producer GET to its exact signed route. Returned source/book/canonical metadata is independently admitted. Recognition-only policies grant no protected egress or effective runtime capability; omission does not permit a generic browser-URL fallback. Non-policy #66 behavior is unchanged.



**Supported-host cutover:** ordinary local/repository installation, user-entered signed-key verification, exact unsigned consent rechecks and installed-archive restoration use the same 1.4.0 owner; clients consume the resulting immutable verified package without a separate host-version default or verifier bypass. Explicit older-host tests retain 1.3.0 rejection of companion packages. This is an unreleased source cutover, not publication or proof that a source works: the integration owner must finish SDK read/write custody and validate the frozen candidate, including actual signed and locally approved unsigned policy packages through install, restore and client activation. No current-site mutation evidence is claimed.

## Native read custody

`nativeReadLease` must capture current source, exact package/full grant, credential revision and private authority HMAC, and owner generation; its admission callback must reject retired authority throughout transport and publication. SEARCH receives **empty book ID and null chapter**; DETAIL, DIRECTORY and UPDATE_CHECK receive the exact book ID with null chapter, and CHAPTER additionally receives the requested chapter DTO. No new callback or extension-selected authority is introduced.

DIRECTORY admission binds the actual protected request/response, trusted producer's complete same-book normalized directory and current lease into opaque `SourcePolicyDirectoryEvidence`. The host verifies normalized membership and exact chapter identity/URL instead of reparsing HTML, decoding site URL families or reconstructing inverse links. Missing/stale evidence reacquires the real directory under the same captured operation and original Cookie custody; arbitrary offline DTOs cannot mint online transport authority. Every chapter response and Reader publication rechecks the original evidence. Different URL parents are not a different originating book, and redirects cannot substitute an unlisted chapter.

Native update-v2 uses `updateCheck:{version:2,nativeRouting:{version:1}}` with its signed directory-equal `update.check` context. Capture the full lease before JavaScript and retain native post-TLS acceptance before the first HTTP byte, with no ordinary fallback. Missing native support or own-data exports stays typed unsupported. Exact final URL, network-only response and bounded normalized source/book/order/completeness remain required. Successful actual response text reaches the trusted classifier/parser unchanged; failure responses do not become readable success. Background `UpdateSourceProbe` retains its independent package/grant/credential/source-generation owner and existing publication gate.

Background checked evidence carries a host-only `UpdatePublicationLease`, never a serialized private authority or a detached validity Boolean. The captured application lifecycle owner wraps the short, network-free Room commit with the existing extension-mutation mutex and process-shared credential-directory exclusion, in that order before Room, linearly ordering it with archive/approval/repository and credential lifecycle changes. Scoped snapshot-read/own-corrupt-record-cleanup access remains directory- and owning-coroutine-bound across Room dispatch, cannot authorize normal writers, and expires before releasing exclusion. The transaction checks exact source/package/version/generation/grant, current private credential/storage revisions and cancellation before evidence writes and after its last staged write. Lease expiry or retirement rolls back baseline, delta and item completion together; discarded evidence is never replayed. Actual SDK opening and native physical acceptance both inspect the complete authenticated own-data-function export union, bounded at 23 names, without running getters or extension functions; existing typed opening failures retain cancellation/unsupported/unavailable semantics through the update coordinator and report labels.

Finite signed ESJ keyword/TAG Home collisions use `beginSearch`, `searchContext`, raw-response `observeSearchPage`, and `continueSearch` with a retained opaque cursor lineage. ECMAScript trim selects only the finite signed collision while raw request/filter/cursor identity remains unchanged. The client retains one lineage and caps it at 256 pages; arbitrary cursors, changed raw query/filter identity, and retired authority cannot resume it. All other searches retain ordinary #66 transport/recovery behavior and cannot access reserved policy surfaces. Native builders must emit the complete exact signed GET, including network-only cache mode and no semantic cache key; ordinary search cache hints still normalize as before. Close/admission failure clears opaque custody, and current lease changes remove stale retained authority.

Host-owned covers and illustrations retain an ephemeral `SourceMediaOwner`, not an extension network permission. Bind the actual admitted summary, Reader document/image or verified forum image batch before preparing a request. `MediaPurpose.PUBLIC` uses only anonymous pinned public-resource transport, with no source credentials or referrer; it may follow safe public CDN changes without manifest-origin approval. `SOURCE_AUTHENTICATED` retains the captured source credential scope and cannot redirect credentials or protected referrer authority across it. Purpose partitions memory/disk/in-flight/offline identities, and legacy URL-only bytes remain private. Captured image/document/route admission repeats through decode, cache commit/readback and final publication. Offline bytes require their real purpose/private owner, not a live JavaScript runtime or fabricated network-header proof.

Dormant Library covers may use the independent trusted package/grant/credential capsule without opening a foreground producer; captured source-owner generation/retirement still fences replacement, and an existing foreground client retains exact identity custody. Imported/retained books with no canonical URL carry an absent Referer, not an invented empty canonical URI. They can use only ordinary null-Referer transport or admitted private bytes and cannot mint protected native-header authority.

Core-media references carry scalar source/book IDs and the existing source-contract DTOs; app composition constructs the native SDK's existing `BookIdentity.Remote` when binding a request. Source-partition and document/image membership admission remain app-owned, with no core-media dependency on shared-model identities or change to the binding module DAG.


## Native favorite write custody

`SourceFavoriteWriteLease` captures source/book, real-or-null account, desired state, exact signed package/full grant, credential authority and owner generation. `directActionToken(onAccept,onSettle)` is native-only and one-use. Signed policy declares mutation origin/method, while trusted `buildFavoriteMutationV1` interprets the actual state/preflight body and returns the exact request plus source/request/book/account/action echoes. Native validation rejects changed echoes, foreign destinations, forbidden host headers and method substitution before physical acceptance. Raw bounded response bodies may contain site auth/CSRF data; this is part of the explicit trusted-extension contract, not an assertion that bodies are sanitized. Host-injected Cookie transport custody and native-only authority objects remain unavailable to JavaScript.

Every state page independently proves authenticated account and matching target-list identity. Complete fresh state is compared with captured desired state, so an already-correct website needs no mutation. A listed target with a real supplied record retains its positive shortcut; a listed target with `recordId:null` instead requires complete matching positive producer proof from that same response before an already-desired skip or independent readback confirmation. An incomplete recordless proof for a listed target is typed `INCOMPLETE`, never invented presence, absence or mutation authority. At most one mutation is physically handed off; GET mutations are writes too and are never automatically replayed. A separate complete fresh readback determines observed state, not mutation status or a success-shaped response. Missing, contradictory or uncertain readback settles captured-identity unresolved state without toggling, suppressing transport failure or authorizing an automatic retry.

Read-only `beginFavoritesV1(..., favoriteTargets=...)` binds the explicit target or captured same-actor unresolved books before reading. Every page retains same-response authenticated account/list evidence. A real listed record proves that bound target immediately, even on a sparse or row-uncertain page. A listed target without a stable record ID uses complete matching positive `parseFavoriteStateV1` proof on the same response, retaining `recordId:null`; it need not exhaust unrelated pages. `admitFavoriteTarget` cannot adopt an unbound book, invent a positive for an unlisted book or replace a whole mirror. For an absent or recordless bound target, run that existing parser on the same bounded response without another HTTP request. Accumulate target facts and sticky absence uncertainty across pages and exact verification renewal: typed `INCOMPLETE`, an unproved recordless target or a positive contradictory observation cannot become negative proof merely because a later page exhausts. Empty favorites/history pages with an explicit advancing cursor may reach later valid rows under unchanged cycle/page/deadline limits. Normal `admitListPublication` still permits a complete ordinary mirror of valid rows; it does not authorize uncertain negative ledger settlement. The app separately re-admits each bound target under final custody and captured record/account/publisher revision CAS, skipping only typed incomplete targets. Never settle a newly unresolved operation or replay a mutation; a failed target traversal retires its old publication facts.

`onAccept` returns true only after durable acceptance commits under current captured authority, and false only for known nonacceptance before egress. An exception/cancellation can follow a committed acceptance and must preserve uncertainty. `onSettle` persists captured-identity results noncancellably after lane release; later source/pull opt-out cannot erase settlement. Destructive actions keep explicit confirmation, while ordinary ADD/MOVE do not acquire independent permission receipts.

Credential-bound writes capture `captureFavoriteCookieCustody()` synchronously at deliberate intent, before account/IO suspension, and carry that original object throughout state, optional preflight, mutation and independent readback. Read-only target-first lists and reused real account observations retain their original custody too; no helper recaptures authority to relabel a retired result. The [native identity owner](../../docs/architecture/SOURCES.md#native-protected-cookie-identity) and [owned-response evolution contract](../../../tsuyomi-protocol/docs/source-policy-v1.md#bounded-owned-response-cookie-evolution) own Cookie attribution, expiry, expected-ledger and foreign-state admission. Ordinary response Cookie effects are not suppressed or rolled back to make a proof pass.

Live package/grant/credential generations fence execution, not durable user content. Stable durable source-site ownership and explicitly accepted publisher transfer follow the owning Sources/Data contracts; old span/document/mirror evidence is migrated only under proven custody, never a synthesized fresh website observation. Saved-data restore, COPY, History import and publication retain their original observed owner through their atomic database gate. `favoriteCookieCustodyUnavailableReason` and `SourceSessionOwner.clientForDisplayOnly` remain display-only readiness, not network, mutation, filesystem or credential admission.

## Negotiated forum pages and selected-source admission

The authenticated policy's `forum.pageVersion:1|2` chooses exactly `parseForumPageV1` or `parseForumPageV2`, not a runtime shape guess or fallback. Host API stays **1.4.0**; `buildForumPageRequestV1`, request schema 1, post resolution and boundary APIs are unchanged. The normalized consumer API is `SourceExtensionClient.forumPage(...): SourceForumPage`. Its required nullable `catalogueSource` follows `candidatesComplete` and reuses `shared:source-contract`'s `ForumCatalogueSource` / `ForumCatalogueSourceKind` (`FIRST`, `LISTED_SECOND`, `DECLARED_FLOOR_TWO`; wire `first`, `listedSecond`, `declaredFloorTwo`). `ForumPageResult` has the same required nullable field; legacy V1 decoding produces null and retains strict normalized-owner first-two-post provenance.

V2 admits one producer-selected owner source on physical page 1; every candidate names that source PID and carries required `nextStartPid:string|null`. The host validates bounded normalized source/book/thread/owner/provenance and a complete unique single chronological chain, independent of authored `displayOrder`. The producer alone interprets site raw-list membership, source roles, link eligibility and page completeness from the actual bounded raw response. No second native parse of Discuz JSON/HTML or private-field projection remains. A selected raw source may be omitted from the physical document without losing its scalar provenance.

Metadata-only catalogue construction reads discovery page 1 and accepts one declared start. It does not resolve all targets or discover story end. Requested spans resolve and validate only the selected owner/body start, then traverse actual subsequent physical pages under the existing bounded operation until the exact declared successor PID is encountered exclusively. That delimiter need not have a valid owner/body, and no successor resolution request is issued to open the current chapter. A wrong or missing successor does not veto readable selected content at a genuine story/thread end: retain it through the existing `THREAD_PAGE` span representation, with no asserted exclusive end PID or chapter/offline-complete claim and a visible unresolved-boundary status. Failed or capped continuation still preserves the origin without inventing an end. Known-null last pointers require independent story-boundary evidence; missing legacy metadata means upgrade-required, not terminal. The host codec preserves schema/availability, nullable location hints, truthful document kind and shared discovery fingerprints, and migrates only previously complete physical legacy evidence. [READER](../../docs/architecture/READER.md#navigation-projections) owns owner direction, bounded preload/adoption and exact offline-span reconstruction.

## Changelog — 2026-10-12

- Added exact policy-negotiated forum page V2 and the shared typed selected-source proof, with raw listed-second/floor-two admission before response disposal. Required-export selection, real signed-policy admission, same-response execution, forged/native metadata, null/empty and immutable V1 regressions use existing SDK seams. Validation remains integration-owned; source review is not runtime evidence.
- Added typed v1 descriptors/intent/pages and qualified author references, preserving existing DTO constructor defaults and legacy signatures.
- Added closed two-step search/error decoding, exact identity and URL admission, truthful missing-export eligibility and network-only raw-cache bypass.
- Added one-use exact-paused-step recovery through the existing gateway bridge, with no app dependency and no native engine error-channel changes.
- Added protocol-fixture consumer/unit invariants and actual native-client instrumentation covering cache traps, unsafe requests, mismatched pages, typed failures and stale/consumed recovery.
- Added immutable authenticated companion policy admission, complete effective-grant fingerprinting, install-review deltas and exact signed/local-unsigned trust propagation. `HxpSourcePolicyAdmissionTest` exercises real fixture archives, installed replacements, rollback-preserving declines and durable trust transitions; it is synthetic protocol evidence, not live website authorization.
- Amended the unreleased companion with source-neutral co-located native GET routes and immutable shared read Referer admission; signed-archive vectors cover account/history equality, mobile query routing, native bindings, strict write/redirect/ordinary-route rejection and unchanged provenance. Native content route activation includes its existing builder/parser/classifier exports; no extension-selected operation context or fallback is admitted.
- Added canonical ordered native-route install review deltas, including explicit content-read review scope without new runtime capabilities, and signed candidate-versus-active regression coverage for bindings, filters, paths, referrers, redirects, query changes and route order. Read policy Accept is a closed static literal, never arbitrary source-header passthrough.
- Added host-only public book URL grammar/model/admission, conservative ambiguity/private-surface rejection, source-neutral public/private URL conformance and signed recognition-only install review/immutability regressions. Static URL recognition is not a claim that a source book exists or that its namespace is verified.
- Unified supported Host API 1.4.0 across archive admission, trust/consent rechecks, ordinary install/restore and application catalog compatibility; default-host signed/local-unsigned lifecycle regressions retain exact grants and explicit 1.3-host rejection. Historical packages retain their declared-range compatibility. Final integrated compile/runtime proof remains pending.
- Connected actual DIRECTORY transport observations to bounded opaque external-chapter custody, finite protected search paging and pre-JavaScript native direct lookup admission. Original ESJ/Yamibo signed/exact-local-unsigned archive consumers exercise actual QuickJS with synthetic HTTP, strict produced-request matching, stale/forged proof, redirect/bypass, cursor/filter/raw identity, cancellation and unchanged ordinary searches. Scoped native runtime is exercised; current-site and production aggregate UI acceptance remain separate.
- Removed global writer-declaration rejection from client opening while retaining required-export structural activation and all native sequence guards. Original signed/exact-local-unsigned Yamibo archive smoke verifies readable lookup/metadata with and without native writer transport, zero denied state/preflight/mutation egress, no acceptance and terminal one-use action settlement. Declared writer routes never supply live write admission.
- Native mobile custody validates selected numeric tokens as exact safe integers before forwarding them, requires complete typed error envelopes, and preserves canonical source failures ahead of generic HTTP or legacy-producer classification. Signed vectors distinguish archive-policy rejection from captured AUTHOR, bound-form extraction and ordinary-egress rejection. Default stable-mode preflights require their same-response account assertion; closed credential-mode token preflights instead retain fresh same-response authenticated full state and the whole native credential/book lease.
- Structural export inspection admits the complete closed companion union of at most 23 own callable data properties, with matching Kotlin/JNI bounds. It does not invoke functions, accessors or proxy traps; missing or inherited exports remain unsupported.
- Added the closed credential-bound favorite identity cutover, nullable native lease/results and exact token POST/bodyless Authorization mutation shape without runtime evidence hashes. Paged/nonpaged authentication/list mismatch, null-versus-real identity, changed authority, cross-book token/context borrowing, ordinary POST/header escapes and fingerprint deltas have permanent consumer regressions. No tests/build/device/live-site operations were run for this source change.
- Fenced explicit credential-bound favorite state/preflight/mutation/readback and account-to-favorites/history read-only traversal with an opaque original effective-cookie snapshot and keyed native wire authority, including native physical acceptance and post-lane durable confirmation. Direct writes retain the original user-intent snapshot; account/list reads retain the pre-account-GET snapshot. Original mode-dependent authority and native admission also fence saved favorites/history display, Library/COPY adoption and history import. Existing opaque record/observation authority distinguishes changed wire actors without schema changes or invented UIDs. Cheap destination readiness compares captured session/account/package authority and actual current native client/provider/key without filesystem/persisted snapshot reads or crypto; existing owner/account generation invalidates the display projection, while full trust/persisted credential checks and original custody remain mandatory at intent preparation/admission. Preserved server updates for fresh operations and unchanged stable-account/legacy behavior; existing constructor/callback test sources were migrated only, with no tests/build/device/live-site execution for this fix.

## Scoped validation (integration owner only)

From `tsuyomi-protocol`:

```text
node --test test/search.test.mjs test/schema.test.mjs test/conformance.test.mjs test/source-parity.test.mjs
```

From `tsuyomi-android`, after all implementation slices settle:

```text
.\gradlew.bat :shared:source-contract:test --tests org.tsuyomi.shared.sourcecontract.SourceSearchContractsTest
.\gradlew.bat :source:extension-manager:testDebugUnitTest --tests org.tsuyomi.source.extensionmanager.SourceSearchJsonCodecTest --tests org.tsuyomi.source.extensionmanager.SourceExtensionRequestEncodingTest
.\gradlew.bat :source:extension-manager:testDebugUnitTest --tests org.tsuyomi.source.extensionmanager.HxpSourcePolicyAdmissionTest --tests org.tsuyomi.source.extensionmanager.HxpArchiveActivationTest --tests org.tsuyomi.source.extensionmanager.HxpArchiveVerificationTest --tests org.tsuyomi.source.extensionmanager.HxpRemoteContractVerificationTest --tests org.tsuyomi.source.extensionmanager.PackageTrustRegistryTest
.\gradlew.bat :source:extension-manager:testDebugUnitTest --tests org.tsuyomi.source.extensionmanager.SourceProjectionJsonCodecTest --tests org.tsuyomi.source.extensionmanager.SourceProjectionExecutionTest --tests org.tsuyomi.source.extensionmanager.HxpSourcePolicyAdmissionTest
.\gradlew.bat :source:extension-manager:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=org.tsuyomi.source.extensionmanager.SourceSearchClientInstrumentedTest
```

Instrumentation uses synthetic verified-package inputs and actual QuickJS/gateway consumers; it contacts no website and uses no account. Device selection and all execution belong to the parent integration owner. Authenticated real-site verification is separate evidence, not established by these fixtures. No checks were run while implementing this slice.

`SourcePolicyClientCustodyInstrumentedTest` (declared in the existing search instrumentation file) additionally requires a device-readable frozen producer fixture root via `sourcePolicyFixtureRoot`, and the signing fixture's raw Ed25519 public key via `sourcePolicyPublisherKeyId` and `sourcePolicyPublisherPublicKeyBase64` instrumentation arguments. It verifies actual archives, grants exact local unsigned consent, activates/restores, then uses their original modules and policy assets in QuickJS. Ordinary runs with no `sourcePolicy` input retain the external-fixture opt-in assumption; supplying any such input requires all fixture/key inputs and fails closed if one is missing. A configured custody run must report zero skips and never substitutes a synthetic `VerifiedHxpPackage`.

The exact read-only writer-activation smoke selector is `org.tsuyomi.source.extensionmanager.SourcePolicyClientCustodyInstrumentedTest#originalWriterDeclaringArchivesReadWithoutWriteAdmissionAndSettleDeniedActions`. It requires the same frozen original Yamibo signed/unsigned archives and fixture/key arguments above; both archives must retain their actual ADD/REMOVE declarations. The co-located `originalSignedAndExactLocallyApprovedUnsignedLookupsUseNativeDetailAuthority` method additionally covers ESJ/Yamibo native direct lookup and Detail metadata with empty legacy write permissions. No module is generated or re-signed inside either method.

`SourcePolicyClientCustodyInstrumentedTest#originalForumV2ArchivesUseNegotiatedClientApiAndNativeRawSourceAdmission` uses those same frozen original signed/unsigned Yamibo archives and key/root arguments, with independently generated synthetic public thread responses. It exercises the actual `forumPage` API, exact V2 activation and native GET path for first, raw pinned listed-second absent from normalized content, and unique floor-two beyond the normalized first two posts. It neither edits/re-signs modules nor contacts a site. Rebuild/freeze V2 archives before this selector; source assertions alone do not establish runtime admission.

Required paths below that root are `archives/esjzone.signed.hxp`, `archives/esjzone.unsigned.hxp`, `archives/yamibo.signed.hxp`, `archives/yamibo.unsigned.hxp`, plus unchanged producer snapshots `test/fixtures/esjzone-detail-directory.html`, `test/fixtures/esjzone-external-chapter.html`, `test/fixtures/yamibo-page-1.json`, `fixtures/esjzone/search.html`, `fixtures/yamibo/form.html`, and `fixtures/yamibo/search.html`. Both signed archives must use the supplied test key; unsigned archives must contain the same original maintained source modules/assets without a publisher identity. The parent must rebuild/freeze these after producer corrections and stage the files before running this class. Test-only HTTP responses alter pagination markers or inject redirects/remediation; no producer asset is rewritten. Existing `SourceSearchClientInstrumentedTest` needs no additional arguments and retains legacy/non-policy #66 coverage.

`ForumReaderProviderInstrumentedTest` requires device-readable frozen producer inputs `forumProviderArchive` (the actual locally unsigned Yamibo HXP), `forumProviderModule` (its original entry module), `forumProviderPolicy` (its original `assets/source-policy-v1.json`), `forumProviderPage1` and `forumProviderPage2` (controlled physical-page wire fixtures). Every input requires its own `<argument>Sha256` lowercase 64-character SHA-256; the Home restore methods additionally require `forumProviderHome` and `forumProviderHomeSha256` (the Yamibo Home projection wire fixture). Ordinary no-external-input runs retain the opt-in assumption only when every `forumProvider` argument is absent. Once any such argument is supplied, missing required inputs or mismatched hashes fail the test rather than skipping it. The helper imports the archive byte-for-byte through `SourceInstallController.prepare` and explicit `allowUnsignedRisk = true, allowDowngrade = false` approval, checks the prepared and installed archive digest, and compares the verifier-owned entry module and policy asset bytes with the supplied original inputs. It does not reconstruct the manifest, replace source identity/capabilities, alter producer exports/assets or relax verification; only the existing controlled transport/prose fixtures are host-authored. Android does not bundle or redistribute these external producer inputs.

`SourceRemoteLibraryPullInstrumentedTest#protectedHistoryImportPreservesLocalResumeAndExplicitlyAdoptsOnlySelectedWebsiteChapter`
and `#productionDetailFavoriteRecoveryKeepsUnknownMembershipAndDropsAbandonedProcessState`
share the hash-bound `sourceHistoryArchive` and `sourceHistoryArchiveSha256` inputs.
The History method requires an original **signed** maintained ESJ HXP plus its canonical raw
Ed25519 public key in `sourceHistoryPublisherPublicKeyBase64`. The real installer must reach
`PublisherKeyRequired`, admit that key as user-added and require separate nonofficial execution
consent before activation. The co-located Detail method may instead use the original locally
unsigned archive with exact local unsigned-risk consent. Neither method edits or re-signs the
frozen archive. Both use the real SDK, native cookie custody, `ModernSourceController` and in-memory Room with synthetic inline
account/history/favorites/directory HTML only. The history test covers a complete mixed snapshot
with verified imports, local-progress/history-only preservation and independently proven absent
chapters, plus repeated/all-unmatched import, truthful selected-book adoption, metadata-only
updates, hard-directory rollback and fresh-account denial. Assertions retain every website row,
exact Continue Reading positions, undated observations, no local Library/Read Later/mirror
membership and no website writes. No `sourceHistory` arguments means an opt-in skip; supplying any
requires the complete archive/digest inputs and, for History, the publisher public key. Missing or
malformed inputs, a wrong digest or an unsigned History archive fail closed. Use an isolated disposable fixture application:
the existing source-flow fixture resets its source/credential state. Execution belongs to the
parent integration owner; this is maintained-producer controlled-runtime coverage, not live-site
compatibility, complete browser-renewal evidence or signed-source write-readiness proof.

The Detail recovery test mounts the actual production Detail route with its existing read owner,
after admitting a complete favorites snapshot. A public metadata response retires that snapshot by
a semantic Cookie change. The test requires a visible unknown-membership banner, nullable route
membership and explicit refresh restoring exact membership without reviving the retired owner.
Detail's banner, saved membership projection and toolbar share a nullable live-snapshot presence
projection, not the retained local mirror cache. The recreated-owner regression preserves that cache
while requiring live membership to remain unknown until an explicit complete favorites read.
Its synthetic terminal favorites page includes an explicit disabled-next control, matching the
unchanged producer's exhaustion rule; an active page-1 link alone correctly remains `incomplete`.
The shared Detail/directory response also includes the producer-required `book-detail` metadata
root and title; chapter links alone are directory evidence, not a valid Detail projection.
The three suspension-entry gates use the existing 5,000 ms bounds through Compose-aware
`waitUntil` before awaiting the completed signal and asserting on Main; blocking the instrumentation
thread without advancing Compose's scheduler cannot drive UI-owned recovery continuations.
It suspends an older real post-read publication callback, retires that snapshot through metadata,
starts a replacement explicit read, and releases the older tail while the replacement remains
in flight. The replacement must retain its live suppression and pending hint without metadata
replay. An anonymous account response to a later explicit favorites preflight must settle as the
current Detail's targeted login failure after exactly one account GET, with no favorites-list GET
or unsolicited second account check.
It exercises production favorites verification navigation and completion/retry ownership at the
navigation boundary; the test host observes that destination without creating a real-network WebView.
Actual WebView classification/save behavior is not covered. Cancellation must clear the pending hint
without metadata replay. Saved NavHost restoration with fresh flow and entry ViewModels while a
private read is suspended must discard its pending hint and an unowned saved retry token, restore
ordinary Detail content and leave favorites unknown without another favorites-list request. No local
Library/progress change or website write is permitted. The original signed-source REMOVE menu
and its independent readiness/consent remain parent-owned actual-source evidence.
The restoration wait requires replacement NavHost/Detail owners, the recreated flow's exact
selection and its existing read phase to settle before asserting recovery controls; retained Content
on disposed owners cannot satisfy readiness. Original deadlines and visible/null-membership assertions remain unchanged.

Home-v2 dependent-filter regressions use that same original producer input set;
the parent must rebuild/freeze the module/archive containing the optional
`resetFilters:["type"]` declaration, with matching digests, before execution.
`modernHomeDependentBoardTransitionUsesDeclaredDefaultFreshTypesAndNewCursor`
covers all admitted boards, fresh type options, continuation, retained failed
replacement and `全部` using the old mounted query.
`modernHomeSavedDependentTypeLoadsOneSelectedRequestWithoutDefaultBootstrap` and
`modernHomeInvalidSavedChoiceKeepsItsPreferenceAfterProducerRejection` cover valid
and invalid nondefault restoration without a hidden default read or preference replacement.
These remain controlled native-consumer evidence, not live website acceptance.

```text
.\gradlew.bat :source:extension-manager:testDebugUnitTest --tests org.tsuyomi.source.extensionmanager.SourceHomeTraversalTest --tests org.tsuyomi.source.extensionmanager.SourceProjectionJsonCodecTest
.\gradlew.bat :app:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=org.tsuyomi.android.ForumReaderProviderInstrumentedTest#modernHomeDependentBoardTransitionUsesDeclaredDefaultFreshTypesAndNewCursor
```

The instrumented command additionally requires all external arguments above;
run the two named restore methods with the same frozen inputs. Protocol graph
fixtures run through `node --test test/source-parity.test.mjs` in the protocol
component. Only the integration owner executes these checks.
