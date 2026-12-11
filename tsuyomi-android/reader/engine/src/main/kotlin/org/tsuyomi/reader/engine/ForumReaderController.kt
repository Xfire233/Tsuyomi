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
import org.tsuyomi.shared.sourcecontract.ForumPageResult
import org.tsuyomi.shared.sourcecontract.ForumPostPresentation
import org.tsuyomi.shared.sourcecontract.ForumPageTarget
import org.tsuyomi.shared.sourcecontract.ForumReaderCapabilities
import org.tsuyomi.shared.sourcecontract.ForumReaderLimits
import org.tsuyomi.shared.sourcecontract.ForumReaderOperation
import org.tsuyomi.shared.sourcecontract.ForumReaderSource
import org.tsuyomi.shared.sourcecontract.ForumSourceLease
import org.tsuyomi.shared.sourcecontract.ForumThreadNavigation
import org.tsuyomi.shared.sourcecontract.ForumStoryBoundary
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

/** Stores retain [networkAdmission] for actual ancillary HTTP and invoke [commit] around the final atomic move. */
data class ForumCacheWriteFence(val lease: ForumSourceLease, val operationGeneration: Long,
    val documentGeneration: Long, val networkAdmission: suspend () -> Unit,
    val commit: suspend (suspend () -> Unit) -> Unit, val isCurrent: () -> Boolean)

/** Verifies the exact resources cached by this operation after its other dependencies read back. */
fun interface ForumResourceReadback {
    suspend fun verify(remainingMillis: Long)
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
    /** Cache validated resources and return the operation-bound final disk readback. */
    suspend fun cacheResources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence): ForumResourceReadback
    /** Read-only verification for previously cached resources without a current download readback. */
    suspend fun verifyResources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence)
}

data class ForumPageDependency(val physicalPage: Int, val contentId: String, val revision: String, val digest: String)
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
)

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
data class ForumReaderFailure(val kind: ForumFailureKind, val reason: String, val sourceFailure: SourceException? = null)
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
) {
    @Volatile
    var state = ForumReaderState(lease, source.capabilities, repliesEnabled = !source.capabilities.ownerMode)
        private set
    @Volatile
    private var generation = 0L
    private var displayGeneration = 0L
    @Volatile
    private var closed = false
    private var displayed: ReaderDocument? = null
    private var displayedLocator: ReaderLocator? = null
    private var preparedAdoption: Pair<VerifiedForumSpan, ReaderLocator>? = null
    private var pendingTailResume: ReaderLocator? = null
    private var boundaryAttempted = false
    private var storyOrigin: ForumReadingUnit? = null
    private val pages = LinkedHashMap<Int, ForumPageResult>(16, 0.75f, true)
    private val pageDigests = HashMap<Int, ForumPageDependency>()
    private var retainedBytes = 0L
    private val grantedLimits = source.limits
    private var adjacentPreload: AdjacentPreload? = null
    private var prefetchedSpan: VerifiedForumSpan? = null
    private val prefetchedPages = HashSet<Int>()
    private var mountedOfflineOnly = false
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
        var adjacentBody: AdjacentBody? = null
        val mountedDocumentGeneration = state.documentGeneration
        var bytes = 0L
        var posts = 0L
        val distinctPages = HashSet<Int>()
        val refreshedPages = HashSet<Int>()
        var boundaryRefreshed = false
        fun cacheFence(): ForumCacheWriteFence {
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
            }, isCurrent = current)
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
        state = next.copy(adoptionAvailable = !closed && !next.retired && !next.loading && currentLease() && adoptionTarget(next) != null)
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
        publish(state.copy(generation = selection, loading = true, failure = null, adoptionOffer = null))
        return operation
    }

    /** Cancels pending work without replacing physical content, progress or accepted catalogue evidence. */
    fun cancel() {
        if (closed) return
        generation++
        retirePrefetch()
        preparedAdoption = null
        val catalogue = if (state.catalogue is ForumCatalogueState.Building) {
            state.acceptedCatalogue?.let { ForumCatalogueState.Complete(it, true) } ?: ForumCatalogueState.Disabled
        } else state.catalogue
        publish(state.copy(generation = generation, loading = false, adoptionOffer = null, catalogue = catalogue))
    }
    fun close() {
        if (closed) return
        cancel()
        closed = true
        pages.clear(); pageDigests.clear(); retainedBytes = 0; displayed = null; displayedLocator = null
        prefetchedPages.clear()
        prefetchedSpan = null
        publish(state.copy(retired = true, controlsVisible = false, acceptedCatalogue = null,
            cachedOwnerEntries = emptySet(), catalogue = ForumCatalogueState.Disabled, adoptionOffer = null,
            storyBoundary = null, storyEnded = false))
    }

    /** Consumes the exact initial SDK response without issuing a second page-1 request. */
    suspend fun loadInitial(page: ForumPageResult, captured: ForumReaderOperation, allowUnresolvedRoot: Boolean = false,
        refresh: Boolean = false) {
        val operation = begin(limits.spanPages, offlineOnly = false, captured = captured, refresh = refresh)
        execute(operation) { loadInitial(operation, page, allowUnresolvedRoot, offlineOnly = false) }
    }

    private suspend fun loadInitial(operation: Operation, page: ForumPageResult, allowUnresolvedRoot: Boolean, offlineOnly: Boolean) {
        operation.charge(page)
        admit(page, ForumPageTarget.PhysicalPage(1))
        retainPage(page, dependency(page))
        if (!offlineOnly) { store.writePage(lease, page, operation.cacheFence()); operation.check() }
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
            val repliesEnabled = state.repliesEnabled || (targetPid != null && state.capabilities.repliesMode &&
                page.document.blocks.any { it is ReaderBlock.Post && it.postId == targetPid && it.authorId != lease.ownerId })
            val document = project(page, repliesEnabled)
            val routePostId = route.postId
            val candidate = when {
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
                resumedFrom = resume.takeIf { selected == null && !landAtEnd })
        }
    }

    /** For an explicitly evidenced post target, including targets whose physical page is not yet known. */
    suspend fun loadPost(pid: String, offlineOnly: Boolean = false) {
        val operation = begin(limits.spanPages, offlineOnly)
        execute(operation) {
            ensureBoundary(operation, offlineOnly)
            val boundary = state.storyBoundary
            val knownPage = pages.values.firstOrNull { page -> page.document.blocks.any { (it as ReaderBlock.Post).postId == pid } }?.physicalPage
                ?: state.acceptedCatalogue?.entries?.firstOrNull { it.candidate.startPid == pid }?.physicalPage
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
            val targetPost = page.document.blocks.first { (it as ReaderBlock.Post).postId == pid } as ReaderBlock.Post
            val repliesEnabled = state.repliesEnabled || targetPost.authorId != lease.ownerId && state.capabilities.repliesMode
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
            catalogue.entries.firstOrNull { it.candidate.startPid == nextPid }?.let { knownEntry(it) }
        } else null
        if (physical != null) {
            if (route == null || route.physicalPage > boundary.physicalPage || pages.containsKey(route.physicalPage)) return
        } else if (targetOwner?.physicalPage == null || targetOwner.physicalPage > boundary.physicalPage ||
            prefetchedSpan?.entryId == targetOwner.candidate.entryId) return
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
                    if (pages.containsKey(page.physicalPage)) prefetchedPages += page.physicalPage
                }
                prefetchedSpan = span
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

    suspend fun navigatePhysical(forward: Boolean, offlineOnly: Boolean = false, landAtEnd: Boolean = false) {
        val unit = state.unit as? ForumReadingUnit.Physical ?: return
        if (forward && state.storyEnded) { selectTrailingReplies(offlineOnly); return }
        val route = state.navigation?.adjacent(unit.selectedEntryId, forward) ?: return
        val target = if (adjacentPreload != null && forward && !offlineOnly) AdjacentTarget.Physical(route.physicalPage) else null
        val operation = begin(limits.spanPages, offlineOnly, target = target)
        execute(operation) {
            var nextRoute = route
            while (true) {
                operation.check()
                if (state.storyBoundary?.let { nextRoute.physicalPage > it.physicalPage } == true) {
                    loadTrailingReplies(nextRoute.physicalPage, targetPid = nextRoute.postId, offlineOnly = offlineOnly, landAtEnd = landAtEnd)
                    return@execute
                }
                if (operation.distinctPages.size >= operation.pageLimit) reject(ForumFailureKind.CAPPED, "operation-budget")
                val page = fetch(operation, ForumPageTarget.PhysicalPage(nextRoute.physicalPage), offlineOnly)
                if (!state.repliesEnabled && state.storyBoundary?.let { page.physicalPage < it.physicalPage } == true &&
                    page.document.blocks.none { (it as ReaderBlock.Post).authorId == lease.ownerId && hasBody(it) }) {
                    nextRoute = (if (forward) page.nextPhysicalPage?.let { page.navigation.canonical(it) }
                        else page.navigation.adjacent(nextRoute.entryId, false))
                        ?: reject(ForumFailureKind.INCOMPLETE, "owner-body-empty")
                    continue
                }
                val document = project(page, state.repliesEnabled)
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
            if (owner != null) {
                val span = resolveSpan(operation, requireNotNull(catalogue), owner.candidate.entryId, offlineOnly)
                document = span.document
                unit = ForumReadingUnit.OwnerChapter(owner.candidate.entryId, span)
                presentation = span.postPresentation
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
                document = project(page, state.repliesEnabled)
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
            mount(operation, document, locator, unit, navigation, cover, presentation)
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
        if (state.failure == null && !state.rootOnly && displayed == null) {
            state.acceptedCatalogue?.let { catalogue ->
                expectedGeneration = generation + 1
                selectOwner(chronology(catalogue).first().candidate.entryId, offlineOnly)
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

    private suspend fun admitCatalogue(operation: Operation, first: ForumPageResult) {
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
        val catalogue = VerifiedForumCatalogue(lease, catalogueFingerprint(entries, dependencies), Instant.now(), entries, dependencies)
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
        execute(operation) {
            val catalogue = state.acceptedCatalogue ?: reject(ForumFailureKind.STRUCTURAL, "no-accepted-catalogue")
            val span = resolveSpan(operation, catalogue, entryId, offlineOnly)
            val locator = when {
                landAtEnd -> locatorAtEnd(span.document)
                resume != null -> {
                    if (!resume.document.namesSameDocumentAs(span.document.identity)) reject(ForumFailureKind.INCOMPLETE, "owner-resume-identity")
                    val restored = if (resume.precision == LocatorPrecision.EXACT)
                        restoreExact(span.document, resume, "owner-resume-content-unavailable")
                    else restoreDegraded(span.document, resume, "owner-resume-content-unavailable")
                    restored.copy(capturedAt = resume.capturedAt)
                }
                else -> locatorAtPost(span.document, span.startPid)
            }
            mount(operation, span.document, locator, ForumReadingUnit.OwnerChapter(entryId, span), state.navigation, state.cover,
                span.postPresentation, resumedFrom = resume.takeUnless { landAtEnd })
        }
    }

    suspend fun navigateOwner(forward: Boolean, offlineOnly: Boolean = false, landAtEnd: Boolean = false) {
        val unit = state.unit as? ForumReadingUnit.OwnerChapter ?: return
        val entries = state.acceptedCatalogue?.let(::chronology) ?: return
        val index = entries.indexOfFirst { it.candidate.entryId == unit.entryId }
        val target = entries.getOrNull(index + if (forward) 1 else -1) ?: run {
            if (forward && state.storyEnded) selectTrailingReplies(offlineOnly)
            return
        }
        selectOwner(target.candidate.entryId, offlineOnly, landAtEnd = landAtEnd)
    }
    private fun isFinalCatalogueEntry(entryId: String): Boolean = state.acceptedCatalogue?.entries?.any {
        it.candidate.entryId == entryId && it.candidate.nextStartPid == null
    } == true

    private fun spanStoryEnded(span: VerifiedForumSpan): Boolean {
        if (state.storyBoundary?.endPid?.let { it in span.orderedOwnerPids } == true) return true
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
        resume: ReaderLocator? = null, landAtEnd: Boolean = false, refresh: Boolean = false, boundaryRefreshed: Boolean = false) {
        if (closed || !currentLease() || !state.capabilities.repliesMode) return
        if (state.unit !is ForumReadingUnit.TrailingReplies) storyOrigin = state.unit
        val operation = begin(limits.spanPages, offlineOnly, tailTarget = true, refresh = refresh)
        operation.boundaryRefreshed = boundaryRefreshed
        execute(operation) {
            if (operation.refreshData) ensureBoundary(operation, offlineOnly)
            val boundary = state.storyBoundary ?: reject(ForumFailureKind.INCOMPLETE, "story-boundary-unresolved")
            if (boundary.lease != lease) reject(ForumFailureKind.STALE, "tail-boundary-retired")
            val resumeBlockId = resume?.blockId
            // The logical replies ID is shared by every tail page; percentage and revision alone select none.
            if (resume != null && resumeBlockId == null) reject(ForumFailureKind.INCOMPLETE, "tail-resume-post-missing")
            val target = when {
                pageNumber != null -> ForumPageTarget.PhysicalPage(pageNumber)
                targetPid != null -> ForumPageTarget.Post(targetPid)
                resumeBlockId != null -> ForumPageTarget.Post(resumeBlockId)
                else -> ForumPageTarget.PhysicalPage(boundary.physicalPage)
            }
            var page = fetch(operation, target, offlineOnly)
            if (page.physicalPage < boundary.physicalPage) reject(ForumFailureKind.STALE, "tail-resume-before-boundary")
            var blocks = page.document.blocks
            if (page.physicalPage == boundary.physicalPage) {
                val end = chronologicalIndex(page, boundary.endPid)
                if (end < 0 || (page.chronologicalPosts[end] as ReaderBlock.Post).authorId != lease.ownerId) reject(ForumFailureKind.STALE, "tail-boundary-changed")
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
                title = "后续回复", blocks = blocks, anchors = page.document.anchors.filterValues { it.blockId in ids }, kind = ReaderDocumentKind.THREAD_PAGE)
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
                state.cover, page.postPresentation, repliesEnabled = true, resumedFrom = resume.takeUnless { landAtEnd })
            pendingTailResume = null
        }
    }

    suspend fun navigateTrailingReplies(forward: Boolean, offlineOnly: Boolean = false, landAtEnd: Boolean = false) {
        val unit = state.unit as? ForumReadingUnit.TrailingReplies ?: return
        val page = pages[unit.page] ?: return
        if (forward) {
            page.nextPhysicalPage?.let { loadTrailingReplies(it, offlineOnly = offlineOnly) }
        } else if (unit.page > unit.boundary.physicalPage &&
            (unit.page - 1 != unit.boundary.physicalPage ||
                (pages[unit.boundary.physicalPage]?.chronologicalPosts?.lastOrNull() as? ReaderBlock.Post)?.postId != unit.boundary.endPid)) {
            loadTrailingReplies(unit.page - 1, offlineOnly = offlineOnly, landAtEnd = landAtEnd)
        } else {
            when (val origin = storyOrigin) {
                is ForumReadingUnit.OwnerChapter -> selectOwner(origin.entryId, offlineOnly, landAtEnd = landAtEnd)
                else -> loadPhysical(physicalPage = unit.boundary.physicalPage, offlineOnly = offlineOnly, landAtEnd = landAtEnd)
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

    /** Modes are independent of catalogue discovery. Exact PID/body mappings alone preserve exact position. */
    suspend fun setRepliesEnabled(enabled: Boolean, offlineOnly: Boolean = false) {
        if (enabled == state.repliesEnabled) return
        val origin = displayed ?: state.document ?: return
        val locator = displayedLocator ?: state.locator
        val unit = state.unit
        val operation = begin(limits.spanPages, offlineOnly)
        execute(operation) {
            if (if (enabled) !state.capabilities.repliesMode else !state.capabilities.ownerMode) {
                reject(ForumFailureKind.STRUCTURAL, "content-mode-not-granted")
            }
            if (state.rootOnly) {
                mount(operation, origin, locator, requireNotNull(unit), state.navigation, state.cover,
                    state.postPresentation, repliesEnabled = enabled, rootOnly = true)
                return@execute
            }
            val page = when (unit) {
                is ForumReadingUnit.Physical -> fetch(operation, ForumPageTarget.PhysicalPage(unit.page), offlineOnly)
                is ForumReadingUnit.OwnerChapter -> {
                    val pid = locator?.let { postForLocator(origin, it)?.postId }
                        ?: if (locator == null) unit.span.startPid else reject(ForumFailureKind.INCOMPLETE, "mode-post-unresolved")
                    fetch(operation, ForumPageTarget.Post(pid), offlineOnly)
                }
                is ForumReadingUnit.TrailingReplies -> reject(ForumFailureKind.INCOMPLETE, "tail-mode-change-requires-story-navigation")
                null -> reject(ForumFailureKind.STRUCTURAL, "no-reading-unit")
            }
            val target = project(page, enabled)
            val mapped = locator?.let { mapExact(origin, it, target) }
            if (locator != null && mapped == null) reject(ForumFailureKind.INCOMPLETE, "mode-location-unavailable")
            val route = page.navigation.canonical(page.physicalPage) ?: reject(ForumFailureKind.STRUCTURAL, "missing-route")
            operation.check()
            mount(operation, target, mapped, ForumReadingUnit.Physical(page.physicalPage, route.entryId), page.navigation, page.coverEvidence, page.postPresentation, repliesEnabled = enabled)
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
            displayGeneration++
            preparedAdoption = null
            displayed = document
            displayedLocator = locator.takeIf { precision == LocatorPrecision.EXACT }
            publish(state.copy(locator = locator, locationPrecision = precision, adoptionOffer = null))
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
            val mapped = mapExact(origin, locator, span.document)
                ?: reject(ForumFailureKind.INCOMPLETE, "adoption-mapping-unavailable")
            operation.check()
            if (displayGeneration != display || state.documentGeneration != documentGeneration || displayed != origin) throw RetiredForumOperation()
            operation.commit {
                if (displayGeneration != display || state.documentGeneration != documentGeneration || displayed != origin) throw RetiredForumOperation()
                preparedAdoption = span to mapped
                publish(state.copy(loading = false, adoptionOffer = ForumAdoptionOffer(UUID.randomUUID().toString(), span.catalogueFingerprint,
                    documentGeneration, display, entry.candidate.entryId, span.document.title)))
            }
        }
    }

    private fun adoptionTarget(candidate: ForumReaderState): VerifiedForumEntry? {
        if (!candidate.catalogueEnabled || candidate.repliesEnabled || candidate.locationPrecision != LocatorPrecision.EXACT) return null
        val physical = candidate.unit as? ForumReadingUnit.Physical ?: return null
        val locator = displayedLocator ?: return null
        if (displayed != candidate.document) return null
        val catalogue = candidate.acceptedCatalogue ?: return null
        val evidence = pages[physical.page] ?: return null
        if (lease.verifierVersion == 3 && evidence.postOrder == null) return null
        val post = evidence.document.blocks.firstOrNull { it.semanticBlockId() == locator.blockId } as? ReaderBlock.Post ?: return null
        val postIndex = chronologicalIndex(evidence, post.postId)
        if (postIndex < 0) return null
        var target: VerifiedForumEntry? = null
        for (entry in catalogue.entries) {
            val resolved = knownEntry(entry) ?: continue
            val startPage = resolved.physicalPage ?: continue
            val startIndex = resolved.postIndex ?: continue
            if (compareLocation(startPage, startIndex, physical.page, postIndex) > 0) continue
            if (startPage == physical.page && startIndex == postIndex) return entry
            val next = entry.candidate.nextStartPid?.let { pid -> catalogue.entries.firstOrNull { it.candidate.startPid == pid } }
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

    fun dismissFailure() { if (!closed) publish(state.copy(failure = null)) }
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
        val (span, locator) = prepared
        if (span.dependencies.any { expected -> pages[expected.physicalPage]?.let(::dependency) != expected }) return false
        generation++
        preparedAdoption = null
        displayed = null; displayedLocator = null
        publish(state.copy(generation = generation, documentGeneration = state.documentGeneration + 1,
            document = span.document, locator = locator, resumedFrom = null, locationPrecision = LocatorPrecision.UNAVAILABLE,
            unit = ForumReadingUnit.OwnerChapter(offer.entryId, span),
            postPresentation = span.postPresentation,
            storyEnded = spanStoryEnded(span),
            loading = false, failure = null, adoptionOffer = null))
        return true
    }

    /** Physical Detail rows use the same admitted page and story projection as mounted reading. */
    suspend fun cachePhysical(entryId: String): Boolean = physicalCache(entryId, download = true)
    suspend fun isPhysicalCached(entryId: String): Boolean = physicalCache(entryId, download = false)

    private suspend fun physicalCache(entryId: String, download: Boolean): Boolean {
        val operation = begin(limits.spanPages, offlineOnly = !download)
        var complete = false
        execute(operation) {
            ensureBoundary(operation, offlineOnly = !download)
            val boundary = state.storyBoundary ?: reject(ForumFailureKind.INCOMPLETE, "story-boundary-unresolved")
            val route = state.navigation?.entry(entryId) ?: reject(ForumFailureKind.STRUCTURAL, "unknown-route")
            // A directory selection never carries the Reader session's tail confirmation.
            if (route.physicalPage > boundary.physicalPage) reject(ForumFailureKind.INCOMPLETE, "unconfirmed-tail-target")
            val target = route.postId?.let { ForumPageTarget.Post(it) } ?: ForumPageTarget.PhysicalPage(route.physicalPage)
            val page = fetch(operation, target, offlineOnly = !download)
            if (page.physicalPage != route.physicalPage) reject(ForumFailureKind.STRUCTURAL, "direct-route-page")
            val replies = state.repliesEnabled || route.postId?.let { pid -> state.capabilities.repliesMode &&
                page.document.blocks.any { it is ReaderBlock.Post && it.postId == pid && it.authorId != lease.ownerId } } == true
            val readable = project(page, replies)
            if (route.postId != null && readable.blocks.none { (it as ReaderBlock.Post).postId == route.postId }) {
                reject(ForumFailureKind.INCOMPLETE, "unconfirmed-tail-target")
            }
            val document = if (state.capabilities.repliesMode && !replies) project(page, true) else readable
            val posts = document.blocks.mapTo(HashSet()) { (it as ReaderBlock.Post).postId }
            val images = cacheImages(document, page.postPresentation.filter { it.postId in posts })
            val readback = if (download) store.cacheResources(lease, images, operation.remainingMillis(), operation.cacheFence()) else null
            verifyOfflinePrerequisites(operation)
            verifyCachedDependencies(operation, listOf(dependency(page)))
            if (readback != null) readback.verify(operation.remainingMillis())
            else store.verifyResources(lease, images, operation.remainingMillis(), operation.cacheFence())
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
            val images = cacheImages(span.document, span.postPresentation)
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
                    verifyCachedDependencies(operation, previous.dependencies)
                    store.verifyResources(lease, cacheImages(previous.document, previous.postPresentation), operation.remainingMillis(), operation.cacheFence())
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

    private suspend fun verifyCachedDependencies(operation: Operation, dependencies: List<ForumPageDependency>) {
        for (expected in dependencies) {
            val page = store.readPage(lease, expected.physicalPage)
            operation.check()
            if (page == null) reject(ForumFailureKind.OFFLINE_MISSING, "page-cache-miss")
            admit(page, ForumPageTarget.PhysicalPage(expected.physicalPage))
            if (dependency(page) != expected) reject(ForumFailureKind.STALE, "page-cache-dependency")
        }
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

    private suspend fun fetch(operation: Operation, target: ForumPageTarget, offlineOnly: Boolean, refresh: Boolean = false,
        requireBoundary: Boolean = true, requirePostOrder: Boolean = false): ForumPageResult {
        operation.check()
        if (operation.stagedPages != null && (target !is ForumPageTarget.PhysicalPage ||
                state.storyBoundary?.let { target.page > it.physicalPage } != false))
            reject(ForumFailureKind.INCOMPLETE, "preload-outside-story")
        if (!operation.tailTarget && requireBoundary) ensureBoundary(operation, offlineOnly)
        val cachedPage = when (target) {
            is ForumPageTarget.PhysicalPage -> target.page
            is ForumPageTarget.Post -> pages.values.firstOrNull { page -> page.document.blocks.any { (it as ReaderBlock.Post).postId == target.pid } }?.physicalPage
                ?: state.acceptedCatalogue?.entries?.firstOrNull { it.candidate.startPid == target.pid }?.physicalPage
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
                operation.stagedPages?.put(cachedPage, cached)
                if (operation.stagedPages == null && cachedPage in prefetchedPages) {
                    store.writePage(lease, cached, operation.cacheFence())
                    operation.check()
                    prefetchedPages.remove(cachedPage)
                }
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
        retainPage(page, admittedDependency)
        if (!offlineOnly && page !== storedPage) { store.writePage(lease, page, operation.cacheFence()); operation.check() }
        return page
    }

    private fun admit(page: ForumPageResult, target: ForumPageTarget) {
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
        val route = page.navigation.canonical(page.physicalPage)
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
            if (posts.none { it.postId == presentation.postId }) reject(ForumFailureKind.STRUCTURAL, "decoration-post")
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

    private fun project(page: ForumPageResult, replies: Boolean): ReaderDocument {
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
        val blocks = if (replies) story else story.filter { (it as ReaderBlock.Post).authorId == lease.ownerId }
        if (blocks.isEmpty() || blocks.none(::hasBody)) reject(ForumFailureKind.INCOMPLETE, "owner-body-empty")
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
        chronology(catalogue)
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

    private suspend fun resolveSpan(operation: Operation, accepted: VerifiedForumCatalogue, entryId: String, offlineOnly: Boolean): VerifiedForumSpan {
        var catalogue = accepted
        if (lease.verifierVersion == 3 && pages[1]?.postOrder == null) {
            if (operation.preload != null) reject(ForumFailureKind.INCOMPLETE, "preload-catalogue-order-unavailable")
            val first = fetch(operation, ForumPageTarget.PhysicalPage(1), offlineOnly,
                requireBoundary = false, requirePostOrder = true)
            admitCatalogue(operation, first)
            catalogue = state.acceptedCatalogue ?: reject(ForumFailureKind.INCOMPLETE, "candidate-discovery")
        }
        val acquired = operation.adjacentBody?.takeIf { it.span != null }
        if (!offlineOnly && !operation.refreshData && operation.stagedPages == null) (acquired?.span ?: prefetchedSpan)?.takeIf { span ->
            span.lease == lease && span.catalogueFingerprint == catalogue.fingerprint && span.entryId == entryId &&
                span.dependencies.all { expected ->
                    val retained = pages[expected.physicalPage]
                    val page = acquired?.pages?.get(expected.physicalPage) ?: retained
                    page?.let(::dependency) == expected && (retained == null || dependency(retained) == expected)
                }
        }?.let { span ->
            for (expected in span.dependencies) {
                operation.check()
                val page = requireNotNull(acquired?.pages?.get(expected.physicalPage) ?: pages[expected.physicalPage])
                operation.charge(page)
                val needsRetention = pages[expected.physicalPage] !== page
                if (needsRetention || expected.physicalPage in prefetchedPages) {
                    store.writePage(lease, page, operation.cacheFence())
                    operation.check()
                    if (needsRetention) retainPage(page, expected)
                    prefetchedPages.remove(expected.physicalPage)
                }
            }
            store.writeSpan(lease, span, operation.cacheFence())
            operation.check()
            if (acquired == null) prefetchedSpan = null
            return span
        }
        verifyCatalogueShape(catalogue)
        val start = catalogue.entries.firstOrNull { it.candidate.entryId == entryId }
            ?: reject(ForumFailureKind.STRUCTURAL, "unknown-owner-entry")
        val end = start.candidate.nextStartPid?.let { pid -> catalogue.entries.single { it.candidate.startPid == pid } }
        val unexpectedLaterStarts = if (end == null) emptySet() else catalogue.entries.asSequence()
            .filter { it.candidate.displayOrder > start.candidate.displayOrder && it.candidate.startPid != end.candidate.startPid }
            .mapTo(HashSet()) { it.candidate.startPid }
        val stored = if (operation.refreshData) null else store.readSpan(lease, catalogue.fingerprint, entryId)
        operation.check()
        if (offlineOnly && stored == null) reject(ForumFailureKind.OFFLINE_MISSING, "span-cache-miss")
        val startPage = resolveStart(operation, start, offlineOnly, stored?.dependencies?.firstOrNull()?.physicalPage)
        val startPost = startPage.document.blocks.first { (it as ReaderBlock.Post).postId == start.candidate.startPid } as ReaderBlock.Post
        val chapterAuthorId = startPost.authorId
        val contiguousFinalChapter = chapterAuthorId != lease.ownerId && end == null
        if (!contiguousFinalChapter && (end == null || operation.refreshData)) ensureBoundary(operation, offlineOnly)
        else if (offlineOnly) ensureBoundary(operation, offlineOnly = true, allowMissing = true)
        val storyEnd = if (end == null && !contiguousFinalChapter) state.storyBoundary
            ?: reject(ForumFailureKind.INCOMPLETE, "story-boundary-unresolved") else null
        val storyLimit = if (chapterAuthorId == lease.ownerId) state.storyBoundary else null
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
                currentPage = fetch(operation, ForumPageTarget.PhysicalPage(nextPage), offlineOnly,
                    requireBoundary = end == null && !contiguousFinalChapter, requirePostOrder = requiresOrder)
            }
        }
        if (!foundStart || ownerPosts.isEmpty() || !foundEnd && !terminal) reject(ForumFailureKind.INCOMPLETE, "incomplete-span")
        for (presentation in ownerPresentation) {
            presentation.avatarUrl?.let {
                if (!spanBlockIds.add(forumDecorationImageId(presentation.postId))) reject(ForumFailureKind.STRUCTURAL, "span-decoration-slot")
            }
            fun checkImageSlots(block: ReaderBlock) {
                when (block) {
                    is ReaderBlock.Image -> if (!spanBlockIds.add(forumDecorationImageId(presentation.postId, block.blockId))) reject(ForumFailureKind.STRUCTURAL, "span-decoration-slot")
                    is ReaderBlock.Listing -> block.items.forEach { item -> item.blocks.forEach(::checkImageSlots) }
                    is ReaderBlock.Note -> block.blocks.forEach(::checkImageSlots)
                    else -> Unit
                }
            }
            presentation.signature?.forEach(::checkImageSlots)
        }
        val sameStoredBody = stored != null && stored.dependencies == dependencies && stored.document.blocks == ownerPosts &&
            stored.document.anchors == spanAnchors && stored.postPresentation == ownerPresentation
        val revision = stored?.document?.identity?.revision?.takeIf { sameStoredBody }
            ?: hash(listOf("source-order-span", catalogue.fingerprint, entryId, storyEnd?.endPid.orEmpty(), storyEnd?.kind?.name.orEmpty()) + dependencies.map { it.digest })
        val complete = end == null || declaredEndFound
        val document = ReaderDocument(DocumentIdentity(lease.book, ownerContentId(entryId), revision), start.candidate.label,
            ownerPosts, anchors = spanAnchors, kind = if (complete) ReaderDocumentKind.CHAPTER else ReaderDocumentKind.THREAD_PAGE)
        val span = VerifiedForumSpan(lease, catalogue.fingerprint, entryId, start.candidate.startPid,
            end?.candidate?.startPid?.takeIf { declaredEndFound },
            ownerPosts.map { it.postId }, dependencies, document, ownerPresentation)
        if (offlineOnly && stored != null && stored != span) reject(ForumFailureKind.STALE, "cached-span-dependencies")
        operation.check()
        if (!offlineOnly && operation.stagedPages == null && stored != span) { store.writeSpan(lease, span, operation.cacheFence()); operation.check() }
        return span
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

    private fun knownEntry(entry: VerifiedForumEntry, requireBody: Boolean = true): VerifiedForumEntry? {
        for (page in pages.values) {
            if (!page.pageComplete) continue
            if (lease.verifierVersion == 3 && page.postOrder == null) continue
            val index = chronologicalIndex(page, entry.candidate.startPid)
            val post = page.chronologicalPosts.getOrNull(index) as? ReaderBlock.Post ?: continue
            if (requireBody && !post.blocks.any(::hasBody)) return null
            return entry.copy(physicalPage = page.physicalPage, contentId = page.document.identity.contentId, postIndex = index)
        }
        return null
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
        repliesEnabled: Boolean = state.repliesEnabled, rootOnly: Boolean = false, resumedFrom: ReaderLocator? = null) {
        operation.check()
        operation.commit {
            val admittedNavigation = mergeNavigation(navigation)
            displayed = null; displayedLocator = null
            mountedOfflineOnly = operation.offlineOnly
            publish(state.copy(documentGeneration = state.documentGeneration + 1, document = document, locator = locator,
                resumedFrom = resumedFrom, locationPrecision = LocatorPrecision.UNAVAILABLE, unit = unit,
                rootOnly = rootOnly,
                navigation = admittedNavigation, loading = false, failure = null, adoptionOffer = null, cover = cover,
                storyEnded = unit !is ForumReadingUnit.TrailingReplies && state.storyBoundary?.let { boundary ->
                    document.blocks.any { (it as? ReaderBlock.Post)?.postId == boundary.endPid }
                } == true || unit is ForumReadingUnit.OwnerChapter && spanStoryEnded(unit.span),
                tailResumePending = state.tailResumePending && unit !is ForumReadingUnit.TrailingReplies,
                postPresentation = postPresentation.filter { decoration -> document.blocks.any { (it as? ReaderBlock.Post)?.postId == decoration.postId } },
                repliesEnabled = repliesEnabled && unit !is ForumReadingUnit.OwnerChapter))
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
            operation.expired() -> ForumReaderFailure(ForumFailureKind.CAPPED, "deadline")
            else -> failure
        }
        if (effective.kind == ForumFailureKind.STRUCTURAL || effective.kind == ForumFailureKind.STALE) {
            for (page in operation.distinctPages) {
                pages.remove(page)?.let { retainedBytes -= it.normalizedBytes }
                pageDigests.remove(page)
                prefetchedPages.remove(page)
            }
        }
        val retained = state.acceptedCatalogue.takeIf { current && (effective.kind == ForumFailureKind.TRANSIENT || effective.kind == ForumFailureKind.OFFLINE_MISSING) }
        val invalidBoundary = !current || when (effective.reason) {
            "story-boundary-identity", "story-boundary-pid-missing", "story-boundary-changed",
            "tail-boundary-retired", "tail-boundary-changed" -> true
            else -> false
        }
        publish(state.copy(loading = false, failure = effective, adoptionOffer = null,
            storyBoundary = state.storyBoundary.takeUnless { invalidBoundary },
            storyEnded = state.storyEnded && !invalidBoundary,
            acceptedCatalogue = if (!current || catalogueBuild) retained else state.acceptedCatalogue,
            cachedOwnerEntries = if (!current || catalogueBuild && retained == null) emptySet() else state.cachedOwnerEntries,
            catalogue = if (!current || catalogueBuild) ForumCatalogueState.Failed(effective, retained) else state.catalogue))
    }

    private fun retainPage(page: ForumPageResult, evidence: ForumPageDependency) {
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
    fun finish(): String = digest.digest().joinToString("") { "%02x".format(it) }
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
private fun chronology(catalogue: VerifiedForumCatalogue): List<VerifiedForumEntry> {
    val byStart = catalogue.entries.associateBy { it.candidate.startPid }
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
    return digest.digest().joinToString("") { "%02x".format(it) }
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
