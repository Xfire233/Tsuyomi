<!-- SPDX-FileCopyrightText: 2026 Tsuyomi Contributors -->
<!-- SPDX-License-Identifier: Apache-2.0 -->

# Reader architecture

## Scope and invariants

The initial reader serves normalized remote chapters and forum-thread pages. Local EPUB/TXT import is not a Phase 0–3 dependency, but it must later produce the same `ReaderDocument`; it must not introduce a second renderer or progress model.

The following values are never durable progress: rendered page index, dual-page spread index, pixel scroll position, scroll extent, image load state, or layout cache identity. The only durable truth is the semantic locator described in ADR 0015.

## Content boundary

```text
Extension parser
  → ReaderDocument (validated protocol DTO)
  → ReaderDocumentRepository
  → ReaderSessionCoordinator
  → ScrollSurface | PagedSurface | DualPageSurface
```

`ReaderDocument` is source-neutral and immutable:

```text
DocumentIdentity: sourceId + remoteBookId + chapterId/threadPageId + revision
Document: title, ordered Block[] and contentDigest
Block: heading | paragraph | image | divider | quote | post
Post: postId, author data, optional floor/timestamp/reply reference, Block[]
```

Block IDs are source-owned stable node identifiers. For plain chapters they are deterministic normalized-content positions; forum post nodes retain the producer's `blockId` (for example, `post-9001`), while native `ReaderLocator.blockId` uses the post's separate immutable semantic `postId` (`9001`). Resolve post locators by semantic PID, preserve producer node IDs for document/anchor mappings, and never strip prefixes or rename producer IDs. Thread navigation revisions cover physical topology and remain stable across different physical page bodies; each page retains its own body revision and host dependency fingerprint for invalidation. The protocol uses plain data only—no HTML, WebView object, Compose type, source parser callback, or raw network response crosses this boundary.

### Capability-gated post/reply presentation — accepted 2026-10-07; Y06–Y14 authorized 2026-10-12

The shared document vocabulary carries typed posts and reply references across source plugins, not a Yamibo-only renderer or persistence model. Preserve stable source/thread/post identity, optional author/floor/time metadata and nested reading blocks; ordinary remote chapters and local publications continue through the same document/locator boundary. Source-neutral typed data enters the host; source HTML/XML, callbacks and platform UI objects do not.

Yamibo owner-only and complete-reply modes are explicitly switchable, with visible behavior owned by UI Constitution §14. A validated source capability selects supported modes; a source name, MIME sniff, empty placeholder or global switch does not invent support. The host projects already admitted ordered posts through the existing Reader. Stable PID, complete canonical post body, ordered image/resource identity and the actual displayed exact semantic locator must agree for an exact mode transform; failure preserves the previous document and location. Mode changes invalidate stale loading/layout/restore work and never turn a percentage fallback into an exact capture. Avatars/signatures remain separately bounded presentation evidence rather than body/progress anchors; optional owner headers do not rewrite canonical text.

Admitted avatar/signature sidecars follow the same native measured text/image layout, remain visibly separated from canonical prose, and disappear with the optional owner header. Complete-reply mode exposes post presentation. Decoration-only viewport/page positions are not exact body progress or adoption evidence; TTS and durable anchors continue to use the unchanged canonical document. Explicit chapter download resolves the same verified span and calls the mandatory private `ForumReaderStore.cacheResources` port for its body and admitted decoration images. Completion is published only after every resource has durable, read-back-verified storage under the captured source lease, mounted-document generation and operation/deadline fence; a visible bitmap, partial resource set or swallowed quota/storage failure is not offline-download proof.

The physical directory also exposes the enabled, accepted host-verified owner catalogue. Explicitly selecting a verified owner row opens that chapter span from physical reading without an adoption transaction; physical rows remain selectable from owner reading. Candidate links never become owner rows before complete verification. Building or enabling a catalogue does not change the mounted document, and adoption of the currently displayed semantic location remains a separate offer/dismiss/confirm transaction.

After an exact forum document is visibly mounted and settled for 600 ms, its route owner may run one G-48 preload cycle per document/package/credential context: at most two not-yet-requested body illustrations through the bounded host media cache, and only the immediate next physical story page or accepted owner-chapter span. `ForumReaderController.prefetchAdjacent` stages admitted pages under the existing lease, generation, deadline and page/byte budgets, then retains them only in bounded memory; one prefetched owner span is reused by foreground selection without another source read. Preload never resolves a missing story boundary, crosses into trailing replies, publishes Reader state or writes normalized caches, history, progress or download markers. EINK and explicit offline loads disable it; navigation, retirement, disposal and cancellation invalidate speculative jobs and late results. Typed source/media failures, including verification-required, stay silent so a later foreground action keeps normal recovery.

The 2026-10-07 0.5.0 reservation is historical and is superseded only for the explicitly authorized Y06–Y14 implementation. `shared:source-contract` exposes `ForumPageResult`, `ForumThreadNavigation`, `ForumSourceLease`, `ForumReaderSource` and closed evidence failures under [source-forum-v1](../../../tsuyomi-protocol/docs/source-projections-v1.md#forum-v1-bounded-physical-page-or-staged-post-gets), [forum-navigation-v1](../../../tsuyomi-protocol/docs/forum-navigation-v1.md) and unchanged ReaderDocument-v2/ADR 0015. `reader:engine` owns `ForumReaderController`; the app adapts its real captured SDK operation and private store, and `feature:reader` consumes one immutable `ForumReaderBinding`/typed action sink in the existing `ReaderScreen`. `loadInitial` consumes the one initial page-1 observation without another GET. Raw physical envelopes retain the 4 MiB/398-container guard; embedded Reader retains 50,000 blocks/96 block depth/390 containers. This implementation authorization is not website proof, device evidence, human acceptance or permission to reopen paused E-ink/full-restoration work.

### 0.5.0 local-input and resource policy — accepted 2026-10-06

The selected entry points are explicit Library import and system file open/share, including bounded multiple-file input. Picker, cold/warm Intent and resumed import share one host-owned admission/duplicate/cancellation state machine; they do not install an extension, import a backup or bypass validation. Read only the URI/FD authority actually granted by the platform, retain a complete private original and report unavailable/revoked providers truthfully. No new bottom navigation item or separate Data import workflow selected.

TXT uses reliable BOM/strict UTF decoding automatically; ambiguous or invalid input requires a decoded preview and explicit encoding choice, including Chinese legacy candidates. Never hide errors with replacement characters or alter original bytes. Chapter detection is a correctable suggestion; without reliable headings use deterministic stable segmentation, not destructive regex splitting. Encoding/segmentation/normalization revision is part of semantic restoration and cannot silently reset bookmarks/progress.

**2026-11-05 supersession:** [UI Constitution G-07](../design/UI_CONSTITUTION.md#a-active-constraint-spine) alone owns consent. Its rule replaces the earlier default-off/per-publication permission gate for ordinary passive HTTPS resources and extra external-link/tail-reading confirmations. Import/parsing/normalization still never fetches book-declared remote content; supported passive resources needed for reading are fetched only through a trusted host resource owner, bound to publication ID/original digest and admitted public HTTPS origins/types. No script/executable content, arbitrary HTML navigation or external CSS/font execution is granted; any supported style/font resource is normalized as bounded inert data, not a browser runtime. This docs-only correction selects no new media schema, transport or grant model, relaxes no restricted/paid access, and neither implements runtime cutover nor settles package installation/code-execution/publisher consent.

Before every initial/redirect request, enforce the admitted logical public HTTPS origin/type; reject HTTP downgrade, explicit local/private/link-local/metadata targets, credentials in URLs and unadmitted redirects. The shared transport owns DNS/address admission and the [user-configured routing contract](SOURCES.md#user-configured-routing), including configured proxies and recognized hostname Fake-IP; the resource owner must not add a public-origin-DNS prerequisite before that transport. Proxy next hops are not resource origins, and original-resource certificate/hostname checks remain mandatory. Bound bytes, decoded pixels, time, concurrency and publication-scoped cache. Never share source cookies/tokens/referrers or trust/capability grants; resource admission does not authorize login, source API requests or website writes. Denial, missing network, quota or unsupported type has a truthful visible outcome without destroying the original/locator.

Loss of resource authority stops new fetches and invalidates in-flight late results under the resource/session epoch. Network authority is not portable metadata/archive state: restore or independent duplication must re-establish current host admission, not inherit another publication's authority or acquire a new consent barrier. Direct user HTTP(S) hyperlink activation hands off to the system browser under G-07 without a second confirmation; dangerous URI schemes never execute. Pending acceptance covers ordinary passive/direct use without added consent, zero requests from parsing or failed admission, hostile redirect/address/type, authority retirement and stale results, plus correct offline reading/state retention. Existing resource-owner and Reader behavior seams remain the regression owners; this edit supplies no runtime evidence.

### Real-publication compatibility — authorized 2026-10-09

EPUB admission includes image-based fixed-layout publications and bounded large collections. Preserve validated spine/navigation order, declared page progression, resource identity and complete content. Archive admission accounts for entry count, path uniqueness, per-entry/total expanded bytes and compression limits independently; a finite entry-count bound must accommodate ordinary large collections rather than replace byte accounting. Load/normalize chapters on demand; no all-book pagination or full-text index is a prerequisite for opening, jumping or restoring. Cross-chapter seeks and return anchors reuse the existing exact semantic navigation owner.

Complete initial import/reassociation admission retains its whole-publication safety, link/anchor, resource and compatibility checks. Ordinary reopening of an admitted EPUB/MOBI/AZW3 reuses the original-bound native admission record defined in DATA and normalizes only requested prose sections; it must not repeat every section's admission work. An older or archive-restored original without a current valid record undergoes one explicit re-admission under the native original owner, preserving identity and reading state, before subsequent opens use that path. A corrupt/stale record is never accepted as proof or replaced with partial content. Original-byte verification and necessary format-directory/catalog inspection remain required; this is not a promise that isolated Kindle reconstruction reads only one compressed source record.

EPUB3 prefers its declared navigation document; when none is declared, an actual spine-selected or manifest NCX may supply the directory through the same bounded validation. A malformed declared navigation document is not concealed by fallback. MOBI7 and KF8 retain their authored NCX hierarchy and exact targets rather than substituting a shorter inline guide when NCX exists. Navigation occurrences and spine sections are different counts: Detail and Reader retain authored labels, order, hierarchy and distinct fragment destinations, supplementing genuinely unrepresented sections without merging prose identities. Explicit directory selection targets the section start or authored fragment; Continue Reading retains the saved locator. Current-directory selection resolves semantic block/offset ordering, not only a shared section ID.

Normalize inert SVG wrappers around admitted publication images without executing SVG, scripts or external references. Retain fixed-layout image/progression metadata as typed native data, not raw markup or a separate WebView renderer. UI Constitution owns full-viewport independent-cover fitting, comic scrolling/paging/zoom and gesture boundaries. Zoom/pan is transient presentation state, never a substitute for the durable semantic locator; orientation/mode changes and late resource results retain the established session fencing.

For newly admitted verified image-only fixed-layout spines, use one canonical native image document with deterministic stable per-page block/fragment anchors. Preserve every original page and authored directory label; resolve original spine paths/fragments to the corresponding canonical page anchor. This explicit projection enables continuous images and meaningful dual pairs without a second renderer or cross-document progress model. It does not merge reflowable prose sections or alter their identities. Normalization revision participates in document identity; any incompatible prior location receives an honest precision result, never an invented exact match. Grouping image references does not authorize eager decoding of all images.

Kindle protection detection uses the actual format encryption/protection fields; EXTH identifier presence alone is not encryption. Preserve real DRM rejection, bounded isolated parsing and cancellation. Content reconstruction must terminate within the existing resource budgets without omitting sections or hiding pathological work behind larger timeouts. Parser metadata projection uses the selected parser's actual public fields. Visible compatibility outcomes remain localized and grouped without concealing unsupported or missing content.


## Locator

```text
ReaderLocator
├── document identity
├── stable block ID
├── compact anchor digest
├── Unicode code-point offset in block
└── bounded chapter / whole-book fallbacks
```

Restore order: exact block + anchor + offset, matching block + nearby anchor, matching block bounded progress, then chapter/whole-book fallback. Each result reports exact, degraded, or unavailable precision. A degraded or unavailable capture must not overwrite the latest valid semantic capture during a renderer rebuild.

For thread pages, `postId` is primary. Floor number, physical page, and post index are fallbacks only. This preserves position if pagination or post ordering changes.

## Navigation projections

`ReaderDocument` represents one resolved unit. It must not be overloaded with source-route aliases or a derived forum contents page. `ForumThreadNavigation` (protocol v1) is a separate immutable projection containing original catalogue entries, physical-page/content identity, canonical-versus-alias role, source order, and an optional host-verified owner catalogue.

```text
source catalogue route ─┐
source catalogue alias ─┼→ ForumThreadNavigation → resolved ReaderDocument
owner catalogue entry ──┘                              ↓
                                             semantic ReaderLocator
```

Direct catalogue selection preserves the selected source route. Previous/next uses one distinct physical page in source order. A history resume alone may resolve a `postId`/floor target to another physical page before document load; this resolution is a versioned, cancellable engine transition. Owner catalogue construction is a direct user action outside reader rendering: resolve candidate PID, fetch only bounded target pages, verify thread/post/page/owner/nonempty content, then persist the derived projection under its source fingerprint. Partial, cancelled, unverified, or stale results are not catalogue data.

Canonical Detail reading dispatch follows the installed forum capability, including ordinary valid-directory Start/Continue and row selection after Library or Search entry. Start/Continue restores actual semantic progress; only an explicit row captures a generic content override. Resolve that override against the actual same-book/source-lease navigation: require exactly one matching canonical physical entry, or exactly one matching entry when no canonical exists. Never parse source-shaped IDs, infer page order, promote unverified owner candidates or fall back to legacy reading for a forum target. Unknown/ambiguous targets fail without replacing saved progress.

All new canonical entries, including Start and semantic Continue, keep boundary discovery, presentation restoration and requested-target admission provisional. Resolve the initial story boundary before mounting the complete requested projection; a suspended boundary operation cannot expose untrimmed body or resources. When bounded boundary discovery returns typed `INCOMPLETE`, a no-progress Start may mount only an independently admitted complete root owner post: physical page 1, first canonical post, exact owner, explicit floor 1, stable PID and nonempty body. Preserve only that post's nested anchors, resources and matching presentation metadata, with `THREAD_PAGE` kind and visible unresolved-end/retry state; no later posts, completion claim, trailing-reply row, adjacent preload or inferred complete progress. An absent/ambiguous root proof or any different semantic resume target remains unmounted/unwritten. A failed or missing resume dependency preserves the original intent for Retry. Online entry may fetch only demanded bounded target/dependency evidence, reusing its admitted initial response; offline entry reports missing evidence without substituting page one. Ordinary reply PID resume chooses a compatible capability-admitted projection from the actual target post/body evidence, not a guessed saved mode or source-shaped ID. Direct logical trailing-reply Continue uses that exact target under G-07 without a separate confirmation; cancelling any still-unadmitted new canonical entry returns to Detail.

Select the compatible semantic-resume projection before evaluating an owner-only projection that may be empty on a discussion-only story page. Startup presentation flags remain restoration intent until the entry is admitted; provisional defaults and failed restoration cannot replace them. A no-progress Start releases its body/resource/progress barrier only after required presentation restoration succeeds.

A direct physical selection beyond the admitted story boundary retains its exact admitted entry and requests that physical tail page under G-07, not the boundary's default tail page or a second confirmation. Ordinary deliberate story-end entry retains its existing boundary-tail target. Exact boundary/source/target admission precedes document/progress swap. Failed/cancelled/stale admission preserves the origin. A newly opened canonical entry keeps its provisional initial page unmounted and unwritten until target admission succeeds; cancellation aborts back to Detail.

The host independently verifies every candidate from admitted first/second owner-post provenance: same book/thread, exact resolved PID/page, evidenced owner and nonempty text/quote/image body. Discovery completeness is separate from physical-page completeness. Disabled, recognized no-directory, building/progress, complete, transient failure, structural/incomplete/capped failure and offline-missing/stale evidence are distinct states. Fewer than two starts or any failed/unverified candidate is never an accepted partial catalogue. Source display order remains separate from verified page/post chronology. Prior accepted fingerprinted evidence survives a transient failed rebuild, without being relabelled freshly verified; package/grant/credential/source/navigation/owner/verifier mismatches and changed dependency digests invalidate adoption/use.

An owner chapter starts inclusively at its verified PID and ends exclusively at the next chronological start, even if authored display order differs. For the last story chapter, use the story boundary defined by UI Constitution §14.1b: reliable explicit end-floor evidence, otherwise the entire thread's last verified owner floor. Physical thread end alone is not that boundary. Preserve cross-floor continuation up to this bound; source evidence must establish it without crawling the entire discussion tail. Traverse only the bounded admitted pages needed by the requested story span, rejecting missing starts/ends, repeated pinned PIDs, conflicting duplicate/dependency evidence and exhausted operation limits. Retain ordered stable owner PIDs, anchors and page/content/revision/digest dependencies. `ForumReaderStore` persists complete admitted normalized physical pages, catalogues and spans in full lease partitions; `ForumCacheWriteFence.isCurrent` is checked immediately before each atomic write after suspension. Offline span re-entry compares every retained dependency and semantic unit; missing pages or stale digests fail explicitly, never as a shortened cached chapter.

The trailing reply unit starts strictly after the admitted story-end PID, retains all authors and reply identities, and contributes one stable source/book-bound `后续回复` navigation row. Its exact boundary/source lease and Reader-session target/generation fences govern loading, preload, layout and publication. Direct entry/Continue follows G-07 without extra confirmation; a row, restored default or speculative next-unit preparation alone issues zero tail loads. Cancelled entry cannot publish late content or reset saved tail progress. Continue to store semantic PID/canonical body offsets across page fragments rather than create a chapter per reply. UI Constitution §14.1b owns the visible completion/direct-entry sequence; this does not authorize whole-thread fetching or a second renderer.

The installed forum SDK's bounded boundary operation independently observes the first owner-filtered page and its evidenced terminal owner page (at most two GETs). Only after that proof identifies the terminal PID may the host reuse its unique occurrence in an already-admitted complete canonical physical page retained by the current Reader controller under the exact source/book/thread/owner/navigation lease; otherwise it uses the existing metadata-only PID resolver (at most one GET, whose findpost redirect is observed, not followed). Missing, ambiguous, foreign or stale page evidence cannot supply a hint; retirement aborts the operation. Catalogue links, projected/provisional bodies and a persistent index alone do not prove this association. It never substitutes the overall thread reply count or currently loaded last owner for a filtered total, or decodes a new physical discussion document to locate the end. The filtered total comes from the owner-filtered response itself: an explicit total or, per [source-projections-v1](../../../tsuyomi-protocol/docs/source-projections-v1.md), its own rewritten filtered reply count matched exactly by the observed page's post count; otherwise it is unresolved. The normalized lease-partitioned cache retains boundary proof and a PID-to-physical-page index for already admitted pages; admitted semantic tail resume reuses this index, not a whole-thread search. Boundary responses, demanded story-page dependencies and direct target admission recheck the captured package/grant/credential/thread/owner/navigation lease and operation deadline. The source topology revision remains thread-based; body/dependency digests remain independent.

The installed boundary adapter preserves capped, incomplete and deadline failures as typed evidence failures. Only recognized unsupported discovery returns an absent boundary; a failed attempt cannot latch that unsupported state or prevent a fresh bounded Retry. The safe root-only Start described above retains the typed incomplete reason separately from its readable projection, never turns it into unsupported or grants any later content. A previously mounted boundary-admitted document remains intact when replacement boundary discovery fails.


Catalogue adoption is an explicit offer/dismiss/confirm transaction. Only the actual mounted exact position mapping to exactly one accepted chronological interval may prepare an offer; reply mode suppresses owner adoption. Confirm rechecks the catalogue fingerprint, document/display/session generation, source lease and dependency digests before one document/navigation/location swap. Movement, mode change, replacement, cancellation, stale work or ambiguous/unavailable mapping retains the physical origin. Building, offers, dismissal and cache/download do not write progress/history/completion; only the mounted Reader's semantic locator owns durable progress. Consumer-visible regressions live in `reader:engine` forum controller tests and the existing Reader rich-content/production-screen integration seams; executed evidence and online/human approval remain separate gate receipts.


### Chapter-scoped seek and deliberate Standard scroll edges — accepted 2026-10-09

Reader seek always projects the current chapter only, for every profile and flow. Continuous Standard seek is a continuous chapter-local range; paged/dual seek uses actual measured page/spread stops. A known complete one-stop page plan presents a read-only chapter page position rather than a Slider with a dead range or SetProgress action. It never substitutes whole-book seek or silently changes scope, and an incomplete plan must not invent a one-page total.

Edge eligibility is admitted metadata, not a renderer heuristic. `ReaderDocumentKind` retains `CHAPTER`, `THREAD_PAGE` or `UNKNOWN`, with `UNKNOWN` as the conservative default. Remote decoding preserves declared protocol `chapter`/`threadPage`; declared `threadPage` always wins over caller provenance. For a legacy remote shape with no declared kind, the existing source operation owner may supply explicit `legacyOperationKind=CHAPTER` only after classified operation `chapter`, `parseChapter` and exact requested identity/content admission. Raw/default legacy decoding without that provenance remains `UNKNOWN`. Local section admission explicitly supplies `CHAPTER`. Ordinary chapter crossing requires admitted `CHAPTER` plus actual mounted top/bottom geometry; unproven legacy/old normalized `UNKNOWN` cache entries remain ineligible. The directly requested and admitted logical `后续回复` chapter may admit bounded intra-chapter fragment continuation through its current generation-fenced adjacent owner and explicit `scrollContinuationEnabled`; its physical `THREAD_PAGE` fragment remains incomplete and never gains chapter/thread completion. Other `THREAD_PAGE` documents remain ineligible. Never promote a cache entry based on its lookup path or refetch merely to manufacture eligibility: old offline content remains readable, but lacks edge crossing until a separately admitted replacement carries known kind. Viewport end or absent Post blocks never establishes completion. Do not infer forum-thread completion/pagination or guarantees beyond protocol and existing operation admission.

Standard SCROLL may request a known real chapter crossing or explicitly admitted tail-fragment continuation only after a NEW pointer drag begins at the mounted boundary, exceeds the deliberate distance threshold in the outward direction and is released: upward at bottom requests the immediate next start; downward at top requests the immediate previous end. Reaching an edge within the existing scroll/fling sequence is insufficient. No velocity/inertial crossing, cancelled/under-threshold crossing or more than one adjacent-owner handoff per gesture. The Reader gesture owner must yield to zoomed-image pan, nested table scroll, text selection, Slider and sheets; the transient edge cue is presentation, not a second navigation owner.

The existing generation-fenced foreground chapter owner admits the target before replacing the visible origin. Loading failure, missing adjacent chapter, cancellation or stale work preserves the current chapter's exact visible edge position and does not commit target progress. Previous-end positioning resolves the target's real semantic end through its actual presentation, not a saved unrelated locator. Successful edge traversal is ordinary adjacent reading, not seek/bookmark/directory exploration; preserve existing ordinary settled-position, completion and return-anchor accounting. A loaded subset of a dynamic forum/reply stream is not a complete chapter end. Seamless whole-book scroll remains future EXPERIMENTAL and deferred; no all-book pagination, speculative stream flattening or new cross-document progress model is authorized.

## Presentation transactions

`SettledPositionSnapshot` is the in-memory handoff contract for a compatible presentation transition. It contains locator, locator precision, document identity/revision/digest, session epoch, layout key/revision, and a visual-commit witness. It is not durable and cannot cross a different document identity.

```text
freeze input epoch → capture exact settled locator → cancel old work
→ mount target surface → bounded restore → target visual witness
→ resume durable writes/preload
```

The current mounted exact capture wins. A same-document settled snapshot may be used only while the mounted renderer is rebuilding; degraded/unavailable captures never overwrite it. Any user navigation, source-content change, new layout/session epoch, or cancellation invalidates the transaction. The target surface is allowed to commit only if every provenance value still matches.

Ordinary illustration observations use the document-content lifetime, not the locator/progress epoch. Selecting a bookmark or return position within the same document preserves pending image results; replacing content or disposing the owner cancels and fences them. A cross-chapter internal-link fragment is committed atomically with its accepted chapter selection after snapshot persistence; cancellation, newer navigation or same-chapter ABA cannot inject an old fragment into the new selection.

Raw-route ↔ structured-forum-reply remains a source-content transition, not a compatible renderer switch. Raw-content transforms need a source-declared `DocumentTransform` reporting `exact`, `degraded` or `unavailable`. For the authorized typed forum path, the host may establish exactness only through unchanged admitted canonical post/PID/body/image evidence and an actual displayed exact locator; it rejects an unavailable mapping rather than silently switching to an unrelated percentage. Ordinary renderer-only presentation transactions remain unchanged.

## Preview sessions

SCROLL scrubbing uses engine-owned `PreviewSession`, `FrozenPreviewPlan` and `PreviewVisualWitness` for its existing target/epoch transaction. PAGED/DUAL scrubbing does not use that page-engine catalog or visual-witness branch: Standard and EINK share the ORIGINAL mounted-body `seekPreview`/`displayPageIndex` path. The latest human correction deletes EINK-specific rendering, image pinning and seek-only chrome collapse, without changing Standard rendering or adding another canvas/overlay/body/window. Normal document layout, table presentation, system bars, immersion and insets remain owned by the original path. Hold does not write durable progress/history; candidatebe95d85d's special preview is human-REJECTED for ghosting and its static pixel equality cannot establish acceptance.

For SCROLL only, existing engine preview input/witness matching and epoch cancellation remain. PAGED/DUAL release captures the committed origin, calls the existing `commitPage` once and uses `commitInternalJump`; it does not await a page-engine visual witness or keep a pending draw-release. Preserve original Standard percentage input mapping; EINK retains native discrete chapter page-stop input mapping. Actual page/spread stops stay chapter-local. The removed bounded-window/60%-area and newer full-viewport SPECIAL paths must not return, and neither label-only nor release-only visible preview replaces mounted-body scrubbing.

Native cancellation or Back discards the uncommitted mounted-body target and restores the origin without progress writes. Callback lifetime, session/restoration owner and layout-generation invalidation reject stale paged releases; late callbacks cannot write or restore into a newer owner. SCROLL retains its own engine preview/witness fencing. Existing internal-jump origin capture and return behavior remain; page release is not upgraded into the deleted witness-gated transaction. Constitution §14/A.1 own the original shared live mounted-body presentation, not an independent EINK rendering surface.

## Non-linear return anchor

A successfully settled non-linear navigation may retain one in-memory `ReturnAnchor` for the active Reader book/session. It captures the exact committed semantic locator immediately before the first progress-track tap, committed seek release, bookmark selection, or directory chapter selection. Later non-linear jumps do not replace it. Preview-only, cancelled, failed, restoration, relayout, preload, and ordinary page/scroll movement never create an anchor.

The anchor carries book identity, locator, capture precision, document/session generation, and a return-in-progress witness. It may resolve across chapters of the same book through the existing bounded generic exact-locator navigation owner, but cannot cross book identity or survive leaving the Reader session/process. Cross-chapter return must not route through durable-bookmark membership validation: the session-only origin need not be a saved bookmark, and bookmark absence alone cannot become a chapter-unavailable failure. Return performs one ordinary generation-fenced semantic navigation, clears the anchor only after the target visibly settles, and never creates a second anchor from that return. Three successfully settled ordinary page/scroll advances also clear it. The anchor is not durable progress, history, a bookmark, or a second locator authority; normal settled-position persistence remains unchanged.

## Session and layout state

`ReaderSessionCoordinator` is the only component allowed to mutate active navigation state. It owns:

- active document/revision and current semantic locator;
- foreground navigation generation and cancellation token;
- requested versus settled location;
- profile/typography/viewport layout key;
- directional prelayout and adjacent-document preload budget;
- durable-progress debounce and lifecycle flush;
- typed load, layout, restore, and source errors.

All session transitions are immutable and versioned. A task may commit only when its document, session, layout key, and navigation generation still match the active session. This prevents late content, image, prefetch, or relayout work from jumping the reader backward.

## Paged layout

`reader/engine` calculates page boundaries incrementally via a `LayoutPort`. Android's `ComposeLayoutPort` wraps `TextMeasurer`. A measured fragment holds both boundary metadata and the same `TextLayoutResult`/draw data used by Canvas. The visible page plan holds only a bounded sliding window; it is never serialized.

```text
semantic locator
  → resolve block/span
  → measure visible fragment(s)
  → immutable PagePlan
  → one stable UI commit
  → low-priority directional expansion after idle
```

Text layout is expensive and depends on width, density, font resolver, line spacing, font scale, and layout direction. The layout key includes all metric-affecting parameters plus document revision. Color-only changes do not invalidate pagination. Cache memory is bounded by layout count and byte budget; a low-memory event discards plans, never locators.

## Scroll and dual page

The scroll surface virtualizes blocks and publishes semantic captures after a settled layout. The paged surface consumes `PagePlan`; dual-page pairs adjacent logical pages but stores the same locator. All three implementations report the initial mounted forum locator without user input only after real settled viewport measurement or attached nonempty page/spread geometry admits the canonical target. A restored canonical target visibly inside a measured line preserves its exact code-point offset, not the line start. The mount decision is fixed for the collector lifetime; consuming it and restarting observation cannot synthesize an ordinary advance or consume a return-anchor advance. The separate mounted callback captures the document and document generation; observation, progress/history publication and preload eligibility reject a replaced generation even when document content is equal. Crossing a chapter boundary is a coordinator transition, not an adapter side effect. Adjacent preloading is bounded and never replaces the visible document while a gesture or navigation is in flight.

### Bounded adjacent preloading

STANDARD may preload only after the current exact document has visibly mounted and the active route has remained settled for a short bounded interval. One cycle may fetch at most the immediate next chapter plus two not-yet-requested illustrations from the current document. The next document is retained in the existing bounded in-memory `ReaderDocumentCache`; it is not written as an explicit offline/downloaded chapter and cannot create a cache marker. Illustration requests use the existing host media cache and retain its origin, credential, byte and decode limits.

The preload owner captures book identity, current document generation, selected chapter, source package revision and credential revision. Any mismatch, foreground navigation, owner disposal or cancellation stops the work and rejects late results. Offline loads, E-ink, verification-required responses and other typed failures do not start recovery UI or mutate the visible Reader. Preload never writes progress, completion, history, pin/read-later state or a non-linear return anchor. A foreground transition may consume an exact prefetched document; otherwise the normal typed request path remains authoritative.

Forum post-card preview, navigation cost, cross-flow/external-setting resume and story-directory separation follow the accepted [UI Constitution §14.1b](../design/UI_CONSTITUTION.md#141b-forum-reply-stability-and-directory-integrity--accepted-2026-10-13). Reuse the admitted document/navigation/cache and canonical PID/body-offset mapping; layout preparation is not a new source response or durable progress authority. A physical thread-end witness alone does not establish the final story body's boundary.

The accepted 2026-09-12 adaptive-flow contract separates durable requested flow from effective presentation. For a Standard `DUAL` request, an ineligible window temporarily renders `PAGED`; eligible width restores `DUAL` automatically. Window changes never write back the fallback to preferences or replace the global-default/per-book precedence. Use the presentation transaction above to preserve semantic position; a changed layout epoch discards uncommitted preview work. Page/spread indexes remain transient. UI presentation is owned by Constitution §14.1a; portable requested flow is owned by ADR 0008.

Semantic-position bookmarks are separately durable identity-keyed data, not a renderer-owned set or progress mutation. Each bookmark is a `ReaderLocator`; a block plus Unicode code-point offset distinguishes positions in the same document while recapture time and rendered metrics never create another position. Reader receives bookmark state/actions from the existing domain owner; auxiliary tabs do not create independent copies. Their transfer and presence boundaries are owned by ADR 0008.

## Images

Image blocks reserve validated display geometry before decode. Decode and cache keys include document revision, source URL identity, requested dimensions, and display-profile version. Replacing an image never changes a saved locator. E-ink uses bounded grayscale/static rendering and commits the image only after a stable frame is ready.

The native illustration gallery required by E07/Y14 is transient Reader presentation over canonical admitted image blocks, including images nested in canonical forum bodies, not avatars/signature sidecars or a second document. It reuses the original document-content media owner and existing bounded decoded states; opening a gallery grants no new network, cookie, origin or write authority. Visible Reader and gallery subscriptions must compose without one releasing the other's resource; only the selected gallery image becomes additionally visible, with no gallery-wide eager fetch. Document replacement, owner disposal and existing package/credential/source fences retire stale observations. Gallery image index, zoom and pan never enter semantic progress, history or return-anchor transactions.

## E-ink

E-ink uses the global `DisplayEnvironment`; it is not a reader preference. It turns off page transitions, paper curl, animated bars, background images, intermediate layout animation, and nonessential prelayout. Settled transitions share the root's stable drawing and manual-redraw epoch; no advanced refresh coordinator, vendor backend or hardware-waveform guarantee is introduced.

EINK effective presentation remains immediate measured PAGED or eligible DUAL, not continuous scroll; Standard requested flow and one semantic locator survive profile changes. Previous/next controls and optional hardware keys remain. Chapter-only seek/numeric sliders retain point/drag, actual stops, one final commit and cancellation safety, and a known one-stop chapter shows read-only position. The latest2026-10-09 human correction deletes EINK-specific preview and reuses ORIGINAL unchanged Standard live mounted-body preview: no special full-viewport canvas, overlay/second render or old bounded window. Contents/bookmarks/settings retain safe-viewport access and measured narrow left selector/right selected content; project/draft identity and overflow paging remain. UI_CONSTITUTION owns these rules; rollback does not resume global EINK restoration.

## Tests

| Level | Contract |
|---|---|
| JVM | locator ordering, settled-capture precedence, switch transaction cancellation, SCROLL preview witness/epoch invalidation, fake-measurer page boundaries, cache eviction, navigation and chapter traversal |
| Protocol fixture | normalized documents, malformed blocks, stable IDs, thread post identities, catalogue aliases, canonical roles, and verified owner entries |
| Android instrumentation | Compose measurement/draw consistency, reflow, original shared mounted-body scrub preview with transaction isolation (no independent EINK preview surface), images, process recreation, volume keys, E-ink commits |
| AVD/device | source chapter open, page/scroll/dual switch, preview commit/cancel, progress restore, no visible stale-layout jump |
