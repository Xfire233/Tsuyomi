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
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.navigation.NavBackStackEntry
import java.time.Instant
import kotlinx.coroutines.CancellationException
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
import org.tsuyomi.core.network.withBackgroundSourceRequests
import org.tsuyomi.feature.book.DetailLocalState
import org.tsuyomi.feature.book.DetailMutationOperation
import org.tsuyomi.feature.book.DetailMutationPhase
import org.tsuyomi.feature.book.DetailMutationStatus
import org.tsuyomi.feature.book.DetailCacheAction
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
    var state: SourceBookState<SourceBookDetail> by mutableStateOf(flow.detailState)
        private set
    var directoryState: SourceBookState<SourceDirectory> by mutableStateOf(flow.directoryState)
        private set
    var directoryRefreshFailure: SourceBookState.Failure? by mutableStateOf(null)
        private set
    private var lastEntryLoadToken: Any? = null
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
    private var cacheIdentity: org.tsuyomi.shared.model.BookIdentity? = null
    private var cacheGeneration = 0L
    private var cacheJob: Job? = null

    val selectedBook: SourceBookSummary?
        get() = flow.selectedBook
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
                readLater = entry?.readLater == true,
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
        if (lastEntryLoadToken === entryToken && requestOwner?.invoke() == true && !packageChanged) return
        lastEntryLoadToken = entryToken
        if (requestOwner?.invoke() == false || packageChanged) {
            state = SourceBookState.Loading
            directoryState = SourceBookState.Loading
            directoryRefreshFailure = null
        }
        if (favoriteOpen && !offlineOnly) {
            // The mirror prepared the exact admitted book before navigation; do not recapture a session here.
            invalidateCacheIfBookChanged()
            loadAll(offlineOnly)
            return
        }
        val loadedDetail = (state as? SourceBookState.Content)?.value
        val loadedIdentity = loadedDetail?.summary?.identity
        val needsLoad = packageChanged || loadedIdentity != null && loadedIdentity != selectedBook?.identity ||
            state !is SourceBookState.Content && state !is SourceBookState.Failure
        if (needsLoad) {
            flow.restoreFor(SourceRestorationTarget.DETAIL, packageInfo, routeSelection = null)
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

    private fun publishDirectoryResult(result: SourceBookState<SourceDirectory>, previous: SourceBookState.Content<SourceDirectory>?) {
        directoryRefreshFailure = (result as? SourceBookState.Failure)?.takeIf { previous != null }
        directoryState = if (result is SourceBookState.Failure && previous != null) previous else result
    }

    suspend fun restore(
        packageInfo: VerifiedHxpPackage,
        target: SourceRestorationTarget = SourceRestorationTarget.DETAIL,
    ) {
        flow.restoreFor(target, packageInfo, routeSelection = null)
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
        try {
            flow.prepareDetail(book.identity, offlineOnly = effectiveOffline)
            if (!isCurrent(generation, book)) return
            state = (flow.detailState as? SourceBookState.Content)?.takeIf { it.value.summary.identity == book.identity }
                ?: admittedDetail?.let { SourceBookState.Content(it) } ?: SourceBookState.Loading
            val previousDetail = (state as? SourceBookState.Content)?.takeIf { it.value.summary.identity == book.identity }
            val libraryBookBefore = flow.remoteLibrary.selectedLibraryEntry?.book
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
            val descriptor = try { if (effectiveOffline) null else flow.searchDescriptor() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: SourceException) { null }
            if (!isCurrent(generation, book)) return
            tagSearchAvailable = descriptor?.queryKinds?.contains(org.tsuyomi.shared.sourcecontract.SourceSearchKind.TAG) == true
            if (!effectiveOffline && descriptor?.directoryAvailable == true &&
                needDirectoryFetch && needDetailFetch &&
                flow.independentDetailDirectoryRequests(book)) {
                if (directoryRead.isCurrent()) directoryRequest = readScope.async { requestDirectorySurface() }
            }
            val requestedDetail = if (previousDetail != null && detailDecision != FreshnessDecision.STALE_FETCH) previousDetail
            else flow.requestDetail(
                book,
                effectiveOffline,
                refreshMetadata = refreshMetadata || previousDetail != null,
                current = { isCurrent(generation, book) },
            ) { error ->
                if (isCurrent(generation, book)) retainReadVerification(error, detail = true)
            }
            if (!isCurrent(generation, book)) {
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
            val directoryAvailable = descriptor?.directoryAvailable ?: (nextDetail as? SourceBookState.Content)?.value?.directoryAvailable ?: true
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
            Command.ADD_TO_LIBRARY -> mutate(DetailMutationOperation.ADD_TO_LIBRARY) { flow.addSelectedBook(admittedDetail) }
            Command.REMOVE_FROM_LIBRARY -> mutate(DetailMutationOperation.REMOVE_FROM_LIBRARY) {
                check(flow.removeSelectedBook()) { "Book is not in library" }
            }
            Command.CACHE_DETAIL -> enterCacheSelection()
            Command.REFRESH_DETAIL -> loadAll(operation = DetailMutationOperation.REFRESH_DETAIL, retryCovers = true)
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
    suspend fun toggleReadLater() = mutate(DetailMutationOperation.TOGGLE_READ_LATER) {
        flow.toggleSelectedReadLater()
    }

    suspend fun selectChapter(chapter: SourceChapter) = flow.prepareChapter(chapter)

    suspend fun addBookToWebsite(
        book: SourceBookSummary,
        directUserLease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease,
        pinLocalBook: Boolean = false,
    ) {
        if (selectedBook?.identity != book.identity) return
        val selection = flow.favoriteSelectionOwner(book)
        mutateRemote(DetailMutationOperation.ADD_TO_REMOTE, directUserLease.nativeCookieCustody) {
            flow.modern.setFavorite(book, true, directUserLease, pinLocalBook = pinLocalBook) { !disposed && selection() }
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

    suspend fun removeSelectedBookFromWebsite(directUserLease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease? = null) {
        val book = selectedBook ?: return
        val selection = flow.favoriteSelectionOwner(book)
        mutateRemote(DetailMutationOperation.REMOVE_FROM_REMOTE, directUserLease?.nativeCookieCustody) {
            if (directUserLease != null) flow.modern.setFavorite(book, false, directUserLease) { !disposed && selection() }
            else flow.removeBookFromWebsite(book, displayOwner = { !disposed && selection() })
        }
    }

    suspend fun moveSelectedBookOnWebsite(targetId: String, targetName: String) =
        mutateRemote(DetailMutationOperation.MOVE_REMOTE) {
            flow.moveSelectedBookOnWebsite(targetId, targetName)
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

    suspend fun refreshLegacyFavorites(packageInfo: VerifiedHxpPackage): RemoteLibrarySnapshotRefreshResult {
        val book = selectedBook?.takeIf { it.identity.sourceId == packageInfo.manifest.sourceId.value }
            ?: return RemoteLibrarySnapshotRefreshResult.Failure("source-changed")
        val current = flow.controlledBrowserOwner(packageInfo)
        if (disposed || !current()) return RemoteLibrarySnapshotRefreshResult.Cancelled
        fun ownsDetail() = !disposed && current() && selectedBook?.identity == book.identity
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
    ) {
        val book = selectedBook ?: return
        if (disposed || packageInfo.sourcePolicy?.favorites == null || book.identity.sourceId != packageInfo.manifest.sourceId.value) return
        val current = flow.controlledBrowserOwner(packageInfo)
        if (!current()) return
        val recovery = FavoriteReadRecovery(book.identity, packageInfo, recoveryOwnerId, current)
        favoriteReadRecovery = recovery
        savedState[DetailFavoriteReadPendingKey] = true
        try {
            if (renewedRead == null) flow.modern.pullFavorites(recoveryOwnerId) {
                favoriteReadRecovery === recovery && !disposed && selectedBook?.identity == book.identity && current()
            } else renewedRead()
            if (favoriteReadRecovery !== recovery || disposed || selectedBook?.identity != book.identity || !current() || flow.modern.failure != null ||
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
        if (admittedDetail?.directoryAvailable == false) return
        when (action) {
            is DetailCacheAction.Toggle -> toggleCacheChapter(action.chapterId)
            is DetailCacheAction.ToggleAll -> toggleAllCacheChapters(action.chapterIds)
            DetailCacheAction.Start -> startSelectedChapterCache()
            DetailCacheAction.Cancel -> cancelChapterCache()
            DetailCacheAction.Close -> {
                cancelChapterCache()
                cacheGeneration += 1
                cacheState = cacheState.copy(selecting = false, selectedChapterIds = emptySet())
            }
        }
    }
    suspend fun refreshCachedChapterStatuses() = refreshCachedChapterStatuses(readbacks = null)

    private suspend fun refreshCachedChapterStatuses(readbacks: OfflineMediaReadbacks?) {
        if (cacheState.working) return
        val context = cacheContext() ?: return
        val generation = ++cacheGeneration
        val validChapterIds = context.directory.chapters.mapTo(linkedSetOf()) { it.chapterId }
        val cachedChapterIds = flow.cachedChapterIds(context.book.identity, validChapterIds, readbacks)
        if (!cacheRunCurrent(generation, context.book)) return
        val retained = cacheState.chapters.filterKeys(validChapterIds::contains)
            .filterValues { it != DetailChapterCachePhase.CACHED }
        cacheState = cacheState.copy(
            selectedChapterIds = cacheState.selectedChapterIds
                .intersect(validChapterIds)
                .minus(cachedChapterIds),
            chapters = retained + cachedChapterIds.associateWith { DetailChapterCachePhase.CACHED },
        )
    }


    private suspend fun enterCacheSelection() {
        if (cacheState.working) return
        val context = cacheContext() ?: run {
            cacheState = DetailCacheState(selecting = true)
            return
        }
        val generation = ++cacheGeneration
        val validChapterIds = context.directory.chapters.mapTo(linkedSetOf()) { it.chapterId }
        val cachedChapterIds = flow.cachedChapterIds(context.book.identity, validChapterIds)
        if (!cacheRunCurrent(generation, context.book)) return
        val retained = cacheState.chapters.filterKeys(validChapterIds::contains)
            .filterValues { it != DetailChapterCachePhase.CACHED }
        cacheState = DetailCacheState(
            selecting = true,
            selectedChapterIds = cacheState.selectedChapterIds
                .intersect(validChapterIds)
                .minus(cachedChapterIds),
            chapters = retained + cachedChapterIds.associateWith { DetailChapterCachePhase.CACHED },
        )
    }

    private fun toggleCacheChapter(chapterId: String) {
        val context = cacheContext() ?: return
        if (
            !cacheState.selecting ||
            cacheState.working ||
            context.directory.chapters.none { it.chapterId == chapterId } ||
            cacheState.chapters[chapterId] == DetailChapterCachePhase.CACHED
        ) {
            return
        }
        cacheState = cacheState.copy(
            selectedChapterIds = cacheState.selectedChapterIds.let { selected ->
                if (chapterId in selected) selected - chapterId else selected + chapterId
            },
        )
    }

    private fun toggleAllCacheChapters(requestedChapterIds: Set<String>) {
        val context = cacheContext() ?: return
        if (!cacheState.selecting || cacheState.working) return
        val cacheableChapterIds = context.directory.chapters
            .asSequence()
            .map(SourceChapter::chapterId)
            .filter { chapterId -> cacheState.chapters[chapterId] != DetailChapterCachePhase.CACHED }
            .toCollection(linkedSetOf())
        val scopedChapterIds = requestedChapterIds.intersect(cacheableChapterIds)
        if (scopedChapterIds.isEmpty()) return
        val selected = cacheState.selectedChapterIds
        cacheState = cacheState.copy(
            selectedChapterIds = if (selected.containsAll(scopedChapterIds)) {
                selected - scopedChapterIds
            } else {
                selected + scopedChapterIds
            },
        )
    }

    private suspend fun startSelectedChapterCache() {
        val context = cacheContext() ?: return
        if (!cacheState.selecting || cacheState.working) return
        val selectedChapters = context.directory.chapters.filter { it.chapterId in cacheState.selectedChapterIds }
        if (selectedChapters.isEmpty()) return

        val queuedChapters = selectedChapters.filter { chapter ->
            cacheState.chapters[chapter.chapterId] != DetailChapterCachePhase.CACHED
        }
        if (queuedChapters.isEmpty()) return

        val generation = ++cacheGeneration
        val job = currentCoroutineContext()[Job]
        val readbacks = OfflineMediaReadbacks()
        cacheJob = job
        cacheState = cacheState.copy(
            chapters = cacheState.chapters + queuedChapters.associate { chapter ->
                chapter.chapterId to DetailChapterCachePhase.QUEUED
            },
        )
        try {
            for (chapter in queuedChapters) {
                if (!cacheRunCurrent(generation, context.book)) {
                    invalidateCacheIfBookChanged()
                    return
                }
                cacheState = cacheState.copy(
                    chapters = cacheState.chapters + (chapter.chapterId to DetailChapterCachePhase.CACHING),
                )
                val result = withBackgroundSourceRequests { flow.cacheChapter(context.book, chapter, readbacks) }
                val phase = when (result) {
                    ChapterCacheResult.CACHED -> DetailChapterCachePhase.CACHED
                    ChapterCacheResult.FAILED -> DetailChapterCachePhase.FAILED
                    ChapterCacheResult.CANCELLED -> DetailChapterCachePhase.CANCELLED
                }
                if (!cacheRunCurrent(generation, context.book)) {
                    invalidateCacheIfBookChanged()
                    return
                }
                cacheState = cacheState.copy(
                    selectedChapterIds = if (phase == DetailChapterCachePhase.CACHED) {
                        cacheState.selectedChapterIds - chapter.chapterId
                    } else {
                        cacheState.selectedChapterIds
                    },
                    chapters = cacheState.chapters + (chapter.chapterId to phase),
                )
            }
        } catch (cancelled: CancellationException) {
            if (cacheRunCurrent(generation, context.book)) markWorkingChaptersCancelled()
            throw cancelled
        } finally {
            if (cacheJob === job) cacheJob = null
            // Cancellation or a failed later batch can also evict previously completed records.
            // Read-only reconciliation stays bounded to this still-owned Detail; it never fetches.
            if (cacheJob == null && cacheIdentity == context.book.identity && selectedBook?.identity == context.book.identity) {
                withContext(NonCancellable) { refreshCachedChapterStatuses(readbacks) }
            }
        }
    }

    private fun cancelChapterCache() {
        if (!cacheState.working) return
        cacheGeneration += 1
        cacheJob?.cancel()
        cacheJob = null
        markWorkingChaptersCancelled()
    }

    private fun markWorkingChaptersCancelled() {
        cacheState = cacheState.copy(
            chapters = cacheState.chapters.mapValues { (_, phase) ->
                when (phase) {
                    DetailChapterCachePhase.QUEUED, DetailChapterCachePhase.CACHING -> DetailChapterCachePhase.CANCELLED
                    else -> phase
                }
            },
        )
    }

    private fun cacheContext(): DetailCacheContext? {
        val book = selectedBook ?: run {
            clearCacheState()
            return null
        }
        val directory = (directoryState as? SourceBookState.Content)?.value
            ?.takeIf { it.bookIdentity == book.identity } ?: run {
            invalidateCacheIfBookChanged()
            return null
        }
        if (cacheIdentity != null && cacheIdentity != book.identity) clearCacheState()
        cacheIdentity = book.identity
        return DetailCacheContext(book, directory)
    }

    private fun cacheRunCurrent(generation: Long, book: SourceBookSummary): Boolean =
        cacheGeneration == generation && cacheIdentity == book.identity && selectedBook?.identity == book.identity

    private fun invalidateCacheIfBookChanged() {
        if (cacheIdentity != null && cacheIdentity != selectedBook?.identity) clearCacheState()
    }

    private fun clearCacheState() {
        cacheGeneration += 1
        cacheJob?.cancel()
        cacheJob = null
        cacheIdentity = null
        cacheState = DetailCacheState()
    }

    private data class DetailCacheContext(
        val book: SourceBookSummary,
        val directory: SourceDirectory,
    )

    private suspend fun mutateRemote(
        operation: DetailMutationOperation,
        custody: org.tsuyomi.core.network.ProtectedSourceCookieCustody? = null,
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
                !disposed && selection() && sourceOwner() &&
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
    val sourceOwner: () -> Boolean,
    val imageOwner: (CoverRepository, String, String) -> Boolean,
    val document: ReaderDocument? = null,
    val restoredLocator: ReaderLocator? = null,
    val failure: SourceException? = null,
    val offlineOnly: Boolean = false,
    /** Exact read authority; offline results retain credentials without requiring source enablement. */
    val publication: (suspend (() -> Unit) -> Unit)? = null,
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
    private val preparedResume = flow.consumePreparedResumeLoad(savedState)?.takeIf { it.sourceOwner() }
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
    var documentGeneration: Long by mutableLongStateOf(0L)
        private set
    private var recordedMountedDocumentGeneration = -1L
    private var imageContentGeneration by mutableLongStateOf(0L)
    var imageStates: Map<String, CoverUiState> by mutableStateOf(emptyMap())
        private set
    private val imageJobs = mutableMapOf<String, Job>()
    private val visibleImageIds = HashSet<String>()
    val imageGeneration: Long get() = imageContentGeneration
    private var pendingLocator: ReaderLocator? = preparedResume?.takeIf { it.document == null }?.restoredLocator
    private var pendingFragment: String? = null
    var pendingChapter: SourceChapter? by mutableStateOf(null)
        private set
    var chapterSelectionGeneration: Long by mutableLongStateOf(0L)
        private set
    private var pendingChapterEnd: Boolean? = null
    private var mountedBoundaryLocator: ReaderLocator? = null
    private val prefetchedResponses = ArrayDeque<Pair<SourceChapter, SourceReaderLoad>>(3)
    private var prefetchedSourceOwner = preparedResume?.sourceOwner
    private var preloadJob: Job? = null
    private var preloadingChapter: AdjacentChapterLoad? = null
    private var handedOffChapter: AdjacentChapterLoad? = null
    private val preloadImageJobs = mutableMapOf<String, Job>()
    private var preloadContext: ReaderPreloadContext? = null
    private var preloadTarget: SourceChapter? = null
    private var preloadImagesStarted = false
    private var preloadGeneration = 0L
    private var activePackageRevision: String? = null
    private var routePackageOwner: (() -> Boolean)? = null
    private var routeBookIdentity: BookIdentity.Remote? = null

    private fun readerRouteCurrent(): Boolean? = routePackageOwner?.let {
        it() && flow.selectedBook?.identity == routeBookIdentity
    }
    var sourceReady: Boolean by mutableStateOf(false)
        private set
    private var mountedDocumentOfflineOnly = preparedResume?.offlineOnly ?: savedState.get<Boolean>(ReaderOfflineKey) ?: false
    fun requireExplicitRead() {
        if (document == null && failure == null) failure = SourceException(SourceErrorCode.EXTENSION_CANCELLED,
            SourceDiagnostic("native-read-return", "source-native-read", "cancelled"))
    }

    fun sourceUnavailable() {
        beginRequest()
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
            (pendingChapter ?: currentChapter) == flow.selectedChapter) return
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
            val selection = withContext(Dispatchers.IO) {
                val book = SourceValueCodec.decodeSummary(Json.parseToJsonElement(summary).jsonObject)
                require(book.identity.sourceId == sourceId)
                SourceFlowSnapshot(book, SourceValueCodec.decodeReaderChapter(chapterBytes, book.identity), handover)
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

    private fun rememberChapter(chapter: SourceChapter) {
        if (savedState.get<String>(ReaderSourceIdKey) == null) return
        val book = flow.selectedBook ?: return
        savedState[ReaderChapterKey] = SourceValueCodec.encodeDirectory(SourceDirectory(book.identity, listOf(chapter)))
    }


    suspend fun load(offlineOnly: Boolean = mountedDocumentOfflineOnly, refresh: Boolean = false): Unit = coroutineScope {
        if (!admitReaderRoute()) return@coroutineScope
        val book = flow.selectedBook ?: return@coroutineScope
        val chapter = pendingChapter ?: currentChapter ?: flow.selectedChapter ?: return@coroutineScope
        if (pendingChapterEnd == null && flow.selectedChapter != chapter) return@coroutineScope
        val handoff = handedOffChapter?.takeIf {
            !offlineOnly && !refresh && !it.awaited && it.book == book.identity && it.chapter == chapter &&
                it.selection == flow.selectionGeneration
        }
        val generation = beginRequest(handoff)
        handoff?.awaited = true
        val selection = flow.selectionGeneration
        fun current() = isCurrent(generation, book, chapter) && flow.selectionGeneration == selection
        if (document?.identity?.book?.let { it != book.identity } == true) replaceDocument(null)
        if (document == null) updateDirectory(book, chapter, flow.readerDirectory(book.identity))
        savedState.remove<String>(NativeReadSessionOnlyKey)
        loading = true
        failure = null
        if (offlineOnly || refresh) cancelPreload()
        if (offlineOnly) {
            imageContentGeneration++
            imageJobs.values.forEach(Job::cancel)
            imageJobs.clear()
            visibleImageIds.clear()
            imageStates = emptyMap()
        }
        // Capture completed reuse before foreground admission so a disabled attempt can evict it too.
        var prefetched = if (handoff == null && !refresh && !offlineOnly) cachedResponse(book, chapter) else null
        try {
            val result = if (handoff == null) {
                flow.requestChapter(book, chapter, offlineOnly, prefetched, refresh)
            } else {
                flow.requestChapter(book, chapter, offlineOnly, prefetchedLoad = null, refresh = refresh) {
                    if (!current()) throw CancellationException("Reader request retired")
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
            if (result.failure != null) prefetchedResponses.removeAll { it.second === prefetched }
            if (!current()) return@coroutineScope
            applyLoadResult(result, book, chapter, ::current, layoutPrepared = result.document === prefetched?.document)
            if (!isCurrent(generation, book, chapter) || failure != null || result.document == null ||
                document !== result.document || flow.selectedChapter != chapter || !result.sourceOwner()) return@coroutineScope

            hydrateDirectory(book, chapter, offlineOnly, generation, result.sourceOwner)
        } catch (cancelled: CancellationException) {
            // Reject this attempt without replay, but let a later explicit read acquire fresh authority.
            prefetchedResponses.removeAll { it.second === prefetched }
            if (handoff != null && current() && failure == null) {
                currentCoroutineContext().ensureActive()
                failure = retiredReaderPublication()
            }
            throw cancelled
        } finally {
            if (handoff != null && handedOffChapter === handoff) retireChapterHandoff()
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
        selectChapter(chapter, fragment = null)
    }

    suspend fun selectAdjacentChapter(chapter: SourceChapter, end: Boolean) {
        selectChapter(chapter, fragment = null, adjacentEnd = end)
        if (pendingChapter == chapter) load()
    }
    val verificationChapter: SourceChapter?
        get() = loadTargetChapter?.let { chapter ->
            val directory = flow.selectedBook?.identity?.let(flow::readerDirectory)
            admittedChapter(chapter, directory ?: readerDirectory).takeIf { it.url.isNotBlank() }
        }
    val loadTargetChapter: SourceChapter? get() = pendingChapter ?: currentChapter ?: flow.selectedChapter


    fun dismissFailure() { failure = null }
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
        val generation = beginRequest()
        // Claim before preparing the target, which advances the flow's selection generation.
        val handoff = claimChapterPreload(book, chapter)
        savedState.remove<String>(NativeReadSessionOnlyKey)
        clearReadVerification()
        savedState.remove<String>(PendingBookmarkKey)
        pendingLocator = null
        pendingFragment = null
        pendingChapter = null
        pendingChapterEnd = adjacentEnd
        mountedBoundaryLocator = null
        if (adjacentEnd != null) {
            loading = true
            failure = null
        }
        try {
            if (adjacentEnd == null) prepareChapter(chapter, handoff)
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
        if (adjacentEnd == null) rememberChapter(chapter)
        loading = adjacentEnd != null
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
                java.security.MessageDigest.getInstance("SHA-256").digest(block.canonicalAnchorText().toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 255) },
                anchor.codePointOffset, capturedAt = Instant.now(),
            )
        } else null
        val boundaryLocator = result.document?.let { loaded ->
            pendingChapterEnd?.let { end ->
                val block = if (end) loaded.blocks.last() else loaded.blocks.first()
                val text = block.canonicalAnchorText()
                val digest = java.security.MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
                    .joinToString("") { "%02x".format(it.toInt() and 255) }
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
        val commitAdjacentSelection = result.document != null && pendingChapterEnd != null
        val context = currentCoroutineContext()
        result.publish {
            context.ensureActive()
            if (!current()) throw CancellationException("Reader request retired")
            if ((result.document != null || result.publication != null) && !result.sourceOwner())
                throw CancellationException("Reader result owner retired")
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
            replaceDocument(result.document, if (result.document != null) result.offlineOnly else mountedDocumentOfflineOnly)
            restoredLocator = targetLocator ?: result.restoredLocator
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
        }
        if (commitAdjacentSelection) {
            // The mounted document and boundary have committed; cancellation must not split durable selection from them.
            withContext(NonCancellable) {
                if (current() && result.sourceOwner()) flow.prepareChapter(chapter)
            }
        }
    }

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
        if (loading) return
        if (currentDocument.blocks.none { block in it.nestedBlocks() }) return
        if (!silentFailure) {
            visibleImageIds += block.blockId
            preloadImageJobs.remove(block.blockId)
        }
        if (retry) {
            imageJobs.remove(block.blockId)?.cancel()
            imageStates = imageStates - block.blockId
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
        val offlineOnly = mountedDocumentOfflineOnly || chapter.url.isBlank()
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
                imageStates = if (silentFailure && block.blockId !in visibleImageIds && state is CoverUiState.Failed) {
                    imageStates - block.blockId
                } else {
                    imageStates + (block.blockId to state)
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
            } catch (error: Exception) {
                if (offlineOnly) publish(CoverUiState.Failed(CoverFailureReason.RESPONSE_REJECTED, request.fallback))
                else {
                    if (!silentFailure) throw error
                    if (current()) {
                        if (block.blockId in visibleImageIds) publish(CoverUiState.Failed(CoverFailureReason.RESPONSE_REJECTED, request.fallback))
                        else imageStates = imageStates - block.blockId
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
        visibleImageIds.remove(block.blockId)
        preloadImageJobs.remove(block.blockId)
        imageJobs.remove(block.blockId)?.cancel()
        imageStates = imageStates - block.blockId
    }


    fun completionOwner(chapterId: String, expectedGeneration: Long): (() -> Boolean)? {
        val mounted = mountedCompletionOwner ?: return null
        val identity = document?.identity?.book ?: return null
        if (documentGeneration != expectedGeneration || document?.identity?.contentId != chapterId || loading || !mounted()) {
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
        if (loading) return
        if (
            expectedDocumentGeneration != documentGeneration ||
            activeDocument.identity != locator.document ||
            selectedBook.identity != locator.document.book
        ) {
            return
        }
        restoredLocator = locator
        flow.saveProgress(locator, precision)
    }

    suspend fun recordMountedDocument(mountedDocument: ReaderDocument, expectedDocumentGeneration: Long): Boolean {
        val activeDocument = document ?: return false
        val selectedBook = flow.selectedBook ?: return false
        if (
            expectedDocumentGeneration != documentGeneration ||
            activeDocument != mountedDocument ||
            selectedBook.identity != mountedDocument.identity.book
        ) {
            return false
        }
        if (recordedMountedDocumentGeneration == expectedDocumentGeneration) return false
        recordedMountedDocumentGeneration = expectedDocumentGeneration
        var recorded = false
        try {
            if (!flow.recordReaderVisit(selectedBook.identity)) return false
            val boundary = mountedBoundaryLocator
            if (boundary != null) {
                saveProgress(boundary, boundary.precision, expectedDocumentGeneration)
                if (mountedBoundaryLocator === boundary) mountedBoundaryLocator = null
            } else if (restoredLocator == null) {
                val firstBlock = mountedDocument.blocks.first()
                flow.saveProgress(
                    ReaderLocator(
                        document = mountedDocument.identity,
                        blockId = firstBlock.blockId,
                        characterOffset = 0,
                        chapterProgress = 0.0,
                        capturedAt = Instant.now(),
                    ),
                    LocatorPrecision.DEGRADED,
                )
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
        settleDelayMillis: Long = 1_500L,
    ) {
        val activeDocument = document
        val book = flow.selectedBook
        val chapter = currentChapter
        val sourceOwner = prefetchedSourceOwner
        if (!enabled || loading || pendingChapter != null || handedOffChapter != null || mountedDocumentOfflineOnly ||
            settleDelayMillis < 0L || activeDocument == null || book == null || chapter == null ||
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
            preloadingChapter = null
        }
        preloadTarget = adjacent
        if (adjacent == null && preloadImagesStarted) {
            preloadJob = null
            return
        }
        val preloadToken = preloadGeneration
        fun current() = preloadToken == preloadGeneration &&
            expectedDocumentGeneration == documentGeneration && document == activeDocument &&
            flow.selectedBook?.identity == book.identity && currentChapter?.chapterId == chapter.chapterId && sourceOwner()
        val candidate = adjacent?.let { AdjacentChapterLoad(book.identity, it, flow.selectionGeneration, sourceOwner) }
        fun targetCurrent() = current() && adjacentPreloadChapter == adjacent &&
            candidate?.selection == flow.selectionGeneration

        val task = scope.async(start = CoroutineStart.LAZY) {
            if (settleDelayMillis > 0L) delay(settleDelayMillis)
            if (!current()) return@async null

            if (!preloadImagesStarted) {
                preloadImagesStarted = true
                activeDocument.blocks.asSequence()
                    .flatMap { it.nestedBlocks().asSequence() }
                    .filterIsInstance<ReaderBlock.Image>()
                    .filter { image ->
                        !imageStates.containsKey(image.blockId) && imageJobs[image.blockId]?.isActive != true
                    }
                    .take(MaxPrefetchedImages)
                    .forEach { image ->
                        if (!current()) return@async null
                        loadImage(
                            block = image,
                            repository = repository,
                            packageRevision = packageRevision,
                            credentialRevision = credentialRevision,
                            scope = scope,
                            silentFailure = true,
                        )
                    }
            }

            if (adjacent == null || candidate == null || !targetCurrent() || cachedResponse(book, adjacent) != null) return@async null
            // Only a body already being prepared can be adopted; a queued settle delay never delays an explicit read.
            val prefetched = flow.prefetchChapter(book, adjacent, selectionOwner = {
                flow.selectedBook?.identity == candidate.book && candidate.selection == flow.selectionGeneration &&
                    (handedOffChapter === candidate || targetCurrent())
            }, onAdmitted = { candidate.requireLease = it }, sourceOwner = sourceOwner) ?: return@async null
            prefetched.document?.let { precomputeReaderLayoutItems(flow.applicationContext, it) }
            if (prefetched.document != null && targetCurrent()) prefetched.publish {
                if (targetCurrent() && prefetched.sourceOwner()) {
                    cacheResponse(adjacent, prefetched)
                    candidate.cached = true
                }
            }
            prefetched
        }
        candidate?.task = task
        preloadingChapter = candidate
        preloadJob = task
        task.start()
    }

    private fun cachedResponse(book: SourceBookSummary, chapter: SourceChapter): SourceReaderLoad? {
        val identity = DocumentIdentity(book.identity, chapter.chapterId)
        val response = prefetchedResponses.lastOrNull { it.first == chapter && it.second.document?.identity == identity }
            ?: return null
        prefetchedResponses.remove(response)
        if (response.second.offlineOnly || !response.second.sourceOwner()) return null
        prefetchedResponses.addLast(response)
        return response.second
    }

    private fun cacheResponse(chapter: SourceChapter, response: SourceReaderLoad) {
        val identity = response.document?.identity ?: return
        prefetchedResponses.removeAll { it.second.document?.identity == identity }
        if (prefetchedResponses.size == 3) prefetchedResponses.removeFirst()
        prefetchedResponses.addLast(chapter to response)
    }

    fun dispose() {
        beginRequest()
        imageContentGeneration++
        cancelPreload()
        imageJobs.values.forEach(Job::cancel)
        imageJobs.clear()
        visibleImageIds.clear()
        imageStates = emptyMap()
        loading = false
    }

    private fun replaceDocument(next: ReaderDocument?, offlineOnly: Boolean = mountedDocumentOfflineOnly) {
        if (document !== next || mountedDocumentOfflineOnly != offlineOnly) {
            imageContentGeneration++
            cancelPreload()
            imageJobs.values.forEach(Job::cancel)
            imageJobs.clear()
            visibleImageIds.clear()
            imageStates = emptyMap()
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
        preloadingChapter = null
        preloadImageJobs.forEach { (blockId, job) ->
            job.cancel()
            if (imageJobs[blockId] === job) imageJobs.remove(blockId)
            imageStates = imageStates - blockId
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
        if (candidate != null) preloadJob = null
        cancelPreload()
        return candidate
    }

    private suspend fun prepareChapter(chapter: SourceChapter, handoff: AdjacentChapterLoad?) {
        if (handoff == null) flow.prepareChapter(chapter)
        else flow.prepareChapter(chapter) { handoff.selection = flow.selectionGeneration }
    }

    private fun retireChapterHandoff() {
        val retired = handedOffChapter
        handedOffChapter = null
        retired?.task?.cancel()
    }

    private fun beginRequest(keepHandoff: AdjacentChapterLoad? = null): Long {
        requestGeneration++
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
    private var mountedCopyOwner: (() -> Boolean)? = null
    internal fun hasCurrentMirror(): Boolean = mountedMirrorOwner?.invoke() == true
    internal fun canCopyMirror(): Boolean = mountedCopyOwner?.invoke() == true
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
        mountedMirrorOwner = null
        mountedCopyOwner = null
        books = emptyList()
        targets = emptyList()
        unresolvedBookOperations = emptyMap()
        removeConfirmationBook = null
        moveTargetSelectionBook = null
        clearSelection()
    }

    private fun bindSelection(generation: String) {
        val previous = savedState.get<String>(SelectionOwnerKey)
        if (previous != generation) clearSelection()
        savedState[SelectionOwnerKey] = generation
    }

    val visibleBooks: List<SourceBookSummary>
        get() = selectedTargetId?.let { targetId -> books.filter { it.remoteTargetId == targetId } } ?: books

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
        val snapshot = flow.remoteMirrorSnapshot(packageInfo)
        val operations = if (snapshot != null) unresolvedForOwner(packageInfo, generation) else emptyMap()
        if (request != requestGeneration) return
        if (!hasOwner(packageInfo, generation) ||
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
        mountedMirrorOwner = { hasOwner(packageInfo, generation) && displayOwner?.invoke() != false }
        mountedCopyOwner = if (snapshot.membershipComplete) copyOwner ?: mountedMirrorOwner else null
        bindSelection(generation)
        unresolvedBookOperations = operations
        books = snapshot.books.map { item ->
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
        status = when {
            books.isNotEmpty() -> RemoteLibraryRouteStatus.Content
            snapshot.membershipComplete -> RemoteLibraryRouteStatus.Empty
            else -> RemoteLibraryRouteStatus.Failure("incomplete-page")
        }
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
                    val displayOwner = if (packageInfo.sourcePolicy != null) flow.modern.favoriteSnapshotOwner(displayOnly = true) else null
                    val copyOwner = if (displayOwner != null) flow.modern.favoriteSnapshotOwner() else null
                    val operations = unresolvedForOwner(packageInfo, generation)
                    if (!current()) return
                    if (!hasOwner(packageInfo, generation) || displayOwner?.invoke() == false) {
                        clearMirror()
                        RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
                    } else {
                        mountedMirrorOwner = { hasOwner(packageInfo, generation) && displayOwner?.invoke() != false }
                        mountedCopyOwner = if (result.membershipComplete) copyOwner ?: mountedMirrorOwner else null
                        bindSelection(generation)
                        unresolvedBookOperations = operations
                        books = result.books
                        targets = result.targets
                        removeConfirmationBook = null
                        moveTargetSelectionBook = null
                        selectedIds = selectedIds.intersect(books.mapTo(hashSetOf(), ::remoteLibrarySelectionId))
                        persistSelection()
                        if (books.isEmpty()) RemoteLibraryRouteStatus.Empty else RemoteLibraryRouteStatus.Content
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
        if (!hasCurrentMirror() || book !in books) return
        val selectionId = remoteLibrarySelectionId(book)
        selectedIds = if (selectionId in selectedIds) {
            selectedIds - selectionId
        } else {
            selectedIds + selectionId
        }
        persistSelection()
    }

    fun clearSelection() {
        selectedIds = emptySet()
        persistSelection()
    }

    suspend fun requestCopy(): RemoteLibraryCopyResult? {
        if (!hasCurrentMirror()) return null
        val selected = selectedBooksForCopy()
        if (selected.isEmpty()) return null
        val sourceId = selected.first().identity.sourceId
        if (selected.any { it.identity.sourceId != sourceId }) {
            status = RemoteLibraryRouteStatus.Failure("source-identity-mismatch")
            return null
        }
        return copySelectedBooks(selected)
    }


    private fun selectedBooksForCopy(): List<SourceBookSummary> =
        if (selectedIds.isEmpty()) visibleBooks else books.filter { remoteLibrarySelectionId(it) in selectedIds }
    private suspend fun copySelectedBooks(selected: List<SourceBookSummary>): RemoteLibraryCopyResult? {
        val copyOwner = mountedCopyOwner ?: return null
        val packageInfo = packageProvider()?.takeIf { info -> selected.all { it.identity.sourceId == info.manifest.sourceId.value } }
        fun current() = mountedCopyOwner === copyOwner && copyOwner()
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
        selectedTargetId = targetId
    }

    suspend fun requestRemove(book: SourceBookSummary) {
        if (!canMutateMirror() || book !in books) return
        val packageInfo = packageProvider() ?: return
        val policy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.REMOVE]
        if (policy == null) return
        removeConfirmationBook = book
    }

    fun dismissRemove() {
        removeConfirmationBook = null
    }

    suspend fun confirmRemove(book: SourceBookSummary): RemoteMutationUiResult {
        if (!canMutateMirror() || removeConfirmationBook != book) return RemoteMutationUiResult.Failure("remove-confirmation-retired")
        removeConfirmationBook = null
        val mounted = mountedMirrorOwner
        val result = flow.removeBookFromWebsite(book)
        if (mounted?.invoke() != true || mountedMirrorOwner !== mounted) return result
        if (result is RemoteMutationUiResult.Confirmed) {
            books = books.filterNot { it.identity == book.identity }
            selectedIds = selectedIds - remoteLibrarySelectionId(book)
            persistSelection()
        }
        reloadUnresolved()
        if (mounted?.invoke() != true || mountedMirrorOwner !== mounted) return result
        status = RemoteLibraryRouteStatus.Mutation("remove", result)
        return result
    }

    suspend fun requestMove(book: SourceBookSummary) {
        if (!canMutateMirror() || book !in books) return
        val packageInfo = packageProvider() ?: return
        val policy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.MOVE]
        if (policy == null) return
        moveTargetSelectionBook = book
    }

    fun dismissMove() {
        moveTargetSelectionBook = null
    }

    suspend fun confirmMove(book: SourceBookSummary, targetId: String, targetName: String): RemoteMutationUiResult {
        if (!canMutateMirror() || moveTargetSelectionBook != book || targets.none { it.targetId == targetId }) {
            return RemoteMutationUiResult.Failure("move-confirmation-retired")
        }
        moveTargetSelectionBook = null
        val mounted = mountedMirrorOwner
        val result = flow.moveBookOnWebsite(book, targetId, targetName)
        if (mounted?.invoke() != true || mountedMirrorOwner !== mounted) return result
        if (result is RemoteMutationUiResult.Confirmed) {
            books = books.map { if (it.identity == book.identity) it.copy(remoteTargetId = targetId) else it }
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
    packageProvider: () -> VerifiedHxpPackage?,
): SourceRemoteLibraryRouteOwner = remember(entry, flow, source, credentialGeneration, handoverGeneration) {
    SourceRemoteLibraryRouteOwner(flow, packageProvider, entry.savedStateHandle)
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
        owner.refreshCachedChapterStatuses()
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
