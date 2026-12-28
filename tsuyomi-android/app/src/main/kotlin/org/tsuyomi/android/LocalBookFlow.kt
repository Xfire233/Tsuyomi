/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.security.MessageDigest
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.publication.ParsedPublication
import org.tsuyomi.core.publication.PublicationDeleteStatus
import org.tsuyomi.core.publication.PublicationParseResult
import org.tsuyomi.core.publication.PublicationTocEntry
import org.tsuyomi.feature.book.DetailLocalState
import org.tsuyomi.feature.book.DetailMutationOperation
import org.tsuyomi.feature.book.DetailMutationPhase
import org.tsuyomi.feature.book.DetailMutationStatus
import org.tsuyomi.feature.reader.precomputeReaderLayoutItems
import org.tsuyomi.reader.engine.ReaderDocumentSession
import org.tsuyomi.reader.engine.ReaderPresentation
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.ReaderDocumentPresentation
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.canonicalAnchorText
import org.tsuyomi.shared.sourcecontract.targetForAnchor
import org.tsuyomi.reader.engine.ReaderAdjacentNavigation
import org.tsuyomi.shared.sourcecontract.MAX_READER_NESTED_BLOCKS
import org.tsuyomi.shared.sourcecontract.nestedBlocks

/** One host publication session across canonical Detail and Reader, independent of installed sources. */
internal class LocalBookFlow(
    private val application: TsuyomiApplication,
    private val saved: SavedStateHandle,
) : ViewModel() {
    private val repository get() = application.libraryRepository
    private val publications get() = application.localPublications
    private val images = PublicationImages(publications)
    private var handle: PublicationParseHandle? = null
    private var work: Job? = null
    private var generation = 0L
    private var sessionScope: CoroutineScope? = null
    var onShelfChange: ((BookIdentity, ShelfChange) -> Unit)? = null
    var lifecycleOwner by mutableStateOf<LocalPublicationManager.LocalOwner?>(null)
        private set
    var admittedRouteEntryId by mutableStateOf<String?>(null)
        private set
    var routeInvalidationGeneration by mutableLongStateOf(0L)
        private set
    var identity by mutableStateOf<BookIdentity.Local?>(null)
        private set
    var book by mutableStateOf<LibraryBook?>(null)
        private set
    var entry by mutableStateOf<LibraryEntry?>(null)
        private set
    private var catalogLoaded by mutableStateOf(false)
    var publication by mutableStateOf<ParsedPublication?>(null)
        private set
    var document by mutableStateOf<ReaderDocument?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    var status by mutableStateOf<String?>(null)
        private set
    var restoredLocator by mutableStateOf<ReaderLocator?>(null)
        private set
    var documentGeneration by mutableLongStateOf(0L)
        private set
    var imageGeneration by mutableLongStateOf(0L)
        private set
    var restorationGeneration by mutableLongStateOf(0L)
        private set
    var catalogGeneration by mutableLongStateOf(0L)
        private set
    var completedContentIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var bookmarks by mutableStateOf<List<ReaderLocator>>(emptyList())
        private set
    var mutation by mutableStateOf<DetailMutationStatus?>(null)
        private set
    val imageStates get() = images.states
    var navigationTargets by mutableStateOf<List<ReaderNavigationTarget>>(emptyList())
        private set
    private var navigationFragments: Map<String, String> = emptyMap()
    private var documentBlockIndices: Map<String, Int> = emptyMap()
    private var requestedReaderContent: String? = null
    private var requestedReaderLocator: ReaderLocator? = null
    private var requestedReaderFragment: String? = null
    private var requestedReaderStart = false
    private var requestedReaderEnd = false
    private var requestedReaderAdjacent = false
    private var mountedBoundaryLocator: ReaderLocator? = null
    private val segmentDocuments = java.util.TreeMap<Int, ReaderDocument>()
    private var windowLeadingSkip = 0
    var loadedSegmentRange by mutableStateOf<IntRange?>(null)
        private set
    private var visibleSegmentLocator: ReaderLocator? = null
    val dualPageLeadingSkip: Int get() = windowLeadingSkip
    private var requestedSegment: Int? = null
    private var requestedPassiveSegment = false
    val segmentedContent: Boolean get() = publication?.sectionSegments?.isNotEmpty() == true
    val chapterContentComplete: Boolean get() = !segmentedContent ||
        (loadedSegmentRange?.first == 0 && loadedSegmentRange?.last == publication!!.sectionSegments.lastIndex)
    val chapterCompletionEnabled: Boolean get() = !segmentedContent ||
        loadedSegmentRange?.last == publication!!.sectionSegments.lastIndex
    val adjacentSegments: ReaderAdjacentNavigation?
        get() {
            val parsed = publication ?: return null
            val range = loadedSegmentRange ?: return null
            if (parsed.sectionSegments.isEmpty()) return null
            return ReaderAdjacentNavigation(range.first > 0, range.last < parsed.sectionSegments.lastIndex,
                scrollContinuationEnabled = true, onNavigate = { forward, end -> continueSegment(forward, end) })
        }

    /** Resolve display identity from the admitted plan and mounted anchors, never the window index. */
    fun contentPositionLabel(locator: ReaderLocator, owner: LocalPublicationManager.LocalOwner?, expectedDocument: ReaderDocument?): String? {
        val current = document ?: return null
        if (!isCurrentOwner(owner) || expectedDocument !== current || locator.document != current.identity) return null
        val parsed = publication ?: return null
        val segment = parsed.segmentForTarget(blockId = locator.blockId) ?: return null
        val currentBlock = documentBlockIndices[locator.blockId] ?: return null
        val currentOffset = locator.characterOffset ?: 0
        var title: String? = null
        var bestBlock = -1
        var bestOffset = -1
        fun consider(target: PublicationTocEntry) {
            if (!target.titleIsAuthored || target.contentId != current.identity.contentId) return
            val targetSegment = target.fragment?.let { parsed.segmentForTarget(fragment = it) } ?: if (target.fragment == null) 0 else return
            if (targetSegment != segment) return
            val anchor = target.fragment?.let(current::targetForAnchor)
            val block = if (target.fragment == null) documentBlockIndices[segmentDocuments[0]?.blocks?.firstOrNull()?.blockId]
                else documentBlockIndices[anchor?.blockId]
            if (block == null) return
            val offset = anchor?.codePointOffset ?: 0
            if ((block < currentBlock || block == currentBlock && offset <= currentOffset) &&
                (block > bestBlock || block == bestBlock && offset > bestOffset)) {
                title = target.title
                bestBlock = block
                bestOffset = offset
            }
        }
        fun visit(entries: List<PublicationTocEntry>) {
            for (target in entries) {
                consider(target)
                visit(target.children)
            }
        }
        visit(parsed.tableOfContents)
        return title ?: application.getString(R.string.publication_reader_segment_position, parsed.sectionSegments[segment].ordinal + 1)
    }

    /** Settled native positions request only the immediately needed neighboring segment. */
    fun observeSegment(locator: ReaderLocator, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner, expectedDocument: ReaderDocument? = document) {
        if (!isCurrentOwner(owner) || expectedDocument !== document || locator.document != document?.identity || !segmentedContent) return
        visibleSegmentLocator = locator
        if (loading || failure != null) return
        val current = document ?: return
        val index = documentBlockIndices[locator.blockId] ?: return
        val range = loadedSegmentRange ?: return
        val parsed = publication ?: return
        val target = when {
            index == current.blocks.lastIndex && range.last < parsed.sectionSegments.lastIndex -> range.last + 1
            else -> return
        }
        read(current.identity.contentId, locator, owner = owner, segmentRequest = target, passiveSegment = true)
    }

    private fun continueSegment(forward: Boolean, end: Boolean) {
        val parsed = publication ?: return
        val range = loadedSegmentRange ?: return
        val target = if (forward) range.last + 1 else range.first - 1
        val segment = parsed.sectionSegments.getOrNull(target) ?: return
        read(segment.contentId, fragment = if (end) null else segment.startAnchor,
            sectionStart = !end, sectionEnd = end, adjacentBoundary = true, segmentRequest = target)
    }

    val navigationFragment: String?
        get() {
            val locator = entry?.progress?.locator ?: restoredLocator ?: return null
            val current = document ?: return navigationFragments[locator.blockId]
            if (!locator.document.namesSameDocumentAs(current.identity)) return null
            val currentBlock = documentBlockIndices[locator.blockId] ?: return null
            val currentOffset = locator.characterOffset ?: 0
            var bestBlock = -1
            var bestOffset = -1
            var fragment: String? = null
            for (target in navigationTargets) {
                if (target.contentId != current.identity.contentId) continue
                val anchor = target.fragment?.let(current::targetForAnchor)
                val block = if (target.fragment == null) 0 else documentBlockIndices[anchor?.blockId] ?: continue
                val offset = anchor?.codePointOffset ?: 0
                if ((block < currentBlock || block == currentBlock && offset <= currentOffset) &&
                    (block > bestBlock || block == bestBlock && offset > bestOffset)) {
                    bestBlock = block
                    bestOffset = offset
                    fragment = target.fragment
                }
            }
            return fragment
        }
    val localState: DetailLocalState
        get() = DetailLocalState(
            inLibrary = entry?.localMembership == true,
            rating = entry?.rating,
            localTags = entry?.localTags?.toList().orEmpty(),
            localTagsEditable = entry != null,
            readLater = if (catalogLoaded) entry?.readLater == true else null,
            progressChapterId = entry?.progress?.locator?.document?.contentId,
            progressChapterFraction = entry?.progress?.locator?.chapterProgress,
            progressFragment = navigationFragment,
            completedChapterIds = completedContentIds,
        )
    val coverState: CoverUiState
        get() = images.states[CoverKey] ?: CoverUiState.Fallback(FallbackSpec(book?.title ?: application.getString(R.string.publication_unknown_file), null))

    fun admitActiveRoute(entryId: String, publicationId: String): Boolean {
        if (identity?.publicationId == publicationId && isCurrentOwner(lifecycleOwner) &&
            publication?.publicationId == publicationId) {
            admittedRouteEntryId = entryId
            return true
        }
        return false
    }

    /** Revalidate restored routes against retained metadata, not original-byte availability. */
    suspend fun admitRoute(entryId: String, publicationId: String): Boolean {
        if (admittedRouteEntryId != entryId) admittedRouteEntryId = null
        val target = BookIdentity.Local(publicationId)
        val retained = try {
            publications.localBook(target)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            close(retainRoute = true)
            identity = target
            book = null
            entry = null
            failure = application.getString(R.string.publication_storage_failure)
            admittedRouteEntryId = entryId
            return true
        }
        if (retained == null) {
            admittedRouteEntryId = null
            close()
            return false
        }
        val pending = open(publicationId)
        if (identity == target) admittedRouteEntryId = entryId
        pending?.join()
        currentCoroutineContext().ensureActive()
        return true
    }

    fun open(publicationId: String, force: Boolean = false): Job? {
        val target = BookIdentity.Local(publicationId)
        if (!force && identity == target && isCurrentOwner(lifecycleOwner) && (publication != null || loading)) return work
        val previous = work
        val previousOwner = lifecycleOwner
        val previousHandle = handle
        sessionScope?.cancel()
        previous?.cancel()
        lifecycleOwner = null
        handle = null
        val sessionJob = SupervisorJob(viewModelScope.coroutineContext.job)
        val scope = CoroutineScope(viewModelScope.coroutineContext + sessionJob)
        sessionScope = scope
        val token = ++generation
        identity = target
        book = null
        entry = null
        catalogLoaded = false
        clearReader()
        restoredLocator = null
        mountedBoundaryLocator = null
        requestedReaderContent = null
        requestedReaderLocator = null
        requestedReaderFragment = null
        requestedReaderStart = false
        requestedReaderEnd = false
        requestedReaderAdjacent = false
        bookmarks = emptyList()
        completedContentIds = emptySet()
        documentGeneration++
        failure = null
        status = null
        loading = true
        mutation = null
        work = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var pending: PublicationParseHandle? = null
            var registered: LocalPublicationManager.LocalOwner? = null
            try {
                previous?.join()
                previousOwner?.let { publications.releaseLocalOwner(it) }
                withContext(Dispatchers.IO) { previousHandle?.close() }
                publications.recover()
                registered = publications.registerLocalOwner(target, sessionJob, ::retireLocalOwner)
                sessionJob.ensureActive()
                if (token != generation) return@launch
                lifecycleOwner = registered
                val stored = checkNotNull(registered).book
                val metadata = checkNotNull(stored.localPublication)
                if (token != generation) return@launch
                book = stored
                if (!metadata.originalAvailable) {
                    refreshCatalog(target, registered)
                    if (token == generation) failure = application.getString(R.string.publication_original_missing)
                    return@launch
                }
                val context = currentCoroutineContext()
                // Detail can use the local catalogue while the original is opening, even if parsing fails.
                val catalog = scope.async { refreshCatalog(target, registered) }
                try {
                    pending = publications.openPublication(stored)
                    context.ensureActive()
                } finally {
                    catalog.await()
                }
                val parsed = (checkNotNull(pending).result as? PublicationParseResult.Ready)?.publication
                    ?: throw IOException("Saved text normalization is unavailable")
                if (token != generation) return@launch
                navigationFragments = if (parsed.presentation == ReaderDocumentPresentation.FIXED_IMAGE) {
                    parsed.sections.single().anchors.filterKeys { it.startsWith("page:") }
                        .entries.associate { it.value.blockId to it.key }
                } else emptyMap()
                navigationTargets = buildList {
                    val representedSections = HashSet<String>()
                    val fixedAnchors = if (parsed.presentation == ReaderDocumentPresentation.FIXED_IMAGE) parsed.sections.single().anchors else emptyMap()
                    fun append(entries: List<PublicationTocEntry>, parentTitle: String?) {
                        for (row in entries) {
                            val page = row.fragment?.let { fixedAnchors[it]?.blockId }?.let(navigationFragments::get) ?: row.fragment
                            add(ReaderNavigationTarget(row.contentId, row.title, parentTitle, page))
                            representedSections += row.contentId
                            append(row.children, row.title)
                        }
                    }
                    append(parsed.tableOfContents, null)
                    for (section in parsed.sections) {
                        if (section.contentId !in representedSections) add(ReaderNavigationTarget(section.contentId, section.title))
                    }
                }
                val bound = publications.withLocalOwner(registered) { current ->
                    if (!isCurrentOwner(registered) || token != generation ||
                        current.localPublication?.originalSha256 != parsed.originalSha256) false
                    else {
                        publications.resources.bindOriginal(parsed.publicationId, parsed.originalSha256)
                        true
                    }
                }
                if (!bound || token != generation || !isCurrentOwner(registered)) return@launch
                parsed.metadata.cover?.let { cover ->
                    images.load(ReaderBlock.Image(CoverKey, cover, parsed.metadata.title), parsed, scope, 512, 768)
                }
                context.ensureActive()
                if (token != generation || !isCurrentOwner(registered)) return@launch
                // Publish catalog readiness without loading the saved or any other spine body.
                handle = pending
                pending = null
                publication = parsed
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (token == generation) failure = publicationFailureMessage(application, error)
            } finally {
                withContext(NonCancellable) {
                    try {
                        withContext(Dispatchers.IO) {
                            try { pending?.close() } finally { previousHandle?.close() }
                        }
                    } finally {
                        registered?.takeIf { lifecycleOwner !== it }?.let { publications.releaseLocalOwner(it) }
                    }
                }
                if (token == generation) loading = false
            }
        }
        return work
    }

    fun read(contentId: String? = null, locator: ReaderLocator? = null, fragment: String? = null, sectionStart: Boolean = false, sectionEnd: Boolean = false, adjacentBoundary: Boolean = false, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner, segmentRequest: Int? = null, passiveSegment: Boolean = false, clearMountedBeforeLoad: Boolean = false): Job? {
        if (!isCurrentOwner(owner)) return null
        val scope = sessionScope ?: return null
        val parsed = publication ?: return null
        val book = identity ?: return null
        val resume = locator ?: entry?.progress?.locator
        val selected = contentId ?: resume?.document?.contentId?.takeIf { id -> parsed.sections.any { it.contentId == id } }
            ?: parsed.sections.first().contentId
        if (selected == document?.identity?.contentId && locator == null && fragment == null && !sectionStart && !sectionEnd && segmentRequest == null) return null
        if (work?.isActive == true && loading && requestedReaderContent == selected && requestedReaderLocator == locator &&
            requestedReaderFragment == fragment && requestedReaderStart == sectionStart && requestedReaderEnd == sectionEnd &&
            requestedSegment == segmentRequest && requestedPassiveSegment == passiveSegment) {
            return work
        }
        val segmented = parsed.sectionSegments.isNotEmpty()
        val targetSegment = if (!segmented) null else segmentRequest ?: when {
            sectionEnd -> parsed.sectionSegments.lastIndex
            fragment != null -> parsed.segmentForTarget(fragment = fragment) ?: -1
            sectionStart -> 0
            else -> parsed.segmentForTarget(blockId = resume?.blockId) ?: 0
        }
        val existing = document?.takeIf { current ->
            current.identity.book == book && current.identity.contentId == selected && current.identity.revision == parsed.contentRevision &&
                (!segmented || targetSegment != null && targetSegment in segmentDocuments && segmentRequest == null)
        }
        if (clearMountedBeforeLoad && !adjacentBoundary && !passiveSegment && selected != document?.identity?.contentId) {
            document = null
            documentBlockIndices = emptyMap()
            restoredLocator = null
        }
        requestedReaderContent = selected
        requestedReaderLocator = locator
        requestedReaderFragment = fragment
        requestedReaderStart = sectionStart
        requestedReaderEnd = sectionEnd
        requestedReaderAdjacent = adjacentBoundary
        requestedSegment = segmentRequest
        requestedPassiveSegment = passiveSegment
        mountedBoundaryLocator = null
        val previous = work
        previous?.cancel()
        val token = ++generation
        val captureEpoch = ++documentGeneration
        loading = true
        failure = null
        work = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                previous?.join()
                val context = currentCoroutineContext()
                val stagedSegments = java.util.TreeMap(segmentDocuments)
                var stagedLeadingSkip = if (segmentRequest == null && !passiveSegment) 0 else windowLeadingSkip
                val loaded = if (segmented) {
                    val target = checkNotNull(targetSegment)
                    if (target !in stagedSegments) stagedSegments[target] = withContext(Dispatchers.IO) {
                        parsed.loadSection(selected, DocumentIdentity(book, selected, parsed.contentRevision), context::ensureActive, target..target)
                    }
                    if (segmentDocuments.isEmpty() || stagedSegments.firstKey() < segmentDocuments.firstKey()) stagedLeadingSkip = 0
                    val focus = if (passiveSegment) parsed.segmentForTarget(blockId = visibleSegmentLocator?.blockId) ?: target else target
                    while (stagedSegments.size > MaxRetainedSegments) {
                        val first = stagedSegments.firstKey()
                        val last = stagedSegments.lastKey()
                        if (kotlin.math.abs(first - focus) > kotlin.math.abs(last - focus)) {
                            val removed = checkNotNull(stagedSegments.remove(first))
                            // Pair alignment is a DUAL-only projection; retain every canonical block.
                            stagedLeadingSkip = if (removed.presentation == ReaderDocumentPresentation.FIXED_IMAGE)
                                (removed.blocks.size - stagedLeadingSkip) and 1 else 0
                        } else stagedSegments.remove(last)
                    }
                    // A direct seek never joins non-contiguous retained bodies across an unread gap.
                    var start = target
                    var end = target
                    while (start - 1 in stagedSegments) start--
                    while (end + 1 in stagedSegments) end++
                    val previousFirst = stagedSegments.firstKey()
                    stagedSegments.keys.removeAll { it !in start..end }
                    if (previousFirst != stagedSegments.firstKey()) stagedLeadingSkip = 0
                    val parts = stagedSegments.values.toList()
                    if (parts.any { it.presentation != ReaderDocumentPresentation.FIXED_IMAGE }) stagedLeadingSkip = 0
                    withContext(Dispatchers.Default) {
                        mergeSegments(parts).also { doc -> precomputeReaderLayoutItems(application, doc) }
                    }
                } else existing ?: withContext(Dispatchers.IO) {
                    parsed.loadSection(selected, DocumentIdentity(book, selected, parsed.contentRevision), context::ensureActive)
                        .also { doc -> precomputeReaderLayoutItems(application, doc) }
                }
                context.ensureActive()
                context.ensureActive()
                if (!isCurrentOwner(owner) || token != generation || identity != book || captureEpoch != documentGeneration) return@launch
                val requested = if (passiveSegment) {
                    visibleSegmentLocator?.takeIf { it.document == loaded.identity && loaded.blocks.any { block -> block.blockId == it.blockId } } ?: locator
                } else if (sectionEnd) {
                    val block = targetSegment?.let { stagedSegments[it]?.blocks?.last() } ?: loaded.blocks.last()
                    val text = block.canonicalAnchorText()
                    val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                        .toHexString()
                    ReaderLocator(loaded.identity, block.blockId, digest, text.codePointCount(0, text.length),
                        chapterProgress = 1.0, capturedAt = Instant.now())
                } else if (fragment != null || sectionStart) {
                    val anchor = if (fragment != null) loaded.targetForAnchor(fragment) ?: throw IOException("Missing internal anchor")
                        else org.tsuyomi.shared.sourcecontract.ReaderAnchorTarget(loaded.blocks.first().blockId, 0)
                    val block = loaded.blocks.first { it.blockId == anchor.blockId }
                    val digest = MessageDigest.getInstance("SHA-256").digest(block.canonicalAnchorText().toByteArray(Charsets.UTF_8))
                        .toHexString()
                    ReaderLocator(loaded.identity, anchor.blockId, digest, anchor.codePointOffset,
                        chapterProgress = if (adjacentBoundary && fragment == null) 0.0 else null, capturedAt = Instant.now())
                } else if (locator != null) {
                    ReaderDocumentSession(loaded, locator, ReaderPresentation.SCROLL).capture()
                } else resume?.takeIf { it.document.namesSameDocumentAs(loaded.identity) }
                if (document?.identity != loaded.identity) {
                    images.clear()
                    imageGeneration++
                }
                // Retire captures taken from the retained origin while this request was loading.
                documentGeneration++
                if (segmented) {
                    segmentDocuments.clear()
                    segmentDocuments.putAll(stagedSegments)
                    windowLeadingSkip = stagedLeadingSkip
                    loadedSegmentRange = stagedSegments.firstKey()..stagedSegments.lastKey()
                }
                updateDocument(loaded)
                restoredLocator = requested
                // Explicit navigation commits on mount; passive restoration does not stage a write.
                if (!passiveSegment && (adjacentBoundary || fragment != null || sectionStart || sectionEnd || locator != null)) {
                    mountedBoundaryLocator = requested
                }
                if (!passiveSegment) restorationGeneration++
                saved[ContentKey] = selected
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (token == generation) failure = publicationFailureMessage(application, error)
            } finally {
                if (token == generation) loading = false
            }
        }
        return work
    }

    fun cancelAdjacent(owner: LocalPublicationManager.LocalOwner?) {
        if (!requestedReaderAdjacent || !loading || !isCurrentOwner(owner)) return
        generation++
        work?.cancel()
        requestedReaderAdjacent = false
        loading = false
    }

    fun dismissReaderFailure() { failure = null }

    fun retryRead(): Job? = read(requestedReaderContent, requestedReaderLocator, requestedReaderFragment, requestedReaderStart, requestedReaderEnd, requestedReaderAdjacent,
        segmentRequest = requestedSegment, passiveSegment = requestedPassiveSegment)

    private fun mergeSegments(parts: List<ReaderDocument>): ReaderDocument {
        val first = parts.first()
        var nestedCount = 0
        val blocks = buildList {
            for (part in parts) {
                val body = part.blocks
                for (index in body.indices) {
                    val block = body[index]
                    nestedCount += if (block is ReaderBlock.Image) 1 else block.nestedBlocks().size
                    if (nestedCount > MAX_READER_NESTED_BLOCKS) throw IOException("Publication window block limit")
                    add(block)
                }
            }
        }
        val anchors = buildMap {
            for (part in parts) for ((id, target) in part.anchors) {
                if (id !in this && size >= 50_000) throw IOException("Publication window anchor limit")
                put(id, target)
            }
        }
        return first.copy(blocks = blocks, anchors = anchors,
            presentation = if (parts.all { it.presentation == ReaderDocumentPresentation.FIXED_IMAGE }) ReaderDocumentPresentation.FIXED_IMAGE
                else ReaderDocumentPresentation.REFLOWABLE)
    }

    private fun updateDocument(loaded: ReaderDocument) {
        if (document !== loaded) documentBlockIndices = loaded.blocks.mapIndexed { index, block -> block.blockId to index }.toMap()
        navigationFragments = loaded.anchors.filterKeys { it.startsWith("page:") }.entries.associate { it.value.blockId to it.key }
        document = loaded
    }

    private fun isCurrentOwner(owner: LocalPublicationManager.LocalOwner?): Boolean =
        owner != null && lifecycleOwner === owner && owner.valid && owner.job.isActive

    private suspend fun withOwner(owner: LocalPublicationManager.LocalOwner?, action: suspend (LibraryBook) -> Boolean): Boolean = try {
        publications.withLocalOwner(owner) { current ->
            if (!isCurrentOwner(owner)) false else action(current)
        }
    } catch (error: Exception) {
        if (!application.reportImportIsolation(error)) throw error
        false
    }

    /** Reader writes share the existing publication owner; feedback never outlives its mounted body. */
    private suspend fun withReaderMutation(
        owner: LocalPublicationManager.LocalOwner?,
        expectedGeneration: Long,
        failureMessage: Int,
        action: suspend (ReaderDocument) -> Boolean,
    ): Boolean {
        currentCoroutineContext().ensureActive()
        val current = document ?: return false
        fun admitted() = isCurrentOwner(owner) && document === current && expectedGeneration == documentGeneration && !loading
        if (!admitted()) return false
        return try {
            val applied = publications.withLocalOwner(owner) {
                currentCoroutineContext().ensureActive()
                if (!admitted()) false else action(current)
            }
            currentCoroutineContext().ensureActive()
            applied && admitted()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.Main.immediate) {
                if (!admitted()) return@withContext false
                if (!application.reportImportIsolation(error)) {
                    if (error !is android.database.sqlite.SQLiteException && error !is IOException) throw error
                    android.widget.Toast.makeText(application, failureMessage, android.widget.Toast.LENGTH_LONG).show()
                }
                false
            }
        }
    }

    suspend fun mounted(locator: ReaderLocator, precision: LocatorPrecision, expectedGeneration: Long, owner: LocalPublicationManager.LocalOwner?): Boolean =
        withReaderMutation(owner, expectedGeneration, R.string.publication_progress_write_failed) { current ->
            if (!locator.document.namesSameRevisionAs(current.identity) || locator.precision != precision) return@withReaderMutation false
            val boundary = mountedBoundaryLocator
            val visitedAt = Instant.now()
            commitAdmittedShelfWrite({ checkActive ->
                repository.recordReaderVisit(current.identity.book, visitedAt) {
                    checkActive()
                    if (expectedGeneration != documentGeneration || document !== current || loading || !isCurrentOwner(owner))
                        throw CancellationException("Local Reader visit retired")
                }
            }) { onShelfChange?.invoke(current.identity.book, ShelfChange.Reader(visitedAt, null)) }
            if (expectedGeneration != documentGeneration || document !== current || loading || !isCurrentOwner(owner)) return@withReaderMutation false
            if (boundary != null || restoredLocator == null) {
                val target = boundary ?: locator
                if (!saveProgressWithinOwner(target, target.precision, expectedGeneration, owner, explicitNavigation = boundary != null))
                    return@withReaderMutation false
            }
            if (expectedGeneration != documentGeneration || document !== current || loading || !isCurrentOwner(owner)) return@withReaderMutation false
            if (boundary != null && mountedBoundaryLocator === boundary) mountedBoundaryLocator = null
            catalogGeneration++
            true
        }

    suspend fun saveProgress(locator: ReaderLocator, precision: LocatorPrecision, expectedGeneration: Long, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner): Boolean =
        withReaderMutation(owner, expectedGeneration, R.string.publication_progress_write_failed) {
            saveProgressWithinOwner(locator, precision, expectedGeneration, owner)
        }

    private suspend fun saveProgressWithinOwner(locator: ReaderLocator, precision: LocatorPrecision, expectedGeneration: Long, owner: LocalPublicationManager.LocalOwner?, explicitNavigation: Boolean = false): Boolean {
        val current = document ?: return false
        fun admitted() = expectedGeneration == documentGeneration && document === current && !loading && isCurrentOwner(owner)
        if (!admitted() || !locator.document.namesSameRevisionAs(current.identity) || precision != locator.precision) return false
        val prior = entry?.progress?.locator
        // A layout/late-image fallback must not replace an existing exact capture of the same revision.
        if (!explicitNavigation && precision != LocatorPrecision.EXACT && prior?.precision == LocatorPrecision.EXACT &&
            prior.document.namesSameRevisionAs(locator.document)) return true
        // A degraded block-only capture still needs an anchor after window-relative progress is removed.
        val durable = if (segmentedContent && !chapterContentComplete) locator.copy(
            characterOffset = locator.characterOffset ?: locator.blockId?.let { 0 },
            chapterProgress = null,
            bookProgress = null,
        ) else locator
        val incoming = ReadingProgress(current.identity.book, durable)
        commitAdmittedShelfWrite({ checkActive ->
            repository.saveProgress(incoming) {
                checkActive()
                if (!admitted()) throw CancellationException("Local Reader document retired")
            }
        }) { result ->
            if (result == org.tsuyomi.shared.librarydomain.ProgressWriteResult.APPLIED)
                onShelfChange?.invoke(current.identity.book, ShelfChange.Reader(null, incoming))
        }
        if (!admitted()) return false
        // A locator cannot change tags, bookmarks, completion or membership. Read the winner,
        // not our input: Room may have retained a newer import or another Reader's capture.
        val progress = repository.progress(current.identity.book)
        if (!admitted()) return false
        val updated = entry?.copy(progress = progress) ?: repository.readerHistoryEntry(current.identity.book)
        if (!admitted()) return false
        entry = updated
        return true
    }

    suspend fun toggleBookmark(locator: ReaderLocator, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner, expectedGeneration: Long = documentGeneration): Boolean =
        withReaderMutation(owner, expectedGeneration, R.string.publication_bookmark_write_failed) { current ->
            if (!locator.document.namesSameRevisionAs(current.identity)) return@withReaderMutation false
            val durable = if (segmentedContent && !chapterContentComplete) locator.copy(
                characterOffset = locator.characterOffset ?: locator.blockId?.let { 0 },
                chapterProgress = null,
                bookProgress = null,
            ) else locator
            repository.toggleBookmark(durable)
            val retained = repository.bookmarks(locator.document.book)
            if (!isCurrentOwner(owner) || document !== current || expectedGeneration != documentGeneration || loading) return@withReaderMutation false
            bookmarks = retained
            true
        }
    suspend fun removeBookmark(locator: ReaderLocator, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner, expectedGeneration: Long = documentGeneration): Boolean =
        withReaderMutation(owner, expectedGeneration, R.string.publication_bookmark_write_failed) { current ->
            if (locator.document.book != current.identity.book) return@withReaderMutation false
            repository.removeBookmark(locator)
            val retained = repository.bookmarks(locator.document.book)
            if (!isCurrentOwner(owner) || document !== current || expectedGeneration != documentGeneration || loading) return@withReaderMutation false
            bookmarks = retained
            true
        }
    suspend fun complete(contentId: String, expectedGeneration: Long, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner): Boolean =
        withReaderMutation(owner, expectedGeneration, R.string.publication_progress_write_failed) { current ->
            if (current.identity.contentId != contentId || !chapterCompletionEnabled) return@withReaderMutation false
            repository.markChapterCompleted(current.identity.book, contentId, Instant.now())
            val completed = repository.completedChapterIds(current.identity.book)
            if (!isCurrentOwner(owner) || document !== current || expectedGeneration != documentGeneration || loading) return@withReaderMutation false
            completedContentIds = completed
            catalogGeneration++
            true
        }

    fun loadImage(block: ReaderBlock.Image, retry: Boolean = false, expectedGeneration: Long = imageGeneration, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner) {
        if (!isCurrentOwner(owner) || expectedGeneration != imageGeneration) return
        val scope = sessionScope ?: return
        val parsed = publication ?: return
        val metrics = application.resources.displayMetrics
        images.load(block, parsed, scope, metrics.widthPixels, metrics.heightPixels, retry, expectedGeneration)
    }

    fun releaseImage(block: ReaderBlock.Image, expectedGeneration: Long) {
        images.release(block, expectedGeneration)
    }

    fun mutate(operation: DetailMutationOperation, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner, action: suspend (LibraryBook) -> Unit): Job? =
        runMutation(operation, owner) { current ->
            repository.commitShelfWrite({ action(current) }) {
                val change = when (operation) {
                    DetailMutationOperation.REMOVE_FROM_LIBRARY -> ShelfChange.Unpin
                    DetailMutationOperation.ADD_TO_LIBRARY -> ShelfChange.Membership
                    DetailMutationOperation.TOGGLE_READ_LATER -> ShelfChange.ReadLater
                    else -> ShelfChange.Metadata
                }
                onShelfChange?.invoke(current.identity, change)
            }
        }

    fun runMutation(operation: DetailMutationOperation, owner: LocalPublicationManager.LocalOwner?, action: suspend (LibraryBook) -> Unit): Job? {
        if (!isCurrentOwner(owner)) return null
        val scope = sessionScope ?: return null
        return scope.launch {
            mutation = DetailMutationStatus(operation, DetailMutationPhase.WORKING)
            try {
                val applied = withOwner(owner) { current ->
                    action(current)
                    refreshCatalog(current.identity as BookIdentity.Local, owner)
                    true
                }
                if (isCurrentOwner(owner)) {
                    mutation = DetailMutationStatus(operation, if (applied) DetailMutationPhase.SUCCESS else DetailMutationPhase.ERROR)
                    if (applied) catalogGeneration++
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrentOwner(owner)) mutation = DetailMutationStatus(operation, DetailMutationPhase.ERROR)
            }
        }
    }
    fun addToLibrary(owner: LocalPublicationManager.LocalOwner? = lifecycleOwner) = mutate(DetailMutationOperation.ADD_TO_LIBRARY, owner) { repository.addToLibrary(it) }
    fun removeFromLibrary(owner: LocalPublicationManager.LocalOwner? = lifecycleOwner) = mutate(DetailMutationOperation.REMOVE_FROM_LIBRARY, owner) { repository.removeFromLibrary(it.identity) }
    fun rate(rating: Int?, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner) = mutate(DetailMutationOperation.SET_RATING, owner) { repository.setRating(it.identity, rating) }
    fun tags(tags: Collection<String>, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner) = mutate(DetailMutationOperation.ADD_TAG, owner) { repository.setLocalTags(it.identity, tags) }
    fun setReadLater(enabled: Boolean, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner) = mutate(DetailMutationOperation.TOGGLE_READ_LATER, owner) {
        repository.setReadLater(it.identity, enabled)
    }


    suspend fun setFlowOverride(requested: String?, owner: LocalPublicationManager.LocalOwner? = lifecycleOwner): Boolean = withOwner(owner) { book ->
        application.withImportMutationFeedback { application.readerPreferencesRepository.setFlowOverride(book.identity, requested) }
    }

    suspend fun delete(
        originalOnly: Boolean,
        owner: LocalPublicationManager.LocalOwner? = lifecycleOwner,
        onDeleted: ((BookIdentity.Local) -> Unit)? = null,
    ): PublicationDeleteStatus {
        if (!isCurrentOwner(owner)) return PublicationDeleteStatus.CATALOG_REJECTED
        val target = checkNotNull(owner).book.identity as BookIdentity.Local
        val routeOwner = admittedRouteEntryId
        val outcome = publications.deletePublication(target, originalOnly, owner, onCatalogCommit = {
            onShelfChange?.invoke(target, if (originalOnly) ShelfChange.OriginalRemoved else ShelfChange.Delete)
        }, onDeleted = onDeleted)
        if (outcome != PublicationDeleteStatus.COMPLETED) {
            if (lifecycleOwner == null && identity == null) {
                admittedRouteEntryId = routeOwner
                open(target.publicationId, force = true)?.join()
            }
            return outcome
        }
        // The manager already retired every live owner, including this one, before removal.
        if (originalOnly && lifecycleOwner == null && identity == null) {
            admittedRouteEntryId = routeOwner
            open(target.publicationId, force = true)?.join()
        }
        return outcome
    }

    suspend fun close(retainRoute: Boolean = false) {
        ++generation
        documentGeneration++
        if (!retainRoute) admittedRouteEntryId = null
        val previousOwner = lifecycleOwner
        val previousScope = sessionScope
        val previous = work
        val previousHandle = handle
        lifecycleOwner = null
        catalogLoaded = false
        sessionScope = null
        work = null
        handle = null
        previousScope?.cancel()
        previous?.cancel()
        clearReader()
        withContext(NonCancellable) {
            try {
                previousOwner?.let { publications.releaseLocalOwner(it) }
                previous?.join()
            } finally {
                withContext(Dispatchers.IO) { previousHandle?.close() }
            }
        }
    }

    /** Called on Main under the manager mutex; detach/cancel only, never join or call the manager. */
    private fun retireLocalOwner(owner: LocalPublicationManager.LocalOwner, originalOnly: Boolean): PublicationParseHandle? {
        if (lifecycleOwner !== owner && sessionScope?.coroutineContext?.job !== owner.job) return null
        ++generation
        documentGeneration++
        lifecycleOwner = null
        sessionScope?.cancel()
        sessionScope = null
        work?.cancel()
        work = null
        val retired = handle
        handle = null
        clearReader()
        admittedRouteEntryId = null
        identity = null
        book = null
        entry = null
        catalogLoaded = false
        failure = null
        restoredLocator = null
        bookmarks = emptyList()
        completedContentIds = emptySet()
        mutation = null
        if (!originalOnly) saved.remove<String>(ContentKey)
        catalogGeneration++
        routeInvalidationGeneration++
        return retired
    }

    private fun clearReader() {
        images.clear()
        imageGeneration++
        publication = null
        navigationTargets = emptyList()
        navigationFragments = emptyMap()
        document = null
        documentBlockIndices = emptyMap()
        segmentDocuments.clear()
        windowLeadingSkip = 0
        loadedSegmentRange = null
        visibleSegmentLocator = null
        requestedSegment = null
        requestedPassiveSegment = false
        loading = false
    }

    private data class CatalogSnapshot(
        val entry: LibraryEntry?,
        val bookmarks: List<ReaderLocator>,
        val completed: Set<String>,
    )

    private suspend fun fetchCatalogSnapshot(target: BookIdentity.Local): CatalogSnapshot = withContext(Dispatchers.IO) {
        coroutineScope {
            val entryDeferred = async { repository.libraryEntry(target) ?: repository.readerHistoryEntry(target) }
            val bookmarksDeferred = async { repository.bookmarks(target) }
            val completedDeferred = async { repository.completedChapterIds(target) }
            CatalogSnapshot(entryDeferred.await(), bookmarksDeferred.await(), completedDeferred.await())
        }
    }

    private suspend fun refreshCatalog(target: BookIdentity.Local, owner: LocalPublicationManager.LocalOwner?) {
        val revision = catalogGeneration
        val snapshot = fetchCatalogSnapshot(target)
        if (!isCurrentOwner(owner) || revision != catalogGeneration) return
        entry = snapshot.entry
        bookmarks = snapshot.bookmarks
        completedContentIds = snapshot.completed
        catalogLoaded = true
    }

    override fun onCleared() {
        // Cleanup is finite and must survive cancellation of the ViewModel's ordinary work.
        viewModelScope.launch(NonCancellable) { close() }
    }

    companion object {
        const val ContentKey = "publication.reader.content"
        private const val CoverKey = "publication-cover"
        private const val MaxRetainedSegments = 3
    }
}
