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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
import org.tsuyomi.core.library.UpdateCoordinator
import org.tsuyomi.shared.librarydomain.UnresolvedUpdate
import org.tsuyomi.shared.librarydomain.UpdateAccess
import org.tsuyomi.shared.librarydomain.UpdateReadAuthority
import org.tsuyomi.shared.librarydomain.UpdateUndo
import org.tsuyomi.shared.librarydomain.UpdateSourceAdmission
import org.tsuyomi.core.database.LibraryChanges
import org.tsuyomi.core.database.LibraryMirrorSummary
import org.tsuyomi.core.database.withLibraryChanges
import org.tsuyomi.core.database.refreshReaderCards
import org.tsuyomi.core.database.mirrorUpdateBooks
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.preferences.LibraryPresentationPreferences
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
    internal val profileName: String,
    initialCollectionId: String?,
    initialTagDraft: String,
    initialTagLayout: LibraryTagLayout,
    initialFilter: SystemLibraryFilter,
    initialLayout: org.tsuyomi.feature.library.LibraryLayout,
    initialSortMode: LibrarySortMode,
    initialSortDescending: Boolean,
    initialFirstVisibleIndex: Int,
    initialFirstVisibleOffset: Int,
    private val hasSavedPresentation: Boolean = false,
) {
    private var mirrorSummary: suspend (String) -> LibraryMirrorSummary? = { null }
    private var mirrorInventoryReady = true

    fun configureMirrorSummaries(inventoryReady: Boolean = true, provider: suspend (String) -> LibraryMirrorSummary?) {
        mirrorSummary = provider
        if (mirrorInventoryReady == inventoryReady) return
        mirrorInventoryReady = inventoryReady
        if (!inventoryReady && state.collectionCounts.isNotEmpty()) {
            val smart = collections.filter { it.kind == CollectionKind.SMART }.mapTo(hashSetOf()) { it.collectionId }
            if (smart.isNotEmpty()) state = state.copy(collectionCounts = state.collectionCounts - smart)
        }
        // Discovery can finish with no installed packages and hence no package-list change.
        invalidateSources()
    }

    fun configureSourceMirrorSnapshots(provider: suspend (String) -> org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot?) {
        mirrorSummary = { source ->
            provider(source)?.let { snapshot ->
                LibraryMirrorSummary(snapshot.binding, snapshot.targets, snapshot.books.size.takeIf { snapshot.membershipComplete },
                    snapshot.books.mapNotNull { it.targetId }.groupingBy { it }.eachCount(), sourceReconciliationOwner(source).orEmpty())
            }
        }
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

    private suspend fun ownedEntries(entries: List<LibraryEntry>, owners: MutableMap<String, String?> = mutableMapOf()): List<LibraryEntry> {
        val groups = mutableMapOf<String, MutableSet<String>>()
        for (entry in entries) {
            val id = entry.book.identity as? BookIdentity.Remote ?: continue
            groups.getOrPut(id.sourceId) { linkedSetOf() }.add(id.remoteBookId)
        }
        if (groups.isEmpty()) return entries
        val records = groups.mapValues { (source, ids) ->
            if (source !in owners) owners[source] = sourceReconciliationOwner(source)
            owners[source]?.let { repository.bookReconciliations(source, ids, it) }.orEmpty()
        }
        return entries.map { entry ->
            val remote = entry.book.identity as? BookIdentity.Remote ?: return@map entry
            val record = records[remote.sourceId]?.get(remote.remoteBookId)
            if (entry.reconciliation == record?.state && entry.reconciliationOperation == record?.operation) entry else
                entry.copy(reconciliation = record?.state, reconciliationOperation = record?.operation)
        }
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

    internal var liveFirstVisibleIndex = initialFirstVisibleIndex.coerceAtLeast(0)
        private set
    internal var liveFirstVisibleOffset = initialFirstVisibleOffset.coerceAtLeast(0)
        private set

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

    private fun retireCoverLease(sourceId: String) {
        val lease = coverLeases.remove(sourceId)
        fun matches(id: BookIdentity) = id is BookIdentity.Remote && id.sourceId == sourceId
        coverPresentations.removeWhere { matches(it.identity) }
        coverJobs.keys.filter(::matches).forEach { coverJobs.remove(it)?.cancel() }
        requestedCoverKeys.keys.removeAll(::matches)
        retainedCoverOrder.removeAll(::matches)
        if (coverStates.keys.any(::matches)) coverStates = coverStates.filterKeys { !matches(it) }
        lease?.close?.invoke()
    }
    private var coverScope: CoroutineScope? = null
    private var coverPublications: LocalPublicationManager? = null
    private val publicationCoverConcurrency = Semaphore(2)
    private data class CoverKey(
        val identity: BookIdentity,
        val url: String?,
        val referrer: String?,
        val purpose: org.tsuyomi.shared.sourcecontract.MediaPurpose,
        val originalSha256: String?,
        val originalAvailable: Boolean?,
        val coverResourceId: String?,
    )
    private val coverPresentations = CoverPresentations<CoverKey>(MAX_RETAINED_COVER_STATES)
    private val visibleCoverBooks = linkedMapOf<CoverKey, LibraryBook>()
    private val coverVisibilityCounts = mutableMapOf<CoverKey, Int>()
    private val requestedCoverKeys = mutableMapOf<BookIdentity, CoverKey>()
    private val coverJobs = mutableMapOf<BookIdentity, Job>()
    private val retainedCoverOrder = linkedSetOf<BookIdentity>()
    private var rootEntries by mutableStateOf<List<LibraryEntry>>(emptyList())
    private var readLaterEntries: List<LibraryEntry> = emptyList()
    private var continueEntries: List<LibraryEntry> = emptyList()
    var searchableEntries by mutableStateOf<List<LibraryEntry>>(emptyList())
        private set
    var updatePresentationBooks by mutableStateOf<Map<BookIdentity, LibraryBook>>(emptyMap())
        private set
    private val loadedTabs = mutableSetOf<SystemLibraryFilter>()
    private var subscription: LibrarySubscription? = null
    private var shelfRevision = 0L
    private var lastFailureMessage: String? = null
    private var ruleDependencies = emptyMap<String, Set<String>>()
    private class SmartSources {
        val retired = mutableSetOf<String>()
        val updates = mutableSetOf<String>()
    }
    private val countSources = mutableMapOf<String, SmartSources>()
    private var activeOwners = emptyMap<String, String>()
    private var restoredPreferences = false
    private val restoredPresentationFilter: SystemLibraryFilter? = initialFilter.takeIf { hasSavedPresentation }
    private var lastPresentationPreferences: LibraryPresentationPreferences? = null
    private var pendingUpdateFilterMutation: LibraryUpdateFilter? = null
    private val pendingWebsiteGroupingMutations = mutableMapOf<String, Boolean>()
    private val pendingTabLayoutMutations = mutableMapOf<SystemLibraryFilter, org.tsuyomi.feature.library.LibraryLayout>()
    private val pendingTabSortModeMutations = mutableMapOf<SystemLibraryFilter, LibrarySortMode>()
    private val pendingTabSortDirectionMutations = mutableMapOf<SystemLibraryFilter, Boolean>()
    private val pendingTabViewportMutations = mutableMapOf<SystemLibraryFilter, Pair<Int, Int>>()
    private var lifecycleManaged = false
    internal var hasUpdateSnapshot by mutableStateOf(false)

    /** Detail and Reader share just the calling page, never the search catalogue or pager neighbours. */
    fun releaseBookLists(retainCaller: Boolean = false) {
        val folder = selectedCollectionId
        val tab = state.filter.takeIf { retainCaller && folder == null && tabReady(it) }
        loadedTabs.removeAll { it != tab }
        collectionEntryCache.keys.removeAll { !retainCaller || it != folder }
        if (tab != SystemLibraryFilter.ALL) rootEntries = emptyList()
        if (tab != SystemLibraryFilter.CONTINUE) continueEntries = emptyList()
        if (tab != SystemLibraryFilter.READ_LATER) readLaterEntries = emptyList()
        searchableEntries = emptyList()
        selectedEntry = null
        val entries = if (folder != null) collectionEntryCache[folder] else tab?.let(::tabEntries)
        if (tab != SystemLibraryFilter.ALL) updatePresentationBooks = emptyMap()
        if (entries == null) {
            activeOwners = emptyMap()
            ruleDependencies = emptyMap()
            countSources.clear()
        }
        state = state.copy(entries = entries.orEmpty(), loading = entries == null, refreshing = false,
            firstVisibleIndex = liveFirstVisibleIndex, firstVisibleOffset = liveFirstVisibleOffset,
            failure = null, refreshFailure = null,
            collectionCounts = if (entries != null) state.collectionCounts else emptyMap(),
            mirrorShortcuts = if (tab == SystemLibraryFilter.ALL) state.mirrorShortcuts else emptyList(),
            updateOnlyEntries = if (tab == SystemLibraryFilter.ALL) state.updateOnlyEntries else emptyList())
    }

    // An invalidated last pin leaves the unfiltered root unknown. Independent mirror
    // updates still constitute usable content, but only under the updates filter.
    private fun tabReady(
        tab: SystemLibraryFilter, filter: LibraryUpdateFilter = state.updateFilter,
        updateOnly: List<LibraryEntry> = state.updateOnlyEntries,
    ) = tab in loadedTabs || tab == SystemLibraryFilter.ALL && filter == LibraryUpdateFilter.UPDATES_ONLY && updateOnly.isNotEmpty()

    private fun tabEntries(filter: SystemLibraryFilter) = when (filter) {
        SystemLibraryFilter.CONTINUE -> continueEntries
        SystemLibraryFilter.READ_LATER -> readLaterEntries
        else -> rootEntries
    }

    // A Reader may save on every page turn. Fold its one current card once, not the entire list per turn.
    private var reading = false
    private var readerBook: BookIdentity? = null
    private var readerChange: ShelfChange.Reader? = null

    fun setReaderActive(active: Boolean) {
        reading = active
        if (!active) publishReaderCard()
    }

    private fun publishReaderCard() {
        val book = readerBook ?: return
        val change = requireNotNull(readerChange)
        readerBook = null
        readerChange = null
        applyBookChange(setOf(book), change)
    }

    /** A write may commit after the caller lost its Room subscription. Never fetch the hidden page. */
    fun bookChanged(identity: BookIdentity, change: ShelfChange) {
        if (reading && change is ShelfChange.Reader) {
            if (readerBook != identity) publishReaderCard()
            readerBook = identity
            val prior = readerChange
            readerChange = if (prior == null) change else ShelfChange.Reader(
                change.visit ?: prior.visit, change.progress ?: prior.progress,
            )
        } else booksChanged(setOf(identity), change)
    }

    internal fun booksChanged(identities: Set<BookIdentity>, change: ShelfChange) {
        if (identities.isEmpty()) return
        publishReaderCard()
        applyBookChange(identities, change)
    }

    internal fun mirrorPublished(sourceId: String, affectedBooks: Set<BookIdentity.Remote>, publication: MirrorPublication) {
        publishReaderCard()
        val change = if (publication == MirrorPublication.COPY) ShelfChange.Membership else ShelfChange.Metadata
        applyBookChange(affectedBooks, change, sourceId, publication)
    }

    private fun applyBookChange(
        identities: Set<BookIdentity>, change: ShelfChange, sourceId: String? = null, publication: MirrorPublication? = null,
    ) {
        if (change == ShelfChange.OriginalRemoved || change == ShelfChange.Delete) {
            for (id in identities) if (id is BookIdentity.Local) {
                coverJobs.remove(id)?.cancel()
                requestedCoverKeys.remove(id)
                retainedCoverOrder.remove(id)
                coverPresentations.removeWhere { it.identity == id }
                if (id in coverStates) coverStates = coverStates - id
            }
        }
        val copied = publication == MirrorPublication.COPY
        val mirrorSource = sourceId.takeUnless { copied }
        shelfRevision++
        // Fence even an initial read with no cache yet. Never start reads for hidden pages.
        subscription?.let { owner ->
            if (owner.route != Routes.Detail && owner.route != Routes.LibraryMirror && owner.route != Routes.LibraryMirrorFolder) {
                owner.invalidate(setOf(LibraryAll))
            }
        }
        val reader = change as? ShelfChange.Reader
        val manual = change as? ShelfChange.Manual
        // Adding a relation ensures a pin but never rewrites an existing book. A removal
        // changes only that relation. Without a complete pin match, allow for new pins.
        val mayPin = manual != null && manual.added.isNotEmpty() && rootEntries.count { it.book.identity in identities } != identities.size
        val removing = change == ShelfChange.Delete || change == ShelfChange.Unpin
        fun replaced(id: BookIdentity) = publication == MirrorPublication.REPLACE && id is BookIdentity.Remote && id.sourceId == sourceId
        fun affected(id: BookIdentity) = id in identities || replaced(id)
        val smart = hashSetOf<String>()
        val invalidCounts = hashSetOf<String>()
        for (collection in collections) {
            val id = collection.collectionId
            when (collection.kind) {
                CollectionKind.SMART -> if ((reader == null || ruleDependencies[id]?.contains("reading_progress") != false) &&
                    (manual == null || mayPin || manual.affectsRule(ruleDependencies[id]))) smart.add(id)
                // A retained folder may already be missing a stale card. Absence is not proof.
                CollectionKind.MANUAL -> if (manual?.affects(id) == true || removing && (state.collectionCounts[id] ?: 0) > 0) {
                    invalidCounts.add(id)
                }
                CollectionKind.SUBSCRIPTION -> Unit
            }
        }
        invalidCounts.addAll(smart)
        fun reconcile(entries: List<LibraryEntry>, tab: SystemLibraryFilter? = null, folder: String? = null): List<LibraryEntry> {
            val reevaluate = folder in smart
            val removed = manual != null && folder in manual.removed
            if (manual != null && !reevaluate && !removed && (!mayPin || tab == SystemLibraryFilter.ALL || folder != null)) return entries
            val catalog = tab == null && folder == null
            return entries.reconcileCards { entry ->
                val id = entry.book.identity
                when {
                    id !in identities -> if (replaced(id) && !entry.localMembership && (reevaluate || catalog && !entry.readLater)) null else entry
                    reevaluate || removed -> null
                    reader != null -> entry.copy(
                        progress = reader.progress?.takeIf { entry.progress?.updatedAt?.isAfter(it.updatedAt) != true } ?: entry.progress,
                        readerVisitedAt = reader.visit?.takeIf { tab == SystemLibraryFilter.CONTINUE &&
                            entry.readerVisitedAt?.isAfter(it) != true } ?: entry.readerVisitedAt,
                    )
                    copied || mayPin -> if (entry.localMembership) entry else entry.copy(localMembership = true)
                    change == ShelfChange.Unpin && (tab == SystemLibraryFilter.CONTINUE || tab == SystemLibraryFilter.READ_LATER ||
                        catalog && entry.readLater) -> entry.copy(localMembership = false)
                    else -> null
                }
            }
        }
        fun withdrawn(id: BookIdentity) = id in identities || replaced(id) && (
            state.updateOnlyEntries.any { it.book.identity == id } ||
                selectedCollectionId in smart && state.entries.any { it.book.identity == id && !it.localMembership } ||
                searchableEntries.any { it.book.identity == id && !it.localMembership && !it.readLater })
        if (openingBookIdentity?.let { (removing || mirrorSource != null) && withdrawn(it) } == true) retireOpening()
        val affectsPage = manual == null || mayPin || selectedCollectionId in manual.removed || selectedCollectionId in smart
        if (affectsPage && (reader == null || selectedCollectionId in smart) && state.selectedBookIds.any(::withdrawn)) clearSelection()
        if (affectsPage && selectedEntry?.book?.identity?.let(::withdrawn) == true) {
            selectedEntry = null
            tagDraft = ""
        }
        searchableEntries = reconcile(searchableEntries)
        val invalidateUpdates = reader == null && (manual == null || mayPin)
        if (invalidateUpdates && updatePresentationBooks.keys.any(::affected)) {
            updatePresentationBooks = updatePresentationBooks.filterKeys { !affected(it) }
        }
        val updateOnly = if (!invalidateUpdates) state.updateOnlyEntries else state.updateOnlyEntries.reconcileCards {
            it.takeUnless { affected(it.book.identity) }
        }
        // An invalidated last card isn't evidence that a page is empty. Exact removals
        // from pins and manual folders, on the other hand, can leave a known empty page.
        fun reconcileTab(tab: SystemLibraryFilter, mayAdd: Boolean): List<LibraryEntry> {
            val before = tabEntries(tab)
            val after = reconcile(before, tab)
            if (after.isEmpty() && (mayAdd || !removing && before.isNotEmpty())) loadedTabs.remove(tab)
            return after
        }
        rootEntries = reconcileTab(SystemLibraryFilter.ALL, mayPin || change == ShelfChange.Membership ||
            updateOnly.isEmpty() && state.updateOnlyEntries.isNotEmpty() && !removing)
        continueEntries = reconcileTab(SystemLibraryFilter.CONTINUE, reader != null)
        readLaterEntries = reconcileTab(SystemLibraryFilter.READ_LATER, change == ShelfChange.ReadLater)
        val folders = collectionEntryCache.entries.iterator()
        while (folders.hasNext()) {
            val cached = folders.next()
            val after = reconcile(cached.value, folder = cached.key)
            val exactRemoval = removing || manual != null && cached.key in manual.removed
            if (after.isEmpty() && (cached.key in smart || !exactRemoval && (cached.value.isNotEmpty() || cached.key in invalidCounts))) {
                folders.remove()
            } else cached.setValue(after)
        }
        val folder = selectedCollectionId
        val entries = if (folder != null) collectionEntryCache[folder] else tabEntries(state.filter).takeIf {
            tabReady(state.filter, updateOnly = updateOnly)
        }
        state = state.copy(
            entries = entries.orEmpty(),
            loading = entries == null,
            refreshing = false,
            collectionCounts = if (invalidCounts.isEmpty()) state.collectionCounts else state.collectionCounts - invalidCounts,
            mirrorShortcuts = if (mirrorSource == null) state.mirrorShortcuts else state.mirrorShortcuts.mapNotNull { shortcut ->
                if (shortcut.sourceId != mirrorSource) shortcut else shortcut.takeIf {
                    it.targetId == null || publication == MirrorPublication.MERGE
                }?.copy(count = null)
            },
            updateOnlyEntries = updateOnly,
        )
    }

    fun updateSourceTagLabels(labels: Map<String, String>) {
        sourceTagLabels = labels
    }
    private val collectionEntryCache = mutableMapOf<String, List<LibraryEntry>>()
    var sourceDisplayRevision by mutableStateOf(0L)
        private set

    /** Retire only the affected website projection; independently kept local entries are not removed. */
    fun retireSourceDisplay(sourceIds: Set<String>) {
        sourceDisplayRevision++
        fun retired(identity: BookIdentity) = identity is BookIdentity.Remote && identity.sourceId in sourceIds
        if (openingBookIdentity?.let(::retired) == true) retireOpening()
        retireSourceOpeningForSources?.invoke(sourceIds)
        for (sourceId in sourceIds) {
            retireCoverLease(sourceId)
            org.tsuyomi.core.media.api.CoverRepositoryFactory.evictSourceMemory(sourceId)
        }
        activeOwners = activeOwners - sourceIds
        if (state.selectedBookIds.any(::retired)) clearSelection()
        if (selectedEntry?.book?.identity?.let(::retired) == true) {
            selectedEntry = null
            tagDraft = ""
        }
        fun clearLedger(entry: LibraryEntry): LibraryEntry = if (!retired(entry.book.identity) ||
            entry.reconciliation == null && entry.reconciliationOperation == null) entry else
            entry.copy(reconciliation = null, reconciliationOperation = null)
        rootEntries = rootEntries.reconcileCards(::clearLedger)
        readLaterEntries = readLaterEntries.reconcileCards(::clearLedger)
        continueEntries = continueEntries.reconcileCards(::clearLedger)
        val invalidCounts = countSources.filterValues { it.retired.any(sourceIds::contains) }.keys
        for (collection in collections) {
            val id = collection.collectionId
            val smart = collection.kind == CollectionKind.SMART

            val cached = collectionEntryCache[id] ?: continue
            val retained = cached.reconcileCards { entry ->
                if (smart && retired(entry.book.identity) && (!entry.localMembership || entry.smartUpdateMatch != null)) null else clearLedger(entry)
            }
            if (retained.isEmpty() && (cached.isNotEmpty() || id in invalidCounts)) collectionEntryCache.remove(id)
            else collectionEntryCache[id] = retained
        }
        searchableEntries = searchableEntries.reconcileCards {
            if (retired(it.book.identity) && !it.localMembership && !it.readLater) null else clearLedger(it)
        }
        val localIds = rootEntries.mapTo(hashSetOf()) { it.book.identity }
        updatePresentationBooks = updatePresentationBooks.filterKeys { !retired(it) || it in localIds }
        val folder = selectedCollectionId
        val entries = if (folder != null) collectionEntryCache[folder] else tabEntries(state.filter)
        state = state.copy(entries = entries.orEmpty(),
            loading = state.loading || entries == null,
            collectionCounts = state.collectionCounts - invalidCounts,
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
    ) {
        if (coverLeaseProvider === provider && coverScope === scope && coverPublications === localPublications) return
        closeCoverRepositories()
        coverLeaseProvider = provider
        coverScope = scope
        coverPublications = localPublications
        visibleCoverBooks.values.forEach { book ->
            if (book.identity is BookIdentity.Local || book.coverUrl.isNullOrBlank()) bindCover(book, null)
        }
        refreshCoverAuthority()
    }

    fun refreshCoverAuthority() {
        if (coverLeaseProvider == null) return
        coverLeases.filterValues { it.state.repository?.canDisplay() != true }.keys.forEach(::retireCoverLease)
        val missing = mutableSetOf<String>()
        for (book in visibleCoverBooks.values) {
            val id = book.identity as? BookIdentity.Remote ?: continue
            if (id.sourceId !in coverLeases && !book.coverUrl.isNullOrBlank()) missing += id.sourceId
        }
        missing.forEach(::acquireVisibleCovers)
    }

    // A placement can beat the authority observer. Bind its siblings too, without replaying placement.
    private fun acquireVisibleCovers(sourceId: String) {
        val lease = coverLeaseProvider?.invoke(sourceId) ?: return
        val state = lease.state
        if (state.sourceId != sourceId || state.packageRevision == null || state.credentialRevision == null ||
            state.repository?.canDisplay() != true
        ) {
            lease.close()
            return
        }
        coverLeases[sourceId] = lease
        for (book in visibleCoverBooks.values) {
            if ((book.identity as? BookIdentity.Remote)?.sourceId == sourceId && !book.coverUrl.isNullOrBlank()) {
                bindCover(book, lease)
            }
        }
    }

    fun closeCoverRepositories() {
        val jobs = coverJobs.values.iterator()
        while (jobs.hasNext()) {
            val job = jobs.next()
            jobs.remove()
            job.cancel()
        }
        coverPresentations.removeWhere { it.identity is BookIdentity.Remote }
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
            coverPresentations.trim(coverVisibilityCounts.keys)
            if (!isCoverVisible(identity)) {
                coverJobs.remove(identity)?.cancel()
                if (coverStates[identity] is CoverUiState.Loading) {
                    coverStates = coverStates - identity
                    requestedCoverKeys.remove(identity)
                    retainedCoverOrder.remove(identity)
                }
            } else if (requestedCoverKeys[identity] == key) {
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
        val key = book.coverKey()
        val fallback = book.jacket(key)
        if (book.localPublication?.originalAvailable == false) return CoverUiState.Absent(fallback)
        val matchingKey = requestedCoverKeys[book.identity] == key
        val existing = coverStates[book.identity]?.takeIf { matchingKey }
        val remoteIdentity = book.identity as? BookIdentity.Remote
        if (existing != null) {
            if (remoteIdentity != null && (existing is CoverUiState.Ready || existing is CoverUiState.StaleReady)) {
                val partition = coverLeases[remoteIdentity.sourceId]?.state
                if (partition?.sourceId != remoteIdentity.sourceId || partition.packageRevision == null ||
                    partition.credentialRevision == null || partition.repository?.canDisplay() != true
                ) return CoverUiState.Fallback(fallback)
            }
            return when (existing) {
                is CoverUiState.Loading -> if (existing.fallback == fallback) existing else existing.copy(fallback = fallback)
                is CoverUiState.Failed -> if (existing.fallback == fallback) existing else existing.copy(fallback = fallback)
                is CoverUiState.Fallback -> if (existing.spec == fallback) existing else CoverUiState.Fallback(fallback)
                is CoverUiState.Absent -> if (existing.fallback == fallback) existing else CoverUiState.Absent(fallback)
                else -> existing
            }
        }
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

    private fun LibraryBook.coverKey() = CoverKey(
        identity, coverUrl, canonicalUrl, coverPurpose,
        localPublication?.originalSha256, localPublication?.originalAvailable, localPublication?.coverResourceId,
    )

    private fun LibraryBook.jacket(key: CoverKey): FallbackSpec {
        val source = (identity as? BookIdentity.Remote)?.sourceId
        return FallbackSpec(title, source, coverPresentations.key(key, coverVisibilityCounts.keys))
    }

    private fun isCoverVisible(identity: BookIdentity): Boolean = visibleCoverBooks.keys.any { it.identity == identity }

    private fun startCoverRequest(book: LibraryBook) {
        val remote = book.identity as? BookIdentity.Remote
        if (remote == null || book.coverUrl.isNullOrBlank()) return bindCover(book, null)
        val lease = coverLeases[remote.sourceId]
        if (lease != null) {
            if (lease.state.repository?.canDisplay() == true) return bindCover(book, lease)
            retireCoverLease(remote.sourceId)
        }
        acquireVisibleCovers(remote.sourceId)
    }

    private fun bindCover(book: LibraryBook, lease: LibraryCoverLease?) {
        val identity = book.identity
        val key = book.coverKey()
        if (requestedCoverKeys.put(identity, key) != key) {
            if (identity in coverStates) coverStates = coverStates - identity
        } else if (identity is BookIdentity.Local && coverStates[identity] is CoverUiState.Ready) {
            // A retained local bitmap belongs to this exact original and cover resource, not a catalog revision.
            return
        }
        coverJobs.remove(identity)?.cancel()
        val fallback = book.jacket(key)
        if (identity is BookIdentity.Local) {
            val publications = coverPublications
            val scope = coverScope
            if (publications == null || scope == null) {
                retainCoverState(identity, CoverUiState.Fallback(fallback))
                return
            }
            retainCoverState(identity, CoverUiState.Loading(fallback))
            val request = scope.launch(start = CoroutineStart.LAZY) {
                val context = currentCoroutineContext()
                try {
                    val state = publicationCoverConcurrency.withPermit { loadPublicationCover(book, publications) }
                    context.ensureActive()
                    if (coverJobs[identity] === context.job && requestedCoverKeys[identity] == key) retainCoverState(identity, state)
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
        if (url.isNullOrBlank()) {
            retainCoverState(identity, CoverUiState.Absent(fallback))
            return
        }
        val state = requireNotNull(lease).state
        val repository = requireNotNull(state.repository)
        val sourceId = remoteIdentity.sourceId
        val packageRevision = requireNotNull(state.packageRevision)
        val credentialRevision = requireNotNull(state.credentialRevision)
        val scope = requireNotNull(coverScope)
        val coverRequest = buildRemoteCoverRequest(remoteIdentity, book, url, sourceId, packageRevision, credentialRevision, fallback)
        val currentState = coverStates[identity]
        if (currentState !is CoverUiState.Ready && currentState !is CoverUiState.StaleReady) {
            runCatching { repository.cached(coverRequest) }.getOrNull()?.let { retainCoverState(identity, it) }
        }
        val request = scope.launch(start = CoroutineStart.LAZY) {
            val context = currentCoroutineContext()
            fun ownsRequest() = coverJobs[identity] === context.job && requestedCoverKeys[identity] == key &&
                coverLeases[sourceId] === lease
            try {
                repository.observe(coverRequest).collect { next ->
                    context.ensureActive()
                    if (ownsRequest() && repository.canDisplay()) retainCoverState(identity, next)
                }
            } finally {
                if (ownsRequest()) {
                    coverJobs.remove(identity)
                    if (coverStates[identity] is CoverUiState.Loading) {
                        coverStates = coverStates - identity
                        requestedCoverKeys.remove(identity)
                        retainedCoverOrder.remove(identity)
                    }
                }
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

    fun invalidate() {
        subscription?.invalidate(setOf(LibraryAll))
    }

    fun invalidateSources() {
        subscription?.invalidate(setOf("source_authority"))
    }

    fun invalidateClock() {
        subscription?.invalidate(setOf(LibraryClock))
    }

    suspend fun observe(route: String, collectionId: String?, failureMessage: String, current: () -> Boolean) = coroutineScope {
        val owner = LibrarySubscription(route, this, current)
        lifecycleManaged = true
        subscription = owner
        try {
            if (route == Routes.Library) restoreLibraryHome()
            if (route == Routes.LibraryCollection && collectionId != null && selectedCollectionId != collectionId) {
                selectCollection(collectionId)
            }
            // Register Room concurrently with journal installation. The first wake is
            // still a full read and cannot be consumed before the journal is ready.
            launch(start = CoroutineStart.UNDISPATCHED) { repository.libraryInvalidations().collect(owner::onTables) }
            val deferredSeed = startupSeedDeferred?.also { startupSeedDeferred = null }
            if (deferredSeed != null && route == Routes.Library && selectedCollectionId == null &&
                !restoredPreferences && loadedTabs.isEmpty()
            ) {
                val seed = try { deferredSeed.await() } catch (cancelled: CancellationException) { throw cancelled } catch (_: Throwable) { null }
                var persistedPendingTabs: List<Pair<String, LibraryTabPresentationPreferences>> = emptyList()
                reloadMutex.withLock {
                    if (current() && route == Routes.Library && selectedCollectionId == null &&
                        !restoredPreferences && loadedTabs.isEmpty() &&
                        shelfRevision == 0L && seed != null && seed.profileName == profileName &&
                        updateApplication?.transferCoordinator?.let {
                            it.isolationReady && it.state == org.tsuyomi.feature.backup.TransferUiState.Idle
                        } != false
                    ) {
                        persistedPendingTabs = applyStartupSeed(seed, preserveSavedPresentation = hasSavedPresentation)
                    }
                }
                for ((key, presentation) in persistedPendingTabs) {
                    preferencesRepository.updateTabPresentation(key, presentation)
                }
            }
            if (!current()) return@coroutineScope
            if (route == Routes.Detail || route == Routes.LibraryMirror || route == Routes.LibraryMirrorFolder) {
                owner.consume { changes -> readProjection(route, failureMessage, changes, owner) }
                return@coroutineScope
            }
            repository.withLibraryChanges { journal ->
                val pendingTables = mutableSetOf<String>()
                val keys = mutableSetOf<String>()
                owner.consume { changes ->
                    val (tables, touched) = journal.take()
                    pendingTables.addAll(tables)
                    keys.addAll(touched)
                    val effective = if (keys.isEmpty()) changes - "reading_progress" - "reader_history" else changes
                    val committed = readProjection(route, failureMessage, effective + pendingTables, owner, journal, keys)
                    if (committed && !owner.dirty) {
                        pendingTables.clear()
                        keys.clear()
                    }
                    committed
                }
            }
        } finally {
            if (subscription === owner) subscription = null
        }
    }

    suspend fun reload(failureMessage: String) {
        lastFailureMessage = failureMessage
        if (lifecycleManaged) {
            invalidate()
            return
        }
        val route = if (selectedCollectionId == null) Routes.Library else Routes.LibraryCollection
        readProjection(route, failureMessage, setOf(LibraryAll), null)
    }

    private fun invalidateAffectedSiblingTabs(changedKeys: Set<String>, changes: Set<String>, activeFilter: SystemLibraryFilter?, home: Boolean) {
        if (home && activeFilter == SystemLibraryFilter.ALL) Unit
        else if (rootEntries.any { it.book.identity.storageKey in changedKeys }) loadedTabs.remove(SystemLibraryFilter.ALL)
        if (home && activeFilter == SystemLibraryFilter.READ_LATER) Unit
        else if (readLaterEntries.any { it.book.identity.storageKey in changedKeys }) loadedTabs.remove(SystemLibraryFilter.READ_LATER)
        if (home && activeFilter == SystemLibraryFilter.CONTINUE) Unit
        else if ("reader_history" in changes || continueEntries.any { it.book.identity.storageKey in changedKeys }) {
            loadedTabs.remove(SystemLibraryFilter.CONTINUE)
        }
    }

    private data class LibraryProjectionPrefetch(
        val preferences: LibraryPresentationPreferences,
        val collections: List<LibraryCollection>,
        val rootEntries: List<LibraryEntry>,
        val activeTabEntries: List<LibraryEntry>?,
        val selectedRuleDependencies: Set<String>? = null,
        val selectedCollectionEntries: Pair<Map<String, String>, List<LibraryEntry>>? = null,
    )

    private suspend fun readProjection(
        route: String, failureMessage: String, changes: Set<String>, owner: LibrarySubscription?,
        journal: LibraryChanges? = null, changedKeys: Set<String> = emptySet(),
    ): Boolean = reloadMutex.withLock {
        val displayRevision = sourceDisplayRevision
        val inventoryReady = mirrorInventoryReady
        val readRevision = shelfRevision
        val handover = updateApplication?.sourceCredentials?.handoverChanges?.value
        val selectedId = selectedCollectionId
        val filter = state.filter
        val home = route == Routes.Library
        val folder = route == Routes.LibraryCollection
        val picker = route == Routes.CollectionBookPicker
        val root = home && filter == SystemLibraryFilter.ALL
        val catalog = route in setOf(Routes.LibrarySearch, Routes.LibraryTags, Routes.LibraryTagBooks,
            Routes.NewCollection, Routes.CollectionRule, Routes.UpdateSettings)
        if (home && selectedId != null || folder && selectedId == null) return@withLock false
        if (changes.isEmpty()) return@withLock true
        val full = LibraryAll in changes
        val readerDelta = changedKeys.isNotEmpty() && changes.all { it == "reading_progress" || it == "reader_history" } &&
            (home || folder) && !state.loading && state.failure == null
        if (readerDelta && filter != SystemLibraryFilter.CONTINUE && state.entries.none { it.book.identity.storageKey in changedKeys } &&
            ruleDependencies.values.none { "reading_progress" in it }) {
            invalidateAffectedSiblingTabs(changedKeys, changes, filter.takeIf { home }, home)
            return@withLock true
        }
        val structure = full || "collections" in changes || "smart_rules" in changes
        val books = full || changes.any(libraryBookTables::contains)
        val mirrors = full || changes.any(libraryMirrorTables::contains)
        val ledger = full || "remote_library_reconciliation" in changes || "source_authority" in changes
        val members = structure || "manual_collection_memberships" in changes || "books" in changes || "library_entries" in changes
        val needsBooks = books || (filter == SystemLibraryFilter.CONTINUE && "reader_history" in changes)
        val needsRules = structure || ruleDependencies.values.any { deps -> changes.any(deps::contains) }
        if (!full && when {
                route == Routes.Detail -> !structure
                catalog -> !structure && !books && !mirrors && !(route == Routes.LibraryTagBooks && ledger)
                picker -> !books && !ledger
                home || folder -> !structure && !needsBooks && !ledger && !(root && "update_books" in changes) &&
                    !((root || folder) && (needsRules || mirrors || members))
                else -> true
            }) return@withLock true
        fun current() = displayRevision == sourceDisplayRevision && inventoryReady == mirrorInventoryReady &&
            selectedId == selectedCollectionId && filter == state.filter &&
            (if (owner == null) readRevision == shelfRevision else owner === subscription && owner.current() && !owner.dirty) &&
            handover == updateApplication?.sourceCredentials?.handoverChanges?.value
        val hasCurrentProjection = when {
            folder -> selectedId != null && selectedId in collectionEntryCache
            picker -> SystemLibraryFilter.ALL in loadedTabs
            catalog -> searchableEntries.isNotEmpty()
            else -> tabReady(filter)
        }
        if (!readerDelta && (home || folder || catalog || picker)) {
            state = state.copy(
                loading = !hasCurrentProjection,
                refreshing = hasCurrentProjection,
                failure = null,
                refreshFailure = null,
            )
        }
        try {
            val readCollections = structure && (home || folder || catalog || route == Routes.Detail)
            suspend fun presentation() =
                lastPresentationPreferences?.takeIf { restoredPreferences && !home }
                    ?: if (restoredPreferences) preferencesRepository.preferences.first()
                    else preferencesRepository.migrateLegacyRootPresentation(
                        SystemLibraryFilter.primaryTabs.associate { tabKey(it) to defaultTabPresentation(it) },
                    )
            // The first Room read doesn't depend on DataStore migration. Keep both
            // inside the same subscription, reload lock and journal validation.
            val now = Instant.now()
            val stage1 = coroutineScope {
                val foldersTask = if (readCollections) async { repository.collections() } else null
                val rootTask = if ((root || picker || catalog) && books && !readerDelta) async { repository.libraryEntries() } else null
                val tabTask = if (home && needsBooks && !readerDelta && filter != SystemLibraryFilter.ALL) {
                    async {
                        if (filter == SystemLibraryFilter.CONTINUE) repository.readerHistoryEntries()
                        else repository.readLaterEntries()
                    }
                } else null
                val selectedRuleTask = if (folder && structure && selectedId != null &&
                    collections.any { it.collectionId == selectedId && it.kind == CollectionKind.SMART }
                ) {
                    async { repository.smartRule(selectedId)?.root?.dependencies().orEmpty() }
                } else null
                val speculativeOwners = activeOwners
                val canSpeculateSelected = folder && selectedId != null && !readerDelta && journal != null &&
                    selectedId !in collectionEntryCache &&
                    collections.any {
                        it.collectionId == selectedId &&
                            (it.kind != CollectionKind.SMART || "unresolved_updates" !in ruleDependencies[selectedId].orEmpty())
                    }
                val selectedEntriesTask = if (canSpeculateSelected) {
                    val targetId = requireNotNull(selectedId)
                    async { repository.collectionEntries(targetId, now, emptyMap(), speculativeOwners) }
                } else null
                val prefs = presentation()
                val cols = foldersTask?.await() ?: collections
                val roots = rootTask?.await() ?: rootEntries
                val tab = tabTask?.await()
                val selectedDeps = selectedRuleTask?.await()
                val preloadedSelected = selectedEntriesTask?.let { speculativeOwners to it.await() }
                LibraryProjectionPrefetch(prefs, cols, roots, tab, selectedDeps, preloadedSelected)
            }
            val presentationPreferences = stage1.preferences
            val nextCollections = stage1.collections
            val prefetchedRootEntries = stage1.rootEntries
            val prefetchedTabEntries = stage1.activeTabEntries
            val prefetchedSelectedRule = stage1.selectedRuleDependencies
            val prefetchedSelectedEntries = stage1.selectedCollectionEntries
            val grouping = presentationPreferences.websiteGroupingBySource.filterValues { it }.keys
            if (!home && !folder && !catalog && !picker) {
                if (current()) {
                    collections = nextCollections
                    state = state.copy(websiteGroupingSourceIds = grouping)
                    return@withLock true
                }
                return@withLock false
            }
            val visibleFolders = if (root || folder) nextCollections.filter { it.parentCollectionId == selectedId } else emptyList()
            val smartIds = visibleFolders.filter { it.kind == CollectionKind.SMART }.mapTo(hashSetOf()) { it.collectionId }
            val selectedSmart = folder && nextCollections.any { it.collectionId == selectedId && it.kind == CollectionKind.SMART }
            val rules = if (selectedSmart) smartIds + requireNotNull(selectedId) else smartIds
            val (dependencies, mirrorSnapshots) = coroutineScope {
                val dependenciesTask = if (structure && rules.isNotEmpty()) {
                    rules.associateWith { id ->
                        async {
                            if (id == selectedId && prefetchedSelectedRule != null) prefetchedSelectedRule
                            else repository.smartRule(id)?.root?.dependencies().orEmpty()
                        }
                    }
                } else null
                val deps = dependenciesTask?.mapValues { it.value.await() } ?: if (structure) emptyMap() else ruleDependencies
                val needsMirrorLookup = root || catalog || deps.values.any { "remote_mirror_items" in it }
                val readMirrors = needsMirrorLookup && (mirrors || structure || (catalog && books))
                val mirrorsTask = if (!readMirrors) null else async {
                    repository.remoteMirrorSourceRoots().map { (sourceId, displayName) ->
                        async { Triple(sourceId, displayName, mirrorSummary(sourceId)) }
                    }.map { it.await() }
                }
                val resolvedMirrors = mirrorsTask?.await().orEmpty()
                deps to (readMirrors to resolvedMirrors)
            }
            val (readMirrors, resolvedMirrors) = mirrorSnapshots
            val mirrorSnapshotList = resolvedMirrors
            val changedRules = rules.filterTo(hashSetOf()) { id -> structure || changes.any(dependencies[id].orEmpty()::contains) }
            val readSelected = folder && (books || members || selectedId in changedRules)
            val ledgerOwners = mutableMapOf<String, String?>()
            val nextRootEntries = prefetchedRootEntries
            val activeMirrorOwners = if (!readMirrors) activeOwners else buildMap {
                for ((sourceId, _, snapshot) in mirrorSnapshotList) {
                    if (snapshot != null && !snapshot.binding.frozen && snapshot.durableOwner.isNotBlank()) {
                        put(sourceId, snapshot.durableOwner)
                        ledgerOwners[sourceId] = snapshot.durableOwner
                    }
                }
            }
            val nextMirrorEntries = if (catalog && activeMirrorOwners.isNotEmpty()) repository.activeMirrorEntries(activeMirrorOwners) else emptyList()
            val snapshotMirrorShortcuts = mirrorSnapshotList.flatMap { (sourceId, displayName, snapshot) ->
                buildList {
                    add(
                        LibraryMirrorShortcut(
                            sourceId = sourceId,
                            targetId = null,
                            label = displayName,
                            count = snapshot?.count,
                            frozen = snapshot?.binding?.frozen == true,
                        ),
                    )
                    snapshot?.targets?.forEach { target ->
                        add(
                            LibraryMirrorShortcut(
                                sourceId = sourceId,
                                targetId = target.targetId,
                                label = target.displayName,
                                count = snapshot.count?.let { snapshot.targetCounts[target.targetId] ?: 0 },
                                frozen = target.frozen || snapshot.binding.frozen,
                            ),
                        )
                    }
                }
            }
            val installedMirrorRoots = if (readMirrors && (root || catalog)) installedMirrorRootsProvider() else emptyList()
            val snapshotRoots = snapshotMirrorShortcuts.filter { it.targetId == null }.associateBy { it.sourceId }
            val rootMirrors = linkedMapOf<String, LibraryMirrorShortcut>().apply {
                putAll(snapshotRoots)
                installedMirrorRoots.forEach { installed ->
                    val snapshot = snapshotRoots[installed.sourceId]
                    put(installed.sourceId, installed.copy(count = snapshot?.count, frozen = installed.frozen || snapshot?.frozen == true))
                }
            }.values
            val mirrorShortcuts = if (readMirrors && (root || catalog)) rootMirrors + snapshotMirrorShortcuts.filter { it.targetId != null }
                else state.mirrorShortcuts
            val placements = if (!root || (!structure && !readMirrors)) state.rootNodePlacements else {
                val structuralIds = linkedSetOf<String>()
                visibleFolders.sortedWith(compareBy<LibraryCollection> { it.displayOrder }.thenBy { it.collectionId })
                    .forEach { structuralIds.add(libraryCollectionRootId(it.collectionId)) }
                mirrorShortcuts.filter { it.targetId == null }
                    .sortedWith(compareBy<LibraryMirrorShortcut> { it.label }.thenBy { it.sourceId })
                    .forEach { structuralIds.add(libraryMirrorRootId(it.sourceId)) }
                // Normalize in memory; a not-yet-verified installation must not lose its stored placement.
                buildList {
                    presentationPreferences.rootNodes.forEach { preference ->
                        if (structuralIds.remove(preference.id)) add(LibraryRootNodePlacement(preference.id, preference.bookOffset))
                    }
                    structuralIds.forEach { add(LibraryRootNodePlacement(it, 0)) }
                }
            }
            val pending = state.updates.keys
            val nextUpdatePresentationBooks = if (root && (readMirrors || "update_books" in changes || (books && !readerDelta))) {
                if (pending.isEmpty() || activeMirrorOwners.isEmpty()) emptyMap() else {
                    val pinned = nextRootEntries.mapTo(hashSetOf()) { it.book.identity }
                    repository.mirrorUpdateBooks(activeMirrorOwners, pending - pinned).associateBy { it.identity }
                }
            } else updatePresentationBooks
            val closed = if (inventoryReady) changedRules.intersect(smartIds) else emptySet()
            val requiresUpdates = closed.any { "unresolved_updates" in dependencies[it].orEmpty() } ||
                (readSelected && "unresolved_updates" in dependencies[selectedId].orEmpty())
            val sourceIds = if (!requiresUpdates) emptySet() else activeMirrorOwners.keys + if (root) {
                nextRootEntries.mapNotNull { (it.book.identity as? BookIdentity.Remote)?.sourceId }
            } else repository.pinnedSourceIds()
            val application = updateApplication
            val access = if (requiresUpdates) application?.updateAccess else null
            val admissions = access?.publish { access.readUpdateAdmissions(sourceIds) }.orEmpty()
            val updateScopes = admissions.mapValues { requireNotNull(it.value.read).scope }
            val counts = if (structure) mutableMapOf<String, Int>() else state.collectionCounts.toMutableMap()
            // Stage provenance with the counts; a superseded read must not change retirement scope.
            val contributors = mutableMapOf<String, SmartSources>()
            val excludedSources = SmartSources()
            val timed = rules.filterTo(hashSetOf()) { LibraryClock in dependencies[it].orEmpty() }
            val reschedule = structure || changedRules.any(timed::contains)
            var expiry: Instant? = null
            var rawEntries = state.entries
            val reusableSelectedEntries = prefetchedSelectedEntries
                ?.takeIf {
                    readSelected && selectedId != null &&
                        nextCollections.any { col -> col.collectionId == selectedId } &&
                        !requiresUpdates && it.first == activeMirrorOwners &&
                        journal?.unchanged() == true
                }
                ?.second
            coroutineScope {
                val smartTask = if (closed.isNotEmpty()) {
                    async {
                        repository.smartCollectionCounts(closed, now, updateScopes, activeMirrorOwners) { id, source, retired, updates ->
                            val sources = contributors.getOrPut(id, ::SmartSources)
                            if (retired) sources.retired.add(source)
                            if (updates) sources.updates.add(source)
                        }
                    }
                } else null
                val expiryTask = if (reschedule && timed.isNotEmpty()) {
                    async { repository.nextSmartRuleExpiry(timed, now, activeMirrorOwners) }
                } else null
                val manualTask = if (members && visibleFolders.any { it.kind == CollectionKind.MANUAL }) {
                    async { repository.manualCollectionCounts() }
                } else null
                val entriesTask = when {
                    readerDelta -> async {
                        repository.refreshReaderCards(
                            state.entries,
                            changedKeys,
                            home && filter == SystemLibraryFilter.CONTINUE,
                            selectedId?.takeIf { selectedSmart && it in changedRules },
                            now,
                            updateScopes,
                            activeMirrorOwners,
                        ) { excludedSources.retired.add(it) }
                    }
                    readSelected && selectedId != null && reusableSelectedEntries == null -> async {
                        repository.collectionEntries(selectedId, now, updateScopes, activeMirrorOwners) { excludedSources.retired.add(it) }
                    }
                    root || picker -> null
                    home && needsBooks && filter == SystemLibraryFilter.CONTINUE && prefetchedTabEntries == null -> async {
                        repository.readerHistoryEntries()
                    }
                    home && needsBooks && filter == SystemLibraryFilter.READ_LATER && prefetchedTabEntries == null -> async {
                        repository.readLaterEntries()
                    }
                    else -> null
                }
                counts.recordCollectionCounts(visibleFolders, manualTask?.await(), closed, smartTask?.await())
                expiry = expiryTask?.await()
                rawEntries = when {
                    entriesTask != null -> entriesTask.await()
                    reusableSelectedEntries != null -> reusableSelectedEntries
                    root || picker -> nextRootEntries
                    home && needsBooks && (filter == SystemLibraryFilter.CONTINUE || filter == SystemLibraryFilter.READ_LATER) ->
                        requireNotNull(prefetchedTabEntries)
                    else -> state.entries
                }
            }
            val nextEntries = when {
                catalog -> rawEntries
                readerDelta && filter != SystemLibraryFilter.CONTINUE && !selectedSmart -> rawEntries
                ledger -> ownedEntries(rawEntries, ledgerOwners)
                readSelected || needsBooks -> {
                    // Book metadata/progress cannot change an existing ledger marker. Newly
                    // eligible books still need a lookup; actor and ledger invalidations above
                    // always replace markers, including removals.
                    val prior = state.entries.associateBy { it.book.identity }
                    val added = rawEntries.filter { it.book.identity !in prior }
                    val fresh = ownedEntries(added, ledgerOwners).associateBy { it.book.identity }
                    rawEntries.map { entry ->
                        val id = entry.book.identity
                        val old = prior[id] ?: return@map fresh.getValue(id)
                        if (entry.reconciliation == old.reconciliation && entry.reconciliationOperation == old.reconciliationOperation) entry
                        else entry.copy(reconciliation = old.reconciliation, reconciliationOperation = old.reconciliationOperation)
                    }
                }
                else -> rawEntries
            }
            val nextSearch = if (catalog) {
                val nextReadLaterEntries = repository.readLaterEntries()
                val seenSearchIds = hashSetOf<BookIdentity>()
                val all = buildList {
                    for (entry in nextRootEntries) if (seenSearchIds.add(entry.book.identity)) add(entry)
                    for (entry in nextMirrorEntries) if (seenSearchIds.add(entry.book.identity)) add(entry)
                    for (entry in nextReadLaterEntries) if (seenSearchIds.add(entry.book.identity)) add(entry)
                }
                if (route == Routes.LibraryTagBooks) ownedEntries(all, ledgerOwners) else all
            } else searchableEntries
            var published = false
            var persistedPendingTabs: List<Pair<String, LibraryTabPresentationPreferences>> = emptyList()
            val publish = publish@{ currentScopes: Boolean ->
                if (!current()) return@publish
                if (owner != null && root && activeMirrorOwners.isNotEmpty() && pending != state.updates.keys) {
                    owner.invalidate(setOf("update_books"))
                    return@publish
                }
                if (!currentScopes) {
                    invalidateSources()
                    return@publish
                }
                published = true
                val (mergedTabs, mergedPresentationPrefs, mutatedPendingKeys) = mergePendingPresentationLocked(
                    presentationPreferences.tabPresentations + tabPresentations,
                    presentationPreferences,
                )
                persistedPendingTabs = mutatedPendingKeys.map { key -> key to mergedTabs.getValue(key) }
                lastPresentationPreferences = mergedPresentationPrefs
                if (!restoredPreferences) tabPresentations = mergedTabs
                val restoredTab = if (home && !restoredPreferences && !(hasSavedPresentation && filter == restoredPresentationFilter)) {
                    tabPresentation(filter)
                } else null
                val grouping = mergedPresentationPrefs.websiteGroupingBySource.filterValues { it }.keys
                if (home) restoredPreferences = true
                if (home || picker) {
                    loadedTabs.add(if (picker) SystemLibraryFilter.ALL else filter)
                    when {
                        root || picker -> rootEntries = nextEntries
                        filter == SystemLibraryFilter.CONTINUE -> continueEntries = nextEntries
                        else -> readLaterEntries = nextEntries
                    }
                }
                if (readerDelta) {
                    val patched = nextEntries.associateBy { it.book.identity }
                    if (!root && SystemLibraryFilter.ALL in loadedTabs) {
                        rootEntries = rootEntries.map { patched[it.book.identity] ?: it }
                    }
                    if (!(home && filter == SystemLibraryFilter.READ_LATER) && SystemLibraryFilter.READ_LATER in loadedTabs) {
                        readLaterEntries = readLaterEntries.map { patched[it.book.identity] ?: it }
                    }
                    if (!(home && filter == SystemLibraryFilter.CONTINUE)) {
                        if ("reader_history" in changes) loadedTabs.remove(SystemLibraryFilter.CONTINUE)
                        else if (SystemLibraryFilter.CONTINUE in loadedTabs) {
                            continueEntries = continueEntries.map { patched[it.book.identity] ?: it }
                        }
                    }
                    // Membership evidence belongs to the folder, not the shared book identity.
                    collectionEntryCache.replaceAll { _, list -> list.map { entry ->
                        val fresh = patched[entry.book.identity]
                        if (fresh == null || fresh.progress == entry.progress) entry else entry.copy(progress = fresh.progress)
                    } }
                    collectionEntryCache.entries.removeAll { (id, list) ->
                        id != selectedId && ("reading_progress" in ruleDependencies[id].orEmpty() ||
                            list.any { it.book.identity !in patched && it.book.identity.storageKey in changedKeys })
                    }
                    invalidateAffectedSiblingTabs(changedKeys, changes, filter.takeIf { home }, home)
                }
                val validCollectionIds = nextCollections.mapTo(hashSetOf()) { it.collectionId }
                collectionEntryCache.keys.retainAll(validCollectionIds)
                collectionEntryCache.keys.removeAll(changedRules)
                if (!currentScopes) collectionEntryCache.keys.removeAll(smartIds)
                if (!folder && "manual_collection_memberships" in changes) {
                    collectionEntryCache.keys.removeAll { id -> id !in smartIds }
                }
                if ((root || picker) && books && !readerDelta) {
                    val rootIds = nextRootEntries.mapTo(hashSetOf()) { it.book.identity }
                    collectionEntryCache.replaceAll { _, entries -> entries.filter { it.book.identity in rootIds } }
                }
                if (folder && selectedId != null && (currentScopes || selectedId !in smartIds)) {
                    collectionEntryCache[selectedId] = nextEntries
                }
                if (reschedule) owner?.schedule(expiry)
                if (root || folder) {
                    if (structure) countSources.keys.retainAll(collectionEntryCache.keys)
                    countSources.keys.removeAll(closed)
                    countSources.putAll(contributors)
                    if (selectedId != null && selectedSmart && readSelected && (!readerDelta || selectedId in changedRules)) {
                        if (excludedSources.retired.isEmpty()) countSources.remove(selectedId)
                        else countSources[selectedId] = excludedSources
                    }
                    // Search can reopen a cached smart folder after visiting another folder.
                    ruleDependencies = if (structure && collectionEntryCache.keys.any { it !in rules }) {
                        ruleDependencies.filterKeys { it in collectionEntryCache } + dependencies
                    } else dependencies
                }
                activeOwners = activeMirrorOwners
                collections = nextCollections
                searchableEntries = nextSearch
                updatePresentationBooks = nextUpdatePresentationBooks
                val nextIndex = restoredTab?.firstVisibleIndex ?: liveFirstVisibleIndex
                val nextOffset = restoredTab?.firstVisibleOffset ?: liveFirstVisibleOffset
                liveFirstVisibleIndex = nextIndex
                liveFirstVisibleOffset = nextOffset
                state = state.copy(
                    entries = if (home || folder) nextEntries else state.entries,
                    rootNodePlacements = placements,
                    collectionCounts = if (root || folder) counts else state.collectionCounts,
                    updateFilter = if (mergedPresentationPrefs.showUpdatesOnly) {
                        LibraryUpdateFilter.UPDATES_ONLY
                    } else {
                        LibraryUpdateFilter.ALL
                    },
                    mirrorShortcuts = qualifyMirrorDestinations(mirrorShortcuts),
                    websiteGroupingSourceIds = grouping,
                    layout = restoredTab?.layout?.let { name ->
                        runCatching { org.tsuyomi.feature.library.LibraryLayout.valueOf(name) }.getOrNull()
                    } ?: state.layout,
                    sortMode = restoredTab?.sortMode?.let { name ->
                        runCatching { LibrarySortMode.valueOf(name) }.getOrNull()
                    } ?: state.sortMode,
                    sortDescending = restoredTab?.sortDescending ?: state.sortDescending,
                    firstVisibleIndex = nextIndex,
                    firstVisibleOffset = nextOffset,
                    isRootProjection = if (home || folder) root else state.isRootProjection,
                    loading = false,
                    refreshing = false,
                )
                if (root) updateUnresolved(state.updates.values.toList(), state.updateSession)
            }
            if (journal != null && !journal.unchanged()) {
                owner?.invalidate(changes)
                return@withLock false
            }
            if (application == null || (access == null && ledgerOwners.isEmpty() && activeMirrorOwners.isEmpty() && mirrorSnapshotList.isEmpty())) {
                currentCoroutineContext().ensureActive()
                publish(true)
            } else application.publishSmartUpdateProjection(
                isCurrent = {
                    (access == null || access.readUpdateAdmissions(sourceIds) == admissions) &&
                        activeMirrorOwners.all { (id, captured) -> sourceReconciliationOwner(id) == captured } &&
                        ledgerOwners.all { (id, captured) -> id in activeMirrorOwners || sourceReconciliationOwner(id) == captured } &&
                        (journal == null || journal.unchanged())
                },
                publish = publish,
            )
            if (published) {
                for ((key, presentation) in persistedPendingTabs) {
                    preferencesRepository.updateTabPresentation(key, presentation)
                }
            }
            published
        } catch (failure: Exception) {
            // Cancellation of this subscription always wins. A retired nested source read
            // must not permanently stop the current destination's invalidation collector.
            currentCoroutineContext().ensureActive()
            if (owner == null && failure is CancellationException) throw failure
            if (current()) {
                state = state.copy(
                    loading = false,
                    refreshing = false,
                    failure = failureMessage.takeUnless { hasCurrentProjection },
                    refreshFailure = failureMessage.takeIf { hasCurrentProjection },
                )
            }
            false
        }
    }

    suspend fun restoreLibraryHome() {
        if (selectedCollectionId != null) selectTab(callerTab)
    }

    private var openingJob: Job? = null
    private var openingGeneration = 0L
    private var openingBookIdentity: BookIdentity? = null
    var retireSourceOpening: (() -> Unit)? = null
    var retireSourceOpeningForSources: ((Set<String>) -> Unit)? = null

    fun retireOpening() {
        openingGeneration++
        openingBookIdentity = null
        openingJob?.cancel()
        openingJob = null
        retireSourceOpening?.invoke()
    }

    fun openFromShelf(scope: CoroutineScope, entry: LibraryEntry, current: () -> Boolean,
        resume: suspend (LibraryEntry) -> Boolean, detail: suspend (LibraryEntry) -> Boolean) {
        retireOpening()
        openOrToggleEntry(entry)
        if (state.selectionKind != null) return
        val generation = openingGeneration
        val tab = state.filter
        val remoteDisplayRevision = if (entry.book.identity is BookIdentity.Remote) sourceDisplayRevision else -1L
        openingBookIdentity = entry.book.identity
        fun owns() = current() && generation == openingGeneration && tab == state.filter && state.selectionKind == null &&
            (remoteDisplayRevision < 0L || remoteDisplayRevision == sourceDisplayRevision)
        openingJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (!owns()) return@launch
                // A failed Continue still owns the user's target and its retry on this shelf.
                val resumeHandled = tab == SystemLibraryFilter.CONTINUE && entry.sourceAvailable && resume(entry)
                if (resumeHandled) return@launch
                ensureActive()
                if (owns()) detail(entry)
            } finally {
                if (openingGeneration == generation) openingBookIdentity = null
            }
        }
    }

    fun selectCollection(collectionId: String) {
        if (collectionId == selectedCollectionId) return
        retireOpening()
        if (selectedCollectionId == null) {
            callerTab = state.filter
            if (restoredPreferences || callerTab == restoredPresentationFilter) {
                tabPresentations = tabPresentations + (tabKey(callerTab) to currentTabPresentation())
            }
        }
        clearSelection()
        selectedCollectionId = collectionId
        val cached = collectionEntryCache[collectionId]
        liveFirstVisibleIndex = 0
        liveFirstVisibleOffset = 0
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
        retireOpening()
        if (selectedCollectionId == null) persistCurrentTabPresentation()
        clearSelection()
        selectedCollectionId = null
        callerTab = filter
        filterSortPanelExpanded = false
        val presentation = tabPresentation(filter)
        liveFirstVisibleIndex = presentation.firstVisibleIndex.coerceAtLeast(0)
        liveFirstVisibleOffset = presentation.firstVisibleOffset.coerceAtLeast(0)
        state = state.copy(
            entries = if (filter in loadedTabs) tabEntries(filter) else emptyList(),
            filter = filter,
            isRootProjection = filter == SystemLibraryFilter.ALL,
            layout = runCatching { org.tsuyomi.feature.library.LibraryLayout.valueOf(presentation.layout) }
                .getOrDefault(defaultTabPresentation(filter).let { org.tsuyomi.feature.library.LibraryLayout.valueOf(it.layout) }),
            sortMode = runCatching { LibrarySortMode.valueOf(presentation.sortMode) }
                .getOrDefault(LibrarySortMode.valueOf(defaultTabPresentation(filter).sortMode)),
            sortDescending = presentation.sortDescending,
            firstVisibleIndex = presentation.firstVisibleIndex,
            firstVisibleOffset = presentation.firstVisibleOffset,
            loading = !tabReady(filter),
            refreshing = false,
            failure = null,
            refreshFailure = null,
        )
        if (lifecycleManaged) invalidate() else lastFailureMessage?.let { reload(it) }
    }
    // A child page may still own [state] when NavHost first composes the root after Back.
    // Render the cached caller projection until restoreLibraryHome switches the mutable owner.
    fun rootScreenState(): LibraryUiState =
        if (selectedCollectionId == null) {
            // An updates-only shelf is not empty just because its independent
            // snapshot has not arrived with the first Room projection yet.
            if (state.isRootProjection && state.updateFilter == LibraryUpdateFilter.UPDATES_ONLY &&
                updateApplication != null && !hasUpdateSnapshot && state.failure == null && !state.loading) {
                state.copy(loading = true)
            } else state
        } else primaryTabState(callerTab)

    /**
     * Returns the independently restored state for each fixed Library page.
     *
     * The selected page remains [state]'s sole mutable owner. Neighboring Pager pages are
     * read-only projections from their own persisted presentation, so composing them can never
     * overwrite the selected page's viewport or preferences.
     */
    fun primaryTabStates(): Map<SystemLibraryFilter, LibraryUiState> =
        SystemLibraryFilter.primaryTabs.associateWith(::primaryTabState)

    // After restore ALL can be the caller without having loaded its own page yet.
    fun collectionBookPickerState(selectedBooks: Set<BookIdentity>): LibraryUiState =
        primaryTabState(SystemLibraryFilter.ALL).copy(
            entries = if (SystemLibraryFilter.ALL in loadedTabs) rootEntries.filter { it.localMembership } else emptyList(),
            isRootProjection = false,
            updateFilter = LibraryUpdateFilter.ALL,
            selectionKind = LibrarySelectionKind.BOOK,
            selectedBookIds = selectedBooks,
            updates = emptyMap(),
        )

    private fun primaryTabState(filter: SystemLibraryFilter): LibraryUiState {
        if (selectedCollectionId == null && state.filter == filter) return rootScreenState()
        val presentation = tabPresentation(filter)
        return state.copy(
            entries = if (filter in loadedTabs) tabEntries(filter) else emptyList(),
            filter = filter,
            isRootProjection = filter == SystemLibraryFilter.ALL,
            layout = runCatching { org.tsuyomi.feature.library.LibraryLayout.valueOf(presentation.layout) }
                .getOrDefault(defaultTabPresentation(filter).let { org.tsuyomi.feature.library.LibraryLayout.valueOf(it.layout) }),
            sortMode = runCatching { LibrarySortMode.valueOf(presentation.sortMode) }
                .getOrDefault(LibrarySortMode.valueOf(defaultTabPresentation(filter).sortMode)),
            sortDescending = presentation.sortDescending,
            firstVisibleIndex = presentation.firstVisibleIndex,
            firstVisibleOffset = presentation.firstVisibleOffset,
            loading = !tabReady(filter),
            refreshing = false,
            failure = state.failure.takeUnless { tabReady(filter) },
            refreshFailure = null,
            selectionKind = null,
            selectedBookIds = emptySet(),
            selectedCollectionIds = emptySet(),
            selectionDialog = null,
        )
    }

    suspend fun ignoreUpdate(coordinator: UpdateCoordinator, update: UnresolvedUpdate) = commitAdmittedShelfWrite(
        { admit -> coordinator.ignore(update, admit) },
        { if (it != null) updateMembershipChanged(update.identity, removed = true) },
    )

    suspend fun undoUpdate(coordinator: UpdateCoordinator, token: UpdateUndo) = commitAdmittedShelfWrite(
        { admit -> coordinator.undo(token, admit) },
        { if (it) updateMembershipChanged(token.identity, removed = false) },
    )

    suspend fun reconcileCompleted(
        coordinator: UpdateCoordinator, identity: BookIdentity.Remote, chapter: String,
        authority: UpdateReadAuthority, current: () -> Boolean,
    ) = commitAdmittedShelfWrite(
        { admit -> coordinator.reconcileCompleted(identity, setOf(chapter), authority) { admit(); current() } },
        { if (it) updateMembershipChanged(identity, removed = true) },
    )

    private fun updateMembershipChanged(identity: BookIdentity.Remote, removed: Boolean) {
        reconcileSmartUpdates(setOf(identity)) { !removed }
        if (removed && identity in state.updates) state = state.copy(
            updates = state.updates - identity,
            updateOnlyEntries = state.updateOnlyEntries.filterNot { it.book.identity == identity },
        )
    }

    // Scan publication, Ignore/Undo and exact chapter completion change the update bit,
    // not website membership. Keep independent matches and already-current query results.
    private fun reconcileSmartUpdates(changed: Set<BookIdentity>, updated: (BookIdentity) -> Boolean) {
        if (changed.isEmpty()) return
        shelfRevision++
        subscription?.invalidate(setOf("unresolved_updates"))
        val sources = changed.mapNotNullTo(hashSetOf()) { (it as? BookIdentity.Remote)?.sourceId }
        val invalid = countSources.filterValues { deps -> deps.updates.any(sources::contains) }.keys
        val folder = selectedCollectionId
        for ((id, dependencies) in ruleDependencies) {
            if ("unresolved_updates" !in dependencies) continue
            val cached = collectionEntryCache[id] ?: continue
            val retained = cached.reconcileCards { entry ->
                val key = entry.book.identity
                val match = entry.smartUpdateMatch
                if (match == null || key !in changed || match == updated(key)) entry else {
                    if (id == folder) {
                        if (key in state.selectedBookIds) clearSelection()
                        if (key == openingBookIdentity) retireOpening()
                        if (key == selectedEntry?.book?.identity) selectedEntry = null
                    }
                    null
                }
            }
            if (retained.isEmpty()) collectionEntryCache.remove(id) else collectionEntryCache[id] = retained
        }
        val entries = if (folder == null) state.entries else collectionEntryCache[folder]
        state = state.copy(entries = entries.orEmpty(), loading = state.loading || entries == null,
            collectionCounts = state.collectionCounts - invalid)
    }

    fun updateUnresolved(
        updates: List<org.tsuyomi.shared.librarydomain.UnresolvedUpdate>,
        session: org.tsuyomi.shared.librarydomain.UpdateSessionSummary?,
    ) {
        val byIdentity: Map<BookIdentity, org.tsuyomi.shared.librarydomain.UnresolvedUpdate> = updates.associateBy { it.identity }
        val previous = state.updates.keys
        if (byIdentity.keys != previous) {
            val changed = previous.minus(byIdentity.keys) + byIdentity.keys.minus(previous)
            reconcileSmartUpdates(changed, byIdentity::containsKey)
        }
        // Pinned updates use the existing cards. Only mirror-only books require
        // another query; an in-flight first mirror read checks its own input above.
        if (activeOwners.isNotEmpty() && byIdentity.keys != state.updates.keys) subscription?.invalidate(setOf("update_books"))
        val localIdentities = if (updates.isEmpty() || updatePresentationBooks.isEmpty()) emptySet()
            else rootEntries.mapTo(hashSetOf()) { it.book.identity }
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
    suspend fun setUpdateFilter(filter: LibraryUpdateFilter) {
        val needsRead = reloadMutex.withLock {
            if (!restoredPreferences) pendingUpdateFilterMutation = filter
            val error = state.failure ?: state.refreshFailure
            val ready = tabReady(state.filter, filter)
            val loading = !ready && error == null
            val startRead = loading && !state.loading && state.isRootProjection
            state = state.copy(updateFilter = filter, loading = loading,
                failure = error.takeUnless { ready }, refreshFailure = error.takeIf { ready })
            lastPresentationPreferences = null
            preferencesRepository.updateShowUpdatesOnly(filter == LibraryUpdateFilter.UPDATES_ONLY)
            startRead
        }
        if (needsRead) {
            if (lifecycleManaged) invalidate() else lastFailureMessage?.let { reload(it) }
        }
    }

    fun setFilterAndSortPanelExpanded(expanded: Boolean) {
        filterSortPanelExpanded = expanded
    }


    private fun tabKey(filter: SystemLibraryFilter): String = "$profileName:${filter.name}"

    private fun defaultTabPresentation(filter: SystemLibraryFilter): LibraryTabPresentationPreferences =
        defaultTabPresentationFor(filter)

    private fun tabPresentation(filter: SystemLibraryFilter): LibraryTabPresentationPreferences =
        tabPresentations[tabKey(filter)] ?: defaultTabPresentation(filter)

    private fun currentTabPresentation(): LibraryTabPresentationPreferences = LibraryTabPresentationPreferences(
        layout = state.layout.name,
        sortMode = state.sortMode.name,
        sortDescending = state.sortDescending,
        firstVisibleIndex = liveFirstVisibleIndex,
        firstVisibleOffset = liveFirstVisibleOffset,
    )

    private suspend fun persistCurrentTabPresentation() {
        if (!restoredPreferences && state.filter != restoredPresentationFilter) return
        if (selectedCollectionId != null || state.filter !in setOf(
                SystemLibraryFilter.ALL,
                SystemLibraryFilter.CONTINUE,
                SystemLibraryFilter.READ_LATER,
            )
        ) return
        val key = tabKey(state.filter)
        val presentation = currentTabPresentation()
        tabPresentations = tabPresentations + (key to presentation)
        lastPresentationPreferences = null
        preferencesRepository.updateTabPresentation(key, presentation)
    }

    fun recordLiveViewport(firstVisibleIndex: Int, firstVisibleOffset: Int) {
        liveFirstVisibleIndex = firstVisibleIndex.coerceAtLeast(0)
        liveFirstVisibleOffset = firstVisibleOffset.coerceAtLeast(0)
    }

    fun updateViewport(firstVisibleIndex: Int, firstVisibleOffset: Int) {
        val nextIndex = firstVisibleIndex.coerceAtLeast(0)
        val nextOffset = firstVisibleOffset.coerceAtLeast(0)
        if (!restoredPreferences && selectedCollectionId == null) {
            pendingTabViewportMutations[state.filter] = nextIndex to nextOffset
        }
        liveFirstVisibleIndex = nextIndex
        liveFirstVisibleOffset = nextOffset
        state = state.copy(
            firstVisibleIndex = nextIndex,
            firstVisibleOffset = nextOffset,
        )
    }

    suspend fun persistViewport(firstVisibleIndex: Int, firstVisibleOffset: Int) {
        updateViewport(firstVisibleIndex, firstVisibleOffset)
        persistCurrentTabPresentation()
    }

    suspend fun cycleLayout() {
        val nextLayout = state.layout.next()
        if (!restoredPreferences && selectedCollectionId == null) {
            pendingTabLayoutMutations[state.filter] = nextLayout
            pendingTabViewportMutations[state.filter] = 0 to 0
        }
        liveFirstVisibleIndex = 0
        liveFirstVisibleOffset = 0
        state = state.copy(layout = nextLayout, firstVisibleIndex = 0, firstVisibleOffset = 0)
        persistCurrentTabPresentation()
    }

    suspend fun selectSort(mode: LibrarySortMode) {
        if (!restoredPreferences && selectedCollectionId == null) {
            pendingTabSortModeMutations[state.filter] = mode
            pendingTabViewportMutations[state.filter] = 0 to 0
        }
        liveFirstVisibleIndex = 0
        liveFirstVisibleOffset = 0
        state = state.copy(sortMode = mode, firstVisibleIndex = 0, firstVisibleOffset = 0)
        persistCurrentTabPresentation()
    }

    suspend fun selectSortDirection(descending: Boolean) {
        if (!restoredPreferences && selectedCollectionId == null) {
            pendingTabSortDirectionMutations[state.filter] = descending
            pendingTabViewportMutations[state.filter] = 0 to 0
        }
        liveFirstVisibleIndex = 0
        liveFirstVisibleOffset = 0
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
        repository.commitShelfWrite({
            val currentIds = repository.manualCollectionIds(identity) intersect manualIds
            val change = ShelfChange.Manual(added = collectionIds - currentIds, removed = currentIds - collectionIds)
            change.removed.forEach { collectionId -> repository.removeManualMembership(collectionId, identity) }
            change.added.forEach { collectionId -> repository.addManualMembership(collectionId, identity) }
            change
        }) { bookChanged(identity, it) }
        reload(failureMessage)
    }.onFailure {
        if (it is CancellationException) throw it
        collectionMessage = failureMessage
    }.isSuccess

    fun isWebsiteGroupingEnabled(sourceId: String): Boolean = sourceId in state.websiteGroupingSourceIds

    suspend fun setWebsiteGroupingEnabled(
        sourceId: String,
        enabled: Boolean,
        failureMessage: String,
    ): Boolean = runCatching {
        lastPresentationPreferences = null
        preferencesRepository.updateWebsiteGrouping(sourceId, enabled)
        if (!restoredPreferences) pendingWebsiteGroupingMutations[sourceId] = enabled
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
        val moving = current.filter { it is LibraryRootItem.Book && it.entry.book.identity in moved }
        require(moving.isNotEmpty() && moving.size == moved.size)
        val remaining = current.filterNotTo(ArrayList(current.size)) { item ->
            item is LibraryRootItem.Book && item.entry.book.identity in moved
        }
        val removedBefore = current.subList(0, destinationIndex).count { item ->
            item is LibraryRootItem.Book && item.entry.book.identity in moved
        }
        remaining.addAll(destinationIndex - removedBefore, moving)
        persistRootSequence(remaining)
        if (state.isRootProjection) clearSelection()
        if (!lifecycleManaged) reload(failureMessage)
    }.onFailure {
        if (it is CancellationException) throw it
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
        if (!lifecycleManaged) reload(failureMessage)
    }.onFailure {
        if (it is CancellationException) throw it
        collectionMessage = failureMessage
    }.isSuccess

    private suspend fun persistRootSequence(items: List<LibraryRootItem>) {
        val previous = rootEntries
        val ordered = ArrayList<LibraryEntry>(previous.size)
        val placements = buildList {
            items.forEach { item ->
                when (item) {
                    is LibraryRootItem.Book -> ordered.add(item.entry)
                    is LibraryRootItem.Collection, is LibraryRootItem.Mirror -> add(
                        LibraryRootNodePreference(item.key, ordered.size),
                    )
                }
            }
        }
        // A projection must not read the new book order with the old structural offsets.
        reloadMutex.withLock {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                var booksCommitted = false
                try {
                    preferencesRepository.updateRootNodes(placements) {
                        repository.reorderLibrary(ordered.map { it.book.identity })
                        booksCommitted = true
                    }
                    state = state.copy(rootNodePlacements = placements.map { LibraryRootNodePlacement(it.id, it.bookOffset) })
                } finally {
                    // If the second store fails, retain the actual committed book order
                    // with the last durable placements, and refresh rather than reporting success.
                    if (booksCommitted) {
                        lastPresentationPreferences = null
                        if (rootEntries === previous) {
                            rootEntries = ordered
                            if (state.isRootProjection) state = state.copy(entries = ordered)
                        } else loadedTabs.remove(SystemLibraryFilter.ALL)
                        shelfRevision++
                        invalidate()
                    }
                }
            }
        }
        currentCoroutineContext().ensureActive()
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
        retireOpening()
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
        retireOpening()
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
        retireOpening()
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
        val collection = LibraryCollection(collectionId, CollectionKind.MANUAL, title.trim(), null,
            collections.size.toLong(), now, now)
        repository.commitShelfWrite({ repository.createManualCollectionWithMemberships(collection, selected) }) {
            booksChanged(selected, ShelfChange.Manual(added = setOf(collectionId)))
        }
        val existingPlacements = state.rootNodePlacements
        val newPlacement = LibraryRootNodePlacement(libraryCollectionRootId(collectionId), 0)
        val placements = listOf(newPlacement) + existingPlacements.filterNot { it.id == newPlacement.id }
        lastPresentationPreferences = null
        preferencesRepository.updateRootNodes(placements.map { LibraryRootNodePreference(it.id, it.bookOffset) })
        state = state.copy(rootNodePlacements = placements)
        clearSelection()
        reload(failureMessage)
    }.onFailure {
        if (it is CancellationException) throw it
        collectionMessage = failureMessage
    }.isSuccess

    suspend fun addSelectionToCollection(collectionId: String, failureMessage: String): Boolean = runCatching {
        when (state.selectionKind) {
            LibrarySelectionKind.BOOK -> {
                val selected = state.selectedBookIds
                repository.commitShelfWrite({ repository.addManualMemberships(collectionId, selected) }) {
                    booksChanged(selected, ShelfChange.Manual(added = setOf(collectionId)))
                }
            }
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
    }.onFailure { if (it is CancellationException) throw it }.isSuccess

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
            val change = when {
                manualCollectionId != null -> ShelfChange.Manual(removed = setOf(manualCollectionId))
                !forceRootScope && state.filter == SystemLibraryFilter.READ_LATER -> ShelfChange.ReadLater
                else -> ShelfChange.Unpin
            }
            val members = when {
                manualCollectionId != null -> repository.collectionEntries(manualCollectionId)
                change == ShelfChange.ReadLater -> repository.readLaterEntries()
                else -> repository.libraryEntries()
            }.associateBy { it.book.identity }
            val targets = identities intersect members.keys
            val titles = targets.map { members.getValue(it).book.title }
            if (targets.isNotEmpty()) repository.commitShelfWrite({
                when {
                    manualCollectionId != null -> repository.removeManualMemberships(manualCollectionId, targets)
                    change == ShelfChange.ReadLater -> targets.forEach { repository.setReadLater(it, false) }
                    else -> repository.removeFromLibrary(targets)
                }
            }) { booksChanged(targets, change) }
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
            // The transaction owns subtree expansion and reparenting. Deliver its actual
            // surviving tree, not a second interpretation of the preview on the UI thread.
            val remaining = repository.commitShelfWrite({
                if (repository.deleteCollections(plan)) repository.collections() else null
            }) { tree ->
                if (tree != null) collectionsDeleted(plan, tree)
            }
            if (remaining == null) {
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
        reload(failureMessage)
        return true
    }

    private fun collectionsDeleted(plan: CollectionDeletionPlan, remaining: List<LibraryCollection>) {
        shelfRevision++
        invalidate()
        val valid = remaining.mapTo(hashSetOf()) { it.collectionId }
        val removed = collections.mapTo(hashSetOf()) { it.collectionId }.apply {
            addAll(plan.selectedIds)
            removeAll(valid)
        }
        val invalid = removed.toMutableSet()
        if (plan.membershipCount > 0) {
            val change = ShelfChange.Manual(removed = removed)
            for (folder in remaining) {
                val id = folder.collectionId
                if (folder.kind == CollectionKind.SMART && change.affectsRule(ruleDependencies[id])) invalid.add(id)
            }
        }
        collections = remaining
        collectionEntryCache.keys.removeAll(invalid)
        countSources.keys.removeAll(invalid)
        ruleDependencies = ruleDependencies - removed
        val currentInvalid = selectedCollectionId in invalid
        if (currentInvalid) retireOpening()
        if (deletionPreview === plan || currentInvalid || state.selectedCollectionIds.any(removed::contains)) clearSelection()
        val removedNodes = removed.mapTo(hashSetOf(), ::libraryCollectionRootId)
        state = state.copy(
            entries = if (currentInvalid) emptyList() else state.entries,
            loading = currentInvalid || state.loading,
            collectionCounts = state.collectionCounts - invalid,
            rootNodePlacements = state.rootNodePlacements.filterNot { it.id in removedNodes },
        )
    }

    suspend fun reorderBooks(
        moved: Set<BookIdentity>,
        destinationIndex: Int,
        failureMessage: String,
    ): Boolean = runCatching {
        require(state.sortMode == LibrarySortMode.CUSTOM && state.filter == SystemLibraryFilter.ALL)
        val collectionId = requireNotNull(selectedCollectionId)
        require(currentCollection()?.kind == CollectionKind.MANUAL)
        val current = state.entries
        // Both drag and explicit moves use pre-removal visual slots. Only children precede CUSTOM books.
        val slot = destinationIndex - collections.count { it.parentCollectionId == collectionId }
        require(slot in 0..current.size)
        val moving = current.filter { it.book.identity in moved }
        require(moving.isNotEmpty() && moving.size == moved.size)
        val ordered = current.filterNotTo(ArrayList(current.size)) { it.book.identity in moved }
        val removedBefore = current.subList(0, slot).count { it.book.identity in moved }
        ordered.addAll(slot - removedBefore, moving)
        val previous = collectionEntryCache[collectionId]
        reloadMutex.withLock {
            currentCoroutineContext().ensureActive()
            withContext(NonCancellable) {
                repository.reorderManualMemberships(collectionId, ordered.map { it.book.identity })
                if (collectionEntryCache[collectionId] === previous) {
                    collectionEntryCache[collectionId] = ordered
                    if (selectedCollectionId == collectionId) state = state.copy(entries = ordered)
                } else collectionEntryCache.remove(collectionId)
                shelfRevision++
                invalidate()
            }
        }
        currentCoroutineContext().ensureActive()
        if (selectedCollectionId == collectionId) clearSelection()
        if (!lifecycleManaged) reload(failureMessage)
    }.onFailure {
        if (it is CancellationException) throw it
        collectionMessage = failureMessage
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
        val revision = sourceDisplayRevision
        val readRevision = shelfRevision
        val resolved = identity?.let { repository.libraryEntry(it)?.takeIf { entry -> entry.localMembership } }
            ?.let { ownedEntries(listOf(it)).single() }
        if (revision != sourceDisplayRevision || readRevision != shelfRevision) return
        selectedEntry = resolved
        selectedEntry?.let { tagDraft = it.localTags.joinToString("，") }
    }

    suspend fun updateDetailCollection(
        detail: org.tsuyomi.shared.sourcecontract.SourceBookDetail,
        failureMessage: String,
        collectionId: String,
        createTitle: String? = null,
        remove: Boolean = false,
        admission: () -> Unit,
    ): Boolean {
        val summary = detail.summary
        val now = Instant.now()
        val book = LibraryBook(
            summary.identity, summary.title, now, now, author = summary.author,
            coverUrl = summary.coverUrl, coverPurpose = summary.coverPurpose, canonicalUrl = summary.canonicalUrl,
            remoteTags = detail.tags.toSet(), status = detail.status,
        )
        if (createTitle != null) return createManualCollection(
            createTitle, setOf(summary.identity), failureMessage, collectionId, book, admission,
        )
        try {
            admission()
            repository.commitShelfWrite({
                if (remove) repository.removeManualMembership(collectionId, summary.identity)
                else repository.joinManualCollection(collectionId, book, admission)
                admission()
            }) {
                val change = if (remove) ShelfChange.Manual(removed = setOf(collectionId)) else ShelfChange.Manual(added = setOf(collectionId))
                bookChanged(summary.identity, change)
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

    suspend fun createManualCollection(
        title: String, selectedBooks: Set<BookIdentity>, failureMessage: String,
        draftId: String,
        missingBook: LibraryBook? = null,
        admission: (() -> Unit)? = null,
    ): Boolean {
        if (title.isBlank() || title.trim().length > 256) return false
        try {
            val now = Instant.now()
            val collection = LibraryCollection(draftId, CollectionKind.MANUAL, title.trim(), null,
                collections.size.toLong(), now, now)
            repository.commitShelfWrite({
                repository.createManualCollectionWithMemberships(collection, selectedBooks, missingBook, admission)
            }) { booksChanged(selectedBooks, ShelfChange.Manual(added = setOf(draftId))) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            collectionMessage = failureMessage
            return false
        }
        reload(failureMessage)
        return true
    }

    private suspend fun replaceSmartRule(id: String, title: String, rule: SmartRule) {
        repository.commitShelfWrite({ repository.updateSmartCollection(id, title, rule) }) {
            shelfRevision++
            invalidate()
            collectionEntryCache.remove(id)
            countSources.remove(id)
            ruleDependencies = ruleDependencies - id
            val active = selectedCollectionId == id
            if (active) {
                retireOpening()
                clearSelection()
                selectedEntry = null
            }
            state = state.copy(entries = if (active) emptyList() else state.entries,
                loading = active || state.loading, collectionCounts = state.collectionCounts - id)
        }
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
                    replaceSmartRule(draftId, title, rule)
                } else return false
            } else {
                replaceSmartRule(collectionId, title, rule)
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
        val collection = repository.collections().firstOrNull { it.collectionId == collectionId && it.kind == CollectionKind.SMART }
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
        val tags = tagDraft.split(',', '，')
        repository.commitShelfWrite({ repository.setLocalTags(entry.book.identity, tags) }) {
            bookChanged(entry.book.identity, ShelfChange.Metadata)
        }
        reload(failureMessage)
        refreshSelectedFromVisibleEntries(entry.book.identity)
    }

    suspend fun setRating(rating: Int?, failureMessage: String) {
        val entry = selectedEntry ?: return
        repository.commitShelfWrite({ repository.setRating(entry.book.identity, rating) }) {
            bookChanged(entry.book.identity, ShelfChange.Metadata)
        }
        reload(failureMessage)
        refreshSelectedFromVisibleEntries(entry.book.identity)
    }

    suspend fun toggleReadLater(failureMessage: String) {
        val entry = selectedEntry ?: return
        repository.commitShelfWrite({ repository.setReadLater(entry.book.identity, !entry.readLater) }) {
            bookChanged(entry.book.identity, ShelfChange.ReadLater)
        }
        reload(failureMessage)
        refreshSelectedFromVisibleEntries(entry.book.identity)
    }

    suspend fun removeSelected() {
        val identity = selectedEntry?.book?.identity ?: return
        repository.commitShelfWrite({ repository.removeFromLibrary(identity) }) { bookChanged(identity, ShelfChange.Unpin) }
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

    internal class StartupLibrarySeed(
        val profileName: String,
        val collections: List<LibraryCollection>,
        val rootEntries: List<LibraryEntry>,
        val continueEntries: List<LibraryEntry>,
        val readLaterEntries: List<LibraryEntry>,
        val tabPresentations: Map<String, LibraryTabPresentationPreferences>,
        val presentationPreferences: LibraryPresentationPreferences,
        val rootNodePlacements: List<LibraryRootNodePlacement>,
        val collectionCounts: Map<String, Int>,
        val mirrorShortcuts: List<LibraryMirrorShortcut>,
    )

    @Volatile private var startupSeedDeferred: kotlinx.coroutines.Deferred<StartupLibrarySeed?>? = null

    internal fun attachStartupSeed(deferred: kotlinx.coroutines.Deferred<StartupLibrarySeed?>?) {
        if (deferred != null && !restoredPreferences && startupSeedDeferred == null) {
            startupSeedDeferred = deferred
        }
    }

    private fun mergePendingPresentationLocked(
        baseTabs: Map<String, LibraryTabPresentationPreferences>,
        basePrefs: LibraryPresentationPreferences,
    ): Triple<Map<String, LibraryTabPresentationPreferences>, LibraryPresentationPreferences, List<String>> {
        val mergedTabs = baseTabs.toMutableMap()
        val mutatedTabs = pendingTabLayoutMutations.keys +
            pendingTabSortModeMutations.keys +
            pendingTabSortDirectionMutations.keys +
            pendingTabViewportMutations.keys
        val mutatedTabKeys = ArrayList<String>(mutatedTabs.size)
        for (filter in mutatedTabs) {
            val key = tabKey(filter)
            mutatedTabKeys.add(key)
            val existing = mergedTabs[key] ?: defaultTabPresentation(filter)
            val viewport = pendingTabViewportMutations[filter]
            mergedTabs[key] = existing.copy(
                layout = pendingTabLayoutMutations[filter]?.name ?: existing.layout,
                sortMode = pendingTabSortModeMutations[filter]?.name ?: existing.sortMode,
                sortDescending = pendingTabSortDirectionMutations[filter] ?: existing.sortDescending,
                firstVisibleIndex = viewport?.first ?: existing.firstVisibleIndex,
                firstVisibleOffset = viewport?.second ?: existing.firstVisibleOffset,
            )
        }
        val mergedGrouping = if (pendingWebsiteGroupingMutations.isEmpty()) {
            basePrefs.websiteGroupingBySource
        } else {
            basePrefs.websiteGroupingBySource + pendingWebsiteGroupingMutations
        }
        val mergedPrefs = basePrefs.copy(
            showUpdatesOnly = pendingUpdateFilterMutation?.let { it == LibraryUpdateFilter.UPDATES_ONLY }
                ?: basePrefs.showUpdatesOnly,
            websiteGroupingBySource = mergedGrouping,
            tabPresentations = mergedTabs,
        )
        pendingUpdateFilterMutation = null
        pendingWebsiteGroupingMutations.clear()
        pendingTabLayoutMutations.clear()
        pendingTabSortModeMutations.clear()
        pendingTabSortDirectionMutations.clear()
        pendingTabViewportMutations.clear()
        return Triple(mergedTabs, mergedPrefs, mutatedTabKeys)
    }

    internal fun applyStartupSeed(
        seed: StartupLibrarySeed,
        preserveSavedPresentation: Boolean,
    ): List<Pair<String, LibraryTabPresentationPreferences>> {
        val (mergedTabs, mergedPrefs, mutatedTabKeys) = mergePendingPresentationLocked(
            seed.tabPresentations + tabPresentations,
            seed.presentationPreferences,
        )
        val persistedPendingTabs = mutatedTabKeys.map { key -> key to mergedTabs.getValue(key) }
        collections = seed.collections
        rootEntries = seed.rootEntries
        continueEntries = seed.continueEntries
        readLaterEntries = seed.readLaterEntries
        tabPresentations = mergedTabs
        restoredPreferences = true
        lastPresentationPreferences = mergedPrefs
        loadedTabs.addAll(
            listOf(SystemLibraryFilter.ALL, SystemLibraryFilter.CONTINUE),
        )
        val activeFilter = state.filter
        val tab = if (preserveSavedPresentation && activeFilter == restoredPresentationFilter) {
            currentTabPresentation()
        } else {
            tabPresentation(activeFilter)
        }
        val layout = runCatching { org.tsuyomi.feature.library.LibraryLayout.valueOf(tab.layout) }
            .getOrDefault(state.layout)
        val sortMode = runCatching { LibrarySortMode.valueOf(tab.sortMode) }
            .getOrDefault(state.sortMode)
        val index = tab.firstVisibleIndex.coerceAtLeast(0)
        val offset = tab.firstVisibleOffset.coerceAtLeast(0)
        liveFirstVisibleIndex = index
        liveFirstVisibleOffset = offset
        val activeEntries = when (activeFilter) {
            SystemLibraryFilter.CONTINUE -> continueEntries
            SystemLibraryFilter.READ_LATER -> readLaterEntries
            else -> rootEntries
        }
        state = state.copy(
            entries = activeEntries,
            rootNodePlacements = seed.rootNodePlacements,
            collectionCounts = seed.collectionCounts,
            updateFilter = if (mergedPrefs.showUpdatesOnly) {
                LibraryUpdateFilter.UPDATES_ONLY
            } else {
                LibraryUpdateFilter.ALL
            },
            mirrorShortcuts = qualifyMirrorDestinations(seed.mirrorShortcuts),
            websiteGroupingSourceIds = mergedPrefs.websiteGroupingBySource.filterValues { it }.keys,
            layout = layout,
            sortMode = sortMode,
            sortDescending = tab.sortDescending,
            firstVisibleIndex = index,
            firstVisibleOffset = offset,
            isRootProjection = activeFilter == SystemLibraryFilter.ALL,
            loading = activeFilter !in loadedTabs,
            refreshing = false,
        )
        return persistedPendingTabs
    }

    internal companion object {
        private const val MAX_RETAINED_COVER_STATES = 32

        private fun defaultTabPresentationFor(filter: SystemLibraryFilter): LibraryTabPresentationPreferences = when (filter) {
            SystemLibraryFilter.ALL -> LibraryTabPresentationPreferences(sortMode = LibrarySortMode.SMART.name)
            SystemLibraryFilter.CONTINUE -> LibraryTabPresentationPreferences(
                sortMode = LibrarySortMode.RECENT.name,
                sortDescending = true,
            )
            SystemLibraryFilter.READ_LATER -> LibraryTabPresentationPreferences(
                sortMode = LibrarySortMode.ADDED.name,
                sortDescending = true,
            )
            SystemLibraryFilter.UNREAD, SystemLibraryFilter.DORMANT -> defaultTabPresentationFor(SystemLibraryFilter.ALL)
        }

        suspend fun readStartupSeed(
            repository: RoomLibraryRepository,
            preferencesRepository: LibraryPreferencesRepository,
            profileName: String,
        ): StartupLibrarySeed = readStartupSeed(repository, preferencesRepository) { profileName }

        suspend fun readStartupSeed(
            repository: RoomLibraryRepository,
            preferencesRepository: LibraryPreferencesRepository,
            resolveProfileName: suspend () -> String,
        ): StartupLibrarySeed = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            coroutineScope {
                val profileTask = async { resolveProfileName() }
                val colsTask = async { repository.collections() }
                val entriesTask = async { repository.libraryEntries() }
                val continueTask = async { repository.readerHistoryEntries() }
                val mirrorRootsTask = async { repository.remoteMirrorSourceRoots() }
                val cols = colsTask.await()
                val visibleFolders = cols.filter { it.parentCollectionId == null }
                val manualTask = if (visibleFolders.any { it.kind == CollectionKind.MANUAL }) {
                    async { repository.manualCollectionCounts() }
                } else null
                val roots = entriesTask.await()
                val continues = continueTask.await()
                val mirrorRoots = mirrorRootsTask.await()
                val profileName = profileTask.await()
                val defaults = SystemLibraryFilter.primaryTabs.associate {
                    "$profileName:${it.name}" to defaultTabPresentationFor(it)
                }
                val prefs = preferencesRepository.migrateLegacyRootPresentation(defaults)
                val counts = mutableMapOf<String, Int>()
                // Only the first scoped projection knows which mirror members and updates are visible.
                counts.recordCollectionCounts(visibleFolders, manualTask?.await(), emptySet(), null)
                val mirrorShortcuts = mirrorRoots.map { (sourceId, displayName) ->
                    LibraryMirrorShortcut(
                        sourceId = sourceId,
                        targetId = null,
                        label = displayName,
                        count = null,
                        frozen = false,
                        dropUnavailableReason = "来源不可用",
                    )
                }
                val structuralIds = linkedSetOf<String>()
                visibleFolders.sortedWith(compareBy<LibraryCollection> { it.displayOrder }.thenBy { it.collectionId })
                    .forEach { structuralIds.add(libraryCollectionRootId(it.collectionId)) }
                mirrorShortcuts.sortedWith(compareBy<LibraryMirrorShortcut> { it.label }.thenBy { it.sourceId })
                    .forEach { structuralIds.add(libraryMirrorRootId(it.sourceId)) }
                val placements = buildList {
                    prefs.rootNodes.forEach { preference ->
                        if (structuralIds.remove(preference.id)) add(LibraryRootNodePlacement(preference.id, preference.bookOffset))
                    }
                    structuralIds.forEach { add(LibraryRootNodePlacement(it, 0)) }
                }
                StartupLibrarySeed(
                    profileName = profileName,
                    collections = cols,
                    rootEntries = roots,
                    continueEntries = continues,
                    readLaterEntries = emptyList(),
                    tabPresentations = prefs.tabPresentations,
                    presentationPreferences = prefs,
                    rootNodePlacements = placements,
                    collectionCounts = counts,
                    mirrorShortcuts = mirrorShortcuts,
                )
            }
        }

        fun create(
            repository: RoomLibraryRepository,
            preferencesRepository: LibraryPreferencesRepository,
            profileName: String,
            initialSeed: StartupLibrarySeed?,
        ): LibraryFlowController {
            val controller = LibraryFlowController(repository, preferencesRepository, profileName)
            initialSeed?.takeIf { it.profileName == profileName }?.let {
                controller.applyStartupSeed(it, preserveSavedPresentation = false)
            }
            return controller
        }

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
            savedProfileName: String = profileName,
            initialSeed: StartupLibrarySeed? = null,
        ): LibraryFlowController {
            val sameProfile = savedProfileName == profileName
            return LibraryFlowController(
                repository,
                preferencesRepository,
                profileName,
                collectionId.ifEmpty { null },
                tagDraft,
                runCatching { LibraryTagLayout.valueOf(tagLayoutName) }.getOrDefault(LibraryTagLayout.CHIPS),
                runCatching { SystemLibraryFilter.valueOf(filterName) }.getOrDefault(SystemLibraryFilter.ALL),
                if (sameProfile) {
                    runCatching { org.tsuyomi.feature.library.LibraryLayout.valueOf(layoutName) }
                        .getOrDefault(org.tsuyomi.feature.library.LibraryLayout.GRID)
                } else org.tsuyomi.feature.library.LibraryLayout.GRID,
                if (sameProfile) {
                    runCatching { LibrarySortMode.valueOf(sortModeName) }.getOrDefault(LibrarySortMode.SMART)
                } else LibrarySortMode.SMART,
                if (sameProfile) sortDescending.toBooleanStrictOrNull() ?: false else false,
                if (sameProfile) firstVisibleIndex.toIntOrNull()?.coerceAtLeast(0) ?: 0 else 0,
                if (sameProfile) firstVisibleOffset.toIntOrNull()?.coerceAtLeast(0) ?: 0 else 0,
                hasSavedPresentation = sameProfile && collectionId.isEmpty(),
            ).also { restored ->
                if (sameProfile && collectionId.isEmpty()) {
                    restored.tabPresentations = mapOf(restored.tabKey(restored.callerTab) to restored.currentTabPresentation())
                }
                if (collectionId.isEmpty() && initialSeed != null && initialSeed.profileName == profileName) {
                    restored.applyStartupSeed(initialSeed, preserveSavedPresentation = sameProfile)
                }
            }
        }
    }
}

@Composable
internal fun rememberLibraryFlowController(
    repository: RoomLibraryRepository,
    preferencesRepository: LibraryPreferencesRepository,
    profileName: String,
    initialSeed: LibraryFlowController.StartupLibrarySeed? = null,
    startupSeedDeferred: kotlinx.coroutines.Deferred<LibraryFlowController.StartupLibrarySeed?>? = null,
): LibraryFlowController {
    val saver = remember(repository, preferencesRepository, profileName, initialSeed, startupSeedDeferred) {
        listSaver<LibraryFlowController, String>(
            save = {
                listOf(
                    it.savedCollectionId(),
                    it.tagDraft,
                    it.savedCallerTab().name,
                    it.state.layout.name,
                    it.state.sortMode.name,
                    it.state.sortDescending.toString(),
                    it.liveFirstVisibleIndex.toString(),
                    it.liveFirstVisibleOffset.toString(),
                    it.tagLayout.name,
                    it.profileName,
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
                    it.getOrElse(9) { "" },
                    initialSeed = initialSeed,
                ).also { controller -> controller.attachStartupSeed(startupSeedDeferred) }
            },
        )
    }
    return rememberSaveable(profileName, saver = saver) {
        LibraryFlowController.create(repository, preferencesRepository, profileName, initialSeed)
            .also { it.attachStartupSeed(startupSeedDeferred) }
    }
}
