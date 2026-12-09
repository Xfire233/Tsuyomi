/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import java.time.Instant
import java.util.UUID
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.UpdateAccess
import org.tsuyomi.shared.librarydomain.UpdateSourceAdmission
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.database.CollectionDeletionPlan
import org.tsuyomi.core.database.CollectionDeletionPolicy
import org.tsuyomi.core.preferences.LibraryPreferencesRepository
import org.tsuyomi.core.preferences.LibraryRootNodePreference
import org.tsuyomi.core.preferences.LibraryTabPresentationPreferences
import org.tsuyomi.core.media.api.CoverRequest
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.feature.library.LibraryDragPayload
import org.tsuyomi.feature.library.LibraryRootItem
import org.tsuyomi.feature.library.LibraryRootNodePlacement
import org.tsuyomi.feature.library.LibraryUiState
import org.tsuyomi.feature.library.LibrarySelectionDialog
import org.tsuyomi.feature.library.LibrarySelectionKind
import org.tsuyomi.feature.library.LibrarySortMode
import org.tsuyomi.feature.library.LibraryMirrorShortcut
import org.tsuyomi.feature.library.LibraryTagLayout
import org.tsuyomi.feature.library.SmartConditionDraft
import org.tsuyomi.feature.library.SmartDraftNode
import org.tsuyomi.feature.library.conditions
import org.tsuyomi.feature.library.nodeCount
import org.tsuyomi.feature.library.formatSmartTerms
import org.tsuyomi.feature.library.parseSmartTerms
import org.tsuyomi.feature.library.SmartField
import org.tsuyomi.feature.library.LibraryUpdateFilter
import org.tsuyomi.feature.library.buildLibraryRootItems
import org.tsuyomi.feature.library.libraryCollectionRootId
import org.tsuyomi.feature.library.libraryMirrorRootId
import org.tsuyomi.feature.library.projectedEntries
import org.tsuyomi.feature.library.SystemLibraryFilter
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.smartshelf.MatchMode
import org.tsuyomi.shared.smartshelf.ProgressState
import org.tsuyomi.shared.smartshelf.PublicationStatus
import org.tsuyomi.shared.smartshelf.SmartPredicate
import org.tsuyomi.shared.smartshelf.SmartRule
import org.tsuyomi.shared.smartshelf.SmartRuleNode
import org.tsuyomi.shared.smartshelf.SmartRuleCodec
import org.tsuyomi.shared.smartshelf.SmartRuleValidator

internal data class CollectionRuleDraft(val title: String, val tree: SmartDraftNode.Group) {
    val matchAll: Boolean get() = tree.matchAll
    val conditions: List<SmartConditionDraft> get() = tree.conditions()
}

internal class LibraryCoverLease(val state: SourceCoverCacheState, val close: () -> Unit)

@Stable
internal class LibraryFlowController private constructor(
    private val repository: RoomLibraryRepository,
    private val preferencesRepository: LibraryPreferencesRepository,
    private val profileName: String,
    initialCollectionId: String?,
    initialTagDraft: String,
    initialTagLayout: LibraryTagLayout,
    initialFilter: SystemLibraryFilter,
    initialLayout: org.tsuyomi.feature.library.LibraryLayout,
    initialSortMode: LibrarySortMode,
    initialSortDescending: Boolean,
    initialFirstVisibleIndex: Int,
    initialFirstVisibleOffset: Int,
) {
    private var sourceMirrorSnapshot: suspend (String) -> org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot? = { null }

    fun configureSourceMirrorSnapshots(provider: suspend (String) -> org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot?) {
        sourceMirrorSnapshot = provider
    }

    private var sourceReconciliationOwner: suspend (String) -> String? = { null }

    fun configureSourceReconciliationOwners(provider: suspend (String) -> String?) {
        sourceReconciliationOwner = provider
    }

    private var updateApplication: TsuyomiApplication? = null

    fun configureUpdateAccess(application: TsuyomiApplication) {
        updateApplication = application
    }

    private suspend fun UpdateAccess.readUpdateAdmissions(sourceIds: Set<String>): Map<String, UpdateSourceAdmission> =
        sourceIds.mapNotNull { sourceId ->
            current(sourceId)?.takeIf { it.read != null }?.let { sourceId to it }
        }.toMap()

    private suspend fun ownedEntries(entries: List<LibraryEntry>, owners: MutableMap<String, String?> = mutableMapOf()): List<LibraryEntry> =
        entries.map { entry ->
            val remote = entry.book.identity as? BookIdentity.Remote ?: return@map entry
            val owner = if (owners.containsKey(remote.sourceId)) owners[remote.sourceId] else
                sourceReconciliationOwner(remote.sourceId).also { owners[remote.sourceId] = it }
            val record = owner?.let { repository.bookReconciliation(remote.sourceId, remote.remoteBookId, it) }
            if (entry.reconciliation == record?.state && entry.reconciliationOperation == record?.operation) entry else
                entry.copy(reconciliation = record?.state, reconciliationOperation = record?.operation)
        }

    constructor(
        repository: RoomLibraryRepository,
        preferencesRepository: LibraryPreferencesRepository,
        profileName: String = "STANDARD",
    ) : this(
        repository,
        preferencesRepository,
        profileName,
        null,
        "",
        LibraryTagLayout.CHIPS,
        SystemLibraryFilter.ALL,
        org.tsuyomi.feature.library.LibraryLayout.GRID,
        LibrarySortMode.SMART,
        false,
        0,
        0,
    )

    var collections by mutableStateOf<List<LibraryCollection>>(emptyList())
        private set
    var collectionMessage by mutableStateOf<String?>(null)
        private set
    var deletionPreview by mutableStateOf<CollectionDeletionPlan?>(null)
        private set
    var deletionError by mutableStateOf<String?>(null)
        private set
    var deletionConfirmEnabled by mutableStateOf(false)
        private set
    var selectedCollectionId by mutableStateOf(initialCollectionId)
        private set
    var state by mutableStateOf(
        LibraryUiState(
            filter = initialFilter,
            isRootProjection = initialFilter == SystemLibraryFilter.ALL,
            layout = initialLayout,
            sortMode = initialSortMode,
            sortDescending = initialSortDescending,
            firstVisibleIndex = initialFirstVisibleIndex,
            firstVisibleOffset = initialFirstVisibleOffset,
        ),
    )
        private set
    var selectedEntry by mutableStateOf<LibraryEntry?>(null)
        private set
    var tagDraft by mutableStateOf(initialTagDraft)
        private set
    var tagLayout by mutableStateOf(initialTagLayout)
        private set
    var remoteRetryMessage by mutableStateOf<String?>(null)
        private set
    var remoteRetryEnabled by mutableStateOf(false)
        private set
    var batchUnfavoriteReport by mutableStateOf<org.tsuyomi.feature.library.BatchUnfavoriteReport?>(null)
        private set
    var batchUnfavoriteInFlight by mutableStateOf(false)
        private set
    private val batchUnfavoriteMutex = Mutex()
    suspend fun <T> runSingleFlightBatchUnfavorite(block: suspend () -> T): T? {
        if (!batchUnfavoriteMutex.tryLock()) return null
        batchUnfavoriteInFlight = true
        return try {
            block()
        } finally {
            batchUnfavoriteInFlight = false
            batchUnfavoriteMutex.unlock()
        }
    }
    fun publishBatchUnfavoriteReport(report: org.tsuyomi.feature.library.BatchUnfavoriteReport?) {
        batchUnfavoriteReport = report
    }
    fun dismissBatchUnfavoriteReport() {
        batchUnfavoriteReport = null
    }
    fun reconcileBatchUnfavoriteOwner(currentOwner: Pair<String, String>?) {
        val report = batchUnfavoriteReport ?: return
        if (currentOwner == null ||
            currentOwner.first != report.durableOwner ||
            currentOwner.second != report.ownerGeneration
        ) {
            batchUnfavoriteReport = null
        }
    }
    fun reconcileBatchUnfavoriteOwners(currentOwners: Map<String, Pair<String, String>?>) {
        val report = batchUnfavoriteReport ?: return
        val current = currentOwners[report.sourceId]
        if (current == null ||
            current.first != report.durableOwner ||
            current.second != report.ownerGeneration
        ) {
            batchUnfavoriteReport = null
        }
    }
    private val reloadMutex = Mutex()
    private var tabPresentations: Map<String, LibraryTabPresentationPreferences> = emptyMap()
    private var callerTab: SystemLibraryFilter = initialFilter
    var filterSortPanelExpanded by mutableStateOf(false)
        private set
    private var installedMirrorRootsProvider: suspend () -> List<LibraryMirrorShortcut> = { emptyList() }
    private var mirrorDestinationAvailability: Map<String, String?> = emptyMap()
    private var mirrorDestinationUnavailableMessage = "来源不可用"
    var sourceTagLabels by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var coverStates by mutableStateOf<Map<BookIdentity, CoverUiState>>(emptyMap())
        private set
    private var coverLeaseProvider: ((String) -> LibraryCoverLease?)? = null
    private val coverLeases = mutableMapOf<String, LibraryCoverLease>()
    private var coverScope: CoroutineScope? = null
    private var coverPublications: LocalPublicationManager? = null
    private var coverPublicationGeneration = -1L
    private val publicationCoverConcurrency = Semaphore(2)
    private data class CoverKey(val identity: BookIdentity, val url: String?, val referrer: String?, val purpose: org.tsuyomi.shared.sourcecontract.MediaPurpose)
    private val visibleCoverBooks = linkedMapOf<CoverKey, LibraryBook>()
    private val coverVisibilityCounts = mutableMapOf<CoverKey, Int>()
    private val requestedCoverKeys = mutableMapOf<BookIdentity, CoverKey>()
    private val coverJobs = mutableMapOf<BookIdentity, Job>()
    private val retainedCoverOrder = linkedSetOf<BookIdentity>()
    private var rootEntries: List<LibraryEntry> = emptyList()
    private var readLaterEntries: List<LibraryEntry> = emptyList()
    private var continueEntries: List<LibraryEntry> = emptyList()
    var searchableEntries: List<LibraryEntry> = emptyList()
        private set
    var updatePresentationBooks by mutableStateOf<Map<BookIdentity, LibraryBook>>(emptyMap())
        private set
    private var rootLoaded = false

    fun updateSourceTagLabels(labels: Map<String, String>) {
        sourceTagLabels = labels
    }
    private val collectionEntryCache = mutableMapOf<String, List<LibraryEntry>>()
    private var sourceDisplayRevision = 0L

    /** Retire only the affected website projection; independently kept local entries are not removed. */
    fun retireSourceDisplay(sourceIds: Set<String>) {
        sourceDisplayRevision++
        fun retired(identity: BookIdentity) = identity is BookIdentity.Remote && identity.sourceId in sourceIds
        for (sourceId in sourceIds) {
            coverLeases.remove(sourceId)?.close?.invoke()
            org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(sourceId)
        }
        coverJobs.keys.filter(::retired).forEach { coverJobs.remove(it)?.cancel() }
        requestedCoverKeys.keys.removeAll(::retired)
        retainedCoverOrder.removeAll(::retired)
        if (coverStates.keys.any(::retired)) coverStates = coverStates.filterKeys { !retired(it) }
        val affectedSmartIds = if (rootEntries.any { retired(it.book.identity) }) {
            collections.filter { it.kind == CollectionKind.SMART }.mapTo(hashSetOf()) { it.collectionId }
        } else emptySet()
        collectionEntryCache.keys.removeAll(affectedSmartIds)
        if (selectedCollectionId in affectedSmartIds) clearSelection()
        fun clearLedger(entry: LibraryEntry): LibraryEntry = if (!retired(entry.book.identity)) entry else
            entry.copy(reconciliation = null, reconciliationOperation = null)
        rootEntries = rootEntries.map(::clearLedger)
        readLaterEntries = readLaterEntries.map(::clearLedger)
        continueEntries = continueEntries.map(::clearLedger)
        searchableEntries = searchableEntries
            .filterNot { retired(it.book.identity) && !it.localMembership && !it.readLater }
            .map(::clearLedger)
        collectionEntryCache.replaceAll { _, entries -> entries.map(::clearLedger) }
        val localIds = rootEntries.mapTo(hashSetOf()) { it.book.identity }
        updatePresentationBooks = updatePresentationBooks.filterKeys { !retired(it) || it in localIds }
        state = state.copy(entries = if (selectedCollectionId in affectedSmartIds) emptyList() else state.entries.map(::clearLedger),
            collectionCounts = state.collectionCounts - affectedSmartIds,
            mirrorShortcuts = state.mirrorShortcuts.mapNotNull { shortcut ->
                if (shortcut.sourceId !in sourceIds) shortcut
                else if (shortcut.targetId == null) shortcut.copy(count = null) else null
            }, updates = state.updates.filterKeys { !retired(it) },
            updateOnlyEntries = state.updateOnlyEntries.filterNot { retired(it.book.identity) },
            updateSession = state.updateSession?.takeUnless { report -> report.reportSourceIds.any(sourceIds::contains) })
        if (batchUnfavoriteReport?.sourceId in sourceIds) batchUnfavoriteReport = null
    }


    fun configureInstalledMirrorRoots(provider: suspend () -> List<LibraryMirrorShortcut>) {
        installedMirrorRootsProvider = provider
    }

    fun updateMirrorDestinationAvailability(availability: Map<String, String?>, unavailableMessage: String) {
        if (mirrorDestinationAvailability == availability && mirrorDestinationUnavailableMessage == unavailableMessage) return
        mirrorDestinationAvailability = availability
        mirrorDestinationUnavailableMessage = unavailableMessage
        state = state.copy(mirrorShortcuts = qualifyMirrorDestinations(state.mirrorShortcuts))
    }

    private fun qualifyMirrorDestinations(mirrors: List<LibraryMirrorShortcut>): List<LibraryMirrorShortcut> = mirrors.map { mirror ->
        mirror.copy(dropUnavailableReason = if (!mirror.frozen && mirrorDestinationAvailability.containsKey(mirror.sourceId))
            mirrorDestinationAvailability[mirror.sourceId] else mirrorDestinationUnavailableMessage)
    }

    fun reportRemoteDestinationFailure(message: String) {
        state = state.copy(refreshFailure = message)
    }

    fun dismissRefreshFailure(message: String) {
        if (state.refreshFailure == message) state = state.copy(refreshFailure = null)
    }

    fun configureCoverRepositories(
        provider: (String) -> LibraryCoverLease?,
        scope: CoroutineScope,
        localPublications: LocalPublicationManager?,
        publicationGeneration: Long,
    ) {
        if (coverLeaseProvider === provider && coverScope === scope &&
            coverPublications === localPublications && coverPublicationGeneration == publicationGeneration
        ) return
        closeCoverRepositories()
        coverLeaseProvider = provider
        coverScope = scope
        coverPublications = localPublications
        coverPublicationGeneration = publicationGeneration
        visibleCoverBooks.values.forEach(::startCoverRequest)
    }

    fun closeCoverRepositories() {
        coverJobs.values.forEach(Job::cancel)
        coverJobs.clear()
        coverLeases.values.forEach { it.close() }
        coverLeases.clear()
        requestedCoverKeys.clear()
        retainedCoverOrder.clear()
        coverStates = emptyMap()
        coverLeaseProvider = null
        coverScope = null
        coverPublications = null
    }

    fun setCoverVisible(entry: LibraryEntry, visible: Boolean) = setCoverVisible(entry.book, visible)

    /** Library, update and mirror rows share the exact visible reference and its source lease. */
    fun setCoverVisible(book: LibraryBook, visible: Boolean) {
        val identity = book.identity
        val key = book.coverKey()
        if (!visible) {
            val count = (coverVisibilityCounts[key] ?: return) - 1
            if (count > 0) {
                coverVisibilityCounts[key] = count
                return
            }
            coverVisibilityCounts.remove(key)
            visibleCoverBooks.remove(key)
            if (!isCoverVisible(identity)) coverJobs.remove(identity)?.cancel()
            else if (requestedCoverKeys[identity] == key) {
                visibleCoverBooks.values.lastOrNull { it.identity == identity }?.let(::startCoverRequest)
            }
            trimRetainedCoverStates()
            return
        }
        val count = coverVisibilityCounts[key] ?: 0
        coverVisibilityCounts[key] = count + 1
        visibleCoverBooks[key] = book
        retainedCoverOrder.remove(identity)
        retainedCoverOrder += identity
        if (count == 0) startCoverRequest(book)
    }

    fun coverState(entry: LibraryEntry): CoverUiState = coverState(entry.book)

    fun coverState(book: LibraryBook): CoverUiState {
        val fallback = FallbackSpec(book.title, (book.identity as? BookIdentity.Remote)?.sourceId)
        if (book.localPublication?.originalAvailable == false) return CoverUiState.Absent(fallback)
        val key = book.coverKey()
        val matchingKey = requestedCoverKeys[book.identity] == key
        val existing = coverStates[book.identity]?.takeIf { matchingKey }
        if (existing != null) return existing
        val remoteIdentity = book.identity as? BookIdentity.Remote
        val url = book.coverUrl
        if (remoteIdentity != null && !url.isNullOrBlank()) {
            val leaseState = coverLeases[remoteIdentity.sourceId]?.state
            val repository = leaseState?.repository
            val sourceId = leaseState?.sourceId
            val packageRevision = leaseState?.packageRevision
            val credentialRevision = leaseState?.credentialRevision
            if (repository != null && sourceId == remoteIdentity.sourceId &&
                packageRevision != null && credentialRevision != null
            ) {
                val cached = runCatching {
                    repository.cached(
                        buildRemoteCoverRequest(remoteIdentity, book, url, sourceId, packageRevision, credentialRevision, fallback),
                    )
                }.getOrNull()
                if (cached != null) return cached
            }
        }
        return CoverUiState.Fallback(fallback)
    }
    private fun buildRemoteCoverRequest(
        identity: BookIdentity.Remote,
        book: LibraryBook,
        url: String,
        sourceId: String,
        packageRevision: String,
        credentialRevision: String,
        fallback: FallbackSpec,
    ): CoverRequest = CoverRequest(
        sourceId = sourceId,
        packageRevision = packageRevision,
        credentialRevision = credentialRevision,
        transportUrl = url,
        referrerUrl = book.canonicalUrl,
        targetWidthPx = SourceCoverPresenter.SOURCE_COVER_WIDTH_PX,
        targetHeightPx = SourceCoverPresenter.SOURCE_COVER_HEIGHT_PX,
        fallback = fallback,
        purpose = book.coverPurpose,
        sourceReference = org.tsuyomi.core.media.api.SourceMediaReference.Cover(
            identity.sourceId,
            identity.remoteBookId,
            url,
            book.canonicalUrl,
            book.coverPurpose,
        ),
    )

    private fun LibraryBook.coverKey() = CoverKey(identity, coverUrl, canonicalUrl, coverPurpose)

    private fun isCoverVisible(identity: BookIdentity): Boolean = visibleCoverBooks.keys.any { it.identity == identity }

    private fun startCoverRequest(book: LibraryBook) {
        val identity = book.identity
        val key = book.coverKey()
        if (requestedCoverKeys.put(identity, key) != key) coverStates = coverStates - identity
        coverJobs.remove(identity)?.cancel()
        val fallback = FallbackSpec(book.title, (identity as? BookIdentity.Remote)?.sourceId)
        if (identity is BookIdentity.Local) {
            val publications = coverPublications
            val scope = coverScope
            if (publications == null || scope == null) {
                retainCoverState(identity, CoverUiState.Fallback(fallback))
                return
            }
            retainCoverState(identity, CoverUiState.Loading(fallback))
            val publicationGeneration = coverPublicationGeneration
            val request = scope.launch(start = CoroutineStart.LAZY) {
                val context = currentCoroutineContext()
                try {
                    val state = publicationCoverConcurrency.withPermit { loadPublicationCover(book, publications) }
                    context.ensureActive()
                    if (coverJobs[identity] === context.job && coverPublications === publications &&
                        coverPublicationGeneration == publicationGeneration
                    ) retainCoverState(identity, state)
                } finally {
                    if (coverJobs[identity] === context.job) coverJobs.remove(identity)
                }
            }
            coverJobs[identity] = request
            request.start()
            return
        }
        val remoteIdentity = identity as BookIdentity.Remote
        val url = book.coverUrl
        val state = if (!url.isNullOrBlank()) coverLeases.getOrPut(remoteIdentity.sourceId) {
            coverLeaseProvider?.invoke(remoteIdentity.sourceId) ?: run {
                retainCoverState(identity, CoverUiState.Fallback(fallback))
                return
            }
        }.state else null
        val repository = state?.repository
        val sourceId = state?.sourceId
        val packageRevision = state?.packageRevision
        val credentialRevision = state?.credentialRevision
        val scope = coverScope
        if (url.isNullOrBlank()) {
            retainCoverState(identity, CoverUiState.Absent(fallback))
            return
        }
        if (repository == null || sourceId != remoteIdentity.sourceId || packageRevision == null ||
            credentialRevision == null || scope == null
        ) {
            retainCoverState(identity, CoverUiState.Fallback(fallback))
            return
        }
        val coverRequest = buildRemoteCoverRequest(remoteIdentity, book, url, sourceId, packageRevision, credentialRevision, fallback)
        val currentState = coverStates[identity]
        if (currentState !is CoverUiState.Ready && currentState !is CoverUiState.StaleReady) {
            runCatching { repository.cached(coverRequest) }.getOrNull()?.let { retainCoverState(identity, it) }
        }
        val request = scope.launch(start = CoroutineStart.LAZY) {
            val context = currentCoroutineContext()
            repository.observe(coverRequest).collect { state ->
                context.ensureActive()
                if (coverJobs[identity] === context.job && requestedCoverKeys[identity] == key) retainCoverState(identity, state)
            }
        }
        coverJobs[identity] = request
        request.start()
    }

    private fun retainCoverState(identity: BookIdentity, coverState: CoverUiState) {
        val renderableState = preserveRenderableCover(coverStates[identity], coverState)
        coverStates = coverStates + (identity to renderableState)
        retainedCoverOrder.remove(identity)
        retainedCoverOrder += identity
        trimRetainedCoverStates()
    }

    private fun trimRetainedCoverStates() {
        while (coverStates.size > MAX_RETAINED_COVER_STATES) {
            val victim = retainedCoverOrder.firstOrNull { !isCoverVisible(it) } ?: return
            retainedCoverOrder.remove(victim)
            requestedCoverKeys.remove(victim)
            coverStates = coverStates - victim
        }
    }

    suspend fun reload(failureMessage: String) = reloadMutex.withLock {
        val displayRevision = sourceDisplayRevision
        val selectedId = selectedCollectionId
        val hasCurrentProjection = if (selectedId == null) rootLoaded else selectedId in collectionEntryCache
        state = state.copy(
            loading = !hasCurrentProjection,
            refreshing = hasCurrentProjection,
            failure = null,
            refreshFailure = null,
        )
        try {
            preferencesRepository.migrateLegacyRootPresentation(
                listOf(
                    SystemLibraryFilter.ALL,
                    SystemLibraryFilter.CONTINUE,
                    SystemLibraryFilter.READ_LATER,
                ).associate { filter -> tabKey(filter) to defaultTabPresentation(filter) },
            )
            val presentationPreferences = preferencesRepository.preferences.first()
            tabPresentations = presentationPreferences.tabPresentations
            val nextCollections = repository.collections()
            val ledgerOwners = mutableMapOf<String, String?>()
            val nextRootEntries = ownedEntries(repository.libraryEntries(), ledgerOwners)
            val nextContinueEntries = ownedEntries(repository.readerHistoryEntries(), ledgerOwners)
            val nextReadLaterEntries = ownedEntries(repository.readLaterEntries(), ledgerOwners)
            val mirrorSnapshots = repository.remoteMirrorSourceRoots().map { (sourceId, displayName) ->
                Triple(sourceId, displayName, sourceMirrorSnapshot(sourceId))
            }
            val activeMirrorOwners = buildMap {
                for ((sourceId, _, snapshot) in mirrorSnapshots) {
                    if (snapshot != null && !snapshot.binding.frozen) {
                        val owner = if (ledgerOwners.containsKey(sourceId)) {
                            ledgerOwners[sourceId]
                        } else {
                            sourceReconciliationOwner(sourceId).also { ledgerOwners[sourceId] = it }
                        }
                        if (!owner.isNullOrBlank()) put(sourceId, owner)
                    }
                }
            }
            val nextMirrorEntries = ownedEntries(repository.activeMirrorEntries(activeMirrorOwners), ledgerOwners)
            val snapshotMirrorShortcuts = mirrorSnapshots.flatMap { (sourceId, displayName, snapshot) ->
                buildList {
                    add(
                        LibraryMirrorShortcut(
                            sourceId = sourceId,
                            targetId = null,
                            label = displayName,
                            count = snapshot?.takeIf { it.membershipComplete }?.books?.size,
                            frozen = snapshot?.binding?.frozen == true,
                        ),
                    )
                    snapshot?.targets?.forEach { target ->
                        add(
                            LibraryMirrorShortcut(
                                sourceId = sourceId,
                                targetId = target.targetId,
                                label = target.displayName,
                                count = if (snapshot.membershipComplete) snapshot.books.count { it.targetId == target.targetId } else null,
                                frozen = target.frozen || snapshot.binding.frozen,
                            ),
                        )
                    }
                }
            }
            val installedMirrorRoots = runCatching { installedMirrorRootsProvider() }.getOrDefault(emptyList())
            val snapshotRoots = snapshotMirrorShortcuts.filter { it.targetId == null }.associateBy { it.sourceId }
            val rootMirrors = linkedMapOf<String, LibraryMirrorShortcut>().apply {
                putAll(snapshotRoots)
                installedMirrorRoots.forEach { installed ->
                    val snapshot = snapshotRoots[installed.sourceId]
                    put(installed.sourceId, installed.copy(count = snapshot?.count, frozen = installed.frozen || snapshot?.frozen == true))
                }
            }.values
            val mirrorShortcuts = rootMirrors + snapshotMirrorShortcuts.filter { it.targetId != null }
            val structuralIds = buildList {
                nextCollections.filter { it.parentCollectionId == null }
                    .sortedWith(compareBy<LibraryCollection> { it.displayOrder }.thenBy { it.collectionId })
                    .forEach { add(libraryCollectionRootId(it.collectionId)) }
                mirrorShortcuts.filter { it.targetId == null }
                    .sortedWith(compareBy<LibraryMirrorShortcut> { it.label }.thenBy { it.sourceId })
                    .forEach { add(libraryMirrorRootId(it.sourceId)) }
            }
            val normalizedRootNodes = buildList {
                val seen = hashSetOf<String>()
                presentationPreferences.rootNodes.forEach { preference ->
                    if (preference.id in structuralIds && seen.add(preference.id)) add(preference)
                }
                structuralIds.forEach { id -> if (seen.add(id)) add(LibraryRootNodePreference(id, 0)) }
            }
            if (normalizedRootNodes != presentationPreferences.rootNodes) {
                preferencesRepository.updateRootNodes(normalizedRootNodes)
            }
            val nextUpdatePresentationBooks = linkedMapOf<BookIdentity, LibraryBook>().apply {
                nextRootEntries.forEach { entry -> put(entry.book.identity, entry.book) }
                mirrorSnapshots.forEach { (_, _, snapshot) ->
                    snapshot?.takeUnless { it.binding.frozen }?.books?.forEach { mirrorBook ->
                        putIfAbsent(mirrorBook.book.identity, mirrorBook.book)
                    }
                }
                nextMirrorEntries.forEach { entry -> putIfAbsent(entry.book.identity, entry.book) }
            }
            val websiteGroupingSourceIds = mirrorShortcuts.asSequence()
                .map(LibraryMirrorShortcut::sourceId)
                .distinct()
                .filterTo(linkedSetOf()) { sourceId ->
                    presentationPreferences.websiteGroupingBySource[sourceId] == true
                }
            val validSelectedId = selectedId?.takeIf { id -> nextCollections.any { it.collectionId == id } }
            val smartIds = nextCollections.filter { it.kind == CollectionKind.SMART }.mapTo(hashSetOf()) { it.collectionId }
            val application = updateApplication?.takeIf { smartIds.isNotEmpty() }
            val access = application?.updateAccess
            val sourceIds = buildSet {
                nextRootEntries.mapNotNullTo(this) { (it.book.identity as? BookIdentity.Remote)?.sourceId }
                addAll(activeMirrorOwners.keys)
            }
            val admissions = access?.publish { access.readUpdateAdmissions(sourceIds) }.orEmpty()
            val updateScopes = admissions.mapValues { requireNotNull(it.value.read).scope }
            val now = Instant.now()
            var selectedEntries: List<LibraryEntry> = emptyList()
            val collectionCounts = nextCollections.associate { collection ->
                val id = collection.collectionId
                val entries = repository.collectionEntries(id, now, updateScopes, activeMirrorOwners)
                if (id == validSelectedId) selectedEntries = ownedEntries(entries, ledgerOwners)
                id to entries.size
            }
            val publish = publish@{ currentScopes: Boolean ->
                if (sourceDisplayRevision != displayRevision || selectedId != selectedCollectionId) return@publish
                // Restrict stale update-dependent projections, not root pins, manual shelves or history.
                val nextEntries = when {
                    validSelectedId != null -> if (currentScopes || validSelectedId !in smartIds) selectedEntries else emptyList()
                    state.filter == SystemLibraryFilter.CONTINUE -> nextContinueEntries
                    state.filter == SystemLibraryFilter.READ_LATER -> nextReadLaterEntries
                    else -> nextRootEntries
                }
                collectionEntryCache.keys.removeAll(smartIds)
                if (!currentScopes && validSelectedId in smartIds) clearSelection()
                if (validSelectedId != null && (currentScopes || validSelectedId !in smartIds)) {
                    collectionEntryCache[validSelectedId] = nextEntries
                }
                collections = nextCollections
                rootEntries = nextRootEntries
                readLaterEntries = nextReadLaterEntries
                continueEntries = nextContinueEntries
                val seenSearchIds = hashSetOf<BookIdentity>()
                searchableEntries = buildList {
                    for (entry in nextRootEntries) if (seenSearchIds.add(entry.book.identity)) add(entry)
                    for (entry in nextMirrorEntries) if (seenSearchIds.add(entry.book.identity)) add(entry)
                    for (entry in nextReadLaterEntries) if (seenSearchIds.add(entry.book.identity)) add(entry)
                }
                updatePresentationBooks = nextUpdatePresentationBooks
                rootLoaded = true
                selectedCollectionId = validSelectedId
                val localIdentities = nextRootEntries.mapTo(hashSetOf()) { it.book.identity }
                val updateOnlyEntries = state.updates.values.mapNotNull { update ->
                    nextUpdatePresentationBooks[update.identity]
                        ?.takeIf { it.identity !in localIdentities }
                        ?.let { book ->
                            LibraryEntry(
                                book = book,
                                libraryAddedAt = book.addedAt,
                                rating = null,
                                localTags = emptySet(),
                                sourceAvailable = true,
                                reconciliation = null,
                                localMembership = false,
                            )
                        }
                }
                val restoredTab = if (validSelectedId == null) tabPresentation(state.filter) else null
                state = state.copy(
                    entries = nextEntries,
                    rootNodePlacements = normalizedRootNodes.map { LibraryRootNodePlacement(it.id, it.bookOffset) },
                    collectionCounts = if (currentScopes) collectionCounts else collectionCounts - smartIds,
                    updateFilter = if (presentationPreferences.showUpdatesOnly) {
                        LibraryUpdateFilter.UPDATES_ONLY
                    } else {
                        LibraryUpdateFilter.ALL
                    },
                    mirrorShortcuts = qualifyMirrorDestinations(mirrorShortcuts),
                    websiteGroupingSourceIds = websiteGroupingSourceIds,
                    layout = restoredTab?.layout?.let { name ->
                        runCatching { org.tsuyomi.feature.library.LibraryLayout.valueOf(name) }.getOrNull()
                    } ?: state.layout,
                    sortMode = restoredTab?.sortMode?.let { name ->
                        runCatching { LibrarySortMode.valueOf(name) }.getOrNull()
                    } ?: state.sortMode,
                    sortDescending = restoredTab?.sortDescending ?: state.sortDescending,
                    firstVisibleIndex = restoredTab?.firstVisibleIndex ?: state.firstVisibleIndex,
                    firstVisibleOffset = restoredTab?.firstVisibleOffset ?: state.firstVisibleOffset,
                    isRootProjection = validSelectedId == null && state.filter == SystemLibraryFilter.ALL,
                    updateOnlyEntries = updateOnlyEntries,
                    loading = false,
                    refreshing = false,
                )
            }
            if (application == null || access == null) {
                currentCoroutineContext().ensureActive()
                publish(true)
            } else application.publishSmartUpdateProjection(
                isCurrent = { access.readUpdateAdmissions(sourceIds) == admissions },
                publish = publish,
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            state = state.copy(
                loading = false,
                refreshing = false,
                failure = failureMessage.takeUnless { hasCurrentProjection },
                refreshFailure = failureMessage.takeIf { hasCurrentProjection },
            )
        }
    }

    suspend fun restoreLibraryHome() {
        if (selectedCollectionId != null) selectTab(callerTab)
    }

    fun selectCollection(collectionId: String) {
        if (state.filter in setOf(
                SystemLibraryFilter.ALL,
                SystemLibraryFilter.CONTINUE,
                SystemLibraryFilter.READ_LATER,
            )
        ) callerTab = state.filter
        clearSelection()
        selectedCollectionId = collectionId
        val cached = collectionEntryCache[collectionId]
        state = state.copy(
            entries = cached.orEmpty(),
            filter = SystemLibraryFilter.ALL,
            isRootProjection = false,
            loading = cached == null,
            refreshing = false,
            failure = null,
            refreshFailure = null,
            firstVisibleIndex = 0,
            firstVisibleOffset = 0,
        )
    }

    suspend fun selectTab(requested: SystemLibraryFilter) {
        val filter = requested.takeIf {
            it == SystemLibraryFilter.ALL || it == SystemLibraryFilter.CONTINUE || it == SystemLibraryFilter.READ_LATER
        } ?: SystemLibraryFilter.ALL
        if (selectedCollectionId == null && state.filter == filter) return
        if (selectedCollectionId == null) persistCurrentTabPresentation()
        clearSelection()
        selectedCollectionId = null
        callerTab = filter
        filterSortPanelExpanded = false
        val presentation = tabPresentation(filter)
        state = state.copy(
            entries = when (filter) {
                SystemLibraryFilter.CONTINUE -> continueEntries
                SystemLibraryFilter.READ_LATER -> readLaterEntries
                else -> rootEntries
            },
            filter = filter,
            isRootProjection = filter == SystemLibraryFilter.ALL,
            layout = runCatching { org.tsuyomi.feature.library.LibraryLayout.valueOf(presentation.layout) }
                .getOrDefault(defaultTabPresentation(filter).let { org.tsuyomi.feature.library.LibraryLayout.valueOf(it.layout) }),
            sortMode = runCatching { LibrarySortMode.valueOf(presentation.sortMode) }
                .getOrDefault(LibrarySortMode.valueOf(defaultTabPresentation(filter).sortMode)),
            sortDescending = presentation.sortDescending,
            firstVisibleIndex = presentation.firstVisibleIndex,
            firstVisibleOffset = presentation.firstVisibleOffset,
            loading = !rootLoaded,
            refreshing = false,
            failure = null,
            refreshFailure = null,
        )
    }
    // A child page may still own [state] when NavHost first composes the root after Back.
    // Render the cached caller projection until restoreLibraryHome switches the mutable owner.
    fun rootScreenState(): LibraryUiState =
        if (selectedCollectionId == null) state else primaryTabState(callerTab)

    /**
     * Returns the independently restored state for each fixed Library page.
     *
     * The selected page remains [state]'s sole mutable owner. Neighboring Pager pages are
     * read-only projections from their own persisted presentation, so composing them can never
     * overwrite the selected page's viewport or preferences.
     */
    fun primaryTabStates(): Map<SystemLibraryFilter, LibraryUiState> =
        SystemLibraryFilter.primaryTabs.associateWith(::primaryTabState)

    private fun primaryTabState(filter: SystemLibraryFilter): LibraryUiState {
        if (selectedCollectionId == null && state.filter == filter) return state
        val presentation = tabPresentation(filter)
        return state.copy(
            entries = when (filter) {
                SystemLibraryFilter.CONTINUE -> continueEntries
                SystemLibraryFilter.READ_LATER -> readLaterEntries
                else -> rootEntries
            },
            filter = filter,
            isRootProjection = filter == SystemLibraryFilter.ALL,
            layout = runCatching { org.tsuyomi.feature.library.LibraryLayout.valueOf(presentation.layout) }
                .getOrDefault(defaultTabPresentation(filter).let { org.tsuyomi.feature.library.LibraryLayout.valueOf(it.layout) }),
            sortMode = runCatching { LibrarySortMode.valueOf(presentation.sortMode) }
                .getOrDefault(LibrarySortMode.valueOf(defaultTabPresentation(filter).sortMode)),
            sortDescending = presentation.sortDescending,
            firstVisibleIndex = presentation.firstVisibleIndex,
            firstVisibleOffset = presentation.firstVisibleOffset,
            loading = !rootLoaded,
            refreshing = false,
            failure = state.failure.takeUnless { rootLoaded },
            refreshFailure = null,
            selectionKind = null,
            selectedBookIds = emptySet(),
            selectedCollectionIds = emptySet(),
            selectionDialog = null,
        )
    }

    fun updateUnresolved(
        updates: List<org.tsuyomi.shared.librarydomain.UnresolvedUpdate>,
        session: org.tsuyomi.shared.librarydomain.UpdateSessionSummary?,
    ) {
        val byIdentity: Map<BookIdentity, org.tsuyomi.shared.librarydomain.UnresolvedUpdate> = updates.associateBy { it.identity }
        val localIdentities = rootEntries.mapTo(hashSetOf()) { it.book.identity }
        val mirrorOnly = updates.mapNotNull { update ->
            updatePresentationBooks[update.identity]
                ?.takeIf { it.identity !in localIdentities }
                ?.let { book ->
                    LibraryEntry(
                        book = book,
                        libraryAddedAt = book.addedAt,
                        rating = null,
                        localTags = emptySet(),
                        sourceAvailable = true,
                        reconciliation = null,
                        localMembership = false,
                    )
                }
        }
        state = state.copy(updates = byIdentity, updateOnlyEntries = mirrorOnly, updateSession = session)
    }

    // `reload` snapshots `showUpdatesOnly` before its database phase and re-applies it afterwards, so a
    // selection that did not wait for the lock could be reverted by a reload already in flight.
    suspend fun setUpdateFilter(filter: LibraryUpdateFilter) = reloadMutex.withLock {
        state = state.copy(updateFilter = filter)
        preferencesRepository.updateShowUpdatesOnly(filter == LibraryUpdateFilter.UPDATES_ONLY)
    }

    fun setFilterAndSortPanelExpanded(expanded: Boolean) {
        filterSortPanelExpanded = expanded
    }


    private fun tabKey(filter: SystemLibraryFilter): String = "$profileName:${filter.name}"

    private fun defaultTabPresentation(filter: SystemLibraryFilter): LibraryTabPresentationPreferences = when (filter) {
        SystemLibraryFilter.ALL -> LibraryTabPresentationPreferences(sortMode = LibrarySortMode.SMART.name)
        SystemLibraryFilter.CONTINUE -> LibraryTabPresentationPreferences(
            sortMode = LibrarySortMode.RECENT.name,
            sortDescending = true,
        )
        SystemLibraryFilter.READ_LATER -> LibraryTabPresentationPreferences(
            sortMode = LibrarySortMode.ADDED.name,
            sortDescending = true,
        )
        SystemLibraryFilter.UNREAD, SystemLibraryFilter.DORMANT -> defaultTabPresentation(SystemLibraryFilter.ALL)
    }

    private fun tabPresentation(filter: SystemLibraryFilter): LibraryTabPresentationPreferences =
        tabPresentations[tabKey(filter)] ?: defaultTabPresentation(filter)

    private fun currentTabPresentation(): LibraryTabPresentationPreferences = LibraryTabPresentationPreferences(
        layout = state.layout.name,
        sortMode = state.sortMode.name,
        sortDescending = state.sortDescending,
        firstVisibleIndex = state.firstVisibleIndex,
        firstVisibleOffset = state.firstVisibleOffset,
    )

    private suspend fun persistCurrentTabPresentation() {
        if (selectedCollectionId != null || state.filter !in setOf(
                SystemLibraryFilter.ALL,
                SystemLibraryFilter.CONTINUE,
                SystemLibraryFilter.READ_LATER,
            )
        ) return
        val key = tabKey(state.filter)
        val presentation = currentTabPresentation()
        tabPresentations = tabPresentations + (key to presentation)
        preferencesRepository.updateTabPresentation(key, presentation)
    }

    fun updateViewport(firstVisibleIndex: Int, firstVisibleOffset: Int) {
        state = state.copy(
            firstVisibleIndex = firstVisibleIndex.coerceAtLeast(0),
            firstVisibleOffset = firstVisibleOffset.coerceAtLeast(0),
        )
    }

    suspend fun persistViewport(firstVisibleIndex: Int, firstVisibleOffset: Int) {
        updateViewport(firstVisibleIndex, firstVisibleOffset)
        persistCurrentTabPresentation()
    }

    suspend fun cycleLayout() {
        state = state.copy(layout = state.layout.next(), firstVisibleIndex = 0, firstVisibleOffset = 0)
        persistCurrentTabPresentation()
    }

    suspend fun selectSort(mode: LibrarySortMode) {
        state = state.copy(sortMode = mode, firstVisibleIndex = 0, firstVisibleOffset = 0)
        persistCurrentTabPresentation()
    }

    suspend fun selectSortDirection(descending: Boolean) {
        state = state.copy(sortDescending = descending, firstVisibleIndex = 0, firstVisibleOffset = 0)
        persistCurrentTabPresentation()
    }

    fun prepareDraggedBooks(identities: Set<BookIdentity>) {
        require(identities.isNotEmpty())
        state = state.copy(
            selectionKind = LibrarySelectionKind.BOOK,
            selectedBookIds = identities,
            selectedCollectionIds = emptySet(),
        )
    }

    suspend fun manualCollectionIds(identity: BookIdentity): Set<String> = repository.manualCollectionIds(identity)

    suspend fun applyBookDestinations(
        identity: BookIdentity,
        collectionIds: Set<String>,
        failureMessage: String,
    ): Boolean = runCatching {
        require(repository.libraryEntry(identity)?.localMembership == true) { "Book must exist in the local library" }
        val manualIds = collections.asSequence()
            .filter { it.kind == CollectionKind.MANUAL }
            .mapTo(hashSetOf()) { it.collectionId }
        val currentIds = repository.manualCollectionIds(identity) intersect manualIds
        (currentIds - collectionIds).forEach { collectionId -> repository.removeManualMembership(collectionId, identity) }
        (collectionIds - currentIds).forEach { collectionId -> repository.addManualMembership(collectionId, identity) }
        reload(failureMessage)
    }.onFailure {
        collectionMessage = failureMessage
    }.isSuccess

    fun isWebsiteGroupingEnabled(sourceId: String): Boolean = sourceId in state.websiteGroupingSourceIds

    suspend fun setWebsiteGroupingEnabled(
        sourceId: String,
        enabled: Boolean,
        failureMessage: String,
    ): Boolean = runCatching {
        preferencesRepository.updateWebsiteGrouping(sourceId, enabled)
        state = state.copy(
            websiteGroupingSourceIds = if (enabled) {
                state.websiteGroupingSourceIds + sourceId
            } else {
                state.websiteGroupingSourceIds - sourceId
            },
        )
    }.onFailure {
        collectionMessage = failureMessage
    }.isSuccess

    fun requestRootCollectionCreation(moved: Set<BookIdentity>, target: BookIdentity? = null) {
        prepareDraggedBooks(moved + listOfNotNull(target))
        state = state.copy(selectionDialog = LibrarySelectionDialog.CREATE_COLLECTION)
    }

    private fun currentRootItems(): List<LibraryRootItem> = buildLibraryRootItems(
        entries = state.projectedEntries(),
        collections = collections,
        collectionCounts = state.collectionCounts,
        mirrors = state.mirrorShortcuts.filter { it.targetId == null },
        placements = state.rootNodePlacements,
        customOrder = true,
    )

    suspend fun reorderRootBooks(
        moved: Set<BookIdentity>,
        destinationIndex: Int,
        failureMessage: String,
    ): Boolean = runCatching {
        require(state.isRootProjection && state.sortMode == LibrarySortMode.CUSTOM)
        val current = currentRootItems()
        val moving = current.filterIsInstance<LibraryRootItem.Book>().filter { it.entry.book.identity in moved }
        require(moving.isNotEmpty())
        val remaining = current.filterNot { item ->
            item is LibraryRootItem.Book && item.entry.book.identity in moved
        }.toMutableList()
        val removedBefore = current.take(destinationIndex.coerceIn(0, current.size)).count { item ->
            item is LibraryRootItem.Book && item.entry.book.identity in moved
        }
        remaining.addAll((destinationIndex - removedBefore).coerceIn(0, remaining.size), moving)
        persistRootSequence(remaining)
        clearSelection()
        reload(failureMessage)
    }.onFailure {
        collectionMessage = failureMessage
    }.isSuccess

    suspend fun reorderRootNode(
        id: String,
        destinationIndex: Int,
        failureMessage: String,
    ): Boolean = runCatching {
        require(state.isRootProjection && state.sortMode == LibrarySortMode.CUSTOM)
        val current = currentRootItems()
        val moving = current.single { it.key == id && it !is LibraryRootItem.Book }
        val oldIndex = current.indexOf(moving)
        val remaining = current.filterNot { it.key == id }.toMutableList()
        val adjusted = (destinationIndex - if (oldIndex in 0 until destinationIndex) 1 else 0)
            .coerceIn(0, remaining.size)
        remaining.add(adjusted, moving)
        persistRootSequence(remaining)
        reload(failureMessage)
    }.onFailure {
        collectionMessage = failureMessage
    }.isSuccess

    private suspend fun persistRootSequence(items: List<LibraryRootItem>) {
        val bookOrder = items.filterIsInstance<LibraryRootItem.Book>().map { it.entry.book.identity }
        repository.reorderLibrary(bookOrder)
        var bookOffset = 0
        val placements = buildList {
            items.forEach { item ->
                when (item) {
                    is LibraryRootItem.Book -> bookOffset++
                    is LibraryRootItem.Collection, is LibraryRootItem.Mirror -> add(
                        LibraryRootNodePreference(item.key, bookOffset),
                    )
                }
            }
        }
        preferencesRepository.updateRootNodes(placements)
        state = state.copy(rootNodePlacements = placements.map { LibraryRootNodePlacement(it.id, it.bookOffset) })
    }

    fun openOrToggleEntry(entry: LibraryEntry) {
        if (state.selectionKind == LibrarySelectionKind.BOOK) {
            toggleBookSelection(entry.book.identity)
        } else {
            selectedEntry = entry
            tagDraft = entry.localTags.joinToString("，")
        }
    }

    fun longPressBook(identity: BookIdentity) {
        when (state.selectionKind) {
            null, LibrarySelectionKind.BOOK -> {
                if (identity !in state.selectedBookIds) {
                    state = state.copy(
                        selectionKind = LibrarySelectionKind.BOOK,
                        selectedBookIds = state.selectedBookIds + identity,
                    )
                }
            }
            LibrarySelectionKind.COLLECTION -> Unit
        }
    }

    fun toggleBookSelection(identity: BookIdentity) {
        if (state.selectionKind != null && state.selectionKind != LibrarySelectionKind.BOOK) return
        val selected = if (identity in state.selectedBookIds) {
            state.selectedBookIds - identity
        } else {
            state.selectedBookIds + identity
        }
        state = state.copy(
            selectionKind = LibrarySelectionKind.BOOK.takeIf { selected.isNotEmpty() },
            selectedBookIds = selected,
        )
    }
    fun longPressCollection(collectionId: String) {
        if (collectionId !in visibleCollectionIds()) return
        when (state.selectionKind) {
            null, LibrarySelectionKind.COLLECTION -> {
                if (collectionId !in state.selectedCollectionIds) {
                    state = state.copy(
                        selectionKind = LibrarySelectionKind.COLLECTION,
                        selectedCollectionIds = state.selectedCollectionIds + collectionId,
                    )
                }
            }
            LibrarySelectionKind.BOOK -> Unit
        }
    }

    fun toggleCollectionSelection(collectionId: String) {
        if (state.selectionKind != null && state.selectionKind != LibrarySelectionKind.COLLECTION) return
        if (collectionId !in visibleCollectionIds()) return
        val selected = if (collectionId in state.selectedCollectionIds) {
            state.selectedCollectionIds - collectionId
        } else {
            state.selectedCollectionIds + collectionId
        }
        state = state.copy(
            selectionKind = LibrarySelectionKind.COLLECTION.takeIf { selected.isNotEmpty() },
            selectedCollectionIds = selected,
        )
    }
    fun visibleCollectionIds(): Set<String> = if (selectedCollectionId == null && state.filter != SystemLibraryFilter.ALL) {
        emptySet()
    } else collections.asSequence()
        .filter { it.parentCollectionId == selectedCollectionId }
        .mapTo(linkedSetOf()) { it.collectionId }

    fun hasApplicableLocalRemoval(
        identities: Set<BookIdentity> = state.selectedBookIds,
        filter: SystemLibraryFilter = state.filter,
        collectionId: String? = selectedCollectionId,
    ): Boolean {
        if (identities.isEmpty()) return false
        if (collectionId != null && collections.firstOrNull { it.collectionId == collectionId }?.kind == CollectionKind.MANUAL) {
            return true
        }
        val entriesById = buildMap(searchableEntries.size + state.entries.size) {
            searchableEntries.forEach { put(it.book.identity, it) }
            continueEntries.forEach { put(it.book.identity, it) }
            readLaterEntries.forEach { put(it.book.identity, it) }
            rootEntries.forEach { put(it.book.identity, it) }
            state.entries.forEach { put(it.book.identity, it) }
        }
        if (filter == SystemLibraryFilter.READ_LATER) {
            return identities.all { entriesById[it]?.readLater == true }
        }
        return identities.all { entriesById[it]?.localMembership == true }
    }
    fun localRemoveSelectionLabel(
        filter: SystemLibraryFilter = state.filter,
        collectionId: String? = selectedCollectionId,
    ): String = when {
        collectionId != null && collections.firstOrNull { it.collectionId == collectionId }?.kind == CollectionKind.MANUAL ->
            "移出收藏夹"
        filter == SystemLibraryFilter.READ_LATER -> "移出稍后再读"
        else -> "移出书架"
    }

    fun clearSelection() {
        state = state.copy(
            selectionKind = null,
            selectedBookIds = emptySet(),
            selectedCollectionIds = emptySet(),
            selectionDialog = null,
        )
        deletionPreview = null
        deletionError = null
        deletionConfirmEnabled = false
    }

    fun toggleAllVisibleSelection(visibleBookIds: Set<BookIdentity>? = null) {
        when (state.selectionKind) {
            LibrarySelectionKind.BOOK -> {
                val visible = visibleBookIds ?: state.projectedEntries().mapTo(linkedSetOf()) { it.book.identity }
                val allSelected = visible.isNotEmpty() && state.selectedBookIds.containsAll(visible)
                val selected = if (allSelected) state.selectedBookIds - visible else state.selectedBookIds + visible
                state = state.copy(
                    selectionKind = LibrarySelectionKind.BOOK.takeIf { selected.isNotEmpty() },
                    selectedBookIds = selected,
                )
            }
            LibrarySelectionKind.COLLECTION -> {
                val visible = visibleCollectionIds()
                val allSelected = visible.isNotEmpty() && state.selectedCollectionIds.containsAll(visible)
                val selected = if (allSelected) state.selectedCollectionIds - visible else state.selectedCollectionIds + visible
                state = state.copy(
                    selectionKind = LibrarySelectionKind.COLLECTION.takeIf { selected.isNotEmpty() },
                    selectedCollectionIds = selected,
                )
            }
            null -> Unit
        }
    }

    fun requestSelectionDialog(dialog: LibrarySelectionDialog) {
        if (state.selectedBookIds.isNotEmpty() || state.selectedCollectionIds.isNotEmpty()) {
            state = state.copy(selectionDialog = dialog)
        }
    }

    fun dismissSelectionDialog() {
        state = state.copy(selectionDialog = null)
        deletionPreview = null
        deletionError = null
        deletionConfirmEnabled = false
    }

    fun requestBookDropOnBook(moved: Set<BookIdentity>, target: BookIdentity) {
        requestRootCollectionCreation(moved, target)
    }

    suspend fun createCollectionFromSelection(title: String, failureMessage: String): Boolean = runCatching {
        val selected = state.selectedBookIds
        require(selected.isNotEmpty())
        val now = Instant.now()
        val collectionId = UUID.randomUUID().toString()
        repository.createManualCollectionWithMemberships(
            LibraryCollection(
                collectionId = collectionId,
                kind = CollectionKind.MANUAL,
                title = title.trim(),
                parentCollectionId = null,
                displayOrder = collections.size.toLong(),
                createdAt = now,
                updatedAt = now,
            ),
            selected,
        )
        val existingPlacements = state.rootNodePlacements
        val newPlacement = LibraryRootNodePlacement(libraryCollectionRootId(collectionId), 0)
        val placements = listOf(newPlacement) + existingPlacements.filterNot { it.id == newPlacement.id }
        preferencesRepository.updateRootNodes(placements.map { LibraryRootNodePreference(it.id, it.bookOffset) })
        state = state.copy(rootNodePlacements = placements)
        clearSelection()
        reload(failureMessage)
    }.onFailure {
        collectionMessage = failureMessage
    }.isSuccess

    suspend fun addSelectionToCollection(collectionId: String, failureMessage: String): Boolean = runCatching {
        when (state.selectionKind) {
            LibrarySelectionKind.BOOK -> repository.addManualMemberships(collectionId, state.selectedBookIds)
            LibrarySelectionKind.COLLECTION -> {
                require(collectionId !in state.selectedCollectionIds)
                state.selectedCollectionIds.forEachIndexed { index, selectedId ->
                    repository.updateCollectionPresentation(
                        selectedId,
                        collectionId,
                        collections.size.toLong() + index,
                    )
                }
            }
            null -> error("No active selection")
        }
        clearSelection()
        reload(failureMessage)
    }.isSuccess

    suspend fun removeBooksLocally(
        identities: Set<BookIdentity>,
        failureMessage: String,
        forceRootScope: Boolean = false,
    ): List<String>? = removeBooksLocallyInternal(identities, failureMessage, forceRootScope)
    suspend fun removeSelection(
        failureMessage: String,
        changedMessage: String = failureMessage,
        forceRootScope: Boolean = false,
    ): Boolean {
        deletionPreview?.let { plan ->
            if (!deletionConfirmEnabled) return false
            deletionConfirmEnabled = false
            return deleteCollections(plan, failureMessage, changedMessage)
        }
        if (state.selectionKind == LibrarySelectionKind.COLLECTION) return false
        return removeBooksLocallyInternal(state.selectedBookIds, failureMessage, forceRootScope) != null
    }
    private suspend fun removeBooksLocallyInternal(
        identities: Set<BookIdentity>,
        failureMessage: String,
        forceRootScope: Boolean = false,
    ): List<String>? {
        if (identities.isEmpty()) {
            clearSelection()
            reload(failureMessage)
            return emptyList()
        }
        return try {
            val manualCollectionId = if (forceRootScope) null
            else selectedCollectionId?.takeIf { currentCollection()?.kind == CollectionKind.MANUAL }
            val titles = when {
                manualCollectionId != null -> {
                    val members = repository.collectionEntries(manualCollectionId).associateBy { it.book.identity }
                    val targets = identities.filter { it in members }
                    val removedTitles = targets.map { id -> members.getValue(id).book.title }
                    if (targets.isNotEmpty()) repository.removeManualMemberships(manualCollectionId, targets.toSet())
                    removedTitles
                }
                !forceRootScope && state.filter == SystemLibraryFilter.READ_LATER -> {
                    val readLaters = repository.readLaterEntries().associateBy { it.book.identity }
                    val targets = identities.filter { it in readLaters }
                    val removedTitles = targets.map { id -> readLaters.getValue(id).book.title }
                    targets.forEach { repository.setReadLater(it, false) }
                    removedTitles
                }
                else -> {
                    val pinned = repository.libraryEntries().associateBy { it.book.identity }
                    val targets = identities.filter { it in pinned }
                    val removedTitles = targets.map { id -> pinned.getValue(id).book.title }
                    if (targets.isNotEmpty()) repository.removeFromLibrary(targets.toSet())
                    removedTitles
                }
            }
            clearSelection()
            reload(failureMessage)
            titles
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            collectionMessage = failureMessage
            null
        }
    }

    fun pauseDeletionConfirmation() {
        deletionConfirmEnabled = false
        deletionError = null
    }

    suspend fun requestCollectionDeletion(
        ids: Set<String>, failureMessage: String,
        policy: CollectionDeletionPolicy = CollectionDeletionPolicy.REPARENT_CHILDREN,
    ) {
        deletionConfirmEnabled = false
        try {
            deletionPreview = repository.previewCollectionDeletion(ids, policy)
            deletionError = null
            deletionConfirmEnabled = true
            state = state.copy(selectionDialog = LibrarySelectionDialog.CONFIRM_REMOVE)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            collectionMessage = failureMessage
            deletionError = failureMessage
        }
    }

    suspend fun deleteCollections(
        plan: CollectionDeletionPlan, failureMessage: String, changedMessage: String = failureMessage,
    ): Boolean {
        try {
            if (!repository.deleteCollections(plan)) {
                deletionPreview = repository.previewCollectionDeletion(plan.selectedIds, plan.policy)
                deletionError = changedMessage
                deletionConfirmEnabled = true
                return false
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            deletionError = failureMessage
            deletionConfirmEnabled = true
            return false
        }
        clearSelection()
        reload(failureMessage)
        return true
    }


    suspend fun reorderBooks(
        moved: Set<BookIdentity>,
        destinationIndex: Int,
        failureMessage: String,
    ): Boolean = runCatching {
        require(selectedCollectionId != null && state.sortMode == LibrarySortMode.CUSTOM &&
            state.filter == SystemLibraryFilter.ALL)
        val current = state.entries.map { it.book.identity }
        val moving = current.filter { it in moved }
        require(moving.isNotEmpty())
        val remaining = current.filterNot { it in moved }.toMutableList()
        val removedBeforeDestination = current.take(destinationIndex.coerceIn(0, current.size)).count { it in moved }
        val adjustedDestination = (destinationIndex - removedBeforeDestination).coerceIn(0, remaining.size)
        remaining.addAll(adjustedDestination, moving)
        val collectionId = requireNotNull(selectedCollectionId)
        require(currentCollection()?.kind == CollectionKind.MANUAL)
        repository.reorderManualMemberships(collectionId, remaining)
        clearSelection()
        reload(failureMessage)
    }.isSuccess

    private fun currentCollection(): LibraryCollection? =
        selectedCollectionId?.let { id -> collections.firstOrNull { it.collectionId == id } }

    fun updateTagDraft(value: String) {
        tagDraft = value
    }
    fun toggleTagLayout() {
        tagLayout = if (tagLayout == LibraryTagLayout.CHIPS) LibraryTagLayout.LIST else LibraryTagLayout.CHIPS
    }

    suspend fun resolveEntry(identity: BookIdentity?) {
        selectedEntry = identity?.let { key ->
            ownedEntries(repository.libraryEntries().filter { it.book.identity == key }).firstOrNull()
        }
        selectedEntry?.let { tagDraft = it.localTags.joinToString("，") }
    }

    suspend fun createManualCollection(
        title: String, selectedBooks: Set<BookIdentity>, failureMessage: String,
        draftId: String,
    ): Boolean {
        if (title.isBlank() || title.trim().length > 256) return false
        try {
            val existing = repository.collections().firstOrNull { it.collectionId == draftId }
            if (existing == null) {
                val now = Instant.now()
                repository.createManualCollectionWithMemberships(
                    LibraryCollection(draftId, CollectionKind.MANUAL, title.trim(), null,
                        collections.size.toLong(), now, now),
                    selectedBooks,
                )
            } else if (existing.kind != CollectionKind.MANUAL || existing.title != title.trim() ||
                repository.collectionEntries(draftId).mapTo(hashSetOf()) { it.book.identity } != selectedBooks
            ) return false
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            collectionMessage = failureMessage
            return false
        }
        reload(failureMessage)
        return true
    }

    suspend fun saveSmartCollection(
        collectionId: String?, title: String, tree: SmartDraftNode.Group, failureMessage: String,
        draftId: String = UUID.randomUUID().toString(),
    ): Boolean {
        if (title.isBlank() || title.trim().length > 512 || tree.nodeCount() > 128) return false
        try {
            val rule = buildSmartRule(tree)
            SmartRuleValidator.requireValid(rule)
            if (collectionId == null) {
                val existing = repository.collections().firstOrNull { it.collectionId == draftId }
                if (existing == null) {
                    val now = Instant.now()
                    repository.createSmartCollection(
                        LibraryCollection(draftId, CollectionKind.SMART, title.trim(), null,
                            collections.size.toLong(), now, now), rule,
                    )
                } else if (existing.kind == CollectionKind.SMART) {
                    // Creation may have committed before reload was cancelled. This UUID still owns the draft.
                    repository.updateSmartCollection(draftId, title, rule)
                } else return false
            } else {
                repository.updateSmartCollection(collectionId, title, rule)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            collectionMessage = failureMessage
            return false
        }
        reload(failureMessage)
        return true
    }

    suspend fun collectionRuleDraft(collectionId: String): CollectionRuleDraft? {
        val collection = collections.firstOrNull { it.collectionId == collectionId && it.kind == CollectionKind.SMART }
            ?: return null
        val root = repository.smartRule(collectionId)?.root ?: return null
        fun convert(node: SmartRuleNode): SmartDraftNode {
            var current = node
            var negations = 0
            while (current is SmartRuleNode.Not) {
                negations++
                current = current.child
            }
            return when (current) {
                is SmartRuleNode.All -> SmartDraftNode.Group(true, current.children.map(::convert), negations)
                is SmartRuleNode.Any -> SmartDraftNode.Group(false, current.children.map(::convert), negations)
                is SmartRuleNode.Predicate -> SmartDraftNode.Condition(
                    draft = draftFromPredicate(current.value),
                    negations = negations,
                    originalPredicateJson = SmartRuleCodec.encode(SmartRule(root = current)),
                )
                is SmartRuleNode.Not -> error("negation already unwrapped")
            }
        }
        val converted = convert(root)
        val tree = if (converted is SmartDraftNode.Group) converted else
            SmartDraftNode.Group(true, listOf(converted), syntheticRoot = true)
        return CollectionRuleDraft(collection.title, tree)
    }

    private fun draftFromPredicate(predicate: SmartPredicate): SmartConditionDraft {
        val (field, value) = when (predicate) {
            is SmartPredicate.SourceIn -> SmartField.SOURCE to formatSmartTerms(predicate.sourceIds)
            is SmartPredicate.InManualCollection -> SmartField.MANUAL_COLLECTION to formatSmartTerms(predicate.collectionIds)
            is SmartPredicate.TagContains -> SmartField.TAG to formatSmartTerms(predicate.tags)
            is SmartPredicate.FacetIn -> SmartField.FACET to formatSmartTerms(predicate.facetIds)
            is SmartPredicate.TitleContains -> SmartField.TITLE to formatSmartTerms(predicate.terms)
            is SmartPredicate.AuthorContains -> SmartField.AUTHOR to formatSmartTerms(predicate.terms)
            is SmartPredicate.StatusIn -> SmartField.STATUS to predicate.statuses.joinToString(",") { it.name.lowercase() }
            is SmartPredicate.RatingBetween -> SmartField.RATING to "${predicate.minimum ?: ""},${predicate.maximum ?: ""}"
            is SmartPredicate.AddedWithinDays -> SmartField.ADDED_WITHIN_DAYS to predicate.days.toString()
            is SmartPredicate.LastReadWithinDays -> SmartField.LAST_READ_WITHIN_DAYS to predicate.days.toString()
            is SmartPredicate.MetadataUpdatedWithinDays -> SmartField.METADATA_UPDATED_WITHIN_DAYS to predicate.days.toString()
            is SmartPredicate.ProgressIn -> SmartField.PROGRESS to predicate.states.joinToString(",") { it.name.lowercase() }
            SmartPredicate.HasUnresolvedUpdate -> SmartField.UNRESOLVED_UPDATE to ""
            SmartPredicate.IsDormantSource -> SmartField.DORMANT_SOURCE to ""
        }
        return SmartConditionDraft(field, value, matchAllTags = (predicate as? SmartPredicate.TagContains)?.mode == MatchMode.ALL,
            facetSourceId = (predicate as? SmartPredicate.FacetIn)?.sourceId.orEmpty())
    }

    fun unchangedPredicate(node: SmartDraftNode.Condition): Boolean = node.originalPredicateJson?.let {
        val original = SmartRuleCodec.decode(it).getOrNull()?.root as? SmartRuleNode.Predicate ?: return@let false
        node.draft == draftFromPredicate(original.value)
    } ?: false


    suspend fun saveTags(failureMessage: String) {
        val entry = selectedEntry ?: return
        repository.setLocalTags(entry.book.identity, tagDraft.split(',', '，'))
        reload(failureMessage)
        refreshSelectedFromVisibleEntries(entry.book.identity)
    }

    suspend fun setRating(rating: Int?, failureMessage: String) {
        val entry = selectedEntry ?: return
        repository.setRating(entry.book.identity, rating)
        reload(failureMessage)
        refreshSelectedFromVisibleEntries(entry.book.identity)
    }

    suspend fun toggleReadLater(failureMessage: String) {
        val entry = selectedEntry ?: return
        repository.setReadLater(entry.book.identity, !entry.readLater)
        reload(failureMessage)
        refreshSelectedFromVisibleEntries(entry.book.identity)
    }

    suspend fun removeSelected() {
        selectedEntry?.let { repository.removeFromLibrary(it.book.identity) }
    }

    fun setRemoteRetryState(enabled: Boolean, message: String?) {
        remoteRetryEnabled = enabled
        remoteRetryMessage = message
    }

    fun beginRemoteRetry() {
        remoteRetryEnabled = false
    }

    fun refreshSelectedFromVisibleEntries(identity: BookIdentity) {
        selectedEntry = state.entries.firstOrNull { it.book.identity == identity }
    }

    internal fun savedCollectionId(): String = selectedCollectionId.orEmpty()

    private fun buildSmartRule(tree: SmartDraftNode.Group): SmartRule {
        fun values(raw: String): Set<String> = requireNotNull(parseSmartTerms(raw)).toSet()

        fun build(node: SmartDraftNode): SmartRuleNode {
            val base: SmartRuleNode = when (node) {
                is SmartDraftNode.Group -> {
                    val children = node.children.map(::build)
                    if (node.matchAll) SmartRuleNode.All(children) else SmartRuleNode.Any(children)
                }
                is SmartDraftNode.Condition -> {
                    val draft = node.draft
                    val original = if (unchangedPredicate(node))
                        SmartRuleCodec.decode(requireNotNull(node.originalPredicateJson)).getOrThrow().root as SmartRuleNode.Predicate
                    else null
                    original ?: run {
                        val parsedValues = values(draft.value)
                        val predicate: SmartPredicate = when (draft.field) {
                            SmartField.SOURCE -> SmartPredicate.SourceIn(parsedValues)
                            SmartField.MANUAL_COLLECTION -> SmartPredicate.InManualCollection(parsedValues)
                            SmartField.TAG -> SmartPredicate.TagContains(if (draft.matchAllTags) MatchMode.ALL else MatchMode.ANY, parsedValues)
                            SmartField.FACET -> SmartPredicate.FacetIn(draft.facetSourceId, parsedValues)
                            SmartField.TITLE -> SmartPredicate.TitleContains(parsedValues)
                            SmartField.AUTHOR -> SmartPredicate.AuthorContains(parsedValues)
                            SmartField.STATUS -> SmartPredicate.StatusIn(
                                parsedValues.mapTo(linkedSetOf()) { PublicationStatus.valueOf(it.uppercase()) },
                            )
                            SmartField.RATING -> {
                                val range = draft.value.split(',', '，').map { it.trim() }
                                SmartPredicate.RatingBetween(range.getOrNull(0)?.toDoubleOrNull(), range.getOrNull(1)?.toDoubleOrNull())
                            }
                            SmartField.ADDED_WITHIN_DAYS -> SmartPredicate.AddedWithinDays(draft.value.trim().toLong())
                            SmartField.LAST_READ_WITHIN_DAYS -> SmartPredicate.LastReadWithinDays(draft.value.trim().toLong())
                            SmartField.METADATA_UPDATED_WITHIN_DAYS -> SmartPredicate.MetadataUpdatedWithinDays(draft.value.trim().toLong())
                            SmartField.PROGRESS -> SmartPredicate.ProgressIn(
                                parsedValues.mapTo(linkedSetOf()) { ProgressState.valueOf(it.uppercase()) },
                            )
                            SmartField.UNRESOLVED_UPDATE -> SmartPredicate.HasUnresolvedUpdate
                            SmartField.DORMANT_SOURCE -> SmartPredicate.IsDormantSource
                        }
                        SmartRuleNode.Predicate(predicate)
                    }
                }
            }
            var wrapped = base
            repeat(node.negations) { wrapped = SmartRuleNode.Not(wrapped) }
            return wrapped
        }
        return SmartRule(root = if (tree.syntheticRoot && tree.children.size == 1 && tree.matchAll && tree.negations == 0)
            build(tree.children.single()) else build(tree))
    }

    internal fun savedCallerTab(): SystemLibraryFilter = callerTab

    internal companion object {
        private const val MAX_RETAINED_COVER_STATES = 32

        fun restored(
            repository: RoomLibraryRepository,
            preferencesRepository: LibraryPreferencesRepository,
            profileName: String,
            collectionId: String,
            tagDraft: String,
            filterName: String,
            layoutName: String,
            sortModeName: String,
            sortDescending: String,
            firstVisibleIndex: String,
            firstVisibleOffset: String,
            tagLayoutName: String,
        ): LibraryFlowController = LibraryFlowController(
            repository,
            preferencesRepository,
            profileName,
            collectionId.ifEmpty { null },
            tagDraft,
            runCatching { LibraryTagLayout.valueOf(tagLayoutName) }.getOrDefault(LibraryTagLayout.CHIPS),
            runCatching { SystemLibraryFilter.valueOf(filterName) }.getOrDefault(SystemLibraryFilter.ALL),
            runCatching { org.tsuyomi.feature.library.LibraryLayout.valueOf(layoutName) }
                .getOrDefault(org.tsuyomi.feature.library.LibraryLayout.GRID),
            runCatching { LibrarySortMode.valueOf(sortModeName) }.getOrDefault(LibrarySortMode.SMART),
            sortDescending.toBooleanStrictOrNull() ?: false,
            firstVisibleIndex.toIntOrNull()?.coerceAtLeast(0) ?: 0,
            firstVisibleOffset.toIntOrNull()?.coerceAtLeast(0) ?: 0,
        )
    }
}

@Composable
internal fun rememberLibraryFlowController(
    repository: RoomLibraryRepository,
    preferencesRepository: LibraryPreferencesRepository,
    profileName: String,
): LibraryFlowController {
    val saver = remember(repository, preferencesRepository, profileName) {
        listSaver<LibraryFlowController, String>(
            save = {
                listOf(
                    it.savedCollectionId(),
                    it.tagDraft,
                    it.savedCallerTab().name,
                    it.state.layout.name,
                    it.state.sortMode.name,
                    it.state.sortDescending.toString(),
                    it.state.firstVisibleIndex.toString(),
                    it.state.firstVisibleOffset.toString(),
                    it.tagLayout.name,
                )
            },
            restore = {
                LibraryFlowController.restored(
                    repository,
                    preferencesRepository,
                    profileName,
                    it[0],
                    it[1],
                    it[2],
                    it[3],
                    it[4],
                    it[5],
                    it[6],
                    it[7],
                    it.getOrElse(8) { LibraryTagLayout.CHIPS.name },
                )
            },
        )
    }
    return rememberSaveable(saver = saver) {
        LibraryFlowController(repository, preferencesRepository, profileName)
    }
}
