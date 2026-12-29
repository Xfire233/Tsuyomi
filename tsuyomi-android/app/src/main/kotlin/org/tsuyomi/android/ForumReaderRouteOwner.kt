/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavBackStackEntry
import androidx.lifecycle.viewModelScope
import androidx.navigation.NavHostController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.tsuyomi.core.media.api.*
import org.tsuyomi.feature.reader.*
import org.tsuyomi.reader.engine.*
import org.tsuyomi.reader.ui.ReaderImageStore
import org.tsuyomi.shared.locator.*
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

internal const val ForumReaderSummaryKey = "source.reader.forum.summary"
private const val ForumPackageKey = "source.reader.forum.package"
private const val ForumGrantKey = "source.reader.forum.grant"
private const val ForumCredentialKey = "source.reader.forum.credential"
private const val ForumOwnerKey = "source.reader.forum.owner-generation"
private const val ForumLeaseKey = "source.reader.forum.lease"
private const val ForumCatalogueKey = "source.reader.forum.catalogue"
private const val ForumRepliesKey = "source.reader.forum.replies"
private const val ForumHeaderKey = "source.reader.forum.header"
private const val ForumOfflineKey = "source.reader.forum.offline"
private const val ForumEntryContentKey = "source.reader.forum.entry-content"

/** Generic Detail content identifies a physical document, never a PID alias or owner candidate. */
internal fun forumEntrySelection(state: ForumReaderState, contentId: String): ForumReaderAction.SelectPhysical {
    val navigation = state.navigation
    if (state.retired || navigation == null || navigation.book != state.lease.book ||
        navigation.threadId != state.lease.threadId || navigation.revision != state.lease.navigationRevision) {
        throw SourceException(SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
            SourceDiagnostic("forum-entry-navigation", "forum-reader", "entry-navigation-unavailable"))
    }
    var matching: ForumNavigationEntry? = null
    var canonical: ForumNavigationEntry? = null
    var matchingCount = 0
    var canonicalCount = 0
    for (entry in navigation.catalogueEntries) if (entry.contentId == contentId) {
        matching = entry
        matchingCount++
        if (entry.selectionRole == ForumSelectionRole.CANONICAL) {
            canonical = entry
            canonicalCount++
        }
    }
    val entry = when {
        canonicalCount == 1 -> canonical
        canonicalCount == 0 && matchingCount == 1 -> matching
        else -> null
    } ?: throw SourceException(SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
        SourceDiagnostic("forum-entry-target", "forum-reader",
            if (matchingCount == 0) "entry-target-unknown" else "entry-target-ambiguous"))
    return ForumReaderAction.SelectPhysical(entry.entryId)
}

private fun forumStartupFailure(rejected: ForumReaderFailure): SourceException = rejected.sourceFailure ?: SourceException(
    when (rejected.kind) {
        ForumFailureKind.TRANSIENT, ForumFailureKind.OFFLINE_MISSING -> SourceErrorCode.NETWORK_OFFLINE
        ForumFailureKind.STALE -> SourceErrorCode.EXTENSION_CANCELLED
        else -> SourceErrorCode.MALFORMED_SOURCE_RESPONSE
    }, SourceDiagnostic("forum-entry-${rejected.kind.name.lowercase()}", "forum-reader", rejected.reason))

/** Detail captures installed authority and an optional opaque physical or admitted owner content selection. */
internal suspend fun openForumReader(
    navController: NavHostController, flow: SourceFlowController,
    packageInfo: VerifiedHxpPackage, summary: SourceBookSummary,
    contentId: String? = null,
) {
    currentCoroutineContext().ensureActive()
    val origin = navController.currentBackStackEntry
    val source = nativeProjection { flow.captureForumSource(packageInfo, summary.identity) }
    try {
        currentCoroutineContext().ensureActive()
        if (!source.isCurrent() || navController.currentBackStackEntry !== origin)
            throw CancellationException("Forum entry retired")
        navController.navigateToBookRoute(Routes.Reader)
        val entry = requireNotNull(navController.currentBackStackEntry)
        entry.savedStateHandle.apply {
            set(ForumReaderSummaryKey, SourceValueCodec.encodeSummary(summary).toString())
            set(ForumPackageKey, packageInfo.packageSha256)
            set(ForumGrantKey, requireNotNull(packageInfo.effectiveGrantFingerprint))
            set(ForumCredentialKey, source.credentialPartition)
            set(ForumOwnerKey, source.ownerGeneration)
            set(ForumEntryContentKey, contentId)
        }
        forumReaderRouteOwner(entry, flow).bind(source)
    } catch (error: Throwable) {
        source.close()
        throw error
    }
}

/** A back-stack owner, serialized on Main with the engine. Builds/cache/actions never write visits. */
internal class ForumReaderRouteOwner(
    private val flow: SourceFlowController,
    private val savedState: SavedStateHandle,
    private val prepareAdjacent: (suspend (ReaderDocument, Boolean, List<ForumPostPresentation>, Set<String>) -> Unit)? = null,
) : ViewModel() {
    val summary: SourceBookSummary = SourceValueCodec.decodeSummary(
        Json.parseToJsonElement(requireNotNull(savedState.get<String>(ForumReaderSummaryKey))).jsonObject)
    var state: ForumReaderState? by mutableStateOf(null); private set
    @Volatile private var latestControllerState: ForumReaderState? = null
    private var layoutJob: Job? = null
    var initialLoading by mutableStateOf(false); private set
    var failure: SourceException? by mutableStateOf(null); private set
    var entryAborted by mutableStateOf(false); private set
    val imageStore = ReaderImageStore()
    var imageStates: Map<String, CoverUiState> by mutableStateOf(emptyMap())
        private set
    var readVerification: org.tsuyomi.source.extensionmanager.SourceReadVerification? by mutableStateOf(null); private set
    var awaitingRenewal by mutableStateOf(false); private set
    private var renewalProgress: ReaderLocator? = null
    @Volatile private var source: InstalledForumReaderSource? = null
    @Volatile private var controller: ForumReaderController? = null
    private var operation: Job? = null
    private var initialJob: Job? = null
    private var mediaCache: SourceCoverCacheState? = null
    private val imageJobs = mutableMapOf<String, Job>()
    private val visibleImageIds = HashSet<String>()
    var imageGeneration: Long by mutableLongStateOf(0L); private set
    private var retainedImages = ReaderImageStates()
    private var bodyImages: Map<String, ReaderBlock.Image>? = null
    private var decorationResources: Map<String, ReaderResourceRef> = emptyMap()
    private val readerPreferences get() = (flow.applicationContext as TsuyomiApplication).readerPreferencesRepository
    private var preloadJob: Job? = null
    private val preloadImageJobs = mutableMapOf<String, Job>()
    private var preloadGeneration = 0L
    private var preloadContext: ReaderPreloadContext? = null
    private var consecutiveForwardTurn = false
    private data class ReaderPreloadContext(val documentGeneration: Long, val contentId: String,
        val packageRevision: String, val credentialRevision: String)
    private data class MountedObservation(val generation: Long, val document: ReaderDocument, val locator: ReaderLocator, val precision: LocatorPrecision)
    @Volatile private var mountedObservation: MountedObservation? = null
    var mountedDocumentGeneration: Long? by mutableStateOf(null); private set
    @Volatile private var closed = false
    private var started = false
    private var entryAdmissionPending = true
    private var visited = false
    private val progressWrites = Mutex()
    private var offlineOnly = false
    val packageSha: String? get() = savedState[ForumPackageKey]
    var credentialPartition: String by mutableStateOf(requireNotNull(savedState.get<String>(ForumCredentialKey))); private set
    val mountedFailure: SourceException? get() = failure ?: state?.failure?.sourceFailure
    val isRetired: Boolean get() = closed

    fun bind(source: InstalledForumReaderSource) {
        require(!started && this.source == null && source.book == summary.identity)
        require(source.packageInfo.packageSha256 == packageSha && source.credentialPartition == savedState.get<String>(ForumCredentialKey) &&
            source.ownerGeneration == savedState.get<Long>(ForumOwnerKey))
        this.source = source
    }
    fun bindMedia(cache: SourceCoverCacheState) { mediaCache = cache }
    fun beginRenewal() {
        awaitingRenewal = true
        operation?.cancel(); operation = null
        cancelPreload()
    }
    fun clearReadVerification() {
        readVerification = null
        failure?.takeIf { it.nativeReadVerification() != null }?.let { failure = SourceException(it.code, it.diagnostic) }
    }
    private fun pauseForVerification(error: SourceException) {
        val capability = error.nativeReadVerification()
        if (error.code != SourceErrorCode.VERIFICATION_REQUIRED || capability == null) { retire(error); return }
        failure = error
        readVerification = capability
        renewalProgress = (latestControllerState ?: state)?.let { it.hiddenReply ?: it.locator } ?: renewalProgress
        operation?.cancel(); operation = null
        initialJob?.cancel(); initialJob = null
        state = state?.copy(loading = false)
        clearImages()
    }

    fun retryAfterRenewal(scope: CoroutineScope, packageInfo: VerifiedHxpPackage?, offline: Boolean = false,
        mediaForPartition: (String) -> SourceCoverCacheState) {
        if (closed || packageInfo == null || packageInfo.packageSha256 != packageSha ||
            packageInfo.effectiveGrantFingerprint != savedState.get<String>(ForumGrantKey)) return
        release()
        clearReadVerification()
        awaitingRenewal = true
        operation = scope.launch {
            try {
                val captured = nativeProjection { flow.captureForumSource(packageInfo, summary.identity) }
                currentCoroutineContext().ensureActive()
                if (closed || !captured.isCurrent()) { captured.close(); return@launch }
                source = captured
                credentialPartition = captured.credentialPartition
                savedState[ForumCredentialKey] = captured.credentialPartition
                savedState[ForumOwnerKey] = captured.ownerGeneration
                mediaCache = mediaForPartition(captured.credentialPartition)
                awaitingRenewal = false
                start(packageInfo, offline)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SourceException) {
                failure = error
            } finally {
                awaitingRenewal = false
            }
        }
    }

    suspend fun start(packageInfo: VerifiedHxpPackage?, offline: Boolean = savedState.get<Boolean>(ForumOfflineKey) == true,
        refreshInitial: Boolean = false) {
        val entryContentId = savedState.get<String>(ForumEntryContentKey)
        var entryTarget: ForumNavigationEntry? = null
        var entryOwnerTarget: String? = null
        if (closed || initialLoading || started && !entryAdmissionPending && controller?.state?.document != null) return
        consecutiveForwardTurn = false
        entryAdmissionPending = true
        state = null
        mountedObservation = null
        mountedDocumentGeneration = null
        latestControllerState = null
        layoutJob?.cancel(); layoutJob = null
        clearImages()
        val initializingJob = currentCoroutineContext()[Job]
        initialJob = initializingJob
        initialLoading = true
        failure = null
        offlineOnly = offline
        savedState[ForumOfflineKey] = offline
        try {
            require(packageInfo != null && packageInfo.packageSha256 == packageSha &&
                packageInfo.manifest.sourceId.value == summary.identity.sourceId &&
                packageInfo.effectiveGrantFingerprint == savedState.get<String>(ForumGrantKey) && packageInfo.sourcePolicy?.forum != null)
            val captured = source ?: run {
                // Only process re-entry may open an absent owner. Never switch an existing foreign source.
                val active = flow.operationPackage
                val reopeningExistingOwner = active != null
                if (active != null && active.packageSha256 != packageSha) throw CancellationException("Foreign source route")
                if (active == null && flow.open(packageInfo) in setOf(SourceSessionOpenResult.UNAVAILABLE, SourceSessionOpenResult.SUPERSEDED))
                    throw CancellationException("Forum source unavailable")
                if (flow.selectedBook != null && flow.selectedBook?.identity != summary.identity)
                    throw CancellationException("Foreign book route")
                flow.prepareBook(summary)
                nativeProjection { flow.captureForumSource(packageInfo, summary.identity) }.also {
                    if (it.credentialPartition != savedState.get<String>(ForumCredentialKey) ||
                        reopeningExistingOwner && it.ownerGeneration != savedState.get<Long>(ForumOwnerKey)) {
                        it.close(); throw CancellationException("Forum credentials changed")
                    }
                    source = it
                    savedState[ForumOwnerKey] = it.ownerGeneration
                }
            }
            if (!captured.isCurrent()) throw CancellationException("Forum entry retired")
            val progress = if (entryContentId == null) renewalProgress ?: flow.forumResumeLocator(summary) else null
            if (closed || !captured.isCurrent()) throw CancellationException("Forum entry retired")
            require(progress == null || progress.document.book == summary.identity)
            var targetRequested = false
            val store = flow.forumStore(captured, requireNotNull(mediaCache), summary.canonicalUrl)
            val catalogueIntent = savedState.get<Boolean>(ForumCatalogueKey)
            val restoreCatalogue = catalogueIntent == true
            val requestedReplies = if (captured.capabilities.ownerMode && captured.capabilities.repliesMode)
                readerPreferences.forumReplies(summary.identity) else null
            val restoreReplies = savedState.get<Boolean>(ForumRepliesKey)
            val restoreHeader = savedState.get<Boolean>(ForumHeaderKey) == true
            val savedLease = savedState.get<String>(ForumLeaseKey)?.let {
                runCatching { ForumCacheCodec.decodeLease(Json.parseToJsonElement(it).jsonObject) }.getOrNull()
            }?.takeIf(captured::isCurrent)
            val cachedLease = savedLease ?: store.readInitialLease()?.takeIf(captured::isCurrent)
            val initialOperation = if (offline) null else captured.captureOperation()
            val initial = if (offline) null else {
                cachedLease?.takeUnless { refreshInitial }?.let { store.readPage(it, 1) }
                    ?: captured.load(ForumPageTarget.PhysicalPage(1), false, captured.limits.deadlineMillis,
                        requireNotNull(initialOperation))
            }
            val lease = initial?.let(captured::lease) ?: cachedLease
                ?: throw SourceException(SourceErrorCode.NETWORK_OFFLINE,
                    SourceDiagnostic("forum-offline-missing", "forum-reader", "initial-page-cache-miss"))
            if (closed || !captured.isCurrent()) throw CancellationException("Forum initial publication retired")
            val previous = controller
            controller = null
            previous?.close()
            val publishState: (ForumReaderState) -> Unit = { next ->
                if (!closed && controller?.state === next && captured.isCurrent(lease)) {
                    latestControllerState = next
                    if (next.loading) cancelPreload()
                    val sourceFailure = next.failure?.sourceFailure
                    if (sourceFailure?.code == SourceErrorCode.SESSION_REQUIRED || sourceFailure?.code == SourceErrorCode.VERIFICATION_REQUIRED) {
                        pauseForVerification(sourceFailure)
                    } else {
                        val targetAdmitted = targetRequested && !next.loading && next.failure == null && next.document != null && when {
                            entryOwnerTarget != null -> (next.unit as? ForumReadingUnit.OwnerChapter)?.entryId == entryOwnerTarget
                            entryTarget != null -> (next.unit as? ForumReadingUnit.Physical)?.selectedEntryId == entryTarget?.entryId ||
                                (next.unit as? ForumReadingUnit.TrailingReplies)?.page == entryTarget?.physicalPage
                            // The current engine mount proved the requested unit and body; a
                            // degraded restore need not reproduce the original locator fields.
                            progress != null -> next.resumedFrom === progress && next.locator?.document == next.document?.identity
                            else -> true
                        }
                        if (entryAdmissionPending && targetAdmitted) {
                            entryAdmissionPending = false
                            renewalProgress = null
                            failure = null
                            savedState.remove<String>(ForumEntryContentKey)
                        }
                        if (!entryAdmissionPending) {
                            publishPreparedState(next)
                        } else {
                            // Startup metadata/dialogs are usable; provisional body and resources are never mounted.
                            assignVisibleState(next.copy(document = null, locator = null, resumedFrom = null, unit = null))
                            next.failure?.let { failure = forumStartupFailure(it) }
                        }
                        if (!entryAdmissionPending) {
                            savedState[ForumCatalogueKey] = next.catalogueEnabled
                            if (next.unit is ForumReadingUnit.Physical) savedState[ForumRepliesKey] = next.repliesEnabled
                            savedState[ForumHeaderKey] = next.ownerHeaderVisible
                        }
                    }
                }
            }
            val engine = ForumReaderController(lease, captured, store, onState = publishState,
                initialReplies = requestedReplies ?: restoreReplies ?: true, prepareAdjacent = ::prepareLanding)
            controller = engine
            started = true
            savedState[ForumLeaseKey] = ForumCacheCodec.lease(lease).toString()
            // This admitted complete physical page supplies content and navigation without a second initial read.
            if (initial != null) engine.loadInitial(initial, requireNotNull(initialOperation),
                allowUnresolvedRoot = progress == null && entryContentId == null, refresh = refreshInitial)
            else engine.loadPhysical(physicalPage = 1, offlineOnly = true)
            if (!closed && !captured.isCurrent(lease)) throw CancellationException("Forum initial admission retired")
            if (!closed && engine.state.document == null) state = engine.state
            if (engine.state.document == null || closed) return
            if (!closed && !captured.isCurrent(lease)) throw CancellationException("Forum presentation restoration retired")
            if (closed || engine.state.failure != null) return
            engine.setOwnerHeaderVisible(restoreHeader)
            if (entryContentId != null) {
                val physicalTarget = engine.state.navigation?.catalogueEntries?.any { it.contentId == entryContentId } == true
                if (physicalTarget) {
                    val selection = forumEntrySelection(engine.state, entryContentId)
                    entryTarget = requireNotNull(engine.state.navigation?.entry(selection.entryId))
                    targetRequested = true
                    selectPhysical(engine, selection)
                } else {
                    // Detail owner IDs are matched only after the same normalized discovery is admitted.
                    engine.discoverInitialCatalogue(offlineOnly = offline)
                    engine.state.failure?.let { failure = forumStartupFailure(it); return }
                    entryOwnerTarget = engine.state.acceptedCatalogue?.entries?.singleOrNull {
                        forumOwnerContentId(it.candidate.entryId) == entryContentId
                    }?.candidate?.entryId ?: throw SourceException(SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
                        SourceDiagnostic("forum-entry-target", "forum-reader", "entry-target-unknown"))
                    targetRequested = true
                    engine.selectOwner(requireNotNull(entryOwnerTarget), offlineOnly = offline)
                }
                val rejected = engine.state.failure
                if (rejected != null) {
                    failure = forumStartupFailure(rejected)
                    return
                }
                if (closed || !captured.isCurrent(lease)) throw CancellationException("Forum selection retired")
                if (entryAdmissionPending) {
                    throw SourceException(SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
                        SourceDiagnostic("forum-entry-unavailable", "forum-reader", "entry-target-unavailable"))
                }
                return
            }
            val requiredOwnerContentId = progress?.document?.contentId?.takeIf { contentId ->
                contentId != forumRepliesContentId(lease.threadId) &&
                    engine.state.navigation?.catalogueEntries?.none { it.contentId == contentId } == true
            }
            if (captured.capabilities.ownerCatalogue && (restoreCatalogue || requiredOwnerContentId != null)) {
                if (offline) engine.restoreCatalogue() else engine.discoverInitialCatalogue(offlineOnly = false)
            }
            else if (progress == null && catalogueIntent == null && restoreReplies == null) {
                engine.preferInitialCatalogue(offlineOnly = offline)
            }
            if (!closed && !captured.isCurrent(lease)) throw CancellationException("Forum catalogue restoration retired")
            // Reuse the admitted first response; only demanded target dependencies follow entry's online/offline policy.
            if (closed || engine.state.failure != null) return
            if (requiredOwnerContentId != null && engine.state.acceptedCatalogue?.entries?.none {
                    forumOwnerContentId(it.candidate.entryId) == requiredOwnerContentId
                } != false)
                throw forumStartupFailure(ForumReaderFailure(ForumFailureKind.INCOMPLETE, "owner-resume-content-unavailable"))
            targetRequested = true
            if (progress != null) engine.resume(progress, offlineOnly = offline)
            else publishState(engine.state)
            if (!closed && !captured.isCurrent(lease)) throw CancellationException("Forum resume publication retired")
            if (!closed && entryAdmissionPending && engine.state.failure == null)
                throw SourceException(SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
                    SourceDiagnostic("forum-resume-unavailable", "forum-reader", "semantic-target-unavailable"))
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            retire(SourceException(SourceErrorCode.EXTENSION_CANCELLED,
                SourceDiagnostic("forum-route-retired", "forum-reader", "captured-authority-retired")))
        } catch (error: SourceException) {
            failure = error
            if (error.code == SourceErrorCode.SESSION_REQUIRED || error.code == SourceErrorCode.VERIFICATION_REQUIRED) pauseForVerification(error)
        } catch (error: ForumEvidenceException) {
            failure = SourceException(if (error.kind == ForumEvidenceFailureKind.TRANSIENT) SourceErrorCode.NETWORK_OFFLINE else SourceErrorCode.MALFORMED_SOURCE_RESPONSE,
                SourceDiagnostic("forum-initial-${error.kind.name.lowercase()}", "forum-reader", error.kind.name.lowercase()))
        } catch (_: IllegalArgumentException) {
            retire(SourceException(SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
                SourceDiagnostic("forum-route-unavailable", "forum-reader", "installed-policy-route-mismatch")))
        } finally {
            try {
                layoutJob?.join()
            } finally {
                if (initialJob === initializingJob) initialJob = null
                initialLoading = false
            }
        }
    }

    private fun assignVisibleState(next: ForumReaderState) {
        val previous = state
        if (previous != null && previous.document == next.document && previous.documentGeneration == next.documentGeneration &&
            (previous.ownerHeaderVisible != next.ownerHeaderVisible || previous.replyPostIds != next.replyPostIds ||
                previous.postPresentation != next.postPresentation)) clearImages()
        if (previous?.documentGeneration != next.documentGeneration) {
            mountedObservation = null
            mountedDocumentGeneration = null
        }
        // Locator churn is owned by the mounted surface, not the whole route. Precision,
        // adoption offers and every other UI-visible property still publish immediately.
        if (previous == null || previous.documentGeneration != next.documentGeneration ||
            previous.copy(locator = next.locator) != next) state = next
    }

    private fun publishPreparedState(next: ForumReaderState) {
        layoutJob?.cancel(); layoutJob = null
        val document = next.document
        val previous = state
        if (document == null || previous?.document == document) {
            assignVisibleState(next)
            return
        }
        // Adjacent targets prepared inside the cancellable engine operation. Retire old media
        // and publish that exact projection in the same Main turn as the authorized commit.
        if (next.adjacentTicket != null && next.failure == null) {
            assignVisibleState(next)
            return
        }
        if (previous?.document != null) clearImages()
        layoutJob = viewModelScope.launch {
            precomputeReaderLayoutItems(flow.applicationContext, document,
                next.ownerHeaderVisible, next.postPresentation, next.replyPostIds)
            if (!closed && latestControllerState === next && controller?.state === next && source?.isCurrent(next.lease) == true) {
                assignVisibleState(next)
            }
        }
    }

    fun invalidateIfRetired(packageInfo: VerifiedHxpPackage?) {
        if (closed) return
        if (packageInfo?.packageSha256 != packageSha || packageInfo?.effectiveGrantFingerprint != savedState.get<String>(ForumGrantKey) ||
            flow.operationPackage?.packageSha256 != packageSha || flow.selectedBook?.identity != summary.identity ||
            !awaitingRenewal && source?.isCurrent() == false) retire(SourceException(
            SourceErrorCode.EXTENSION_CANCELLED, SourceDiagnostic("forum-source-retired", "forum-reader", "source-or-credential-retired")))
    }
    fun dispatch(scope: CoroutineScope, action: ForumReaderAction) {
        val engine = controller ?: return
        if (closed || source?.isCurrent(engine.lease) != true) { invalidateIfRetired(null); return }
        // A matching selection must claim before either dispatch or the loading-state effect
        // cancels speculation. Other actions retain their existing cancellation behavior.
        val canHandoff = !offlineOnly && !awaitingRenewal && readVerification == null && mountedFailure == null &&
            !engine.state.loading && when (action) {
                is ForumReaderAction.SelectPhysical, is ForumReaderAction.SelectOwner -> true
                is ForumReaderAction.Adjacent -> action.forward &&
                    (engine.state.unit is ForumReadingUnit.Physical || engine.state.unit is ForumReadingUnit.OwnerChapter)
                else -> false
            }
        if (!canHandoff && action !is ForumReaderAction.ControlsVisible && action !is ForumReaderAction.OwnerHeaderVisible &&
            action !is ForumReaderAction.ObservedLocator) cancelPreload()
        if (action !is ForumReaderAction.ControlsVisible && action !is ForumReaderAction.OwnerHeaderVisible &&
            action !is ForumReaderAction.ObservedLocator && action !is ForumReaderAction.DismissFailure) {
            consecutiveForwardTurn = action is ForumReaderAction.Adjacent && action.forward
        }
        when (action) {
            is ForumReaderAction.ControlsVisible -> engine.setControlsVisible(action.visible)
            is ForumReaderAction.OwnerHeaderVisible -> engine.setOwnerHeaderVisible(action.visible)
            is ForumReaderAction.ObservedLocator -> {
                if (action.documentGeneration == engine.state.documentGeneration && action.document == engine.state.document &&
                    action.locator.document == action.document.identity) {
                    mountedObservation = MountedObservation(action.documentGeneration, action.document, action.locator, action.precision)
                    if (mountedDocumentGeneration != action.documentGeneration) mountedDocumentGeneration = action.documentGeneration
                    engine.observeDisplayed(action.document, action.locator, action.precision)
                }
            }
            is ForumReaderAction.ConfirmAdoption -> scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.confirmAdoption(action.offer)
                layoutJob?.join()
            }
            ForumReaderAction.DismissAdoption -> engine.dismissAdoption()
            ForumReaderAction.RequestTrailingReplies -> {
                operation?.cancel()
                operation = scope.launch { engine.selectTrailingReplies(offlineOnly); layoutJob?.join() }
            }
            ForumReaderAction.DismissFailure -> dismissFailure()
            ForumReaderAction.Cancel -> if (!abortEntry()) { operation?.cancel(); engine.cancel() }
            else -> {
                operation?.cancel()
                val hidingReplies = action is ForumReaderAction.RepliesEnabled && !action.enabled
                if (!canHandoff && !hidingReplies) engine.cancel()
                operation = scope.launch(start = if (canHandoff || hidingReplies) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT) {
                    when (action) {
                        is ForumReaderAction.CatalogueEnabled -> engine.setCatalogueEnabled(action.enabled, offlineOnly)
                        is ForumReaderAction.RepliesEnabled -> {
                            if (!action.enabled && !preserveMountedReply(engine)) return@launch
                            engine.setRepliesEnabled(action.enabled, offlineOnly)
                            val applied = engine.state
                            if (applied.failure == null && applied.showReplies == action.enabled &&
                                applied.capabilities.ownerMode && applied.capabilities.repliesMode &&
                                controller === engine && source?.isCurrent(engine.lease) == true) {
                                flow.applicationContext.withImportMutationFeedback {
                                    readerPreferences.setForumReplies(summary.identity, action.enabled)
                                }
                            }
                        }
                        ForumReaderAction.RebuildCatalogue -> engine.buildCatalogue(offlineOnly)
                        ForumReaderAction.OfferAdoption -> engine.offerAdoption()
                        is ForumReaderAction.SelectPhysical -> selectPhysical(engine, action)
                        is ForumReaderAction.SelectOwner -> engine.selectOwner(action.entryId, offlineOnly)
                        is ForumReaderAction.SelectPost -> engine.loadPost(action.pid, offlineOnly)
                        ForumReaderAction.RetryBoundary -> engine.loadPhysical(resume = engine.state.locator, offlineOnly = offlineOnly)
                        is ForumReaderAction.CacheOwnerChapter -> engine.cacheOwnerChapter(action.entryId)
                        is ForumReaderAction.Adjacent -> when (engine.state.unit) {
                            is ForumReadingUnit.OwnerChapter -> engine.navigateOwner(action.forward, offlineOnly, action.landAtEnd)
                            is ForumReadingUnit.TrailingReplies -> engine.navigateTrailingReplies(action.forward, offlineOnly, action.landAtEnd)
                            else -> engine.navigatePhysical(action.forward, offlineOnly, action.landAtEnd)
                        }
                        else -> Unit // All synchronous actions are handled above.
                    }
                    if (source?.isCurrent(engine.lease) != true) invalidateIfRetired(null)
                    layoutJob?.join()
                }
                if (canHandoff) cancelPreload()
            }
        }
    }

    /** A queued surface save may not have entered Room yet. Keep its generation mounted until
     * the exact observation is durable; never submit a requested restore or a parked prose anchor. */
    private suspend fun preserveMountedReply(engine: ForumReaderController): Boolean {
        val observed = mountedObservation ?: return true
        val snapshot = engine.state
        if (snapshot.unit is ForumReadingUnit.TrailingReplies || observed.locator.blockId !in snapshot.replyPostIds) return true
        if (observed.precision != LocatorPrecision.EXACT || observed.locator.precision != LocatorPrecision.EXACT) return false
        val captured = source ?: return false
        val saved = try {
            var admitted = false
            flow.applicationContext.withImportMutationFeedback {
                admitted = saveProgress(observed.locator, observed.precision, observed.generation)
            } && admitted
        } catch (error: android.database.sqlite.SQLiteException) {
            if (!closed && controller === engine && source === captured && captured.isCurrent(engine.lease)) {
                failure = SourceException(SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
                    SourceDiagnostic("forum-progress", "forum-reader", "reply-position-unavailable"))
            }
            return false
        }
        currentCoroutineContext().ensureActive()
        return saved && !closed && controller === engine && source === captured && captured.isCurrent(engine.lease) &&
            engine.state === snapshot && mountedObservation === observed && flow.selectedReadingProgress?.locator == observed.locator
    }
    private fun abortEntry(): Boolean {
        if (!entryAdmissionPending) return false
        entryAborted = true
        dispose()
        return true
    }
    private suspend fun selectPhysical(engine: ForumReaderController, action: ForumReaderAction.SelectPhysical) {
        if (closed || source?.isCurrent(engine.lease) != true) throw CancellationException("Forum selection retired")
        engine.loadPhysical(entryId = action.entryId, offlineOnly = offlineOnly)
        if (closed || source?.isCurrent(engine.lease) != true) throw CancellationException("Forum selection publication retired")
    }
    fun selectLocator(scope: CoroutineScope, locator: ReaderLocator) {
        val engine = controller ?: return
        if (closed || locator.document.book != summary.identity) return
        consecutiveForwardTurn = false
        cancelPreload()
        operation?.cancel(); engine.cancel()
        operation = scope.launch { engine.resume(locator, offlineOnly); layoutJob?.join() }
    }
    fun navigateLink(scope: CoroutineScope, target: ReaderLinkTarget.Internal) {
        val engine = controller ?: return
        if (closed || source?.isCurrent(engine.lease) != true) { invalidateIfRetired(null); return }
        consecutiveForwardTurn = false
        cancelPreload()
        operation?.cancel(); engine.cancel()
        operation = scope.launch { engine.navigateInternal(target.contentId, target.fragment, offlineOnly); layoutJob?.join() }
    }
    /** Only real mount observations survive normal UI disposal. Explicit hide requests remain cancellable. */
    suspend fun commitObservation(locator: ReaderLocator, precision: LocatorPrecision, generation: Long): Boolean {
        currentCoroutineContext().ensureActive()
        return withContext(kotlinx.coroutines.NonCancellable) { saveProgress(locator, precision, generation) }
    }

    suspend fun saveProgress(locator: ReaderLocator, precision: LocatorPrecision, expectedDocumentGeneration: Long): Boolean =
        withContext(Dispatchers.Main.immediate) {
        val engine = controller ?: return@withContext false
        val capturedSource = source ?: return@withContext false
        val snapshot = latestControllerState ?: state ?: return@withContext false
        val mounted = snapshot.document ?: return@withContext false
        val observed = mountedObservation ?: return@withContext false
        if (closed || entryAdmissionPending || initialLoading || snapshot.documentGeneration != expectedDocumentGeneration ||
            observed.generation != expectedDocumentGeneration || observed.document != mounted || observed.locator != locator ||
            observed.precision != precision || mounted.identity != locator.document) return@withContext false
        if (snapshot.rootOnly || snapshot.hiddenReply != null) return@withContext false
        if (snapshot.tailResumePending && snapshot.unit !is ForumReadingUnit.TrailingReplies) return@withContext false
        if (precision != locator.precision) return@withContext false
        // Capture before suspending. The next position and chrome changes don't retire this
        // mounted document. Never replay observeDisplayed from a queued save.
        if (!capturedSource.isCurrent(engine.lease)) return@withContext false
        val write = flow.captureReaderWrite(summary.identity) ?: return@withContext false
        progressWrites.withLock {
            val admitted = flow.saveForumObservation(locator, firstVisit = !visited, write = write)
            if (admitted) visited = true
            admitted
        }
    }
    internal fun completionTarget(navigationId: String, expectedDocumentGeneration: Long): String? {
        val engine = controller ?: return null
        val capturedSource = source ?: return null
        val snapshot = latestControllerState ?: state ?: return null
        val mounted = snapshot.document ?: return null
        val observed = mountedObservation ?: return null
        if (observed.generation != expectedDocumentGeneration || observed.document !== mounted ||
            observed.locator.document != mounted.identity || state?.document !== mounted) return null
        val matchesUnit = when (val unit = snapshot.unit) {
            is ForumReadingUnit.Physical -> navigationId == unit.selectedEntryId || navigationId == mounted.identity.contentId
            is ForumReadingUnit.OwnerChapter -> navigationId == mounted.identity.contentId
            else -> false
        }
        if (closed || entryAdmissionPending || initialLoading || snapshot.loading || snapshot.rootOnly || snapshot.hiddenReply != null ||
            !matchesUnit || snapshot.documentGeneration != expectedDocumentGeneration || !capturedSource.isCurrent(engine.lease) ||
            engine.state.documentGeneration != expectedDocumentGeneration || engine.state.hiddenReply != null
        ) return null
        return mounted.identity.contentId
    }

    internal fun submitCompletion(navigationId: String, generation: Long, onCommitted: suspend () -> Unit = {}): Job? {
        val chapter = completionTarget(navigationId, generation) ?: return null
        val write = flow.captureReaderWrite(summary.identity) ?: return null
        val at = java.time.Instant.now()
        return flow.submitReaderObservation {
            flow.markChapterCompleted(summary.identity, chapter, at, write)
            if (write.forSelection() && state?.documentGeneration == generation) onCommitted()
        }
    }
    suspend fun flushMountedObservation(): Boolean {
        val observed = mountedObservation ?: return false
        return commitObservation(observed.locator, observed.precision, observed.generation)
    }
    fun dismissFailure() {
        if (!abortEntry()) { failure = null; controller?.dismissFailure() }
    }
    fun retry(scope: CoroutineScope, packageInfo: VerifiedHxpPackage?, offline: Boolean) {
        if (closed) return
        consecutiveForwardTurn = false
        cancelPreload()
        clearReadVerification()
        val adjacent = controller?.state?.let { it.failure != null && it.adjacentTicket != null } == true
        if (!adjacent) {
            offlineOnly = offline
            savedState[ForumOfflineKey] = offline
        }
        val engine = controller
        operation?.cancel()
        operation = scope.launch(start = if (adjacent) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT) {
            failure = null
            if (engine == null || engine.state.document == null || entryAdmissionPending) {
                // Missing Continue dependencies are not a refresh of the already admitted first page.
                val missingTarget = engine?.state?.document != null && engine.state.failure?.kind == ForumFailureKind.OFFLINE_MISSING
                start(packageInfo, offline, refreshInitial = !offline && !missingTarget)
            } else if (adjacent) {
                if (source?.isCurrent(engine.lease) != true) { invalidateIfRetired(null); return@launch }
                engine.retryAdjacent(offline)
            } else {
                val locator = (latestControllerState ?: state)?.let { it.hiddenReply ?: it.locator } ?: engine.state.locator
                if (locator != null) engine.resume(locator, offline, refresh = !offline)
                else engine.loadPhysical(offlineOnly = offline, refresh = !offline)
            }
            layoutJob?.join()
        }
    }
    fun preloadAdjacent(scope: CoroutineScope, enabled: Boolean, cache: SourceCoverCacheState, isActive: () -> Boolean = { true }) {
        val snapshot = latestControllerState ?: state
        val document = snapshot?.document
        val engine = controller
        val captured = source
        if (!enabled || !isActive() || closed || initialLoading || entryAdmissionPending || offlineOnly ||
            awaitingRenewal || readVerification != null || mountedFailure != null ||
            snapshot == null || snapshot.loading || snapshot.failure != null || document == null || engine == null || captured == null ||
            mountedObservation?.generation != snapshot.documentGeneration || mountedObservation?.document != document ||
            !captured.isCurrent(snapshot.lease) || cache.sourceId != summary.identity.sourceId ||
            cache.packageRevision != captured.packageInfo.packageSha256 || cache.credentialRevision != captured.credentialPartition) {
            cancelPreload()
            return
        }
        val context = ReaderPreloadContext(snapshot.documentGeneration, document.identity.contentId,
            captured.packageInfo.packageSha256, captured.credentialPartition)
        if (preloadContext == context) return
        cancelPreload()
        preloadContext = context
        val token = preloadGeneration
        preloadJob = scope.launch {
            val job = currentCoroutineContext()[Job]
            fun current() = job?.isActive != false && token == preloadGeneration && isActive() && !closed && !offlineOnly &&
                !awaitingRenewal && readVerification == null &&
                controller === engine && source === captured && captured.isCurrent(snapshot.lease) &&
                state?.documentGeneration == context.documentGeneration && state?.document == document &&
                state?.loading == false && state?.failure == null && mountedFailure == null
            val settleDelay = if (consecutiveForwardTurn) 0L else 150L
            if (settleDelay > 0L) delay(settleDelay)
            if (!current()) return@launch
            // Start the bounded story acquisition first. The engine owns cancellation after claim;
            // speculative images belong to this presentation, never to the handoff.
            preloadJob = null
            launch(start = CoroutineStart.UNDISPATCHED) {
                engine.prefetchAdjacent(offlineOnly = false, isCurrent = ::current)
            }
            if (!current()) return@launch
            val anchor = mountedObservation?.locator?.blockId
            val start = document.blocks.indexOfFirst { (it as? ReaderBlock.Post)?.postId == anchor }.coerceAtLeast(0)
            document.blocks.asSequence().drop(start).flatMap { it.nestedBlocks().asSequence() }
                .filterIsInstance<ReaderBlock.Image>()
                .filter { !retainedImages.contains(it.blockId) && !imageJobs.containsKey(it.blockId) }
                .take(2).forEach { image ->
                    if (!current()) return@launch
                    loadImage(image, cache, scope, silentFailure = true)
                }
        }
    }

    fun cancelPreload() {
        preloadGeneration++
        preloadJob?.cancel(); preloadJob = null
        controller?.cancelPrefetch()
        preloadImageJobs.forEach { (blockId, job) ->
            job.cancel()
            if (imageJobs[blockId] === job) { imageJobs.remove(blockId); retainedImages.remove(blockId); imageStore.remove(blockId) }
        }
        preloadImageJobs.clear()
        imageStates = retainedImages.values
    }

    private fun imageRequest(image: ReaderBlock.Image, document: ReaderDocument, resource: ReaderResourceRef.RemoteHttps,
        cache: SourceCoverCacheState, networkAdmission: (suspend () -> Unit)? = null, admit: () -> Unit): CoverRequest {
        val (maxWidth, maxHeight) = when {
            image.blockId.startsWith("forum-avatar:") -> 128 to 128
            image.blockId.startsWith("forum-signature:") -> 720 to 360
            else -> 1080 to 2400
        }
        return CoverRequest(summary.identity.sourceId, requireNotNull(cache.packageRevision), requireNotNull(cache.credentialRevision),
            resource.url, summary.canonicalUrl, maxWidth, maxHeight, FallbackSpec(image.altText ?: document.title, null),
            mediaKind = MediaKind.READER_ILLUSTRATION, purpose = resource.purpose,
            sourceReference = org.tsuyomi.core.media.api.SourceMediaReference.Forum(summary.identity.sourceId, summary.identity.remoteBookId, image,
                summary.canonicalUrl, networkAdmission, admit))
    }

    private suspend fun prepareLanding(target: ForumReaderController.AdjacentLanding): () -> Unit {
        val captured = source ?: throw CancellationException("Forum source retired")
        val generation = imageGeneration
        val cache = mediaCache
        prepareAdjacent?.invoke(target.document, target.showHeaders, target.presentation, target.replyIds)
        val image = prepareReaderLanding(flow.applicationContext, target)
        fun current() = !closed && source === captured && captured.isCurrent(target.fence.lease) &&
            generation == imageGeneration && mediaCache == cache && target.fence.isCurrent()
        val staged = if (image == null) null else {
            target.beginImage()
            val resource = image.resource as? ReaderResourceRef.RemoteHttps ?: target.imageFailed(ForumImageFailure.INVALID_REFERENCE)
            val repository = cache?.repository ?: target.imageFailed(ForumImageFailure.UNAVAILABLE)
            if (cache.sourceId != summary.identity.sourceId || cache.packageRevision != captured.packageInfo.packageSha256 ||
                cache.credentialRevision != captured.credentialPartition) target.imageFailed(ForumImageFailure.UNAVAILABLE)
            if (!captured.isMediaGranted(resource.url, resource.purpose)) target.imageFailed(ForumImageFailure.NOT_GRANTED)
            val context = currentCoroutineContext()
            fun admit() {
                context.ensureActive()
                if (!current()) throw CancellationException("Forum landing retired")
            }
            val request = imageRequest(image, target.document, resource, cache, target.fence.networkAdmission, ::admit)
            val result = try {
                admit()
                if (target.offlineOnly) repository.readOffline(request, ::admit)
                else repository.observe(request).firstOrNull { it is CoverUiState.Ready || it is CoverUiState.Failed }
            } catch (cancelled: CancellationException) {
                context.ensureActive()
                if (!captured.isCurrent(target.fence.lease)) throw cancelled
                if (cancelled is kotlinx.coroutines.TimeoutCancellationException) target.imageFailed(ForumImageFailure.TIMEOUT)
                target.imageFailed(ForumImageFailure.UNAVAILABLE)
            } catch (failure: SourceException) {
                when (failure.code) {
                    SourceErrorCode.NETWORK_TIMEOUT, SourceErrorCode.EXTENSION_TIMEOUT -> target.imageFailed(ForumImageFailure.TIMEOUT)
                    SourceErrorCode.ORIGIN_NOT_GRANTED -> target.imageFailed(ForumImageFailure.NOT_GRANTED)
                    SourceErrorCode.NETWORK_OFFLINE -> target.imageFailed(ForumImageFailure.UNAVAILABLE)
                    else -> throw failure
                }
            } catch (_: SecurityException) {
                target.imageFailed(ForumImageFailure.NOT_GRANTED)
            } catch (_: java.io.IOException) {
                target.imageFailed(ForumImageFailure.UNAVAILABLE)
            }
            if (target.offlineOnly && result == null) target.imageFailed(ForumImageFailure.OFFLINE_MISSING)
            if (result !is CoverUiState.Ready) target.imageFailed(when ((result as? CoverUiState.Failed)?.reason) {
                CoverFailureReason.DECODE_FAILED -> ForumImageFailure.DECODE
                CoverFailureReason.ORIGIN_NOT_GRANTED -> ForumImageFailure.NOT_GRANTED
                CoverFailureReason.INVALID_REFERENCE -> ForumImageFailure.INVALID_REFERENCE
                CoverFailureReason.RESPONSE_REJECTED -> ForumImageFailure.RESPONSE_REJECTED
                CoverFailureReason.NETWORK, null -> ForumImageFailure.UNAVAILABLE
            })
            ReaderImageStates().also {
                it.put(image.blockId, result)
                if (!it.contains(image.blockId)) target.imageFailed(ForumImageFailure.UNAVAILABLE)
            }
        }
        // Invoked once under the controller's final generation and source authority commit.
        return {
            if (image != null && !current()) target.imageFailed(ForumImageFailure.UNAVAILABLE)
            clearImages()
            if (staged != null) {
                retainedImages = staged
                imageStates = staged.values
                imageStore.replaceAll(staged.values)
            }
            offlineOnly = target.offlineOnly
            savedState[ForumOfflineKey] = offlineOnly
        }
    }

    fun loadImage(block: ReaderBlock.Image, cache: SourceCoverCacheState, scope: CoroutineScope, retry: Boolean = false,
        silentFailure: Boolean = false) {
        val snapshot = latestControllerState ?: state ?: return
        val document = snapshot.document ?: return
        if (entryAdmissionPending || state?.document == null || snapshot.documentGeneration != state?.documentGeneration ||
            snapshot.ownerHeaderVisible != state?.ownerHeaderVisible) return
        val captured = source ?: return
        if (cache.sourceId != summary.identity.sourceId || cache.packageRevision != captured.packageInfo.packageSha256 ||
            cache.credentialRevision != captured.credentialPartition) return
        val resource = block.resource as? ReaderResourceRef.RemoteHttps ?: return
        if (closed || !captured.isCurrent(snapshot.lease) || !captured.isMediaGranted(resource.url, resource.purpose)) return
        if (bodyImages == null) {
            bodyImages = document.blocks.asSequence().flatMap { it.nestedBlocks().asSequence() }
                .filterIsInstance<ReaderBlock.Image>().associateBy { it.blockId }
            decorationResources = buildMap {
                for (post in snapshot.postPresentation) {
                    if (!snapshot.ownerHeaderVisible && post.postId !in snapshot.replyPostIds) continue
                    post.avatarUrl?.let { put(forumDecorationImageId(post.postId), ReaderResourceRef.RemoteHttps(it, post.avatarPurpose)) }
                    post.signature?.forEach { root -> root.nestedBlocks().forEach { item ->
                        if (item is ReaderBlock.Image) put(forumDecorationImageId(post.postId, item.blockId), item.resource)
                    } }
                }
            }
        }
        if (bodyImages?.get(block.blockId) != block && decorationResources[block.blockId] != resource) return
        if (!silentFailure) {
            visibleImageIds += block.blockId
            preloadImageJobs.remove(block.blockId)
        }
        val expectedImageGeneration = imageGeneration
        if (retry) {
            imageJobs.remove(block.blockId)?.cancel()
            retainedImages.remove(block.blockId)
            imageStore.remove(block.blockId)
            imageStates = retainedImages.values
        }
        else if (retainedImages.contains(block.blockId) || imageJobs[block.blockId]?.isActive == true) return
        val repository = cache.repository ?: return
        val request = imageRequest(block, document, resource, cache) {
            if (closed || !captured.isCurrent(snapshot.lease) || imageGeneration != expectedImageGeneration)
                throw CancellationException("Forum image owner retired")
        }
        val imageJob = scope.launch(start = CoroutineStart.LAZY) {
            val imageContext = currentCoroutineContext()
            fun publishImage(image: CoverUiState) {
                imageContext.ensureActive()
                if (!closed && captured.isCurrent(snapshot.lease) && imageGeneration == expectedImageGeneration) {
                    if (silentFailure && block.blockId !in visibleImageIds && image is CoverUiState.Failed) {
                        retainedImages.remove(block.blockId)
                        imageStore.remove(block.blockId)
                    } else {
                        retainedImages.put(block.blockId, image, imageStore::remove)
                        if (retainedImages.contains(block.blockId)) imageStore.put(block.blockId, image)
                        else imageStore.remove(block.blockId)
                    }
                    imageStates = retainedImages.values
                }
            }
            if (offlineOnly) {
                try {
                    val image = repository.readOffline(request) {
                        if (closed || !captured.isCurrent(snapshot.lease) || imageGeneration != expectedImageGeneration)
                            throw CancellationException("Forum offline image retired")
                    }
                    publishImage(image ?: CoverUiState.Failed(CoverFailureReason.NETWORK, request.fallback))
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { publishImage(CoverUiState.Failed(CoverFailureReason.RESPONSE_REJECTED, request.fallback)) }
            } else try {
                repository.observe(request).collect(::publishImage)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (!closed && captured.isCurrent(snapshot.lease) && imageGeneration == expectedImageGeneration) {
                    if (silentFailure && block.blockId !in visibleImageIds) {
                        retainedImages.remove(block.blockId); imageStore.remove(block.blockId); imageStates = retainedImages.values
                    } else {
                        publishImage(CoverUiState.Failed(CoverFailureReason.RESPONSE_REJECTED, request.fallback))
                    }
                }
            }
        }
        // Observation may re-enter visibility/navigation on Main.immediate; ownership must already exist.
        imageJobs[block.blockId] = imageJob
        if (silentFailure && block.blockId !in visibleImageIds) preloadImageJobs[block.blockId] = imageJob
        imageJob.start()
    }
    fun hideImage(block: ReaderBlock.Image, expectedImageGeneration: Long) {
        if (imageGeneration != expectedImageGeneration) return
        visibleImageIds.remove(block.blockId)
        preloadImageJobs.remove(block.blockId)
        imageJobs.remove(block.blockId)?.cancel(); retainedImages.remove(block.blockId); imageStore.remove(block.blockId); imageStates = retainedImages.values
    }
    private fun clearImages() {
        bodyImages = null; decorationResources = emptyMap()
        imageGeneration++
        cancelPreload(); preloadContext = null
        imageJobs.values.forEach(Job::cancel); imageJobs.clear(); visibleImageIds.clear()
        retainedImages.clear(); imageStates = emptyMap(); imageStore.clear()
    }
    private fun retire(error: SourceException?) {
        consecutiveForwardTurn = false
        layoutJob?.cancel(); layoutJob = null
        latestControllerState = null
        mountedObservation = null
        mountedDocumentGeneration = null
        closed = true
        awaitingRenewal = false
        readVerification = null
        initialJob?.cancel(); initialJob = null
        operation?.cancel(); operation = null
        source?.close(); controller?.close(); controller = null
        clearImages(); state = null; failure = error; initialLoading = false
    }
    fun release() {
        if (closed) return
        consecutiveForwardTurn = false
        layoutJob?.cancel(); layoutJob = null
        latestControllerState = null
        initialJob?.cancel(); initialJob = null
        operation?.cancel(); operation = null
        source?.close(); source = null
        controller?.close(); controller = null
        clearImages(); state = null; initialLoading = false; started = false
        entryAdmissionPending = true
        mountedObservation = null
        mountedDocumentGeneration = null
    }
    fun dispose() = retire(failure)
    override fun onCleared() { dispose() }
}

internal fun forumReaderRouteOwner(entry: NavBackStackEntry, flow: SourceFlowController): ForumReaderRouteOwner =
    ViewModelProvider(entry, object : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T = ForumReaderRouteOwner(flow, entry.savedStateHandle) as T
    })[ForumReaderRouteOwner::class.java]
