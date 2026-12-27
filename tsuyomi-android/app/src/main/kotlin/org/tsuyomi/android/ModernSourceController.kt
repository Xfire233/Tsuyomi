/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import org.tsuyomi.core.database.libraryMirrorSummary
import org.tsuyomi.core.database.LibraryMirrorSummary
import org.tsuyomi.core.ui.components.TsuyomiChromePosition
import android.content.SharedPreferences
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import java.time.Instant
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.tsuyomi.core.database.ProtectedHistoryImport
import org.tsuyomi.core.database.ProtectedHistoryImportOutcome
import org.tsuyomi.core.database.ProtectedSourceAuthority
import org.tsuyomi.core.database.ProtectedSourceObservation
import org.tsuyomi.core.database.RemoteMirrorNeedsAlignmentException
import org.tsuyomi.core.database.RemoteMirrorReplaceRequest
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.database.RemoteMutationRequest
import org.tsuyomi.core.network.HostNetworkException
import org.tsuyomi.core.network.HostCookieMetadataRequiredException
import org.tsuyomi.core.network.SourceReadTrace
import org.tsuyomi.core.network.ProtectedSourceCookieCustody
import org.tsuyomi.core.network.DirectActionTokenRegistry
import org.tsuyomi.core.network.HostNativeSingleHandoffTransport
import org.tsuyomi.core.network.HostNetworkError
import org.tsuyomi.core.network.HostSourceTransport
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.tsuyomi.core.security.CredentialStorageException
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.shared.librarydomain.SourceRemotePolicy
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.source.extensionmanager.*

internal const val MODERN_SOURCE_HOME_CACHE_LIMIT = 12

internal enum class HistoryImportOutcome { IMPORTED, PRESERVED, NOT_LISTED }

internal data class HistoryImportResult(
    val outcomes: Map<BookIdentity.Remote, HistoryImportOutcome>,
    val adoptedBook: BookIdentity.Remote?,
    val changed: Boolean,
) {
    val importedCount = outcomes.values.count { it == HistoryImportOutcome.IMPORTED }
    val preservedCount = outcomes.values.count { it == HistoryImportOutcome.PRESERVED }
    val notListedCount = outcomes.size - importedCount - preservedCount
}

/** Host-owned normalized state. No cursor, account proof or browser state is persisted in navigation. */
internal class ModernSourceController(
    context: Context,
    private val library: RoomLibraryRepository,
    private val sessions: SourceSessionOwner,
    private val normalizedStore: NormalizedSourceStore,
    private val retryVisibleCovers: () -> Unit,
    private val mergeLibraryBook: (org.tsuyomi.shared.librarydomain.LibraryBook?, SourceBookSummary, Instant) -> org.tsuyomi.shared.librarydomain.LibraryBook,
) {
    private val context = context.applicationContext
    private val browser = VerifiedBrowserSessionStore(this.context)
    private val preferences = this.context.getSharedPreferences("source-home-v2", Context.MODE_PRIVATE)
    val tagUsage = SourceHomeTagUsage(preferences)
    private val epoch = System.currentTimeMillis() * 1024
    internal var clockEpochMillis: () -> Long = System::currentTimeMillis
    internal var isOnlineCheck: () -> Boolean = { isNetworkOnline(context) }
    private val folderScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val folderCoalescer = SourceRequestCoalescer(folderScope)
    private val directoryPersistenceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var retirement by mutableLongStateOf(0L)
    private var homeGeneration = 0L
    private var readGeneration = 0L
    private var operationSerial = 0L
    private var operationJob: kotlinx.coroutines.Job? = null
    private var visibleAuthority: ProtectedSourceAuthority? = null
    private var operationSourceId: String? = null
    private var operationIsPull = false
    private var operationIsMutation = false
    private var operationIsHome = false
    private var activeHomeAppendOwner: String? = null
    private data class FavoriteIntentRevision(val source: Long, val authority: Long)
    private val favoriteActionRevisions = java.util.WeakHashMap<SourceFavoriteWriteLease, FavoriteIntentRevision>()
    private val credentialRevisions = mutableMapOf<String, Pair<String, Long>>()
    private var statusAuthority: ProtectedSourceAuthority? = null
    private var accountObservation: SourceAccountObservation? = null
    private var favoriteSnapshotAuthority: ProtectedSourceAuthority? = null
    private var favoriteSnapshotCookieAdmission: SnapshotCookieAdmission? by mutableStateOf(null)
    private class FavoriteTargetObservation(
        val identity: BookIdentity.Remote,
        val present: Boolean,
        val changed: Boolean,
        val authority: ProtectedSourceAuthority,
        val active: ActiveSourceSession,
        val client: SourceExtensionClient,
        val retirement: Long,
        val displayGeneration: Long,
        val operation: Long,
        val custody: ProtectedSourceCookieCustody?,
        val selectionCurrent: () -> Boolean,
    )
    private var favoriteTargetObservation: FavoriteTargetObservation? by mutableStateOf(null)
    private var favoriteDisplayGeneration by mutableLongStateOf(0L)
    private data class KnownFavorite(val owner: String, val present: Boolean?, val display: ProtectedSourceAuthority? = null)
    private var knownFavorites: Map<BookIdentity.Remote, KnownFavorite> by mutableStateOf(emptyMap())
    private var favoriteKnowledgeGeneration = 0L

    /** Local display restoration does not adopt account observations or grant live write custody. */
    suspend fun restoreKnownFavorite(identity: BookIdentity.Remote) {
        val active = sessions.active() ?: return
        if (active.packageInfo.manifest.sourceId.value != identity.sourceId || active.packageInfo.sourcePolicy?.favorites == null) return
        val generation = ++favoriteKnowledgeGeneration
        val (owner, display, alignment) = withContext(Dispatchers.IO) {
            try {
                Triple(normalizedAuthority(active), favoriteDisplayAuthority(active.packageInfo),
                    SourceGatewayFactory.mirrorAlignment(context, active.packageInfo))
            } catch (_: CredentialStorageException) { null }
            catch (_: CancellationException) { currentCoroutineContext().ensureActive(); null }
        } ?: return
        val coroutine = currentCoroutineContext()
        fun admit() {
            coroutine.ensureActive()
            if (sessions.active() != active || normalizedAuthority(active) != owner || favoriteDisplayAuthority(active.packageInfo) != display)
                throw CancellationException("Favorite display owner retired")
        }
        var present = withContext(Dispatchers.IO) {
            SourceGatewayFactory.withSourcePublication(context) {
                library.knownFavoriteMembership(identity, owner, displayAuthority = display, mirrorAlignment = alignment, admission = ::admit)
            }
        }
        if (present == null) {
            try {
                val (captured, custody) = captureSavedData(SourceExtensionClient::captureFavoriteCookieCustody, requireSourceEnabled = false)
                val proof = captured.authority?.copy(credentialAuthorityHmac = favoriteRecordAuthority(captured, custody?.authority))
                if (proof != null) {
                    val saved = SourceGatewayFactory.withSourcePublication(context) {
                        library.retainedProtectedFavoritesSnapshot(proof, mirrorAlignment = alignment) {
                            admit(); admitSavedData(captured, custody)
                        }
                    }
                    if (saved != null && SourceGatewayFactory.durableOwner(context, active.packageInfo, saved.first.accountId) == owner) {
                        present = SourceGatewayFactory.withSourcePublication(context) {
                            library.knownFavoriteMembership(identity, owner, baselineAuthority = saved.first, mirrorAlignment = alignment) {
                                admit(); admitSavedData(captured, custody)
                            }
                        }
                    }
                }
            } catch (_: HostCookieMetadataRequiredException) { /* Passive restoration never requests Cookie remediation. */ }
            catch (_: SourceProjectionException) { /* Unproved historical custody remains unknown. */ }
            catch (_: CredentialStorageException) { /* Retired credentials leave membership unknown. */ }
            catch (_: CancellationException) { currentCoroutineContext().ensureActive(); admit() }
        }
        admit()
        if (generation != favoriteKnowledgeGeneration) return
        knownFavorites = knownFavorites + (identity to KnownFavorite(owner, present, display))
    }

    private fun knownFavorite(packageInfo: VerifiedHxpPackage, identity: BookIdentity.Remote): KnownFavorite? {
        val known = knownFavorites[identity] ?: return null
        val active = sessions.active() ?: return null
        if (active.packageInfo.packageSha256 != packageInfo.packageSha256 ||
            active.packageInfo.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
            active.packageInfo.publisherFingerprint != packageInfo.publisherFingerprint ||
            packageInfo.manifest.sourceId.value != identity.sourceId) return null
        return try { known.takeIf { normalizedAuthority(active) == known.owner &&
            (known.display == null || favoriteDisplayAuthority(packageInfo) == known.display) } }
        catch (_: CancellationException) { null }
        catch (_: CredentialStorageException) { null }
    }

    private var favoriteSnapshotOperation = -1L
    private var historySnapshotAuthority: ProtectedSourceAuthority? = null
    private var historySnapshotCookieAdmission: SnapshotCookieAdmission? by mutableStateOf(null)
    private val directoryRequests = mutableMapOf<BookIdentity.Remote, Pair<Captured, Long>>()
    private val tokenDirectoryRequests = IdentityHashMap<NativeDirectoryRequestToken, Pair<Captured, Long>>()
    private val directoryRequestSequences = HashMap<BookIdentity.Remote, Long>()
    private val directoryCommittedSequences = HashMap<BookIdentity.Remote, Long>()
    private val directoryGenerations = HashMap<BookIdentity.Remote, Long>()
    private val directoryEnsureLocks = ConcurrentHashMap<BookIdentity.Remote, Mutex>()
    private val directoryProofWriteLocks = ConcurrentHashMap<BookIdentity.Remote, Mutex>()
    private val pendingDirectoryProofWrites = ConcurrentHashMap<BookIdentity.Remote, kotlinx.coroutines.Job>()
    @Volatile private var closing = false
    private val closeInitiated = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var closeDrainJob: kotlinx.coroutines.Job? = null
    private val nativeDirectories = mutableMapOf<BookIdentity.Remote, Pair<Captured, org.tsuyomi.shared.sourcecontract.SourceDirectory>>()
    @Volatile private var normalizedPartition: Pair<ActiveSourceSession, String>? = null
    // A committed position is not a running traversal. Every append gets its own foreground admission.
    private var homeRead: SourceHomeContinuation? = null
    internal data class HomeTab(
        val selected: Map<String, String>, var page: SourceHomePageV2? = null,
        var read: SourceHomeContinuation? = null, var failure: String? = null,
        var appendFailure: Boolean = false,
        var failedFilterSelections: Map<String, String>? = null,
        val pages: Int = 1,
    )
    internal data class HomeEvidence(
        val active: ActiveSourceSession, val client: SourceExtensionClient, val retirement: Long,
        val credentialRevision: Long, val sourceEnabledRevision: Long,
        val availability: org.tsuyomi.shared.librarydomain.SourceAvailability,
    )
    private fun Captured.homeEvidence() = HomeEvidence(active, client, retirement, lease.credentialRevision,
        sourceEnabledRevision, availability)
    internal data class HomeGridAnchor(val key: String, val offset: Int, val presentation: String, val index: Int)
    internal class HomeViewport(var grid: HomeGridAnchor? = null, var native: String? = null) {
        var owner: Any? = null
        var nativePresentation: String? = null
    }
    val homeViewports = linkedMapOf<String, HomeViewport>()
    var homeMenuPosition = TsuyomiChromePosition()
        private set
    class ParkedHome internal constructor(
        internal val evidence: HomeEvidence,
        internal val primary: String?,
        internal val tabs: Map<String, HomeTab>,
        internal val viewports: Map<String, HomeViewport>,
        internal val menuPosition: TsuyomiChromePosition,
    ) {
        val cost = viewports.size + tabs.values.sumOf { tab ->
            1 + requireNotNull(tab.page).sections.sumOf { it.items.size } + if (tab.read == null) 0 else tab.pages
        }
    }
    private val homeTabs = LinkedHashMap<String, HomeTab>(MODERN_SOURCE_HOME_CACHE_LIMIT, 0.75f, true)
    var homeNavigation: SourceHomePageV2? by mutableStateOf(null); private set
    var homeCacheGeneration by mutableLongStateOf(0L); private set
    fun cachedHomeSelections(): List<Map<String, String>> = homeTabs.values.mapNotNull { it.page?.selectedFilters }
    private fun trimHomeTabs() {
        while (homeTabs.size > MODERN_SOURCE_HOME_CACHE_LIMIT) homeTabs.remove(homeTabs.keys.first { it != homePrimary })
    }
    var homePrimary: String? by mutableStateOf(null); private set
    private var homePendingSelections: Map<String, String>? = null
    private var homeEvidence: HomeEvidence? = null

    private fun clearHomeCache() {
        homeTabs.clear()
        homeViewports.clear()
        homeMenuPosition = TsuyomiChromePosition()
        homeCacheGeneration++
    }

    private fun HomeEvidence.matchesVisit(visit: ActiveSourceSession): Boolean {
        if (visit.readGeneration != active.readGeneration) return false
        val session = sessions.clientFor(visit) ?: return false
        if (session.projections !== client) return false
        // An accepted write can promote credentials in place on an otherwise identical client.
        val revision = synchronized(credentialRevisions) { credentialRevisions[visit.packageInfo.manifest.sourceId.value] } ?: return false
        return revision.second == credentialRevision && revision.first == session.credentialStorageRevision
    }

    /** Called only at a successful switch, while the departing visit still owns its session. */
    fun parkHome(): ParkedHome? {
        val evidence = homeEvidence ?: return null
        if (retirement != evidence.retirement || !evidence.matchesVisit(evidence.active)) return null
        // During a cold primary replacement, navigation still describes the last committed primary.
        val navigation = homeNavigation ?: return null
        val primary = navigation.filters.firstOrNull()?.let { navigation.selectedFilters[it.id] ?: it.defaultValue }
        val tabs = linkedMapOf<String, HomeTab>()
        homeTabs.forEach { (key, tab) ->
            // New page identity also fences delayed viewport/filter callbacks after A -> B -> A.
            tab.page?.let { tabs[key] = tab.copy(page = it.copy()) }
        }
        if (primary.orEmpty() !in tabs) return null
        return ParkedHome(evidence, primary, tabs, homeViewports.mapValues { (_, viewport) ->
            HomeViewport(viewport.grid, viewport.native)
        }, homeMenuPosition.snapshot())
    }

    /** Session preparation already checked live eligibility on IO. Never replay an old admission or challenge. */
    fun restoreHome(saved: ParkedHome) {
        val active = sessions.active() ?: return
        val evidence = saved.evidence
        if (!evidence.matchesVisit(active)) return
        val tab = saved.tabs.getValue(saved.primary.orEmpty())
        val page = requireNotNull(tab.page)
        homeTabs.putAll(saved.tabs)
        homeViewports.putAll(saved.viewports)
        homeMenuPosition = saved.menuPosition
        homeEvidence = evidence.copy(active = active, retirement = retirement)
        boundSource = page.sourceId
        homePrimary = saved.primary
        homeNavigation = page
        home = page
        homeRead = tab.read
        homePendingSelections = tab.selected
        failure = tab.failure
        verificationNavigationBlocked = tab.failure == "verification-required"
        homeAppendFailure = tab.appendFailure
        homeFailedFilterSelections = tab.failedFilterSelections
    }
    private var boundSource: String? = null
    private val favoriteMutationMutex = Mutex()
    private val favoriteWrites = mutableMapOf<String, Pair<SourceFavoriteWriteLease, Captured>>()
    var unresolvedFavoriteOperations: Map<String, String> by mutableStateOf(emptyMap()); private set
    var localPublicationGeneration: Long by mutableLongStateOf(0L); private set
    var onShelfChange: ((BookIdentity, ShelfChange) -> Unit)? = null
    var onMirrorPublished: ((String, Set<BookIdentity.Remote>, MirrorPublication) -> Unit)? = null
    private var localPublicationAuthority: ProtectedSourceAuthority? = null
    var home: SourceHomePageV2? by mutableStateOf(null); private set
    var homeAppendFailure: Boolean by mutableStateOf(false); private set
    var homeAppending: Boolean by mutableStateOf(false); private set
    var homeActiveFilterSelections: Map<String, String>? by mutableStateOf(null); private set
    var homeFailedFilterSelections: Map<String, String>? by mutableStateOf(null); private set
    private fun clearHomeFilterStatus() {
        homeAppending = false
        homeAppendFailure = false
        homeActiveFilterSelections = null
        homeFailedFilterSelections = null
    }
    private var favoriteSnapshotBooks: List<SourceBookSummary> by mutableStateOf(emptyList())
    private var favoriteSnapshotMembershipComplete = false
    val favorites: List<SourceBookSummary>
        get() = if (hasCurrentFavoriteSnapshot()) favoriteSnapshotBooks else emptyList()
    /** Display enrichment only: never replaces favorite membership or its custody proof. */
    suspend fun adoptCover(summary: SourceBookSummary) {
        val active = sessions.active() ?: return
        if (summary.coverUrl.isNullOrBlank() || active.packageInfo.sourcePolicy == null ||
            active.packageInfo.manifest.sourceId.value != summary.identity.sourceId) return
        val client = sessions.clientFor(active) ?: return
        val owner = try {
            withContext(Dispatchers.IO) { normalizedAuthority(active) }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            return
        } catch (_: CredentialStorageException) {
            return
        }
        val capturedRetirement = retirement
        val coroutine = currentCoroutineContext()
        try {
            withContext(Dispatchers.IO) {
                normalizedStore.persistBookCoverUrl(summary, active.packageInfo.packageSha256,
                    client.credentialStorageRevision.orEmpty(), authority = owner) { replace ->
                    SourceGatewayFactory.withSourcePublication(context) {
                        withContext(Dispatchers.Main.immediate) {
                            SourceGatewayFactory.withSourceCredentialPublication(context) {
                                coroutine.ensureActive()
                                if (retirement != capturedRetirement || normalizedAuthority(active) != owner ||
                                    !sessions.performWithCurrentClient(active, client, replace))
                                    throw CancellationException("Cover owner retired")
                            }
                        }
                    }
                }
            }
        } catch (_: org.tsuyomi.core.files.StorageException) {
            // Cover enrichment remains usable when optional normalized storage is unavailable.
        }
        fun upgrade(item: SourceBookSummary): SourceBookSummary = if (item.identity == summary.identity)
            item.copy(coverUrl = summary.coverUrl, coverPurpose = summary.coverPurpose) else item
        fun upgradePage(page: SourceHomePageV2?): SourceHomePageV2? = page?.copy(sections = page.sections.map { section ->
            section.copy(items = section.items.map { item -> item.copy(summary = upgrade(item.summary)) })
        })
        if (retirement != capturedRetirement || sessions.clientFor(active) !== client) return
        val evidence = homeEvidence
        if (evidence != null && evidence.active == active && evidence.retirement == retirement && client.projections === evidence.client) {
            homeTabs.values.forEach { it.page = upgradePage(it.page) }
            home = upgradePage(home)
            homeNavigation = upgradePage(homeNavigation)
        }
        if (hasCurrentFavoriteSnapshot()) favoriteSnapshotBooks = favoriteSnapshotBooks.map(::upgrade)
    }
    private var favoriteSnapshotRevisions: Map<BookIdentity.Remote, FavoriteRevision> by mutableStateOf(emptyMap())
    private val markedFavoriteBooks by derivedStateOf {
        favoriteSnapshotRevisions.filterValues { it.marked }.keys
    }
    /** Host-compared listed-revision changes; never appended-chapter evidence. */
    val favoriteMetadataChanged: Set<BookIdentity.Remote>
        get() = if (hasCurrentFavoriteSnapshot()) markedFavoriteBooks else emptySet()
    var favoriteWritePermissions: SourceRemotePolicy? by mutableStateOf(null); private set
    private var historySnapshotItems: List<SourceHistoryItemV1> by mutableStateOf(emptyList())
    val history: List<SourceHistoryItemV1>
        get() = if (hasCurrentHistorySnapshot()) historySnapshotItems else emptyList()
    private class HistoryImportPublication(
        val captured: Captured,
        val authority: ProtectedSourceAuthority,
        val items: List<SourceHistoryItemV1>,
        val cookieAdmission: SnapshotCookieAdmission?,
        val result: HistoryImportResult,
    )
    private var historyImportPublication: HistoryImportPublication? by mutableStateOf(null)
    val historyImportResult: HistoryImportResult?
        get() {
            val published = historyImportPublication ?: return null
            val captured = published.captured
            return published.result.takeIf {
                !working && failure == null && captured.retirement == retirement &&
                    published.authority == historySnapshotAuthority && published.items === historySnapshotItems &&
                    published.cookieAdmission === historySnapshotCookieAdmission && hasCurrentHistorySnapshot() &&
                    sessions.active() == captured.active && sessions.clientFor(captured.active)?.projections === captured.client &&
                    canPublishSourceResult(published.authority.sourceId)
            }
        }
    var pendingHistoryAdoptConfirmation: SourceHistoryItemV1? by mutableStateOf(null); private set
    fun dismissPendingHistoryAdoptConfirmation() { pendingHistoryAdoptConfirmation = null }
    var accountName: String? by mutableStateOf(null); private set
    var accountState: String? by mutableStateOf(null); private set
    var authenticated: Boolean by mutableStateOf(false); private set
    var authorityGeneration: Long by mutableLongStateOf(0L); private set
    var working: Boolean by mutableStateOf(false); private set
    var failure: String? by mutableStateOf(null); private set
    var receipt: String? by mutableStateOf(null); private set
    private class HomeReadRetry(
        val append: Boolean, val selected: Map<String, String>,
        val continuation: SourceHomeContinuation?, val previousPage: SourceHomePageV2?,
        val selectedFilter: Pair<String, String>?,
        val renewalVerification: SourceReadVerification? = null,
    )
    private data class ListReadRetry<T>(
        val traversal: SourceListTraversal,
        val items: List<T>,
        val normalizedBytes: Int = 0,
        val verification: SourceReadVerification? = null,
        val favoriteRecoveryRecords: List<org.tsuyomi.shared.librarydomain.RemoteReconciliationRecord> = emptyList(),
        val membershipComplete: Boolean = true,
        val favoritesOptions: Pair<Long, Long>? = null,
    )
    private class ReadRecovery(val surface: String, val ownerId: String, val capability: SourceReadVerification,
        val homeRetry: HomeReadRetry?, val favoritesRetry: ListReadRetry<SourceFavoriteItemV1>?,
        val historyRetry: ListReadRetry<SourceHistoryItemV1>?)
    private var readRecovery by mutableStateOf<ReadRecovery?>(null)
    private var pendingHomeReadRetry: HomeReadRetry? = null
    private var pendingFavoritesRetry: ListReadRetry<SourceFavoriteItemV1>? = null
    private var pendingHistoryRetry: ListReadRetry<SourceHistoryItemV1>? = null
    private var readFailureOwner by mutableStateOf<Pair<String, String>?>(null)
    fun ownsReadFailure(surface: String, ownerId: String): Boolean = failure != null &&
        readFailureOwner?.let { it.first == surface && it.second == ownerId } == true
    private var activeFavoritesReadOwner by mutableStateOf<String?>(null)
    fun isReadingFavorites(ownerId: String): Boolean = activeFavoritesReadOwner == ownerId
    fun ownsFavoriteCookieRecovery(ownerId: String): Boolean = cookieMetadataRequirement?.let {
        it.ownerId == ownerId && it.operation == "favorites.read"
    } == true && cookieMetadataRequiredPackage != null
    var verificationNavigationBlocked by mutableStateOf(false); private set
    private class CookieMetadataRequirement(val active: ActiveSourceSession, val client: SourceExtensionClient,
        val operation: String?, val ownerId: String?, val favoriteRevisions: Pair<Long, Long>?)
    private var cookieMetadataRequirement by mutableStateOf<CookieMetadataRequirement?>(null)
    var cookieMetadataPromptVisible by mutableStateOf(false); private set
    var cookieMetadataProviderUnsupported by mutableStateOf(false); private set
    val cookieMetadataRequiredPackage: VerifiedHxpPackage?
        get() = cookieMetadataRequirement?.takeIf { sessions.active() == it.active &&
            sessions.clientFor(it.active)?.projections === it.client }?.active?.packageInfo
    fun cookieReadPreviewUrl(ownerId: String, cursor: String? = null, page: Int = 1): String? {
        val requirement = cookieMetadataRequirement ?: return null
        if (cookieMetadataRequiredPackage == null || requirement.ownerId != ownerId || !cookieMetadataProviderUnsupported) return null
        return requirement.operation?.let { requirement.client.browserReadPreviewUrl(it, cursor, page) }
    }
    fun cookieReadPreviewOwner(ownerId: String): () -> Boolean {
        val requirement = cookieMetadataRequirement
        return { cookieMetadataRequirement === requirement && cookieReadPreviewUrl(ownerId) != null }
    }
    suspend fun admitCookieReadPreview(ownerId: String, cursor: String?, page: Int): String? {
        val requirement = cookieMetadataRequirement ?: return null
        val url = cookieReadPreviewUrl(ownerId, cursor, page) ?: return null
        if (requirement.operation == "favorites.read") {
            val packageInfo = requirement.active.packageInfo
            val policy = withContext(Dispatchers.IO) { library.sourceRemotePolicy(packageInfo.manifest.sourceId.value) } ?: return null
            if (!policy.sourceEnabled || !policy.favoritesPullEnabled ||
                requirement.favoriteRevisions != (policy.sourceEnabledRevision to policy.favoritesPullRevision)) return null
        }
        return url.takeIf { cookieMetadataRequirement === requirement && cookieReadPreviewUrl(ownerId, cursor, page) == it }
    }

    /** The browser attests only that these positives belong to the exact ordinary saved credential record. */
    suspend fun cacheBrowserFavorites(ownerId: String, recordRevision: String, books: List<SourceBookSummary>,
        page: org.tsuyomi.source.extensionmanager.SourceBrowserReadPreview, routeCurrent: () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        val requirement = cookieMetadataRequirement?.takeIf { it.operation == "favorites.read" && it.ownerId == ownerId }
            ?: return@withContext false
        if (books.isEmpty()) return@withContext false
        val packageInfo = requirement.active.packageInfo
        val origin = packageInfo.sourcePolicy?.favorites?.read?.destination?.origin ?: return@withContext false
        val proof = favoriteDisplayAuthority(packageInfo) ?: return@withContext false
        val binding = SourceCredentialPartition(proof.sourceId, origin)
        if (packageInfo.publisherFingerprint == null) return@withContext false
        val accounts = VerifiedBrowserSessionStore(context)
        val savedAccount = try {
            SourceGatewayFactory.displayAccountId(context, packageInfo, origin)
        } catch (_: CredentialStorageException) { return@withContext false }
        if (!page.doesNotContradictAccount(savedAccount)) return@withContext false
        val availability = library.sourceAvailability(proof.sourceId)?.takeIf { it.available } ?: return@withContext false
        val (sourceRevision, pullRevision) = requirement.favoriteRevisions ?: return@withContext false
        val owner = proof.durableOwner
        val alignment = try {
            SourceGatewayFactory.mirrorAlignment(context, packageInfo)
        } catch (_: CredentialStorageException) { return@withContext false }
        suspend fun admit() {
            val currentDisplayAccount = try {
                SourceGatewayFactory.displayAccountId(context, packageInfo, origin)
            } catch (_: CredentialStorageException) {
                throw CancellationException("Favorites browser observation retired")
            }
            val currentAlignment = try {
                SourceGatewayFactory.mirrorAlignment(context, packageInfo)
            } catch (_: CredentialStorageException) {
                throw CancellationException("Favorites browser observation retired")
            }
            if (!withContext(Dispatchers.Main.immediate) { routeCurrent() && cookieMetadataRequirement === requirement &&
                        sessions.active() == requirement.active && sessions.clientFor(requirement.active)?.projections === requirement.client } ||
                favoriteDisplayAuthority(packageInfo) != proof || accounts.recordRevision(binding) != recordRevision ||
                currentDisplayAccount != savedAccount ||
                library.sourceAvailability(proof.sourceId) != availability ||
                currentAlignment != alignment)
                throw CancellationException("Favorites browser observation retired")
        }
        try { SourceGatewayFactory.withSourcePublication(context) {
            admit()
            val retained = library.displayedProtectedFavoritesSnapshot(proof, mirrorAlignment = alignment, admission = ::admit)
            val now = Instant.now()
            // Use a separate, non-native authority domain: these rows cannot be used as an account or COPY lease.
            val browserAuthority = proof.copy(credentialAuthorityHmac = browserFavoriteHmac(proof))
            val mirrored = books.map { summary ->
                RemoteMirrorBookSnapshot(mergeLibraryBook(library.book(summary.identity), summary, now), null)
            }
            val rewritten = books.mapTo(hashSetOf()) { it.identity }
            commitMirrorPublication(::admit, { onMirrorPublished?.invoke(proof.sourceId, rewritten, MirrorPublication.MERGE) }) { admission ->
                library.publishProtectedMirror(RemoteMirrorReplaceRequest(proof.sourceId, packageInfo.manifest.displayName,
                    mirrored, emptyList(), now, durableOwner = owner, membershipComplete = false), browserAuthority,
                    ProtectedSourceObservation(retained?.third?.normalizedJson.orEmpty(), now.toEpochMilli()),
                    expectedSourceEnabledRevision = sourceRevision, expectedFavoritesPullRevision = pullRevision,
                    displayAuthority = proof, browserObservation = true,
                    mirrorAlignment = alignment, admission = admission)
            }
            true
        } } catch (_: RemoteMirrorNeedsAlignmentException) { false }
        catch (_: CredentialStorageException) { false }
    }

    private fun browserFavoriteHmac(proof: ProtectedSourceAuthority): String =
        SourceSearchStore.digest("browser-favorite-display-v1\u0000${proof.credentialAuthorityHmac}")

    fun completeSavedFavoritePreview(ownerId: String) {
        if (!ownsFavoriteCookieRecovery(ownerId)) return
        cookieMetadataRequirement = null
        cookieMetadataPromptVisible = false
        cookieMetadataProviderUnsupported = false
        if (ownsReadFailure("favorites", ownerId)) {
            failure = null
            readFailureOwner = null
        }
    }

    suspend fun parseCookieReadPreview(ownerId: String, page: org.tsuyomi.core.webview.CapturedVerifiedPage,
        cursor: String?, pageNumber: Int):
        org.tsuyomi.source.extensionmanager.SourceBrowserReadPreview {
        val requirement = cookieMetadataRequirement ?: throw CancellationException("Cookie preview retired")
        if (admitCookieReadPreview(ownerId, cursor, pageNumber) != page.requestUrl || page.pageUrl != page.requestUrl)
            throw CancellationException("Cookie preview request changed")
        val captured = capture()
        val operation = requireNotNull(requirement.operation)
        captured.favoritesPullRequired = operation == "favorites.read"
        suspend fun admit() {
            captured.admit()
            if (cookieMetadataRequirement !== requirement || captured.active != requirement.active || captured.client !== requirement.client)
                throw CancellationException("Cookie preview retired")
            if (captured.favoritesPullRequired && requirement.favoriteRevisions !=
                (captured.sourceEnabledRevision to captured.favoritesPullRevision)) throw CancellationException("Favorites options changed")
        }
        admit()
        return withContext(Dispatchers.IO) { captured.client.browserReadPreview(captured.lease, operation, page.pageUrl, page.html, cursor, pageNumber) }
            .also { admit() }
    }
    fun dismissCookieMetadataPrompt() { cookieMetadataPromptVisible = false }
    fun showCookieMetadataPrompt() {
        if (cookieMetadataRequiredPackage != null) cookieMetadataPromptVisible = true
    }
    fun cookieMetadataProviderUnavailable() {
        cookieMetadataProviderUnsupported = true
        failure = "cookie-metadata-provider-unsupported"
        showCookieMetadataPrompt()
    }
    private fun requireCookieMetadataCompletion(surface: String? = null, ownerId: String? = null,
        favoriteRevisions: Pair<Long, Long>? = null) {
        val active = sessions.active() ?: return
        val client = sessions.clientFor(active)?.projections ?: return
        val operation = when (surface) {
            "account", "history" -> "$surface.read"
            "favorites" -> "favorites.read".takeIf { favoriteRevisions != null }
            else -> null
        }
        val existing = cookieMetadataRequirement
        if (operation != null || existing == null || existing.active != active || existing.client !== client) {
            cookieMetadataRequirement = CookieMetadataRequirement(active, client, operation, ownerId, favoriteRevisions)
        }
        cookieMetadataProviderUnsupported = !org.tsuyomi.core.webview.ControlledWebLoginSession.isCookieMetadataSupported()
        cookieMetadataPromptVisible = true
        failure = if (cookieMetadataProviderUnsupported) "cookie-metadata-provider-unsupported" else "cookie-metadata-required"
        receipt = null
        clearReadVerification()
        verificationNavigationBlocked = false
    }
    fun readVerification(surface: String, ownerId: String): SourceReadVerification? =
        readRecovery?.takeIf { it.surface == surface && it.ownerId == ownerId }?.capability
    fun renewalReadRetry(capability: SourceReadVerification, ownerId: String, routeCurrent: (() -> Boolean)? = null): (suspend () -> Unit)? {
        val recovery = readRecovery?.takeIf { it.ownerId == ownerId && it.capability === capability } ?: return null
        recovery.homeRetry?.let { retry ->
            val bound = HomeReadRetry(retry.append, retry.selected, retry.continuation,
                retry.previousPage, retry.selectedFilter, capability)
            return { retryVisibleCovers(); readHome(bound.append, bound.selected, bound.selectedFilter, ownerId, bound) }
        }
        recovery.favoritesRetry?.let { retry ->
            return { readFavorites(ownerId, retry.copy(verification = capability), routeCurrent) }
        }
        recovery.historyRetry?.let { retry ->
            return { readHistory(ownerId, retry.copy(verification = capability)) }
        }
        return null
    }
    fun clearReadVerification() {
        if (readRecovery != null && failure == "verification-required") verificationNavigationBlocked = true
        readRecovery = null
    }
    fun clearReadVerificationForOwner(ownerId: String) { if (readRecovery?.ownerId == ownerId) clearReadVerification() }
    private var favoriteSnapshotObservedAt: Instant? by mutableStateOf(null)
    val favoritesObservedAt: Instant?
        get() = if (hasCurrentFavoriteSnapshot()) favoriteSnapshotObservedAt else null
    private var historySnapshotObservedAt: Instant? by mutableStateOf(null)
    val historyObservedAt: Instant?
        get() = if (hasCurrentHistorySnapshot()) historySnapshotObservedAt else null
    val historySnapshotUnavailableReason: String?
        get() = if (hasCurrentHistorySnapshot()) null else "incomplete"
    val favoriteSnapshotUnavailableReason: String?
        get() = if (hasCurrentFavoriteSnapshot()) null else "incomplete"

    /** Single-target confirmation is display-only; it never replaces or authorizes a complete mirror. */
    private fun currentFavoriteTarget(packageInfo: VerifiedHxpPackage, identity: BookIdentity.Remote): FavoriteTargetObservation? {
        val target = favoriteTargetObservation ?: return null
        if (target.identity != identity || target.authority != statusAuthority || target.retirement != retirement ||
            target.displayGeneration != favoriteDisplayGeneration || !target.selectionCurrent() ||
            target.authority.packageSha256 != packageInfo.packageSha256 ||
            target.authority.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
            sessions.active() != target.active || sessions.clientFor(target.active)?.projections !== target.client ||
            !canPublishSourceResult(identity.sourceId)) return null
        return try { target.custody?.admit(); target } catch (_: CancellationException) { null }
        catch (_: SourceProjectionException) { null }
    }

    internal fun confirmedFavoriteChanged(packageInfo: VerifiedHxpPackage, identity: BookIdentity.Remote): Boolean? =
        currentFavoriteTarget(packageInfo, identity)?.changed

    internal fun clearRetiredFavoriteTarget() {
        if (favoriteTargetObservation?.selectionCurrent?.invoke() == false) favoriteTargetObservation = null
    }

    /** Durable display knowledge outranks older list projections; it is never write authorization. */
    internal fun favoritePresence(packageInfo: VerifiedHxpPackage, identity: BookIdentity.Remote): Boolean? {
        knownFavorite(packageInfo, identity)?.let { return it.present }
        currentFavoriteTarget(packageInfo, identity)?.let { return it.present }
        val active = sessions.active() ?: return null
        if (packageInfo.sourcePolicy?.favorites == null || identity.sourceId != packageInfo.manifest.sourceId.value ||
            active.packageInfo.packageSha256 != packageInfo.packageSha256 ||
            active.packageInfo.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
            favoriteSnapshotAuthority?.sourceId != identity.sourceId || favoritesObservedAt == null) return null
        val present = favoriteSnapshotBooks.any { it.identity == identity }
        return present.takeIf { it || favoriteSnapshotMembershipComplete }
    }

    /** A mounted snapshot keeps its identity when its own subsequent operation evolves native cookies. */
    private class SnapshotCookieAdmission(val displayAdmission: (() -> Unit)? = null, admission: () -> Unit) {
        var admission: () -> Unit by mutableStateOf(admission)
        // Only the exact retained COPY owner may probe this operation's native handoff.
        var copyOwnerAdmission: (() -> Unit)? = null
        operator fun invoke(forCopyOwner: Boolean = false) =
            (if (forCopyOwner) copyOwnerAdmission ?: admission else admission)()
        fun admitDisplay() = (displayAdmission ?: admission)()
    }

    /** A generic mirror operation retains the exact mounted selection; only COPY needs native custody. */
    internal fun favoriteSnapshotOwner(displayOnly: Boolean = false): () -> Boolean {
        val authority = favoriteSnapshotAuthority
        val admission = favoriteSnapshotCookieAdmission
        val books = favoriteSnapshotBooks
        return {
            authority != null && admission != null && favoriteSnapshotAuthority == authority && favoriteSnapshotCookieAdmission === admission &&
                favoriteSnapshotBooks === books && admitsSnapshot {
                    admission.admitDisplay()
                    if (!displayOnly) admission(forCopyOwner = true)
                }
        }
    }

    /** The saved actor's shelf is independent of the process-local native COPY lineage. */
    private fun hasCurrentFavoriteSnapshot(): Boolean = sessions.active() != null &&
        favoriteSnapshotCookieAdmission?.let { admitsSnapshot { it.admitDisplay() } } == true
    val favoritesKnownEmpty: Boolean get() = favoriteSnapshotMembershipComplete && favoritesObservedAt != null && favorites.isEmpty()
    val favoritesCompleteForDisplay: Boolean get() = favoriteSnapshotMembershipComplete && hasCurrentFavoriteSnapshot()
    private fun hasCurrentHistorySnapshot(): Boolean = sessions.active() != null && hasCurrentSnapshot(historySnapshotCookieAdmission)
    private fun hasCurrentSnapshot(admission: SnapshotCookieAdmission?): Boolean = admitsSnapshot { admission?.invoke() }

    private inline fun admitsSnapshot(admit: () -> Unit): Boolean = try {
        admit()
        true
    } catch (_: CancellationException) { false }
    catch (_: SourceProjectionException) { false }
    catch (_: CredentialStorageException) { false }

    /** Opening a mirrored book's Detail clears its mark in the mounted complete mirror only. */
    suspend fun acknowledgeFavoriteMetadata(book: BookIdentity.Remote) {
        val authority = favoriteSnapshotAuthority ?: return
        val admission = favoriteSnapshotCookieAdmission ?: return
        val current = favoriteSnapshotRevisions[book]?.takeIf { it.marked && hasCurrentFavoriteSnapshot() } ?: return
        val next = favoriteSnapshotRevisions + (book to current.copy(marked = false))
        val written = try {
            library.replaceProtectedFavoritesObservation(authority, encodeFavoriteRevisions(next)) { admission.admitDisplay() }
        } catch (_: SourceProjectionException) { false }
        if (written && favoriteSnapshotAuthority == authority) favoriteSnapshotRevisions = next
    }


    /** Display projection from captured policy/session/account authority; never authorizes a write. */
    fun favoriteWriteUnavailableReason(packageInfo: VerifiedHxpPackage, present: Boolean): String? {
        if (!SourceGatewayFactory.canUseOwner(context, packageInfo)) return "source-reverification-required"
        val readinessGeneration = authorityGeneration
        val account = statusAuthority
        val session = sessions.clientForDisplayOnly(packageInfo, account?.ownerGeneration?.minus(epoch))
        val reason = when {
            favoriteWritePermissions?.sourceEnabled == false -> "source-disabled"
            cookieMetadataRequiredPackage?.packageSha256 == packageInfo.packageSha256 ->
                if (cookieMetadataProviderUnsupported) "cookie-metadata-provider-unsupported" else "cookie-metadata-required"
            packageInfo.publisherIdentity !is HxpPublisherIdentity.Signed -> "favorite-signed-package-required"
            (if (present) packageInfo.sourcePolicy?.favorites?.add else packageInfo.sourcePolicy?.favorites?.remove) == null ->
                if (present) "favorite-add-policy-unverified" else "favorite-remove-policy-unverified"
            (if (present) "remote-library:write:add" else "remote-library:write:remove") !in packageInfo.effectiveCapabilities -> "favorite-grant-unavailable"
            session == null || session.credentialAuthority == null || session.credentialStorageRevision == null -> "favorite-owner-retired"
            session.credentialAuthority == "anonymous" -> "login-required"
            !authenticated || account == null || account.packageSha256 != packageInfo.packageSha256 -> when {
                failure == "session-expired" -> "session-expired"
                failure == "login-required" && readFailureOwner?.first == "favorites" -> "login-required"
                accountState == "anonymous" -> "login-required"
                else -> "account-unconfirmed"
            }
            account.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
                account.credentialAuthorityHmac != session.credentialAuthority ||
                account.credentialRevision != session.credentialStorageRevision -> "favorite-owner-retired"
            packageInfo.sourcePolicy?.favorites?.writeIdentity == null && account.accountId == null -> "favorite-account-identity-missing"
            packageInfo.sourcePolicy?.favorites?.writeIdentity != null -> {
                val client = session.projections
                if (client == null) "favorite-owner-retired" else client.favoriteCookieCustodyUnavailableReason?.wireValue
            }
            else -> null
        }
        return if (readinessGeneration == authorityGeneration) reason else "favorite-owner-retired"
    }

    /** Durable + active-failure Modern batch-remove readiness check usable before foreground Browse open. */
    internal suspend fun canBatchRemoveFromWebsite(packageInfo: VerifiedHxpPackage): Boolean {
        if (packageInfo.publisherIdentity !is HxpPublisherIdentity.Signed) return false
        if (packageInfo.sourcePolicy?.favorites?.remove == null) return false
        if ("remote-library:write:remove" !in packageInfo.effectiveCapabilities) return false
        val grant = packageInfo.effectiveGrantFingerprint ?: return false
        val blockedByCookieMetadata = withContext(Dispatchers.Main.immediate) {
            cookieMetadataRequiredPackage?.packageSha256 == packageInfo.packageSha256
        }
        if (blockedByCookieMetadata) return false

        val sourceId = packageInfo.manifest.sourceId.value
        val durableCheck = withContext(Dispatchers.IO) {
            if (!SourceGatewayFactory.canUseOwner(context, packageInfo)) return@withContext null
            val policy = library.sourceRemotePolicy(sourceId) ?: return@withContext null
            if (!policy.sourceEnabled ||
                policy.trustedPublisherFingerprint != packageInfo.publisherFingerprint ||
                policy.capabilitySetFingerprint != grant
            ) return@withContext null
            val availability = library.sourceAvailability(sourceId) ?: return@withContext null
            if (!availability.available || availability.verifiedVersion != packageInfo.manifest.version.original) {
                return@withContext null
            }
            val hmac = try {
                SourceGatewayFactory.searchCredentialAuthority(context, packageInfo)
            } catch (_: CredentialStorageException) { return@withContext null }
            if (hmac == "anonymous") return@withContext null
            val revision = try {
                revisions(packageInfo)
            } catch (_: CredentialStorageException) { return@withContext null }
            val writeIdentity = packageInfo.sourcePolicy?.favorites?.writeIdentity
            if (writeIdentity != null) {
                try {
                    SourceGatewayFactory.create(
                        context = context,
                        packageInfo = packageInfo,
                        transport = HostSourceTransport {
                            throw HostNetworkException(HostNetworkError.CANCELLED)
                        },
                        directActionTokens = DirectActionTokenRegistry(),
                        persistRawResponses = false,
                    ).use { gateway ->
                        gateway.requireCookieMetadata(SourceGatewayFactory.networkGrant(packageInfo))
                    }
                } catch (_: HostCookieMetadataRequiredException) {
                    return@withContext null
                } catch (_: CredentialStorageException) {
                    return@withContext null
                }
                Triple(hmac, revision, null as String?)
            } else {
                val accountId = packageInfo.manifest.capabilities.cookies.origins.firstNotNullOfOrNull { origin ->
                    try {
                        SourceGatewayFactory.displayAccountId(context, packageInfo, origin)
                    } catch (_: CredentialStorageException) {
                        null
                    }
                } ?: return@withContext null
                Triple(hmac, revision, accountId)
            }
        } ?: return false

        val (hmac, revision, durableAccountId) = durableCheck
        return withContext(Dispatchers.Main.immediate) {
            val activeSession = sessions.active()?.takeIf {
                it.packageInfo.packageSha256 == packageInfo.packageSha256 &&
                    it.packageInfo.effectiveGrantFingerprint == grant &&
                    it.packageInfo.manifest.sourceId.value == sourceId
            }
            if (activeSession != null) {
                val activeClient = sessions.clientFor(activeSession)?.projections
                if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) {
                    if (activeClient != null && activeClient.favoriteCookieCustodyUnavailableReason != null) {
                        return@withContext false
                    }
                    if (activeClient == null &&
                        Phase2SourceGateway.nativeTransport(context, packageInfo) !is HostNativeSingleHandoffTransport
                    ) return@withContext false
                }
                if (favoriteWritePermissions?.sourceEnabled == false) return@withContext false
                val currentVisible = visibleAuthority
                if (currentVisible != null &&
                    currentVisible.packageSha256 == packageInfo.packageSha256 &&
                    currentVisible.credentialAuthorityHmac == hmac &&
                    currentVisible.credentialRevision == revision
                ) {
                    if (failure == "session-expired") return@withContext false
                    if (!authenticated && accountState == "anonymous") return@withContext false
                    val account = statusAuthority
                    if (account != null) {
                        if (!authenticated || account.packageSha256 != packageInfo.packageSha256) return@withContext false
                        if (packageInfo.sourcePolicy?.favorites?.writeIdentity == null && account.accountId == null) {
                            return@withContext false
                        }
                    }
                }
            } else if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null) {
                if (Phase2SourceGateway.nativeTransport(context, packageInfo) !is HostNativeSingleHandoffTransport) {
                    return@withContext false
                }
            } else if (durableAccountId == null) {
                return@withContext false
            }
            true
        }
    }


    /** Preference retirement never revokes website authority or an accepted write's settlement. */
    suspend fun sourceOptionsChanged(sourceId: String, sourceEnabledChanged: Boolean, favoritesPullChanged: Boolean) {
        val policy = withContext(Dispatchers.IO) { library.sourceRemotePolicy(sourceId) }
        if (sessions.active()?.packageInfo?.manifest?.sourceId?.value == sourceId) {
            if (sourceEnabledChanged || favoritesPullChanged) {
                favoriteDisplayGeneration++
                favoriteTargetObservation = null
                val recovery = cookieMetadataRequirement
                if (recovery?.operation != null &&
                    (sourceEnabledChanged || favoritesPullChanged && recovery.operation == "favorites.read")) {
                    cookieMetadataRequirement = null
                    cookieMetadataPromptVisible = false
                    cookieMetadataProviderUnsupported = false
                }
            }
            favoriteWritePermissions = policy
            if (favoritesPullChanged && readRecovery?.surface == "favorites") clearReadVerification()
            if (sourceEnabledChanged) {
                historyImportPublication = null
                pendingHistoryAdoptConfirmation = null
                home = null
                homeNavigation = null
                homePrimary = null
                homePendingSelections = null
                homeRead = null
                clearHomeFilterStatus()
                clearHomeCache()
                homeEvidence = null
                clearReadVerification()
            }
        }
        if (operationSourceId == sourceId && !operationIsMutation &&
            (sourceEnabledChanged || favoritesPullChanged && operationIsPull)) {
            operationJob?.cancel(SourceOptionRetired(if (sourceEnabledChanged) "source-disabled" else "favorites-pull-disabled"))
        }
        if (sourceEnabledChanged) {
            folderCoalescer.cancelOwner(sourceId)
        }
    }
    /** Native intent captured synchronously by the visible user control, before permission/IO suspension. */
    fun captureFavoriteAction(packageInfo: VerifiedHxpPackage, book: SourceBookSummary, present: Boolean,
        options: SourceRemotePolicy, capturedCookieCustody: ProtectedSourceCookieCustody? = null): SourceFavoriteWriteLease? {
        if (options.sourceId != book.identity.sourceId || !options.sourceEnabled) return null
        if (book.identity.sourceId != packageInfo.manifest.sourceId.value) return null
        val client = sessions.active()?.takeIf { it.packageInfo.packageSha256 == packageInfo.packageSha256 &&
            it.packageInfo.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint }
            ?.let { sessions.clientFor(it)?.projections } ?: return null
        val cookieCustody = try { capturedCookieCustody ?: client.captureFavoriteCookieCustody() }
        catch (_: HostCookieMetadataRequiredException) { requireCookieMetadataCompletion(); return null }
        catch (_: SourceProjectionException) { return null }
        catch (_: CancellationException) { return null }
        if (favoriteWriteUnavailableReason(packageInfo, present) != null || !canPublishFavoriteResult(book.identity)) return null
        val authority = statusAuthority ?: return null
        val revision = synchronized(credentialRevisions) { credentialRevisions[book.identity.sourceId] }
            ?.takeIf { it.first == authority.credentialRevision }?.second ?: return null
        if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null && cookieCustody == null) return null
        return SourceFavoriteWriteLease(book.identity.sourceId, book.identity.remoteBookId, authority.accountId, present,
            packageInfo.packageSha256, packageInfo.manifest.version.original, authority.effectiveGrantFingerprint,
            revision, authority.ownerGeneration, authority.credentialAuthorityHmac, nativeCookieCustody = cookieCustody).also {
            synchronized(favoriteActionRevisions) {
                favoriteActionRevisions[it] = FavoriteIntentRevision(options.sourceEnabledRevision, authorityGeneration)
            }
        }
    }

    /** Capture at the gesture, never after suspending for the account prerequisite or navigation. */
    fun prepareFavoriteAction(packageInfo: VerifiedHxpPackage, book: SourceBookSummary, present: Boolean,
        options: SourceRemotePolicy): (suspend () -> SourceFavoriteWriteLease?)? {
        if (options.sourceId != book.identity.sourceId || !options.sourceEnabled) return null
        val readiness = favoriteWriteUnavailableReason(packageInfo, present)
        if (readiness != null && readiness != "account-unconfirmed") return null
        val generation = authorityGeneration
        val expectedAccount = statusAuthority
        val capturedRetirement = retirement
        val active = sessions.active() ?: return null
        val session = sessions.clientFor(active) ?: return null
        val grant = packageInfo.effectiveGrantFingerprint ?: return null
        val authority = session.credentialAuthority ?: return null
        val revision = session.credentialStorageRevision ?: return null
        if (active.packageInfo.packageSha256 != packageInfo.packageSha256 || active.packageInfo.effectiveGrantFingerprint != grant ||
            book.identity.sourceId != packageInfo.manifest.sourceId.value || authority == "anonymous" ||
            active.packageInfo.manifest.sourceId != packageInfo.manifest.sourceId) return null
        val currentAuthority = try {
            SourceGatewayFactory.searchCredentialAuthority(context, packageInfo) to revisions(packageInfo)
        } catch (_: CredentialStorageException) { return null }
        if (authority != currentAuthority.first || revision != currentAuthority.second) return null
        val client = session.projections ?: return null
        val cookieCustody = try { client.captureFavoriteCookieCustody() }
        catch (_: HostCookieMetadataRequiredException) { requireCookieMetadataCompletion(); return null }
        catch (_: SourceProjectionException) { return null }
        catch (_: CancellationException) { return null }
        if (packageInfo.sourcePolicy?.favorites?.writeIdentity != null && cookieCustody == null) return null
        val consumed = java.util.concurrent.atomic.AtomicBoolean()
        return prepare@ {
            if (!consumed.compareAndSet(false, true) || capturedRetirement != retirement || generation != authorityGeneration ||
                sessions.clientFor(active) !== session) return@prepare null
            var lease: SourceFavoriteWriteLease? = null
            action {
                if (!isOnlineCheck()) {
                    failure = "network:OFFLINE"
                    return@action
                }
                val captured = capture()
                if (captured.sourceEnabledRevision != options.sourceEnabledRevision) throw SourceOptionRetired("source-disabled")
                if (captured.active != active || captured.retirement != capturedRetirement || captured.client !== client ||
                    captured.hmac != authority || captured.revisions != revision)
                    throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                cookieCustody?.admit()
                freshAccount(captured, cookieCustody = cookieCustody)
                loadFavoriteWritePermissions(captured)
                if (expectedAccount != null && captured.authenticatedAuthority != expectedAccount)
                    throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                if (captured.revisions != revision) {
                    // freshAccount may promote this exact private session to its proven stable UID.
                    // Keep that rebind distinct from a retired/replaced actor, including a cookie ABA.
                    captured.admit()
                    synchronized(credentialRevisions) {
                        val previous = credentialRevisions[options.sourceId]
                        if (previous?.first == revision) credentialRevisions[options.sourceId] = captured.revisions to (previous.second + 1L)
                    }
                }
                cookieCustody?.admit()
                lease = captureFavoriteAction(packageInfo, book, present, options, cookieCustody) ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
            }
            lease
        }
    }

    private fun matchesFavoriteAction(captured: Captured, lease: SourceFavoriteWriteLease): Boolean =
        lease.sourceId == captured.lease.sourceId && lease.packageSha256 == captured.lease.packageSha256 &&
            lease.effectiveGrantFingerprint == captured.lease.effectiveGrantFingerprint && lease.ownerGeneration == captured.lease.ownerGeneration &&
            lease.credentialRevision == captured.lease.credentialRevision && lease.matchesCredentialAuthority(captured.hmac) &&
            captured.authenticatedAuthority != null && lease.accountId == captured.authenticatedAuthority?.accountId &&
            (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity == null || lease.nativeCookieCustody != null)

    fun canPublishFavoriteResult(book: BookIdentity.Remote): Boolean = canPublishSourceResult(book.sourceId)

    fun canPublishSourceResult(sourceId: String): Boolean {
        val active = sessions.active() ?: return false
        if (active.packageInfo.manifest.sourceId.value != sourceId) return false
        val session = sessions.clientFor(active) ?: return false
        val authority = statusAuthority ?: return false
        val currentAuthority = try {
            SourceGatewayFactory.searchCredentialAuthority(context, active.packageInfo) to revisions(active.packageInfo)
        } catch (_: CredentialStorageException) { return false }
        return authority.packageSha256 == active.packageInfo.packageSha256 && authority.ownerGeneration == epoch + active.ownerGeneration &&
            session.credentialAuthority == authority.credentialAuthorityHmac && session.credentialStorageRevision == authority.credentialRevision &&
            session.credentialAuthority == currentAuthority.first &&
            session.credentialStorageRevision == currentAuthority.second
    }

    fun canNotifyLocalPublication(sourceId: String): Boolean =
        canPublishSourceResult(sourceId) && localPublicationAuthority == statusAuthority

    private fun markLocalPublication(captured: Captured) {
        val session = sessions.clientFor(captured.active) ?: throw CancellationException("Publication owner retired")
        if (!sessions.performWithCurrentClient(captured.active, session) {
                if (captured.retirement != retirement || captured.authenticatedAuthority != statusAuthority)
                    throw CancellationException("Publication authority retired")
                localPublicationAuthority = captured.authenticatedAuthority
                localPublicationGeneration++
            }) throw CancellationException("Publication owner retired")
    }

    suspend fun admitFavoriteWrite(packageInfo: VerifiedHxpPackage, lease: SourceFavoriteWriteLease) {
        val registered = synchronized(favoriteWrites) { favoriteWrites[lease.requestId] }
            ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val captured = registered.second
        captured.admit()
        if (registered.first !== lease || captured.active.packageInfo.packageSha256 != packageInfo.packageSha256 ||
            packageInfo.publisherIdentity !is HxpPublisherIdentity.Signed || lease.packageSha256 != captured.lease.packageSha256 ||
            lease.effectiveGrantFingerprint != captured.lease.effectiveGrantFingerprint || lease.ownerGeneration != captured.lease.ownerGeneration ||
            lease.credentialRevision != captured.lease.credentialRevision || !lease.matchesCredentialAuthority(captured.hmac) ||
            lease.accountId != captured.authenticatedAuthority?.accountId || captured.authenticatedAuthority == null ||
            statusAuthority != captured.authenticatedAuthority ||
            (packageInfo.sourcePolicy?.favorites?.writeIdentity == null && lease.accountId == null) ||
            (packageInfo.sourcePolicy?.favorites?.writeIdentity != null && lease.nativeCookieCustody == null) ||
            (if (lease.desiredPresent) packageInfo.sourcePolicy?.favorites?.add else packageInfo.sourcePolicy?.favorites?.remove) == null ||
            "remote-library:write:${if (lease.desiredPresent) "add" else "remove"}" !in packageInfo.effectiveCapabilities
        ) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        lease.nativeCookieCustody?.admit()
        val policy = withContext(Dispatchers.IO) { library.sourceRemotePolicy(lease.sourceId) }
        captured.admit()
        lease.nativeCookieCustody?.admit()
        // Losing the foreground intent vetoes acceptance, never the mandatory settlement of an accepted write.
        if (!captured.mutationAccepted && captured.favoriteIntentCurrent?.let { withContext(Dispatchers.Main.immediate) { it() } } == false)
            throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        if (policy == null || policy.trustedPublisherFingerprint != packageInfo.publisherFingerprint ||
            policy.capabilitySetFingerprint != lease.effectiveGrantFingerprint)
            throw SourceProjectionException(SourceFailureCodeV1.ACCESS_DENIED)
    }



    suspend fun setFavorite(
        book: SourceBookSummary,
        present: Boolean,
        directUserLease: SourceFavoriteWriteLease,
        pinLocalBook: Boolean = false,
        selectionCurrent: () -> Boolean,
    ): RemoteMutationUiResult = executeSetFavorite(
        book = book,
        present = present,
        directUserLease = directUserLease,
        selectionCurrent = selectionCurrent,
        pinLocalBook = pinLocalBook,
    )

    suspend fun setFavorite(
        book: SourceBookSummary,
        present: Boolean,
        directUserLease: SourceFavoriteWriteLease,
        selectionCurrent: (() -> Boolean)? = null,
        pinLocalBook: Boolean = false,
    ): RemoteMutationUiResult = executeSetFavorite(
        book = book,
        present = present,
        directUserLease = directUserLease,
        selectionCurrent = selectionCurrent,
        pinLocalBook = pinLocalBook,
    )

    private suspend fun executeSetFavorite(
        book: SourceBookSummary,
        present: Boolean,
        directUserLease: SourceFavoriteWriteLease,
        selectionCurrent: (() -> Boolean)?,
        pinLocalBook: Boolean,
    ): RemoteMutationUiResult {
        val lease = directUserLease
        if (lease.sourceId != book.identity.sourceId || lease.bookId != book.identity.remoteBookId || lease.desiredPresent != present)
            return RemoteMutationUiResult.Failure("favorite-owner-retired")
        return favoriteMutationMutex.withLock {
        var confirmedChanged: Boolean? = null
        var localPinFailed = false
        var outcome: RemoteMutationUiResult = RemoteMutationUiResult.Cancelled
        val intent = synchronized(favoriteActionRevisions) { favoriteActionRevisions.remove(lease) }
            ?: return@withLock RemoteMutationUiResult.Failure("favorite-owner-retired")
        action(mutation = true) {
            val requestJob = currentCoroutineContext()[kotlinx.coroutines.Job]
            if (selectionCurrent?.invoke() == false) return@action
            if (!isOnlineCheck()) {
                failure = "network:OFFLINE"
                return@action
            }
            val captured = capture()
            captured.favoriteIntentCurrent = {
                requestJob?.isActive != false && intent.authority == authorityGeneration && selectionCurrent?.invoke() != false
            }
            val displayGeneration = favoriteDisplayGeneration
            val operation = operationSerial
            if (intent.source != captured.sourceEnabledRevision)
                throw SourceOptionRetired("source-disabled")
            if (intent.authority != authorityGeneration || captured.lease.sourceId != book.identity.sourceId)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null && lease.nativeCookieCustody == null)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            lease.nativeCookieCustody?.admit()
            val observation = freshAccount(captured, cookieCustody = lease.nativeCookieCustody)
            lease.nativeCookieCustody?.admit()
            if (intent.authority != authorityGeneration || !matchesFavoriteAction(captured, lease))
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            loadFavoriteWritePermissions(captured)
            favoriteWriteUnavailableReason(captured.active.packageInfo, present)?.let {
                throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
            }
            // Recovery is an explicit pull-gated action. It cannot be folded into this write.
            val existing = library.bookReconciliation(book.identity.sourceId, book.identity.remoteBookId, durableOwner(captured))
            captured.admit()
            if (existing?.state in setOf(RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED)) {
                outcome = RemoteMutationUiResult.Unresolved
                return@action
            }
            if (observation.accountId != lease.accountId) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            synchronized(favoriteWrites) { favoriteWrites[lease.requestId] = lease to captured }
            var recordId: String? = null
            var accepted = false
            var settled = false
            suspend fun settle(result: SourceFavoriteWriteResult?) = withContext(NonCancellable + Dispatchers.IO) {
                if (settled) return@withContext
                val id = recordId ?: return@withContext
                require(result == null || result.lease === lease)
                var confirmed = false
                if (result is SourceFavoriteWriteResult.Confirmed) {
                    confirmed = try {
                        SourceGatewayFactory.withSourcePublication(context) {
                            library.confirmNativeFavoriteMutation(
                                id,
                                book.identity,
                                if (present) "ADD" else "REMOVE",
                                accepted,
                                Instant.now(),
                                displayAuthority = requireNotNull(captured.authenticatedAuthority),
                                mirrorAlignment = captured.mirrorAlignment,
                            ) {
                                admitFavoriteWrite(captured.active.packageInfo, lease)
                                admitProtectedOwner(captured, requireNotNull(captured.authenticatedAuthority))
                                result.admit()
                            }
                        }
                    } catch (_: CancellationException) { false }
                    catch (_: SourceProjectionException) { false }
                }
                if (confirmed) {
                    outcome = RemoteMutationUiResult.Confirmed
                    // An independent verification is final even if a local import or storage fault blocks pinning.
                    settled = true
                    val verified = result as SourceFavoriteWriteResult.Confirmed
                    confirmedChanged = verified.changed
                    withContext(Dispatchers.Main.immediate) {
                        onMirrorPublished?.invoke(book.identity.sourceId, setOf(book.identity), MirrorPublication.MERGE)
                    }
                    if (present && pinLocalBook) {
                        try {
                            SourceGatewayFactory.withSourcePublication(context) {
                                library.pinRemoteBook(book.identity, Instant.now()) {
                                    admitFavoriteWrite(captured.active.packageInfo, lease)
                                    admitProtectedOwner(captured, requireNotNull(captured.authenticatedAuthority))
                                    verified.admit()
                                }
                            }
                            withContext(Dispatchers.Main.immediate) { onShelfChange?.invoke(book.identity, ShelfChange.Membership) }
                        } catch (_: android.database.sqlite.SQLiteException) {
                            localPinFailed = true
                        } catch (_: IllegalStateException) {
                            currentCoroutineContext().ensureActive()
                            localPinFailed = true
                        } catch (_: SourceProjectionException) {
                            localPinFailed = true
                        }
                    }
                    // Consume the operation proof while registered/live; retain only independently current display custody.
                    val displayOwner = selectionCurrent
                    withContext(Dispatchers.Main.immediate) {
                        try {
                            admitFavoriteWrite(captured.active.packageInfo, lease)
                            verified.admit()
                            favoriteKnowledgeGeneration++
                            knownFavorites = knownFavorites + (book.identity to KnownFavorite(durableOwner(captured), verified.observedPresent))
                        } catch (_: CancellationException) { /* The durable result remains available on a later local restore. */ }
                        catch (_: SourceProjectionException) { /* No publication under retired live authority. */ }
                        if (displayGeneration == favoriteDisplayGeneration && displayOwner != null && displayOwner()) {
                            try {
                                admitFavoriteWrite(captured.active.packageInfo, lease)
                                verified.admit()
                                if (displayGeneration == favoriteDisplayGeneration && displayOwner() && operation > favoriteSnapshotOperation) {
                                    favoriteTargetObservation = FavoriteTargetObservation(book.identity, verified.observedPresent,
                                        verified.changed, requireNotNull(captured.authenticatedAuthority), captured.active,
                                        captured.client, captured.retirement, displayGeneration, operation, lease.nativeCookieCustody, displayOwner)
                                }
                            } catch (_: CancellationException) { /* Durable confirmation remains valid; display owner retired. */ }
                            catch (_: SourceProjectionException) { /* Do not publish retired display authority. */ }
                        }
                    }
                }
                else if (accepted || result is SourceFavoriteWriteResult.Unresolved || (result is SourceFavoriteWriteResult.Confirmed && result.changed)) {
                    if (!accepted) check(library.transitionRemoteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.now()))
                    accepted = true
                    check(library.transitionRemoteMutation(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.now(),
                        (result as? SourceFavoriteWriteResult.Unresolved)?.reason?.wireValue ?: "captured-owner-retired"))
                    outcome = RemoteMutationUiResult.Unresolved
                } else {
                    check(library.transitionRemoteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.CANCELLED, Instant.now()))
                }
                settled = true
                if (!confirmed) withContext(Dispatchers.Main.immediate) { onShelfChange?.invoke(book.identity, ShelfChange.Metadata) }
            }
            try {
                admitFavoriteWrite(captured.active.packageInfo, lease)
                withContext(NonCancellable + Dispatchers.IO) {
                    captured.admit()
                    recordId = library.beginRemoteMutation(RemoteMutationRequest(mergeLibraryBook(library.book(book.identity), book, Instant.now()),
                        operation = if (present) "ADD" else "REMOVE", packageDigest = lease.packageSha256,
                        packageVersion = lease.packageVersion, capabilitySetFingerprint = lease.effectiveGrantFingerprint,
                        registryGeneration = lease.ownerGeneration, startedAt = Instant.now(), pinLocalBook = false,
                        credentialAuthority = favoriteRecordAuthority(captured, lease.nativeCookieCustody?.authority), credentialStorageRevision = captured.revisions, accountId = lease.accountId,
                        writeIdentityMode = captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity?.mode ?: "stable-site-account",
                        capturedOwnerGeneration = lease.ownerGeneration, durableOwner = durableOwner(captured)))
                    // Native intent creation also merges canonical book metadata before transport.
                    withContext(Dispatchers.Main.immediate) { onShelfChange?.invoke(book.identity, ShelfChange.Metadata) }
                }
                val token = lease.directActionToken(onAccept = {
                    withContext(NonCancellable + Dispatchers.IO) {
                        val recorded = try {
                            SourceGatewayFactory.withSourcePublication(context) {
                                library.transitionNativeFavoriteMutation(requireNotNull(recordId), RemoteReconciliationState.PENDING_USER_ACTION,
                                    RemoteReconciliationState.IN_FLIGHT, Instant.now(),
                                    expectedSourceEnabledRevision = captured.sourceEnabledRevision) { admitFavoriteWrite(captured.active.packageInfo, lease) }
                            }
                        } catch (_: SourceOptionRetired) { false }
                        if (recorded) {
                            accepted = true
                            captured.mutationAccepted = true
                        }
                        recorded
                    }
                }, onSettle = ::settle)
                withContext(Dispatchers.IO) { captured.client.setFavorite(book.identity, present, token) }
                // The mandatory target verify already settled above. A complete pull is a separate explicit action.
                if (operation == operationSerial && selectionCurrent?.invoke() != false) {
                    receipt = if (outcome == RemoteMutationUiResult.Confirmed) context.getString(if (confirmedChanged == false) {
                        if (present) R.string.modern_source_favorite_already_added else R.string.modern_source_favorite_already_removed
                    } else if (present) R.string.modern_source_favorite_added else R.string.modern_source_favorite_removed)
                    else context.getString(R.string.modern_source_favorite_unresolved)
                }
            } finally {
                settle(null)
                synchronized(favoriteWrites) { favoriteWrites.remove(lease.requestId) }
                withContext(NonCancellable) {
                    if (canPublishFavoriteResult(book.identity)) {
                        reloadUnresolvedFavorites(captured)
                        if (recordId != null) markLocalPublication(captured)
                    }
                }
            }
        }
        if (localPinFailed) RemoteMutationUiResult.Failure("remote-confirmed-local-pin-failed")
        else if (failure != null && outcome != RemoteMutationUiResult.Unresolved && outcome != RemoteMutationUiResult.Confirmed)
            RemoteMutationUiResult.Failure(requireNotNull(failure)) else outcome
    }
    }

    suspend fun removeFavoriteForBatch(
        packageInfo: VerifiedHxpPackage,
        book: SourceBookSummary,
        options: SourceRemotePolicy,
        expectedSessionRevision: String,
    ): BatchRemoteRemoveStep {
        val currentRevision = withContext(Dispatchers.IO) {
            try {
                revisions(packageInfo)
            } catch (_: CredentialStorageException) {
                null
            }
        }
        if (currentRevision != expectedSessionRevision) {
            return BatchRemoteRemoveStep.NotAttempted("检测到外部会话变化，已停止剩余网站取消收藏。")
        }
        val needsHydration = withContext(Dispatchers.Main.immediate) {
            statusAuthority?.packageSha256 != packageInfo.packageSha256 || !authenticated
        }
        if (needsHydration) {
            checkAccount()
        }
        val activeSession = withContext(Dispatchers.Main.immediate) {
            sessions.active()?.takeIf {
                it.packageInfo.packageSha256 == packageInfo.packageSha256 &&
                    it.packageInfo.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint &&
                    it.packageInfo.manifest.sourceId.value == packageInfo.manifest.sourceId.value
            }
        } ?: return BatchRemoteRemoveStep.NotAttempted("当前来源或账号无法执行取消收藏。")
        val (preHandoverGeneration, preDurableOwner) = withContext(Dispatchers.IO) {
            try {
                SourceGatewayFactory.ownerGeneration(context, packageInfo) to
                    SourceGatewayFactory.durableOwner(context, packageInfo)
            } catch (_: CredentialStorageException) {
                null to null
            }
        }
        if (preHandoverGeneration == null || preDurableOwner == null) {
            return BatchRemoteRemoveStep.NotAttempted("当前来源或账号无法执行取消收藏。")
        }
        val lease = withContext(Dispatchers.Main.immediate) {
            captureFavoriteAction(packageInfo, book, present = false, options)
        } ?: return BatchRemoteRemoveStep.NotAttempted("当前来源或账号无法执行取消收藏。")
        val result = withContext(Dispatchers.Main.immediate) {
            setFavorite(book, false, lease)
        }
        return when (result) {
            RemoteMutationUiResult.Confirmed -> {
                val postSnapshot = withContext(Dispatchers.IO) {
                    try {
                        Triple(
                            revisions(packageInfo),
                            SourceGatewayFactory.durableOwner(context, packageInfo),
                            SourceGatewayFactory.ownerGeneration(context, packageInfo),
                        )
                    } catch (_: CredentialStorageException) {
                        null
                    }
                }
                val postRevision = postSnapshot?.first
                val postOwner = postSnapshot?.second
                val postHandover = postSnapshot?.third
                if (postRevision == null || postOwner == null || postHandover == null) {
                    BatchRemoteRemoveStep.Unresolved("无法确认更新后的会话状态，已停止剩余网站取消收藏。")
                } else if (postOwner == preDurableOwner &&
                    postHandover == preHandoverGeneration &&
                    postRevision != expectedSessionRevision
                ) {
                    val sessionUpdated = sessions.updateSessionCredentialStorageRevision(
                        sourceId = packageInfo.manifest.sourceId.value,
                        packageSha256 = packageInfo.packageSha256,
                        expectedEffectiveGrantFingerprint = packageInfo.effectiveGrantFingerprint,
                        expectedOwnerGeneration = activeSession.ownerGeneration,
                        expectedHandoverGeneration = postHandover,
                        expectedDurableOwner = postOwner,
                        fromRevision = expectedSessionRevision,
                        toRevision = postRevision,
                    )
                    if (!sessionUpdated && sessions.clientFor(activeSession)?.credentialStorageRevision != null) {
                        return BatchRemoteRemoveStep.Unresolved("无法确认更新后的会话状态，已停止剩余网站取消收藏。")
                    }
                    withContext(Dispatchers.Main.immediate) {
                        if (sessions.active() == activeSession) {
                            val sourceId = packageInfo.manifest.sourceId.value
                            val expectedGen = epoch + activeSession.ownerGeneration
                            visibleAuthority?.takeIf {
                                it.sourceId == sourceId &&
                                    it.packageSha256 == packageInfo.packageSha256 &&
                                    it.durableOwner == postOwner &&
                                    it.ownerGeneration == expectedGen &&
                                    it.credentialRevision == expectedSessionRevision
                            }?.let { visibleAuthority = it.copy(credentialRevision = postRevision) }
                            statusAuthority?.takeIf {
                                it.sourceId == sourceId &&
                                    it.packageSha256 == packageInfo.packageSha256 &&
                                    it.durableOwner == postOwner &&
                                    it.ownerGeneration == expectedGen &&
                                    it.credentialRevision == expectedSessionRevision
                            }?.let { currentStatus ->
                                val updatedStatus = currentStatus.copy(credentialRevision = postRevision)
                                if (localPublicationAuthority == currentStatus) {
                                    localPublicationAuthority = updatedStatus
                                }
                                statusAuthority = updatedStatus
                            }
                            synchronized(credentialRevisions) {
                                val current = credentialRevisions[sourceId]
                                if (current?.first == expectedSessionRevision) {
                                    credentialRevisions[sourceId] = postRevision to (current.second + 1L)
                                }
                            }
                        }
                    }
                    BatchRemoteRemoveStep.Confirmed(postRevision)
                } else {
                    BatchRemoteRemoveStep.Confirmed(postRevision)
                }
            }
            RemoteMutationUiResult.Unresolved -> BatchRemoteRemoveStep.Unresolved()
            RemoteMutationUiResult.CurrentStateObserved ->
                BatchRemoteRemoveStep.Unresolved("已刷新当前状态，请核对后继续操作。")
            RemoteMutationUiResult.Cancelled ->
                BatchRemoteRemoveStep.NotAttempted("操作已取消。")
            is RemoteMutationUiResult.Failure -> BatchRemoteRemoveStep.NotAttempted()
        }
    }

    /** Safe user-requested reconciliation never mints a token or calls a mutation API. */
    suspend fun reconcileFavorite(book: SourceBookSummary, options: SourceRemotePolicy): RemoteMutationUiResult {
        if (options.sourceId != book.identity.sourceId) return RemoteMutationUiResult.Failure("favorite-owner-retired")
        if (!options.sourceEnabled) return RemoteMutationUiResult.Failure("source-disabled")
        if (!options.favoritesPullEnabled) return RemoteMutationUiResult.Failure("favorites-pull-disabled")
        val active = sessions.active()
        return favoriteMutationMutex.withLock {
            var outcome: RemoteMutationUiResult = RemoteMutationUiResult.Unresolved
            action(favoritesPull = true) {
                val captured = capture()
                if (captured.active != active || captured.lease.sourceId != book.identity.sourceId)
                    throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                if (captured.sourceEnabledRevision != options.sourceEnabledRevision)
                    throw SourceOptionRetired("source-disabled")
                if (captured.favoritesPullRevision != options.favoritesPullRevision)
                    throw SourceOptionRetired("favorites-pull-disabled")
                pullFavorites(captured, targetBookId = book.identity.remoteBookId)
                if (reconcileFavoriteRecords(captured, book.identity.remoteBookId) == 0) return@action
                outcome = RemoteMutationUiResult.CurrentStateObserved
                receipt = context.getString(R.string.modern_source_favorite_reconciled)
            }
            if (failure != null) RemoteMutationUiResult.Failure(requireNotNull(failure)) else outcome
        }
    }

    private fun durableOwner(captured: Captured): String =
        captured.authenticatedAuthority?.durableOwner ?: captured.durableOwner

    private fun admitProtectedOwner(captured: Captured, authority: ProtectedSourceAuthority) {
        val packageInfo = captured.active.packageInfo
        val currentOwner = try {
            SourceGatewayFactory.durableOwner(context, packageInfo)
        } catch (_: CredentialStorageException) {
            throw CancellationException("Protected observation owner retired")
        }
        val currentAlignment = try {
            SourceGatewayFactory.mirrorAlignment(context, packageInfo)
        } catch (_: CredentialStorageException) {
            throw CancellationException("Protected observation owner retired")
        }
        if (currentOwner != authority.durableOwner || currentAlignment != captured.mirrorAlignment)
            throw CancellationException("Protected observation owner retired")
    }

    private suspend fun reconcileFavoriteRecords(captured: Captured, bookId: String? = null): Int {
        val authority = captured.authenticatedAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.LOGIN_REQUIRED)
        val owner = durableOwner(captured)
        val admitReadback = captured.favoriteReadbackAdmission ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        val admitTarget = captured.favoriteTargetReadbackAdmission ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        admitReadback()
        var observed = 0
        // Only records already UNRESOLVED before this read began are eligible. A concurrent old
        // pull cannot release a later accepted operation, even after it becomes UNRESOLVED.
        for (record in captured.favoriteRecoveryRecords) {
            if (record.durableOwner != owner || (bookId != null && record.remoteBookId != bookId) ||
                record.operation.uppercase() !in setOf("ADD", "REMOVE")) continue
            try { admitTarget(record.remoteBookId) }
            catch (failure: SourceProjectionException) {
                if (failure.code == SourceFailureCodeV1.INCOMPLETE) continue
                throw failure
            }
            captured.admit()
            val changed = withContext(NonCancellable + Dispatchers.IO) {
                val updated = SourceGatewayFactory.withSourcePublication(context) {
                    admitReadback()
                    admitTarget(record.remoteBookId)
                    if (statusAuthority != authority) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                    library.observeRemoteMutation(record, Instant.now()) {
                        admitTarget(record.remoteBookId)
                        admitProtectedOwner(captured, authority)
                        if (statusAuthority != authority) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                    }
                }
                if (updated) withContext(Dispatchers.Main.immediate) {
                    onShelfChange?.invoke(BookIdentity.Remote(record.sourceId, record.remoteBookId), ShelfChange.Metadata)
                }
                updated
            }
            if (changed) observed++
        }
        captured.admit()
        reloadUnresolvedFavorites(captured)
        return observed
    }

    private suspend fun reloadUnresolvedFavorites(captured: Captured) {
        val records = withContext(Dispatchers.IO) { library.unresolvedReconciliationsForSource(captured.lease.sourceId, durableOwner(captured)) }
        captured.admit()
        unresolvedFavoriteOperations = records.associate { it.remoteBookId to it.operation }
    }

    // A credential handover can retire the client during save. Only normalized intent may cross it.
    fun verificationHomeSelection() = pendingHomeReadRetry?.selected ?: homeFailedFilterSelections
        ?: homePendingSelections ?: home?.selectedFilters

    fun retire(homeSelection: Map<String, String>? = null) {
        val primary = if (homeSelection != null) homePrimary else null
        operationSerial++
        operationJob?.cancel()
        operationJob = null
        folderCoalescer.cancelAll()
        activeFavoritesReadOwner = null
        activeHomeAppendOwner = null
        clearReadVerification()
        cookieMetadataRequirement = null
        cookieMetadataPromptVisible = false
        cookieMetadataProviderUnsupported = false
        verificationNavigationBlocked = false
        readFailureOwner = null
        visibleAuthority = null
        statusAuthority = null
        favoriteTargetObservation = null
        favoriteDisplayGeneration++
        accountObservation = null
        favoriteSnapshotAuthority = null
        favoriteSnapshotCookieAdmission = null
        historySnapshotAuthority = null
        historySnapshotCookieAdmission = null
        historyImportPublication = null
        pendingHistoryAdoptConfirmation = null
        authorityGeneration++
        synchronized(nativeDirectories) {
            nativeDirectories.clear()
            directoryRequests.clear()
            tokenDirectoryRequests.clear()
            directoryGenerations.keys.forEach { directoryGenerations[it] = (directoryGenerations[it] ?: 0L) + 1L }
            val activeKeys = directoryRequestSequences.keys + directoryCommittedSequences.keys
            for (book in activeKeys) {
                val retiredSeq = maxOf(directoryRequestSequences[book] ?: 0L, directoryCommittedSequences[book] ?: 0L) + 1L
                directoryRequestSequences[book] = retiredSeq
                directoryCommittedSequences[book] = retiredSeq
            }
        }
        pendingDirectoryProofWrites.entries.removeAll { (_, pending) ->
            pending.cancel()
            true
        }
        normalizedPartition = null
        retirement++
        homeGeneration++
        readGeneration++
        homeRead = null
        clearHomeCache()
        homeNavigation = null
        homePrimary = primary
        homePendingSelections = homeSelection
        homeEvidence = null
        pendingHomeReadRetry = null
        home = null
        clearHomeFilterStatus()
        favoriteSnapshotBooks = emptyList()
        favoriteSnapshotRevisions = emptyMap()
        favoriteWritePermissions = null
        unresolvedFavoriteOperations = emptyMap()
        historySnapshotItems = emptyList()
        accountName = null
        authenticated = false
        accountState = null
        working = false
        failure = null
        receipt = null
        favoriteSnapshotObservedAt = null
        historySnapshotObservedAt = null
        boundSource = null
    }

    fun closeAsync(): kotlinx.coroutines.Job? {
        if (!closeInitiated.compareAndSet(false, true)) return closeDrainJob
        closing = true
        val inFlight = pendingDirectoryProofWrites.values.toList()
        operationJob?.cancel()
        operationJob = null
        folderCoalescer.cancelAll()
        folderScope.cancel()
        if (inFlight.isEmpty()) {
            retire()
            directoryPersistenceScope.cancel()
            return null
        }
        val drainJob = directoryPersistenceScope.launch {
            try {
                withTimeoutOrNull(2_000L) {
                    inFlight.forEach { it.join() }
                }
            } finally {
                withContext(NonCancellable) {
                    retire()
                    directoryPersistenceScope.cancel()
                }
            }
        }
        closeDrainJob = drainJob
        return drainJob
    }

    fun close() {
        closeAsync()
    }

    private data class Captured(
        val active: ActiveSourceSession, val client: SourceExtensionClient,
        val hmac: String, var revisions: String, val retirement: Long,
        var authority: ProtectedSourceAuthority?, val lease: SourceReadLease,
        val admit: suspend () -> Unit,
        var authenticatedAuthority: ProtectedSourceAuthority? = null,
        var favoriteReadbackAdmission: (suspend () -> Unit)? = null,
        var favoriteTargetReadbackAdmission: (suspend (String) -> Unit)? = null,
        var favoriteReadbackAuthority: String? = null,
        val sourceEnabledRevision: Long,
        val favoritesPullRevision: Long,
        val availability: org.tsuyomi.shared.librarydomain.SourceAvailability,
        var durableOwner: String,
        var mirrorAlignment: String?,
        var mutationAccepted: Boolean = false,
        var favoriteIntentCurrent: (() -> Boolean)? = null,
        var favoritesPullRequired: Boolean = false,
        var favoriteRecoveryRecords: List<org.tsuyomi.shared.librarydomain.RemoteReconciliationRecord> = emptyList(),
    )

    private fun revisions(packageInfo: VerifiedHxpPackage): String = SourceGatewayFactory.credentialStorageRevision(context, packageInfo)

    private fun favoriteRecordAuthority(captured: Captured, wireAuthority: String?): String =
        favoriteRecordAuthority(captured.active.packageInfo, captured.hmac, wireAuthority)

    private fun favoriteRecordAuthority(packageInfo: VerifiedHxpPackage, savedHmac: String, wireAuthority: String?): String {
        if (packageInfo.sourcePolicy?.favorites?.writeIdentity == null) return savedHmac
        val wire = wireAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        return SourceSearchStore.digest("native-favorite-session-v3\u0000$savedHmac\u0000$wire")
    }

    private fun historyRecordAuthority(captured: Captured, wireAuthority: String?): String {
        if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity == null) return captured.hmac
        val wire = wireAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        return SourceSearchStore.digest("native-history-session-v3\u0000${captured.hmac}\u0000$wire")
    }

    /** Saved-data ownership is separate from generic browser-backed account/status authority. */
    private suspend fun captureSavedData(captureNative: (SourceExtensionClient) -> ProtectedSourceCookieCustody?,
        requireSourceEnabled: Boolean = true): Pair<Captured, ProtectedSourceCookieCustody?> {
        val active = sessions.active() ?: throw CancellationException("Source owner retired")
        val client = sessions.clientFor(active)?.projections ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        // Synchronous native capture precedes generic capture IO and any account refresh.
        val custody = captureNative(client)
        val captured = capture(requireSourceEnabled)
        if (captured.active != active || captured.client !== client) throw CancellationException("Saved source owner retired")
        admitSavedData(captured, custody)
        return captured to custody
    }

    private suspend fun admitSavedData(captured: Captured, custody: ProtectedSourceCookieCustody?) {
        if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null && custody == null)
            throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        custody?.admit()
        captured.admit()
        custody?.admit()
    }

    private suspend fun capture(requireSourceEnabled: Boolean = true, homeLease: Boolean = false): Captured {
        val generation = sessions.generation
        val capturedRetirement = retirement
        return withContext(Dispatchers.IO) {
            val active = sessions.active()?.takeIf { it.ownerGeneration == generation }
                ?: throw CancellationException("Source owner retired")
            capture(active, capturedRetirement, requireSourceEnabled, homeLease)
        }
    }

    private suspend fun capture(active: ActiveSourceSession, capturedRetirement: Long, requireSourceEnabled: Boolean,
        homeLease: Boolean): Captured {
        val trace = SourceReadTrace.current()
        trace?.begin(SourceReadTrace.Stage.AUTHORITY_CAPTURE)
        val packageInfo = active.packageInfo
        val client = sessions.clientFor(active)?.projections ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        val grant = packageInfo.effectiveGrantFingerprint ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        val sourceId = packageInfo.manifest.sourceId.value
        val options = library.sourceRemotePolicy(sourceId)
        if (requireSourceEnabled && options?.sourceEnabled == false) throw SourceOptionRetired("source-disabled")
        val sourceRevision = options?.sourceEnabledRevision ?: 0L
        val pullRevision = options?.favoritesPullRevision ?: 0L
        val hmac: String
        val revision: String
        val alignment: String?
        val durableOwner: String
        try {
            hmac = SourceGatewayFactory.searchCredentialAuthority(context, packageInfo)
            revision = revisions(packageInfo)
            alignment = SourceGatewayFactory.mirrorAlignment(context, packageInfo)
            durableOwner = SourceGatewayFactory.durableOwner(context, packageInfo)
        } catch (_: CredentialStorageException) {
            throw CancellationException("Source owner retired")
        }
        val handover = SourceGatewayFactory.ownerGeneration(context, packageInfo) ?: throw CancellationException("Source owner retired")
        fun requireCurrentVisit() {
            if (retirement != capturedRetirement || sessions.clientFor(active)?.projections !== client)
                throw CancellationException("Source owner retired")
        }
        val session = sessions.clientFor(active) ?: throw CancellationException("Source owner retired")
        if (session.credentialAuthority != hmac || session.credentialStorageRevision != revision) {
            withContext(Dispatchers.Main.immediate) {
                currentCoroutineContext().ensureActive()
                requireCurrentVisit()
                home = null; favoriteSnapshotBooks = emptyList(); historySnapshotItems = emptyList(); statusAuthority = null
                homeRead = null; homeNavigation = null; homePrimary = null; homePendingSelections = null
                clearHomeFilterStatus()
                clearHomeCache()
                homeEvidence = null
                clearReadVerification()
                favoriteSnapshotRevisions = emptyMap()
                favoriteSnapshotAuthority = null; favoriteSnapshotCookieAdmission = null
                historySnapshotAuthority = null; historySnapshotCookieAdmission = null
                historyImportPublication = null
                pendingHistoryAdoptConfirmation = null
                favoriteSnapshotObservedAt = null; historySnapshotObservedAt = null; accountName = null; accountState = null; authenticated = false
            }
            throw SourceProjectionException(SourceFailureCodeV1.SESSION_EXPIRED)
        }
        val availability = library.sourceAvailability(sourceId) ?: throw CancellationException("Source unavailable")
        val owner = epoch + active.ownerGeneration
        var captured: Captured? = null
        val admission: suspend () -> Unit = {
            SourceReadTrace.current()?.begin(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
            currentCoroutineContext().ensureActive()
            withContext(Dispatchers.IO) {
                if (requireSourceEnabled && (captured?.mutationAccepted != true || captured?.favoritesPullRequired == true)) {
                    val current = library.sourceRemotePolicy(sourceId)
                    if (current?.sourceEnabled == false || (current?.sourceEnabledRevision ?: 0L) != sourceRevision)
                        throw SourceOptionRetired("source-disabled")
                    if (captured?.favoritesPullRequired == true &&
                        (current?.favoritesPullEnabled == false || (current?.favoritesPullRevision ?: 0L) != pullRevision))
                        throw SourceOptionRetired("favorites-pull-disabled")
                }
                val expectedRevision = captured?.revisions ?: revision
                val currentHmac = try {
                    SourceGatewayFactory.searchCredentialAuthority(context, packageInfo)
                } catch (_: CredentialStorageException) {
                    throw CancellationException("Source authority retired")
                }
                val currentRevision = try {
                    revisions(packageInfo)
                } catch (_: CredentialStorageException) {
                    throw CancellationException("Source authority retired")
                }
                if (retirement != capturedRetirement || sessions.clientFor(active)?.projections !== client ||
                    currentHmac != hmac || currentRevision != expectedRevision ||
                    SourceGatewayFactory.ownerGeneration(context, packageInfo) != handover ||
                    library.sourceAvailability(sourceId) != availability || !availability.available ||
                    packageInfo.effectiveGrantFingerprint != grant
                ) throw CancellationException("Source authority retired")
            }
            SourceReadTrace.current()?.pass(SourceReadTrace.Stage.AUTHORITY_ADMISSION)
        }
        admission()
        val authority = hmac.takeIf { it != "anonymous" }?.let {
            ProtectedSourceAuthority(sourceId, packageInfo.packageSha256, grant, it, revision, owner, durableOwner,
                mirrorAlignment = alignment)
        }
        val nativeRevision = withContext(Dispatchers.Main.immediate) {
            currentCoroutineContext().ensureActive()
            requireCurrentVisit()
            if (visibleAuthority != authority) {
                authorityGeneration++
                clearReadVerification()
                if (!hasCurrentFavoriteSnapshot()) {
                    favoriteSnapshotBooks = emptyList()
                    favoriteSnapshotRevisions = emptyMap()
                    favoriteSnapshotAuthority = null; favoriteSnapshotCookieAdmission = null
                    favoriteSnapshotObservedAt = null
                }
                historySnapshotAuthority = null; historySnapshotCookieAdmission = null
                historyImportPublication = null
                pendingHistoryAdoptConfirmation = null
                historySnapshotItems = emptyList()
                accountName = null
                accountState = null
                authenticated = false
                historySnapshotObservedAt = null
                visibleAuthority = authority
                statusAuthority = null
            }
            synchronized(credentialRevisions) {
                val old = credentialRevisions[sourceId]
                if (old?.first == revision) old.second else ((old?.second ?: 0L) + 1L).also {
                    credentialRevisions[sourceId] = revision to it
                }
            }
        }
        trace?.pass(SourceReadTrace.Stage.AUTHORITY_CAPTURE)
        // Only Home pagination crosses visits. Protected reads, write intents and account proofs stay visit-bound.
        val leaseOwner = if (homeLease) epoch + active.readGeneration else owner
        return Captured(active, client, hmac, revision, capturedRetirement, authority,
            SourceReadLease(sourceId, packageInfo.packageSha256, grant, nativeRevision, leaseOwner, hmac, admission), admission,
            sourceEnabledRevision = sourceRevision, favoritesPullRevision = pullRevision, availability = availability,
            durableOwner = durableOwner, mirrorAlignment = alignment).also { captured = it }
    }

    private fun favoriteDisplayAuthority(packageInfo: VerifiedHxpPackage): ProtectedSourceAuthority? {
        val grant = packageInfo.effectiveGrantFingerprint ?: return null
        return try {
            val hmac = SourceGatewayFactory.searchCredentialAuthority(context, packageInfo)
            if (hmac == "anonymous") null else ProtectedSourceAuthority(packageInfo.manifest.sourceId.value,
                packageInfo.packageSha256, grant, hmac, revisions(packageInfo), 0,
                SourceGatewayFactory.durableOwner(context, packageInfo),
                mirrorAlignment = SourceGatewayFactory.mirrorAlignment(context, packageInfo))
        } catch (_: CredentialStorageException) { null }
    }

    /** Passive Room read; resolves the requested installed source independently of Browse. */
    suspend fun libraryMirrorSnapshot(packageInfo: VerifiedHxpPackage): org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot? =
        retainedFavoriteShelf(packageInfo)?.let { shelf -> shelf.snapshot.second.takeIf { it.books.isNotEmpty() || shelf.complete } }

    // Used only for the mounted source. The package-qualified overload is used by Library.
    suspend fun libraryMirrorSnapshot(sourceId: String): org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot? =
        sessions.active()?.packageInfo?.takeIf { it.manifest.sourceId.value == sourceId }?.let { libraryMirrorSnapshot(it) }

    private class RetainedFavoriteShelf(
        val snapshot: Triple<ProtectedSourceAuthority, org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot, ProtectedSourceObservation>,
        val historical: Boolean = false,
    ) {
        // Room checks the actor's completeness evidence in the same transaction as the books.
        val complete get() = snapshot.second.membershipComplete
    }

    private suspend fun retainedFavoriteShelf(packageInfo: VerifiedHxpPackage): RetainedFavoriteShelf? =
        readFavoriteShelf(packageInfo) { proof, historical, admit ->
            val saved = if (historical) library.retainedProtectedFavoritesSnapshot(proof, admission = admit)
                else library.displayedProtectedFavoritesSnapshot(proof, admission = admit)
            saved?.let { RetainedFavoriteShelf(it, historical) }
        }

    suspend fun libraryMirrorSummary(packageInfo: VerifiedHxpPackage): LibraryMirrorSummary? =
        readFavoriteShelf(packageInfo) { proof, historical, admit ->
            admit()
            library.libraryMirrorSummary(proof.sourceId, proof.durableOwner, proof.mirrorAlignment, proof, historical)
                .also { admit() }
        }

    private suspend fun <T : Any> readFavoriteShelf(packageInfo: VerifiedHxpPackage,
        read: suspend (ProtectedSourceAuthority, Boolean, suspend () -> Unit) -> T?,
    ): T? = withContext(Dispatchers.IO) {
        try {
            val generation = SourceGatewayFactory.ownerGeneration(context, packageInfo) ?: return@withContext null
            val proof = favoriteDisplayAuthority(packageInfo) ?: return@withContext null
            val availability = library.sourceAvailability(proof.sourceId)?.takeIf {
                it.available && it.verifiedVersion == packageInfo.manifest.version.original
            } ?: return@withContext null
            val owner = SourceGatewayFactory.durableOwner(context, packageInfo)
            val alignment = SourceGatewayFactory.mirrorAlignment(context, packageInfo)
            suspend fun admit() {
                if (favoriteDisplayAuthority(packageInfo) != proof || library.sourceAvailability(proof.sourceId) != availability ||
                    library.sourceRemotePolicy(proof.sourceId)?.capabilitySetFingerprint != proof.effectiveGrantFingerprint ||
                    SourceGatewayFactory.durableOwner(context, packageInfo) != owner ||
                    SourceGatewayFactory.mirrorAlignment(context, packageInfo) != alignment ||
                    SourceGatewayFactory.ownerGeneration(context, packageInfo) != generation)
                    throw CancellationException("Favorites display owner retired")
            }
            val saved = SourceGatewayFactory.withSourcePublication(context) {
                read(proof, false, ::admit)
            }
            if (saved != null) { admit(); return@withContext saved }
            val active = sessions.active()?.takeIf { it.packageInfo.packageSha256 == proof.packageSha256 &&
                it.packageInfo.effectiveGrantFingerprint == proof.effectiveGrantFingerprint }
            val client = active?.let { sessions.clientFor(it)?.projections } ?: return@withContext null
            // Only rows without a saved display proof depend on the original native cookie lineage.
            val custody = client.captureFavoriteCookieCustody()
            val native = proof.copy(credentialAuthorityHmac = favoriteRecordAuthority(packageInfo, proof.credentialAuthorityHmac, custody?.authority))
            val historical = SourceGatewayFactory.withSourcePublication(context) {
                read(native, true) { admit(); custody?.admit() }
            }
            admit()
            historical
        } catch (_: HostCookieMetadataRequiredException) { null }
        catch (_: SourceProjectionException) { null }
        catch (_: CancellationException) { currentCoroutineContext().ensureActive(); null }
        catch (_: CredentialStorageException) { null }
    }

    /** Durable cache identity is never the live request generation, grant or ciphertext revision. */
    fun normalizedAuthority(active: ActiveSourceSession): String {
        val packageInfo = active.packageInfo
        val session = sessions.clientFor(active) ?: throw CancellationException("Source cache owner retired")
        try {
            if (packageInfo.sourcePolicy != null &&
                (session.credentialAuthority != SourceGatewayFactory.searchCredentialAuthority(context, packageInfo) ||
                    session.credentialStorageRevision != revisions(packageInfo))) throw CancellationException("Source cache credentials retired")
            val owner = SourceGatewayFactory.durableOwner(context, packageInfo)
            val partition = normalizedPartition
            if (partition?.first == active && partition.second == owner) return owner
            if (packageInfo.sourcePolicy != null) {
                val credential = session.credentialAuthority
                val revision = session.credentialStorageRevision
                val previous = SourceSearchStore.digest("${packageInfo.packageSha256}\u0000${packageInfo.effectiveGrantFingerprint}\u0000$credential\u0000$revision")
                // Synchronous route admission proves ownership only. The first alias lookup on the
                // storage dispatcher must complete migration before it can use any legacy bytes.
                normalizedStore.deferAuthorityBinding(owner, previous) {
                    sessions.clientFor(active) === session && session.credentialAuthority == credential &&
                        session.credentialStorageRevision == revision &&
                        credential == SourceGatewayFactory.searchCredentialAuthority(context, packageInfo) &&
                        revision == revisions(packageInfo) &&
                        SourceGatewayFactory.durableOwner(context, packageInfo) == owner
                }
            }
            normalizedPartition = active to owner
            return owner
        } catch (_: CredentialStorageException) {
            throw CancellationException("Source cache credentials retired")
        }
    }

    /** Shared real lease seam for the separate forum adapter. */
    internal val readRetirement: Long get() = retirement
    suspend fun sourceReadLease(expectedPackage: VerifiedHxpPackage, requireSourceEnabledAtCapture: Boolean = true,
        additionalAdmission: suspend () -> Unit = {}): SourceReadLease {
        val captured = capture(requireSourceEnabled = requireSourceEnabledAtCapture)
        if (captured.active.packageInfo.packageSha256 != expectedPackage.packageSha256 ||
            captured.active.packageInfo.effectiveGrantFingerprint != expectedPackage.effectiveGrantFingerprint)
            throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        val admission: suspend () -> Unit = {
            captured.admit()
            if (!requireSourceEnabledAtCapture) {
                val options = library.sourceRemotePolicy(captured.lease.sourceId)
                if (options?.sourceEnabled == false || (options?.sourceEnabledRevision ?: 0L) != captured.sourceEnabledRevision)
                    throw SourceOptionRetired("source-disabled")
            }
            additionalAdmission()
        }
        // A local forum cache owner may be captured while disabled; its first network use may not.
        if (requireSourceEnabledAtCapture) admission() else captured.admit()
        return SourceReadLease(captured.lease.sourceId, captured.lease.packageSha256,
            captured.lease.effectiveGrantFingerprint, captured.lease.credentialRevision,
            captured.lease.ownerGeneration, captured.hmac, admission)
    }

    suspend fun recognizedBookUrlV1(expectedPackage: VerifiedHxpPackage, url: String): org.tsuyomi.source.extensionmanager.SourceRecognizedBookUrlV1? {
        val captured = capture()
        if (captured.active.packageInfo.packageSha256 != expectedPackage.packageSha256 ||
            captured.active.packageInfo.effectiveGrantFingerprint != expectedPackage.effectiveGrantFingerprint) return null
        val recognized = captured.client.recognizedBookUrlV1(url)
        captured.admit()
        return recognized
    }

    private class DirectoryProofSupersededException : CancellationException("Directory proof superseded")

    private class NativeDirectoryRequestToken(val book: BookIdentity.Remote) :
        kotlin.coroutines.AbstractCoroutineContextElement(Key) {
        companion object Key : kotlin.coroutines.CoroutineContext.Key<NativeDirectoryRequestToken>
    }

    suspend fun <T> withNativeDirectoryRequest(book: BookIdentity.Remote, block: suspend () -> T): T {
        val token = NativeDirectoryRequestToken(book)
        return try {
            withContext(token) { block() }
        } finally {
            synchronized(nativeDirectories) {
                tokenDirectoryRequests.remove(token)
            }
        }
    }

    suspend fun nativeReadLease(expectedPackage: VerifiedHxpPackage, operation: SourcePolicyNativeReadOperation,
        remoteBookId: String, chapter: org.tsuyomi.shared.sourcecontract.SourceChapter?): SourceReadLease {
        val captured = capture()
        if (captured.active.packageInfo.packageSha256 != expectedPackage.packageSha256 ||
            captured.active.packageInfo.effectiveGrantFingerprint != expectedPackage.effectiveGrantFingerprint)
            throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        if (operation == SourcePolicyNativeReadOperation.SEARCH || operation == SourcePolicyNativeReadOperation.SEARCH_AUTHOR) {
            if (remoteBookId.isNotEmpty() || chapter != null) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            captured.admit()
            return captured.lease
        }
        val book = BookIdentity.Remote(expectedPackage.manifest.sourceId.value, remoteBookId)
        when (operation) {
            SourcePolicyNativeReadOperation.DIRECTORY -> if (currentCoroutineContext()[org.tsuyomi.source.extensionmanager.HistoryDirectoryReadContext] == null) {
                val token = currentCoroutineContext()[NativeDirectoryRequestToken]
                if (token != null) {
                    if (token.book != book) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
                    synchronized(nativeDirectories) {
                        val seq = (directoryRequestSequences[book] ?: 0L) + 1L
                        directoryRequestSequences[book] = seq
                        tokenDirectoryRequests[token] = captured to seq
                    }
                } else {
                    synchronized(nativeDirectories) {
                        val seq = (directoryRequestSequences[book] ?: 0L) + 1L
                        directoryRequestSequences[book] = seq
                        directoryRequests[book] = captured to seq
                    }
                }
            }
            SourcePolicyNativeReadOperation.CHAPTER -> {
                val admitted = synchronized(nativeDirectories) { nativeDirectories[book] }
                    ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
                admitted.first.admit()
                if (chapter == null || admitted.second.chapters.none { it == chapter })
                    throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            }
            SourcePolicyNativeReadOperation.DETAIL, SourcePolicyNativeReadOperation.UPDATE_CHECK -> Unit
            else -> throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        }
        captured.admit()
        return captured.lease
    }

    private fun directoryProofPartition(captured: Captured): String =
        SourceSearchStore.digest("${captured.hmac}\u0000${captured.revisions}")

    private fun hasRequiredDirectoryEvidence(captured: Captured, book: BookIdentity.Remote): Boolean =
        !captured.client.requiresDirectoryEvidence() || captured.client.hasDirectoryEvidence(book.remoteBookId)

    suspend fun recordNativeDirectory(
        directory: org.tsuyomi.shared.sourcecontract.SourceDirectory,
    ) {
        val token = currentCoroutineContext()[NativeDirectoryRequestToken]
        val (captured, seq) = synchronized(nativeDirectories) {
            if (token != null) {
                if (token.book != directory.bookIdentity) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
                tokenDirectoryRequests.remove(token) ?: return
            } else {
                directoryRequests.remove(directory.bookIdentity) ?: return
            }
        }
        captured.admit()
        val gen = synchronized(nativeDirectories) {
            val committed = directoryCommittedSequences[directory.bookIdentity] ?: 0L
            if (seq <= committed) return
            directoryCommittedSequences[directory.bookIdentity] = seq
            val next = (directoryGenerations[directory.bookIdentity] ?: 0L) + 1L
            directoryGenerations[directory.bookIdentity] = next
            nativeDirectories[directory.bookIdentity] = captured to directory
            next
        }
        val book = directory.bookIdentity
        if (closing) return
        pendingDirectoryProofWrites.remove(book)?.cancel()
        val writeJob = directoryPersistenceScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            persistDirectoryProof(captured, directory, gen)
        }
        pendingDirectoryProofWrites[book] = writeJob
        val packageInfo = captured.active.packageInfo
        val grantFingerprint = packageInfo.effectiveGrantFingerprint
        if (packageInfo.sourcePolicy != null && grantFingerprint != null) {
            normalizedStore.registerInFlightWrite(
                normalizedStore.directoryProofStorageKey(
                    identity = book,
                    packageSha256 = packageInfo.packageSha256,
                    grantFingerprint = grantFingerprint,
                    credentialPartition = directoryProofPartition(captured),
                ),
                writeJob,
            )
        }
        writeJob.invokeOnCompletion { pendingDirectoryProofWrites.remove(book, writeJob) }
        writeJob.start()
    }

    private suspend fun persistDirectoryProof(
        captured: Captured,
        directory: org.tsuyomi.shared.sourcecontract.SourceDirectory,
        gen: Long,
    ) {
        val packageInfo = captured.active.packageInfo
        val grantFingerprint = packageInfo.effectiveGrantFingerprint
        if (packageInfo.sourcePolicy != null && grantFingerprint != null) {
            val partition = directoryProofPartition(captured)
            directoryProofWriteLocks.computeIfAbsent(directory.bookIdentity) { Mutex() }.withLock {
                if (synchronized(nativeDirectories) { directoryGenerations[directory.bookIdentity] != gen }) return
                try {
                    withContext(Dispatchers.IO) {
                        normalizedStore.writeDirectoryProof(
                            directory = directory,
                            packageSha256 = packageInfo.packageSha256,
                            grantFingerprint = grantFingerprint,
                            credentialPartition = partition,
                        ) { replace ->
                            captured.admit()
                            if (synchronized(nativeDirectories) { directoryGenerations[directory.bookIdentity] != gen }) {
                                throw DirectoryProofSupersededException()
                            }
                            replace()
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: DirectoryProofSupersededException) {
                    currentCoroutineContext().ensureActive()
                } catch (_: SourceProjectionException) {
                    // Session or source retired during background proof persistence; skip cleanly.
                } catch (_: CredentialStorageException) {
                    // Credential partition retired during background proof persistence; skip cleanly.
                } catch (_: org.tsuyomi.core.files.StorageException) {
                    if (synchronized(nativeDirectories) { directoryGenerations[directory.bookIdentity] == gen }) {
                        // Remove any older persisted proof so a fresher live directory never coexists with stale disk proof.
                        withContext(Dispatchers.IO) {
                            try {
                                normalizedStore.deleteDirectoryProof(directory.bookIdentity, packageInfo.packageSha256, grantFingerprint, partition)
                            } catch (_: org.tsuyomi.core.files.StorageException) {
                            } catch (_: java.io.IOException) {
                            }
                        }
                    }
                } catch (_: java.io.IOException) {
                    // Local IO failure during background proof persistence; skip cleanly.
                } catch (_: android.database.sqlite.SQLiteException) {
                    // Database availability/migration error during background proof persistence; skip cleanly.
                }
            }
        }
    }

    /** Read the existing chapter proof for Reader navigation without acquiring another directory. */
    internal suspend fun retainedReaderDirectory(
        book: BookIdentity.Remote,
        chapter: org.tsuyomi.shared.sourcecontract.SourceChapter,
    ): org.tsuyomi.shared.sourcecontract.SourceDirectory? {
        val retained = synchronized(nativeDirectories) { nativeDirectories[book] } ?: return null
        if (retained.second.bookIdentity != book || chapter !in retained.second.chapters) return null
        try {
            retained.first.admit()
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            return null
        }
        return synchronized(nativeDirectories) { retained.second.takeIf { nativeDirectories[book] === retained } }
    }

    suspend fun ensureNativeChapter(book: BookIdentity.Remote, chapter: org.tsuyomi.shared.sourcecontract.SourceChapter) = nativeProjection {
        // An exact retained row already has a directory capture. Re-admit that proof here;
        // nativeReadLease still captures and admits the body request independently.
        val proof = synchronized(nativeDirectories) { nativeDirectories[book] }
        if (proof != null && proof.first.active == sessions.active() &&
            proof.first.active.packageInfo.manifest.sourceId.value == book.sourceId &&
            proof.second.bookIdentity == book && chapter in proof.second.chapters &&
            hasRequiredDirectoryEvidence(proof.first, book)) {
            proof.first.admit()
            return@nativeProjection
        }
        directoryEnsureLocks.computeIfAbsent(book) { Mutex() }.withLock {
            val captured = capture()
            if (captured.active.packageInfo.manifest.sourceId.value != book.sourceId) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            val declared = captured.active.packageInfo.sourcePolicy?.nativeReads?.routes
                ?.any { it.operation == SourcePolicyNativeReadOperation.CHAPTER } == true
            if (!declared) return@nativeProjection
            val retained = synchronized(nativeDirectories) { nativeDirectories[book] }
            if (retained != null && hasRequiredDirectoryEvidence(retained.first, book)) {
                retained.first.admit()
                if (retained.second.chapters.any { it == chapter }) return@nativeProjection
            }
            val grantFingerprint = captured.active.packageInfo.effectiveGrantFingerprint
            if ((retained == null || !hasRequiredDirectoryEvidence(retained.first, book)) && grantFingerprint != null) {
                val partition = directoryProofPartition(captured)
                pendingDirectoryProofWrites[book]?.join()
                normalizedStore.awaitDirectoryProofWrites(
                    identity = book,
                    packageSha256 = captured.active.packageInfo.packageSha256,
                    grantFingerprint = grantFingerprint,
                    credentialPartition = partition,
                )
                val persisted = withContext(Dispatchers.IO) {
                    normalizedStore.readDirectoryProof(
                        identity = book,
                        packageSha256 = captured.active.packageInfo.packageSha256,
                        grantFingerprint = grantFingerprint,
                        credentialPartition = partition,
                    )
                }
                if (persisted != null && persisted.bookIdentity == book && persisted.chapters.any { it == chapter }) {
                    captured.admit()
                    val restored = try {
                        captured.client.restoreDirectoryEvidence(book.remoteBookId, persisted, captured.lease) {
                            captured.admit()
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        false
                    }
                    if (restored) {
                        synchronized(nativeDirectories) {
                            val existing = nativeDirectories[book]
                            if (existing == null || !hasRequiredDirectoryEvidence(existing.first, book)) {
                                directoryGenerations[book] = (directoryGenerations[book] ?: 0L) + 1L
                                nativeDirectories[book] = captured to persisted
                            }
                        }
                        return@nativeProjection
                    }
                }
            }
            val directory = withNativeDirectoryRequest(book) {
                val fetched = withContext(Dispatchers.IO) { captured.client.directory(book.remoteBookId, offlineOnly = false) }
                captured.admit()
                if (fetched.bookIdentity != book) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
                recordNativeDirectory(fetched)
                fetched
            }
            if (directory.chapters.none { it == chapter }) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        }
    }

    private suspend fun acceptAccount(captured: Captured, observation: SourceAccountObservation) {
        val accountId = observation.accountId
        var promoted = false
        if (observation.state == "authenticated" && accountId != null) withContext(Dispatchers.IO) {
            SourceGatewayFactory.withSourcePublication(context) {
                val store = (context.applicationContext as? TsuyomiApplication)?.sourceCredentials
                    ?: org.tsuyomi.core.security.SourceCredentialStore(context)
                store.withMutation {
                    captured.admit()
                    val packageInfo = captured.active.packageInfo
                    if (SourceGatewayFactory.observeDurableAccount(context, packageInfo, accountId)) {
                        val oldRevision = captured.revisions
                        val newRevision = try {
                            revisions(packageInfo)
                        } catch (_: CredentialStorageException) {
                            throw CancellationException("Source owner retired")
                        }
                        val newOwner = try {
                            SourceGatewayFactory.durableOwner(context, packageInfo)
                        } catch (_: CredentialStorageException) {
                            throw CancellationException("Source owner retired")
                        }
                        val newAlignment = try {
                            SourceGatewayFactory.mirrorAlignment(context, packageInfo)
                        } catch (_: CredentialStorageException) {
                            throw CancellationException("Source owner retired")
                        }
                        captured.revisions = newRevision
                        captured.durableOwner = newOwner
                        captured.mirrorAlignment = newAlignment
                        captured.authority = captured.authority?.copy(
                            credentialRevision = newRevision,
                            durableOwner = newOwner,
                            mirrorAlignment = newAlignment,
                        )
                        sessions.clientFor(captured.active)?.rebindPromotedRevision(oldRevision, newRevision)
                        promoted = true
                    }
                    captured.admit()
                }
            }
        }
        val refreshedOwner = if (observation.state == "authenticated" && captured.authority != null) {
            withContext(Dispatchers.IO) {
                try {
                    SourceGatewayFactory.durableOwner(context, captured.active.packageInfo)
                } catch (_: CredentialStorageException) {
                    throw CancellationException("Source owner retired")
                }
            }
        } else null
        accountObservation = observation.takeIf { it.state == "authenticated" }
        val proof = captured.authority?.takeIf { observation.state == "authenticated" }?.let {
            val owner = requireNotNull(refreshedOwner)
            if (accountId == null && owner != captured.durableOwner) throw CancellationException("Source owner retired")
            it.copy(accountId = accountId, durableOwner = owner)
        }
        if (promoted && captured.authority != null) {
            visibleAuthority = captured.authority
        }
        if (statusAuthority != proof) authorityGeneration++
        if (statusAuthority != proof) favoriteTargetObservation = null
        if (statusAuthority != null && statusAuthority != proof) {
            favoriteSnapshotBooks = emptyList(); historySnapshotItems = emptyList(); favoriteSnapshotObservedAt = null; historySnapshotObservedAt = null
            favoriteSnapshotRevisions = emptyMap()
            favoriteSnapshotAuthority = null; favoriteSnapshotCookieAdmission = null
            historySnapshotAuthority = null; historySnapshotCookieAdmission = null
            historyImportPublication = null
            pendingHistoryAdoptConfirmation = null
        }
        captured.authenticatedAuthority = proof
        statusAuthority = proof
        accountName = observation.displayName
        accountState = observation.state
        authenticated = observation.state == "authenticated"
    }

    private suspend fun freshAccount(captured: Captured, allowReadVerification: Boolean = false,
        cookieCustody: ProtectedSourceCookieCustody? = null): SourceAccountObservation {
        val trace = SourceReadTrace.current()
        trace?.begin(SourceReadTrace.Stage.ACCOUNT_PREREQUISITE)
        val observation = withContext(Dispatchers.IO) {
            accountObservation?.let { captured.client.reuseAccountObservationV1(captured.lease, it, cookieCustody) }
                ?: captured.client.accountStatusV1(captured.lease, allowReadVerification, cookieCustody)
        }
        captured.admit()
        cookieCustody?.admit()
        trace?.begin(SourceReadTrace.Stage.ACCOUNT_PUBLICATION)
        acceptAccount(captured, observation)
        trace?.pass(SourceReadTrace.Stage.ACCOUNT_PUBLICATION)
        trace?.begin(SourceReadTrace.Stage.ACCOUNT_PREREQUISITE)
        if (!authenticated || captured.authority == null) throw SourceProjectionException(SourceFailureCodeV1.LOGIN_REQUIRED)
        trace?.pass(SourceReadTrace.Stage.ACCOUNT_PREREQUISITE)
        return observation
    }

    private suspend fun action(failureCode: String? = null, recoverySurface: String? = null, recoveryOwnerId: String? = null,
        mutation: Boolean = false, favoritesPull: Boolean = false,
        block: suspend () -> Unit) {
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        val previous = operationJob
        val serial = ++operationSerial
        operationJob = job
        operationSourceId = sessions.active()?.packageInfo?.manifest?.sourceId?.value
        operationIsPull = favoritesPull
        operationIsMutation = mutation
        operationIsHome = recoverySurface == "home"
        activeHomeAppendOwner = null
        activeFavoritesReadOwner = recoveryOwnerId.takeIf { recoverySurface == "favorites" }
        if (previous !== job) {
            // Invalidate a superseded query before a quick tab round-trip can borrow its cursor.
            // Explicit viewport departure already released the operation slot.
            if (recoverySurface == "home" && previous != null) {
                pendingHomeReadRetry?.takeIf { it.append }?.let { retireHomeTraversal(it.continuation) }
            }
            previous?.cancel()
        }
        working = true
        failure = null
        cookieMetadataRequirement = null
        cookieMetadataPromptVisible = false
        cookieMetadataProviderUnsupported = false
        pendingHomeReadRetry = null
        pendingFavoritesRetry = null
        pendingHistoryRetry = null
        readFailureOwner = null
        clearReadVerification()
        verificationNavigationBlocked = false
        receipt = null
        try {
            val traceOperation = when (recoverySurface) {
                "account" -> SourceReadTrace.Operation.ACCOUNT
                "favorites" -> SourceReadTrace.Operation.FAVORITES
                "history" -> SourceReadTrace.Operation.HISTORY
                "home" -> SourceReadTrace.Operation.HOME
                else -> null
            }
            // Capture the actual controller job above, outside the diagnostic coroutine scope.
            if (traceOperation == null) block() else SourceReadTrace.operation(traceOperation) {
                try { block() }
                catch (error: SourceProjectionException) {
                    SourceReadTrace.current()?.failure(SourceReadTrace.sourceReason(error.code.wireValue))
                    throw error
                }
            }
        }
        catch (retired: SourceOptionRetired) {
            if (serial == operationSerial) failure = retired.reason
        }
        catch (cancelled: CancellationException) {
            if (serial == operationSerial) failure = failureCode ?: "cancelled"
            throw cancelled
        }
        catch (_: HostCookieMetadataRequiredException) {
            if (serial == operationSerial) requireCookieMetadataCompletion(recoverySurface, recoveryOwnerId)
        }
        catch (error: HostNetworkException) { if (serial == operationSerial) failure = failureCode ?: "network:${error.error.name}" }
        catch (error: SourceProjectionException) {
            if (serial == operationSerial) {
                failure = failureCode ?: error.code.wireValue
                if (favoritesPull && error.code == SourceFailureCodeV1.LOGIN_REQUIRED) {
                    // This protected read contradicts the live preflight. Retire queued intents
                    // and reusable account evidence, not the saved session or display membership.
                    authorityGeneration++
                    statusAuthority = null
                    accountObservation = null
                    authenticated = false
                    accountName = null
                    accountState = null
                }
                verificationNavigationBlocked = recoverySurface == null ||
                    (error.code == SourceFailureCodeV1.VERIFICATION_REQUIRED && (error.readVerification == null || recoveryOwnerId == null))
                if (recoverySurface != null && recoveryOwnerId != null)
                    error.readVerification?.let { readRecovery = ReadRecovery(recoverySurface, recoveryOwnerId, it,
                        pendingHomeReadRetry.takeIf { recoverySurface == "home" },
                        pendingFavoritesRetry.takeIf { recoverySurface == "favorites" },
                        pendingHistoryRetry.takeIf { recoverySurface == "history" }) }
            }
        }
        catch (error: SourceException) {
            if (serial == operationSerial) failure = failureCode ?: when (error.code) {
                SourceErrorCode.NETWORK_TIMEOUT -> "network:TIMEOUT"
                SourceErrorCode.NETWORK_OFFLINE -> "network:OFFLINE"
                SourceErrorCode.NETWORK_REDIRECT_DISALLOWED -> "network:REDIRECT_DISALLOWED"
                SourceErrorCode.NETWORK_RESPONSE_TOO_LARGE -> "network:RESPONSE_LIMIT"
                SourceErrorCode.ORIGIN_NOT_GRANTED -> "network:DISALLOWED_ORIGIN"
                else -> "source-failure"
            }
        }
        catch (_: Exception) { if (serial == operationSerial) failure = failureCode ?: "source-failure" }
        finally {
            if (serial == operationSerial) finishAction(recoverySurface, recoveryOwnerId)
        }
    }

    private fun finishAction(recoverySurface: String?, recoveryOwnerId: String?) {
        if (failure != null) historyImportPublication = null
        if (failure != null) pendingHistoryAdoptConfirmation = null
        if (failure != null && recoverySurface != null && recoveryOwnerId != null)
            readFailureOwner = recoverySurface to recoveryOwnerId
        if (failure != null && recoverySurface == null) verificationNavigationBlocked = true
        if (recoverySurface == "home") {
            if (pendingHomeReadRetry != null) homeAppendFailure = failure != null && pendingHomeReadRetry?.append == true && homeRead != null
            else if (failure == null || homeRead == null) homeAppendFailure = false
            val failedSelection = if (failure != null && !homeAppendFailure) homeActiveFilterSelections ?: homeFailedFilterSelections else null
            homeFailedFilterSelections = failedSelection
            homeActiveFilterSelections = null
            homeAppending = false
            homeTabs[homePrimary.orEmpty()]?.let { tab ->
                tab.failure = failure; tab.appendFailure = homeAppendFailure; tab.failedFilterSelections = failedSelection
            }
        }
        pendingHomeReadRetry = null
        pendingFavoritesRetry = null
        pendingHistoryRetry = null
        working = false
        activeFavoritesReadOwner = null
        activeHomeAppendOwner = null
        operationJob = null
    }

    /** Release the foreground slot now. The committed SDK continuation still serializes physical reads. */
    fun leaveHomeViewport(entryId: String) {
        if (activeHomeAppendOwner != entryId || !homeAppending) return
        val job = operationJob ?: return
        operationSerial++
        finishAction("home", entryId)
        job.cancel()
    }

    suspend fun loadHome(append: Boolean = false, selected: Map<String, String>? = null, recoveryOwnerId: String? = null) {
        if (!append) retryVisibleCovers()
        readHome(append, selected ?: if (!append) homePendingSelections else null, recoveryOwnerId = recoveryOwnerId)
    }

    /** Check before action: an obsolete viewport must not cancel the current foreground operation. */
    suspend fun appendHomeIfCurrent(page: SourceHomePageV2, recoveryOwnerId: String, retry: Boolean = false) {
        if (working || home !== page || page.complete || page.nextCursor == null) return
        if (retry) {
            if (!homeAppendFailure || failure == null) return
            // A switch may park this tab before cancellation completes. The user already accepted retry.
            homeTabs[homePrimary.orEmpty()]?.let { it.failure = null; it.appendFailure = false }
        } else if (failure != null) return
        readHome(append = true, selected = page.selectedFilters, recoveryOwnerId = recoveryOwnerId, viewportAppend = true)
    }

    /** Navigation survives a cold tab's loading/failure; only the active tab may own mounted content. */
    suspend fun selectHomePrimary(value: String, recoveryOwnerId: String? = null,
        expectedNavigation: SourceHomePageV2? = homeNavigation) {
        val navigation = expectedNavigation?.takeIf { homeNavigation === it } ?: return
        val primary = navigation.filters.firstOrNull() ?: return
        if (primary.options.none { it.value == value } || value == homePrimary) return
        val selected = resetHomeSelection(home ?: navigation, primary.id, value)
        if (working && operationIsHome && home == null) homePrimary?.let { key ->
            homeTabs[key]?.takeIf { it.page == null }?.failure = "cancelled"
        }
        homePrimary = value
        home = null
        homeRead = null
        homePendingSelections = homeTabs[value]?.selected ?: selected
        clearHomeFilterStatus()
        val cached = homeTabs[value]
        if (cached == null) {
            homeTabs[value] = HomeTab(selected)
            trimHomeTabs()
        }
        if (cached != null && (cached.page != null || cached.failure != null)) {
            action(recoverySurface = "home", recoveryOwnerId = recoveryOwnerId) {
                val serial = operationSerial
                val captured = capture(homeLease = true)
                if (captured.homeEvidence() != homeEvidence) throw CancellationException("Home tab authority retired")
                val job = currentCoroutineContext()[kotlinx.coroutines.Job]
                captured.admit()
                val session = sessions.clientFor(captured.active) ?: throw CancellationException("Home source retired")
                if (!sessions.performWithCurrentClient(captured.active, session) {
                    job?.ensureActive()
                    if (session.projections !== captured.client || serial != operationSerial || homePrimary != value ||
                        captured.retirement != retirement) throw CancellationException("Home tab replaced")
                    homeRead = cached.read
                    home = cached.page
                    cached.page?.let { homeNavigation = it }
                    homePendingSelections = cached.selected
                    verificationNavigationBlocked = cached.failure == "verification-required"
                    failure = cached.failure
                    homeAppendFailure = cached.appendFailure
                    homeFailedFilterSelections = cached.failedFilterSelections
                    cached.page?.let { admitted ->
                        preferences.edit { putString(navigation.sourceId, JSONObject(admitted.selectedFilters).toString()) }
                    }
                }) throw CancellationException("Home source retired")
            }
        } else {
            readHome(false, homePendingSelections, navigation.sourceId to primary.id, recoveryOwnerId)
        }
    }

    private fun resetHomeSelection(page: SourceHomePageV2, filterId: String, value: String): Map<String, String> {
        val selected = (page.selectedFilters + (filterId to value)).toMutableMap()
        val reset = mutableSetOf<String>()
        fun applyResets(id: String) {
            page.filters.single { it.id == id }.resetFilters.forEach { target ->
                if (reset.add(target)) {
                    selected[target] = page.filters.single { it.id == target }.defaultValue
                    applyResets(target)
                }
            }
        }
        val filter = page.filters.single { it.id == filterId }
        if (value != (page.selectedFilters[filterId] ?: filter.defaultValue)) applyResets(filterId)
        return selected
    }

    suspend fun selectHomeFilter(page: SourceHomePageV2, filterId: String, value: String, recoveryOwnerId: String? = null) {
        if (home !== page) return
        if (page.filters.firstOrNull()?.id == filterId) {
            selectHomePrimary(value, recoveryOwnerId)
            return
        }
        val selected = resetHomeSelection(page, filterId, value)
        readHome(false, selected, page.sourceId to filterId, recoveryOwnerId)
    }

    private suspend fun readHome(append: Boolean, selected: Map<String, String>?, selectedFilter: Pair<String, String>? = null,
        recoveryOwnerId: String? = null, renewalRetry: HomeReadRetry? = null, viewportAppend: Boolean = false,
    ) = action(recoverySurface = "home", recoveryOwnerId = recoveryOwnerId) {
        if (viewportAppend) activeHomeAppendOwner = recoveryOwnerId
        homeAppendFailure = false
        homeAppending = append
        homeActiveFilterSelections = if (!append) selected else null
        if (!append) homeFailedFilterSelections = null
        val serial = operationSerial
        val previous = homeRead
        val evidence = homeEvidence
        val previousPages = homeTabs[homePrimary.orEmpty()]?.pages ?: 0
        if (append && renewalRetry == null && (previous == null || home == null)) throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
        if (append && renewalRetry == null && selected != null && selected != home?.selectedFilters) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        val captured = capture(homeLease = true)
        val sourceId = captured.active.packageInfo.manifest.sourceId.value
        if (selectedFilter != null && selectedFilter.first != sourceId) throw CancellationException("Home selection source retired")
        val generation = ++homeGeneration
        val job = currentCoroutineContext()[kotlinx.coroutines.Job]
        suspend fun admitCurrent() {
            captured.admit()
            currentCoroutineContext().ensureActive()
            if (serial != operationSerial || generation != homeGeneration || captured.retirement != retirement) throw CancellationException("Home query replaced")
        }
        val admitted = captured.homeEvidence()
        val sameProof = evidence == admitted
        val selectionPage = (home ?: homeNavigation).takeIf { sameProof && renewalRetry == null }
        if (append && renewalRetry == null && (!sameProof || home?.sourceId != sourceId)) throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
        if (boundSource != sourceId || evidence != null && !sameProof) {
            home = null; homeRead = null; homeNavigation = null; homePrimary = null; homeEvidence = null; boundSource = sourceId
            homeFailedFilterSelections = null
            clearHomeCache()
        }
        if (selected != null && selected.size > 16) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        val coldSavedFilters = !append && renewalRetry == null && selected == null && home?.takeIf { it.sourceId == sourceId } == null
        val savedChoice = if (coldSavedFilters) savedFilters(sourceId) else emptyMap()
        val filters = selected?.toMap() ?: home?.takeIf { it.sourceId == sourceId }?.selectedFilters ?: savedChoice
        if (filters.size > 16) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
        var advancingPrevious = false
        val previousPage = if (append) renewalRetry?.previousPage ?: home else null
        suspend fun readPhysical(traversal: SourceHomeTraversal, activeFilters: Map<String, String>,
            consumesPrevious: Boolean = false): SourceHomePageV2 {
            admitCurrent()
            // Recovery retains only the selected request, never an unrelated default-page probe.
            pendingHomeReadRetry = HomeReadRetry(append, activeFilters,
                if (consumesPrevious) previous else captured.client.homeContinuationV2(traversal), previousPage, selectedFilter)
            val page = withContext(Dispatchers.IO) {
                if (consumesPrevious) advancingPrevious = true
                captured.client.homePageV2(traversal)
            }
            admitCurrent()
            return page
        }
        try {
            admitCurrent()
            var activeTraversal = if (renewalRetry != null) {
                captured.client.renewHomeV2(captured.lease, renewalRetry.continuation,
                    renewalRetry.renewalVerification ?: throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED))
            } else captured.client.beginHomeV2(captured.lease, filters, if (append) previous else null)
            if (append && renewalRetry == null && filters != home?.selectedFilters) throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            admitCurrent()
            val page = try {
                readPhysical(activeTraversal, filters, consumesPrevious = append && renewalRetry == null)
            } catch (loginRequired: SourceProjectionException) {
                // A saved login-gated filter (e.g. ESJZone 日轻 from an earlier logged-in session)
                // must not trap an unauthenticated user out of the source's public default Home.
                if (!coldSavedFilters || savedChoice.isEmpty() || loginRequired.code != SourceFailureCodeV1.LOGIN_REQUIRED) {
                    throw loginRequired
                }
                activeTraversal = captured.client.beginHomeV2(captured.lease, emptyMap())
                admitCurrent()
                readPhysical(activeTraversal, emptyMap(), consumesPrevious = false)
            }
            if (renewalRetry == null && selectedFilter?.second == "tag") {
                val option = selectionPage?.filters?.singleOrNull { it.id == "tag" }?.options
                    ?.singleOrNull { it.value == filters["tag"] }
                if (option != null && option.value.isNotBlank() && option.value != "all") {
                    tagUsage.recordSelection(sourceId, option.label)
                    admitCurrent()
                }
            }
            val knownCovers = if (sameProof) homeTabs.values.asSequence().mapNotNull { it.page }
                .flatMap { it.sections.asSequence() }.flatMap { it.items.asSequence() }
                .map { it.summary }.filter { it.coverUrl != null }.associateBy { it.identity } else emptyMap()
            val enrichedPage = if (knownCovers.isEmpty()) page else page.copy(sections = page.sections.map { section ->
                section.copy(items = section.items.map { item ->
                    val known = knownCovers[item.summary.identity]
                    if (item.summary.coverUrl == null && known != null) item.copy(summary = item.summary.copy(
                        coverUrl = known.coverUrl, coverPurpose = known.coverPurpose)) else item
                })
            })
            val owner = withContext(Dispatchers.IO) { normalizedAuthority(captured.active) }
            val coveredPage = withContext(Dispatchers.IO) {
                enrichedPage.copy(sections = enrichedPage.sections.map { section ->
                    section.copy(items = section.items.map { item ->
                        item.copy(summary = normalizedStore.bookWithPersistedCover(item.summary, owner))
                    })
                })
            }
            admitCurrent()
            val next = if (append) mergeHome(previousPage, coveredPage) else coveredPage
            val position = if (next.complete) null else captured.client.homeContinuationV2(activeTraversal)
            val session = sessions.clientFor(captured.active) ?: throw CancellationException("Home source retired")
            if (session.projections !== captured.client || !sessions.performWithCurrentClient(captured.active, session) {
                job?.ensureActive()
                if (serial != operationSerial || generation != homeGeneration || captured.retirement != retirement) throw CancellationException("Home publication retired")
                // No suspension between final admission, saved choice and mounted Home.
                preferences.edit { putString(sourceId, JSONObject(page.selectedFilters).toString()) }
                homeRead = position
                home = next
                homeNavigation = next
                homeEvidence = admitted
                homePrimary = next.filters.firstOrNull()?.let { next.selectedFilters[it.id] ?: it.defaultValue }
                homePendingSelections = next.selectedFilters
                homeActiveFilterSelections = null
                homeFailedFilterSelections = null
                homeTabs[homePrimary.orEmpty()] = HomeTab(next.selectedFilters, next, position, pages = if (append) previousPages + 1 else 1)
                trimHomeTabs()
            }) throw CancellationException("Home source retired")
        } catch (cancelled: CancellationException) {
            // Departure invalidates the serial before cancelling. Only the current traversal
            // can retire its cursor here; query replacement already did so at dispatch.
            if (serial != operationSerial || retirement != captured.retirement) throw cancelled
            if (advancingPrevious) retireHomeTraversal(previous)
            // A live caller with retired cursor authority gets explicit refresh recovery, never page 1.
            currentCoroutineContext().ensureActive()
            if (append) {
                if (!advancingPrevious) retireHomeTraversal(previous)
                throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
            }
            throw cancelled
        } catch (expired: SourceProjectionException) {
            if (serial != operationSerial || retirement != captured.retirement) throw expired
            if (append && expired.code in setOf(SourceFailureCodeV1.INVALID_INPUT,
                    SourceFailureCodeV1.SESSION_EXPIRED, SourceFailureCodeV1.CURSOR_EXPIRED,
                    SourceFailureCodeV1.CANCELLED, SourceFailureCodeV1.INCOMPLETE, SourceFailureCodeV1.CAPPED)) retireHomeTraversal(previous)
            if (append && (expired.code == SourceFailureCodeV1.INVALID_INPUT || expired.code == SourceFailureCodeV1.CANCELLED))
                throw SourceProjectionException(SourceFailureCodeV1.CURSOR_EXPIRED)
            throw expired
        }
    }

    private fun retireHomeTraversal(previous: SourceHomeContinuation?) {
        if (previous == null) return
        if (homeRead === previous) homeRead = null
        homeTabs.values.forEach { if (it.read === previous) it.read = null }
    }

    private fun savedFilters(sourceId: String): Map<String, String> {
        val json = preferences.getString(sourceId, null) ?: return emptyMap()
        return try {
            JSONObject(json).let { obj -> obj.keys().asSequence().associateWith { key ->
                obj.get(key) as? String ?: throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
            } }
        } catch (error: SourceProjectionException) { throw error }
        catch (_: Exception) { throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT) }
    }

    private fun mergeHome(previous: SourceHomePageV2?, next: SourceHomePageV2): SourceHomePageV2 {
        if (previous == null) return next
        val sections = previous.sections.map { section ->
            val incoming = next.sections.firstOrNull { it.id == section.id }
            if (incoming == null) section else incoming.copy(items = (section.items + incoming.items).distinctBy { it.summary.identity })
        } + next.sections.filter { incoming -> previous.sections.none { it.id == incoming.id } }
        if (sections.sumOf { it.items.size } > 2000) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        if (!next.complete) {
            val known = buildSet { previous.sections.forEach { section -> section.items.forEach { add(it.summary.identity) } } }
            if (next.sections.none { section -> section.items.any { it.summary.identity !in known } })
                throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        }
        return next.copy(sections = sections)
    }

    suspend fun checkAccount(recoveryOwnerId: String? = null) = action(recoverySurface = "account", recoveryOwnerId = recoveryOwnerId) {
        val captured = capture()
        captured.client.requireProtectedCookieMetadata()
        loadFavoriteWritePermissions(captured)
        val observation = withContext(Dispatchers.IO) { captured.client.accountStatusV1(captured.lease, allowReadVerification = recoveryOwnerId != null) }
        captured.admit()
        val trace = SourceReadTrace.current()
        trace?.begin(SourceReadTrace.Stage.ACCOUNT_PUBLICATION)
        acceptAccount(captured, observation)
        trace?.pass(SourceReadTrace.Stage.ACCOUNT_PUBLICATION)
    }

    private suspend fun loadFavoriteWritePermissions(captured: Captured) {
        val packageInfo = captured.active.packageInfo
        val policy = withContext(Dispatchers.IO) { library.sourceRemotePolicy(captured.lease.sourceId) }
        captured.admit()
        favoriteWritePermissions = policy?.takeIf {
            it.trustedPublisherFingerprint == packageInfo.publisherFingerprint &&
                it.capabilitySetFingerprint == captured.lease.effectiveGrantFingerprint
        }
    }


    suspend fun shouldAutoRefreshFavorites(packageInfo: VerifiedHxpPackage): Boolean {
        if (packageInfo.sourcePolicy?.favorites == null) return false
        val isOnline = isOnlineCheck()
        if (!isOnline) return false
        val sourceId = packageInfo.manifest.sourceId.value
        val policy = withContext(Dispatchers.IO) { library.sourceRemotePolicy(sourceId) }
        if (policy?.sourceEnabled == false || policy?.favoritesPullEnabled == false) return false
        val (ownerGeneration, durableOwner) = withContext(Dispatchers.IO) {
            try {
                val generation = SourceGatewayFactory.ownerGeneration(context, packageInfo)
                val owner = if (generation != null) SourceGatewayFactory.durableOwner(context, packageInfo) else null
                generation to owner
            } catch (_: CredentialStorageException) {
                null to null
            }
        }
        val (mountedObservedAt, mountedComplete) = withContext(Dispatchers.Main.immediate) {
            val matchesMounted = sessions.active()?.packageInfo?.let {
                it.manifest.sourceId.value == sourceId &&
                    it.packageSha256 == packageInfo.packageSha256 &&
                    it.effectiveGrantFingerprint == packageInfo.effectiveGrantFingerprint
            } == true && favoriteSnapshotAuthority?.sourceId == sourceId
            if (matchesMounted) favoritesObservedAt to favoritesCompleteForDisplay else null to false
        }
        val fetchedAt = mountedObservedAt?.toEpochMilli()
            ?: durableOwner?.let { owner ->
                withContext(Dispatchers.IO) { library.mirrorSnapshotUpdatedAt(sourceId, owner)?.toEpochMilli() }
            }
        val isComplete = if (mountedObservedAt != null) {
            mountedComplete
        } else if (ownerGeneration != null && fetchedAt != null) {
            retainedFavoriteShelf(packageInfo)?.complete == true
        } else {
            false
        }
        return evaluateFreshness(
            fetchedAtEpochMillis = fetchedAt,
            nowEpochMillis = clockEpochMillis(),
            thresholdMillis = FOLDER_FRESHNESS_MILLIS,
            isOnline = isOnline,
            manualRefresh = false,
            requiresVerificationOrUid = ownerGeneration == null,
            isCompleteSnapshot = isComplete,
        ) == FreshnessDecision.STALE_FETCH
    }

    private suspend fun favoritesRequestKey(): SourceRequestKey? {
        val active = sessions.active() ?: return null
        val packageInfo = active.packageInfo
        val sourceId = packageInfo.manifest.sourceId.value
        val identity = withContext(Dispatchers.IO) {
            try {
                val ownerGeneration = SourceGatewayFactory.ownerGeneration(context, packageInfo) ?: return@withContext null
                val durableOwner = SourceGatewayFactory.durableOwner(context, packageInfo)
                val credentialRevision = SourceGatewayFactory.credentialStorageRevision(context, packageInfo)
                val options = library.sourceRemotePolicy(sourceId)
                val scopedGeneration = buildString {
                    append(ownerGeneration)
                    append('\u0000')
                    append(active.ownerGeneration)
                    append('\u0000')
                    append(packageInfo.packageSha256)
                    append('\u0000')
                    append(options?.sourceEnabledRevision ?: 0L)
                    append('\u0000')
                    append(options?.favoritesPullRevision ?: 0L)
                    append('\u0000')
                    append(credentialRevision)
                }
                durableOwner to scopedGeneration
            } catch (_: CredentialStorageException) {
                null
            }
        } ?: return null
        if (sessions.active() != active) return null
        return SourceRequestKey(
            sourceId = sourceId,
            durableOwner = identity.first,
            ownerGeneration = identity.second,
            targetKey = "favorites",
            intent = SourceRequestIntent.FOLDER_PULL,
        )
    }

    suspend fun pullFavorites(
        recoveryOwnerId: String? = null,
        @Suppress("UNUSED_PARAMETER") manual: Boolean = true,
        routeCurrent: (() -> Boolean)? = null,
    ): Boolean {
        if (routeCurrent?.let { withContext(Dispatchers.Main.immediate) { it() } } == false) return false
        if (!isOnlineCheck()) {
            withContext(Dispatchers.Main.immediate) {
                if (routeCurrent?.invoke() == false) return@withContext
                if (!operationIsMutation) {
                    operationJob?.cancel()
                    operationJob = null
                }
                operationSerial++
                failure = "network:OFFLINE"
                readFailureOwner = recoveryOwnerId?.let { "favorites" to it }
                clearReadVerification()
                verificationNavigationBlocked = false
                cookieMetadataRequirement = null
                cookieMetadataPromptVisible = false
                cookieMetadataProviderUnsupported = false
                pendingFavoritesRetry = null
                activeFavoritesReadOwner = null
                working = false
                receipt = null
            }
            return false
        }
        val key = favoritesRequestKey()
            ?: return withContext(Dispatchers.Main.immediate) {
                val expectedOperation = operationSerial + 1
                readFavorites(recoveryOwnerId, routeCurrent = routeCurrent)
                favoriteSnapshotOperation == expectedOperation && hasCurrentFavoriteSnapshot()
            }
        val (preActive, preRetirement, preOperationSerial) = withContext(Dispatchers.Main.immediate) {
            Triple(sessions.active(), retirement, operationSerial)
        }
        suspend fun attributeCoalescedFailure() {
            if (recoveryOwnerId == null) return
            withContext(Dispatchers.Main.immediate) {
                if (routeCurrent?.invoke() == false) return@withContext
                if (failure != null &&
                    retirement == preRetirement &&
                    sessions.active() == preActive &&
                    operationSerial > preOperationSerial &&
                    operationSourceId == key.sourceId &&
                    operationIsPull
                ) {
                    readFailureOwner = "favorites" to recoveryOwnerId
                    readRecovery?.takeIf { it.surface == "favorites" && it.ownerId != recoveryOwnerId }?.let { existing ->
                        readRecovery = ReadRecovery(
                            existing.surface,
                            recoveryOwnerId,
                            existing.capability,
                            existing.homeRetry,
                            existing.favoritesRetry,
                            existing.historyRetry,
                        )
                    }
                    cookieMetadataRequirement?.takeIf {
                        it.operation == "favorites.read" && it.ownerId != recoveryOwnerId
                    }?.let { existing ->
                        cookieMetadataRequirement = CookieMetadataRequirement(
                            existing.active,
                            existing.client,
                            existing.operation,
                            recoveryOwnerId,
                            existing.favoriteRevisions,
                        )
                    }
                }
            }
        }
        val sharedResult = try {
            folderCoalescer.coalesce(key) {
                val expectedOperation = operationSerial + 1
                readFavorites(recoveryOwnerId, routeCurrent = null)
                favoriteSnapshotOperation == expectedOperation && hasCurrentFavoriteSnapshot()
            }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            if (cancelled is SourceOptionRetired || cancelled.isCoalescedOwnerRetired()) {
                attributeCoalescedFailure()
            }
            return false
        }
        if (routeCurrent?.let { withContext(Dispatchers.Main.immediate) { it() } } == false) return false
        if (!sharedResult) attributeCoalescedFailure()
        return sharedResult
    }

    private suspend fun readFavorites(recoveryOwnerId: String?, retry: ListReadRetry<SourceFavoriteItemV1>? = null,
        routeCurrent: (() -> Boolean)? = null) =
        action(recoverySurface = "favorites", recoveryOwnerId = recoveryOwnerId, favoritesPull = true) {
        val captured = capture()
        try { pullFavorites(captured, allowReadVerification = recoveryOwnerId != null, renewalRetry = retry, routeCurrent = routeCurrent) }
        catch (_: HostCookieMetadataRequiredException) {
            captured.admit()
            requireCookieMetadataCompletion("favorites", recoveryOwnerId, captured.sourceEnabledRevision to captured.favoritesPullRevision)
            return@action
        }
        if (favoritesCompleteForDisplay && reconcileFavoriteRecords(captured) != 0)
            receipt = context.getString(R.string.modern_source_favorite_reconciled)
    }

    private suspend fun pullFavorites(captured: Captured, allowReadVerification: Boolean = false,
        cookieCustody: ProtectedSourceCookieCustody? = null, renewalRetry: ListReadRetry<SourceFavoriteItemV1>? = null,
        targetBookId: String? = null, routeCurrent: (() -> Boolean)? = null) {
        val trace = SourceReadTrace.current()
        val publicationOperation = operationSerial
        captured.favoritesPullRequired = true
        suspend fun admitPull() {
            if (routeCurrent?.let { withContext(Dispatchers.Main.immediate) { it() } } == false)
                throw CancellationException("Favorites route retired")
            val options = withContext(Dispatchers.IO) { library.sourceRemotePolicy(captured.lease.sourceId) }
            if (options?.sourceEnabled == false || (options?.sourceEnabledRevision ?: 0L) != captured.sourceEnabledRevision)
                throw SourceOptionRetired("source-disabled")
            renewalRetry?.favoritesOptions?.let { (sourceRevision, pullRevision) ->
                if (sourceRevision != captured.sourceEnabledRevision) throw SourceOptionRetired("source-disabled")
                if (pullRevision != captured.favoritesPullRevision) throw SourceOptionRetired("favorites-pull-disabled")
            }
            if (options?.favoritesPullEnabled == false ||
                (options?.favoritesPullRevision ?: 0L) != captured.favoritesPullRevision)
                throw SourceOptionRetired("favorites-pull-disabled")
            captured.admit()
        }
        admitPull()
        captured.favoriteRecoveryRecords = renewalRetry?.favoriteRecoveryRecords ?: withContext(Dispatchers.IO) {
            library.unresolvedReconciliationsForSource(captured.lease.sourceId, durableOwner(captured))
                .filter { targetBookId == null || it.remoteBookId == targetBookId }
        }
        captured.client.requireProtectedCookieMetadata()
        loadFavoriteWritePermissions(captured)
        val favoriteTargets = buildSet {
            if (targetBookId != null) add(targetBookId)
            else for (record in captured.favoriteRecoveryRecords) {
                if (record.operation.equals("ADD", ignoreCase = true) || record.operation.equals("REMOVE", ignoreCase = true)) add(record.remoteBookId)
            }
        }
        val generation = ++readGeneration
        val traversal = if (renewalRetry == null) captured.client.beginFavoritesV1(captured.lease,
            cookieCustody = cookieCustody, allowReadVerification = allowReadVerification, favoriteTargets = favoriteTargets) else
            captured.client.renewListV1(captured.lease, renewalRetry.traversal, requireNotNull(renewalRetry.verification))
        val items = renewalRetry?.items?.toMutableList() ?: mutableListOf()
        var normalizedBytes = renewalRetry?.normalizedBytes ?: 0
        var membershipComplete = renewalRetry?.membershipComplete ?: true
        var complete: Boolean
        do {
            admitPull()
            if (targetBookId == null) pendingFavoritesRetry = ListReadRetry(traversal, items, normalizedBytes,
                favoriteRecoveryRecords = captured.favoriteRecoveryRecords, membershipComplete = membershipComplete,
                favoritesOptions = captured.sourceEnabledRevision to captured.favoritesPullRevision)
            val page = withContext(Dispatchers.IO) { captured.client.favoritesPageV1(traversal) }
            admitPull()
            trace?.begin(SourceReadTrace.Stage.LIST_VALIDATION)
            if (targetBookId == null) {
                items.addAll(page.items)
                membershipComplete = membershipComplete && page.membershipComplete
                normalizedBytes += page.items.sumOf { SourceSearchStore.itemBytes(it.summary) + (it.metadataRevision?.encodeToByteArray()?.size ?: 0) }
                if (items.size > 2000 || normalizedBytes > 4 * 1024 * 1024)
                    throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
            }
            complete = page.complete
            if (targetBookId != null) {
                try { captured.client.admitFavoriteTarget(traversal, targetBookId); break }
                catch (failure: SourceProjectionException) {
                    if (failure.code != SourceFailureCodeV1.INCOMPLETE) throw failure
                }
            }
        } while (!complete)
        val observation = captured.client.listAccountObservationV1(traversal)
        admitPull()
        cookieCustody?.admit()
        acceptAccount(captured, observation)
        if (complete) trace?.pass(SourceReadTrace.Stage.LIST_COMPLETE, count = items.size)
        val admitReadback: suspend () -> Unit = {
            SourceReadTrace.current()?.begin(SourceReadTrace.Stage.PUBLICATION_ADMISSION)
            admitPull()
            if (targetBookId == null) captured.client.admitListPublication(traversal)
            else captured.client.admitFavoriteTarget(traversal, targetBookId)
            captured.admit()
            admitProtectedOwner(captured, requireNotNull(captured.authenticatedAuthority))
            if (generation != readGeneration) throw CancellationException("Favorites readback retired")
            SourceReadTrace.current()?.pass(SourceReadTrace.Stage.PUBLICATION_ADMISSION)
        }
        captured.favoriteReadbackAdmission = admitReadback
        captured.favoriteTargetReadbackAdmission = { bookId ->
            admitReadback()
            captured.client.admitFavoriteTarget(traversal, bookId)
        }
        if (targetBookId != null) {
            admitReadback()
            return
        }
        captured.client.admitListPublication(traversal)
        captured.favoriteReadbackAuthority = favoriteRecordAuthority(captured, captured.client.favoriteCookieAuthority(traversal))
        if (generation != readGeneration) throw CancellationException("Favorites pull retired")
        val now = Instant.now()
        val coverOwner = withContext(Dispatchers.IO) { normalizedAuthority(captured.active) }
        val books = withContext(Dispatchers.IO) { items.map { normalizedStore.bookWithPersistedCover(it.summary, coverOwner) } }
        val mirrorAuthority = requireNotNull(captured.authenticatedAuthority).copy(
            credentialAuthorityHmac = requireNotNull(captured.favoriteReadbackAuthority))
        val allRows = membershipComplete && complete
        if (!allRows && items.isEmpty()) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        val displayAuthority = requireNotNull(captured.authority).copy(durableOwner = mirrorAuthority.durableOwner)
        val durableOwner = durableOwner(captured)
        val alignment = captured.mirrorAlignment
        var revisions = emptyMap<BookIdentity.Remote, FavoriteRevision>()
        var transient = false
        trace?.begin(SourceReadTrace.Stage.MIRROR_PUBLICATION)
        val (committed, nativeCopyAvailable) = try { SourceGatewayFactory.withSourcePublication(context) {
            // Preserve unobserved marks on positive-only pulls, in the same publication critical section.
            val retained = library.displayedProtectedFavoritesSnapshot(displayAuthority,
                mirrorAlignment = alignment, admission = admitReadback)
            val rewritten = books.mapTo(hashSetOf()) { it.identity }
            val mirrored = if (allRows || retained == null) rewritten else retained.second.books.mapTo(HashSet(rewritten)) {
                it.book.identity as BookIdentity.Remote
            }
            val baseline = retained?.third?.normalizedJson ?: if (alignment == null) library.protectedFavoritesBaseline(mirrorAuthority, admitReadback) else null
            val previous = runCatching { decodeFavoriteRevisions(observation.sourceId, baseline.orEmpty(), mirrored) }.getOrDefault(emptyMap())
            revisions = previous + compareFavoriteRevisions(previous, items)
            val normalized = encodeFavoriteRevisions(revisions)
            val merged = books.map { RemoteMirrorBookSnapshot(mergeLibraryBook(library.book(it.identity), it, now), null) }
            val nativeCopyAvailable = commitMirrorPublication(admitReadback, {
                onMirrorPublished?.invoke(observation.sourceId, rewritten,
                    if (allRows) MirrorPublication.REPLACE else MirrorPublication.MERGE)
            }) { admission ->
                library.publishProtectedMirror(RemoteMirrorReplaceRequest(observation.sourceId,
                    captured.active.packageInfo.manifest.displayName, merged, emptyList(), now,
                    durableOwner = durableOwner, membershipComplete = allRows),
                    mirrorAuthority, ProtectedSourceObservation(normalized, now.toEpochMilli()),
                    expectedSourceEnabledRevision = captured.sourceEnabledRevision,
                    expectedFavoritesPullRevision = captured.favoritesPullRevision,
                    displayAuthority = displayAuthority,
                    mirrorAlignment = alignment) {
                    admission()
                    trace?.begin(SourceReadTrace.Stage.MIRROR_PUBLICATION)
                }
            }
            requireNotNull(library.protectedMirrorSnapshot(mirrorAuthority, admitReadback)).books to nativeCopyAvailable
        } } catch (_: RemoteMirrorNeedsAlignmentException) {
            admitReadback()
            // The fresh positives are useful on this route. Do not combine them with the unaligned shelf.
            transient = true
            items.map { RemoteMirrorBookSnapshot(mergeLibraryBook(null, it.summary, now), null) } to false
        }
        trace?.pass(SourceReadTrace.Stage.MIRROR_PUBLICATION, count = books.size)
        admitReadback()
        reloadUnresolvedFavorites(captured)
        admitReadback()
        trace?.begin(SourceReadTrace.Stage.SNAPSHOT_PUBLICATION)
        favoriteSnapshotAuthority = mirrorAuthority
        favoriteSnapshotCookieAdmission = SnapshotCookieAdmission(displayAdmission = {
            if (transient && routeCurrent?.invoke() == false) throw CancellationException("Favorites route retired")
            if (sessions.active() != captured.active || retirement != captured.retirement ||
                favoriteDisplayAuthority(captured.active.packageInfo)?.copy(ownerGeneration = displayAuthority.ownerGeneration) != displayAuthority)
                throw CancellationException("Favorite shelf owner retired")
        }) {
            if (!nativeCopyAvailable) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null)
                captured.client.favoriteCookieAuthority(traversal)
            Unit
        }
        favoriteSnapshotBooks = committed.map { it.toFavoriteSummary() }
        favoriteSnapshotMembershipComplete = allRows
        favoriteSnapshotRevisions = revisions
        favoriteSnapshotObservedAt = now
        favoriteSnapshotOperation = publicationOperation
        if (allRows && favoriteTargetObservation?.operation?.let { it <= publicationOperation } == true) favoriteTargetObservation = null
        val knownTargets = knownFavorites.keys.filter { it.sourceId == observation.sourceId }
        for (identity in knownTargets) restoreKnownFavorite(identity)
        admitReadback()
        if (!transient) markLocalPublication(captured)
        trace?.pass(SourceReadTrace.Stage.SNAPSHOT_PUBLICATION, count = books.size)
    }

    // Route hydration never owns native-read working/failure state, clears recovery, or requests account HTTP.
    suspend fun restoreFavorites() {
        val active = sessions.active() ?: return
        val generation = SourceGatewayFactory.ownerGeneration(context, active.packageInfo) ?: return
        val proof = favoriteDisplayAuthority(active.packageInfo) ?: return
        val retired = retirement
        val serial = operationSerial
        // Keep the admitted shelf visible on Back. Project the fresh Room rows and decode
        // their revision markers off Main, then recheck the owner before publishing them.
        val (retained, books, revisions) = withContext(Dispatchers.IO) {
            val shelf = retainedFavoriteShelf(active.packageInfo)
            val books = shelf?.snapshot?.second?.books?.map { it.toFavoriteSummary() }.orEmpty()
            val json = shelf?.snapshot?.third?.normalizedJson.orEmpty()
            val revisions = if (json.isEmpty()) emptyMap() else runCatching {
                decodeFavoriteRevisions(proof.sourceId, json, books.mapTo(hashSetOf()) { it.identity })
            }.getOrDefault(emptyMap())
            Triple(shelf, books, revisions)
        }
        val saved = retained?.snapshot
        fun current() = sessions.active() == active && retirement == retired && operationSerial == serial &&
            SourceGatewayFactory.ownerGeneration(context, active.packageInfo) == generation && favoriteDisplayAuthority(active.packageInfo) == proof
        if (!current()) return
        if (saved == null && favoriteSnapshotAuthority != null && hasCurrentFavoriteSnapshot()) return
        val existingMount = favoriteSnapshotCookieAdmission?.takeIf {
            favoriteSnapshotAuthority == saved?.first && hasCurrentFavoriteSnapshot() &&
                favoriteSnapshotObservedAt?.toEpochMilli() == saved?.third?.observedAtEpochMilli
        }
        val mount = existingMount ?: saved?.let {
            val authority = it.first
            val historical = retained?.historical == true
            val exactCredential = authority.packageSha256 == proof.packageSha256 && authority.effectiveGrantFingerprint == proof.effectiveGrantFingerprint &&
                authority.credentialRevision == proof.credentialRevision
            val allowCopy = exactCredential && SourceGatewayFactory.withSourcePublication(context) {
                library.protectedFavoritesCopyAvailable(authority) {
                    if (!current()) throw CancellationException("Favorites display owner retired")
                }
            }
            val admitNative = if (allowCopy) restoredFavoriteCopyAdmission(active, proof, authority)
                else { { throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE) } }
            SnapshotCookieAdmission(displayAdmission = {
                if (sessions.active() != active || retirement != retired ||
                    SourceGatewayFactory.ownerGeneration(context, active.packageInfo) != generation || favoriteDisplayAuthority(active.packageInfo) != proof)
                    throw CancellationException("Favorites display owner retired")
                if (historical) admitNative()
            }, admission = admitNative)
        }
        if (!current()) return
        favoriteSnapshotAuthority = saved?.first
        favoriteSnapshotCookieAdmission = mount
        favoriteSnapshotBooks = books
        favoriteSnapshotMembershipComplete = retained?.complete == true
        favoriteSnapshotRevisions = revisions
        favoriteSnapshotObservedAt = saved?.third?.observedAtEpochMilli?.let(Instant::ofEpochMilli)
    }

    private fun RemoteMirrorBookSnapshot.toFavoriteSummary(): SourceBookSummary =
        SourceBookSummary(book.identity as BookIdentity.Remote, book.title, book.author, book.coverUrl,
            book.canonicalUrl.orEmpty(), remoteTargetId = targetId, coverPurpose = book.coverPurpose)

    private fun restoredFavoriteCopyAdmission(active: ActiveSourceSession, proof: ProtectedSourceAuthority,
        authority: ProtectedSourceAuthority): () -> Unit {
        val client = sessions.clientFor(active)?.projections
        val retired = retirement
        if (client != null) {
            try {
                val custody = client.captureFavoriteCookieCustody()
                if (authority.credentialAuthorityHmac == favoriteRecordAuthority(active.packageInfo, proof.credentialAuthorityHmac, custody?.authority)) {
                    return {
                        if (retirement != retired || sessions.active() != active || sessions.clientFor(active)?.projections !== client)
                            throw CancellationException("Favorite COPY owner retired")
                        custody?.admit()
                    }
                }
            } catch (_: HostCookieMetadataRequiredException) { /* The shelf remains display-only. */ }
            catch (_: SourceProjectionException) { /* The shelf remains display-only. */ }
            catch (_: CancellationException) { /* The shelf remains display-only. */ }
        }
        return { throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE) }
    }

    fun canCopyFavoriteShelf(): Boolean = favoriteSnapshotAuthority != null && hasCurrentFavoriteSnapshot() &&
        favoriteSnapshotCookieAdmission?.let { admitsSnapshot { it() } } == true

    suspend fun copyFavorites(selected: Set<BookIdentity.Remote>, additionalAdmission: (suspend () -> Unit)? = null): Int {
        var copied = 0
        action {
            additionalAdmission?.invoke()
            if (!canCopyFavoriteShelf()) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            val displayedAuthority = favoriteSnapshotAuthority
            val displayedAdmission = favoriteSnapshotCookieAdmission
            val displayedBooks = favoriteSnapshotBooks
            displayedAdmission?.invoke()
            val (captured, custody) = captureSavedData(SourceExtensionClient::captureFavoriteCookieCustody)
            freshAccount(captured, cookieCustody = custody)
            val currentAuthority = requireNotNull(captured.authenticatedAuthority).copy(
                credentialAuthorityHmac = favoriteRecordAuthority(captured, custody?.authority))
            val authority = displayedAuthority?.takeIf { it == currentAuthority.copy(ownerGeneration = it.ownerGeneration) }
                ?: throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            val nativeIdentity = custody != null
            val admitDisplayed = {
                if (favoriteSnapshotAuthority != displayedAuthority || favoriteSnapshotCookieAdmission !== displayedAdmission ||
                    favoriteSnapshotBooks !== displayedBooks || !hasCurrentFavoriteSnapshot()) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            }
            val admitCopy: suspend () -> Unit = {
                additionalAdmission?.invoke()
                admitSavedData(captured, custody)
                admitProtectedOwner(captured, authority)
                admitDisplayed()
                additionalAdmission?.invoke()
                admitSavedData(captured, custody)
                admitDisplayed()
            }
            admitSavedData(captured, custody)
            admitDisplayed()
            if (nativeIdentity) {
                val mounted = requireNotNull(displayedAdmission)
                val nextAdmission = { requireNotNull(custody).admit() }
                val candidateAdmission = { nextAdmission(); admitDisplayed() }
                if (mounted.copyOwnerAdmission != null) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
                mounted.copyOwnerAdmission = candidateAdmission
                try {
                    // The callback keeps its exact mounted owner/selection while probing this operation's custody.
                    admitCopy()
                    nextAdmission()
                    admitDisplayed()
                    mounted.admission = nextAdmission
                } finally {
                    if (mounted.copyOwnerAdmission === candidateAdmission) mounted.copyOwnerAdmission = null
                }
            }
            admitCopy()
            copied = SourceGatewayFactory.withSourcePublication(context) {
                commitMirrorPublication(admitCopy, { added ->
                    if (added != 0) onMirrorPublished?.invoke(authority.sourceId, selected, MirrorPublication.COPY)
                }) { admission -> library.copyProtectedMirror(authority, selected, admission) }
            }
            admitCopy()
            receipt = context.getString(R.string.modern_source_copied_count, copied)
            if (copied != 0) markLocalPublication(captured)
        }
        return copied
    }

    suspend fun pullHistory(recoveryOwnerId: String? = null) = readHistory(recoveryOwnerId)

    private suspend fun readHistory(recoveryOwnerId: String?, retry: ListReadRetry<SourceHistoryItemV1>? = null) =
        action(recoverySurface = "history", recoveryOwnerId = recoveryOwnerId) {
        historyImportPublication = null
        pendingHistoryAdoptConfirmation = null
        val trace = SourceReadTrace.current()
        val captured = capture()
        val generation = ++readGeneration
        val traversal = if (retry == null) captured.client.beginHistoryV1(captured.lease,
            allowReadVerification = recoveryOwnerId != null) else
            captured.client.renewListV1(captured.lease, retry.traversal, requireNotNull(retry.verification))
        val items = retry?.items?.toMutableList() ?: mutableListOf()
        var complete: Boolean
        do {
            captured.admit()
            pendingHistoryRetry = ListReadRetry(traversal, items)
            val page = withContext(Dispatchers.IO) { captured.client.readHistoryPageV1(traversal) }
            captured.admit()
            trace?.begin(SourceReadTrace.Stage.LIST_VALIDATION)
            items.addAll(page.items)
            if (items.size > 2000) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
            complete = page.complete
        } while (!complete)
        val observation = captured.client.listAccountObservationV1(traversal)
        captured.admit()
        acceptAccount(captured, observation)
        trace?.pass(SourceReadTrace.Stage.LIST_COMPLETE, count = items.size)
        val admitHistory: suspend () -> Unit = {
            captured.client.admitListPublication(traversal)
            captured.admit()
            admitProtectedOwner(captured, requireNotNull(captured.authenticatedAuthority))
            if (generation != readGeneration) throw CancellationException("History publication retired")
        }
        admitHistory()
        val authority = requireNotNull(captured.authenticatedAuthority).copy(
            credentialAuthorityHmac = historyRecordAuthority(captured, captured.client.historyCookieAuthority(traversal)))
        val now = Instant.now()
        val normalized = withContext(Dispatchers.IO) { encodeHistory(items) }
        SourceGatewayFactory.withSourcePublication(context) {
            library.publishProtectedHistory(authority, ProtectedSourceObservation(normalized, now.toEpochMilli()),
                expectedSourceEnabledRevision = captured.sourceEnabledRevision, admission = admitHistory)
        }
        admitHistory()
        historySnapshotAuthority = authority
        historySnapshotCookieAdmission = if (captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null) {
            SnapshotCookieAdmission { captured.client.historyCookieAuthority(traversal); Unit }
        } else null
        historySnapshotItems = items
        historySnapshotObservedAt = now
    }

    suspend fun importHistory(
        adopt: BookIdentity.Remote? = null,
        onCommittedLocalChange: suspend () -> Unit,
        confirmIfNotStrictlyLater: Boolean = false,
    ): Int {
        var imported = 0
        action {
            historyImportPublication = null
            pendingHistoryAdoptConfirmation = null
            val serial = operationSerial
            val job = currentCoroutineContext()[kotlinx.coroutines.Job]
            val displayedAuthority = historySnapshotAuthority ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            val displayedAdmission = historySnapshotCookieAdmission
            val previousCookieAdmission = displayedAdmission?.admission
            val displayedItems = historySnapshotItems
            val displayedObservedAt = historySnapshotObservedAt ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            displayedAdmission?.invoke()
            val (captured, custody) = captureSavedData(SourceExtensionClient::captureHistoryCookieCustody)
            freshAccount(captured, cookieCustody = custody)
            val authority = requireNotNull(captured.authenticatedAuthority).copy(
                credentialAuthorityHmac = historyRecordAuthority(captured, custody?.authority))
            val nativeIdentity = captured.active.packageInfo.sourcePolicy?.favorites?.writeIdentity != null
            fun ownsDisplayed(): Boolean =
                serial == operationSerial && displayedAuthority == authority && (!nativeIdentity || displayedAdmission != null) &&
                    historySnapshotAuthority == displayedAuthority && historySnapshotCookieAdmission === displayedAdmission &&
                    historySnapshotItems === displayedItems && historySnapshotObservedAt == displayedObservedAt
            val admitDisplayed = {
                if (!ownsDisplayed()) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            }
            val admitImport: suspend () -> Unit = {
                job?.ensureActive()
                admitSavedData(captured, custody)
                admitProtectedOwner(captured, authority)
                admitDisplayed()
                job?.ensureActive()
            }
            admitImport()
            // Only this exact mounted observation can adopt the operation's admitted native custody.
            if (nativeIdentity) {
                val nextAdmission = { requireNotNull(custody).admit() }
                nextAdmission()
                admitDisplayed()
                requireNotNull(displayedAdmission).admission = nextAdmission
            }
            val stored = SourceGatewayFactory.withSourcePublication(context) {
                library.protectedHistory(authority, admitImport)
            } ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            val storedItems = withContext(Dispatchers.IO) { decodeHistory(stored.normalizedJson) }
            if (stored.observedAtEpochMilli != displayedObservedAt.toEpochMilli() || storedItems != displayedItems)
                throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
            val items = if (adopt == null) displayedItems else listOf(displayedItems.singleOrNull { it.summary.identity == adopt }
                ?: throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT))
            val now = Instant.now()
            val imports = ArrayList<ProtectedHistoryImport>(items.size)
            val notListed = mutableSetOf<BookIdentity.Remote>()
            for (item in items) {
                admitImport()
                val book = item.summary.identity
                if (book.sourceId != authority.sourceId) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
                // A fresh directory belongs to this selected History row, never to another book or a retained UI cache.
                val admittedDirectory = try {
                    withContext(Dispatchers.IO) {
                        captured.client.historyDirectory(book.remoteBookId, admission = admitImport, cookieCustody = custody)
                    }
                } catch (error: CancellationException) {
                    // Cancelling the request retires operation custody, not an independently
                    // admitted History observation. Restore only its original guard, never a
                    // new capture; real Cookie changes still invalidate that original guard.
                    if (error !is SourceOptionRetired && job?.isCancelled == true &&
                        displayedAdmission != null && previousCookieAdmission != null && ownsDisplayed() &&
                        captured.retirement == retirement && sessions.active() == captured.active &&
                        sessions.clientFor(captured.active)?.projections === captured.client &&
                        !hasCurrentSnapshot(displayedAdmission) && canPublishSourceResult(authority.sourceId) &&
                        admitsSnapshot(previousCookieAdmission)) {
                        displayedAdmission.admission = previousCookieAdmission
                    }
                    throw error
                }
                val directory = admittedDirectory.directory
                admitImport()
                if (directory.bookIdentity != book) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
                if (!directory.complete) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
                if (directory.chapters.none { it.chapterId == item.chapter.chapterId }) {
                    captured.client.admitHistoryChapterAbsence(admittedDirectory, item.chapter)
                    admitImport()
                    notListed += book
                    continue
                }
                if (directory.chapters.none { chapter -> captured.client.matchesHistoryChapter(admittedDirectory, item.chapter, chapter) })
                    throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
                imports += ProtectedHistoryImport(
                    book = mergeLibraryBook(library.book(book), item.summary, now),
                    locator = ReaderLocator(DocumentIdentity(book, item.chapter.chapterId), chapterProgress = 0.0, capturedAt = now),
                    adopt = adopt != null,
                    strictlyLaterDirectoryOrder = directory.chapters.map { it.chapterId },
                    autoAdoptOnlyIfStrictlyLaterOrMissing = adopt != null && confirmIfNotStrictlyLater,
                )
            }
            // Nothing local is written until every selected row has either matched or proved exact-ID absence.
            val committed = withContext(NonCancellable) {
                val result = SourceGatewayFactory.withSourcePublication(context) {
                    admitImport()
                    library.importProtectedHistory(authority, imports, admitImport)
                }
                // The transaction has committed and its publication mutex is released. Local invalidation
                // must finish even if cancellation or owner retirement now suppresses the History receipt.
                if (result.changed) {
                    try { markLocalPublication(captured) }
                    finally { onCommittedLocalChange() }
                }
                result
            }
            admitImport()
            val outcomes = items.associate { item ->
                val book = item.summary.identity
                book to if (book in notListed) HistoryImportOutcome.NOT_LISTED else when (committed.outcomes[book]) {
                    ProtectedHistoryImportOutcome.IMPORTED -> HistoryImportOutcome.IMPORTED
                    ProtectedHistoryImportOutcome.PRESERVED -> HistoryImportOutcome.PRESERVED
                    null -> throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
                }
            }
            val result = HistoryImportResult(outcomes, adopt, committed.changed)
            val session = sessions.clientFor(captured.active) ?: throw CancellationException("History import owner retired")
            if (!sessions.performWithCurrentClient(captured.active, session) {
                job?.ensureActive()
                admitDisplayed()
                if (session.projections !== captured.client || captured.retirement != retirement || captured.authenticatedAuthority != statusAuthority)
                    throw CancellationException("History import publication retired")
                historyImportPublication = HistoryImportPublication(captured, authority, displayedItems, displayedAdmission, result)
                if (adopt != null && confirmIfNotStrictlyLater && committed.skippedDueToLocalProgress > 0 && ownsDisplayed()) {
                    pendingHistoryAdoptConfirmation = items.single()
                }
                imported = result.importedCount
            }) throw CancellationException("History import owner retired")
        }
        return imported
    }

    private fun encodeHistory(items: List<SourceHistoryItemV1>): String = JSONArray(items.map { item ->
        JSONObject().put("summary", JSONObject(SourceValueCodec.encodeSummary(item.summary).toString()))
            .put("chapterId", item.chapter.chapterId).put("chapterTitle", item.chapter.title).put("chapterUrl", item.chapter.canonicalUrl)
            .put("remoteReadAt", JSONObject.NULL)
    }).toString()

    private fun decodeHistory(json: String): List<SourceHistoryItemV1> = JSONArray(json).let { array ->
        (0 until array.length()).map { index ->
            val item = array.getJSONObject(index)
            val summary = SourceValueCodec.decodeSummary(kotlinx.serialization.json.Json.parseToJsonElement(item.getJSONObject("summary").toString()) as kotlinx.serialization.json.JsonObject)
            SourceHistoryItemV1(summary, SourceHistoryChapterV1(item.getString("chapterId"), item.getString("chapterTitle"), item.getString("chapterUrl")))
        }
    }
}

internal class SourceOptionRetired(val reason: String) : CancellationException(reason)

/** Last admitted listed revision plus the unresolved `source metadata changed` mark for one mirrored book. */
internal data class FavoriteRevision(val revision: String?, val marked: Boolean)

/**
 * Host-side comparison with the previous complete mirror of the same credential: a different non-null revision
 * marks; a first/absent previous revision only sets the baseline; a page listing none keeps the previous state.
 * An unresolved mark persists until Detail acknowledges it.
 */
internal fun compareFavoriteRevisions(
    previous: Map<BookIdentity.Remote, FavoriteRevision>,
    items: List<SourceFavoriteItemV1>,
): Map<BookIdentity.Remote, FavoriteRevision> = items.mapNotNull { item ->
    val old = previous[item.summary.identity]
    val revision = item.metadataRevision ?: old?.revision
    val marked = old?.marked == true || (old?.revision != null && revision != old.revision)
    if (revision == null && !marked) null else item.summary.identity to FavoriteRevision(revision, marked)
}.toMap()

internal fun encodeFavoriteRevisions(revisions: Map<BookIdentity.Remote, FavoriteRevision>): String =
    kotlinx.serialization.json.buildJsonArray {
        revisions.forEach { (book, value) -> add(kotlinx.serialization.json.buildJsonObject {
            put("bookId", kotlinx.serialization.json.JsonPrimitive(book.remoteBookId))
            put("revision", kotlinx.serialization.json.JsonPrimitive(value.revision))
            put("marked", kotlinx.serialization.json.JsonPrimitive(value.marked))
        }) }
    }.toString()

internal fun decodeFavoriteRevisions(sourceId: String, json: String,
    mirrorBooks: Set<BookIdentity.Remote>): Map<BookIdentity.Remote, FavoriteRevision> {
    if (json.isEmpty()) return emptyMap() // Previously published complete mirrors carried no revisions.
    val array = kotlinx.serialization.json.Json.parseToJsonElement(json) as kotlinx.serialization.json.JsonArray
    require(array.size <= 2000)
    val revisions = linkedMapOf<BookIdentity.Remote, FavoriteRevision>()
    val seen = hashSetOf<BookIdentity.Remote>()
    array.forEach { element ->
        val item = element as kotlinx.serialization.json.JsonObject
        require(item.keys == setOf("bookId", "revision", "marked"))
        val id = item.getValue("bookId") as kotlinx.serialization.json.JsonPrimitive
        val revision = (item.getValue("revision") as? kotlinx.serialization.json.JsonPrimitive)
            ?.takeUnless { it is kotlinx.serialization.json.JsonNull }
        val marked = item.getValue("marked") as kotlinx.serialization.json.JsonPrimitive
        require(id.isString && !marked.isString && marked.content in setOf("true", "false"))
        require(revision == null || revision.isString && revision.content.isNotBlank() &&
            revision.content.codePointCount(0, revision.content.length) <= 256)
        val book = BookIdentity.Remote(sourceId, id.content)
        require(seen.add(book))
        if (book in mirrorBooks) revisions[book] = FavoriteRevision(revision?.content, marked.content == "true")
    }
    return revisions
}

/** User selections only; source option values and admitted Home pages remain untouched. */
internal class SourceHomeTagUsage(private val preferences: SharedPreferences) {
    var revision: Long by mutableLongStateOf(0L)
        private set

    fun recordSelection(sourceId: String, tag: String) {
        if (tag.isBlank() || tag == "all") return
        synchronized(preferences) {
            val counts = JSONObject(preferences.getString(key(sourceId), null) ?: "{}")
            val count = counts.optLong(tag, 0L)
            counts.put(tag, if (count == Long.MAX_VALUE) count else count + 1L)
            preferences.edit { putString(key(sourceId), counts.toString()) }
        }
        revision++
    }

    fun orderedOptions(sourceId: String, filter: SourceHomeFilterV2): List<SourceHomeOptionV2> {
        if (filter.id != "tag") return filter.options
        val counts = counts(sourceId)
        // Blank/all remains the neutral choice; stable sort leaves tied tags in advertised order.
        return filter.options.sortedWith(compareBy<SourceHomeOptionV2> {
            if (it.value.isBlank() || it.value == "all") 0 else 1
        }.thenByDescending { if (it.value.isBlank() || it.value == "all") 0L else counts[it.label] ?: 0L })
    }

    fun orderedReferences(sourceId: String, tags: List<SourceTagReferenceV1>): List<SourceTagReferenceV1> {
        val counts = counts(sourceId)
        return tags.sortedByDescending { counts[it.name] ?: 0L }
    }

    private fun counts(sourceId: String): Map<String, Long> {
        val counts = JSONObject(preferences.getString(key(sourceId), null) ?: "{}")
        return counts.keys().asSequence().associateWith { counts.getLong(it) }
    }

    private fun key(sourceId: String): String = "tag-use:$sourceId"
}
