/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavBackStackEntry
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.tsuyomi.core.media.api.CoverRepository
import org.tsuyomi.core.media.api.CoverRequest
import org.tsuyomi.core.media.api.CoverFailureReason
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.MediaKind
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.media.api.OfflineMediaReadbacks
import org.tsuyomi.core.media.api.OfflineMediaTarget
import org.tsuyomi.core.network.AdjacentSourceRequests
import org.tsuyomi.core.network.withBackgroundSourceRequests
import org.tsuyomi.feature.book.DetailLocalState
import org.tsuyomi.feature.book.DetailMutationOperation
import org.tsuyomi.feature.book.DetailMutationPhase
import org.tsuyomi.feature.book.DetailMutationStatus
import org.tsuyomi.feature.book.DetailCacheAction
import org.tsuyomi.feature.book.DetailCacheMode
import org.tsuyomi.feature.book.DetailCacheState
import org.tsuyomi.feature.book.DetailChapterCachePhase
import kotlinx.coroutines.flow.StateFlow
import org.tsuyomi.feature.book.SourceBookState
import org.tsuyomi.feature.library.remoteLibrarySelectionId
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.locator.bookmarkPositionKey
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.nestedBlocks
import org.tsuyomi.shared.sourcecontract.ReaderLinkTarget
import org.tsuyomi.shared.sourcecontract.canonicalAnchorText
import org.tsuyomi.shared.sourcecontract.targetForAnchor
import org.tsuyomi.shared.sourcecontract.RemoteTarget
import org.tsuyomi.source.extensionmanager.RemoteOperation
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.feature.reader.precomputeReaderLayoutItems
import org.tsuyomi.reader.ui.ReaderImageStore
import org.tsuyomi.shared.sourcecontract.ReaderBlock
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceDirectoryUnit
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage
import org.tsuyomi.core.network.SourceReadTrace
import org.tsuyomi.source.extensionmanager.withSourceNativeReadOperation


@Stable
internal class SourceDetailRouteOwner(
    private val flow: SourceFlowController,
    private val savedState: SavedStateHandle,
    private val onLibraryChanged: suspend () -> Unit,
) {
    private val routeSummary = savedState.get<String>(DetailSummaryKey)?.let { encoded ->
        runCatching { SourceValueCodec.decodeSummary(Json.parseToJsonElement(encoded).jsonObject) }.getOrNull()
    }
    var state: SourceBookState<SourceBookDetail> by mutableStateOf(
        flow.detailState.takeIf { routeSummary == null || flow.selectedBook?.identity == routeSummary.identity } ?: SourceBookState.Loading,
    )
        private set
    private var directory by mutableStateOf(
        flow.directoryState.takeIf { routeSummary == null || flow.selectedBook?.identity == routeSummary.identity } ?: SourceBookState.Loading,
    )
    var directoryState: SourceBookState<SourceDirectory>
        get() = directory
        private set(value) {
            directory = value
            if (cacheScope != null && cacheScope?.directory != (directory as? SourceBookState.Content)?.value) clearCacheState()
        }
    var directoryRefreshFailure: SourceBookState.Failure? by mutableStateOf(null)
        private set
    private var lastEntryLoadToken: Any? = null
    internal var offlineReading = savedState.get<Boolean>(OfflineReadingKey) == true
        private set(value) {
            field = value
            savedState[OfflineReadingKey] = value
        }
    var detailReadVerification: org.tsuyomi.source.extensionmanager.SourceReadVerification? by mutableStateOf(null); private set
    var directoryReadVerification: org.tsuyomi.source.extensionmanager.SourceReadVerification? by mutableStateOf(null); private set
    private var readRecoveryCurrent: (() -> Boolean)? = null
    private class FavoriteReadRecovery(
        val identity: org.tsuyomi.shared.model.BookIdentity.Remote,
        val packageInfo: VerifiedHxpPackage,
        val ownerId: String,
        val current: () -> Boolean,
    ) {
        var inFlight by mutableStateOf(true)
    }
    private var favoriteReadRecovery by mutableStateOf<FavoriteReadRecovery?>(null)

    fun favoriteReadRecoveryMatches(packageInfo: VerifiedHxpPackage?, ownerId: String): Boolean {
        val recovery = favoriteReadRecovery ?: return false
        if (packageInfo == null) return false
        return !disposed && admittedDetail?.summary?.identity == recovery.identity && selectedBook?.identity == recovery.identity &&
            recovery.ownerId == ownerId && packageInfo.manifest.sourceId == recovery.packageInfo.manifest.sourceId &&
            packageInfo.packageSha256 == recovery.packageInfo.packageSha256 &&
            packageInfo.effectiveGrantFingerprint == recovery.packageInfo.effectiveGrantFingerprint
    }

    fun favoriteReadRecoveryIsCurrent(packageInfo: VerifiedHxpPackage?, ownerId: String, nativeHandoff: Boolean): Boolean =
        favoriteReadRecoveryMatches(packageInfo, ownerId) && (nativeHandoff || favoriteReadRecovery?.current?.invoke() == true &&
            (favoriteReadRecovery?.inFlight == true || flow.modern.readVerification("favorites", ownerId) != null))

    fun clearFavoriteReadRecovery() {
        favoriteReadRecovery = null
        savedState.remove<Boolean>(DetailFavoriteReadPendingKey)
    }
    fun clearReadVerification() { detailReadVerification = null; directoryReadVerification = null; readRecoveryCurrent = null }
    private fun clearSurfaceReadVerification(detail: Boolean) {
        if (detail) detailReadVerification = null else directoryReadVerification = null
        if (detailReadVerification == null && directoryReadVerification == null) readRecoveryCurrent = null
    }
    fun revalidateReadVerification() {
        if ((detailReadVerification != null || directoryReadVerification != null) && readRecoveryCurrent?.invoke() != true)
            clearReadVerification()
    }
    private fun retainReadVerification(error: SourceException, detail: Boolean) {
        val capability = error.nativeReadVerification()
        if (capability != null) readRecoveryCurrent = flow.operationPackage?.let(flow::controlledBrowserOwner)
        if (detail) detailReadVerification = capability else directoryReadVerification = capability
    }
    fun requireExplicitRead() {
        val failure = SourceBookState.Failure(SourceErrorCode.EXTENSION_CANCELLED,
            SourceDiagnostic("native-read-return", "source-native-read", "cancelled"))
        if (state == SourceBookState.Loading) state = failure
        if (directoryState == SourceBookState.Loading) directoryState = failure
    }
    // The status instance is also the invocation token; equal WORKING values must stay distinct.
    private var mutationStatus by mutableStateOf<DetailMutationStatus?>(null, referentialEqualityPolicy())
    private var mutationOwner: (() -> Boolean)? by mutableStateOf(null)
    internal enum class LocalPinFailure(val message: String) {
        UNRESOLVED("网站收藏结果待确认；未能加入本地书架。"),
        CONFIRMED("网站已确认收藏；未能加入本地书架。"),
    }
    private var failedPin by mutableStateOf<Pair<BookIdentity.Remote, LocalPinFailure>?>(null)
    private var failedPinOwner: (() -> Boolean)? by mutableStateOf(null)
    internal val localPinFailure: LocalPinFailure?
        get() = failedPin?.takeIf { !disposed && it.first == selectedBook?.identity && failedPinOwner?.invoke() == true }?.second

    internal fun recordLocalPinFailure(book: SourceBookSummary, safeCode: String, current: () -> Boolean): Boolean {
        val result = when (safeCode) {
            "remote-unresolved-local-pin-failed" -> LocalPinFailure.UNRESOLVED
            "remote-confirmed-local-pin-failed" -> LocalPinFailure.CONFIRMED
            else -> return false
        }
        if (!disposed && selectedBook?.identity == book.identity && current()) {
            failedPinOwner = current
            failedPin = book.identity to result
        }
        return true
    }
    private var disposed = false
    var mutation: DetailMutationStatus?
        get() = mutationStatus?.takeIf { mutationOwner?.invoke() != false }
        private set(value) {
            mutationOwner = null
            mutationStatus = value
        }
    var tagSearchAvailable by mutableStateOf(false)
        private set
    val unreadOnly: StateFlow<Boolean> = savedState.getStateFlow(UnreadOnlyKey, false)
    fun sourceUnavailable() {
        requestGeneration++
        clearFavoriteReadRecovery()
        clearReadVerification()
        directoryRefreshFailure = null
        val failure = SourceBookState.Failure(SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
            SourceDiagnostic("detail-source-unavailable", "detail-restore", "requested-source-unavailable"))
        state = failure
        directoryState = failure
        tagSearchAvailable = false
    }
    val descending: StateFlow<Boolean> = savedState.getStateFlow(DescendingKey, false)
    val tagEditorOpen: StateFlow<Boolean> = savedState.getStateFlow(TagEditorOpenKey, false)
    val tagDraft: StateFlow<String> = savedState.getStateFlow(TagDraftKey, "")
    private var requestGeneration = 0L
    private var directoryRequestGeneration = 0L
    private var requestOwner: (() -> Boolean)? = flow.operationPackage?.let(flow::controlledBrowserOwner)
    internal val hasCurrentSession: Boolean get() = requestOwner?.invoke() != false
    private var requestPackageRevision: String? = flow.operationPackage?.packageSha256
    private var loadMutation: DetailLoadMutationToken? = null
    private var fullLoad: DetailLoad? = null
    private var pendingDirectoryRead: DirectoryRead? = null

    var cacheState: DetailCacheState by mutableStateOf(DetailCacheState())
        private set
    private var cacheScope: DetailCacheContext? = null
    private var enteringCache = false
    private var cacheGeneration = 0L
    private var cacheJob: Job? = null
    @Volatile private var visibleChapters: Set<String> = emptySet()

    fun prioritizeVisibleChapters(ids: Set<String>) { visibleChapters = ids }

    val selectedBook: SourceBookSummary?
        get() = flow.selectedBook?.takeIf { routeSummary == null || it.identity == routeSummary.identity }
    val selectedChapter: SourceChapter?
        get() = flow.selectedChapter
    private val admittedDetail: SourceBookDetail?
        get() = (state as? SourceBookState.Content)?.value
            ?.takeIf { it.summary.identity == selectedBook?.identity }
    fun favoritePresence(packageInfo: VerifiedHxpPackage, identity: BookIdentity.Remote): Boolean? =
        if (!disposed && selectedBook?.identity == identity) flow.modern.favoritePresence(packageInfo, identity) else null
    val localState: DetailLocalState
        get() {
            val entry = flow.remoteLibrary.selectedLibraryEntry
            val progress = flow.selectedReadingProgress ?: entry?.progress
            return DetailLocalState(
                inLibrary = entry?.localMembership == true,
                localTagsEditable = admittedDetail != null,
                rating = entry?.rating,
                localTags = entry?.localTags?.toList().orEmpty(),
                readLater = selectedBook?.let { flow.remoteLibrary.selectedReadLater },
                progressKnown = flow.progressKnown,
                completedChaptersKnown = flow.completedChaptersKnown,
                progressChapterId = progress?.locator?.document?.contentId,
                progressChapterFraction = progress?.locator?.chapterProgress,
                completedChapterIds = flow.completedChapterIds,
                reconciliationOperation = flow.remoteLibrary.selectedBookReconciliationOperation,
                reconciliation = flow.remoteLibrary.selectedBookReconciliation?.name,
                remoteRemoveEnabled = flow.operationPackage?.let { packageInfo ->
                    if (packageInfo.sourcePolicy != null) flow.modern.favoriteWriteUnavailableReason(packageInfo, false) == null
                    else flow.remoteLibrary.selectedBookRemoveWritesRemote
                } == true,
                remoteMoveEnabled = flow.remoteLibrary.selectedBookMoveWritesRemote,
                reconciliationReadOnly = flow.remoteLibrary.selectedBookReconciliationReadOnly || flow.operationPackage?.sourcePolicy != null,
            )
        }

    fun toggleUnreadOnly() {
        savedState[UnreadOnlyKey] = !unreadOnly.value
    }

    fun toggleOrder() {
        savedState[DescendingKey] = !descending.value
    }
    /** One freshness attempt per mounted Detail entry; recomposition and recovery do not loop it. */
    suspend fun loadOnEntry(packageInfo: VerifiedHxpPackage, entryToken: Any, offlineOnly: Boolean = false, favoriteOpen: Boolean = false) {
        val packageChanged = !offlineOnly && requestPackageRevision != packageInfo.packageSha256
        if (!matchesEntry(packageInfo)) { sourceUnavailable(); return }
        if (lastEntryLoadToken === entryToken && requestOwner?.invoke() == true && !packageChanged &&
            !flow.selectionPending && offlineOnly == offlineReading) return
        lastEntryLoadToken = entryToken
        if (requestOwner?.invoke() == false || packageChanged) {
            state = SourceBookState.Loading
            directoryState = SourceBookState.Loading
            directoryRefreshFailure = null
        }
        if (favoriteOpen && !offlineOnly) {
            // A live mirror tap must stay on its captured session, never reopen under a new actor.
            if (requestOwner?.invoke() != true || !matchesEntry(packageInfo)) { sourceUnavailable(); return }
            invalidateCacheIfBookChanged()
            loadAll(offlineOnly)
            return
        }
        val loadedDetail = (state as? SourceBookState.Content)?.value
        val loadedIdentity = loadedDetail?.summary?.identity
        val needsLoad = selectedBook == null || flow.selectionPending || packageChanged || loadedIdentity != null && loadedIdentity != selectedBook?.identity ||
            state !is SourceBookState.Content && state !is SourceBookState.Failure
        if (needsLoad) {
            if (!restoreSelection(packageInfo, SourceRestorationTarget.DETAIL)) return
            invalidateCacheIfBookChanged()
            loadAll(offlineOnly)
        } else {
            val book = selectedBook
            val loadedDirectory = (directoryState as? SourceBookState.Content)?.takeIf { it.value.bookIdentity == book?.identity }
            val online = flow.isDeviceOnline()
            val effectiveOffline = offlineOnly || !online
            val requiresVerification = book != null && flow.requiresOwnerVerification(book.identity.sourceId)
            val now = flow.clockEpochMillis()
            val detailDecision = if (book == null || loadedDetail == null) FreshnessDecision.OFFLINE_USE_CACHE else evaluateFreshness(
                fetchedAtEpochMillis = flow.detailFetchedAtEpochMillis,
                nowEpochMillis = now,
                thresholdMillis = DETAIL_FRESHNESS_MILLIS,
                isOnline = !effectiveOffline,
                manualRefresh = false,
                requiresVerificationOrUid = requiresVerification,
            )
            val directoryDecision = if (book == null) FreshnessDecision.OFFLINE_USE_CACHE else evaluateFreshness(
                fetchedAtEpochMillis = flow.directoryFetchedAtEpochMillis.takeIf { loadedDirectory != null },
                nowEpochMillis = now,
                thresholdMillis = DETAIL_FRESHNESS_MILLIS,
                isOnline = !effectiveOffline,
                manualRefresh = false,
                requiresVerificationOrUid = requiresVerification,
            )
            if (loadedDetail != null && detailDecision == FreshnessDecision.STALE_FETCH) {
                loadAll(offlineOnly)
            } else if ((loadedDirectory != null && directoryDecision == FreshnessDecision.STALE_FETCH) || needsDirectoryLoad()) {
                loadDirectory(offlineOnly)
            }
        }
    }

    internal fun hasAuthFailure(): Boolean =
        (state as? SourceBookState.Failure)?.code.isAuthFailure() ||
            (directoryState as? SourceBookState.Failure)?.code.isAuthFailure() ||
            directoryRefreshFailure?.code.isAuthFailure()

    internal suspend fun retryAfterVerification(packageInfo: VerifiedHxpPackage, entryToken: Any) {
        lastEntryLoadToken = entryToken
        if ((state as? SourceBookState.Failure)?.code.isAuthFailure()) {
            restore(packageInfo)
            return
        }
        if (!restoreSelection(packageInfo, SourceRestorationTarget.DETAIL)) return
        requestOwner = flow.operationPackage?.let(flow::controlledBrowserOwner)
        requestPackageRevision = flow.operationPackage?.packageSha256
        if ((directoryState as? SourceBookState.Failure)?.code.isAuthFailure() ||
            directoryRefreshFailure?.code.isAuthFailure()
        ) {
            loadDirectory(manualRefresh = true)
        } else {
            loadAll()
        }
    }

    private fun SourceErrorCode?.isAuthFailure(): Boolean =
        this == SourceErrorCode.VERIFICATION_REQUIRED || this == SourceErrorCode.SESSION_REQUIRED

    private fun publishDirectoryResult(result: SourceBookState<SourceDirectory>, previous: SourceBookState.Content<SourceDirectory>?) {
        directoryRefreshFailure = (result as? SourceBookState.Failure)?.takeIf { previous != null }
        directoryState = if (result is SourceBookState.Failure && previous != null) previous else result
    }

    private fun matchesEntry(packageInfo: VerifiedHxpPackage): Boolean =
        savedState.get<String>(DetailSourceIdKey)?.let { it == packageInfo.manifest.sourceId.value } != false &&
            savedState.get<String>(DetailPackageShaKey)?.let { it == packageInfo.packageSha256 } != false &&
            savedState.get<String>(DetailGrantKey)?.let { it == packageInfo.effectiveGrantFingerprint.orEmpty() } != false &&
            (!savedState.contains(DetailSummaryKey) || SourceGatewayFactory.admitsSavedNavigation(
                flow.applicationContext, packageInfo, savedState[DetailHandoverKey]))

    private suspend fun restoreSelection(packageInfo: VerifiedHxpPackage, target: SourceRestorationTarget): Boolean {
        if (!matchesEntry(packageInfo)) { sourceUnavailable(); return false }
        val routeBook = routeSummary
        if (savedState.contains(DetailSummaryKey) && routeBook?.identity?.sourceId != packageInfo.manifest.sourceId.value) {
            sourceUnavailable()
            return false
        }
        val snapshot = routeBook?.let { SourceFlowSnapshot(it, null, savedState[DetailHandoverKey]) }
        flow.restoreFor(target, packageInfo, snapshot)
        currentCoroutineContext().ensureActive()
        if (disposed) return false
        if (selectedBook?.identity?.sourceId != packageInfo.manifest.sourceId.value ||
            routeBook != null && selectedBook?.identity != routeBook.identity || !flow.controlledBrowserOwner(packageInfo)()) {
            sourceUnavailable()
            return false
        }
        return true
    }

    suspend fun restore(
        packageInfo: VerifiedHxpPackage,
        target: SourceRestorationTarget = SourceRestorationTarget.DETAIL,
    ) {
        if (!restoreSelection(packageInfo, target)) return
        invalidateCacheIfBookChanged()
        loadAll()
    }


    suspend fun loadAll(
        offlineOnly: Boolean = false,
        operation: DetailMutationOperation? = null,
        refreshMetadata: Boolean = operation == DetailMutationOperation.REFRESH_DETAIL,
        retryCovers: Boolean = false,
    ) {
        val running = currentFullLoad()
        if (running != null && running.offlineOnly == offlineOnly && (
                (running.operation == operation && running.refreshMetadata == refreshMetadata) ||
                    (operation == DetailMutationOperation.REFRESH_DETAIL && running.fetchingDetail && running.fetchingDirectory)
                )
        ) {
            if (operation == DetailMutationOperation.REFRESH_DETAIL) {
                if (retryCovers) flow.retryFailedVisibleCovers()
                if (running.mutationToken == null && (mutation?.phase != DetailMutationPhase.WORKING || loadMutation != null)) {
                    selectedBook?.let { book ->
                        val promoted = DetailLoadMutationToken(running.generation, book.identity, operation)
                        running.mutationToken = promoted
                        loadMutation = promoted
                        mutation = DetailMutationStatus(operation, DetailMutationPhase.WORKING)
                    }
                }
            }
            return
        }
        val token = DetailLoad(flow.selectionGeneration, requireNotNull(currentCoroutineContext()[Job]),
            offlineOnly, operation, refreshMetadata)
        fullLoad = token
        try {
            withSourceNativeReadOperation {
                SourceReadTrace.operation(SourceReadTrace.Operation.DETAIL) {
                    coroutineScope { loadAllBody(offlineOnly, operation, refreshMetadata, retryCovers, this, token) }
                }
            }
        } finally {
            if (fullLoad === token) fullLoad = null
        }
    }

    private fun currentFullLoad(): DetailLoad? = fullLoad?.takeIf {
        it.selection == flow.selectionGeneration && it.job.isActive && requestOwner?.invoke() != false
    }

    private suspend fun loadAllBody(offlineOnly: Boolean, operation: DetailMutationOperation?, refreshMetadata: Boolean,
        retryCovers: Boolean, readScope: CoroutineScope, loadToken: DetailLoad) {
        val book = selectedBook ?: return
        if (operation != null && mutation?.phase == DetailMutationPhase.WORKING && loadMutation == null) return
        if (retryCovers) flow.retryFailedVisibleCovers()
        offlineReading = offlineOnly
        val generation = ++requestGeneration
        loadToken.generation = generation
        if (requestOwner?.invoke() == false) {
            state = SourceBookState.Loading
            directoryState = SourceBookState.Loading
        }
        requestOwner = flow.operationPackage?.let(flow::controlledBrowserOwner)
        requestPackageRevision = flow.operationPackage?.packageSha256
        val online = flow.isDeviceOnline()
        val effectiveOffline = offlineOnly || !online
        val directoryRead = startDirectoryRead(generation, book, requestOwner)
        val initialToken = operation?.let { DetailLoadMutationToken(generation, book.identity, it) }
        if (loadToken.mutationToken == null && initialToken != null) {
            loadToken.mutationToken = initialToken
        }
        var directoryRequest: Deferred<SourceBookState<SourceDirectory>>? = null
        fun loadCurrent() = loadToken.selection == flow.selectionGeneration && isCurrent(generation, book)
        try {
            var libraryBookBefore = flow.remoteLibrary.selectedLibraryEntry?.book
            flow.prepareDetail(book.identity, offlineOnly = effectiveOffline,
                entryScope = readScope,
                onSelectionReady = { libraryBookBefore = flow.remoteLibrary.selectedLibraryEntry?.book },
                onDetail = { state = SourceBookState.Content(it) },
                onDirectory = { if (directoryRead.isCurrent()) directoryState = SourceBookState.Content(it) },
            ) {
                if (!loadCurrent())
                    throw CancellationException("Detail entry retired")
            }
            if (!loadCurrent()) return
            state = (flow.detailState as? SourceBookState.Content)?.takeIf { it.value.summary.identity == book.identity }
                ?: admittedDetail?.let { SourceBookState.Content(it) } ?: SourceBookState.Loading
            val previousDetail = (state as? SourceBookState.Content)?.takeIf { it.value.summary.identity == book.identity }
            savedState.remove<String>(NativeReadSessionOnlyKey)
            clearSurfaceReadVerification(detail = true)
            val previousDirectory = if (directoryRead.isCurrent()) {
                clearSurfaceReadVerification(detail = false)
                directoryRefreshFailure = null
                val cachedDirectory = (flow.directoryState as? SourceBookState.Content)?.takeIf { it.value.bookIdentity == book.identity }
                    ?: (directoryState as? SourceBookState.Content)?.takeIf { it.value.bookIdentity == book.identity }
                directoryState = cachedDirectory ?: SourceBookState.Loading
                cachedDirectory
            } else null
            val now = flow.clockEpochMillis()
            val requiresVerification = flow.requiresOwnerVerification(book.identity.sourceId)
            val detailDecision = evaluateFreshness(
                fetchedAtEpochMillis = flow.detailFetchedAtEpochMillis.takeIf { previousDetail != null },
                nowEpochMillis = now,
                thresholdMillis = DETAIL_FRESHNESS_MILLIS,
                isOnline = !effectiveOffline,
                manualRefresh = refreshMetadata,
                requiresVerificationOrUid = requiresVerification,
            )
            val directoryDecision = evaluateFreshness(
                fetchedAtEpochMillis = flow.directoryFetchedAtEpochMillis.takeIf { previousDirectory != null },
                nowEpochMillis = now,
                thresholdMillis = DETAIL_FRESHNESS_MILLIS,
                isOnline = !effectiveOffline,
                manualRefresh = refreshMetadata,
                requiresVerificationOrUid = requiresVerification,
            )
            val needDetailFetch = previousDetail == null || detailDecision == FreshnessDecision.STALE_FETCH
            val needDirectoryFetch = previousDirectory == null || directoryDecision == FreshnessDecision.STALE_FETCH
            if (needDetailFetch) loadToken.fetchingDetail = true
            if (needDirectoryFetch) loadToken.fetchingDirectory = true
            val activeToken = loadToken.mutationToken
            retireLoadMutation()
            if (activeToken != null) {
                loadMutation = activeToken
                mutation = DetailMutationStatus(activeToken.operation, DetailMutationPhase.WORKING)
            }
            suspend fun requestDirectorySurface(): SourceBookState<SourceDirectory> {
                try {
                    val result = flow.requestDirectory(book, effectiveOffline, current = directoryRead::isCurrent) { error ->
                        if (directoryRead.isCurrent()) retainReadVerification(error, detail = false)
                    }
                    if (directoryRead.isCurrent()) publishDirectoryResult(result, previousDirectory)
                    return result
                } finally {
                    // Directory can finish while metadata is still loading. Release only this read's reservation.
                    finishDirectoryRead(directoryRead)
                }
            }
            if (!online && !offlineOnly && (operation == DetailMutationOperation.REFRESH_DETAIL || refreshMetadata) && previousDetail != null) {
                val offlineFailure = SourceBookState.Failure(
                    SourceErrorCode.NETWORK_OFFLINE,
                    SourceDiagnostic("offline-detail", "detail-refresh", "network-offline"),
                )
                state = previousDetail
                val directoryAvailable = admittedDetail?.directoryAvailable ?: previousDetail.value.directoryAvailable
                if (!directoryAvailable) {
                    if (directoryRead.isCurrent()) directoryState = SourceBookState.Loading
                } else if (previousDirectory == null && directoryRead.isCurrent()) {
                    requestDirectorySurface()
                }
                if (libraryBookBefore != flow.remoteLibrary.selectedLibraryEntry?.book) onLibraryChanged()
                loadToken.mutationToken?.let { completeLoadMutation(it, refreshStatus(it, offlineFailure)) }
                return
            }
            val descriptorTask = if (effectiveOffline || (!needDetailFetch && !needDirectoryFetch && previousDetail?.value?.tags.isNullOrEmpty())) null else readScope.async {
                val resolved = try { flow.searchDescriptor() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: SourceException) { null }
                if (loadCurrent()) {
                    tagSearchAvailable = resolved?.queryKinds?.contains(org.tsuyomi.shared.sourcecontract.SourceSearchKind.TAG) == true
                }
                resolved
            }
            val descriptor = if (needDirectoryFetch && needDetailFetch && descriptorTask != null) {
                descriptorTask.await().also { if (!loadCurrent()) return }
            } else null
            if (!effectiveOffline && descriptor?.directoryAvailable == true &&
                needDirectoryFetch && needDetailFetch &&
                flow.independentDetailDirectoryRequests(book)) {
                if (directoryRead.isCurrent()) directoryRequest = readScope.async { requestDirectorySurface() }
            }
            if (!loadCurrent()) return
            val requestedDetail = if (previousDetail != null && detailDecision != FreshnessDecision.STALE_FETCH) previousDetail
            else flow.requestDetail(
                book,
                effectiveOffline,
                refreshMetadata = refreshMetadata || previousDetail != null,
                cacheChecked = true,
                onAdmitted = { if (loadCurrent()) state = SourceBookState.Content(it) },
                current = ::loadCurrent,
            ) { error ->
                if (loadCurrent()) retainReadVerification(error, detail = true)
            }
            if (!loadCurrent()) {
                abandonLoadMutation(loadToken.mutationToken)
                return
            }
            val nextDetail = if (requestedDetail is SourceBookState.Failure && previousDetail != null) {
                previousDetail
            } else {
                requestedDetail
            }
            state = nextDetail
            // Finish the pause before recovery navigation can cancel a later suspended read.
            if (nextDetail is SourceBookState.Failure && detailReadVerification != null && readRecoveryCurrent?.invoke() == true) {
                loadToken.mutationToken?.let { completeLoadMutation(it, DetailMutationStatus(it.operation, DetailMutationPhase.ERROR, "source-read-failed")) }
                return
            }
            val resolvedDescriptor = descriptor ?: if (needDirectoryFetch && nextDetail !is SourceBookState.Content) {
                descriptorTask?.await()
            } else {
                descriptorTask?.takeIf { it.isCompleted }?.await()
            }
            val directoryAvailable = resolvedDescriptor?.directoryAvailable ?: (nextDetail as? SourceBookState.Content)?.value?.directoryAvailable ?: true
            if (!directoryAvailable) {
                if (directoryRead.isCurrent()) directoryState = SourceBookState.Loading
                if (libraryBookBefore != flow.remoteLibrary.selectedLibraryEntry?.book) onLibraryChanged()
                loadToken.mutationToken?.let { completeLoadMutation(it, refreshStatus(it, requestedDetail as? SourceBookState.Failure)) }
                return
            }
            if (!directoryRead.isCurrent()) {
                abandonLoadMutation(loadToken.mutationToken)
                if (libraryBookBefore != flow.remoteLibrary.selectedLibraryEntry?.book) onLibraryChanged()
                return
            }
            val requestedDirectory = if (previousDirectory != null && directoryDecision != FreshnessDecision.STALE_FETCH) {
                finishDirectoryRead(directoryRead)
                previousDirectory
            } else {
                directoryRequest?.await() ?: requestDirectorySurface()
            }
            if (!directoryRead.isCurrent()) {
                abandonLoadMutation(loadToken.mutationToken)
                return
            }
            if (libraryBookBefore != flow.remoteLibrary.selectedLibraryEntry?.book) onLibraryChanged()
            loadToken.mutationToken?.let { completeLoadMutation(it,
                refreshStatus(it, requestedDetail as? SourceBookState.Failure ?: requestedDirectory as? SourceBookState.Failure)) }
        } catch (cancelled: CancellationException) {
            abandonLoadMutation(loadToken.mutationToken)
            if (isCurrent(generation, book)) {
                clearSurfaceReadVerification(detail = true)
                if (directoryRead.isCurrent()) clearSurfaceReadVerification(detail = false)
            }
            throw cancelled
        } catch (error: Throwable) {
            loadToken.mutationToken?.let {
                completeLoadMutation(it, DetailMutationStatus(it.operation, DetailMutationPhase.ERROR, "source-read-failed"))
            }
            throw error
        } finally {
            directoryRequest?.cancel()
            finishDirectoryRead(directoryRead)
        }
    }
    suspend fun acceptVerifiedDetailResult(packageInfo: VerifiedHxpPackage, entryToken: Any) {
        val book = selectedBook ?: return
        val verified = (flow.detailState as? SourceBookState.Content)
            ?.takeIf { it.value.summary.identity == book.identity } ?: return
        val current = flow.controlledBrowserOwner(packageInfo)
        if (disposed || !current()) return
        val generation = ++requestGeneration
        val selection = flow.selectionGeneration
        fun stillCurrent() = flow.selectionGeneration == selection && isCurrent(generation, book)
        requestOwner = current
        requestPackageRevision = packageInfo.packageSha256
        state = verified
        if (flow.remoteLibrary.selectedLibraryEntry != null) onLibraryChanged()
        if (!stillCurrent()) return
        loadDirectory()
        // Consuming this result already did the mounted entry's directory freshness work.
        if (stillCurrent()) lastEntryLoadToken = entryToken
    }

    fun needsDirectoryLoad(): Boolean {
        if (admittedDetail?.directoryAvailable == false) return false
        val identity = selectedBook?.identity ?: return false
        return when (val current = directoryState) {
            SourceBookState.Loading -> true
            is SourceBookState.Content -> current.value.bookIdentity != identity
            is SourceBookState.Failure -> false
        }
    }

    suspend fun loadDirectory(offlineOnly: Boolean = false, manualRefresh: Boolean = false) {
        if (admittedDetail?.directoryAvailable == false) return
        val book = selectedBook ?: return
        if (pendingDirectoryRead?.isPending() == true) return
        offlineReading = offlineOnly
        val online = flow.isDeviceOnline()
        val effectiveOffline = offlineOnly || !online
        val directoryRead = startDirectoryRead(requestGeneration, book, flow.operationPackage?.let(flow::controlledBrowserOwner))
        savedState.remove<String>(NativeReadSessionOnlyKey)
        clearSurfaceReadVerification(detail = false)
        directoryRefreshFailure = null
        try {
            val previous = (directoryState as? SourceBookState.Content)?.takeIf { it.value.bookIdentity == book.identity }
            if (!online && !offlineOnly && manualRefresh && previous != null) {
                if (directoryRead.isCurrent()) {
                    directoryState = previous
                    directoryRefreshFailure = SourceBookState.Failure(
                        SourceErrorCode.NETWORK_OFFLINE,
                        SourceDiagnostic("directory-refresh", "directory", "offline"),
                    )
                }
                return
            }
            val descriptor = try { if (effectiveOffline) null else flow.searchDescriptor() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: SourceException) { null }
            if (!directoryRead.isCurrent()) return
            if (!(descriptor?.directoryAvailable ?: admittedDetail?.directoryAvailable ?: true)) return
            val decision = evaluateFreshness(
                fetchedAtEpochMillis = flow.directoryFetchedAtEpochMillis.takeIf { previous != null },
                nowEpochMillis = flow.clockEpochMillis(),
                thresholdMillis = DETAIL_FRESHNESS_MILLIS,
                isOnline = !effectiveOffline,
                manualRefresh = manualRefresh,
                requiresVerificationOrUid = flow.requiresOwnerVerification(book.identity.sourceId),
            )
            if (previous != null && decision != FreshnessDecision.STALE_FETCH) {
                return
            }
            if (previous == null) directoryState = SourceBookState.Loading
            val requestedDirectory = flow.requestDirectory(book, effectiveOffline, current = directoryRead::isCurrent) { error ->
                if (directoryRead.isCurrent()) retainReadVerification(error, detail = false)
            }
            if (directoryRead.isCurrent()) publishDirectoryResult(requestedDirectory, previous)
        } finally {
            finishDirectoryRead(directoryRead)
        }
    }
    suspend fun resumeDirectoryIfNeeded(): Boolean {
        if (!needsDirectoryLoad()) return false
        loadDirectory()
        return true
    }

    fun acceptVerifiedDirectoryResult() {
        directoryRequestGeneration++
        val candidate = flow.directoryState
        directoryRefreshFailure = null
        directoryState = when (candidate) {
            is SourceBookState.Content -> if (candidate.value.bookIdentity == selectedBook?.identity) {
                candidate
            } else {
                SourceBookState.Loading
            }
            is SourceBookState.Failure -> candidate
            SourceBookState.Loading -> SourceBookState.Loading
        }
    }


    suspend fun execute(command: String) {
        when (runCatching { Command.valueOf(command) }.getOrNull() ?: return) {
            Command.ADD_TO_LIBRARY -> mutate(DetailMutationOperation.ADD_TO_LIBRARY) {
                check(flow.addSelectedBook(admittedDetail) == RemoteAddUiResult.LocalOnly)
                failedPin = null
                failedPinOwner = null
            }
            Command.REMOVE_FROM_LIBRARY -> mutate(DetailMutationOperation.REMOVE_FROM_LIBRARY) {
                check(flow.removeSelectedBook()) { "Book is not in library" }
            }
            Command.CACHE_DETAIL -> enterCacheSelection()
            Command.REFRESH_DETAIL -> if (!cacheState.working) loadAll(operation = DetailMutationOperation.REFRESH_DETAIL, retryCovers = true)
        }
    }

    suspend fun setRating(rating: Int?) = mutate(DetailMutationOperation.SET_RATING) {
        flow.setSelectedRating(rating)
    }

    suspend fun addTag(tag: String) = mutate(DetailMutationOperation.ADD_TAG) {
        flow.addSelectedLocalTag(requireNotNull(admittedDetail) { "Book detail is not available for local tags" }, tag)
    }

    fun openTagEditor() {
        if (admittedDetail == null) return
        savedState[TagEditorOpenKey] = true
    }

    fun updateTagDraft(value: String) {
        if (tagEditorOpen.value) savedState[TagDraftKey] = value.take(MaxTagLength)
    }

    fun dismissTagEditor() {
        savedState[TagEditorOpenKey] = false
        savedState[TagDraftKey] = ""
    }

    suspend fun confirmTagEditor() {
        val tag = tagDraft.value.trim()
        if (!tagEditorOpen.value || tag.isEmpty() || mutation?.phase == DetailMutationPhase.WORKING) return
        addTag(tag)
        if (mutation?.operation == DetailMutationOperation.ADD_TAG && mutation?.phase == DetailMutationPhase.SUCCESS) {
            dismissTagEditor()
        }
    }
    suspend fun setReadLater(identity: BookIdentity.Remote, enabled: Boolean) {
        val book = selectedBook?.takeIf { it.identity == identity } ?: return
        if (disposed || flow.remoteLibrary.selectedReadLater == null) return
        mutate(DetailMutationOperation.TOGGLE_READ_LATER) {
            flow.setSelectedReadLater(book, enabled) { !disposed }
        }
    }

    internal fun chapterForReading(packageInfo: VerifiedHxpPackage, identity: BookIdentity.Remote, id: String): SourceChapter? {
        if (disposed || !hasCurrentSession || selectedBook?.identity != identity || !matchesEntry(packageInfo)) return null
        return (directoryState as? SourceBookState.Content)?.value?.takeIf { it.bookIdentity == identity }
            ?.chapters?.firstOrNull { it.chapterId == id }
    }

    /** A cold Detail can request a lease but cannot infer authority from the displayed mirror. */
    fun prepareFavoriteAdd(
        packageInfo: VerifiedHxpPackage,
        book: SourceBookSummary,
        options: org.tsuyomi.shared.librarydomain.SourceRemotePolicy,
        foreground: () -> Boolean,
    ): (suspend () -> org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease?)? {
        val selection = flow.favoriteSelectionOwner(book)
        val source = flow.controlledBrowserOwner(packageInfo)
        fun current() = !disposed && selection() && foreground() && source()
        if (!current() || flow.modern.working || mutation?.phase == DetailMutationPhase.WORKING) return null
        val prepare = flow.modern.prepareFavoriteAction(packageInfo, book, true, options) ?: return null
        return {
            if (!current()) null else prepare()?.takeIf { current() }
        }
    }

    suspend fun addBookToWebsite(
        book: SourceBookSummary,
        directUserLease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease,
        pinLocalBook: Boolean = false,
        foreground: () -> Boolean = { true },
    ) {
        if (selectedBook?.identity != book.identity) return
        val selection = flow.favoriteSelectionOwner(book)
        mutateRemote(DetailMutationOperation.ADD_TO_REMOTE, directUserLease.nativeCookieCustody, foreground) {
            flow.modern.setFavorite(book, true, directUserLease, pinLocalBook = pinLocalBook) {
                !disposed && selection() && foreground()
            }
        }
    }

    fun favoriteActionUnavailable(book: SourceBookSummary, present: Boolean, safeCode: String) {
        if (mutation?.phase == DetailMutationPhase.WORKING) return
        val packageInfo = flow.operationPackage ?: return
        val sourceOwner = flow.controlledBrowserOwner(packageInfo)
        val authority = flow.modern.authorityGeneration
        val current = { !disposed && selectedBook?.identity == book.identity && sourceOwner() &&
            (packageInfo.sourcePolicy == null || flow.modern.authorityGeneration == authority) }
        if (!current()) return
        mutation = DetailMutationStatus(
            if (present) DetailMutationOperation.ADD_TO_REMOTE else DetailMutationOperation.REMOVE_FROM_REMOTE,
            DetailMutationPhase.ERROR, safeCode,
        )
        mutationOwner = current
    }

    suspend fun removeSelectedBookFromWebsite(
        directUserLease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease? = null,
        foreground: () -> Boolean = { true },
    ) {
        val book = selectedBook ?: return
        val selection = flow.favoriteSelectionOwner(book)
        mutateRemote(DetailMutationOperation.REMOVE_FROM_REMOTE, directUserLease?.nativeCookieCustody, foreground) {
            if (directUserLease != null) flow.modern.setFavorite(book, false, directUserLease) { !disposed && selection() && foreground() }
            else flow.removeBookFromWebsite(book, displayOwner = { !disposed && selection() && foreground() })
        }
    }

    suspend fun moveSelectedBookOnWebsite(targetId: String, targetName: String, foreground: () -> Boolean = { true }) {
        val book = selectedBook ?: return
        val selection = flow.favoriteSelectionOwner(book)
        mutateRemote(DetailMutationOperation.MOVE_REMOTE, foreground = foreground) {
            flow.moveSelectedBookOnWebsite(targetId, targetName) { !disposed && selection() && foreground() }
        }
    }

    suspend fun retryRemoteReconciliation(options: org.tsuyomi.shared.librarydomain.SourceRemotePolicy?) = mutateRemote(DetailMutationOperation.RECONCILE_RETRY) {
        flow.retryRemoteMutation(options = options)
    }
    suspend fun resyncRemoteLibrary(packageInfo: VerifiedHxpPackage, options: org.tsuyomi.shared.librarydomain.SourceRemotePolicy?): Boolean {
        val book = selectedBook ?: return false
        if (book.identity.sourceId != packageInfo.manifest.sourceId.value) return false
        if (packageInfo.sourcePolicy != null) {
            val result = flow.modern.reconcileFavorite(book, options ?: return false)
            if (!flow.modern.canPublishFavoriteResult(book.identity)) return false
            flow.remoteLibrary.refreshSelection(book)
            if (flow.modern.canNotifyLocalPublication(book.identity.sourceId)) onLibraryChanged()
            return result == RemoteMutationUiResult.CurrentStateObserved || result == RemoteMutationUiResult.Confirmed
        }
        return refreshLegacyFavorites(packageInfo) is RemoteLibrarySnapshotRefreshResult.Success
    }

    suspend fun refreshLegacyFavorites(
        packageInfo: VerifiedHxpPackage,
        foreground: () -> Boolean = { true },
    ): RemoteLibrarySnapshotRefreshResult {
        val book = selectedBook?.takeIf { it.identity.sourceId == packageInfo.manifest.sourceId.value }
            ?: return RemoteLibrarySnapshotRefreshResult.Failure("source-changed")
        val current = flow.controlledBrowserOwner(packageInfo)
        if (disposed || !current()) return RemoteLibrarySnapshotRefreshResult.Cancelled
        fun ownsDetail() = !disposed && foreground() && current() && selectedBook?.identity == book.identity
        return flow.refreshRemoteLibrarySnapshot(packageInfo, ::ownsDetail).also { result ->
            if (result is RemoteLibrarySnapshotRefreshResult.Success && ownsDetail()) {
                flow.remoteLibrary.refreshSelection(book)
                if (ownsDetail()) onLibraryChanged()
            }
        }
    }
    /** Explicit read recovery; a renewed read keeps its admitted traversal/budget inside fresh Detail ownership. */
    suspend fun refreshFavoriteMembership(
        packageInfo: VerifiedHxpPackage,
        recoveryOwnerId: String,
        renewedRead: (suspend () -> Unit)? = null,
        renewedEntryToken: Any? = null,
        foreground: () -> Boolean = { true },
    ) {
        val book = selectedBook ?: return
        if (disposed || packageInfo.sourcePolicy?.favorites == null || book.identity.sourceId != packageInfo.manifest.sourceId.value) return
        val current = flow.controlledBrowserOwner(packageInfo)
        if (!foreground() || !current()) return
        val recovery = FavoriteReadRecovery(book.identity, packageInfo, recoveryOwnerId, current)
        favoriteReadRecovery = recovery
        savedState[DetailFavoriteReadPendingKey] = true
        try {
            if (renewedRead == null) flow.modern.pullFavorites(recoveryOwnerId) {
                favoriteReadRecovery === recovery && !disposed && foreground() && selectedBook?.identity == book.identity && current()
            } else renewedRead()
            if (favoriteReadRecovery !== recovery || disposed || !foreground() || selectedBook?.identity != book.identity || !current() || flow.modern.failure != null ||
                !flow.modern.canPublishFavoriteResult(book.identity)) return
            if (renewedRead != null) {
                val generation = ++requestGeneration
                directoryRequestGeneration++
                // Re-admit durable content, never transfer the retired session's live ownership.
                flow.prepareDetail(book.identity)
                if (favoriteReadRecovery !== recovery || disposed || generation != requestGeneration ||
                    selectedBook?.identity != book.identity || !current() || !flow.modern.canPublishFavoriteResult(book.identity)) return
                val restoredDetail = (flow.detailState as? SourceBookState.Content)?.takeIf { it.value.summary.identity == book.identity }
                val restoredDirectory = (flow.directoryState as? SourceBookState.Content)?.takeIf { it.value.bookIdentity == book.identity }
                requestOwner = current
                requestPackageRevision = packageInfo.packageSha256
                state = restoredDetail ?: SourceBookState.Loading
                directoryState = restoredDirectory ?: SourceBookState.Loading
                directoryRefreshFailure = null
                lastEntryLoadToken = if (restoredDetail != null && (!restoredDetail.value.directoryAvailable || restoredDirectory != null))
                    renewedEntryToken else null
            }
            flow.remoteLibrary.refreshSelection(book)
            if (favoriteReadRecovery === recovery && !disposed && selectedBook?.identity == book.identity && current() && flow.modern.canNotifyLocalPublication(book.identity.sourceId))
                onLibraryChanged()
        } catch (cancelled: CancellationException) {
            if (favoriteReadRecovery === recovery) clearFavoriteReadRecovery()
            throw cancelled
        } finally {
            recovery.inFlight = false
            if (favoriteReadRecovery === recovery && (!current() || flow.modern.readVerification("favorites", recoveryOwnerId) == null))
                clearFavoriteReadRecovery()
        }
    }



    fun dispose() {
        requestGeneration++
        disposed = true
        flow.modern.clearRetiredFavoriteTarget()
        clearFavoriteReadRecovery()
        mutation = null
        clearReadVerification()
        retireLoadMutation()
        clearCacheState()
    }

    suspend fun handleCacheAction(action: DetailCacheAction) {
        if (!cacheState.selecting) return
        if (cacheState.working) {
            if (action == DetailCacheAction.Cancel) cacheJob?.cancel()
            return
        }
        val context = cacheContext() ?: return
        if (!cacheState.selecting) return // Capturing a changed owner retires the old selection.
        when (action) {
            is DetailCacheAction.SetMode -> cacheState = cacheState.switchTo(action.mode)
            is DetailCacheAction.Toggle -> if (action.chapterId in context.ids && cacheState.eligible(action.chapterId)) {
                cacheState = cacheState.toggle(setOf(action.chapterId))
            }
            is DetailCacheAction.ToggleAll -> cacheState = cacheState.toggle(
                action.chapterIds.filterTo(linkedSetOf()) { it in context.ids && cacheState.eligible(it) },
            )
            DetailCacheAction.Start -> startSelectedChapterCache(context)
            DetailCacheAction.Cancel -> Unit
            DetailCacheAction.Close -> cacheState = DetailCacheState(
                chapters = cacheState.chapters, cachedChapterIds = cacheState.cachedChapterIds,
            )
        }
    }

    suspend fun refreshCachedChapterStatuses() {
        if (cacheState.working || enteringCache) return
        val context = cacheContext() ?: return
        scanCachedChapters(context)
    }

    private suspend fun enterCacheSelection() {
        if (cacheState.selecting || enteringCache) return
        val context = cacheContext() ?: return
        enteringCache = true
        try {
            if (scanCachedChapters(context)) cacheState = cacheState.copy(selecting = true)
        } finally {
            if (cacheScope === context) enteringCache = false
        }
    }

    private suspend fun scanCachedChapters(context: DetailCacheContext, readbacks: OfflineMediaReadbacks? = null): Boolean {
        val generation = ++cacheGeneration
        val cached = flow.cachedChapterIds(context.book.identity, context.ids, readbacks, { visibleChapters }) { partial ->
            if (partial.isNotEmpty()) withContext(Dispatchers.Main.immediate) {
                if (cacheRunCurrent(generation, context) && !cacheState.cachedChapterIds.containsAll(partial)) {
                    // Partial results only prove presence. Never discard a choice on an unscanned page.
                    cacheState = cacheState.reconcile(cacheState.cachedChapterIds + partial)
                }
            }
        }
        if (!cacheRunCurrent(generation, context)) return false
        cacheState = cacheState.reconcile(cached)
        return true
    }

    private suspend fun startSelectedChapterCache(context: DetailCacheContext) {
        if (cacheState.selectedChapterIds.isEmpty()) return
        val redownload = cacheState.mode == DetailCacheMode.REDOWNLOAD
        val queuedChapters = context.directory.chapters.filter {
            it.chapterId in cacheState.selectedChapterIds && cacheState.eligible(it.chapterId)
        }
        if (queuedChapters.isEmpty()) return
        if (offlineReading || (redownload && !flow.isDeviceOnline())) {
            cacheState = cacheState.copy(
                chapters = cacheState.chapters + queuedChapters.associate { it.chapterId to DetailChapterCachePhase.FAILED },
            )
            scanCachedChapters(context)
            return
        }
        val generation = ++cacheGeneration
        val job = currentCoroutineContext()[Job]
        val readbacks = OfflineMediaReadbacks()
        cacheJob = job
        cacheState = cacheState.copy(
            chapters = cacheState.chapters + queuedChapters.associate { it.chapterId to DetailChapterCachePhase.QUEUED },
            remaining = queuedChapters.size,
        )
        try {
            val revision = flow.sourceEnabledRevision(context.book.identity.sourceId)
            for (chapter in queuedChapters) {
                currentCoroutineContext().ensureActive()
                if (!cacheRunCurrent(generation, context)) return
                val id = chapter.chapterId
                cacheState = cacheState.copy(chapters = cacheState.chapters + (id to DetailChapterCachePhase.CACHING))
                if (offlineReading) break
                val target = OfflineMediaTarget()
                var result = ChapterCacheResult.CANCELLED
                try {
                    result = withBackgroundSourceRequests {
                        flow.cacheChapter(context.book, chapter, readbacks, redownload, context.directory, revision, target)
                    }
                } finally {
                    // Publication can precede a cancelled dispatcher handoff. Inventory cannot tell
                    // a completed replacement from the old, equally readable copy.
                    if (cacheRunCurrent(generation, context)) {
                        val phase = when {
                            target.accepted -> DetailChapterCachePhase.CACHED
                            result == ChapterCacheResult.FAILED -> DetailChapterCachePhase.FAILED
                            else -> DetailChapterCachePhase.CANCELLED
                        }
                        cacheState = cacheState.copy(
                            selectedChapterIds = if (target.accepted) cacheState.selectedChapterIds - id else cacheState.selectedChapterIds,
                            cachedChapterIds = if (target.accepted && !redownload) cacheState.cachedChapterIds + id else cacheState.cachedChapterIds,
                            chapters = cacheState.chapters + (id to phase),
                            remaining = cacheState.remaining - 1,
                        )
                    }
                }
                if (result == ChapterCacheResult.CANCELLED) break
            }
        } finally {
            if (cacheJob === job) cacheJob = null
            if (cacheRunCurrent(generation, context)) {
                if (cacheState.working) markWorkingChaptersCancelled()
                // A cancelled request may have already committed; recheck local availability, not attempt outcomes.
                withContext(NonCancellable) { scanCachedChapters(context, readbacks) }
            }
        }
    }

    private fun markWorkingChaptersCancelled() {
        cacheState = cacheState.copy(
            remaining = 0,
            chapters = cacheState.chapters.mapValues { (_, phase) ->
                when (phase) {
                    DetailChapterCachePhase.QUEUED, DetailChapterCachePhase.CACHING -> DetailChapterCachePhase.CANCELLED
                    else -> phase
                }
            },
        )
    }

    private fun cacheContext(): DetailCacheContext? {
        invalidateCacheIfBookChanged()
        cacheScope?.let { return it }
        val book = selectedBook ?: return null
        if (disposed || admittedDetail?.directoryAvailable == false || !hasCurrentSession) return null
        // Compose may retain a structurally equal directory on either side. Pin the exact flow instance for commit.
        val current = (flow.directoryState as? SourceBookState.Content)?.value
            ?.takeIf { it.bookIdentity == book.identity && it.supportsDetailCache(flow.operationPackage?.sourcePolicy?.forum != null) &&
                it == (directoryState as? SourceBookState.Content)?.value } ?: return null
        val owner = flow.operationPackage?.let(flow::controlledBrowserOwner) ?: return null
        return DetailCacheContext(book, current, flow.selectionGeneration, owner).also { cacheScope = it }
    }

    private fun cacheRunCurrent(generation: Long, context: DetailCacheContext): Boolean {
        if (cacheGeneration != generation || cacheScope !== context) return false
        invalidateCacheIfBookChanged()
        return cacheScope === context
    }

    private fun invalidateCacheIfBookChanged() {
        val scope = cacheScope ?: return
        if (disposed || scope.selection != flow.selectionGeneration || scope.book.identity != selectedBook?.identity ||
            scope.directory !== (flow.directoryState as? SourceBookState.Content)?.value ||
            admittedDetail?.directoryAvailable == false || !scope.owner()) clearCacheState()
    }

    private fun clearCacheState() {
        cacheGeneration += 1
        cacheJob?.cancel()
        cacheJob = null
        cacheScope = null
        enteringCache = false
        visibleChapters = emptySet()
        cacheState = DetailCacheState()
    }

    private class DetailCacheContext(
        val book: SourceBookSummary,
        val directory: SourceDirectory,
        val selection: Long,
        val owner: () -> Boolean,
    ) {
        val ids = directory.chapters.mapTo(linkedSetOf()) { it.chapterId }
    }

    private suspend fun mutateRemote(
        operation: DetailMutationOperation,
        custody: org.tsuyomi.core.network.ProtectedSourceCookieCustody? = null,
        foreground: () -> Boolean = { true },
        block: suspend () -> RemoteMutationUiResult,
    ) {
        if (mutation?.phase == DetailMutationPhase.WORKING) return
        val book = selectedBook ?: return
        val packageInfo = flow.operationPackage ?: return
        val sourceOwner = flow.controlledBrowserOwner(packageInfo)
        val authority = flow.modern.authorityGeneration
        val selection = flow.favoriteSelectionOwner(book)
        val current = {
            try {
                custody?.admit()
                !disposed && selection() && sourceOwner() && foreground() &&
                    (packageInfo.sourcePolicy == null || flow.modern.authorityGeneration == authority)
            } catch (_: CancellationException) { false }
            catch (_: org.tsuyomi.source.extensionmanager.SourceProjectionException) { false }
        }
        if (!current()) return
        val publicationBefore = flow.modern.localPublicationGeneration
        retireLoadMutation()
        val working = DetailMutationStatus(operation, DetailMutationPhase.WORKING)
        mutation = working
        mutationOwner = current
        var settled: RemoteMutationUiResult? = null
        fun complete(result: RemoteMutationUiResult) {
            if (mutationStatus !== working || mutationOwner !== current || !current()) return
            if (result == RemoteMutationUiResult.Confirmed && packageInfo.sourcePolicy != null &&
                flow.modern.confirmedFavoriteChanged(packageInfo, book.identity) == null) {
                abandonMutation(working)
                return
            }
            if (result is RemoteMutationUiResult.Failure && operation == DetailMutationOperation.ADD_TO_REMOTE &&
                recordLocalPinFailure(book, result.safeCode, current)) {
                mutation = null
                return
            }
            mutation = when (result) {
                RemoteMutationUiResult.Confirmed -> DetailMutationStatus(operation, DetailMutationPhase.SUCCESS,
                    reason = if (packageInfo.sourcePolicy != null && flow.modern.confirmedFavoriteChanged(packageInfo, book.identity) == false) {
                        if (operation == DetailMutationOperation.ADD_TO_REMOTE) org.tsuyomi.feature.book.DetailMutationReason.ALREADY_PRESENT
                        else org.tsuyomi.feature.book.DetailMutationReason.ALREADY_ABSENT
                    } else null)
                RemoteMutationUiResult.CurrentStateObserved -> DetailMutationStatus(operation, DetailMutationPhase.SUCCESS, "current-state-observed-prior-outcome-unknown")
                RemoteMutationUiResult.Unresolved ->
                    DetailMutationStatus(operation, DetailMutationPhase.ERROR, "remote-result-unresolved")
                RemoteMutationUiResult.Cancelled ->
                    DetailMutationStatus(operation, DetailMutationPhase.ERROR, "remote-operation-cancelled")
                is RemoteMutationUiResult.Failure ->
                    DetailMutationStatus(operation, DetailMutationPhase.ERROR, result.safeCode)
            }
            mutationOwner = if (result == RemoteMutationUiResult.Confirmed && packageInfo.sourcePolicy != null) {
                { current() && flow.modern.confirmedFavoriteChanged(packageInfo, book.identity) != null }
            } else current
        }
        try {
            val result = block()
            settled = result
            if (mutationStatus !== working || !current() ||
                (packageInfo.sourcePolicy != null && !flow.modern.canPublishFavoriteResult(book.identity))) return
            complete(result)
            val completed = mutationStatus
            flow.remoteLibrary.refreshSelection(book)
            if (mutationStatus !== completed || !current()) return
            if (packageInfo.sourcePolicy == null ||
                (flow.modern.localPublicationGeneration != publicationBefore && flow.modern.canNotifyLocalPublication(book.identity.sourceId))) onLibraryChanged()
        } catch (cancelled: CancellationException) {
            // A cancelled local refresh cannot undo a remote result already returned by the write.
            settled?.let { complete(it) }
            abandonMutation(working)
            throw cancelled
        } catch (_: Exception) {
            complete(settled ?: RemoteMutationUiResult.Failure("remote-write-failed"))
        }
    }

    private suspend fun mutate(operation: DetailMutationOperation, block: suspend () -> Unit) {
        if (mutation?.phase == DetailMutationPhase.WORKING) return
        retireLoadMutation()
        val working = DetailMutationStatus(operation, DetailMutationPhase.WORKING)
        mutation = working
        try {
            block()
            onLibraryChanged()
            if (mutationStatus === working) mutation = DetailMutationStatus(operation, DetailMutationPhase.SUCCESS)
        } catch (cancelled: CancellationException) {
            abandonMutation(working)
            throw cancelled
        } catch (_: Exception) {
            if (mutationStatus === working) mutation = DetailMutationStatus(operation, DetailMutationPhase.ERROR, "local-write-failed")
        }
    }

    private fun isCurrent(generation: Long, book: SourceBookSummary): Boolean =
        !disposed && generation == requestGeneration && selectedBook?.identity == book.identity && requestOwner?.invoke() != false

    private suspend fun startDirectoryRead(generation: Long, book: SourceBookSummary, owner: (() -> Boolean)?): DirectoryRead =
        DirectoryRead(generation, book, owner, requireNotNull(currentCoroutineContext()[Job])).also { pendingDirectoryRead = it }

    private fun finishDirectoryRead(read: DirectoryRead) {
        if (pendingDirectoryRead === read) pendingDirectoryRead = null
    }

    private inner class DirectoryRead(
        private val generation: Long,
        private val book: SourceBookSummary,
        private val owner: (() -> Boolean)?,
        private val job: Job,
    ) {
        private val epoch = ++directoryRequestGeneration

        fun isCurrent(): Boolean = !disposed && generation == requestGeneration && epoch == directoryRequestGeneration &&
            selectedBook?.identity == book.identity && owner?.invoke() != false

        fun isPending(): Boolean = job.isActive && isCurrent()
    }

    private fun retireLoadMutation() {
        val token = loadMutation ?: return
        loadMutation = null
        if (mutation?.operation == token.operation && mutation?.phase == DetailMutationPhase.WORKING) {
            mutation = null
        }
    }

    private fun abandonLoadMutation(token: DetailLoadMutationToken?) {
        if (token == null || loadMutation != token) return
        loadMutation = null
        if (mutation?.operation == token.operation && mutation?.phase == DetailMutationPhase.WORKING) {
            mutation = null
        }
    }

    private fun refreshStatus(token: DetailLoadMutationToken, failure: SourceBookState.Failure?): DetailMutationStatus =
        if (failure == null) DetailMutationStatus(token.operation, DetailMutationPhase.SUCCESS)
        else DetailMutationStatus(token.operation, DetailMutationPhase.ERROR, failure.diagnostic.safeCode)

    private fun completeLoadMutation(token: DetailLoadMutationToken?, status: DetailMutationStatus) {
        if (token == null || loadMutation != token) return
        loadMutation = null
        if (mutation?.operation == token.operation && mutation?.phase == DetailMutationPhase.WORKING) {
            mutation = status
        }
    }

    private fun abandonMutation(working: DetailMutationStatus) {
        if (mutationStatus === working) mutation = null
    }

    private class DetailLoad(
        val selection: Long,
        val job: Job,
        val offlineOnly: Boolean,
        val operation: DetailMutationOperation?,
        val refreshMetadata: Boolean,
        @Volatile var fetchingDetail: Boolean = refreshMetadata,
        @Volatile var fetchingDirectory: Boolean = refreshMetadata,
        @Volatile var generation: Long = 0L,
        @Volatile var mutationToken: DetailLoadMutationToken? = null,
    )

    private data class DetailLoadMutationToken(
        val generation: Long,
        val identity: org.tsuyomi.shared.model.BookIdentity,
        val operation: DetailMutationOperation,
    )

    enum class Command {
        ADD_TO_LIBRARY,
        REMOVE_FROM_LIBRARY,
        CACHE_DETAIL,
        REFRESH_DETAIL,
    }

    companion object {
        internal const val UnreadOnlyKey = "source.detail.unreadOnly"
        internal const val DescendingKey = "source.detail.descending"
        internal const val CommandKey = "source.detail.command"
        internal const val CommandSequenceKey = "source.detail.commandSequence"
        private const val TagEditorOpenKey = "source.detail.tagEditorOpen"
        private const val OfflineReadingKey = "source.detail.offlineReading"
        private const val TagDraftKey = "source.detail.tagDraft"
        private const val MaxTagLength = 64
    }
}

internal fun sourceReaderImageRequest(
    block: ReaderBlock.Image,
    document: ReaderDocument,
    chapter: SourceChapter,
    packageRevision: String,
    credentialRevision: String,
    networkAdmission: (suspend () -> Unit)? = null,
    admission: () -> Unit = {},
): CoverRequest = CoverRequest(
    sourceId = (document.identity.book as BookIdentity.Remote).sourceId,
    packageRevision = packageRevision,
    credentialRevision = credentialRevision,
    transportUrl = (block.resource as ReaderResourceRef.RemoteHttps).url,
    purpose = (block.resource as ReaderResourceRef.RemoteHttps).purpose,
    referrerUrl = chapter.url,
    targetWidthPx = 1080,
    targetHeightPx = 2400,
    fallback = FallbackSpec(block.altText ?: document.title, null),
    mediaKind = MediaKind.READER_ILLUSTRATION,
    sourceReference = org.tsuyomi.core.media.api.SourceMediaReference.Chapter(document, chapter,
        networkAdmission = networkAdmission, admission = admission),
)

internal data class SourceReaderLoad(
    internal val sourceOwner: () -> Boolean,
    val imageOwner: (CoverRepository, String, String) -> Boolean,
    val document: ReaderDocument? = null,
    val restoredLocator: ReaderLocator? = null,
    val failure: SourceException? = null,
    val offlineOnly: Boolean = false,
    /** Exact read authority; offline results retain credentials without requiring source enablement. */
    val publication: (suspend (() -> Unit) -> Unit)? = null,
    internal val persistOnConsume: (() -> Unit)? = null,
) {
    suspend fun publish(action: () -> Unit) {
        val captured = publication
        if (captured == null) action() else captured(action)
    }
}

@Stable
internal class SourceReaderRouteOwner(
    private val flow: SourceFlowController,
    private val savedState: SavedStateHandle,
) {
    private val preparedResume: SourceReaderLoad?
    private var preparedResumeCacheChecked: Boolean
    private var preparedInFlightChapter: kotlinx.coroutines.Deferred<SourceReaderLoad>?
    var initialPresentation: SourceFlowController.ReaderPresentation?
        private set

    init {
        val handoff = flow.consumePreparedResumeLoad(savedState)
        preparedResume = handoff?.load
        preparedResumeCacheChecked = handoff?.cacheChecked == true
        preparedInFlightChapter = handoff?.inFlightChapter
        initialPresentation = handoff?.presentation
    }
    private var mountedImageOwner = preparedResume?.imageOwner
    private var mountedCompletionOwner = preparedResume?.sourceOwner
    var document: ReaderDocument? by mutableStateOf(preparedResume?.document)
        private set
    var loading: Boolean by mutableStateOf(false)
        private set
    var failure: SourceException? by mutableStateOf(preparedResume?.failure)
        private set
    var restoredLocator: ReaderLocator? by mutableStateOf(preparedResume?.restoredLocator)
        private set
    var restorationGeneration: Long by mutableLongStateOf(0L)
        private set
    private var readerDirectory: SourceDirectory? by mutableStateOf(
        flow.selectedBook?.identity?.let(flow::readerDirectory),
    )
    val chapters: List<SourceChapter> get() = readerDirectory?.chapters.orEmpty()
    val directoryUnit: SourceDirectoryUnit get() = readerDirectory?.unit ?: SourceDirectoryUnit.CHAPTER
    var currentChapter: SourceChapter? by mutableStateOf(flow.selectedChapter)
        private set
    private var requestGeneration = 0L
    private var directoryJob: Job? = null
    private var chapterRequest by mutableStateOf<Job?>(null)
    val chapterLoadInFlight: Boolean get() = chapterRequest?.isActive == true
    var documentGeneration: Long by mutableLongStateOf(0L)
        private set
    private var recordedMountedDocumentGeneration = -1L
    private var imageContentGeneration by mutableLongStateOf(0L)
    val imageStore = ReaderImageStore()
    var imageStates: Map<String, CoverUiState> by mutableStateOf(emptyMap())
        private set
    private val imageJobs = mutableMapOf<String, Job>()
    private val visibleImageIds = mutableMapOf<String, Int>()
    private var consecutiveForwardTurn: Boolean = false
    fun defaultPreloadDelayMillis(): Long = if (consecutiveForwardTurn) 0L else 150L
    val imageGeneration: Long get() = imageContentGeneration
    private var pendingLocator: ReaderLocator? = preparedResume?.takeIf { it.document == null }?.restoredLocator
    private var pendingFragment: String? = null
    var pendingChapter: SourceChapter? by mutableStateOf(null)
        private set
    var chapterSelectionGeneration: Long by mutableLongStateOf(0L)
        private set
    private var pendingChapterEnd: Boolean? = null
    private var rejectedEdge: Pair<String, Boolean>? = null
    private var mountedBoundaryLocator: ReaderLocator? = null
    private val prefetchedResponses = ArrayDeque<Pair<SourceChapter, SourceReaderLoad>>(3)
    private var prefetchedSourceOwner = preparedResume?.sourceOwner
    private var preloadJob: Job? = null
    private var preloadMediaJob: Job? = null
    private var preloadingChapter: AdjacentChapterLoad? = null
    @Volatile private var handedOffChapter: AdjacentChapterLoad? = null
    private val preloadImageJobs = mutableMapOf<String, Job>()
    private var preloadContext: ReaderPreloadContext? = null
    private var preloadTarget: SourceChapter? = null
    private var preloadImagesStarted = false
    @Volatile private var preloadGeneration = 0L
    private var activePackageRevision: String? = initialPresentation?.packageInfo?.packageSha256
    private var routePackageOwner: (() -> Boolean)? = initialPresentation?.packageInfo?.let(flow::controlledBrowserOwner)
    private var routeBookIdentity: BookIdentity.Remote? = initialPresentation?.let { flow.selectedBook?.identity }

    private fun readerRouteCurrent(): Boolean? = routePackageOwner?.let {
        it() && flow.selectedBook?.identity == routeBookIdentity
    }
    var sourceReady: Boolean by mutableStateOf(initialPresentation != null)
        private set
    private var mountedDocumentOfflineOnly = preparedResume?.offlineOnly ?: savedState.get<Boolean>(ReaderOfflineKey) ?: false
    private var pendingOfflineOnly = false
    private var failedLanding: SourceReaderLoad? = null

    init {
        if (sourceReady) updateDirectory(requireNotNull(flow.selectedBook), requireNotNull(currentChapter), readerDirectory)
    }

    fun requireExplicitRead() {
        if (document == null && failure == null) failure = SourceException(SourceErrorCode.EXTENSION_CANCELLED,
            SourceDiagnostic("native-read-return", "source-native-read", "cancelled"))
    }

    fun sourceUnavailable() {
        consecutiveForwardTurn = false
        beginRequest()
        initialPresentation = null
        routePackageOwner = null
        routeBookIdentity = null
        sourceReady = false
        activePackageRevision = null
        cancelPreload()
        replaceDocument(null)
        prefetchedResponses.clear()
        prefetchedSourceOwner = null
        restoredLocator = null
        readerDirectory = null
        currentChapter = null
        pendingChapter = null
        pendingLocator = null
        pendingFragment = null
        pendingChapterEnd = null
        loading = false
        failure = SourceException(SourceErrorCode.EXTENSION_RUNTIME_FAILURE,
            SourceDiagnostic("reader-source-unavailable", "reader-restore", "requested-source-unavailable"))
    }

    suspend fun restore(packageInfo: VerifiedHxpPackage) {
        val sourceId = savedState.get<String>(ReaderSourceIdKey)
        val packageSha = savedState.get<String>(ReaderPackageShaKey)
        val grant = savedState.get<String>(ReaderGrantKey)
        val handover = savedState.get<String>(ReaderHandoverGenerationKey)
        val summary = savedState.get<String>(ReaderSummaryKey)
        val chapterBytes = savedState.get<ByteArray>(ReaderChapterKey)
        if (sourceId != packageInfo.manifest.sourceId.value || packageSha != packageInfo.packageSha256 ||
            grant != packageInfo.effectiveGrantFingerprint.orEmpty() || summary == null || chapterBytes == null ||
            !SourceGatewayFactory.admitsSavedNavigation(flow.applicationContext, packageInfo, handover)) {
            sourceUnavailable()
            return
        }
        val samePackage = activePackageRevision == packageSha
        val previousRouteCurrent = readerRouteCurrent()
        if (samePackage && previousRouteCurrent == true &&
            (if (pendingChapterEnd != null) currentChapter else pendingChapter ?: currentChapter) == flow.selectedChapter) return
        consecutiveForwardTurn = false
        val previousPackageOwner = routePackageOwner
        val previousDirectory = readerDirectory.takeIf { samePackage }
        if (previousRouteCurrent == false || (activePackageRevision != null && !samePackage)) {
            readerDirectory = null
        }
        val generation = beginRequest()
        savedState.remove<String>(NativeReadSessionOnlyKey)
        clearReadVerification()
        sourceReady = false
        loading = true
        try {
            val fragment = savedState.get<String>(ReaderFragmentKey)
            val targetId = savedState.get<String>(ReaderSelectionIdKey)
            val selection = withContext(Dispatchers.IO) {
                val book = SourceValueCodec.decodeSummary(Json.parseToJsonElement(summary).jsonObject)
                require(book.identity.sourceId == sourceId)
                SourceFlowSnapshot(book, SourceValueCodec.decodeReaderChapter(chapterBytes, book.identity), handover, fragment, targetId)
            }
            val originalSession = savedState.get<String>(ReaderNavigationSessionKey)
            if (originalSession != null && originalSession != flow.navigationSession && !flow.committedReaderTarget(selection)) {
                if (generation == requestGeneration) sourceUnavailable()
                return
            }
            currentCoroutineContext().ensureActive()
            if (generation != requestGeneration) return
            if (readerDirectory?.bookIdentity != selection.book.identity) readerDirectory = null
            if (document?.identity?.let { it.book == selection.book.identity && it.contentId == selection.chapter?.chapterId } != true ||
                prefetchedSourceOwner?.invoke() != true) {
                cancelPreload()
                replaceDocument(null)
                prefetchedResponses.clear()
                prefetchedSourceOwner = null
                restoredLocator = null
            }
            flow.restoreFor(SourceRestorationTarget.READER, packageInfo, selection)
            currentCoroutineContext().ensureActive()
            if (generation != requestGeneration) return
            val current = flow.controlledBrowserOwner(packageInfo)
            if (!current() || flow.selectedBook?.identity != selection.book.identity || flow.selectedChapter != selection.chapter) {
                sourceUnavailable()
                return
            }
            if (document == null && targetId != null && savedState.get<String>(ReaderLandedIdKey) != targetId) {
                pendingFragment = fragment
            }
            val previousSessionCurrent = previousPackageOwner?.invoke()
            if (previousSessionCurrent == false) readerDirectory = null
            routePackageOwner = current
            routeBookIdentity = selection.book.identity
            activePackageRevision = packageSha
            if (document == null) currentChapter = selection.chapter
            selection.chapter?.let { chapter ->
                // A retargeted selection retires the old rows, not the same book's admitted unit.
                val retainedUnit = previousDirectory?.takeIf {
                    it.bookIdentity == selection.book.identity && previousSessionCurrent == true
                }?.unit
                updateDirectory(selection.book, chapter, flow.readerDirectory(selection.book.identity), retainedUnit)
            }
            savedState[ReaderNavigationSessionKey] = flow.navigationSession
            sourceReady = true
            loading = false
            failure = null
        } catch (cancelled: CancellationException) {
            if (generation == requestGeneration) loading = false
            throw cancelled
        } catch (error: SourceException) {
            if (generation == requestGeneration) { sourceUnavailable(); failure = error }
        } catch (_: IllegalArgumentException) {
            if (generation == requestGeneration) sourceUnavailable()
        } catch (_: java.io.IOException) {
            if (generation == requestGeneration) sourceUnavailable()
        } catch (_: IllegalStateException) {
            if (generation == requestGeneration) sourceUnavailable()
        }
    }

    private fun admitReaderRoute(): Boolean {
        if (savedState.get<String>(ReaderSourceIdKey) != null && readerRouteCurrent() != true) {
            sourceUnavailable()
            return false
        }
        return true
    }

    private fun rememberChapter(chapter: SourceChapter, fragment: String? = null) {
        if (savedState.get<String>(ReaderSourceIdKey) == null) return
        val book = flow.selectedBook ?: return
        savedState[ReaderChapterKey] = SourceValueCodec.encodeDirectory(SourceDirectory(book.identity, listOf(chapter)))
        // Reloads and directory hydration update the chapter, not the committed link target.
        val selectionId = flow.readerSelectionId
        if (selectionId == null || selectionId != savedState.get<String>(ReaderSelectionIdKey)) {
            savedState[ReaderFragmentKey] = fragment
            savedState[ReaderSelectionIdKey] = selectionId
        }
    }


    internal suspend fun retryLoad(offlineOnly: Boolean = pendingOfflineOnly) {
        rejectedEdge?.let { return requestAdjacent(it.first, it.second) }
        val imageOnly = failedLanding?.let { body ->
            body.sourceOwner() && body.document?.identity?.book == flow.selectedBook?.identity &&
                prefetchedResponses.any { it.first == pendingChapter && it.second === body }
        } == true
        load(offlineOnly = offlineOnly, refresh = !offlineOnly && !imageOnly)
    }

    suspend fun load(offlineOnly: Boolean = mountedDocumentOfflineOnly, refresh: Boolean = false): Unit = coroutineScope {
        if (!admitReaderRoute()) return@coroutineScope
        if (!refresh && chapterLoadInFlight && offlineOnly == pendingOfflineOnly) return@coroutineScope
        val book = flow.selectedBook ?: return@coroutineScope
        val chapter = pendingChapter ?: currentChapter ?: flow.selectedChapter ?: return@coroutineScope
        if (pendingChapterEnd == null && flow.selectedChapter != chapter) return@coroutineScope
        val handoff = handedOffChapter?.takeIf {
            !offlineOnly && !refresh && !it.awaited && it.book == book.identity && it.chapter == chapter &&
                it.selection == flow.selectionGeneration
        }
        // Capture completed reuse before setting loading = true so memory-cached chapter turns skip a loading frame.
        var prefetched = if (handoff == null && !refresh && !offlineOnly) cachedResponse(book, chapter) else null
        val initialResumeLoad = handoff == null && !refresh && !offlineOnly &&
            pendingChapter == null && pendingChapterEnd == null && document == null
        val inFlight = if (initialResumeLoad && prefetched == null) preparedInFlightChapter?.also { preparedInFlightChapter = null } else null
        val cacheChecked = if (initialResumeLoad) preparedResumeCacheChecked else false
        val generation = beginRequest(handoff)
        pendingOfflineOnly = offlineOnly
        chapterRequest = coroutineContext[Job]
        handoff?.awaited = true
        val selection = flow.selectionGeneration
        fun current() = isCurrent(generation, book, chapter) && flow.selectionGeneration == selection
        if (document?.identity?.book?.let { it != book.identity } == true) replaceDocument(null)
        if (document == null) updateDirectory(book, chapter, flow.readerDirectory(book.identity))
        savedState.remove<String>(NativeReadSessionOnlyKey)
        if (prefetched == null) loading = true
        failure = null
        if (offlineOnly || refresh) {
            consecutiveForwardTurn = false
            if (refresh) prefetchedResponses.removeAll { it.first == chapter }
            cancelPreload()
        }
        if (offlineOnly && !mountedDocumentOfflineOnly) {
            imageContentGeneration++
            imageJobs.values.forEach(Job::cancel)
            imageJobs.clear()
            visibleImageIds.clear()
            val kept = imageStates.filterValues { it is CoverUiState.Ready }
            imageStates = kept
            imageStore.replaceAll(kept)
        }
        // Both ends have an explicit landing, including false (start of the next chapter).
        val restoreProgress = pendingChapterEnd == null
        try {
            val result = when {
                inFlight != null -> inFlight.await()
                handoff == null -> flow.requestChapter(book, chapter, offlineOnly, prefetched, refresh, restoreProgress, cacheChecked,
                    deferPersistToPublish = true)
                else -> flow.requestChapter(book, chapter, offlineOnly, prefetchedLoad = null, refresh = refresh,
                    restoreProgress = restoreProgress, deferPersistToPublish = true) {
                    if (!current()) throw CancellationException("Reader request retired")
                    // Reject a retired acquisition before waiting for a possibly blocked response.
                    val requireLease = requireNotNull(handoff.requireLease)
                    requireLease()
                    val outcome = handoff.task.await() ?: throw CancellationException("Reader prefetch retired")
                    prefetched = outcome
                    requireLease()
                    if (!current()) throw CancellationException("Reader request retired")
                    outcome
                }
            }

            if (handoff != null && handedOffChapter === handoff) retireChapterHandoff()
            if (!current()) return@coroutineScope
            if (result.failure != null) prefetchedResponses.removeAll { it.second === prefetched }
            applyLoadResult(result, book, chapter, ::current, layoutPrepared = result.document === prefetched?.document)
            if (!isCurrent(generation, book, chapter) || failure != null || result.document == null ||
                document !== result.document || flow.selectedChapter != chapter || !result.sourceOwner()) return@coroutineScope

            hydrateDirectory(book, chapter, offlineOnly, generation, result.sourceOwner)
        } catch (cancelled: CancellationException) {
            inFlight?.cancel()
            // A retired job must not evict a response already claimed by its replacement.
            if (generation == requestGeneration) prefetchedResponses.removeAll { it.second === prefetched }
            // An aborted acquisition still needs a terminal state for the mounted Reader. Explicit
            // cancel, replacement and disposal already advanced the request and must stay silent.
            if (coroutineContext[Job]?.isActive == true && current() && failure == null && pendingChapter != null && document != null) {
                failure = retiredReaderPublication()
            }
            throw cancelled
        } finally {
            inFlight?.cancel()
            if (handoff != null && handedOffChapter === handoff) retireChapterHandoff()
            if (chapterRequest === coroutineContext[Job]) chapterRequest = null
            if (generation == requestGeneration) loading = false
        }
    }

    suspend fun hydratePreparedDirectory(): Unit = coroutineScope {
        val prepared = preparedResume ?: return@coroutineScope
        if (!sourceReady || prepared.document == null || document !== prepared.document || loading || pendingChapter != null)
            return@coroutineScope
        val book = flow.selectedBook ?: return@coroutineScope
        val chapter = currentChapter ?: return@coroutineScope
        hydrateDirectory(book, chapter, prepared.offlineOnly, requestGeneration, prepared.sourceOwner)
    }

    private fun CoroutineScope.hydrateDirectory(
        book: SourceBookSummary, chapter: SourceChapter, offlineOnly: Boolean, generation: Long, sourceOwner: () -> Boolean,
    ) {
        val mountedSelection = flow.selectionGeneration
        fun current() = isCurrent(generation, book, chapter) &&
            flow.selectionGeneration == mountedSelection && sourceOwner()
        if (!current() || flow.selectedChapter != chapter || directoryJob?.isActive == true) return
        val directory = compatibleDirectory(book, chapter, flow.readerDirectory(book.identity))
        updateDirectory(book, chapter, directory)
        if (directory != null || readerDirectory?.complete == true) return
        // Do not let an auxiliary TOC contend with the target body or its native directory proof.
        val hydration = launch(start = CoroutineStart.LAZY) {
            try {
                val hydrated = flow.requestReaderDirectory(book, chapter, offlineOnly, ::current)
                currentCoroutineContext().ensureActive()
                if (current()) compatibleDirectory(book, chapter, hydrated)?.let {
                    val hadUrl = admittedChapter(chapter).url.isNotBlank()
                    readerDirectory = it
                    val resolved = admittedChapter(chapter)
                    if (!hadUrl && resolved.url.isNotBlank()) {
                        rememberChapter(resolved)
                        if (!offlineOnly) {
                            // Re-observe visible images once their exact source referrer is known.
                            imageContentGeneration++
                            imageJobs.values.forEach(Job::cancel)
                            imageJobs.clear()
                            visibleImageIds.clear()
                            imageStates = emptyMap()
                            imageStore.clear()
                        }
                    }
                }
            } finally {
                if (directoryJob === coroutineContext[Job]) directoryJob = null
            }
        }
        directoryJob = hydration
        hydration.start()
    }

    private fun admittedChapter(chapter: SourceChapter, directory: SourceDirectory? = readerDirectory): SourceChapter =
        if (chapter.url.isNotBlank()) chapter else directory?.chapters?.firstOrNull {
            it.chapterId == chapter.chapterId && it.url.isNotBlank()
        } ?: chapter

    private fun compatibleDirectory(book: SourceBookSummary, chapter: SourceChapter, directory: SourceDirectory?) =
        directory?.takeIf { it.bookIdentity == book.identity && it.chapters.any { row -> row.chapterId == chapter.chapterId } }

    private fun updateDirectory(
        book: SourceBookSummary,
        chapter: SourceChapter,
        directory: SourceDirectory?,
        retainedUnit: SourceDirectoryUnit? = null,
    ) {
        val retained = readerDirectory?.takeIf { it.bookIdentity == book.identity }
        readerDirectory = compatibleDirectory(book, chapter, directory) ?: compatibleDirectory(book, chapter, retained)
            ?: SourceDirectory(book.identity, listOf(chapter), retained?.unit ?: retainedUnit ?: SourceDirectoryUnit.CHAPTER, complete = false)
    }

    suspend fun acceptVerifiedChapterResult() {
        val result = flow.consumeVerifiedChapterLoad()
        fun reject() {
            loading = false
            failure = SourceException(SourceErrorCode.EXTENSION_CANCELLED,
                SourceDiagnostic("verified-chapter-retired", "reader-publication", "read-authority-retired"))
            savedState[NativeReadSessionOnlyKey] = savedState.get<String>(ReaderPackageShaKey)
        }
        val book = flow.selectedBook
        val chapter = pendingChapter ?: currentChapter ?: flow.selectedChapter
        if (result == null || book == null || chapter == null ||
            result.document?.let { it.identity.book != book.identity || it.identity.contentId != chapter.chapterId } == true) {
            reject()
            return
        }
        val generation = beginRequest()
        val selection = flow.selectionGeneration
        fun current() = isCurrent(generation, book, chapter) && flow.selectionGeneration == selection
        updateDirectory(book, chapter, flow.readerDirectory(book.identity))
        try {
            applyLoadResult(result, book, chapter, ::current)
        } catch (cancelled: CancellationException) {
            if (isCurrent(generation, book, chapter)) reject()
            throw cancelled
        }
    }


    suspend fun selectChapter(chapter: SourceChapter) {
        if (pendingChapter == chapter && pendingChapterEnd == null && chapterLoadInFlight &&
            pendingFragment == null && pendingLocator == null && savedState.get<String>(PendingBookmarkKey) == null) return
        selectChapter(chapter, fragment = null)
    }

    internal suspend fun requestAdjacent(contentId: String, end: Boolean) {
        val chapter = chapters.firstOrNull { it.chapterId == contentId }
        if (chapter == null || flow.selectedBook == null) {
            cancelAdjacent()
            rejectedEdge = contentId to end
            failure = bookmarkUnavailable()
            loading = false
            return
        }
        rejectedEdge = null
        selectAdjacentChapter(chapter, end)
    }

    suspend fun selectAdjacentChapter(chapter: SourceChapter, end: Boolean) {
        if (pendingChapter == chapter && pendingChapterEnd == end && chapterLoadInFlight) return
        selectChapter(chapter, fragment = null, adjacentEnd = end)
        if (pendingChapter == chapter) load()
        else if (failure == null && currentChapter != chapter) failure = bookmarkUnavailable()
    }

    fun cancelAdjacent() {
        if (pendingChapterEnd == null && rejectedEdge == null) return
        consecutiveForwardTurn = false
        rejectedEdge = null
        beginRequest()
        pendingChapter = null
        pendingChapterEnd = null
        loading = false
        failure = null
    }
    val verificationChapter: SourceChapter?
        get() = loadTargetChapter?.let { chapter ->
            val directory = flow.selectedBook?.identity?.let(flow::readerDirectory)
            admittedChapter(chapter, directory ?: readerDirectory).takeIf { it.url.isNotBlank() }
        }
    val loadTargetChapter: SourceChapter? get() = pendingChapter ?: currentChapter ?: flow.selectedChapter


    fun dismissFailure() {
        rejectedEdge = null
        if (pendingChapterEnd != null) cancelAdjacent() else failure = null
    }
    fun clearReadVerification() {
        val current = failure ?: return
        if (current.nativeReadVerification() != null) failure = SourceException(current.code, current.diagnostic)
    }
    fun revalidateReadVerification() {
        if (failure?.nativeReadVerification() != null && readerRouteCurrent() != true) clearReadVerification()
    }

    private suspend fun selectChapter(chapter: SourceChapter, fragment: String?, adjacentEnd: Boolean? = null) {
        if (!admitReaderRoute()) return
        val book = flow.selectedBook ?: return
        currentCoroutineContext().ensureActive()
        val isForwardAdjacent = adjacentEnd == false &&
            document?.identity?.book == book.identity &&
            adjacentPreloadChapter?.chapterId == chapter.chapterId
        consecutiveForwardTurn = isForwardAdjacent
        val generation = beginRequest()
        rejectedEdge = null
        // Claim before preparing the target, which advances the flow's selection generation.
        val handoff = claimChapterPreload(book, chapter)
        savedState.remove<String>(NativeReadSessionOnlyKey)
        clearReadVerification()
        savedState.remove<String>(PendingBookmarkKey)
        pendingLocator = null
        pendingFragment = null
        pendingChapter = null
        pendingChapterEnd = adjacentEnd
        if (adjacentEnd == null) mountedBoundaryLocator = null
        try {
            if (adjacentEnd == null) {
                // Fragment and chapter are one navigation commit, after persistence.
                if (fragment != null) {
                    val saved = flow.prepareLinkedChapter(chapter, fragment, { generation == requestGeneration }) {
                        handoff?.selection = flow.selectionGeneration
                    }
                    if (!saved && generation == requestGeneration) {
                        retireChapterHandoff()
                        failure = retiredReaderPublication()
                        loading = false
                        return
                    }
                } else prepareChapter(chapter, handoff)
            }
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            if (generation == requestGeneration) {
                retireChapterHandoff()
                loading = false
            }
            throw cancelled
        }
        if (generation != requestGeneration || flow.selectedBook?.identity != book.identity ||
            (adjacentEnd == null && flow.selectedChapter != chapter)
        ) {
            if (handedOffChapter === handoff) retireChapterHandoff()
            return
        }
        pendingChapter = chapter
        if (adjacentEnd == null) rememberChapter(chapter, fragment)
        loading = adjacentEnd != null && !(hasCachedResponse(chapter) &&
            prefetchedResponses.any { it.first == chapter && it.second.document?.identity?.namesSameDocumentAs(DocumentIdentity(book.identity, chapter.chapterId)) == true })
        failure = null
        pendingFragment = fragment
        chapterSelectionGeneration++
    }

    suspend fun navigateLink(target: ReaderLinkTarget.Internal) {
        val chapter = chapters.firstOrNull { it.chapterId == target.contentId }
        if (chapter == null) { failure = bookmarkUnavailable(); return }
        selectChapter(chapter, target.fragment)
    }

    suspend fun selectBookmark(locator: ReaderLocator) {
        selectLocator(locator, locator.bookmarkPositionKey())
    }

    suspend fun selectLocator(locator: ReaderLocator) {
        selectLocator(locator, bookmarkKey = null)
    }

    private suspend fun selectLocator(locator: ReaderLocator, bookmarkKey: String?) {
        if (!admitReaderRoute()) return
        val book = flow.selectedBook ?: return
        if (locator.document.book != book.identity) return
        val isMountedTarget = document?.identity == locator.document
        val chapter = if (isMountedTarget) null else readerDirectory?.takeIf { it.bookIdentity == book.identity }
            ?.chapters?.firstOrNull { it.chapterId == locator.document.contentId }
        // A locator within the mounted chapter, or one not yet in the TOC, does not replace the read.
        val generation = if (chapter != null || directoryJob?.isActive != true) beginRequest() else requestGeneration
        pendingFragment = null
        pendingChapter = null
        pendingChapterEnd = null
        mountedBoundaryLocator = null
        val handoff = if (chapter == null) {
            cancelPreload()
            null
        } else claimChapterPreload(book, chapter)
        if (isMountedTarget) {
            restoredLocator = locator
            restorationGeneration++
            documentGeneration++
            savedState.remove<String>(PendingBookmarkKey)
            pendingLocator = null
            failure = null
            loading = false
            return
        }
        consecutiveForwardTurn = false
        if (chapter == null) {
            savedState.remove<String>(PendingBookmarkKey)
            pendingLocator = null
            loading = false
            failure = bookmarkUnavailable()
            return
        }
        if (bookmarkKey == null) {
            savedState.remove<String>(PendingBookmarkKey)
            pendingLocator = locator
        } else {
            savedState[PendingBookmarkKey] = bookmarkKey
            pendingLocator = null
        }
        try {
            prepareChapter(chapter, handoff)
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            if (generation == requestGeneration) {
                retireChapterHandoff()
                loading = false
            }
            throw cancelled
        }
        if (generation != requestGeneration || flow.selectedBook?.identity != book.identity || flow.selectedChapter != chapter) {
            if (handedOffChapter === handoff) retireChapterHandoff()
            return
        }
        pendingChapter = chapter
        rememberChapter(chapter)
        failure = null
        loading = true
        load()
    }

    /** Ordinary and verified results share rejection recovery without replacing their read authority. */
    private suspend fun applyLoadResult(
        result: SourceReaderLoad,
        book: SourceBookSummary,
        chapter: SourceChapter,
        current: () -> Boolean,
        layoutPrepared: Boolean = false,
    ) {
        try {
            if (!layoutPrepared) result.document?.let { precomputeReaderLayoutItems(flow.applicationContext, it) }
            if (!current()) return
            publishLoadResult(result, book, chapter, current)
        } catch (cancelled: CancellationException) {
            if (current()) {
                loading = false
                currentCoroutineContext().ensureActive()
                if (result.sourceOwner()) {
                    failure = retiredReaderPublication()
                }
            }
            throw cancelled
        }
    }

    private fun retiredReaderPublication() = SourceException(SourceErrorCode.EXTENSION_CANCELLED,
        SourceDiagnostic("reader-publication-retired", "reader-publication", "read-authority-retired"))

    private suspend fun publishLoadResult(
        result: SourceReaderLoad,
        book: SourceBookSummary,
        chapter: SourceChapter,
        current: () -> Boolean,
    ) {
        val bookmarkKey = savedState.get<String>(PendingBookmarkKey)
        val bookmark = if (bookmarkKey != null && result.document != null) {
            flow.bookmarks(book.identity).firstOrNull { it.bookmarkPositionKey() == bookmarkKey }
        } else null
        val sessionLocator = pendingLocator?.takeIf { locator ->
            result.document != null && locator.document.book == book.identity &&
                locator.document.contentId == result.document.identity.contentId
        }
        val fragment = pendingFragment
        val linkLocator = if (fragment != null && result.document != null) {
            val loaded = result.document
            val anchor = loaded.targetForAnchor(fragment)
            val block = anchor?.let { target -> loaded.blocks.flatMap(ReaderBlock::nestedBlocks).firstOrNull { it.blockId == target.blockId } }
            if (anchor == null || block == null) null else ReaderLocator(
                loaded.identity, anchor.blockId,
                SourceSearchStore.digest(block.canonicalAnchorText()),
                anchor.codePointOffset, capturedAt = Instant.now(),
            )
        } else null
        val boundaryLocator = result.document?.let { loaded ->
            pendingChapterEnd?.let { end ->
                val block = if (end) loaded.blocks.last() else loaded.blocks.first()
                val text = block.canonicalAnchorText()
                val digest = SourceSearchStore.digest(text)
                ReaderLocator(loaded.identity, block.blockId, digest,
                    if (end) text.codePointCount(0, text.length) else 0,
                    chapterProgress = if (end) 1.0 else 0.0, capturedAt = Instant.now())
            }
        }
        val pendingTarget = bookmarkKey != null || pendingLocator != null || fragment != null || pendingChapterEnd != null
        val targetLocator = boundaryLocator ?: bookmark ?: sessionLocator ?: linkLocator
        if (!current()) return
        currentCoroutineContext().ensureActive()
        if (result.document != null && !result.sourceOwner()) throw CancellationException("Reader document owner retired")
        if (pendingTarget && result.document != null && targetLocator == null) {
            failure = bookmarkUnavailable()
            loading = false
            return
        }
        val landing = targetLocator ?: result.restoredLocator
        val requiredImage = if (result.document != null && document != null && document?.identity != result.document.identity) {
            val block = if (landing?.blockId == null) result.document.blocks.firstOrNull() else
                result.document.blocks.asSequence().flatMap { it.nestedBlocks().asSequence() }
                    .firstOrNull { it.blockId == landing.blockId }
            (block as? ReaderBlock.Image)?.takeIf { it.resource is ReaderResourceRef.RemoteHttps }
        } else null
        val landingMedia = if (requiredImage != null) flow.readerMediaState else null
        var mediaFailure: SourceException? = null
        val pixels = if (requiredImage == null) null else try {
            prepareLandingImage(result, chapter, requiredImage, landingMedia, current) ?: throw landingImageFailure(null)
        } catch (error: SourceException) {
            mediaFailure = error
            null
        }
        val commitAdjacentSelection = result.document != null && pendingChapterEnd != null
        val context = currentCoroutineContext()
        result.publish {
            context.ensureActive()
            if (!current()) throw CancellationException("Reader request retired")
            if ((result.document != null || result.publication != null) && !result.sourceOwner())
                throw CancellationException("Reader result owner retired")
            if (requiredImage != null && (landingMedia != flow.readerMediaState ||
                    pixels != null && landingMedia?.repository?.canDisplay() != true)) {
                throw CancellationException("Reader landing media replaced")
            }
            if (mediaFailure != null) {
                // The body is valid under its original authority. Keep it bounded and private;
                // retry can request just the pixels without changing the mounted document.
                if (!result.offlineOnly) {
                    cacheResponse(chapter, result)
                    failedLanding = result
                }
                failure = mediaFailure
                loading = false
                return@publish
            }
            if (result.document == null && document?.identity?.book == book.identity) {
                failure = result.failure
                loading = false
                return@publish
            }
            if (result.document != null) {
                if (prefetchedSourceOwner?.invoke() != true) prefetchedResponses.clear()
                prefetchedSourceOwner = result.sourceOwner
                cacheResponse(chapter, result)
            }
            // Selection admission can still reject the source. Never replace the origin before it succeeds.
            if (commitAdjacentSelection) flow.beginReaderSelection(chapter)
            replaceDocument(result.document, if (result.document != null) result.offlineOnly else mountedDocumentOfflineOnly)
            if (requiredImage != null && pixels != null) {
                val initial = mapOf(requiredImage.blockId to pixels)
                imageStates = initial
                imageStore.replaceAll(initial)
            }
            restoredLocator = landing
            if (result.document != null) {
                mountedImageOwner = result.imageOwner
                mountedCompletionOwner = result.sourceOwner
                mountedBoundaryLocator = boundaryLocator
                currentChapter = chapter
                rememberChapter(chapter)
                pendingChapter = null
                pendingChapterEnd = null
                restorationGeneration++
                savedState.remove<String>(PendingBookmarkKey)
                pendingLocator = null
                pendingFragment = null
            }
            failure = result.failure
            loading = false
            if (result.document != null) {
                result.persistOnConsume?.invoke()
            }
        }
    }

    /** Keep the old edge usable until the foreground media owner admits the target pixels. */
    private suspend fun prepareLandingImage(result: SourceReaderLoad, chapter: SourceChapter, image: ReaderBlock.Image,
        media: SourceCoverCacheState?, current: () -> Boolean): CoverUiState.Ready? {
        val repository = media?.repository ?: return null
        val revision = media.packageRevision ?: return null
        val credentials = media.credentialRevision ?: return null
        fun admit() {
            if (!current() || !result.imageOwner(repository, revision, credentials)) {
                throw CancellationException("Reader landing image retired")
            }
        }
        admit()
        val request = sourceReaderImageRequest(image, requireNotNull(result.document), chapter, revision, credentials,
            admission = ::admit)
        val offline = result.offlineOnly || chapter.url.isBlank()
        // Only the exact, admitted online request can skip observation. Offline still needs its
        // durable readback, and a prepared body alone does not make the landing ready.
        if (!offline) {
            val cached = repository.cached(request)
            admit()
            if (cached != null) return cached
        }
        loading = true
        val pixels = if (offline) repository.readOffline(request, ::admit)
            else repository.observe(request).firstOrNull { it is CoverUiState.Ready || it is CoverUiState.Failed }
        admit()
        if (pixels is CoverUiState.Failed) throw landingImageFailure(pixels.reason)
        return pixels as? CoverUiState.Ready
    }

    private fun landingImageFailure(reason: CoverFailureReason?) = SourceException(
        when (reason) {
            CoverFailureReason.ORIGIN_NOT_GRANTED -> SourceErrorCode.ORIGIN_NOT_GRANTED
            CoverFailureReason.NETWORK, null -> SourceErrorCode.NETWORK_OFFLINE
            else -> SourceErrorCode.EMPTY_SOURCE_RESPONSE
        },
        SourceDiagnostic("reader-image-unavailable", "reader-transition", "missing-image"),
    )

    private fun bookmarkUnavailable() = SourceException(
        SourceErrorCode.EMPTY_SOURCE_RESPONSE,
        SourceDiagnostic("reader-bookmark-unavailable", "reader-bookmark", "bookmark-target-unavailable"),
    )

    fun loadImage(
        block: ReaderBlock.Image,
        repository: CoverRepository?,
        packageRevision: String?,
        credentialRevision: String?,
        scope: CoroutineScope,
        retry: Boolean = false,
        silentFailure: Boolean = false,
    ) {
        val currentDocument = document ?: return
        // A pending destination must not starve a newly visible image on the still mounted origin.
        if (loading && silentFailure) return
        if (currentDocument.blocks.none { block in it.nestedBlocks() }) return
        if (!silentFailure) {
            if (!retry) visibleImageIds[block.blockId] = (visibleImageIds[block.blockId] ?: 0) + 1
            preloadImageJobs.remove(block.blockId)
        }
        if (retry) {
            imageJobs.remove(block.blockId)?.cancel()
            imageStates = imageStates - block.blockId
            imageStore.remove(block.blockId)
        } else if (
            imageStates.containsKey(block.blockId) ||
            imageJobs[block.blockId]?.isActive == true
        ) {
            return
        }
        if (repository == null || packageRevision.isNullOrBlank() || credentialRevision.isNullOrBlank()) return
        if (block.resource !is ReaderResourceRef.RemoteHttps) return
        val expectedGeneration = imageContentGeneration
        val chapter = currentChapter?.let { admittedChapter(it) } ?: return
        val offlineOnly = mountedDocumentOfflineOnly || pendingOfflineOnly || chapter.url.isBlank()
        val owner = mountedImageOwner ?: return
        fun current() = imageContentGeneration == expectedGeneration && document === currentDocument &&
            owner(repository, packageRevision, credentialRevision)
        val request = sourceReaderImageRequest(block, currentDocument, chapter, packageRevision, credentialRevision) {
            if (!current()) throw CancellationException("Reader image owner retired")
        }
        val imageJob = scope.launch(start = CoroutineStart.LAZY) {
            val context = currentCoroutineContext()
            fun publish(state: CoverUiState) {
                context.ensureActive()
                if (!current()) throw CancellationException("Reader image owner retired")
                if (silentFailure && block.blockId !in visibleImageIds && state is CoverUiState.Failed) {
                    imageStates = imageStates - block.blockId
                    imageStore.remove(block.blockId)
                } else {
                    imageStates = imageStates + (block.blockId to state)
                    imageStore.put(block.blockId, state)
                }
            }
            try {
                currentCoroutineContext().ensureActive()
                if (!current()) throw CancellationException("Reader image owner retired")
                if (offlineOnly) {
                    val image = repository.readOffline(request) {
                        if (!current()) throw CancellationException("Reader offline image retired")
                    }
                    currentCoroutineContext().ensureActive()
                    publish(image ?: CoverUiState.Failed(CoverFailureReason.NETWORK, request.fallback))
                } else repository.observe(request).collect(::publish)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (offlineOnly) publish(CoverUiState.Failed(CoverFailureReason.RESPONSE_REJECTED, request.fallback))
                else if (current()) {
                    if (silentFailure && block.blockId !in visibleImageIds) {
                        imageStates = imageStates - block.blockId
                        imageStore.remove(block.blockId)
                    } else {
                        publish(CoverUiState.Failed(CoverFailureReason.RESPONSE_REJECTED, request.fallback))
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
        if (imageContentGeneration != expectedImageGeneration) return
        val consumers = visibleImageIds[block.blockId] ?: return
        if (consumers > 1) {
            visibleImageIds[block.blockId] = consumers - 1
            return
        }
        visibleImageIds.remove(block.blockId)
        preloadImageJobs.remove(block.blockId)
        imageJobs.remove(block.blockId)?.cancel()
        imageStates = imageStates - block.blockId
        imageStore.remove(block.blockId)
    }


    fun completionOwner(chapterId: String, expectedGeneration: Long): (() -> Boolean)? {
        val mounted = mountedCompletionOwner ?: return null
        val identity = document?.identity?.book ?: return null
        if (documentGeneration != expectedGeneration || document?.identity?.contentId != chapterId || !mounted()) {
            return null
        }
        // Once completion is emitted for the settled chapter, starting the next chapter must not drop it.
        return { mounted() && flow.selectedBook?.identity == identity }
    }

    suspend fun saveProgress(
        locator: ReaderLocator,
        precision: LocatorPrecision,
        expectedDocumentGeneration: Long,
    ) {
        val activeDocument = document ?: return
        val selectedBook = flow.selectedBook ?: return
        val mounted = mountedCompletionOwner?.takeIf { it() } ?: return
        if (
            expectedDocumentGeneration != documentGeneration ||
            activeDocument.identity != locator.document ||
            selectedBook.identity != locator.document.book
        ) {
            return
        }
        restoredLocator = locator
        flow.saveProgress(locator, precision, admission = {
            if (!mounted()) {
                throw CancellationException("Reader observation retired")
            }
        })
    }

    suspend fun recordMountedDocument(mountedDocument: ReaderDocument, expectedDocumentGeneration: Long,
        observed: ReaderLocator? = null): Boolean {
        val activeDocument = document ?: return false
        val selectedBook = flow.selectedBook ?: return false
        val mounted = mountedCompletionOwner?.takeIf { it() } ?: return false
        if (
            expectedDocumentGeneration != documentGeneration ||
            activeDocument != mountedDocument ||
            observed != null && observed.document != activeDocument.identity ||
            selectedBook.identity != mountedDocument.identity.book
        ) {
            return false
        }
        if (recordedMountedDocumentGeneration == expectedDocumentGeneration) return false
        recordedMountedDocumentGeneration = expectedDocumentGeneration
        var recorded = false
        try {
            val restored = restoredLocator
            val unchanged = restored != null && observed != null && restored.bookmarkPositionKey() == observed.bookmarkPositionKey()
            val position = mountedBoundaryLocator ?: restored?.takeIf { unchanged } ?: observed ?: restored ?: ReaderLocator(
                mountedDocument.identity, mountedDocument.blocks.first().blockId, characterOffset = 0,
                chapterProgress = 0.0, capturedAt = Instant.now(),
            )
            flow.saveProgress(position, position.precision, firstVisit = true, admission = {
                if (!mounted()) {
                    throw CancellationException("Reader mount retired")
                }
            })
            if (documentGeneration == expectedDocumentGeneration) {
                mountedBoundaryLocator = null
                if (savedState.get<String>(ReaderFragmentKey) != null && pendingChapter == null) {
                    savedState[ReaderLandedIdKey] = savedState.get<String>(ReaderSelectionIdKey)
                }
            }
            recorded = true
            return true
        } finally {
            if (!recorded && recordedMountedDocumentGeneration == expectedDocumentGeneration) {
                recordedMountedDocumentGeneration = -1L
            }
        }
    }

    val adjacentPreloadChapter: SourceChapter?
        get() {
            val chapterId = currentChapter?.chapterId ?: return null
            val rows = chapters
            val index = rows.indexOfFirst { it.chapterId == chapterId }
            return if (index >= 0) rows.getOrNull(index + 1) else null
        }

    fun preloadAdjacent(
        scope: CoroutineScope,
        enabled: Boolean,
        repository: CoverRepository?,
        packageRevision: String?,
        credentialRevision: String?,
        settleDelayMillis: Long = defaultPreloadDelayMillis(),
        isActive: () -> Boolean = { true },
    ) {
        val activeDocument = document
        val book = flow.selectedBook
        val chapter = currentChapter
        val sourceOwner = prefetchedSourceOwner
        if (!enabled || !isActive() || loading || pendingChapter != null || handedOffChapter != null || mountedDocumentOfflineOnly ||
            settleDelayMillis < 0L || activeDocument == null || book == null || chapter == null ||
            activeDocument.identity.book != book.identity || activeDocument.identity.contentId != chapter.chapterId ||
            sourceOwner == null || !sourceOwner()) {
            cancelPreload()
            return
        }
        val expectedDocumentGeneration = documentGeneration
        val context = ReaderPreloadContext(
            documentGeneration = expectedDocumentGeneration,
            sourceId = book.identity.sourceId,
            remoteBookId = book.identity.remoteBookId,
            contentId = activeDocument.identity.contentId,
            packageRevision = packageRevision,
            credentialRevision = credentialRevision,
        )
        val adjacent = adjacentPreloadChapter
        if (preloadContext != context) {
            cancelPreload()
            preloadContext = context
        } else {
            if (preloadTarget == adjacent) return
            // Retarget the chapter work without renewing the current document's image budget.
            preloadGeneration++
            preloadJob?.cancel()
            preloadMediaJob?.cancel()
            preloadingChapter = null
        }
        preloadTarget = adjacent
        if (adjacent == null && preloadImagesStarted) {
            preloadJob = null
            return
        }
        val preloadToken = preloadGeneration
        fun current() = preloadToken == preloadGeneration && isActive() &&
            expectedDocumentGeneration == documentGeneration && document === activeDocument &&
            flow.selectedBook?.identity == book.identity && currentChapter?.chapterId == chapter.chapterId && sourceOwner()
        val candidate = adjacent?.let { AdjacentChapterLoad(book.identity, it, flow.selectionGeneration, sourceOwner) }
        fun targetCurrent() = current() && adjacentPreloadChapter == adjacent &&
            candidate?.selection == flow.selectionGeneration

        fun submitImages() {
            if (!current() || preloadImagesStarted) return
            preloadImagesStarted = true
            activeDocument.blocks.asSequence()
                .flatMap { it.nestedBlocks().asSequence() }
                .filterIsInstance<ReaderBlock.Image>()
                .filter { image ->
                    image.resource is ReaderResourceRef.RemoteHttps && image.blockId !in visibleImageIds &&
                        !imageStates.containsKey(image.blockId) && imageJobs[image.blockId]?.isActive != true
                }
                .take(MaxPrefetchedImages)
                .forEach { image ->
                    if (!current()) return
                    loadImage(image, repository, packageRevision, credentialRevision, scope, silentFailure = true)
                }
        }

        val mediaEligible = CompletableDeferred<Unit>()
        suspend fun prepareNext(): SourceReaderLoad? {
            if (adjacent == null || candidate == null || !targetCurrent() || cachedResponse(book, adjacent) != null) return null
            // Only an admitted acquisition can be claimed. A foreground turn never waits for the timer.
            val prefetched = candidate.priority.run {
                flow.prefetchChapter(book, adjacent, selectionOwner = {
                    flow.selectedBook?.identity == candidate.book && candidate.selection == flow.selectionGeneration &&
                        (handedOffChapter === candidate || targetCurrent())
                }, onAdmitted = { candidate.requireLease = it }, onSubmitted = { mediaEligible.complete(Unit) }, sourceOwner = sourceOwner)
            } ?: return null
            prefetched.failure?.let { SourceReadTrace.current()?.failure(it) }
            prefetched.document?.let { precomputeReaderLayoutItems(flow.applicationContext, it) }
            if (prefetched.document != null && targetCurrent()) prefetched.publish {
                if (targetCurrent() && prefetched.sourceOwner()) {
                    cacheResponse(adjacent, prefetched)
                    candidate.cached = true
                }
            }
            if (candidate.cached) SourceReadTrace.current()?.pass(SourceReadTrace.Stage.PREFETCH_PREPARED)
            return prefetched
        }

        val task = scope.async(start = CoroutineStart.LAZY) {
            SourceReadTrace.read(SourceReadTrace.Operation.CHAPTER_PREFETCH) {
                val trace = SourceReadTrace.current()
                trace?.begin(SourceReadTrace.Stage.PREFETCH_SETTLE)
                if (settleDelayMillis > 0L) delay(settleDelayMillis)
                trace?.pass(SourceReadTrace.Stage.PREFETCH_SETTLE)
                if (!current()) return@read null
                // Independent sibling: a submitted body, cache hit or terminal rejection releases
                // media. Only loss of the mounted origin retires its remaining interest.
                preloadMediaJob = scope.launch {
                    mediaEligible.await()
                    submitImages()
                }
                try { prepareNext() } finally { mediaEligible.complete(Unit) }
            }
        }
        candidate?.task = task
        preloadingChapter = candidate
        preloadJob = task
        task.start()
    }

    fun hasCachedResponse(chapter: SourceChapter?): Boolean {
        val target = chapter ?: return false
        return prefetchedResponses.any { it.first == target && !it.second.offlineOnly && it.second.sourceOwner() }
    }

    private fun cachedResponse(book: SourceBookSummary, chapter: SourceChapter): SourceReaderLoad? {
        val identity = DocumentIdentity(book.identity, chapter.chapterId)
        val response = prefetchedResponses.lastOrNull { it.first == chapter && it.second.document?.identity?.namesSameDocumentAs(identity) == true }
            ?: return null
        prefetchedResponses.remove(response)
        if (response.second.offlineOnly || !response.second.sourceOwner()) return null
        prefetchedResponses.addLast(response)
        return response.second
    }

    private fun cacheResponse(chapter: SourceChapter, response: SourceReaderLoad) {
        val identity = response.document?.identity ?: return
        prefetchedResponses.removeAll { it.second.document?.identity?.namesSameDocumentAs(identity) == true }
        if (prefetchedResponses.size == 3) prefetchedResponses.removeFirst()
        prefetchedResponses.addLast(chapter to response)
    }

    fun dispose() {
        initialPresentation = null
        beginRequest()
        documentGeneration++
        mountedCompletionOwner = null
        imageContentGeneration++
        cancelPreload()
        prefetchedResponses.clear()
        imageJobs.values.forEach(Job::cancel)
        imageJobs.clear()
        visibleImageIds.clear()
        imageStates = emptyMap()
        imageStore.clear()
        loading = false
    }

    private fun replaceDocument(next: ReaderDocument?, offlineOnly: Boolean = mountedDocumentOfflineOnly) {
        if (next == null) consecutiveForwardTurn = false
        if (document !== next || mountedDocumentOfflineOnly != offlineOnly) {
            imageContentGeneration++
            cancelPreload()
            imageJobs.values.forEach(Job::cancel)
            imageJobs.clear()
            visibleImageIds.clear()
            imageStates = emptyMap()
            imageStore.clear()
        }
        document = next
        if (next == null) mountedImageOwner = null
        if (next == null) mountedCompletionOwner = null
        mountedDocumentOfflineOnly = offlineOnly
        if (savedState.get<String>(ReaderSourceIdKey) != null) savedState[ReaderOfflineKey] = offlineOnly
        documentGeneration++
    }

    private fun cancelPreload() {
        preloadGeneration++
        preloadJob?.cancel()
        preloadJob = null
        preloadMediaJob?.cancel()
        preloadMediaJob = null
        preloadingChapter = null
        preloadImageJobs.forEach { (blockId, job) ->
            job.cancel()
            if (imageJobs[blockId] === job) imageJobs.remove(blockId)
            imageStates = imageStates - blockId
            imageStore.remove(blockId)
        }
        preloadImageJobs.clear()
        preloadContext = null
        preloadTarget = null
        preloadImagesStarted = false
    }

    private fun claimChapterPreload(book: SourceBookSummary, chapter: SourceChapter): AdjacentChapterLoad? {
        val candidate = preloadingChapter?.takeIf {
            !mountedDocumentOfflineOnly && it.requireLease != null && !it.cached && it.task.isActive && it.book == book.identity &&
                it.chapter == chapter && adjacentPreloadChapter == chapter &&
                it.selection == flow.selectionGeneration && it.sourceOwner()
        }
        handedOffChapter = candidate
        if (candidate != null) {
            candidate.priority.promote()
            preloadJob = null
        }
        cancelPreload()
        return candidate
    }

    private fun prepareChapter(chapter: SourceChapter, handoff: AdjacentChapterLoad?) {
        flow.beginReaderSelection(chapter)
        handoff?.selection = flow.selectionGeneration
    }

    private fun retireChapterHandoff() {
        val retired = handedOffChapter
        handedOffChapter = null
        retired?.task?.cancel()
    }

    private fun beginRequest(keepHandoff: AdjacentChapterLoad? = null): Long {
        requestGeneration++
        failedLanding = null
        preparedInFlightChapter?.cancel()
        preparedInFlightChapter = null
        preparedResumeCacheChecked = false
        pendingOfflineOnly = false
        val previous = chapterRequest
        chapterRequest = null
        if (pendingChapterEnd != null) previous?.cancel()
        if (handedOffChapter !== keepHandoff) retireChapterHandoff()
        directoryJob?.cancel()
        directoryJob = null
        return requestGeneration
    }

    private fun isCurrent(
        generation: Long,
        book: SourceBookSummary,
        chapter: SourceChapter,
    ): Boolean = generation == requestGeneration &&
        flow.selectedBook?.identity == book.identity &&
        (pendingChapter ?: currentChapter ?: flow.selectedChapter) == chapter && readerRouteCurrent() != false

    private class AdjacentChapterLoad(
        val book: BookIdentity.Remote,
        val chapter: SourceChapter,
        var selection: Long,
        val sourceOwner: () -> Boolean,
    ) {
        lateinit var task: Deferred<SourceReaderLoad?>
        val priority = AdjacentSourceRequests()
        var requireLease: (suspend () -> Unit)? = null
        var cached = false
        var awaited = false
    }

    private data class ReaderPreloadContext(
        val documentGeneration: Long,
        val sourceId: String,
        val remoteBookId: String,
        val contentId: String,
        val packageRevision: String?,
        val credentialRevision: String?,
    )

    private companion object {
        const val PendingBookmarkKey = "reader-pending-bookmark-position"
        const val MaxPrefetchedImages = 2
    }
}

// Entry memory only. Never persist private rows or hold a flow, operation lease or callback here.
internal class RemoteFolderDisplay : ViewModel() {
    class Snapshot(
        val binding: String,
        val generation: String,
        val session: Long,
        val retirement: Long,
        val revision: Any,
        val books: List<SourceBookSummary>,
        val targets: List<RemoteTarget>,
        val unresolvedBookOperations: Map<String, String>,
        val complete: Boolean,
    )

    var snapshot: Snapshot? = null
}

internal fun Set<String>.retainedMirrorIds(books: List<SourceBookSummary>, targetId: String? = null): Set<String> {
    if (isEmpty()) return this
    val retained = linkedSetOf<String>()
    for (book in books) {
        if (targetId != null && book.remoteTargetId != targetId) continue
        val id = remoteLibrarySelectionId(book)
        if (id in this) retained.add(id)
        if (retained.size == size) return this
    }
    return retained
}

@Stable
internal class SourceRemoteLibraryRouteOwner(
    private val flow: SourceFlowController,
    private val packageProvider: () -> VerifiedHxpPackage?,
    private val savedState: SavedStateHandle,
) {
    var books by mutableStateOf<List<SourceBookSummary>>(emptyList())
        private set
    var loading by mutableStateOf(false)
        private set
    var status by mutableStateOf<RemoteLibraryRouteStatus>(RemoteLibraryRouteStatus.Idle)
        private set
    var selectedIds by mutableStateOf(savedState.get<List<String>>(SelectedIdsKey).orEmpty().toSet())
        private set
    var targets by mutableStateOf<List<RemoteTarget>>(emptyList())
        private set
    var selectedTargetId by mutableStateOf<String?>(null)
        private set
    var unresolvedBookOperations by mutableStateOf<Map<String, String>>(emptyMap())
        private set
    var removeConfirmationBook by mutableStateOf<SourceBookSummary?>(null)
        private set
    var moveTargetSelectionBook by mutableStateOf<SourceBookSummary?>(null)
        private set
    private var requestGeneration = 0L
    private var mountedMirrorOwner: (() -> Boolean)? = null
    private var mountedCopyOwner by mutableStateOf<(() -> Boolean)?>(null)
    private var folderDisplay: RemoteFolderDisplay? = null
    private var folderBinding = ""
    private var folderTarget: String? = null

    internal fun bindFolder(entry: NavBackStackEntry, pkg: VerifiedHxpPackage?, targetId: String,
        credential: Long, sourceRevision: Long?) {
        folderTarget = targetId
        selectedTargetId = targetId
        if (pkg == null || pkg.sourcePolicy != null || sourceRevision == null) return
        val display = ViewModelProvider(entry).get(RemoteFolderDisplay::class.java)
        folderDisplay = display
        folderBinding = "${pkg.manifest.sourceId.value}\u0000${pkg.packageSha256}\u0000${pkg.effectiveGrantFingerprint}\u0000$targetId\u0000$credential\u0000$sourceRevision"
        val retained = display.snapshot ?: return
        val session = flow.controlledBrowserOwner(pkg)
        if (retained.binding != folderBinding || retained.session != flow.mediaOwnerGeneration ||
            retained.retirement != flow.mediaRetirement || retained.revision !== flow.remoteLibrary.folderDisplayRevision ||
            !hasOwner(pkg, retained.generation) || !session()) {
            display.snapshot = null
            return
        }
        mountedMirrorOwner = { retained.revision === flow.remoteLibrary.folderDisplayRevision && session() && hasOwner(pkg, retained.generation) }
        books = retained.books
        targets = retained.targets
        unresolvedBookOperations = retained.unresolvedBookOperations
        bindSelection(retained.generation)
        status = contentStatus(retained.complete)
    }

    private fun contentStatus(complete: Boolean): RemoteLibraryRouteStatus = when {
        books.isNotEmpty() -> RemoteLibraryRouteStatus.Content
        complete -> RemoteLibraryRouteStatus.Empty
        else -> RemoteLibraryRouteStatus.Failure("incomplete-page")
    }

    private fun publishBooks(rows: List<SourceBookSummary>, generation: String, complete: Boolean, revision: Any): RemoteLibraryRouteStatus {
        books = rows
        bindSelection(generation)
        folderDisplay?.snapshot = if (targets.any { it.targetId == folderTarget } && (complete || books.isNotEmpty())) {
            RemoteFolderDisplay.Snapshot(folderBinding, generation, flow.mediaOwnerGeneration, flow.mediaRetirement,
                revision, books, targets, unresolvedBookOperations, complete)
        } else null
        return contentStatus(complete)
    }

    internal fun retireFolder() {
        requestGeneration++
        mountedMirrorOwner = null
        mountedCopyOwner = null
    }

    internal fun hasCurrentMirror(): Boolean = mountedMirrorOwner?.invoke() == true
    internal fun canCopyMirror(): Boolean = hasSelectedTarget() && mountedCopyOwner?.invoke() == true
    internal fun canMutateMirror(): Boolean = canCopyMirror()

    private fun ownerGeneration(packageInfo: VerifiedHxpPackage): String? = try {
        val context = flow.applicationContext
        SourceGatewayFactory.ownerGeneration(context, packageInfo)?.let { generation ->
            val owner = SourceGatewayFactory.durableOwner(context, packageInfo)
            val alignment = SourceGatewayFactory.mirrorAlignment(context, packageInfo)
            SourceSearchStore.digest("mirror-route-v1\u0000$generation\u0000$owner\u0000$alignment")
        }
    } catch (_: org.tsuyomi.core.security.CredentialStorageException) { null }

    private fun hasOwner(packageInfo: VerifiedHxpPackage, generation: String): Boolean =
        packageProvider() == packageInfo && ownerGeneration(packageInfo) == generation

    private fun clearMirror() {
        folderDisplay?.snapshot = null
        mountedMirrorOwner = null
        mountedCopyOwner = null
        books = emptyList()
        targets = emptyList()
        unresolvedBookOperations = emptyMap()
        removeConfirmationBook = null
        clearSelection()
    }

    private fun bindSelection(generation: String) {
        dismissMove()
        dismissRemove()
        if (savedState.get<String>(SelectionOwnerKey) != generation) {
            clearSelection()
            savedState[SelectionOwnerKey] = generation
        } else retainSelection()
    }

    private fun hasSelectedTarget() = selectedTargetId == null || targets.any { it.targetId == selectedTargetId }

    private fun retainSelection() {
        if (selectedIds.isEmpty()) return
        val retained = if (hasSelectedTarget()) selectedIds.retainedMirrorIds(books, selectedTargetId) else emptySet()
        if (retained.size != selectedIds.size) {
            selectedIds = retained
            persistSelection()
        }
    }

    val visibleBooks: List<SourceBookSummary>
        get() = when {
            !hasSelectedTarget() -> emptyList()
            selectedTargetId == null || folderTarget == selectedTargetId -> books
            else -> books.filter { it.remoteTargetId == selectedTargetId }
        }

    suspend fun restore(sourceId: String) {
        loading = false
        val request = ++requestGeneration
        val packageInfo = packageProvider()?.takeIf { it.manifest.sourceId.value == sourceId }
        val generation = packageInfo?.let(::ownerGeneration)
        if (packageInfo == null || generation == null) {
            clearMirror()
            status = RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
            return
        }
        val sourceOwner = flow.controlledBrowserOwner(packageInfo)
        if (packageInfo.sourcePolicy != null && sourceOwner()) flow.modern.restoreFavorites()
        val displayOwner = if (packageInfo.sourcePolicy != null) flow.modern.favoriteSnapshotOwner(displayOnly = true) else null
        val copyOwner = if (displayOwner != null) flow.modern.favoriteSnapshotOwner() else null
        val requireSession = folderDisplay != null && sourceOwner()
        var revision: Any
        var snapshot: org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot?
        var operations: Map<String, String>
        do {
            revision = flow.remoteLibrary.folderDisplayRevision
            snapshot = flow.remoteMirrorSnapshot(packageInfo)
            operations = if (snapshot != null) unresolvedForOwner(packageInfo, generation) else emptyMap()
            currentCoroutineContext().ensureActive()
            if (request != requestGeneration) return
        } while (folderDisplay != null && revision !== flow.remoteLibrary.folderDisplayRevision)
        if (!hasOwner(packageInfo, generation) || requireSession && !sourceOwner() ||
            (packageInfo.sourcePolicy != null && (snapshot == null || !sourceOwner() || displayOwner?.invoke() != true))) {
            clearMirror()
            status = RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
            return
        }
        if (snapshot == null) {
            clearMirror()
            status = RemoteLibraryRouteStatus.Idle
            return
        }
        mountedMirrorOwner = { hasOwner(packageInfo, generation) && displayOwner?.invoke() != false && (!requireSession || sourceOwner()) }
        mountedCopyOwner = if (snapshot.membershipComplete) copyOwner ?: mountedMirrorOwner else null
        unresolvedBookOperations = operations
        val target = folderTarget
        val rows = snapshot.books.mapNotNull { item ->
            if (target != null && item.targetId != target) return@mapNotNull null
            SourceBookSummary(
                identity = item.book.identity as BookIdentity.Remote,
                title = item.book.title,
                author = item.book.author,
                coverUrl = item.book.coverUrl,
                coverPurpose = item.book.coverPurpose,
                canonicalUrl = item.book.canonicalUrl.orEmpty(),
                remoteTargetId = item.targetId,
            )
        }
        targets = snapshot.targets.map {
            RemoteTarget(it.targetId, it.displayName, it.parentId, it.kind)
        }
        status = publishBooks(rows, generation, snapshot.membershipComplete, revision)
    }

    suspend fun refresh(
        intent: SourceRequestIntent = SourceRequestIntent.FOLDER_PULL,
        routeCurrent: () -> Boolean = { true },
    ) {
        val request = ++requestGeneration
        val packageInfo = packageProvider() ?: run {
            loading = false
            status = RemoteLibraryRouteStatus.Failure("source-unavailable")
            return
        }
        val generation = ownerGeneration(packageInfo) ?: run {
            clearMirror()
            loading = false
            status = RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
            return
        }
        loading = true
        status = RemoteLibraryRouteStatus.Loading
        try {
            fun current() = request == requestGeneration && routeCurrent()
            val result = flow.refreshRemoteLibrarySnapshot(packageInfo, ::current, intent = intent)
            if (!current()) return
            if (!hasCurrentMirror()) clearMirror()
            if (!hasOwner(packageInfo, generation)) {
                status = RemoteLibraryRouteStatus.Failure("source-changed")
                return
            }
            status = when (result) {
                is RemoteLibrarySnapshotRefreshResult.Success -> {
                    val revision = flow.remoteLibrary.folderDisplayRevision
                    val displayOwner = if (packageInfo.sourcePolicy != null) flow.modern.favoriteSnapshotOwner(displayOnly = true) else null
                    val copyOwner = if (displayOwner != null) flow.modern.favoriteSnapshotOwner() else null
                    val operations = unresolvedForOwner(packageInfo, generation)
                    if (!current()) return
                    if (folderDisplay != null && revision !== flow.remoteLibrary.folderDisplayRevision) {
                        restore(packageInfo.manifest.sourceId.value)
                        return
                    }
                    if (!hasOwner(packageInfo, generation) || displayOwner?.invoke() == false) {
                        clearMirror()
                        RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
                    } else {
                        mountedMirrorOwner = { hasOwner(packageInfo, generation) && displayOwner?.invoke() != false }
                        mountedCopyOwner = if (result.membershipComplete) copyOwner ?: mountedMirrorOwner else null
                        unresolvedBookOperations = operations
                        targets = result.targets
                        val rows = folderTarget?.let { target -> result.books.filter { it.remoteTargetId == target } } ?: result.books
                        publishBooks(rows, generation, result.membershipComplete, revision)
                    }
                }
                RemoteLibrarySnapshotRefreshResult.LoginRequired -> RemoteLibraryRouteStatus.LoginRequired
                RemoteLibrarySnapshotRefreshResult.VerificationRequired -> RemoteLibraryRouteStatus.VerificationRequired
                RemoteLibrarySnapshotRefreshResult.Cancelled -> RemoteLibraryRouteStatus.Cancelled
                is RemoteLibrarySnapshotRefreshResult.Failure -> RemoteLibraryRouteStatus.Failure(result.safeCode)
            }
        } catch (cancelled: CancellationException) {
            if (request == requestGeneration) status = RemoteLibraryRouteStatus.Cancelled
            throw cancelled
        } finally {
            if (request == requestGeneration) loading = false
        }
    }
    fun toggleSelection(book: SourceBookSummary) {
        if (!hasCurrentMirror() || !hasSelectedTarget() || selectedTargetId != null && book.remoteTargetId != selectedTargetId || book !in books) return
        val selectionId = remoteLibrarySelectionId(book)
        selectedIds = if (selectionId in selectedIds) {
            selectedIds - selectionId
        } else {
            selectedIds + selectionId
        }
        persistSelection()
    }

    fun clearSelection() {
        dismissMove()
        selectedIds = emptySet()
        persistSelection()
    }

    suspend fun requestCopy(): RemoteLibraryCopyResult? {
        if (!hasCurrentMirror()) return null
        val selected = if (selectedIds.isEmpty()) visibleBooks else visibleBooks.filter { remoteLibrarySelectionId(it) in selectedIds }
        if (selected.isEmpty() || selectedIds.isNotEmpty() && selected.size != selectedIds.size) return null
        val sourceId = selected.first().identity.sourceId
        if (selected.any { it.identity.sourceId != sourceId }) {
            status = RemoteLibraryRouteStatus.Failure("source-identity-mismatch")
            return null
        }
        return copySelectedBooks(selected)
    }


    private suspend fun copySelectedBooks(selected: List<SourceBookSummary>): RemoteLibraryCopyResult? {
        val copyOwner = mountedCopyOwner ?: return null
        val selection = selectedIds
        val target = selectedTargetId
        val packageInfo = packageProvider()?.takeIf { info -> selected.all { it.identity.sourceId == info.manifest.sourceId.value } }
        fun current() = mountedCopyOwner === copyOwner && selectedIds === selection && selectedTargetId == target && copyOwner()
        val result = packageInfo?.let { flow.copyRemoteLibraryToLocal(it, selected, ::current) } ?: run {
            if (!hasCurrentMirror()) clearMirror()
            status = RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
            return null
        }
        if (!current()) return null
        status = RemoteLibraryRouteStatus.Copied(result.total, result.added)
        clearSelection()
        return result
    }

    fun selectTarget(targetId: String?) {
        if (selectedTargetId == targetId) return
        dismissMove()
        dismissRemove()
        selectedTargetId = targetId
        retainSelection()
    }

    suspend fun requestRemove(book: SourceBookSummary) {
        if (!canMutateMirror() || selectedIds.singleOrNull() != remoteLibrarySelectionId(book) || book !in books) return
        val packageInfo = packageProvider() ?: return
        val policy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.REMOVE]
        if (policy == null) return
        removeConfirmationBook = book
    }

    fun dismissRemove() {
        removeConfirmationBook = null
    }

    suspend fun confirmRemove(book: SourceBookSummary): RemoteMutationUiResult {
        if (!canMutateMirror() || removeConfirmationBook != book || selectedIds.singleOrNull() != remoteLibrarySelectionId(book)) {
            return RemoteMutationUiResult.Failure("remove-confirmation-retired")
        }
        removeConfirmationBook = null
        val mounted = mountedMirrorOwner
        val result = flow.removeBookFromWebsite(book)
        if (mounted?.invoke() != true || mountedMirrorOwner !== mounted) return result
        if (result is RemoteMutationUiResult.Confirmed) {
            flow.remoteLibrary.invalidateFolderDisplay()
            books = books.filterNot { it.identity == book.identity }
            selectedIds = selectedIds - remoteLibrarySelectionId(book)
            persistSelection()
        }
        reloadUnresolved()
        if (mounted?.invoke() != true || mountedMirrorOwner !== mounted) return result
        status = RemoteLibraryRouteStatus.Mutation("remove", result)
        return result
    }

    fun requestMove(book: SourceBookSummary): Boolean {
        if (!canMutateMirror() || selectedIds.singleOrNull() != remoteLibrarySelectionId(book) || book !in books) return false
        val packageInfo = packageProvider() ?: return false
        if (RemoteOperation.MOVE !in packageInfo.manifest.capabilities.remoteLibrary.policies) return false
        moveTargetSelectionBook = book
        return true
    }

    fun dismissMove() {
        moveTargetSelectionBook = null
    }

    suspend fun confirmMove(book: SourceBookSummary, target: RemoteTarget, routeCurrent: () -> Boolean): RemoteMutationUiResult {
        if (moveTargetSelectionBook != book) return RemoteMutationUiResult.Failure("move-confirmation-retired")
        dismissMove()
        val mounted = mountedMirrorOwner
        fun current() = mountedMirrorOwner === mounted && canMutateMirror() && routeCurrent()
        if (!current() || target !in targets || selectedIds.singleOrNull() != remoteLibrarySelectionId(book)) {
            return RemoteMutationUiResult.Failure("move-confirmation-retired")
        }
        val targetId = target.targetId
        val targetName = target.displayName
        val result = flow.remoteLibrary.moveBookOnWebsite(book, targetId, targetName, routeCurrent = ::current)
        if (mounted?.invoke() != true || mountedMirrorOwner !== mounted) return result
        if (result is RemoteMutationUiResult.Confirmed) {
            flow.remoteLibrary.invalidateFolderDisplay()
            books = if (folderTarget != null && targetId != folderTarget) books.filterNot { it.identity == book.identity }
                else books.map { if (it.identity == book.identity) it.copy(remoteTargetId = targetId) else it }
            if (selectedTargetId != null && selectedTargetId != targetId) clearSelection()
        }
        reloadUnresolved()
        if (mounted?.invoke() != true || mountedMirrorOwner !== mounted) return result
        status = RemoteLibraryRouteStatus.Mutation("move", result, targetName)
        return result
    }


    private suspend fun reloadUnresolved() {
        val mounted = mountedMirrorOwner ?: return
        val packageInfo = packageProvider() ?: return
        val generation = ownerGeneration(packageInfo) ?: return
        val unresolved = unresolvedForOwner(packageInfo, generation)
        if (mounted() && mountedMirrorOwner === mounted) unresolvedBookOperations = unresolved
    }

    private suspend fun unresolvedForOwner(packageInfo: VerifiedHxpPackage, generation: String): Map<String, String> {
        if (!hasOwner(packageInfo, generation)) return emptyMap()
        val sourceId = packageInfo.manifest.sourceId.value
        val owner = try { SourceGatewayFactory.durableOwner(flow.applicationContext, packageInfo) }
        catch (_: org.tsuyomi.core.security.CredentialStorageException) { return emptyMap() }
        val records = flow.unresolvedReconciliations(sourceId, owner)
        if (!hasOwner(packageInfo, generation)) return emptyMap()
        return records
            .associate { it.remoteBookId to it.operation }
    }

    private fun persistSelection() {
        savedState[SelectedIdsKey] = selectedIds.toList()
    }

    companion object {
        const val SelectedIdsKey = "source.remote-library.selected"
        private const val SelectionOwnerKey = "source.remote-library.selection-owner"
    }
}

internal sealed interface RemoteLibraryRouteStatus {
    data object Idle : RemoteLibraryRouteStatus
    data object Loading : RemoteLibraryRouteStatus
    data object Content : RemoteLibraryRouteStatus
    data object Empty : RemoteLibraryRouteStatus
    data object LoginRequired : RemoteLibraryRouteStatus
    data object VerificationRequired : RemoteLibraryRouteStatus
    data object Cancelled : RemoteLibraryRouteStatus
    data class Failure(val safeCode: String) : RemoteLibraryRouteStatus
    data class Copied(val total: Int, val added: Int) : RemoteLibraryRouteStatus
    data class Mutation(
        val operation: String,
        val result: RemoteMutationUiResult,
        val targetName: String? = null,
    ) : RemoteLibraryRouteStatus
}

@Composable
internal fun rememberSourceRemoteLibraryRouteOwner(
    entry: NavBackStackEntry,
    flow: SourceFlowController,
    source: VerifiedHxpPackage?,
    credentialGeneration: Long,
    handoverGeneration: String?,
    sourceRevision: Long?,
    packageProvider: () -> VerifiedHxpPackage?,
): SourceRemoteLibraryRouteOwner = remember(entry, flow, source, credentialGeneration, handoverGeneration, sourceRevision) {
    val owner = SourceRemoteLibraryRouteOwner(flow, packageProvider, entry.savedStateHandle)
    val target = entry.arguments?.getString("targetId")
    if (target != null) owner.bindFolder(entry, source.takeIf { handoverGeneration != null }, target, credentialGeneration, sourceRevision)
    owner
}

private class SourceSearchRouteOwnerHolder(
    provider: SourceSearchSessionProvider,
    savedState: SavedStateHandle,
    store: SourceSearchStore,
    tagUsage: SourceHomeTagUsage,
) : ViewModel() {
    val owner = SourceSearchRouteOwner(provider, savedState, store, tagUsage)
    override fun onCleared() { owner.close() }
}

private class SourceSearchRouteOwnerHolderFactory(
    private val owner: SourceRouteOwner,
    private val savedState: SavedStateHandle,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass == SourceSearchRouteOwnerHolder::class.java)
        @Suppress("UNCHECKED_CAST")
        return SourceSearchRouteOwnerHolder(owner.searchProvider, savedState, owner.searchStore, owner.flow.modern.tagUsage) as T
    }
}

internal fun sourceSearchRouteOwner(
    entry: NavBackStackEntry,
    owner: SourceRouteOwner,
): SourceSearchRouteOwner = ViewModelProvider(
    entry,
    SourceSearchRouteOwnerHolderFactory(owner, entry.savedStateHandle),
).get(SourceSearchRouteOwnerHolder::class.java).owner

@Composable
internal fun rememberSourceSearchRouteOwner(
    entry: NavBackStackEntry,
    owner: SourceRouteOwner,
): SourceSearchRouteOwner = remember(entry, owner.searchProvider) {
    sourceSearchRouteOwner(entry, owner)
}

private class SourceDetailRouteOwnerHolder(
    flow: SourceFlowController,
    private val savedState: SavedStateHandle,
    private val onLibraryChanged: suspend () -> Unit,
) : ViewModel() {
    private var boundFlow = flow
    private var owner = SourceDetailRouteOwner(flow, savedState, onLibraryChanged)

    fun forFlow(flow: SourceFlowController): SourceDetailRouteOwner {
        if (boundFlow !== flow) {
            owner.dispose()
            owner = SourceDetailRouteOwner(flow, savedState, onLibraryChanged)
            boundFlow = flow
        }
        return owner
    }

    override fun onCleared() {
        owner.dispose()
    }
}

private class SourceDetailRouteOwnerHolderFactory(
    private val flow: SourceFlowController,
    private val savedState: SavedStateHandle,
    private val onLibraryChanged: suspend () -> Unit,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass == SourceDetailRouteOwnerHolder::class.java)
        @Suppress("UNCHECKED_CAST")
        return SourceDetailRouteOwnerHolder(flow, savedState, onLibraryChanged) as T
    }
}

/**
 * The detail owner is held by the navigation entry, not by the composition. Entering the reader
 * removes the detail destination from composition; owning the load from the entry keeps it running
 * so returning to a still-loading detail observes that load instead of restarting it.
 */
internal fun sourceDetailRouteOwner(
    entry: NavBackStackEntry,
    flow: SourceFlowController,
    onLibraryChanged: suspend () -> Unit,
): SourceDetailRouteOwner = ViewModelProvider(
    entry,
    SourceDetailRouteOwnerHolderFactory(flow, entry.savedStateHandle, onLibraryChanged),
).get(SourceDetailRouteOwnerHolder::class.java).forFlow(flow)

@Composable
internal fun rememberSourceDetailRouteOwner(
    entry: NavBackStackEntry,
    flow: SourceFlowController,
    sourceRouteOwner: SourceRouteOwner,
): SourceDetailRouteOwner {
    val notifyLibraryChanged = rememberUpdatedState(sourceRouteOwner::notifyLibraryChanged)
    val owner = remember(entry, flow) {
        sourceDetailRouteOwner(entry, flow) { notifyLibraryChanged.value.invoke() }
    }
    LaunchedEffect(owner, owner.directoryState, owner.selectedBook?.identity) {
        entry.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            kotlinx.coroutines.yield()
            owner.refreshCachedChapterStatuses()
        }
    }
    return owner
}

private class SourceReaderRouteOwnerHolder(
    flow: SourceFlowController,
    private val savedState: SavedStateHandle,
) : ViewModel() {
    private var boundFlow = flow
    private var owner = SourceReaderRouteOwner(flow, savedState)

    fun forFlow(flow: SourceFlowController): SourceReaderRouteOwner {
        if (boundFlow !== flow) {
            owner.dispose()
            owner.clearReadVerification()
            owner = SourceReaderRouteOwner(flow, savedState)
            boundFlow = flow
        }
        return owner
    }

    override fun onCleared() {
        owner.dispose()
        owner.clearReadVerification()
    }
}

private class SourceReaderRouteOwnerHolderFactory(
    private val flow: SourceFlowController,
    private val savedState: SavedStateHandle,
) : ViewModelProvider.Factory {
    override fun <T : ViewModel> create(modelClass: Class<T>): T {
        require(modelClass == SourceReaderRouteOwnerHolder::class.java)
        @Suppress("UNCHECKED_CAST")
        return SourceReaderRouteOwnerHolder(flow, savedState) as T
    }
}

@Composable
internal fun rememberSourceReaderRouteOwner(
    entry: NavBackStackEntry,
    flow: SourceFlowController,
): SourceReaderRouteOwner = remember(entry, flow) {
    ViewModelProvider(
        entry,
        SourceReaderRouteOwnerHolderFactory(flow, entry.savedStateHandle),
    ).get(SourceReaderRouteOwnerHolder::class.java).forFlow(flow)
}
