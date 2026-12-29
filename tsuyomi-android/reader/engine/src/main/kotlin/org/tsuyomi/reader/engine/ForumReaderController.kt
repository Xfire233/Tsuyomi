// SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
// SPDX-License-Identifier: Apache-2.0
package org.tsuyomi.reader.engine

import java.security.MessageDigest
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.sourcecontract.ForumCatalogueCandidate
import org.tsuyomi.shared.sourcecontract.ForumCatalogueSourceKind
import org.tsuyomi.shared.sourcecontract.ForumCoverEvidence
import org.tsuyomi.shared.sourcecontract.ForumEvidenceException
import org.tsuyomi.shared.sourcecontract.ForumNavigationEntry
import org.tsuyomi.shared.sourcecontract.ForumPageResult
import org.tsuyomi.shared.sourcecontract.ForumPostPresentation
import org.tsuyomi.shared.sourcecontract.ForumPageTarget
import org.tsuyomi.shared.sourcecontract.ForumReaderCapabilities
import org.tsuyomi.shared.sourcecontract.ForumReaderLimits
import org.tsuyomi.shared.sourcecontract.ForumReaderOperation
import org.tsuyomi.shared.sourcecontract.ForumReaderSource
import org.tsuyomi.shared.sourcecontract.ForumSourceLease
import org.tsuyomi.shared.sourcecontract.ForumThreadNavigation
import org.tsuyomi.shared.sourcecontract.ForumSelectionRole
import org.tsuyomi.shared.sourcecontract.ForumStoryBoundary
import org.tsuyomi.shared.sourcecontract.ForumStoryBoundaryKind
import org.tsuyomi.shared.sourcecontract.MAX_READER_BLOCK_DEPTH
import org.tsuyomi.shared.sourcecontract.MAX_READER_NESTED_BLOCKS
import org.tsuyomi.shared.sourcecontract.ReaderAnchorTarget
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderDocumentKind
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.shared.sourcecontract.forumDecorationImageId
import org.tsuyomi.shared.sourcecontract.forumOwnerContentId
import org.tsuyomi.shared.sourcecontract.canonicalAnchorText
import org.tsuyomi.shared.sourcecontract.nestedBlocks
import org.tsuyomi.shared.sourcecontract.targetForAnchor

/** A newer download retired this acquisition, not an ordinary cancellation of the reader. */
class ForumCacheReplaced : CancellationException("Forum data replaced")

/** Stores retain [networkAdmission] for actual ancillary HTTP and invoke [commit] around the final atomic move. */
data class ForumCacheWriteFence(val lease: ForumSourceLease, val operationGeneration: Long,
    val documentGeneration: Long, val networkAdmission: suspend () -> Unit,
    val commit: suspend (suspend () -> Unit) -> Unit, val acquisition: ForumReaderOperation? = null,
    val isCurrent: () -> Boolean)

/** Verifies the exact resources cached by this operation after its other dependencies read back. */
fun interface ForumResourceReadback {
    suspend fun verify(remainingMillis: Long)
}

/** One Detail download. All writes, including loadInitial, remain private until this call. */
interface ForumPhysicalReplacement : ForumReaderStore {
    suspend fun publishPhysicalReplacement(lease: ForumSourceLease, route: ForumNavigationEntry,
        fence: ForumCacheWriteFence, verifyMedia: suspend () -> Unit)
}

/** All stores are host-private, lease-partitioned and atomic. Implementations must not use raw HTML caches. */
interface ForumReaderStore {
    suspend fun readInitialLease(): ForumSourceLease?
    suspend fun readPage(lease: ForumSourceLease, page: Int): ForumPageResult?
    suspend fun readPostPage(lease: ForumSourceLease, pid: String): Int?
    suspend fun writePage(lease: ForumSourceLease, page: ForumPageResult, fence: ForumCacheWriteFence)
    suspend fun readCatalogue(lease: ForumSourceLease): VerifiedForumCatalogue?
    suspend fun writeCatalogue(lease: ForumSourceLease, catalogue: VerifiedForumCatalogue, fence: ForumCacheWriteFence)
    suspend fun readSpan(lease: ForumSourceLease, catalogueFingerprint: String, entryId: String): VerifiedForumSpan?
    suspend fun writeSpan(lease: ForumSourceLease, span: VerifiedForumSpan, fence: ForumCacheWriteFence)
    suspend fun readBoundary(lease: ForumSourceLease): ForumStoryBoundary?
    suspend fun writeBoundary(lease: ForumSourceLease, boundary: ForumStoryBoundary, fence: ForumCacheWriteFence)
    /** Project the next matching start/open-end span header, in reverse chain order, without decoding chapter bodies. */
    suspend fun findStorySpan(catalogue: VerifiedForumCatalogue, endPid: String, before: Int): ForumStorySpan?
    /** Cache validated resources and return the operation-bound final disk readback. */
    suspend fun cacheResources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence): ForumResourceReadback
    /** Read-only verification for previously cached resources without a current download readback. */
    suspend fun verifyResources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence)
}

data class ForumPageDependency(val physicalPage: Int, val contentId: String, val revision: String, val digest: String)
data class ForumStorySpan(val index: Int, val dependencies: List<ForumPageDependency>)
data class VerifiedForumEntry(
    val candidate: ForumCatalogueCandidate,
    val physicalPage: Int? = null,
    val contentId: String? = null,
    val postIndex: Int? = null,
)

data class VerifiedForumCatalogue(
    val lease: ForumSourceLease,
    val fingerprint: String,
    val verifiedAt: Instant,
    /** Authored display order; the producer supplies chronological next-start links separately. */
    val entries: List<VerifiedForumEntry>,
    val dependencies: List<ForumPageDependency>,
) {
    internal val byStart by lazy { entries.associateBy { it.candidate.startPid } }
    val chronologicalEntries by lazy { chronology(this) }
}

data class VerifiedForumSpan(
    val lease: ForumSourceLease,
    val catalogueFingerprint: String,
    val entryId: String,
    val startPid: String,
    val endPidExclusive: String?,
    val orderedOwnerPids: List<String>,
    val dependencies: List<ForumPageDependency>,
    val document: ReaderDocument,
    val postPresentation: List<ForumPostPresentation>,
)

enum class ForumFailureKind { TRANSIENT, STRUCTURAL, INCOMPLETE, CAPPED, OFFLINE_MISSING, STALE, UPGRADE_REQUIRED }
enum class ForumImageFailure { DECODE, TIMEOUT, OFFLINE_MISSING, NOT_GRANTED, INVALID_REFERENCE, RESPONSE_REJECTED, UNAVAILABLE }
data class ForumReaderFailure(
    val kind: ForumFailureKind,
    val reason: String,
    val sourceFailure: SourceException? = null,
    val imageFailure: ForumImageFailure? = null,
) {
    val deadlineExceeded: Boolean get() = kind == ForumFailureKind.CAPPED && reason == "deadline"
}
sealed interface ForumCatalogueState {
    data object Disabled : ForumCatalogueState
    data object NoDirectory : ForumCatalogueState
    data class Building(val verified: Int, val total: Int) : ForumCatalogueState
    data class Complete(val catalogue: VerifiedForumCatalogue, val retainedAfterFailure: Boolean = false) : ForumCatalogueState
    data class Failed(val failure: ForumReaderFailure, val retained: VerifiedForumCatalogue?) : ForumCatalogueState
}
sealed interface ForumReadingUnit {
    data class Physical(val page: Int, val selectedEntryId: String) : ForumReadingUnit
    data class OwnerChapter(val entryId: String, val span: VerifiedForumSpan) : ForumReadingUnit
    data class TrailingReplies(val page: Int, val boundary: ForumStoryBoundary) : ForumReadingUnit
}

/** Identity of one resolved read, shared only by its failure, retries and matching publication. */
class ForumAdjacentTicket internal constructor(val forward: Boolean, val landAtEnd: Boolean, label: String?) {
    // Physical traversal may skip pages without an owner body before reaching the requested stop.
    var targetLabel: String? = label
        internal set
}

private const val TrailingRepliesTitle = "后续回复"

data class ForumAdoptionOffer(
    val token: String,
    val catalogueFingerprint: String,
    val documentGeneration: Long,
    val displayGeneration: Long,
    val entryId: String,
    val label: String,
)


fun forumRepliesContentId(threadId: String): String = "forum-replies:$threadId"

data class ForumReaderState(
    val lease: ForumSourceLease,
    val capabilities: ForumReaderCapabilities,
    val generation: Long = 0,
    val documentGeneration: Long = 0,
    val document: ReaderDocument? = null,
    val locator: ReaderLocator? = null,
    /** Original request validated by the mount that produced this document generation. */
    val resumedFrom: ReaderLocator? = null,
    val locationPrecision: LocatorPrecision = LocatorPrecision.UNAVAILABLE,
    val unit: ForumReadingUnit? = null,
    val navigation: ForumThreadNavigation? = null,
    val catalogueEnabled: Boolean = false,
    val catalogue: ForumCatalogueState = ForumCatalogueState.Disabled,
    val acceptedCatalogue: VerifiedForumCatalogue? = null,
    val repliesEnabled: Boolean = false,
    val ownerHeaderVisible: Boolean = false,
    val controlsVisible: Boolean = false,
    val loading: Boolean = false,
    val failure: ForumReaderFailure? = null,
    val adoptionOffer: ForumAdoptionOffer? = null,
    val adoptionAvailable: Boolean = false,
    val cover: ForumCoverEvidence = ForumCoverEvidence.Unresolved,
    val cachedOwnerEntries: Set<String> = emptySet(),
    val postPresentation: List<ForumPostPresentation> = emptyList(),
    val storyBoundary: ForumStoryBoundary? = null,
    val boundaryFailure: ForumReaderFailure? = null,
    val rootOnly: Boolean = false,
    val storyEnded: Boolean = false,
    val tailResumePending: Boolean = false,
    val retired: Boolean = false,
    /** Book preference, independent of the selected physical page or trailing discussion. */
    val showReplies: Boolean = capabilities.repliesMode,
    /** Only these visible semantic PIDs get card presentation. */
    val replyPostIds: Set<String> = emptySet(),
    /** While parked on visible prose, this exact reply remains the last real progress. */
    val hiddenReply: ReaderLocator? = null,
    val adjacentTicket: ForumAdjacentTicket? = null,
)

private class ForumRejected(val failure: ForumReaderFailure) : RuntimeException(failure.reason)
private class RetiredForumOperation : CancellationException()

/**
 * One route-owned, serialized foreground owner. Every suspension rechecks its generation and source lease.
 * The app publishes immutable [state], mounts its document in the existing Reader, and persists only
 * the locator emitted by that mounted Reader. Builds, offers, dismissals and cache writes are not visits.
 */
class ForumReaderController(
    val lease: ForumSourceLease,
    private val source: ForumReaderSource,
    private val store: ForumReaderStore,
    private val onState: (ForumReaderState) -> Unit,
    private val limits: ForumReaderLimits = source.limits,
    private val nanoTime: () -> Long = System::nanoTime,
    initialReplies: Boolean? = null,
    private val prepareAdjacent: (suspend (ForumReaderController.AdjacentLanding) -> (() -> Unit))? = null,
) {
    @Volatile
    var state = ForumReaderState(lease, source.capabilities,
        repliesEnabled = source.capabilities.repliesMode && (!source.capabilities.ownerMode || initialReplies == true),
        showReplies = source.capabilities.repliesMode && (!source.capabilities.ownerMode || initialReplies != false))
        private set
    @Volatile
    private var generation = 0L
    private var displayGeneration = 0L
    @Volatile
    private var closed = false
    private var displayed: ReaderDocument? = null
    private var displayedLocator: ReaderLocator? = null
    private class ChapterView(val document: ReaderDocument, val presentation: List<ForumPostPresentation>,
        val replyIds: Set<String> = emptySet(), val hiddenReply: ReaderLocator? = null)
    private class Adoption(val span: VerifiedForumSpan, val locator: ReaderLocator, val view: ChapterView,
        val pages: List<ForumPageResult>)
    private var preparedAdoption: Adoption? = null
    // References to the bounded, already admitted inputs of this mount, independent of later LRU evictions.
    private var mountedPages: List<ForumPageResult> = emptyList()
    private var mountedBoundary: ForumStoryBoundary? = null
    private var postLocations: Map<String, Pair<ForumPageResult, Int>>? = null
    private var physicalReplies = state.repliesEnabled
    private var pendingTailResume: ReaderLocator? = null
    private var boundaryAttempted = false
    private val pages = LinkedHashMap<Int, ForumPageResult>(16, 0.75f, true)
    private val pageDigests = HashMap<Int, ForumPageDependency>()
    private var retainedBytes = 0L
    private val grantedLimits = source.limits
    private var adjacentPreload: AdjacentPreload? = null
    private var prefetchedSpan: Pair<VerifiedForumSpan, ForumReaderOperation>? = null
    private val prefetchedPages = HashMap<Int, ForumReaderOperation>()
    private var mountedOfflineOnly = false
    private class AdjacentRead(val origin: ForumReaderState, val ticket: ForumAdjacentTicket,
        val select: suspend (Boolean) -> Unit) {
        // Once resolved, a retry must not silently switch between a reply fragment and the story.
        var previousIsStory: Boolean? = null
    }
    private var startingAdjacent: AdjacentRead? = null
    private var failedAdjacent: AdjacentRead? = null

    /** Publication is synchronous and authority-fenced, but layout and decoding are cancellable. */
    class AdjacentLanding internal constructor(
        val document: ReaderDocument,
        val locator: ReaderLocator?,
        val showHeaders: Boolean,
        val presentation: List<ForumPostPresentation>,
        val replyIds: Set<String>,
        val offlineOnly: Boolean,
        val fence: ForumCacheWriteFence,
    ) {
        internal var preparingImage = false
            private set

        fun beginImage() { preparingImage = true }

        fun imageFailed(cause: ForumImageFailure): Nothing {
            val kind = if (cause == ForumImageFailure.OFFLINE_MISSING) ForumFailureKind.OFFLINE_MISSING else ForumFailureKind.TRANSIENT
            throw ForumRejected(ForumReaderFailure(kind, "landing-image", imageFailure = cause))
        }
    }
    private fun currentLease(): Boolean = source.isCurrent(lease) && source.capabilities == state.capabilities && source.limits == grantedLimits
    init {
        val signed = source.limits
        require(limits.candidateStarts <= signed.candidateStarts && limits.cataloguePages <= signed.cataloguePages &&
            limits.spanPages <= signed.spanPages && limits.posts <= signed.posts &&
            limits.normalizedBytes <= signed.normalizedBytes && limits.deadlineMillis <= signed.deadlineMillis)
    }

    private sealed interface AdjacentTarget {
        data class Physical(val page: Int) : AdjacentTarget
        data class Owner(val entryId: String, val catalogueFingerprint: String) : AdjacentTarget
    }

    private class AdjacentBody(val network: ForumReaderOperation, val pages: Map<Int, ForumPageResult>,
        val span: VerifiedForumSpan?)

    private inner class AdjacentPreload(val target: AdjacentTarget, val producer: Job?, val isCurrent: () -> Boolean) {
        val started = nanoTime()
        val documentGeneration = state.documentGeneration
        val boundary = state.storyBoundary
        val backgroundGeneration = generation
        var foregroundGeneration: Long? = null
        var consumer: Job? = null
        val result = CompletableDeferred<AdjacentBody>()

        fun current(): Boolean = adjacentPreload === this && producer?.isActive != false &&
            state.documentGeneration == documentGeneration && state.storyBoundary == boundary &&
            (target !is AdjacentTarget.Owner || state.acceptedCatalogue?.fingerprint == target.catalogueFingerprint) &&
            (foregroundGeneration?.let { it == generation && consumer?.isActive != false }
                ?: (backgroundGeneration == generation && !state.loading && isCurrent()))

        fun remainingMillis(): Long = limits.deadlineMillis - (nanoTime() - started) / 1_000_000
    }

    private inner class Operation(val generation: Long, val pageLimit: Int, var network: ForumReaderOperation?,
        val job: Job?, val started: Long, val preload: AdjacentPreload? = null,
        val handoff: AdjacentPreload? = null, val offlineOnly: Boolean = false,
        val tailTarget: Boolean = false, val refreshData: Boolean = false) {
        val stagedPages = if (preload != null) LinkedHashMap<Int, ForumPageResult>() else null
        val spanPages = ArrayList<ForumPageResult>()
        var reverseBoundaryPage: ForumPageResult? = null
        var orderedDiscovery: VerifiedForumCatalogue? = null
        var reversePages: MutableMap<Int, ForumPageResult>? = null
        var restoredEndSpan: VerifiedForumSpan? = null
        var adjacentBody: AdjacentBody? = null
        val mountedDocumentGeneration = state.documentGeneration
        var adjacent: AdjacentRead? = null
        var landing: AdjacentLanding? = null
        var bytes = 0L
        var posts = 0L
        val distinctPages = HashSet<Int>()
        val refreshedPages = HashSet<Int>()
        var boundaryRefreshed = false
        fun cacheFence(acquisition: ForumReaderOperation? = network): ForumCacheWriteFence {
            val current = {
                !closed && generation == this@ForumReaderController.generation && currentLease() &&
                    job?.isActive != false && state.documentGeneration == mountedDocumentGeneration && !expired()
            }
            return ForumCacheWriteFence(lease, generation, mountedDocumentGeneration, networkAdmission = {
                checkLocal()
                val captured = network ?: reject(ForumFailureKind.OFFLINE_MISSING, "offline-resource-miss")
                captured.admitNetwork()
                checkLocal()
            }, commit = { action ->
                val publish: suspend () -> Unit = {
                    if (!current()) throw CancellationException("Forum cache operation retired")
                    action()
                }
                network?.commit(publish) ?: publish()
            }, acquisition = acquisition, isCurrent = current)
        }
        suspend fun commit(action: () -> Unit) {
            val authority = network
            val publish: suspend () -> Unit = {
                if (authority == null) { checkLocal(); action() }
                else authority.publish { checkLocal(); action() }
            }
            authority?.commit(publish) ?: publish()
        }
        suspend fun remainingMillis(): Long {
            check()
            val remaining = limits.deadlineMillis - (nanoTime() - started) / 1_000_000
            if (remaining <= 0) reject(ForumFailureKind.CAPPED, "deadline")
            return remaining
        }
        fun expired(): Boolean = (nanoTime() - started) / 1_000_000 >= limits.deadlineMillis
        private fun checkLocal() {
            job?.ensureActive()
            if (closed || !currentLease() || !(preload?.current() ?: (generation == this@ForumReaderController.generation))) {
                throw RetiredForumOperation()
            }
            if (expired()) reject(ForumFailureKind.CAPPED, "deadline")
        }
        suspend fun check() {
            checkLocal()
            network?.admit()
            checkLocal()
        }
        suspend fun charge(page: ForumPageResult) {
            check()
            bytes += page.normalizedBytes
            posts += page.document.blocks.size
            distinctPages += page.physicalPage
            if (bytes > limits.normalizedBytes || posts > limits.posts || distinctPages.size > pageLimit) {
                reject(ForumFailureKind.CAPPED, "operation-budget")
            }
        }
    }

    private fun publish(next: ForumReaderState) {
        val samePost = state.locationPrecision == LocatorPrecision.EXACT && next.locationPrecision == LocatorPrecision.EXACT &&
            state.documentGeneration == next.documentGeneration && state.locator?.blockId == next.locator?.blockId &&
            state.acceptedCatalogue === next.acceptedCatalogue && state.catalogueEnabled == next.catalogueEnabled &&
            state.storyBoundary == next.storyBoundary && !state.loading && postLocations != null
        val canAdopt = !closed && !next.retired && !next.loading && next.hiddenReply == null && currentLease() &&
            (if (samePost) state.adoptionAvailable else adoptionTarget(next) != null)
        state = next.copy(adoptionAvailable = canAdopt)
        onState(state)
    }
    private suspend fun begin(pageLimit: Int, offlineOnly: Boolean = mountedOfflineOnly,
        captured: ForumReaderOperation? = null, tailTarget: Boolean = false, refresh: Boolean = false,
        target: AdjacentTarget? = null): Operation {
        check(!closed)
        val context = currentCoroutineContext()
        context.ensureActive()
        val job = context[Job]
        val handoff = adjacentPreload?.takeIf {
            it.target == target && !offlineOnly && !refresh && !mountedOfflineOnly && currentLease() &&
                it.foregroundGeneration == null && it.remainingMillis() > 0 && it.current()
        }
        val selection = ++generation
        if (handoff == null) retirePrefetch() else {
            handoff.consumer = job
            handoff.foregroundGeneration = selection
        }
        preparedAdoption = null
        val operation = Operation(selection, pageLimit, captured, job, started = handoff?.started ?: nanoTime(),
            handoff = handoff, offlineOnly = offlineOnly, tailTarget = tailTarget, refreshData = refresh && !offlineOnly)
        // Each exact selector immediately enters begin, before its first suspension.
        operation.adjacent = startingAdjacent
        startingAdjacent = null
        failedAdjacent = null
        publish(state.copy(generation = selection, loading = true, failure = null, adoptionOffer = null, adjacentTicket = null))
        return operation
    }

    /** Cancels pending work without replacing physical content, progress or accepted catalogue evidence. */
    fun cancel() {
        if (closed) return
        generation++
        failedAdjacent = null
        retirePrefetch()
        preparedAdoption = null
        val catalogue = if (state.catalogue is ForumCatalogueState.Building) {
            state.acceptedCatalogue?.let { ForumCatalogueState.Complete(it, true) } ?: ForumCatalogueState.Disabled
        } else state.catalogue
        publish(state.copy(generation = generation, loading = false, adoptionOffer = null, catalogue = catalogue,
            adjacentTicket = if (state.failure != null) null else state.adjacentTicket))
    }
    fun close() {
        if (closed) return
        cancel()
        closed = true
        pages.clear(); pageDigests.clear(); retainedBytes = 0; displayed = null; displayedLocator = null
        mountedPages = emptyList(); postLocations = null
        prefetchedPages.clear()
        prefetchedSpan = null
        publish(state.copy(retired = true, controlsVisible = false, acceptedCatalogue = null,
            cachedOwnerEntries = emptySet(), catalogue = ForumCatalogueState.Disabled, adoptionOffer = null,
            storyBoundary = null, storyEnded = false))
    }

    // A private replacement store stages network evidence across loadInitial and cachePhysical.
    private var downloadAuthority: ForumReaderOperation? = null
    private var refreshDownload = false

    /** Consumes the exact initial SDK response without issuing a second page-1 request. */
    suspend fun loadInitial(page: ForumPageResult, captured: ForumReaderOperation, allowUnresolvedRoot: Boolean = false,
        refresh: Boolean = false) {
        val operation = begin(limits.spanPages, offlineOnly = false, captured = captured, refresh = refresh)
        execute(operation) { loadInitial(operation, page, allowUnresolvedRoot, offlineOnly = false) }
        if (store is ForumPhysicalReplacement && state.failure == null) {
            downloadAuthority = captured
            refreshDownload = refresh
        }
    }

    private suspend fun loadInitial(operation: Operation, page: ForumPageResult, allowUnresolvedRoot: Boolean, offlineOnly: Boolean) {
        operation.charge(page)
        admit(page, ForumPageTarget.PhysicalPage(1))
        if (!offlineOnly) { store.writePage(lease, page, operation.cacheFence()); operation.check() }
        retainPage(page, dependency(page))
        val route = page.navigation.canonical(1) ?: reject(ForumFailureKind.STRUCTURAL, "missing-initial-route")
        operation.commit { publish(state.copy(navigation = page.navigation)) }
        val boundaryFailure = try {
            ensureBoundary(operation, offlineOnly)
            null
        } catch (failure: ForumEvidenceException) {
            operation.check()
            if (!allowUnresolvedRoot || failure.kind != org.tsuyomi.shared.sourcecontract.ForumEvidenceFailureKind.INCOMPLETE) throw failure
            ForumReaderFailure(ForumFailureKind.INCOMPLETE, "story-boundary-unresolved")
        } catch (failure: ForumRejected) {
            operation.check()
            if (!allowUnresolvedRoot || !offlineOnly || failure.failure.kind != ForumFailureKind.OFFLINE_MISSING) throw failure
            failure.failure
        }
        if (boundaryFailure != null) {
            // A failed replacement must not downgrade a previously boundary-admitted document.
            if (state.document != null && !state.rootOnly) throw ForumRejected(boundaryFailure)
            val root = page.document.blocks.firstOrNull() as? ReaderBlock.Post
            if (root == null || root.authorId != lease.ownerId || root.floor != 1 || !hasBody(root)) throw ForumRejected(boundaryFailure)
            val ids = HashSet<String>()
            collectBlockIds(root, ids)
            val document = page.document.copy(blocks = listOf(root),
                anchors = page.document.anchors.filterValues { it.blockId in ids }, kind = ReaderDocumentKind.THREAD_PAGE)
            operation.commit { publish(state.copy(boundaryFailure = boundaryFailure)) }
            mount(operation, document, null, ForumReadingUnit.Physical(1, route.entryId),
                page.navigation, ForumCoverEvidence.Unresolved, page.postPresentation, rootOnly = true)
            return
        }
        mount(operation, project(page, state.repliesEnabled), null, ForumReadingUnit.Physical(1, route.entryId),
            page.navigation, page.coverEvidence, page.postPresentation)
    }

    /** Direct entry selection never lets stale history redirect an alias to another page. */
    suspend fun loadPhysical(
        entryId: String? = null,
        physicalPage: Int = 1,
        resume: ReaderLocator? = null,
        offlineOnly: Boolean = false,
        landAtEnd: Boolean = false,
        refresh: Boolean = false,
    ) {
        val target = if (adjacentPreload == null || offlineOnly || refresh) null else {
            val page = if (entryId != null) state.navigation?.entry(entryId)?.takeIf { it.postId == null }?.physicalPage
                else physicalPage.takeIf { resume == null }
            page?.let { AdjacentTarget.Physical(it) }
        }
        val operation = begin(limits.spanPages, offlineOnly, refresh = refresh, target = target)
        execute(operation) {
            if (offlineOnly && state.document == null && entryId == null && physicalPage == 1 && resume == null && !landAtEnd) {
                val page = store.readPage(lease, 1)
                operation.check()
                if (page == null) reject(ForumFailureKind.OFFLINE_MISSING, "page-cache-miss")
                loadInitial(operation, page, allowUnresolvedRoot = true, offlineOnly = true)
                return@execute
            }
            ensureBoundary(operation, offlineOnly)
            val selected = entryId?.let { state.navigation?.entry(it) ?: reject(ForumFailureKind.STRUCTURAL, "unknown-route") }
            val selectedPostId = selected?.postId
            val degradedResume = selected == null && resume?.precision == LocatorPrecision.DEGRADED
            val resumePage = if (selected == null && resume?.document?.book == lease.book) {
                state.navigation?.catalogueEntries?.firstOrNull { it.contentId == resume.document.contentId }?.physicalPage
            } else null
            val resumePost = if (selected == null && resume != null && !degradedResume) {
                postForLocator(displayed, resume) ?: postForLocator(state.document, resume)
                    ?: pages.values.firstNotNullOfOrNull { postForLocator(it.document, resume) }
            } else null
            val resumePid = resume?.blockId?.takeIf { selected == null }
            val target = when {
                selectedPostId != null -> ForumPageTarget.Post(selectedPostId)
                selected != null -> ForumPageTarget.PhysicalPage(selected.physicalPage)
                resume != null && resume.document.book != lease.book -> reject(ForumFailureKind.STRUCTURAL, "resume-book-identity")
                resumePost != null && !(offlineOnly && resumePage != null) -> ForumPageTarget.Post(resumePost.postId)
                resume != null && resumePage != null -> ForumPageTarget.PhysicalPage(resumePage)
                // Only exact PID/body evidence can redirect a saved physical position across pages.
                resumePid != null && !degradedResume -> ForumPageTarget.Post(resumePid)
                resume != null -> reject(if (offlineOnly) ForumFailureKind.OFFLINE_MISSING else ForumFailureKind.INCOMPLETE, "resume-target-unresolved")
                else -> ForumPageTarget.PhysicalPage(physicalPage)
            }
            val knownPage = when (target) {
                is ForumPageTarget.PhysicalPage -> target.page
                is ForumPageTarget.Post -> selected?.physicalPage
            }
            if (state.storyBoundary?.let { knownPage != null && knownPage > it.physicalPage } == true) {
                if (degradedResume) reject(ForumFailureKind.INCOMPLETE, "resume-content-unavailable")
                val direct = selected ?: if (resume == null) state.navigation?.canonical(requireNotNull(knownPage)) else null
                loadTrailingReplies(pageNumber = direct?.physicalPage ?: knownPage, targetPid = direct?.postId,
                    offlineOnly = offlineOnly, landAtEnd = landAtEnd, resume = resume.takeIf { selected == null },
                    refresh = operation.refreshData, boundaryRefreshed = operation.boundaryRefreshed)
                return@execute
            }
            val page = fetch(operation, target, offlineOnly)
            if (selected != null && page.physicalPage != selected.physicalPage) reject(ForumFailureKind.STRUCTURAL, "direct-route-page")
            val boundary = state.storyBoundary
            if (selected != null && selectedPostId != null && boundary != null && page.physicalPage == boundary.physicalPage) {
                val endIndex = chronologicalIndex(page, boundary.endPid)
                if (endIndex < 0 || (page.chronologicalPosts[endIndex] as ReaderBlock.Post).authorId != lease.ownerId) {
                    reject(ForumFailureKind.STALE, "story-boundary-pid-missing")
                }
                if (chronologicalIndex(page, selectedPostId) > endIndex) {
                    loadTrailingReplies(pageNumber = page.physicalPage, targetPid = selectedPostId,
                        offlineOnly = offlineOnly, landAtEnd = landAtEnd,
                        refresh = operation.refreshData, boundaryRefreshed = operation.boundaryRefreshed)
                    return@execute
                }
            }
            val route = selected ?: page.navigation.canonical(page.physicalPage)
                ?: reject(ForumFailureKind.STRUCTURAL, "missing-route")
            val targetPid = selectedPostId ?: resumePid
            val resumeHidden = !state.showReplies && !landAtEnd && resumePid != null &&
                resume?.precision == LocatorPrecision.EXACT && state.capabilities.repliesMode &&
                resumePid in physicalReplyIds(page) && resume.document.namesSameDocumentAs(page.document.identity)
            val repliesEnabled = !resumeHidden && (physicalReplies ||
                targetPid != null && state.capabilities.repliesMode && targetPid in physicalReplyIds(page))
            val document = project(page, repliesEnabled)
            val hidden = if (resumeHidden) {
                val original = requireNotNull(resume)
                val full = project(page, true)
                restoreExact(full, original, "resume-content-unavailable").copy(capturedAt = original.capturedAt)
            } else null
            val routePostId = route.postId
            val candidate = when {
                hidden != null -> visiblePredecessor(document, page.document.blocks, hidden.blockId)
                landAtEnd -> locatorAtEnd(document)
                selected != null && routePostId != null -> locatorAtPost(document, routePostId)
                    ?: reject(ForumFailureKind.INCOMPLETE, "target-post-hidden-in-mode")
                resume != null && selected == null -> when {
                    degradedResume -> restoreDegraded(document, resume, "resume-content-unavailable")
                    document.blocks.none { it.semanticBlockId() == resume.blockId } ->
                        reject(ForumFailureKind.INCOMPLETE, "resume-post-hidden-in-mode")
                    displayed != null && resume.document == displayed?.identity ->
                        mapExact(displayed, resume, document) ?: reject(ForumFailureKind.INCOMPLETE, "resume-content-transform")
                    else -> restoreExact(document, resume, "resume-content-unavailable")
                }
                else -> null
            }
            mount(operation, document, candidate, ForumReadingUnit.Physical(page.physicalPage, route.entryId),
                page.navigation, page.coverEvidence, page.postPresentation, repliesEnabled = repliesEnabled,
                resumedFrom = resume.takeIf { selected == null && !landAtEnd }, hiddenReply = hidden)
        }
    }

    /** For an explicitly evidenced post target, including targets whose physical page is not yet known. */
    suspend fun loadPost(pid: String, offlineOnly: Boolean = false) {
        // An in-chapter reference is a position change, not a physical-mode selection.
        val chapter = state.unit as? ForumReadingUnit.OwnerChapter
        val mounted = state.document
        if (chapter != null && mounted != null && mounted.blocks.any { (it as ReaderBlock.Post).postId == pid }) {
            val local = begin(limits.spanPages, offlineOnly = true)
            execute(local) {
                local.spanPages.addAll(mountedPages)
                mount(local, mounted, locatorAtPost(mounted, pid), chapter, state.navigation, state.cover,
                    state.postPresentation, replyIds = state.replyPostIds, offlineMount = offlineOnly || mountedOfflineOnly)
            }
            return
        }
        val operation = begin(limits.spanPages, offlineOnly)
        execute(operation) {
            ensureBoundary(operation, offlineOnly)
            val boundary = state.storyBoundary
            val knownPage = indexedPosts()[pid]?.first?.physicalPage
                ?: state.acceptedCatalogue?.byStart?.get(pid)?.physicalPage
                ?: state.navigation?.catalogueEntries?.firstOrNull { it.postId == pid }?.physicalPage
                ?: store.readPostPage(lease, pid)
            operation.check()
            val targetPage = knownPage ?: if (!offlineOnly && boundary != null)
                source.resolvePostPage(pid, operation.remainingMillis(), requireNotNull(operation.network)) else null
            operation.check()
            if (boundary != null && targetPage != null && targetPage > boundary.physicalPage) {
                loadTrailingReplies(targetPage, targetPid = pid, offlineOnly = offlineOnly)
                return@execute
            }
            val page = fetch(operation, targetPage?.let { ForumPageTarget.PhysicalPage(it) } ?: ForumPageTarget.Post(pid), offlineOnly)
            admit(page, ForumPageTarget.Post(pid))
            if (boundary != null && page.physicalPage == boundary.physicalPage) {
                val end = chronologicalIndex(page, boundary.endPid)
                if (end < 0 || (page.chronologicalPosts[end] as ReaderBlock.Post).authorId != lease.ownerId) reject(ForumFailureKind.STALE, "story-boundary-pid-missing")
                if (chronologicalIndex(page, pid) > end) {
                    loadTrailingReplies(page.physicalPage, targetPid = pid, offlineOnly = offlineOnly)
                    return@execute
                }
            }
            val repliesEnabled = physicalReplies || state.capabilities.repliesMode && pid in physicalReplyIds(page)
            val document = project(page, repliesEnabled)
            val locator = locatorAtPost(document, pid) ?: reject(ForumFailureKind.INCOMPLETE, "target-post-hidden-in-mode")
            val route = page.navigation.canonical(page.physicalPage) ?: reject(ForumFailureKind.STRUCTURAL, "missing-route")
            mount(operation, document, locator, ForumReadingUnit.Physical(page.physicalPage, route.entryId),
                page.navigation, page.coverEvidence, page.postPresentation, repliesEnabled = repliesEnabled)
        }
    }

    /** One immediate story unit, memory-only: no publication, verification recovery or durable writes.
     * The route supplies its cancellation fence so even a non-cooperative source cannot commit late.
     */
    suspend fun prefetchAdjacent(offlineOnly: Boolean = false, isCurrent: () -> Boolean = { true }) {
        if (offlineOnly || mountedOfflineOnly || closed || state.loading || state.failure != null || state.document == null ||
            state.storyEnded || adjacentPreload != null || !currentLease() || !isCurrent()) return
        // A background request must never discover/verify the story boundary itself.
        val boundary = state.storyBoundary ?: return
        val physical = state.unit as? ForumReadingUnit.Physical
        val owner = state.unit as? ForumReadingUnit.OwnerChapter
        val route = physical?.let { state.navigation?.adjacent(it.selectedEntryId, true) }
        val catalogue = state.acceptedCatalogue
        val targetOwner = if (owner != null && catalogue != null) {
            val nextPid = catalogue.entries.firstOrNull { it.candidate.entryId == owner.entryId }?.candidate?.nextStartPid
            nextPid?.let { catalogue.byStart[it] }?.let { knownEntry(it) }
        } else null
        if (physical != null) {
            if (route == null || route.physicalPage > boundary.physicalPage || pages.containsKey(route.physicalPage)) return
        } else if (targetOwner?.physicalPage == null || targetOwner.physicalPage > boundary.physicalPage ||
            prefetchedSpan?.first?.entryId == targetOwner.candidate.entryId) return
        val target = if (physical != null) AdjacentTarget.Physical(requireNotNull(route).physicalPage)
            else AdjacentTarget.Owner(requireNotNull(targetOwner).candidate.entryId, requireNotNull(catalogue).fingerprint)
        val preload = AdjacentPreload(target, currentCoroutineContext()[Job], isCurrent)
        adjacentPreload = preload
        var body: AdjacentBody? = null
        var failure: Exception? = null
        try {
            val network = source.captureOperation()
            val operation = Operation(preload.backgroundGeneration, if (physical != null) 1 else limits.spanPages,
                network, preload.producer, started = preload.started, preload = preload)
            val span = when (target) {
                is AdjacentTarget.Physical -> {
                    fetch(operation, ForumPageTarget.PhysicalPage(target.page), offlineOnly = false)
                    null
                }
                is AdjacentTarget.Owner -> resolveSpan(operation, requireNotNull(catalogue), target.entryId, offlineOnly = false)
            }
            operation.check()
            val acquired = requireNotNull(operation.stagedPages)
            if (preload.foregroundGeneration != null) body = AdjacentBody(network, acquired, span)
            else {
                for (page in acquired.values) {
                    if (pages[page.physicalPage] === page) continue
                    retainPage(page, dependency(page))
                    if (pages.containsKey(page.physicalPage)) prefetchedPages[page.physicalPage] = network
                }
                prefetchedSpan = span?.let { it to network }
            }
        } catch (error: Exception) {
            failure = error
            when (error) {
                is SourceException, is ForumEvidenceException, is ForumRejected, is IllegalArgumentException, is java.io.IOException -> Unit
                else -> throw error
            }
        } finally {
            if (adjacentPreload === preload) {
                adjacentPreload = null
                if (preload.foregroundGeneration != null) {
                    // Acquisition belongs to the selection now, including any failure under its original authority.
                    when {
                        failure != null -> preload.result.completeExceptionally(failure)
                        body != null -> preload.result.complete(body)
                        else -> preload.result.cancel()
                    }
                }
            }
        }
    }

    /** Effect cleanup cancels speculative work, not a read already owned by the foreground. */
    fun cancelPrefetch() {
        if (adjacentPreload?.foregroundGeneration == null) retirePrefetch()
    }

    private fun retirePrefetch() {
        val preload = adjacentPreload ?: return
        adjacentPreload = null
        preload.producer?.cancel()
        if (preload.foregroundGeneration != null) preload.result.cancel()
    }

    private suspend fun adjacent(forward: Boolean, landAtEnd: Boolean, offline: Boolean, label: String?, select: suspend (Boolean) -> Unit) {
        runAdjacent(AdjacentRead(state, ForumAdjacentTicket(forward, landAtEnd, label), select), offline)
    }

    private suspend fun runAdjacent(read: AdjacentRead, offline: Boolean) {
        startingAdjacent = read
        try { read.select(offline) } finally { if (startingAdjacent === read) startingAdjacent = null }
    }

    /** A failed adjacent read is not a refresh of the still-visible origin. */
    private fun AdjacentRead.matchesOrigin(): Boolean = state.document === origin.document &&
        state.documentGeneration == origin.documentGeneration && state.unit === origin.unit &&
        state.navigation === origin.navigation && state.storyBoundary == origin.storyBoundary &&
        state.acceptedCatalogue === origin.acceptedCatalogue && state.catalogueEnabled == origin.catalogueEnabled &&
        state.showReplies == origin.showReplies

    suspend fun retryAdjacent(offlineOnly: Boolean): Boolean {
        val read = failedAdjacent ?: return false
        if (closed || !currentLease() || state.adjacentTicket !== read.ticket || !read.matchesOrigin()) {
            failedAdjacent = null
            if (!closed) publish(state.copy(loading = false, adjacentTicket = null,
                failure = ForumReaderFailure(ForumFailureKind.STALE, "adjacent-origin-retired")))
            return true
        }
        runAdjacent(read, offlineOnly)
        return true
    }

    private suspend fun enterAdjacentTail(offlineOnly: Boolean) {
        val resume = pendingTailResume
        adjacent(true, false, offlineOnly, TrailingRepliesTitle) { loadTrailingReplies(offlineOnly = it, resume = resume) }
    }

    suspend fun navigatePhysical(forward: Boolean, offlineOnly: Boolean = false, landAtEnd: Boolean = false) {
        val unit = state.unit as? ForumReadingUnit.Physical ?: return
        if (forward && state.storyEnded) { enterAdjacentTail(offlineOnly); return }
        val route = state.navigation?.adjacent(unit.selectedEntryId, forward) ?: return
        adjacent(forward, landAtEnd, offlineOnly, route.label) { navigatePhysicalRoute(route, forward, it, landAtEnd) }
    }

    private suspend fun navigatePhysicalRoute(route: ForumNavigationEntry, forward: Boolean, offlineOnly: Boolean, landAtEnd: Boolean) {
        val target = if (adjacentPreload != null && forward && !offlineOnly) AdjacentTarget.Physical(route.physicalPage) else null
        val operation = begin(limits.spanPages, offlineOnly, target = target)
        execute(operation) {
            var nextRoute = route
            while (true) {
                operation.adjacent?.ticket?.targetLabel = nextRoute.label
                operation.check()
                if (state.storyBoundary?.let { nextRoute.physicalPage > it.physicalPage } == true) {
                    val tailRoute = nextRoute
                    adjacent(forward, landAtEnd, offlineOnly, tailRoute.label) { offline ->
                        loadTrailingReplies(tailRoute.physicalPage, targetPid = tailRoute.postId, offlineOnly = offline, landAtEnd = landAtEnd)
                    }
                    return@execute
                }
                if (operation.distinctPages.size >= operation.pageLimit) reject(ForumFailureKind.CAPPED, "operation-budget")
                val page = fetch(operation, ForumPageTarget.PhysicalPage(nextRoute.physicalPage), offlineOnly)
                val document = projectReadable(page, state.repliesEnabled)
                if (document == null) {
                    val boundary = state.storyBoundary
                    if (state.repliesEnabled || boundary == null || page.physicalPage >= boundary.physicalPage)
                        reject(ForumFailureKind.INCOMPLETE, "owner-body-empty")
                    nextRoute = (if (forward) page.nextPhysicalPage?.let { page.navigation.canonical(it) }
                        else page.navigation.adjacent(nextRoute.entryId, false))
                        ?: reject(ForumFailureKind.INCOMPLETE, "owner-body-empty")
                    if (nextRoute.physicalPage > boundary.physicalPage)
                        reject(ForumFailureKind.INCOMPLETE, "outside-story-target")
                    continue
                }
                val locator = if (landAtEnd) locatorAtEnd(document) else null
                mount(operation, document, locator, ForumReadingUnit.Physical(page.physicalPage, nextRoute.entryId), page.navigation, page.coverEvidence, page.postPresentation)
                return@execute
            }
        }
    }

    /** Opaque fragments are resolved only against the actual admitted target document, never treated as guessed PIDs. */
    suspend fun navigateInternal(contentId: String, fragment: String?, offlineOnly: Boolean = false) {
        val operation = begin(limits.spanPages, offlineOnly)
        execute(operation) {
            val catalogue = state.acceptedCatalogue
            val owner = catalogue?.entries?.singleOrNull { ownerContentId(it.candidate.entryId) == contentId }
                ?.takeIf { state.unit is ForumReadingUnit.OwnerChapter && state.catalogueEnabled }
            val document: ReaderDocument
            val unit: ForumReadingUnit
            val presentation: List<ForumPostPresentation>
            val navigation: ForumThreadNavigation?
            val cover: ForumCoverEvidence
            val initialPid: String?
            var replyIds: Set<String>? = null
            if (owner != null) {
                val span = resolveSpan(operation, requireNotNull(catalogue), owner.candidate.entryId, offlineOnly)
                val view = chapterView(span, operation.spanPages, state.showReplies)
                document = view.document
                replyIds = view.replyIds
                unit = ForumReadingUnit.OwnerChapter(owner.candidate.entryId, span)
                presentation = view.presentation
                navigation = state.navigation
                cover = state.cover
                initialPid = span.startPid
            } else {
                val admitted = state.navigation ?: reject(ForumFailureKind.INCOMPLETE, "navigation-unavailable")
                val route = admitted.entry(contentId) ?: admitted.catalogueEntries.firstOrNull { it.contentId == contentId }
                    ?.let { admitted.canonical(it.physicalPage) }
                    ?: reject(ForumFailureKind.INCOMPLETE, "internal-route-unavailable")
                val target = route.postId?.let { ForumPageTarget.Post(it) } ?: ForumPageTarget.PhysicalPage(route.physicalPage)
                val page = fetch(operation, target, offlineOnly)
                if (page.physicalPage != route.physicalPage) reject(ForumFailureKind.STRUCTURAL, "internal-route-page")
                document = project(page, physicalReplies)
                unit = ForumReadingUnit.Physical(page.physicalPage, route.entryId)
                presentation = page.postPresentation
                navigation = page.navigation
                cover = page.coverEvidence
                initialPid = route.postId
            }
            val locator = if (fragment != null) {
                val target = document.targetForAnchor(fragment) ?: reject(ForumFailureKind.INCOMPLETE, "internal-anchor-unavailable")
                val index = document.blocks.indexOfFirst { it.blockId == target.blockId }
                if (index < 0) reject(ForumFailureKind.STRUCTURAL, "internal-anchor-root")
                val resolved = ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(index, target.codePointOffset)
                if (resolved.precision != LocatorPrecision.EXACT) reject(ForumFailureKind.INCOMPLETE, "internal-anchor-inexact")
                resolved.locator
            } else initialPid?.let { locatorAtPost(document, it) ?: reject(ForumFailureKind.INCOMPLETE, "internal-post-hidden") }
            mount(operation, document, locator, unit, navigation, cover, presentation, replyIds = replyIds)
        }
    }

    /** Explicit rebuild refreshes discovery only; chapter bodies remain demanded reads. */
    suspend fun buildCatalogue(offlineOnly: Boolean = false) {
        val operation = begin(limits.cataloguePages, offlineOnly)
        publish(state.copy(catalogueEnabled = true, catalogue = ForumCatalogueState.Building(0, 0)))
        execute(operation, catalogueBuild = true) {
            if (!state.capabilities.ownerCatalogue) reject(ForumFailureKind.STRUCTURAL, "catalogue-not-granted")
            val first = fetch(operation, ForumPageTarget.PhysicalPage(1), offlineOnly, refresh = true, requireBoundary = false)
            admitCatalogue(operation, first)
        }
    }

    /** Entry discovery consumes the already admitted response, never another page or target GET. */
    suspend fun discoverInitialCatalogue(offlineOnly: Boolean = false) {
        val operation = begin(1, offlineOnly)
        publish(state.copy(catalogueEnabled = true, catalogue = ForumCatalogueState.Building(0, 0)))
        execute(operation, catalogueBuild = true) {
            val first = pages[1] ?: reject(ForumFailureKind.OFFLINE_MISSING, "discovery-cache-miss")
            operation.charge(first)
            admitCatalogue(operation, first)
        }
    }

    /** Only a new, intent-free entry may choose an actual chapter without mounted adoption. */
    suspend fun preferInitialCatalogue(offlineOnly: Boolean = false) {
        if (!state.capabilities.ownerCatalogue || state.document == null || displayed != null ||
            state.unit !is ForumReadingUnit.Physical) return
        var expectedGeneration = generation + 1
        discoverInitialCatalogue(offlineOnly)
        if (closed || generation != expectedGeneration || !currentLease()) return
        if (state.catalogue is ForumCatalogueState.NoDirectory && state.showReplies && !state.repliesEnabled && !state.rootOnly) {
            setRepliesEnabled(true, offlineOnly)
            return
        }
        if (state.failure == null && !state.rootOnly && displayed == null) {
            state.acceptedCatalogue?.let { catalogue ->
                expectedGeneration = generation + 1
                selectOwner(catalogue.chronologicalEntries.first().candidate.entryId, offlineOnly)
            }
        }
        if (closed || generation != expectedGeneration || !currentLease()) return
        // Discovery/one selected target cannot veto the independently admitted physical page.
        // Keep the typed catalogue outcome visible; cancellation/retirement is never a fallback.
        val failure = state.failure ?: return
        if (!closed && currentLease() && failure.kind != ForumFailureKind.STALE && state.unit is ForumReadingUnit.Physical &&
            failure.sourceFailure?.code != SourceErrorCode.SESSION_REQUIRED &&
            failure.sourceFailure?.code != SourceErrorCode.VERIFICATION_REQUIRED) {
            publish(state.copy(failure = null, catalogue = ForumCatalogueState.Failed(failure, state.acceptedCatalogue)))
        }
    }

    private suspend fun admitCatalogue(operation: Operation, first: ForumPageResult, recheck: VerifiedForumCatalogue? = null) {
        if (!state.capabilities.ownerCatalogue) reject(ForumFailureKind.STRUCTURAL, "catalogue-not-granted")
        if (!first.candidatesComplete) reject(ForumFailureKind.INCOMPLETE, "candidate-discovery")
        verifyCatalogueProvenance(first)
        val candidates = first.candidates.sortedBy { it.displayOrder }
        if (candidates.isEmpty()) {
            operation.commit {
                publish(state.copy(loading = false, catalogue = ForumCatalogueState.NoDirectory, acceptedCatalogue = null, cachedOwnerEntries = emptySet()))
            }
            return
        }
        if (!first.catalogueBoundariesAvailable) reject(ForumFailureKind.UPGRADE_REQUIRED, "catalogue-upgrade-required")
        if (candidates.size > limits.candidateStarts) reject(ForumFailureKind.CAPPED, "candidate-budget")
        val entries = candidates.map { VerifiedForumEntry(it) }
        val dependencies = listOf(dependency(first))
        val fingerprint = catalogueFingerprint(entries, dependencies)
        // Rechecking an evicted discovery page is part of the current span read, not a new
        // directory selection. Leave the mounted identity and in-flight loading state intact.
        if (recheck != null && state.acceptedCatalogue === recheck && recheck.lease == lease &&
            recheck.fingerprint == fingerprint && recheck.dependencies == dependencies && recheck.entries == entries) {
            operation.check()
            return
        }
        if (operation.adjacent != null) reject(ForumFailureKind.STALE, "adjacent-catalogue-changed")
        val catalogue = VerifiedForumCatalogue(lease, fingerprint, Instant.now(), entries, dependencies)
        verifyCatalogueShape(catalogue)
        operation.check()
        if (!operation.offlineOnly) { store.writeCatalogue(lease, catalogue, operation.cacheFence()); operation.check() }
        operation.commit {
            publish(state.copy(loading = false, catalogue = ForumCatalogueState.Complete(catalogue), acceptedCatalogue = catalogue,
                cachedOwnerEntries = state.cachedOwnerEntries.takeIf { state.acceptedCatalogue?.fingerprint == catalogue.fingerprint }.orEmpty()))
        }
    }

    suspend fun setCatalogueEnabled(enabled: Boolean, offlineOnly: Boolean = false) {
        if (!enabled) {
            if (state.unit is ForumReadingUnit.OwnerChapter) {
                val unit = state.unit as ForumReadingUnit.OwnerChapter
                val origin = displayedLocator ?: state.locator ?: state.document?.let { locatorAtPost(it, unit.span.startPid) }
                if (origin != null) loadPhysical(resume = origin, offlineOnly = offlineOnly)
                if (state.failure != null || state.unit !is ForumReadingUnit.Physical) return
            } else cancel()
            publish(state.copy(catalogueEnabled = false, catalogue = ForumCatalogueState.Disabled))
            return
        }
        val accepted = state.acceptedCatalogue
        if (accepted != null) {
            if (!currentLease()) { cancel(); return }
            publish(state.copy(catalogueEnabled = true, catalogue = ForumCatalogueState.Complete(accepted, retainedAfterFailure = state.failure != null)))
        } else buildCatalogue(offlineOnly)
    }

    /** Process/offline re-entry requires every complete normalized dependency; stored flags are not proof. */
    suspend fun restoreCatalogue() {
        val operation = begin(limits.cataloguePages, offlineOnly = true)
        execute(operation, catalogueBuild = true) {
            if (!state.capabilities.ownerCatalogue) reject(ForumFailureKind.STRUCTURAL, "catalogue-not-granted")
            val stored = store.readCatalogue(lease)
            operation.check()
            if (stored == null) reject(ForumFailureKind.OFFLINE_MISSING, "catalogue-cache-miss")
            verifyCatalogueShape(stored)
            for (expected in stored.dependencies) {
                val page = fetch(operation, ForumPageTarget.PhysicalPage(expected.physicalPage), true, requireBoundary = false)
                if (dependency(page) != expected) reject(ForumFailureKind.STALE, "catalogue-dependency")
            }
            val first = pages[1] ?: reject(ForumFailureKind.OFFLINE_MISSING, "discovery-cache-miss")
            verifyCatalogueProvenance(first)
            val discovered = first.candidates.sortedBy { it.displayOrder }
            val expected = stored.entries.map { it.candidate }
            val sameDiscovery = if (first.catalogueBoundariesAvailable) discovered == expected
                else stored.entries.all { it.physicalPage != null && it.postIndex != null && it.contentId != null } &&
                    discovered.map { it.copy(nextStartPid = null) } == expected.map { it.copy(nextStartPid = null) }
            if (!first.candidatesComplete || !sameDiscovery) {
                reject(ForumFailureKind.STALE, "catalogue-discovery-changed")
            }
            operation.commit {
                publish(state.copy(loading = false, acceptedCatalogue = stored, catalogueEnabled = true, catalogue = ForumCatalogueState.Complete(stored),
                    cachedOwnerEntries = state.cachedOwnerEntries.takeIf { state.acceptedCatalogue?.fingerprint == stored.fingerprint }.orEmpty()))
            }
        }
    }

    suspend fun selectOwner(entryId: String, offlineOnly: Boolean = false, resume: ReaderLocator? = null, landAtEnd: Boolean = false,
        refresh: Boolean = false) {
        val target = if (adjacentPreload != null && !offlineOnly && !refresh)
            state.acceptedCatalogue?.let { AdjacentTarget.Owner(entryId, it.fingerprint) } else null
        val operation = begin(limits.spanPages, offlineOnly, refresh = refresh, target = target)
        execute(operation) { mountOwner(operation, entryId, resume, landAtEnd) }
    }

    private suspend fun mountOwner(operation: Operation, entryId: String, resume: ReaderLocator?, landAtEnd: Boolean) {
        val catalogue = state.acceptedCatalogue ?: reject(ForumFailureKind.STRUCTURAL, "no-accepted-catalogue")
        val span = resolveSpan(operation, catalogue, entryId, operation.offlineOnly)
        if (operation.reverseBoundaryPage != null && state.storyBoundary?.endPid !in span.orderedOwnerPids)
            reject(ForumFailureKind.STALE, "previous-chapter-boundary-mismatch")
        val view = chapterView(span, operation.spanPages, state.showReplies, resume.takeUnless { landAtEnd })
        val document = view.document
        val locator = when {
            landAtEnd -> locatorAtEnd(document)
            view.hiddenReply != null -> locatorAtEnd(document)
            resume != null -> {
                if (!resume.document.namesSameDocumentAs(span.document.identity)) reject(ForumFailureKind.INCOMPLETE, "owner-resume-identity")
                val restored = if (resume.precision == LocatorPrecision.EXACT)
                    restoreExact(document, resume, "owner-resume-content-unavailable")
                else restoreDegraded(document, resume, "owner-resume-content-unavailable")
                restored.copy(capturedAt = resume.capturedAt)
            }
            else -> locatorAtPost(document, span.startPid)
        }
        mount(operation, document, locator, ForumReadingUnit.OwnerChapter(entryId, span), state.navigation, state.cover,
            view.presentation, resumedFrom = resume.takeUnless { landAtEnd }, replyIds = view.replyIds, hiddenReply = view.hiddenReply)
    }

    suspend fun navigateOwner(forward: Boolean, offlineOnly: Boolean = false, landAtEnd: Boolean = false) {
        val unit = state.unit as? ForumReadingUnit.OwnerChapter ?: return
        val entries = state.acceptedCatalogue?.chronologicalEntries ?: return
        val index = entries.indexOfFirst { it.candidate.entryId == unit.entryId }
        val target = entries.getOrNull(index + if (forward) 1 else -1) ?: run {
            if (forward && state.storyEnded) enterAdjacentTail(offlineOnly)
            return
        }
        val entryId = target.candidate.entryId
        adjacent(forward, landAtEnd, offlineOnly, target.candidate.label) { selectOwner(entryId, it, landAtEnd = landAtEnd) }
    }
    private fun isFinalCatalogueEntry(entryId: String): Boolean = state.acceptedCatalogue?.entries?.any {
        it.candidate.entryId == entryId && it.candidate.nextStartPid == null
    } == true

    private fun isStoryEnd(span: VerifiedForumSpan): Boolean {
        if (state.storyBoundary?.endPid in span.orderedOwnerPids) return true
        if (!isFinalCatalogueEntry(span.entryId) || span.document.kind != ReaderDocumentKind.CHAPTER) return false
        val chapterAuthorId = (span.document.blocks.firstOrNull() as? ReaderBlock.Post)?.authorId ?: return false
        if (chapterAuthorId == lease.ownerId) return false
        val terminal = span.dependencies.lastOrNull()?.physicalPage?.let(pages::get) ?: return false
        if (!terminal.pageComplete || terminal.nextPhysicalPage != null) return false
        // A terminal catalogue pointer proves no story end. The actual final page
        // must exhaust this contiguous chapter before any third-party discussion.
        var inSpan = terminal.physicalPage != span.dependencies.first().physicalPage
        for (block in terminal.chronologicalPosts) {
            val post = block as ReaderBlock.Post
            if (post.postId == span.startPid) inSpan = true
            if (inSpan && post.authorId != lease.ownerId && post.authorId != chapterAuthorId) return false
        }
        return inSpan
    }


    private suspend fun ensureBoundary(operation: Operation, offlineOnly: Boolean, allowMissing: Boolean = false) {
        if ((!operation.refreshData || operation.boundaryRefreshed) &&
            (state.storyBoundary != null || boundaryAttempted && !offlineOnly)) return
        operation.check()
        val stored = try {
            if (operation.refreshData) null else store.readBoundary(lease)
        } catch (_: java.io.IOException) {
            operation.check()
            if (offlineOnly) reject(ForumFailureKind.OFFLINE_MISSING, "story-boundary-cache-unreadable")
            null
        }
        operation.check()
        val boundary = stored ?: if (offlineOnly) null else
            source.resolveStoryBoundary(lease, operation.remainingMillis(), requireNotNull(operation.network)) { pid ->
                operation.check()
                val page = admittedForumBoundaryPage(lease, pages.values, pid)
                operation.check()
                page
            }
        operation.check()
        operation.boundaryRefreshed = true
        if (boundary == null) {
            if (offlineOnly) {
                if (allowMissing) return
                reject(ForumFailureKind.OFFLINE_MISSING, "story-boundary-cache-miss")
            }
            if (operation.refreshData && state.storyBoundary != null)
                reject(ForumFailureKind.INCOMPLETE, "story-boundary-unresolved")
            boundaryAttempted = true
            return
        }
        val navigation = state.navigation ?: pages[1]?.navigation
        if (boundary.lease != lease || navigation != null && navigation.canonical(boundary.physicalPage) == null) {
            reject(ForumFailureKind.STALE, "story-boundary-identity")
        }
        if (stored == null) { store.writeBoundary(lease, boundary, operation.cacheFence()); operation.check() }
        operation.commit { publish(state.copy(storyBoundary = boundary, boundaryFailure = null)) }
    }

    /** Explicit navigation enters the exact tail directly; restored metadata never starts a load by itself. */
    suspend fun selectTrailingReplies(offlineOnly: Boolean = false) {
        loadTrailingReplies(offlineOnly = offlineOnly, resume = pendingTailResume)
    }

    private suspend fun loadTrailingReplies(pageNumber: Int? = null, targetPid: String? = null, offlineOnly: Boolean = false,
        resume: ReaderLocator? = null, landAtEnd: Boolean = false, refresh: Boolean = false, boundaryRefreshed: Boolean = false,
        afterPage: Int? = null, previousFrom: ForumReadingUnit.TrailingReplies? = null) {
        if (closed || !currentLease() || !state.capabilities.repliesMode) return
        val operation = begin(limits.spanPages, offlineOnly, tailTarget = previousFrom == null, refresh = refresh)
        operation.boundaryRefreshed = boundaryRefreshed
        execute(operation) {
            if (operation.refreshData) ensureBoundary(operation, offlineOnly)
            val boundary = state.storyBoundary ?: reject(ForumFailureKind.INCOMPLETE, "story-boundary-unresolved")
            if (boundary.lease != lease) reject(ForumFailureKind.STALE, "tail-boundary-retired")
            if (previousFrom != null && previousFrom.boundary != boundary) reject(ForumFailureKind.STALE, "tail-boundary-changed")
            // Pin only the admitted discovery identity, not page one or an exemption for a missing dependency.
            if (previousFrom != null && lease.verifierVersion == 3 && pages[1]?.postOrder != null) {
                operation.orderedDiscovery = state.acceptedCatalogue?.takeIf { catalogue ->
                    catalogue.dependencies.any { it.physicalPage == 1 && it == pageDigests[1] }
                }
            }
            val resumeBlockId = resume?.blockId
            // The logical replies ID is shared by every tail page; percentage and revision alone select none.
            if (resume != null && resumeBlockId == null) reject(ForumFailureKind.INCOMPLETE, "tail-resume-post-missing")
            val target = when {
                pageNumber != null -> ForumPageTarget.PhysicalPage(pageNumber)
                afterPage != null -> {
                    // The page LRU is not a navigation authority. Recover a missing link through
                    // the same bounded, lease-checked read, never by guessing the next page.
                    val origin = fetch(operation, ForumPageTarget.PhysicalPage(afterPage), offlineOnly)
                    ForumPageTarget.PhysicalPage(origin.nextPhysicalPage ?: reject(ForumFailureKind.INCOMPLETE, "unknown-next-page"))
                }
                targetPid != null -> ForumPageTarget.Post(targetPid)
                resumeBlockId != null -> ForumPageTarget.Post(resumeBlockId)
                else -> ForumPageTarget.PhysicalPage(boundary.physicalPage)
            }
            var page = fetch(operation, target, offlineOnly, requirePostOrder = previousFrom != null && lease.verifierVersion == 3)
            if (page.physicalPage < boundary.physicalPage) reject(ForumFailureKind.STALE, "tail-resume-before-boundary")
            var blocks = page.document.blocks
            if (page.physicalPage == boundary.physicalPage) {
                val end = chronologicalIndex(page, boundary.endPid)
                if (end < 0 || (page.chronologicalPosts[end] as ReaderBlock.Post).authorId != lease.ownerId) reject(ForumFailureKind.STALE, "tail-boundary-changed")
                if (previousFrom != null) {
                    val read = requireNotNull(operation.adjacent)
                    val atStory = previousFrom.page == page.physicalPage || end == page.chronologicalPosts.lastIndex
                    if (read.previousIsStory != null && read.previousIsStory != atStory)
                        reject(ForumFailureKind.STALE, "previous-fragment-changed")
                    read.previousIsStory = atStory
                    if (atStory) {
                        mountPreviousStory(operation, page, read)
                        return@execute
                    }
                    read.ticket.targetLabel = TrailingRepliesTitle
                }
                blocks = listedInterval(page, end + 1, page.chronologicalPosts.size)
                if (blocks.isEmpty()) {
                    if (resume != null) reject(ForumFailureKind.INCOMPLETE, "tail-resume-post-missing")
                    val next = page.nextPhysicalPage ?: reject(ForumFailureKind.INCOMPLETE, "no-trailing-replies")
                    page = fetch(operation, ForumPageTarget.PhysicalPage(next), offlineOnly)
                    blocks = page.document.blocks
                }
            }
            val ids = HashSet<String>(); blocks.forEach { collectBlockIds(it, ids) }
            val document = page.document.copy(identity = page.document.identity.copy(contentId = forumRepliesContentId(lease.threadId)),
                title = TrailingRepliesTitle, blocks = blocks, anchors = page.document.anchors.filterValues { it.blockId in ids }, kind = ReaderDocumentKind.THREAD_PAGE)
            val locator = when {
                landAtEnd -> locatorAtEnd(document)
                resume != null && resume.precision == LocatorPrecision.DEGRADED ->
                    restoreDegraded(document, resume, "tail-resume-post-missing")
                resume != null -> {
                    // A previously physical exact locator may enter its now-gated tail page, but
                    // only if that same physical document and the saved PID/body/offset still agree.
                    if (!resume.document.namesSameDocumentAs(document.identity) &&
                        !resume.document.namesSameDocumentAs(page.document.identity)) {
                        reject(ForumFailureKind.INCOMPLETE, "tail-resume-post-missing")
                    }
                    restoreExact(document, resume, "tail-resume-post-missing")
                }
                targetPid != null -> locatorAtPost(document, targetPid)
                    ?: reject(ForumFailureKind.INCOMPLETE, "tail-target-post-missing")
                else -> null
            }
            mount(operation, document, locator, ForumReadingUnit.TrailingReplies(page.physicalPage, boundary), page.navigation,
                state.cover, page.postPresentation, repliesEnabled = true, resumedFrom = resume.takeUnless { landAtEnd }, physicalPage = page)
            pendingTailResume = null
        }
    }

    /** Prefer the terminal chapter. Only a cached, re-admitted unresolved span can bridge missing starts. */
    private suspend fun restoredPredecessor(operation: Operation, catalogue: VerifiedForumCatalogue,
        boundary: ForumStoryBoundary, page: ForumPageResult): VerifiedForumEntry {
        val terminal = catalogue.chronologicalEntries.last()
        if (catalogue.entries.size == 1) return terminal
        var before = catalogue.entries.size
        var failure: ForumRejected? = null
        while (before > 0) {
            val header = store.findStorySpan(catalogue, boundary.endPid, before)
            operation.check()
            if (header == null) break
            if (header.index !in 0 until before) reject(ForumFailureKind.STRUCTURAL, "span-index")
            before = header.index
            val entry = catalogue.chronologicalEntries[header.index]
            val candidate = entry.candidate
            try {
                verifyStoryDependencies(operation, header.dependencies, candidate, page)
                operation.check()
                val span = store.readSpan(lease, catalogue.fingerprint, candidate.entryId)
                operation.check()
                if (span == null) reject(ForumFailureKind.OFFLINE_MISSING, "span-cache-miss")
                val kind = if (entry == terminal) ReaderDocumentKind.CHAPTER else ReaderDocumentKind.THREAD_PAGE
                if (span.lease != lease || span.catalogueFingerprint != catalogue.fingerprint || span.entryId != candidate.entryId ||
                    span.startPid != candidate.startPid || span.endPidExclusive != null || span.document.kind != kind ||
                    span.orderedOwnerPids.firstOrNull() != candidate.startPid || span.orderedOwnerPids.lastOrNull() != boundary.endPid ||
                    span.dependencies != header.dependencies) reject(ForumFailureKind.STALE, "cached-span-dependencies")
                operation.restoredEndSpan = span
                return entry
            } catch (invalid: ForumRejected) {
                operation.check()
                if (invalid.failure.kind == ForumFailureKind.CAPPED || state.acceptedCatalogue !== catalogue) throw invalid
                if (failure == null) failure = invalid
            }
        }
        if (operation.offlineOnly && failure != null) throw failure
        return terminal
    }

    /** Check actual physical evidence, not key presence. Shared pages remain charged once through final resolution. */
    private suspend fun verifyStoryDependencies(operation: Operation, dependencies: List<ForumPageDependency>,
        candidate: ForumCatalogueCandidate, boundary: ForumPageResult) {
        val end = dependencies.indexOfFirst { it.physicalPage == boundary.physicalPage }
        val delimiter = end == dependencies.lastIndex - 1 && candidate.nextStartPid == null &&
            dependencies.lastOrNull()?.physicalPage == boundary.nextPhysicalPage
        if (end < 0 || end != dependencies.lastIndex && !delimiter || dependencies[end] != dependency(boundary))
            reject(ForumFailureKind.STALE, "cached-span-dependencies")
        if (dependencies.size > limits.spanPages) reject(ForumFailureKind.CAPPED, "span-page-budget")
        val checked = operation.reversePages ?: HashMap<Int, ForumPageResult>().also { operation.reversePages = it }
        for (index in end downTo 0) {
            val expected = dependencies[index]
            val number = expected.physicalPage
            if (number < 1 || index < end && number >= dependencies[index + 1].physicalPage)
                reject(ForumFailureKind.STALE, "cached-span-dependencies")
            val actual = if (index == end) boundary else checked[number] ?: fetch(operation,
                ForumPageTarget.PhysicalPage(number), offlineOnly = true, requireBoundary = false,
                requirePostOrder = lease.verifierVersion == 3, reverseProbe = true).also { checked[number] = it }
            if (dependency(actual) != expected || index < end && actual.nextPhysicalPage != dependencies[index + 1].physicalPage)
                reject(ForumFailureKind.STALE, "cached-span-dependencies")
            if (index == 0) {
                val start = chronologicalIndex(actual, candidate.startPid)
                if (start < 0 || !hasBody(actual.chronologicalPosts[start]) ||
                    end == 0 && start > chronologicalIndex(boundary, requireNotNull(state.storyBoundary).endPid))
                    reject(ForumFailureKind.STALE, "invalid-chapter-start")
            }
        }
        // A joint final chapter may also have a single exclusive delimiter. It is never a network probe.
        if (delimiter) {
            val expected = dependencies.last()
            val number = expected.physicalPage
            val actual = checked[number] ?: run {
                if (operation.distinctPages.size >= operation.pageLimit) reject(ForumFailureKind.CAPPED, "operation-budget")
                val stored = store.readPage(lease, number)
                operation.check()
                if (stored == null) reject(ForumFailureKind.OFFLINE_MISSING, "page-cache-miss")
                operation.charge(stored)
                admit(stored, ForumPageTarget.PhysicalPage(number))
                checked[number] = stored
                stored
            }
            if (dependency(actual) != expected) reject(ForumFailureKind.STALE, "cached-span-dependencies")
        }
    }

    /** The boundary read and its landing share one lease, deadline, budget and retry ticket. */
    private suspend fun mountPreviousStory(operation: Operation, page: ForumPageResult, read: AdjacentRead) {
        // An unreachable next-start can leave a readable THREAD_PAGE ending at the proved
        // story boundary. Re-resolve that chapter without promoting its missing delimiter.
        val catalogue = read.origin.acceptedCatalogue.takeIf { read.origin.catalogueEnabled }
        if (catalogue != null) {
            operation.reverseBoundaryPage = page
            val last = withTimeoutOrNull(operation.remainingMillis()) {
                restoredPredecessor(operation, catalogue, requireNotNull(read.origin.storyBoundary), page).candidate
            } ?: reject(ForumFailureKind.CAPPED, "deadline")
            operation.check()
            read.ticket.targetLabel = last.label
            mountOwner(operation, last.entryId, null, read.ticket.landAtEnd)
        } else {
            val route = page.navigation.canonical(page.physicalPage) ?: reject(ForumFailureKind.STRUCTURAL, "missing-route")
            read.ticket.targetLabel = route.label
            val document = project(page, physicalReplies)
            val locator = if (read.ticket.landAtEnd) locatorAtEnd(document) else null
            mount(operation, document, locator, ForumReadingUnit.Physical(page.physicalPage, route.entryId),
                page.navigation, page.coverEvidence, page.postPresentation, physicalPage = page)
        }
    }

    suspend fun navigateTrailingReplies(forward: Boolean, offlineOnly: Boolean = false, landAtEnd: Boolean = false) {
        val unit = state.unit as? ForumReadingUnit.TrailingReplies ?: return
        if (forward) {
            val next = pages[unit.page]?.nextPhysicalPage
            adjacent(true, false, offlineOnly, TrailingRepliesTitle) {
                loadTrailingReplies(next, offlineOnly = it, afterPage = unit.page)
            }
        } else {
            // From N+1 inspect the admitted boundary fragment before leaving replies. From
            // replies on N itself the same projection resolves the story on that page.
            val previous = maxOf(unit.page - 1, unit.boundary.physicalPage)
            val crossing = unit.takeIf { previous == it.boundary.physicalPage }
            adjacent(false, landAtEnd, offlineOnly, TrailingRepliesTitle.takeIf { crossing == null }) {
                loadTrailingReplies(previous, offlineOnly = it, landAtEnd = landAtEnd, previousFrom = crossing)
            }
        }
    }

    suspend fun resume(locator: ReaderLocator, offlineOnly: Boolean = false, refresh: Boolean = false) {
        if (locator.document.book != lease.book) return
        if (locator.document.contentId == forumRepliesContentId(lease.threadId)) {
            pendingTailResume = locator
            publish(state.copy(tailResumePending = true))
            loadTrailingReplies(offlineOnly = offlineOnly, resume = locator, refresh = refresh)
            return
        }
        val entry = state.acceptedCatalogue?.entries?.firstOrNull { ownerContentId(it.candidate.entryId) == locator.document.contentId }
        if (entry != null) selectOwner(entry.candidate.entryId, offlineOnly, locator, refresh = refresh)
        else loadPhysical(resume = locator, offlineOnly = offlineOnly, refresh = refresh)
    }

    /** A presentation change uses the exact captured evidence, never a fresh source or cache read. */
    suspend fun setRepliesEnabled(enabled: Boolean, offlineOnly: Boolean = mountedOfflineOnly) {
        val unit = state.unit ?: return
        if (enabled == state.showReplies && (unit !is ForumReadingUnit.Physical || enabled == state.repliesEnabled)) return
        val origin = displayed ?: state.document ?: return
        val locator = displayedLocator ?: state.locator
        val operation = begin(limits.spanPages, offlineOnly = true)
        execute(operation) {
            if (!state.capabilities.repliesMode || !state.capabilities.ownerMode) {
                reject(ForumFailureKind.STRUCTURAL, "content-mode-not-granted")
            }
            if (unit is ForumReadingUnit.TrailingReplies || state.rootOnly) {
                operation.commit {
                    physicalReplies = enabled
                    publish(state.copy(loading = false, showReplies = enabled,
                        repliesEnabled = unit is ForumReadingUnit.TrailingReplies || enabled))
                }
                return@execute
            }
            if (enabled && (mountedBoundary != state.storyBoundary || mountedPages.any { original ->
                    val retained = pages[original.physicalPage]
                    retained != null && retained !== original && dependency(retained) != dependency(original)
                })) reject(ForumFailureKind.STALE, "mode-evidence-changed")
            val physical = mountedPages.singleOrNull().takeIf { unit is ForumReadingUnit.Physical }
            val view = if (unit is ForumReadingUnit.OwnerChapter) {
                operation.spanPages.addAll(mountedPages)
                chapterView(unit.span, mountedPages, enabled)
            } else {
                val page = physical ?: reject(ForumFailureKind.INCOMPLETE, "mode-page-unavailable")
                ChapterView(project(page, enabled), page.postPresentation, if (enabled) physicalReplyIds(page) else emptySet())
            }
            val parked = state.hiddenReply
            val hidden = locator?.takeIf { !enabled && it.blockId in state.replyPostIds }
            val mapped = when {
                enabled && parked != null -> restoreExact(view.document, parked, "mode-location-unavailable")
                    .copy(capturedAt = parked.capturedAt)
                hidden != null -> {
                    if (mapExact(origin, hidden, origin) == null) reject(ForumFailureKind.INCOMPLETE, "mode-location-unavailable")
                    visiblePredecessor(view.document, origin.blocks, hidden.blockId)
                }
                locator != null -> mapExact(origin, locator, view.document)
                    ?: reject(ForumFailureKind.INCOMPLETE, "mode-location-unavailable")
                else -> null
            }
            mount(operation, view.document, mapped, unit, state.navigation, state.cover, view.presentation,
                repliesEnabled = enabled, showReplies = enabled, replyIds = view.replyIds, hiddenReply = hidden,
                offlineMount = offlineOnly || mountedOfflineOnly, physicalPage = physical)
        }
    }

    fun setOwnerHeaderVisible(visible: Boolean) {
        if (!closed && currentLease() && state.capabilities.ownerMode && visible != state.ownerHeaderVisible) {
            displayGeneration++
            preparedAdoption = null
            displayedLocator = null
            publish(state.copy(ownerHeaderVisible = visible, locationPrecision = LocatorPrecision.UNAVAILABLE, adoptionOffer = null))
        }
    }

    fun setControlsVisible(visible: Boolean) {
        if (!closed && (!visible || currentLease())) publish(state.copy(controlsVisible = visible))
    }

    /** Called from the real mounted surface, not a source-provided callback or guessed saved position. */
    fun observeDisplayed(document: ReaderDocument, locator: ReaderLocator, precision: LocatorPrecision) {
        if (closed || !currentLease() || document != state.document || locator.document != document.identity) return
        if (displayed != document || !samePosition(displayedLocator, locator) || state.locationPrecision != precision) {
            // The first laid-out body observation after hiding a card is only a viewport anchor.
            // A later exact move in that prose resumes normal progress ownership.
            val moved = displayedLocator != null && precision == LocatorPrecision.EXACT && !samePosition(displayedLocator, locator)
            displayGeneration++
            preparedAdoption = null
            displayed = document
            displayedLocator = locator.takeIf { precision == LocatorPrecision.EXACT }
            publish(state.copy(locator = locator, locationPrecision = precision, adoptionOffer = null,
                hiddenReply = state.hiddenReply.takeUnless { moved }))
        }
    }

    suspend fun offerAdoption() {
        if (state.repliesEnabled || state.unit !is ForumReadingUnit.Physical || !state.catalogueEnabled) return
        val origin = displayed ?: return
        val locator = displayedLocator ?: return
        val catalogue = state.acceptedCatalogue ?: return
        val target = adoptionTarget(state) ?: return
        val display = displayGeneration
        val documentGeneration = state.documentGeneration
        val operation = begin(limits.spanPages)
        execute(operation) {
            val entry = target
            val span = resolveSpan(operation, catalogue, entry.candidate.entryId, false)
            val view = chapterView(span, operation.spanPages, state.showReplies)
            val mapped = mapExact(origin, locator, view.document)
                ?: reject(ForumFailureKind.INCOMPLETE, "adoption-mapping-unavailable")
            operation.check()
            if (displayGeneration != display || state.documentGeneration != documentGeneration || displayed != origin) throw RetiredForumOperation()
            operation.commit {
                if (displayGeneration != display || state.documentGeneration != documentGeneration || displayed != origin) throw RetiredForumOperation()
                preparedAdoption = Adoption(span, mapped, view, operation.spanPages)
                publish(state.copy(loading = false, adoptionOffer = ForumAdoptionOffer(UUID.randomUUID().toString(), span.catalogueFingerprint,
                    documentGeneration, display, entry.candidate.entryId, span.document.title)))
            }
        }
    }

    private fun adoptionTarget(candidate: ForumReaderState): VerifiedForumEntry? {
        if (!candidate.catalogueEnabled || candidate.repliesEnabled || candidate.hiddenReply != null ||
            candidate.locationPrecision != LocatorPrecision.EXACT) return null
        val physical = candidate.unit as? ForumReadingUnit.Physical ?: return null
        val locator = displayedLocator ?: return null
        if (displayed != candidate.document) return null
        val catalogue = candidate.acceptedCatalogue ?: return null
        val evidence = pages[physical.page] ?: return null
        if (lease.verifierVersion == 3 && evidence.postOrder == null) return null
        val postIndex = chronologicalIndex(evidence, locator.blockId ?: return null)
        if (postIndex < 0) return null
        var target: VerifiedForumEntry? = null
        for (entry in catalogue.entries) {
            val resolved = knownEntry(entry) ?: continue
            val startPage = resolved.physicalPage ?: continue
            val startIndex = resolved.postIndex ?: continue
            if (compareLocation(startPage, startIndex, physical.page, postIndex) > 0) continue
            if (startPage == physical.page && startIndex == postIndex) return entry
            val next = entry.candidate.nextStartPid?.let(catalogue.byStart::get)
                ?.let { knownEntry(it, requireBody = false) }
            val inside = if (next != null) {
                val nextPage = next.physicalPage ?: continue
                val nextIndex = next.postIndex ?: continue
                compareLocation(startPage, startIndex, nextPage, nextIndex) < 0 &&
                    compareLocation(physical.page, postIndex, nextPage, nextIndex) < 0
            } else {
                val boundary = candidate.storyBoundary ?: continue
                val terminal = pages[boundary.physicalPage] ?: continue
                if (lease.verifierVersion == 3 && terminal.postOrder == null) continue
                val endIndex = chronologicalIndex(terminal, boundary.endPid)
                endIndex >= 0 && compareLocation(physical.page, postIndex, boundary.physicalPage, endIndex) <= 0
            }
            if (inside) { if (target != null) return null; target = entry }
        }
        return target
    }

    fun dismissFailure() {
        failedAdjacent = null
        if (!closed) publish(state.copy(failure = null, adjacentTicket = null))
    }
    fun dismissAdoption() { if (!closed) { preparedAdoption = null; publish(state.copy(adoptionOffer = null)) } }

    /** Atomic document/navigation/location swap. Failure or obsolete evidence leaves the origin untouched. */
    fun confirmAdoption(offer: ForumAdoptionOffer): Boolean {
        val prepared = preparedAdoption ?: return false
        if (closed || !currentLease() || state.repliesEnabled || state.adoptionOffer != offer ||
            offer.documentGeneration != state.documentGeneration || offer.displayGeneration != displayGeneration ||
            state.acceptedCatalogue?.fingerprint != offer.catalogueFingerprint) {
            preparedAdoption = null
            if (!closed) publish(state.copy(adoptionOffer = null, failure = ForumReaderFailure(ForumFailureKind.STALE, "adoption-retired")))
            return false
        }
        val span = prepared.span
        val view = prepared.view
        if (span.dependencies.any { expected -> pages[expected.physicalPage]?.let(::dependency) != expected }) return false
        generation++
        preparedAdoption = null
        displayed = null; displayedLocator = null
        mountedPages = prepared.pages
        mountedBoundary = state.storyBoundary
        publish(state.copy(generation = generation, documentGeneration = state.documentGeneration + 1,
            document = view.document, locator = prepared.locator, resumedFrom = null, locationPrecision = LocatorPrecision.UNAVAILABLE,
            replyPostIds = view.replyIds, hiddenReply = null,
            unit = ForumReadingUnit.OwnerChapter(offer.entryId, span),
            postPresentation = view.presentation,
            storyEnded = isStoryEnd(span),
            loading = false, failure = null, adoptionOffer = null))
        return true
    }

    /** Physical Detail rows use the same admitted page and story projection as mounted reading. */
    suspend fun cachePhysical(entryId: String): Boolean = physicalCache(state.navigation?.entry(entryId), download = true)
    suspend fun isPhysicalCached(entryId: String): Boolean = physicalCache(state.navigation?.entry(entryId), download = false)

    /** One lookup pass per immutable directory. A content row selects its unique canonical route
     * (or sole alias); a different alias cannot prove that row's target PID. */
    suspend fun cachedPhysicalContentIds(
        candidates: Collection<String>,
        cachedPages: Set<Int>,
        visible: () -> Set<String> = { emptySet() },
        onProgress: suspend (Set<String>) -> Unit = {},
        admit: () -> Unit,
    ): Set<String> {
        val navigation = state.navigation ?: return emptySet()
        if (cachedPages.isEmpty()) return emptySet()
        val routes = navigation.catalogueEntries.asSequence().filter { it.physicalPage in cachedPages }.groupBy { it.contentId }
        val result = linkedSetOf<String>()
        val candidateSet = candidates.toHashSet()
        val initialVisible = visible().filterTo(linkedSetOf()) { it in candidateSet && it in routes }
        var verified = false
        var visibleEmitted = false
        var lastEmittedSize = 0
        suspend fun verifyPrerequisitesOnce(): Boolean {
            // No writes in this pass. Verify the shared lease, boundary and page-one dependency once
            // before publishing any cached badge or scanning remaining offscreen chapters.
            val operation = begin(limits.spanPages, offlineOnly = true)
            var ok = false
            execute(operation) {
                verifyOfflinePrerequisites(operation)
                operation.commit { ok = true; publish(state.copy(loading = false)) }
            }
            admit()
            return ok
        }
        for (id in prioritizedChapterIds(candidates, visible)) {
            initialVisible.remove(id)
            val entries = routes[id]
            if (entries != null) {
                val selected = entries.singleOrNull() ?: entries.singleOrNull { it.selectionRole == ForumSelectionRole.CANONICAL }
                if (selected != null) {
                    admit()
                    if (physicalCache(selected, download = false, batch = true)) {
                        if (!verified) {
                            verified = verifyPrerequisitesOnce()
                            if (!verified) return emptySet()
                        }
                        result += id
                    }
                }
            }
            if (verified && result.size > lastEmittedSize &&
                ((initialVisible.isEmpty() && !visibleEmitted) || result.size - lastEmittedSize >= 8)) {
                visibleEmitted = true
                lastEmittedSize = result.size
                admit()
                onProgress(result.toSet())
            }
        }
        admit()
        if (result.isEmpty()) return emptySet()
        return if (verified) result else emptySet()
    }

    private suspend fun physicalCache(selection: ForumNavigationEntry?, download: Boolean, batch: Boolean = false): Boolean {
        val replacement = if (download) store as? ForumPhysicalReplacement else null
        val operation = begin(limits.spanPages, offlineOnly = !download, refresh = replacement != null && refreshDownload,
            captured = if (replacement == null) null else requireNotNull(downloadAuthority))
        if (operation.refreshData) {
            // The private store was just seeded from a fresh page one and boundary by loadInitial.
            operation.refreshedPages += 1
            operation.boundaryRefreshed = true
        }
        var complete = false
        execute(operation) {
            ensureBoundary(operation, offlineOnly = !download)
            val boundary = state.storyBoundary ?: reject(ForumFailureKind.INCOMPLETE, "story-boundary-unresolved")
            val route = selection ?: reject(ForumFailureKind.STRUCTURAL, "unknown-route")
            // A directory selection never carries the Reader session's tail confirmation.
            if (route.physicalPage > boundary.physicalPage) reject(ForumFailureKind.INCOMPLETE, "unconfirmed-tail-target")
            val target = route.postId?.let { ForumPageTarget.Post(it) } ?: ForumPageTarget.PhysicalPage(route.physicalPage)
            val page = fetch(operation, target, offlineOnly = !download)
            if (page.physicalPage != route.physicalPage) reject(ForumFailureKind.STRUCTURAL, "direct-route-page")
            val replies = state.repliesEnabled || route.postId?.let { pid -> state.capabilities.repliesMode &&
                pid in physicalReplyIds(page) } == true
            val readable = project(page, replies)
            if (route.postId != null && readable.blocks.none { (it as ReaderBlock.Post).postId == route.postId }) {
                reject(ForumFailureKind.INCOMPLETE, "unconfirmed-tail-target")
            }
            val document = if (state.capabilities.repliesMode && !replies) project(page, true) else readable
            val posts = document.blocks.mapTo(HashSet()) { (it as ReaderBlock.Post).postId }
            val images = cacheImages(document, page.postPresentation.filter { it.postId in posts })
            val readback = if (download) store.cacheResources(lease, images, operation.remainingMillis(), operation.cacheFence()) else null
            suspend fun verifyDownload() {
                if (!batch) verifyOfflinePrerequisites(operation)
                verifyCachedDependencies(operation, listOf(dependency(page)))
                if (readback == null) store.verifyResources(lease, images, operation.remainingMillis(), operation.cacheFence())
                else readback.verify(operation.remainingMillis())
            }
            if (replacement == null) verifyDownload()
            else replacement.publishPhysicalReplacement(lease, route, operation.cacheFence(), ::verifyDownload)
            operation.check()
            operation.commit { complete = true; publish(state.copy(loading = false)) }
        }
        return complete
    }

    /** Explicit download uses the same resolver/admission; no mounted document or progress mutation. */
    suspend fun cacheOwnerChapter(entryId: String) {
        val previouslyCached = state.cachedOwnerEntries
        val operation = begin(limits.spanPages, offlineOnly = false)
        // Any write in this batch may evict an older claim, including a later failure/cancellation.
        publish(state.copy(cachedOwnerEntries = emptySet()))
        execute(operation) {
            val requestedCatalogue = state.acceptedCatalogue ?: reject(ForumFailureKind.STRUCTURAL, "no-accepted-catalogue")
            val span = resolveSpan(operation, requestedCatalogue, entryId, false)
            val catalogue = state.acceptedCatalogue?.takeIf { current ->
                current.lease == lease && current.fingerprint == span.catalogueFingerprint &&
                    current.entries.any { it.candidate.entryId == entryId && it.candidate.startPid == span.startPid }
            } ?: reject(ForumFailureKind.STALE, "span-catalogue-retired")
            val images = chapterResources(span, operation.spanPages)
            val readback = store.cacheResources(lease, images, operation.remainingMillis(), operation.cacheFence())
            verifyOfflinePrerequisites(operation, catalogue)
            val readBack = store.readSpan(lease, catalogue.fingerprint, entryId)
            operation.check()
            if (readBack != span) reject(ForumFailureKind.STALE, "span-cache-dependency")
            verifyCachedDependencies(operation, span.dependencies)
            readback.verify(operation.remainingMillis())
            operation.check()
            val cached = linkedSetOf<String>()
            if (span.document.kind == ReaderDocumentKind.CHAPTER) cached += entryId
            for (previousId in previouslyCached) {
                if (previousId == entryId) continue
                if (catalogue.entries.none { it.candidate.entryId == previousId }) continue
                try {
                    val previous = store.readSpan(lease, catalogue.fingerprint, previousId)
                    operation.check()
                    if (previous == null || previous.document.kind != ReaderDocumentKind.CHAPTER) continue
                    val evidence = ArrayList<ForumPageResult>(previous.dependencies.size)
                    verifyCachedDependencies(operation, previous.dependencies, evidence)
                    store.verifyResources(lease, chapterResources(previous, evidence), operation.remainingMillis(), operation.cacheFence())
                    operation.check()
                    cached += previousId
                } catch (_: ForumRejected) {
                    operation.check()
                } catch (_: java.io.IOException) {
                    operation.check()
                }
            }
            operation.commit { publish(state.copy(loading = false, cachedOwnerEntries = cached)) }
        }
    }


    private suspend fun verifyOfflinePrerequisites(operation: Operation, catalogue: VerifiedForumCatalogue? = null) {
        val boundary = state.storyBoundary ?: reject(ForumFailureKind.INCOMPLETE, "story-boundary-unresolved")
        val storedBoundary = store.readBoundary(lease)
        operation.check()
        if (storedBoundary != boundary) reject(ForumFailureKind.OFFLINE_MISSING, "boundary-cache-miss")
        val storedLease = store.readInitialLease()
        operation.check()
        if (storedLease != lease) reject(ForumFailureKind.OFFLINE_MISSING, "initial-lease-cache-miss")
        val initial = store.readPage(lease, 1)
        operation.check()
        if (initial == null) reject(ForumFailureKind.OFFLINE_MISSING, "initial-page-cache-miss")
        admit(initial, ForumPageTarget.PhysicalPage(1))
        if (initial.navigation != state.navigation || pageDigests[1]?.let { it != dependency(initial) } == true) {
            reject(ForumFailureKind.STALE, "initial-page-cache-dependency")
        }
        if (catalogue != null) {
            val storedCatalogue = store.readCatalogue(lease)
            operation.check()
            if (storedCatalogue != catalogue) reject(ForumFailureKind.STALE, "catalogue-cache-dependency")
            verifyCachedDependencies(operation, catalogue.dependencies)
        }
    }

    private suspend fun verifyCachedDependencies(operation: Operation, dependencies: List<ForumPageDependency>,
        verified: MutableList<ForumPageResult>? = null) {
        for (expected in dependencies) {
            val page = store.readPage(lease, expected.physicalPage)
            operation.check()
            if (page == null) reject(ForumFailureKind.OFFLINE_MISSING, "page-cache-miss")
            admit(page, ForumPageTarget.PhysicalPage(expected.physicalPage))
            if (dependency(page) != expected) reject(ForumFailureKind.STALE, "page-cache-dependency")
            verified?.add(page)
        }
    }

    private fun chapterResources(span: VerifiedForumSpan, evidence: List<ForumPageResult>): List<ReaderBlock.Image> {
        // A presentation preference cannot shrink explicit offline coverage. Never walk into the tail.
        val complete = chapterView(span, evidence, enabled = true)
        return cacheImages(complete.document, complete.presentation)
    }

    private fun cacheImages(document: ReaderDocument, presentation: List<ForumPostPresentation>): List<ReaderBlock.Image> {
        val images = ArrayList<ReaderBlock.Image>()
        fun collect(block: ReaderBlock, signaturePostId: String? = null) {
            when (block) {
                is ReaderBlock.Image -> images += if (signaturePostId == null) block else
                    block.copy(blockId = forumDecorationImageId(signaturePostId, block.blockId))
                is ReaderBlock.Post -> block.blocks.forEach { collect(it, signaturePostId) }
                is ReaderBlock.Listing -> block.items.forEach { item -> item.blocks.forEach { collect(it, signaturePostId) } }
                is ReaderBlock.Note -> block.blocks.forEach { collect(it, signaturePostId) }
                else -> Unit
            }
        }
        document.blocks.forEach { collect(it) }
        for (post in presentation) {
            post.avatarUrl?.let { images += ReaderBlock.Image(forumDecorationImageId(post.postId), ReaderResourceRef.RemoteHttps(it, post.avatarPurpose)) }
            post.signature?.forEach { collect(it, post.postId) }
        }
        return images
    }

    private suspend fun persistPrefetch(operation: Operation, page: ForumPageResult, acquisition: ForumReaderOperation) {
        try {
            store.writePage(lease, page, operation.cacheFence(acquisition))
            operation.check()
        } catch (cancelled: CancellationException) {
            // All speculative siblings share the rejected acquisition, including pages not visited yet.
            for (number in prefetchedPages.filterValues { it === acquisition }.keys) forgetPage(number)
            if (prefetchedSpan?.second === acquisition) prefetchedSpan = null
            throw cancelled
        }
        prefetchedPages.remove(page.physicalPage)
    }

    private suspend fun fetch(operation: Operation, target: ForumPageTarget, offlineOnly: Boolean, refresh: Boolean = false,
        requireBoundary: Boolean = true, requirePostOrder: Boolean = false, reverseProbe: Boolean = false): ForumPageResult {
        operation.check()
        operation.reverseBoundaryPage?.let { boundary ->
            // Reuse the exact, already admitted page even if walking the chapter evicts it from
            // the LRU. Never charge the probe twice or start another page beyond the limit.
            if (target is ForumPageTarget.PhysicalPage) {
                if (target.page == boundary.physicalPage) return boundary
                if (target.page > boundary.physicalPage) reject(ForumFailureKind.STALE, "previous-chapter-outside-story")
                operation.reversePages?.get(target.page)?.let { return it }
            }
            if (operation.distinctPages.size >= operation.pageLimit) reject(ForumFailureKind.CAPPED, "operation-budget")
        }
        if (operation.stagedPages != null && (target !is ForumPageTarget.PhysicalPage ||
                state.storyBoundary?.let { target.page > it.physicalPage } != false))
            reject(ForumFailureKind.INCOMPLETE, "preload-outside-story")
        if (!operation.tailTarget && requireBoundary) ensureBoundary(operation, offlineOnly)
        val cachedPage = when (target) {
            is ForumPageTarget.PhysicalPage -> target.page
            is ForumPageTarget.Post -> indexedPosts()[target.pid]?.first?.physicalPage
                ?: state.acceptedCatalogue?.byStart?.get(target.pid)?.physicalPage
                ?: state.navigation?.catalogueEntries?.firstOrNull { it.postId == target.pid }?.physicalPage
                ?: store.readPostPage(lease, target.pid)
        }
        operation.check()
        var requiredPage = cachedPage
        if (!operation.tailTarget && state.storyBoundary != null && target is ForumPageTarget.Post && requiredPage == null && !offlineOnly) {
            requiredPage = source.resolvePostPage(target.pid, operation.remainingMillis(), requireNotNull(operation.network))
            operation.check()
        }
        if (!operation.tailTarget && requireBoundary && state.storyBoundary?.let { requiredPage != null && requiredPage > it.physicalPage } == true) {
            reject(ForumFailureKind.INCOMPLETE, "outside-story-target")
        }
        if (!offlineOnly && cachedPage != null && (!(refresh || operation.refreshData) || cachedPage in operation.refreshedPages)) {
            pages[cachedPage]?.takeIf { !requirePostOrder || it.postOrder != null }?.let { cached ->
                operation.charge(cached); admit(cached, target)
                // A handoff owns only its own acquisitions, not pages reused from the mounted Reader.
                if (operation.stagedPages == null) prefetchedPages[cachedPage]?.let { persistPrefetch(operation, cached, it) }
                return cached
            }
        }
        val acquired = (target as? ForumPageTarget.PhysicalPage)?.let { operation.adjacentBody?.pages?.get(it.page) }
            ?.takeIf { !refresh && !operation.refreshData && !offlineOnly && (!requirePostOrder || it.postOrder != null) }
        var scannedDependency: ForumPageDependency? = null
        val storedPage = if (acquired == null && !refresh && !operation.refreshData && cachedPage != null)
            store.readPage(lease, cachedPage)?.takeIf { !requirePostOrder || it.postOrder != null } else null
        operation.check()
        if (!offlineOnly && !operation.tailTarget && requireBoundary && state.storyBoundary == null) {
            // Disk presence and navigation metadata do not establish the missing story boundary.
            val admittedStory = requiredPage?.let { pages[it] }
            if (admittedStory == null || admittedStory.document.blocks.none {
                (it as ReaderBlock.Post).authorId == lease.ownerId && hasBody(it)
            } || target is ForumPageTarget.Post && admittedStory.document.blocks.none {
                (it as ReaderBlock.Post).postId == target.pid
            }) reject(ForumFailureKind.INCOMPLETE, "story-boundary-unresolved")
        }
        val page = acquired ?: storedPage ?: if (offlineOnly) {
            if (cachedPage != null) {
                val stored = store.readPage(lease, cachedPage)
                operation.check()
                stored?.takeIf { !requirePostOrder || it.postOrder != null }
                    ?: reject(ForumFailureKind.OFFLINE_MISSING, if (requirePostOrder && stored != null) "chapter-order-cache-miss" else "page-cache-miss")
            } else {
                val pid = (target as? ForumPageTarget.Post)?.pid
                    ?: reject(ForumFailureKind.OFFLINE_MISSING, "post-cache-miss")
                val span = (state.unit as? ForumReadingUnit.OwnerChapter)?.span
                    ?: reject(ForumFailureKind.OFFLINE_MISSING, "post-cache-miss")
                if (span.lease != lease || span.catalogueFingerprint != state.acceptedCatalogue?.fingerprint) {
                    reject(ForumFailureKind.STALE, "offline-span-retired")
                }
                if (pid !in span.orderedOwnerPids) reject(ForumFailureKind.OFFLINE_MISSING, "post-cache-miss")
                var found: ForumPageResult? = null
                for (expected in span.dependencies) {
                    val stored = store.readPage(lease, expected.physicalPage)
                    operation.check()
                    stored ?: reject(ForumFailureKind.OFFLINE_MISSING, "span-page-cache-miss")
                    operation.charge(stored)
                    admit(stored, ForumPageTarget.PhysicalPage(expected.physicalPage))
                    val evidence = dependency(stored)
                    if (evidence != expected) reject(ForumFailureKind.STALE, "offline-span-dependency")
                    if (stored.document.blocks.any { (it as ReaderBlock.Post).postId == pid }) {
                        found = stored
                        scannedDependency = evidence
                        break
                    }
                }
                found ?: reject(ForumFailureKind.OFFLINE_MISSING, "span-post-cache-miss")
            }
        } else {
            val admittedTarget = requiredPage?.takeIf { target is ForumPageTarget.Post }?.let { ForumPageTarget.PhysicalPage(it) } ?: target
            val loaded = source.load(admittedTarget, false, operation.remainingMillis(), requireNotNull(operation.network))
            operation.refreshedPages += loaded.physicalPage
            operation.check()
            if (requirePostOrder && loaded.postOrder == null) reject(ForumFailureKind.STRUCTURAL, "chapter-order-missing")
            loaded
        }
        if (scannedDependency == null) {
            operation.charge(page)
            admit(page, target)
        }
        val admittedDependency = scannedDependency ?: dependency(page)
        val previous = pages[page.physicalPage]
        val expected = state.acceptedCatalogue?.dependencies?.firstOrNull { it.physicalPage == page.physicalPage }
        if (operation.stagedPages != null) {
            if (expected != null && expected != admittedDependency || previous != null && dependency(previous) != admittedDependency)
                reject(ForumFailureKind.STALE, "preload-dependency-changed")
            operation.stagedPages[page.physicalPage] = page
            return page
        }
        if (expected != null && expected != admittedDependency || previous != null && dependency(previous) != admittedDependency) {
            if (expected != null) {
                preparedAdoption = null
                publish(state.copy(acceptedCatalogue = null, cachedOwnerEntries = emptySet(), catalogue = ForumCatalogueState.Failed(
                    ForumReaderFailure(ForumFailureKind.STALE, "dependency-changed"), null), adoptionOffer = null))
            }
        }
        if (!offlineOnly && page !== storedPage) { store.writePage(lease, page, operation.cacheFence()); operation.check() }
        // Never retain a rejected write. Reverse probes already live in the bounded operation ledger.
        if (!reverseProbe) retainPage(page, admittedDependency)
        return page
    }

    private fun admit(page: ForumPageResult, target: ForumPageTarget) =
        admitForumPage(page, target, lease, source, limits)

    /** A source-proven earlier third-party target distinguishes an owner's explicit response
     * from a possible continuation. A quote without that evidence never removes prose. */
    private fun physicalReplyIds(page: ForumPageResult): Set<String> {
        val readers = HashSet<String>()
        val replies = HashSet<String>()
        val ordered = lease.verifierVersion < 3 || page.postOrder != null
        for (block in page.chronologicalPosts) {
            val post = block as ReaderBlock.Post
            if (post.authorId != lease.ownerId) {
                readers += post.postId
                replies += post.postId
            } else if (ordered && post.replyToPostId in readers && post.postId !in state.acceptedCatalogue?.byStart.orEmpty()) {
                replies += post.postId
            }
        }
        return replies
    }

    /** Span verification, cache format, chapter identity and download inputs are never presentation.
     * Only a proved interval can supply additional posts; a natural-end fallback proves no delimiter. */
    private fun chapterView(span: VerifiedForumSpan, evidence: List<ForumPageResult>, enabled: Boolean,
        resume: ReaderLocator? = null): ChapterView {
        val story = span.document
        val author = (story.blocks.first() as ReaderBlock.Post).authorId
        val boundary = state.storyBoundary
        if (!state.capabilities.repliesMode || story.kind != ReaderDocumentKind.CHAPTER ||
            span.endPidExclusive == null && (author != lease.ownerId || boundary?.endPid !in span.orderedOwnerPids)) {
            return ChapterView(story, span.postPresentation)
        }
        val readers = HashSet<String>()
        val answers = HashSet<String>()
        val replies = ArrayList<ReaderBlock.Post>()
        val presentation = ArrayList<ForumPostPresentation>()
        val anchors = LinkedHashMap<String, ReaderAnchorTarget>()
        val members = span.orderedOwnerPids.toHashSet()
        var inside = false
        var hidden: ReaderLocator? = null
        for (page in evidence) {
            if (boundary != null && page.physicalPage > boundary.physicalPage) break
            val blockIds = HashSet<String>()
            for (block in page.chronologicalPosts) {
                val post = block as ReaderBlock.Post
                val pid = post.postId
                if (pid == span.endPidExclusive) break
                if (pid == span.startPid) inside = true
                if (inside && pid != span.startPid) {
                    val reader = post.authorId != lease.ownerId && post.authorId != author
                    val answer = post.authorId == lease.ownerId && pid in members && post.replyToPostId in readers &&
                        pid !in state.acceptedCatalogue?.byStart.orEmpty()
                    if (reader || answer) {
                        if (reader) readers += pid else answers += pid
                        if (enabled) {
                            replies += post
                            collectBlockIds(post, blockIds)
                        } else if (resume?.blockId == pid) {
                            if (resume.precision != LocatorPrecision.EXACT || !resume.document.namesSameDocumentAs(story.identity))
                                reject(ForumFailureKind.INCOMPLETE, "owner-resume-content-unavailable")
                            restoreExact(page.document, resume, "owner-resume-content-unavailable")
                            hidden = resume.copy(document = story.identity)
                        }
                    }
                }
                if (boundary?.endPid == pid) break
            }
            if (blockIds.isNotEmpty()) {
                page.postPresentation.filterTo(presentation) { it.postId in readers || it.postId in answers }
                for ((id, anchor) in page.document.anchors) if (anchor.blockId in blockIds) {
                    if (anchors.put(id, anchor) != null) reject(ForumFailureKind.STRUCTURAL, "conflicting-discussion-anchor")
                }
            }
        }
        if (replies.isEmpty() && answers.isEmpty()) return ChapterView(story, span.postPresentation, hiddenReply = hidden)
        val prose = story.blocks.filterNot { (it as ReaderBlock.Post).postId in answers }
        val retained = HashSet<String>()
        prose.forEach { collectBlockIds(it, retained) }
        for ((id, anchor) in story.anchors) if (anchor.blockId in retained && anchors.put(id, anchor) != null)
            reject(ForumFailureKind.STRUCTURAL, "conflicting-discussion-anchor")
        val document = story.copy(blocks = prose + replies, anchors = anchors)
        val decorations = span.postPresentation.filterNot { it.postId in answers } + presentation
        val slots = HashSet<String>()
        document.blocks.forEach { collectBlockIds(it, slots) }
        verifyDecorationSlots(decorations, slots)
        return ChapterView(document, decorations, if (enabled) readers + answers else emptySet(), hidden)
    }

    private fun verifyDecorationSlots(presentations: List<ForumPostPresentation>, slots: MutableSet<String>) {
        for (post in presentations) {
            if (post.avatarUrl != null && !slots.add(forumDecorationImageId(post.postId)))
                reject(ForumFailureKind.STRUCTURAL, "span-decoration-slot")
            for (block in post.signature.orEmpty()) for (child in block.nestedBlocks()) {
                if (child is ReaderBlock.Image && !slots.add(forumDecorationImageId(post.postId, child.blockId)))
                    reject(ForumFailureKind.STRUCTURAL, "span-decoration-slot")
            }
        }
    }

    private fun project(page: ForumPageResult, replies: Boolean): ReaderDocument =
        projectReadable(page, replies) ?: reject(ForumFailureKind.INCOMPLETE, "owner-body-empty")

    private fun projectReadable(page: ForumPageResult, replies: Boolean): ReaderDocument? {
        if (if (replies) !state.capabilities.repliesMode else !state.capabilities.ownerMode) {
            reject(ForumFailureKind.STRUCTURAL, "content-mode-not-granted")
        }
        val boundary = state.storyBoundary
        if (boundary != null && page.physicalPage > boundary.physicalPage) reject(ForumFailureKind.INCOMPLETE, "story-boundary-gated")
        val endIndex = if (boundary != null && page.physicalPage == boundary.physicalPage) {
            chronologicalIndex(page, boundary.endPid)
                .also { if (it < 0 || (page.chronologicalPosts[it] as ReaderBlock.Post).authorId != lease.ownerId) reject(ForumFailureKind.STALE, "story-boundary-pid-missing") }
        } else page.chronologicalPosts.lastIndex
        val story = listedInterval(page, 0, endIndex + 1)
        val blocks = if (replies) story else {
            val hidden = if (state.capabilities.repliesMode) physicalReplyIds(page) else emptySet()
            story.filter { (it as ReaderBlock.Post).authorId == lease.ownerId && it.postId !in hidden }
        }
        if (blocks.none(::hasBody)) return null
        val retainedIds = HashSet<String>()
        blocks.forEach { block -> block.nestedBlocks().forEach { retainedIds += it.blockId } }
        val atEnd = boundary != null && page.physicalPage == boundary.physicalPage
        return page.document.copy(blocks = blocks, anchors = page.document.anchors.filterValues { it.blockId in retainedIds },
            kind = if (atEnd) ReaderDocumentKind.CHAPTER else ReaderDocumentKind.THREAD_PAGE)
    }

    private fun verifyCatalogueShape(catalogue: VerifiedForumCatalogue) {
        if (!state.capabilities.ownerCatalogue || !state.capabilities.ownerMode) reject(ForumFailureKind.STRUCTURAL, "catalogue-not-granted")
        if (catalogue.lease != lease || catalogue.entries.size !in 1..limits.candidateStarts ||
            catalogue.dependencies.size !in 1..limits.cataloguePages || catalogue.dependencies.none { it.physicalPage == 1 } ||
            catalogue.entries.map { it.candidate.entryId }.distinct().size != catalogue.entries.size ||
            catalogue.entries.map { it.candidate.startPid }.distinct().size != catalogue.entries.size ||
            catalogue.entries.map { it.candidate.displayOrder }.distinct().size != catalogue.entries.size ||
            catalogue.entries != catalogue.entries.sortedBy { it.candidate.displayOrder } ||
            catalogue.dependencies.map { it.physicalPage }.distinct().size != catalogue.dependencies.size ||
            catalogue.fingerprint != catalogueFingerprint(catalogue.entries, catalogue.dependencies)) {
            reject(ForumFailureKind.STRUCTURAL, "catalogue-evidence")
        }
        catalogue.chronologicalEntries // Validate the entire next-start chain once per admitted catalogue.
    }


    /** V2 scalars were admitted against the raw native page; normalization may omit that source post. */
    private fun verifyCatalogueProvenance(first: ForumPageResult) {
        if (first.book != lease.book || first.threadId != lease.threadId || first.ownerId != lease.ownerId || first.physicalPage != 1) {
            reject(ForumFailureKind.STRUCTURAL, "catalogue-provenance")
        }
        val selected = first.catalogueSource
        if (selected == null) {
            // External V1 and its existing caches retain exactly the original normalized-first-two rule.
            val firstPost = first.document.blocks.getOrNull(0) as? ReaderBlock.Post
            val secondPost = first.document.blocks.getOrNull(1) as? ReaderBlock.Post
            if (first.candidates.any { candidate ->
                    !(firstPost != null && firstPost.postId == candidate.provenancePostId && firstPost.authorId == lease.ownerId) &&
                    !(secondPost != null && secondPost.postId == candidate.provenancePostId && secondPost.authorId == lease.ownerId)
                }) reject(ForumFailureKind.STRUCTURAL, "catalogue-provenance")
            return
        }
        val roleMatches = when (selected.kind) {
            ForumCatalogueSourceKind.FIRST -> selected.listedIndex == 0 && (selected.floor == null || selected.floor == 1)
            ForumCatalogueSourceKind.LISTED_SECOND -> selected.listedIndex == 1 && selected.floor != 2
            ForumCatalogueSourceKind.DECLARED_FLOOR_TWO -> selected.floor == 2
        }
        if (selected.authorId != lease.ownerId || selected.postId.isBlank() || selected.listedIndex !in 0..1999 ||
            selected.floor?.let { it !in 1..1_000_000_000 } == true || !roleMatches || first.candidates.isEmpty() ||
            first.candidates.any { it.provenancePostId != selected.postId }) {
            reject(ForumFailureKind.STRUCTURAL, "catalogue-provenance")
        }
    }

    /** A joint final chapter may need the first post of the already mounted reply page as
     * its exclusive stop. It is a normal charged span dependency, never a forward read. */
    private suspend fun reverseDelimiter(operation: Operation, number: Int, chapterAuthorId: String?): ForumPageResult {
        operation.check()
        val mounted = mountedPages.singleOrNull()?.takeIf { it.physicalPage == number && mountedBoundary == state.storyBoundary }
            ?: reject(ForumFailureKind.STALE, "previous-chapter-outside-story")
        val checked = operation.reversePages?.get(number)
        if (operation.offlineOnly || checked != null) {
            val stored = checked ?: store.readPage(lease, number)
            operation.check()
            if (stored == null) reject(ForumFailureKind.OFFLINE_MISSING, "page-cache-miss")
            if (dependency(stored) != dependency(mounted)) reject(ForumFailureKind.STALE, "cached-span-dependencies")
        }
        if (checked == null) operation.charge(mounted)
        admit(mounted, ForumPageTarget.PhysicalPage(number))
        if (lease.verifierVersion == 3 && mounted.postOrder == null) reject(ForumFailureKind.INCOMPLETE, "chapter-order-missing")
        val first = mounted.chronologicalPosts.firstOrNull() as? ReaderBlock.Post
        if (first == null || first.authorId == lease.ownerId || first.authorId == chapterAuthorId)
            reject(ForumFailureKind.STALE, "previous-chapter-outside-story")
        return mounted
    }

    private suspend fun resolveSpan(operation: Operation, accepted: VerifiedForumCatalogue, entryId: String, offlineOnly: Boolean): VerifiedForumSpan {
        var catalogue = accepted
        if (lease.verifierVersion == 3 && operation.orderedDiscovery !== accepted && pages[1]?.postOrder == null) {
            if (operation.preload != null) reject(ForumFailureKind.INCOMPLETE, "preload-catalogue-order-unavailable")
            val first = fetch(operation, ForumPageTarget.PhysicalPage(1), offlineOnly,
                requireBoundary = false, requirePostOrder = true)
            if (operation.adjacent != null && state.acceptedCatalogue !== accepted)
                reject(ForumFailureKind.STALE, "adjacent-catalogue-changed")
            admitCatalogue(operation, first, recheck = accepted)
            catalogue = state.acceptedCatalogue ?: reject(ForumFailureKind.INCOMPLETE, "candidate-discovery")
        }
        val acquired = operation.adjacentBody?.takeIf { it.span != null }
        if (!offlineOnly && !operation.refreshData && operation.stagedPages == null && operation.restoredEndSpan == null) (acquired?.span ?: prefetchedSpan?.first)?.takeIf { span ->
            span.lease == lease && span.catalogueFingerprint == catalogue.fingerprint && span.entryId == entryId &&
                span.dependencies.all { expected ->
                    val retained = pages[expected.physicalPage]
                    val page = acquired?.pages?.get(expected.physicalPage) ?: retained
                    page?.let(::dependency) == expected && (retained == null || dependency(retained) == expected)
                }
        }?.let { span ->
            // Claim every speculative page before suspending. A page write is not acceptance
            // of the span: another download can replace it before the last dependency commits.
            val spanAcquisition = acquired?.network ?: requireNotNull(prefetchedSpan).second
            if (acquired == null) prefetchedSpan = null
            val writes = span.dependencies.map { expected ->
                val number = expected.physicalPage
                val staged = acquired?.pages?.get(number)
                operation.spanPages += staged ?: pages.getValue(number)
                if (staged != null) acquired.network else prefetchedPages[number]?.also { forgetPage(number) }
            }
            operation.spanPages.forEachIndexed { index, page ->
                operation.charge(page)
                writes[index]?.let { store.writePage(lease, page, operation.cacheFence(it)) }
            }
            operation.check()
            store.writeSpan(lease, span, operation.cacheFence(spanAcquisition))
            operation.check()
            operation.spanPages.forEachIndexed { index, page ->
                if (writes[index] != null) retainPage(page, span.dependencies[index])
            }
            return span
        }
        verifyCatalogueShape(catalogue)
        val start = catalogue.entries.firstOrNull { it.candidate.entryId == entryId }
            ?: reject(ForumFailureKind.STRUCTURAL, "unknown-owner-entry")
        val end = start.candidate.nextStartPid?.let { catalogue.byStart.getValue(it) }
        val unexpectedLaterStarts = if (end == null) emptySet() else catalogue.entries.asSequence()
            .filter { it.candidate.displayOrder > start.candidate.displayOrder && it.candidate.startPid != end.candidate.startPid }
            .mapTo(HashSet()) { it.candidate.startPid }
        val stored = if (operation.refreshData) null else operation.restoredEndSpan ?: store.readSpan(lease, catalogue.fingerprint, entryId)
        operation.check()
        if (offlineOnly && stored == null) reject(ForumFailureKind.OFFLINE_MISSING, "span-cache-miss")
        val startPage = resolveStart(operation, start, offlineOnly, stored?.dependencies?.firstOrNull()?.physicalPage)
        val startPost = startPage.document.blocks.first { (it as ReaderBlock.Post).postId == start.candidate.startPid } as ReaderBlock.Post
        val chapterAuthorId = startPost.authorId
        val contiguousFinalChapter = chapterAuthorId != lease.ownerId && end == null
        if (!contiguousFinalChapter && (end == null || operation.refreshData)) ensureBoundary(operation, offlineOnly)
        else if (offlineOnly) ensureBoundary(operation, offlineOnly = true, allowMissing = true)
        // A nominated translator can extend past LAST_OWNER, never past an explicit end.
        val storyLimit = state.storyBoundary?.takeIf { chapterAuthorId == lease.ownerId || it.kind == ForumStoryBoundaryKind.EXPLICIT_END }
        val storyEnd = if (end != null) null else storyLimit
        if (end == null && !contiguousFinalChapter && storyEnd == null) reject(ForumFailureKind.INCOMPLETE, "story-boundary-unresolved")
        if (storyLimit?.kind == ForumStoryBoundaryKind.EXPLICIT_END && startPage.physicalPage > storyLimit.physicalPage)
            reject(ForumFailureKind.INCOMPLETE, "outside-story-target")
        val dependencies = ArrayList<ForumPageDependency>()
        val ownerPosts = ArrayList<ReaderBlock.Post>()
        val ownerPresentation = ArrayList<ForumPostPresentation>()
        val spanBlockIds = HashSet<String>()
        val seen = HashSet<String>()
        val spanAnchors = LinkedHashMap<String, ReaderAnchorTarget>()
        var currentPage = startPage
        var foundStart = false
        var foundEnd = false
        var declaredEndFound = false
        var terminal = false
        val requiresOrder = lease.verifierVersion == 3
        while (!foundEnd && !terminal) {
            if (dependencies.size >= limits.spanPages) reject(ForumFailureKind.CAPPED, "span-page-budget")
            val page = currentPage
            val expectedStart = catalogue.dependencies.firstOrNull { it.physicalPage == page.physicalPage }
            if (expectedStart != null && dependency(page) != expectedStart) reject(ForumFailureKind.STALE, "span-boundary-dependency")
            dependencies += dependency(page)
            operation.spanPages += page
            val retainedOnPage = HashSet<String>()
            val presentation = page.postPresentation.associateBy { it.postId }
            for (block in page.chronologicalPosts) {
                val post = block as ReaderBlock.Post
                // admit() already rejects same-page duplicate PIDs as structural.
                // Repetition between physical pages is a live pagination shift.
                if (!seen.add(post.postId)) reject(ForumFailureKind.STALE, "cross-page-post-shift")
                if (post.postId == start.candidate.startPid) {
                    if (foundStart || page.physicalPage != startPage.physicalPage || post.authorId != chapterAuthorId) reject(ForumFailureKind.STRUCTURAL, "conflicting-start")
                    foundStart = true
                }
                if (foundStart && end != null && post.postId == end.candidate.startPid) {
                    foundEnd = true
                    declaredEndFound = true
                }
                if (foundStart && !foundEnd && post.postId in unexpectedLaterStarts) {
                    reject(ForumFailureKind.STALE, "story-delimiter-shifted")
                }
                if (foundStart && !foundEnd && contiguousFinalChapter && post.authorId != lease.ownerId && post.authorId != chapterAuthorId) {
                    foundEnd = true
                    break
                }
                val member = foundStart && !foundEnd
                if (member && (post.authorId == lease.ownerId || post.authorId == chapterAuthorId) && post.blocks.any(::hasBody)) {
                    ownerPosts += post
                    presentation[post.postId]?.let { ownerPresentation += it }
                    collectBlockIds(post, retainedOnPage)
                }
                if (storyLimit != null && post.postId == storyLimit.endPid) {
                    if (!foundStart || page.physicalPage != storyLimit.physicalPage || post.authorId != lease.ownerId)
                        reject(ForumFailureKind.STALE, "story-boundary-changed")
                    foundEnd = true
                    if (storyLimit.kind == ForumStoryBoundaryKind.EXPLICIT_END) break
                }
            }
            for (id in retainedOnPage) {
                if (!spanBlockIds.add(id)) reject(ForumFailureKind.STRUCTURAL, "conflicting-span-block")
            }
            if (spanBlockIds.size > MAX_READER_NESTED_BLOCKS) reject(ForumFailureKind.CAPPED, "aggregate-span-budget")
            for ((anchor, target) in page.document.anchors) {
                if (target.blockId !in retainedOnPage) continue
                val previous = spanAnchors.put(anchor, target)
                if (previous != null && previous != target) reject(ForumFailureKind.STRUCTURAL, "conflicting-span-anchor")
            }
            if (!foundStart) reject(ForumFailureKind.STRUCTURAL, "missing-span-start")
            terminal = if (contiguousFinalChapter) page.pageComplete && page.nextPhysicalPage == null else page.threadEnd
            if (end == null && storyEnd != null && !foundEnd && (terminal || page.physicalPage >= storyEnd.physicalPage))
                reject(ForumFailureKind.INCOMPLETE, "missing-story-boundary")
            if (!foundEnd && !terminal) {
                val nextPage = page.nextPhysicalPage ?: reject(ForumFailureKind.INCOMPLETE, "unknown-next-page")
                currentPage = if (contiguousFinalChapter && operation.reverseBoundaryPage === page) {
                    reverseDelimiter(operation, nextPage, chapterAuthorId)
                } else fetch(operation, ForumPageTarget.PhysicalPage(nextPage), offlineOnly,
                    requireBoundary = end == null && !contiguousFinalChapter, requirePostOrder = requiresOrder)
            }
        }
        if (!foundStart || ownerPosts.isEmpty() || !foundEnd && !terminal) reject(ForumFailureKind.INCOMPLETE, "incomplete-span")
        verifyDecorationSlots(ownerPresentation, spanBlockIds)
        // Older joint chapters included the next page solely to prove a third-party stop.
        // Discard that dependency only after checking the original evidence under this read.
        val comparable = if (stored != null && contiguousFinalChapter && storyLimit?.kind == ForumStoryBoundaryKind.EXPLICIT_END &&
            ownerPosts.last().postId == storyLimit.endPid && currentPage.physicalPage == storyLimit.physicalPage &&
            (currentPage.chronologicalPosts.last() as ReaderBlock.Post).postId == storyLimit.endPid &&
            stored.dependencies.size == dependencies.size + 1 && stored.dependencies.last().physicalPage == currentPage.nextPhysicalPage &&
            dependencies.indices.all { dependencies[it] == stored.dependencies[it] } &&
            verifiedLegacyDelimiter(operation, storyLimit, stored.dependencies.last(), chapterAuthorId, seen)) {
            stored.copy(dependencies = dependencies)
        } else stored
        val sameStoredBody = comparable != null && comparable.dependencies == dependencies && comparable.document.blocks == ownerPosts &&
            comparable.document.anchors == spanAnchors && comparable.postPresentation == ownerPresentation
        val revision = comparable?.document?.identity?.revision?.takeIf { sameStoredBody }
            ?: hash(listOf("source-order-span", catalogue.fingerprint, entryId, storyEnd?.endPid.orEmpty(), storyEnd?.kind?.name.orEmpty()) + dependencies.map { it.digest })
        val complete = end == null || declaredEndFound
        val document = ReaderDocument(DocumentIdentity(lease.book, ownerContentId(entryId), revision), start.candidate.label,
            ownerPosts, anchors = spanAnchors, kind = if (complete) ReaderDocumentKind.CHAPTER else ReaderDocumentKind.THREAD_PAGE)
        val span = VerifiedForumSpan(lease, catalogue.fingerprint, entryId, start.candidate.startPid,
            end?.candidate?.startPid?.takeIf { declaredEndFound },
            ownerPosts.map { it.postId }, dependencies, document, ownerPresentation)
        // Only an unresolved predecessor relies on its old span to bridge missing starts. An online terminal
        // re-resolves under the current boundary, including any newly required joint-chapter delimiter.
        if ((offlineOnly || operation.restoredEndSpan != null && end != null) && comparable != null && comparable != span) {
            // The admitted pages remain valid. Only a fresh online terminal resolution can
            // replace the old proof; never turn an offline read into a network request.
            if (offlineOnly && end == null && operation.reverseBoundaryPage != null && operation.adjacent != null)
                reject(ForumFailureKind.STALE, "offline-terminal-span-changed")
            reject(ForumFailureKind.STALE, "cached-span-dependencies")
        }
        operation.check()
        if (!offlineOnly && operation.stagedPages == null && stored != span) { store.writeSpan(lease, span, operation.cacheFence()); operation.check() }
        return span
    }

    private suspend fun verifiedLegacyDelimiter(operation: Operation, boundary: ForumStoryBoundary,
        expected: ForumPageDependency, chapterAuthorId: String?, seen: Set<String>): Boolean {
        val storedBoundary = store.readBoundary(lease)
        operation.check()
        if (storedBoundary != boundary) return false
        val checked = operation.reversePages?.get(expected.physicalPage)
        if (checked == null && operation.distinctPages.size >= operation.pageLimit) reject(ForumFailureKind.CAPPED, "operation-budget")
        val page = checked ?: store.readPage(lease, expected.physicalPage)
        operation.check()
        if (page == null || dependency(page) != expected || lease.verifierVersion == 3 && page.postOrder == null) return false
        if (checked == null) operation.charge(page)
        admit(page, ForumPageTarget.PhysicalPage(expected.physicalPage))
        val first = page.chronologicalPosts.firstOrNull() as? ReaderBlock.Post ?: return false
        return first.postId !in seen && first.authorId != lease.ownerId && first.authorId != chapterAuthorId
    }

    private suspend fun resolveStart(operation: Operation, entry: VerifiedForumEntry, offlineOnly: Boolean, pageHint: Int?): ForumPageResult {
        val hint = pageHint ?: knownEntry(entry)?.physicalPage ?: entry.physicalPage
        val target = if (hint != null) ForumPageTarget.PhysicalPage(hint) else ForumPageTarget.Post(entry.candidate.startPid)
        val page = fetch(operation, target, offlineOnly, requireBoundary = false, requirePostOrder = lease.verifierVersion == 3)
        val post = page.document.blocks.firstOrNull { (it as ReaderBlock.Post).postId == entry.candidate.startPid } as? ReaderBlock.Post
        if (post == null || !post.blocks.any(::hasBody))
            reject(ForumFailureKind.STRUCTURAL, "invalid-chapter-start")
        return page
    }

    private fun indexedPosts(): Map<String, Pair<ForumPageResult, Int>> =
        postLocations ?: buildMap<String, Pair<ForumPageResult, Int>> {
            for (page in pages.values) {
                if (lease.verifierVersion == 3 && page.postOrder == null) continue
                page.chronologicalPosts.forEachIndexed { index, block ->
                    putIfAbsent((block as ReaderBlock.Post).postId, page to index)
                }
            }
        }.also { postLocations = it }

    private fun knownEntry(entry: VerifiedForumEntry, requireBody: Boolean = true): VerifiedForumEntry? {
        val (page, index) = indexedPosts()[entry.candidate.startPid] ?: return null
        val post = page.chronologicalPosts[index] as ReaderBlock.Post
        if (requireBody && !post.blocks.any(::hasBody)) return null
        return entry.copy(physicalPage = page.physicalPage, contentId = page.document.identity.contentId, postIndex = index)
    }

    /** Physical aliases already admitted under this lease stay selectable after another page mounts. */
    private fun mergeNavigation(navigation: ForumThreadNavigation?): ForumThreadNavigation? {
        val previous = state.navigation ?: return navigation
        if (navigation == null || navigation == previous) return previous
        if (navigation.book != previous.book || navigation.threadId != previous.threadId || navigation.revision != previous.revision) {
            reject(ForumFailureKind.STALE, "navigation-lease-changed")
        }
        val entries = previous.catalogueEntries.associateByTo(LinkedHashMap()) { it.entryId }
        for (entry in navigation.catalogueEntries) {
            val admitted = entries[entry.entryId]
            if (admitted != null && admitted != entry) reject(ForumFailureKind.STRUCTURAL, "conflicting-navigation-entry")
            if (admitted == null) entries[entry.entryId] = entry
        }
        if (entries.size == previous.catalogueEntries.size) return previous
        if (entries.size > 100_000) reject(ForumFailureKind.CAPPED, "navigation-entry-budget")
        return previous.copy(catalogueEntries = entries.values.toList())
    }

    private suspend fun mount(operation: Operation, document: ReaderDocument, locator: ReaderLocator?, unit: ForumReadingUnit,
        navigation: ForumThreadNavigation?, cover: ForumCoverEvidence, postPresentation: List<ForumPostPresentation>,
        repliesEnabled: Boolean = physicalReplies, rootOnly: Boolean = false, resumedFrom: ReaderLocator? = null,
        showReplies: Boolean = state.showReplies, replyIds: Set<String>? = null, hiddenReply: ReaderLocator? = null,
        offlineMount: Boolean = operation.offlineOnly, physicalPage: ForumPageResult? = null) {
        val visible = document.blocks.mapTo(HashSet()) { (it as ReaderBlock.Post).postId }
        val page = physicalPage ?: (unit as? ForumReadingUnit.Physical)?.let { pages[it.page] }
        val cards = when {
            unit is ForumReadingUnit.TrailingReplies -> visible
            replyIds != null -> replyIds.intersect(visible)
            page != null && repliesEnabled && !rootOnly -> physicalReplyIds(page).intersect(visible)
            else -> emptySet()
        }
        operation.check()
        val presentation = postPresentation.filter { it.postId in visible }
        val read = operation.adjacent
        val header = state.ownerHeaderVisible
        val publishLanding = if (read != null && prepareAdjacent != null) {
            // Hold neither publication authority nor a media lock while decoding. A cancelled
            // attempt drops its private pixels without mutating the mounted document.
            val target = AdjacentLanding(document, locator, header, presentation, cards, offlineMount, operation.cacheFence())
            operation.landing = target
            val ready = withTimeoutOrNull(operation.remainingMillis()) { prepareAdjacent.invoke(target) }
                ?: reject(ForumFailureKind.CAPPED, "deadline")
            operation.check()
            operation.landing = null
            ready
        } else null
        operation.commit {
            if (read != null && (!read.matchesOrigin() || header != state.ownerHeaderVisible)) {
                reject(ForumFailureKind.STALE, "adjacent-origin-changed")
            }
            val admittedNavigation = mergeNavigation(navigation)
            publishLanding?.invoke()
            displayed = null; displayedLocator = null
            mountedOfflineOnly = offlineMount
            if (unit is ForumReadingUnit.Physical || showReplies != state.showReplies) physicalReplies = repliesEnabled
            mountedPages = if (unit is ForumReadingUnit.OwnerChapter) operation.spanPages else listOfNotNull(page)
            mountedBoundary = state.storyBoundary
            publish(state.copy(documentGeneration = state.documentGeneration + 1, document = document, locator = locator,
                resumedFrom = resumedFrom, locationPrecision = LocatorPrecision.UNAVAILABLE, unit = unit,
                rootOnly = rootOnly,
                navigation = admittedNavigation, loading = false, failure = null, adoptionOffer = null, cover = cover,
                storyEnded = when (unit) {
                    is ForumReadingUnit.Physical -> !rootOnly && document.kind == ReaderDocumentKind.CHAPTER &&
                        unit.page == state.storyBoundary?.physicalPage
                    is ForumReadingUnit.OwnerChapter -> isStoryEnd(unit.span)
                    is ForumReadingUnit.TrailingReplies -> false
                },
                tailResumePending = state.tailResumePending && unit !is ForumReadingUnit.TrailingReplies,
                postPresentation = presentation, adjacentTicket = read?.ticket,
                showReplies = showReplies, replyPostIds = cards, hiddenReply = hiddenReply,
                repliesEnabled = repliesEnabled && unit !is ForumReadingUnit.OwnerChapter))
        }
    }

    // The epoch is book-wide. Detach the affected evidence before suspending; an
    // interior position needs both chapter delimiters as well as the mounted page.
    private suspend fun reconcileReplacement(operation: Operation) {
        val discovery = state.acceptedCatalogue?.dependencies.orEmpty()
        // Claimed prefetch pages are already detached even when their writes succeeded.
        val affected = operation.spanPages.filter { page ->
            discovery.none { it.physicalPage == page.physicalPage }
        }
        for (page in affected) forgetPage(page.physicalPage)
        prefetchedSpan = null
        val boundary = try { store.readBoundary(lease) } catch (_: java.io.IOException) { null }
        if (operation.generation != generation || !currentLease()) return
        if (boundary != state.storyBoundary) {
            boundaryAttempted = false
            publish(state.copy(storyBoundary = boundary, storyEnded = false))
        }
        for (page in affected) {
            val stored = try { store.readPage(lease, page.physicalPage) } catch (_: java.io.IOException) { null }
            if (operation.generation != generation || !currentLease()) return
            if (stored == page) retainPage(page, dependency(page))
        }
    }

    private suspend fun execute(operation: Operation, catalogueBuild: Boolean = false, block: suspend () -> Unit) {
        try {
            operation.check()
            val handoff = operation.handoff
            if (handoff != null) {
                val result = withTimeoutOrNull(operation.remainingMillis()) { handoff.result.await() }
                    ?: reject(ForumFailureKind.CAPPED, "deadline")
                operation.network = result.network
                operation.adjacentBody = result
            } else if (!operation.offlineOnly && operation.network == null) {
                operation.network = source.captureOperation()
            }
            operation.check()
            block()
        }
        catch (_: RetiredForumOperation) {
            if (!closed && operation.generation == generation) {
                val failure = ForumReaderFailure(ForumFailureKind.STALE, "source-lease-retired")
                publish(state.copy(loading = false, failure = failure, adoptionOffer = null,
                    acceptedCatalogue = null, cachedOwnerEntries = emptySet(), catalogue = ForumCatalogueState.Failed(failure, null)))
            }
        } catch (cancelled: CancellationException) {
            if (cancelled is ForumCacheReplaced && operation.generation == generation && currentLease()) {
                try { reconcileReplacement(operation) }
                finally { if (operation.generation == generation) cancel() }
                throw cancelled
            }
            if (!closed && operation.generation == generation && !currentLease()) {
                fail(operation, ForumReaderFailure(ForumFailureKind.STALE, "source-lease-retired"), catalogueBuild)
                throw cancelled
            } else if (!closed && operation.generation == generation && operation.expired()) {
                fail(operation, ForumReaderFailure(ForumFailureKind.CAPPED, "deadline"), catalogueBuild)
            } else {
                if (!closed && operation.generation == generation) cancel()
                throw cancelled
            }
        } catch (rejected: ForumRejected) { fail(operation, rejected.failure, catalogueBuild) }
        catch (failure: SourceException) {
            val kind = when (failure.code) {
                SourceErrorCode.MALFORMED_SOURCE_RESPONSE, SourceErrorCode.EMPTY_SOURCE_RESPONSE -> ForumFailureKind.STRUCTURAL
                else -> ForumFailureKind.TRANSIENT
            }
            fail(operation, ForumReaderFailure(kind, "source-read", failure), catalogueBuild)
        }
        catch (_: IllegalArgumentException) {
            fail(operation, ForumReaderFailure(ForumFailureKind.STRUCTURAL, "invalid-normalized-evidence"), catalogueBuild)
        }
        catch (failure: ForumEvidenceException) {
            fail(operation, ForumReaderFailure(ForumFailureKind.valueOf(failure.kind.name), "source-evidence"), catalogueBuild)
        }
        catch (_: java.io.IOException) {
            fail(operation, ForumReaderFailure(ForumFailureKind.TRANSIENT, "private-cache-storage"), catalogueBuild)
        } finally {
            if (operation.handoff != null && adjacentPreload === operation.handoff) retirePrefetch()
        }
    }

    private fun fail(operation: Operation, failure: ForumReaderFailure, catalogueBuild: Boolean) {
        if (closed || operation.generation != generation) return
        val current = currentLease()
        val effective = when {
            !current -> ForumReaderFailure(ForumFailureKind.STALE, "source-lease-retired")
            operation.expired() || failure.deadlineExceeded -> ForumReaderFailure(ForumFailureKind.CAPPED, "deadline",
                imageFailure = ForumImageFailure.TIMEOUT.takeIf { operation.landing?.preparingImage == true })
            // A decoder or media transport can reject bytes, not the verified post that referenced them.
            operation.landing?.preparingImage == true && failure.kind == ForumFailureKind.STRUCTURAL ->
                ForumReaderFailure(ForumFailureKind.TRANSIENT, "landing-image", imageFailure = ForumImageFailure.UNAVAILABLE)
            else -> failure
        }
        val retryTerminal = effective.kind == ForumFailureKind.STALE && effective.reason == "offline-terminal-span-changed"
        if (effective.kind == ForumFailureKind.STRUCTURAL || effective.kind == ForumFailureKind.STALE && !retryTerminal) {
            for (page in operation.distinctPages) forgetPage(page)
        }
        val retained = state.acceptedCatalogue.takeIf { current && (effective.kind == ForumFailureKind.TRANSIENT || effective.kind == ForumFailureKind.OFFLINE_MISSING) }
        val invalidBoundary = !current || when (effective.reason) {
            "story-boundary-identity", "story-boundary-pid-missing", "story-boundary-changed",
            "tail-boundary-retired", "tail-boundary-changed" -> true
            else -> false
        }
        failedAdjacent = operation.adjacent?.takeIf { read ->
            !invalidBoundary && read.matchesOrigin() && (retryTerminal ||
                effective.kind != ForumFailureKind.STALE && (effective.sourceFailure != null ||
                    effective.kind == ForumFailureKind.TRANSIENT || effective.kind == ForumFailureKind.OFFLINE_MISSING ||
                    effective.kind == ForumFailureKind.CAPPED || effective.kind == ForumFailureKind.INCOMPLETE))
        }
        publish(state.copy(loading = false, failure = effective, adoptionOffer = null,
            adjacentTicket = failedAdjacent?.ticket,
            storyBoundary = state.storyBoundary.takeUnless { invalidBoundary },
            storyEnded = state.storyEnded && !invalidBoundary,
            acceptedCatalogue = if (!current || catalogueBuild) retained else state.acceptedCatalogue,
            cachedOwnerEntries = if (!current || catalogueBuild && retained == null) emptySet() else state.cachedOwnerEntries,
            catalogue = if (!current || catalogueBuild) ForumCatalogueState.Failed(effective, retained) else state.catalogue))
    }

    private fun forgetPage(number: Int) {
        pages.remove(number)?.let { retainedBytes -= it.normalizedBytes }
        postLocations = null
        pageDigests.remove(number)
        prefetchedPages.remove(number)
    }

    private fun retainPage(page: ForumPageResult, evidence: ForumPageDependency) {
        postLocations = null
        prefetchedPages.remove(page.physicalPage)
        pages.put(page.physicalPage, page)?.let { retainedBytes -= it.normalizedBytes }
        pageDigests[page.physicalPage] = evidence
        retainedBytes += page.normalizedBytes
        val iterator = pages.entries.iterator()
        while (iterator.hasNext() && (retainedBytes > limits.normalizedBytes || pages.size > limits.cataloguePages)) {
            val removed = iterator.next()
            retainedBytes -= removed.value.normalizedBytes
            pageDigests.remove(removed.key)
            prefetchedPages.remove(removed.key)
            iterator.remove()
        }
    }

    private fun dependency(page: ForumPageResult): ForumPageDependency {
        if (pages[page.physicalPage] === page) pageDigests[page.physicalPage]?.let { return it }
        return forumPageDependency(page)
    }

    private fun catalogueFingerprint(entries: List<VerifiedForumEntry>, dependencies: List<ForumPageDependency>): String {
        return forumCatalogueFingerprint(lease, entries, dependencies)
    }
}

/** The temporary viewport is not a substitute progress observation for a hidden reply. */
private fun visiblePredecessor(document: ReaderDocument, original: List<ReaderBlock>, pid: String?): ReaderLocator {
    val visible = document.blocks.mapTo(HashSet()) { (it as ReaderBlock.Post).postId }
    var previous: String? = null
    for (block in original) {
        val post = block as ReaderBlock.Post
        if (post.postId == pid) break
        if (post.postId in visible) previous = post.postId
    }
    return requireNotNull(locatorAtPost(document, previous ?: (document.blocks.first() as ReaderBlock.Post).postId))
}

/** One normalized page identity, shared with proven private-cache owner/schema migration. */
fun forumPageDependency(page: ForumPageResult): ForumPageDependency {
    val digest = ForumDigest()
    digest.field(readerContentDigest(page.document))
    digest.field(page.ownerId); digest.field(page.pageComplete.toString())
    digest.field(page.nextPhysicalPage?.toString()); digest.field(page.threadEnd.toString())
    digest.field(page.navigation.book.storageKey); digest.field(page.navigation.threadId); digest.field(page.navigation.revision)
    digest.field(page.navigation.catalogueEntries.size.toString())
    for (entry in page.navigation.catalogueEntries) {
        digest.field(entry.entryId); digest.field(entry.label); digest.field(entry.contentId)
        digest.field(entry.physicalPage.toString()); digest.field(entry.order.toString())
        digest.field(entry.selectionRole.name); digest.field(entry.postId)
    }
    digest.field(page.candidates.size.toString())
    for (candidate in page.candidates) digest.candidate(candidate)
    digest.field(page.candidatesComplete.toString()); digest.field(page.catalogueBoundariesAvailable.toString())
    page.postOrder?.let { order ->
        digest.field("source-post-order-v3"); digest.field(order.size.toString())
        order.forEach(digest::field)
    }
    page.catalogueSource?.let { selected ->
        digest.field("catalogue-source-v2"); digest.field(selected.kind.wireValue)
        digest.field(selected.postId); digest.field(selected.authorId)
        digest.field(selected.listedIndex.toString()); digest.field(selected.floor?.toString())
    }
    digest.field(page.postPresentation.size.toString())
    for (presentation in page.postPresentation) {
        digest.field(presentation.postId); digest.field(presentation.avatarUrl); digest.field(presentation.avatarPurpose.name)
        digest.field(presentation.signature?.let(::readerBodyDigest))
    }
    when (val cover = page.coverEvidence) {
        is ForumCoverEvidence.Present -> { digest.field("present"); digest.field(cover.url); digest.field(cover.postId); digest.field(cover.purpose.name) }
        ForumCoverEvidence.Absent -> digest.field("absent")
        ForumCoverEvidence.Unresolved -> digest.field("unresolved")
    }
    return ForumPageDependency(page.physicalPage, page.document.identity.contentId, requireNotNull(page.document.identity.revision), digest.finish())
}

/** Package/grant and optional location hints retire live execution, not the durable discovery fact. */
fun forumCatalogueFingerprint(lease: ForumSourceLease, entries: List<VerifiedForumEntry>, dependencies: List<ForumPageDependency>): String {
    val digest = ForumDigest()
    digest.field(lease.book.storageKey); digest.field(lease.threadId); digest.field(lease.ownerId)
    digest.field(lease.credentialRevision); digest.field(lease.sourceFingerprint)
    digest.field(lease.navigationRevision); digest.field(lease.verifierVersion.toString())
    digest.field(entries.size.toString())
    for (entry in entries) digest.candidate(entry.candidate)
    dependencies.singleOrNull { it.physicalPage == 1 }?.let { dependency ->
        digest.field(dependency.physicalPage.toString()); digest.field(dependency.contentId)
        digest.field(dependency.revision); digest.field(dependency.digest)
    }
    return digest.finish()
}

private class ForumDigest {
    private val digest = MessageDigest.getInstance("SHA-256")
    fun field(value: String?) {
        if (value == null) { digest.update((-1).toByte()); return }
        val bytes = value.encodeToByteArray()
        digest.update(0.toByte()); digest.update(bytes.size.toString().encodeToByteArray()); digest.update(0.toByte()); digest.update(bytes)
    }
    fun candidate(candidate: ForumCatalogueCandidate) {
        field(candidate.entryId); field(candidate.label); field(candidate.startPid)
        field(candidate.provenancePostId); field(candidate.displayOrder.toString()); field(candidate.nextStartPid)
    }
    fun finish(): String = digest.digest().toHexString()
}

/** Host-only lookup over this controller's already-admitted pages, never catalogue links or a provisional body. */
private fun admittedForumBoundaryPage(lease: ForumSourceLease, pages: Collection<ForumPageResult>, pid: String): Int? {
    var matchedPage: Int? = null
    for (page in pages) for (block in page.document.blocks) {
        if (block !is ReaderBlock.Post || block.postId != pid) continue
        if (matchedPage != null || !page.pageComplete || page.book != lease.book || page.threadId != lease.threadId ||
            page.ownerId != lease.ownerId || block.authorId != lease.ownerId || page.navigation.book != lease.book ||
            page.navigation.threadId != lease.threadId || page.navigation.revision != lease.navigationRevision ||
            page.document.identity.book != lease.book || page.document.kind != ReaderDocumentKind.THREAD_PAGE ||
            page.document.identity.revision.isNullOrBlank() ||
            page.navigation.canonical(page.physicalPage)?.contentId != page.document.identity.contentId) return null
        matchedPage = page.physicalPage
    }
    return matchedPage
}

private fun reject(kind: ForumFailureKind, reason: String): Nothing = throw ForumRejected(ForumReaderFailure(kind, reason))

/** Cache presence does not imply admission under the currently installed source. */
fun ForumReaderSource.acceptsCachedPage(lease: ForumSourceLease, page: ForumPageResult, number: Int): Boolean = try {
    admitForumPage(page, ForumPageTarget.PhysicalPage(number), lease, this, limits)
    true
} catch (_: ForumRejected) { false }

private fun admitForumPage(page: ForumPageResult, target: ForumPageTarget, lease: ForumSourceLease,
    source: ForumReaderSource, limits: ForumReaderLimits) {
    if (page.book != lease.book || page.threadId != lease.threadId || page.ownerId != lease.ownerId ||
        page.navigation.book != lease.book || page.navigation.threadId != lease.threadId ||
        page.document.identity.book != lease.book ||
        page.document.kind != ReaderDocumentKind.THREAD_PAGE || page.document.identity.revision.isNullOrBlank()) {
        reject(ForumFailureKind.STRUCTURAL, "page-identity")
    }
    if (page.navigation.revision != lease.navigationRevision) reject(ForumFailureKind.STALE, "navigation-lease-changed")
    if (page.candidates.size > 256 && lease.verifierVersion < 2) {
        reject(ForumFailureKind.STRUCTURAL, "catalogue-version")
    }
    if (page.postOrder != null && lease.verifierVersion < 3) reject(ForumFailureKind.STRUCTURAL, "chapter-order-version")
    if (page.candidates.size > limits.candidateStarts) reject(ForumFailureKind.CAPPED, "candidate-budget")
    if (!page.pageComplete) reject(ForumFailureKind.INCOMPLETE, "physical-page-incomplete")
    if (page.document.blocks.size > limits.posts || page.document.blocks.any { it !is ReaderBlock.Post || it.authorId.isNullOrBlank() }) {
        reject(ForumFailureKind.STRUCTURAL, "canonical-posts")
    }
    val posts = page.document.blocks.filterIsInstance<ReaderBlock.Post>()
    val postIds = HashSet<String>(posts.size)
    if (posts.any { !postIds.add(it.postId) }) reject(ForumFailureKind.STRUCTURAL, "duplicate-post-pid")
    // Every alias of a physical page has the same validated content ID. No sort is needed here.
    val route = page.navigation.catalogueEntries.firstOrNull { it.physicalPage == page.physicalPage }
    if (route?.contentId != page.document.identity.contentId) reject(ForumFailureKind.STRUCTURAL, "physical-content-route")
    when (target) {
        is ForumPageTarget.PhysicalPage -> if (target.page != page.physicalPage) reject(ForumFailureKind.STRUCTURAL, "wrong-physical-page")
        is ForumPageTarget.Post -> if (posts.none { it.postId == target.pid }) reject(ForumFailureKind.STRUCTURAL, "wrong-target-pid")
    }
    val ids = HashSet<String>()
    var count = 0
    fun walk(block: ReaderBlock, depth: Int, signaturePostId: String? = null) {
        if (depth > MAX_READER_BLOCK_DEPTH || ++count > MAX_READER_NESTED_BLOCKS || !ids.add(block.blockId)) {
            reject(ForumFailureKind.STRUCTURAL, "aggregate-reader-budget")
        }
        when (block) {
            is ReaderBlock.Image -> {
                val resource = block.resource
                if (resource !is ReaderResourceRef.RemoteHttps || !source.isMediaGranted(resource.url, resource.purpose)) {
                    reject(ForumFailureKind.STRUCTURAL, "ungranted-body-image")
                }
                if (signaturePostId != null && !ids.add(forumDecorationImageId(signaturePostId, block.blockId))) {
                    reject(ForumFailureKind.STRUCTURAL, "decoration-slot-conflict")
                }
            }
            is ReaderBlock.Post -> {
                if (depth != 1) reject(ForumFailureKind.STRUCTURAL, "nested-forum-post")
                block.blocks.forEach { walk(it, depth + 1, signaturePostId) }
            }
            is ReaderBlock.Listing -> block.items.forEach { item -> item.blocks.forEach { walk(it, depth + 1, signaturePostId) } }
            is ReaderBlock.Note -> block.blocks.forEach { walk(it, depth + 1, signaturePostId) }
            else -> Unit
        }
    }
    page.document.blocks.forEach { walk(it, 1) }
    for (presentation in page.postPresentation) {
        if (presentation.postId !in postIds) reject(ForumFailureKind.STRUCTURAL, "decoration-post")
        if (presentation.avatarUrl?.let { !source.isMediaGranted(it, presentation.avatarPurpose) } == true) reject(ForumFailureKind.STRUCTURAL, "ungranted-avatar")
        presentation.signature?.forEach { block ->
            if (block is ReaderBlock.Post) reject(ForumFailureKind.STRUCTURAL, "signature-post")
            walk(block, 1, presentation.postId)
        }
        presentation.avatarUrl?.let {
            if (!ids.add(forumDecorationImageId(presentation.postId))) reject(ForumFailureKind.STRUCTURAL, "decoration-slot-conflict")
        }
    }
    when (val cover = page.coverEvidence) {
        is ForumCoverEvidence.Present -> {
            val owner = posts.singleOrNull { it.postId == cover.postId && it.authorId == lease.ownerId }
            if (!source.isMediaGranted(cover.url, cover.purpose) || owner?.blocks?.any { containsImage(it, cover.url, cover.purpose) } != true) {
                reject(ForumFailureKind.STRUCTURAL, "unevidenced-cover")
            }
        }
        ForumCoverEvidence.Absent -> if (!page.candidatesComplete) reject(ForumFailureKind.INCOMPLETE, "cover-absence-incomplete")
        ForumCoverEvidence.Unresolved -> Unit
    }
}
private fun chronology(catalogue: VerifiedForumCatalogue): List<VerifiedForumEntry> {
    val byStart = catalogue.byStart
    val incoming = HashSet<String>()
    for (entry in catalogue.entries) entry.candidate.nextStartPid?.let { next ->
        if (next !in byStart || !incoming.add(next)) reject(ForumFailureKind.STRUCTURAL, "catalogue-boundary-chain")
    }
    var current = catalogue.entries.singleOrNull { it.candidate.startPid !in incoming }
        ?: reject(ForumFailureKind.STRUCTURAL, "catalogue-boundary-chain")
    val ordered = ArrayList<VerifiedForumEntry>(catalogue.entries.size)
    val seen = HashSet<String>()
    while (true) {
        if (!seen.add(current.candidate.startPid)) reject(ForumFailureKind.STRUCTURAL, "catalogue-boundary-cycle")
        ordered += current
        current = current.candidate.nextStartPid?.let { byStart.getValue(it) } ?: break
    }
    if (ordered.size != catalogue.entries.size) reject(ForumFailureKind.STRUCTURAL, "catalogue-boundary-chain")
    return ordered
}
private fun chronologicalIndex(page: ForumPageResult, pid: String): Int =
    page.postOrder?.indexOf(pid) ?: page.document.blocks.indexOfFirst { (it as ReaderBlock.Post).postId == pid }

/** Membership follows source chronology, while physical pages retain their listed display order. */
private fun listedInterval(page: ForumPageResult, from: Int, endExclusive: Int): List<ReaderBlock> {
    if (from == 0 && endExclusive == page.document.blocks.size) return page.document.blocks
    if (page.postOrder == null) return page.document.blocks.subList(from, endExclusive)
    val ids = HashSet<String>(endExclusive - from)
    for (index in from until endExclusive) ids += (page.chronologicalPosts[index] as ReaderBlock.Post).postId
    return page.document.blocks.filter { (it as ReaderBlock.Post).postId in ids }
}


private fun compareLocation(page: Int, index: Int, otherPage: Int, otherIndex: Int): Int =
    page.compareTo(otherPage).takeIf { it != 0 } ?: index.compareTo(otherIndex)
private fun ownerContentId(entryId: String): String = forumOwnerContentId(entryId)
private fun hash(fields: List<String>): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in fields) {
        val bytes = field.encodeToByteArray()
        digest.update(bytes.size.toString().encodeToByteArray()); digest.update(0.toByte()); digest.update(bytes)
    }
    return digest.digest().toHexString()
}
private fun hasBody(block: ReaderBlock): Boolean = when (block) {
    is ReaderBlock.Image -> true
    is ReaderBlock.Post -> block.blocks.any(::hasBody)
    is ReaderBlock.Listing -> block.items.any { it.blocks.any(::hasBody) }
    is ReaderBlock.Note -> block.blocks.any(::hasBody)
    is ReaderBlock.Divider, is ReaderBlock.Unsupported -> false
    else -> block.canonicalAnchorText().isNotBlank()
}
private fun containsImage(block: ReaderBlock, url: String, purpose: org.tsuyomi.shared.sourcecontract.MediaPurpose): Boolean = when (block) {
    is ReaderBlock.Image -> block.resource == ReaderResourceRef.RemoteHttps(url, purpose)
    is ReaderBlock.Post -> block.blocks.any { containsImage(it, url, purpose) }
    is ReaderBlock.Listing -> block.items.any { item -> item.blocks.any { containsImage(it, url, purpose) } }
    is ReaderBlock.Note -> block.blocks.any { containsImage(it, url, purpose) }
    else -> false
}
private fun locatorAtPost(document: ReaderDocument, pid: String): ReaderLocator? {
    val index = document.blocks.indexOfFirst { (it as? ReaderBlock.Post)?.postId == pid }
    if (index < 0) return null
    return ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(index).locator
}
private fun locatorAtEnd(document: ReaderDocument): ReaderLocator {
    val last = document.blocks.lastIndex
    val text = document.blocks[last].canonicalAnchorText()
    return ReaderDocumentSession(document, null, ReaderPresentation.SCROLL).navigateToBlock(last, text.codePointCount(0, text.length)).locator
}
private fun collectBlockIds(block: ReaderBlock, ids: MutableSet<String>) {
    ids += block.blockId
    when (block) {
        is ReaderBlock.Post -> block.blocks.forEach { collectBlockIds(it, ids) }
        is ReaderBlock.Note -> block.blocks.forEach { collectBlockIds(it, ids) }
        is ReaderBlock.Listing -> block.items.forEach { item -> item.blocks.forEach { collectBlockIds(it, ids) } }
        else -> Unit
    }
}
private fun samePosition(a: ReaderLocator?, b: ReaderLocator): Boolean = a != null && a.document == b.document &&
    a.blockId == b.blockId && a.textAnchorDigest == b.textAnchorDigest && a.characterOffset == b.characterOffset

private fun postForLocator(document: ReaderDocument?, locator: ReaderLocator): ReaderBlock.Post? {
    if (document == null || !document.identity.namesSameDocumentAs(locator.document)) return null
    return document.blocks.firstOrNull { it.semanticBlockId() == locator.blockId } as? ReaderBlock.Post
}

private fun restoreExact(document: ReaderDocument, resume: ReaderLocator, failure: String): ReaderLocator {
    val restored = ReaderDocumentSession(document, resume.copy(document = document.identity), ReaderPresentation.SCROLL).position
    if (restored.precision != LocatorPrecision.EXACT || restored.locator.blockId != resume.blockId)
        reject(ForumFailureKind.INCOMPLETE, failure)
    return restored.locator
}

/** The caller has already proved the physical page or logical chapter; do not rebind its identity. */
private fun restoreDegraded(document: ReaderDocument, resume: ReaderLocator, failure: String): ReaderLocator {
    if (!resume.document.namesSameDocumentAs(document.identity) || resume.blockId == null && resume.chapterProgress == null)
        reject(ForumFailureKind.INCOMPLETE, failure)
    val restored = ReaderDocumentSession(document, resume, ReaderPresentation.SCROLL).position
    val post = document.blocks[restored.blockIndex] as? ReaderBlock.Post
    if (post == null || !hasBody(post) || resume.blockId != null && post.postId != resume.blockId)
        reject(ForumFailureKind.INCOMPLETE, failure)
    return restored.locator
}

/** No percentage/floor/PID numeric-order guess can satisfy this exact semantic transform. */
private fun mapExact(origin: ReaderDocument?, locator: ReaderLocator, target: ReaderDocument): ReaderLocator? {
    if (origin == null || locator.precision != LocatorPrecision.EXACT || locator.document != origin.identity ||
        origin.identity.book != target.identity.book) return null
    val old = postForLocator(origin, locator) ?: return null
    val matches = target.blocks.filterIsInstance<ReaderBlock.Post>().filter { it.postId == old.postId }
    if (matches.size != 1) return null
    val next = matches.single()
    if (old != next) return null // Includes ordered nested body, quote, image/resource identity and metadata.
    val original = ReaderDocumentSession(origin, locator, ReaderPresentation.SCROLL).position
    if (original.precision != LocatorPrecision.EXACT) return null
    val rebound = locator.copy(document = target.identity, blockId = next.semanticBlockId(), chapterProgress = null, bookProgress = null)
    val resolved = ReaderDocumentSession(target, rebound, ReaderPresentation.SCROLL).position
    return resolved.locator.takeIf { resolved.precision == LocatorPrecision.EXACT }
}

/** One verification pass. Scrolling can reprioritize pending identities, not restart or duplicate work. */
fun prioritizedChapterIds(candidates: Collection<String>, visible: () -> Set<String>): Sequence<String> = sequence {
    val pending = candidates.toCollection(LinkedHashSet())
    while (pending.isNotEmpty()) {
        val id = visible().firstOrNull(pending::contains) ?: pending.first()
        pending.remove(id)
        yield(id)
    }
}
