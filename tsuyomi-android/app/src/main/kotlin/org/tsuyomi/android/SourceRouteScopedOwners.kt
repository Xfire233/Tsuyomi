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
    private var directoryAvailable = true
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
    private var requestPackageRevision: String? = flow.operationPackage?.packageSha256
    private var loadMutation: DetailLoadMutationToken? = null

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
    suspend fun loadOnEntry(packageInfo: VerifiedHxpPackage, entryToken: Any, offlineOnly: Boolean = false) {
        val packageChanged = !offlineOnly && requestPackageRevision != packageInfo.packageSha256
        if (lastEntryLoadToken === entryToken && requestOwner?.invoke() == true && !packageChanged) return
        lastEntryLoadToken = entryToken
        if (requestOwner?.invoke() == false || packageChanged) {
            state = SourceBookState.Loading
            directoryState = SourceBookState.Loading
            directoryRefreshFailure = null
        }
        val loadedDetail = (state as? SourceBookState.Content)?.value
        val loadedIdentity = loadedDetail?.summary?.identity
        val needsLoad = packageChanged || loadedIdentity != null && loadedIdentity != selectedBook?.identity ||
            state !is SourceBookState.Content && state !is SourceBookState.Failure
        if (needsLoad) {
            flow.restoreFor(SourceRestorationTarget.DETAIL, packageInfo, routeSelection = null)
            invalidateCacheIfBookChanged()
            loadAll(offlineOnly)
        } else if (directoryState is SourceBookState.Content || needsDirectoryLoad()) {
            loadDirectory(offlineOnly)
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
    ) = withSourceNativeReadOperation {
        SourceReadTrace.operation(SourceReadTrace.Operation.DETAIL) {
            coroutineScope { loadAllBody(offlineOnly, operation, this) }
        }
    }

    private suspend fun loadAllBody(offlineOnly: Boolean, operation: DetailMutationOperation?, readScope: CoroutineScope) {
        val book = selectedBook ?: return
        if (operation == DetailMutationOperation.REFRESH_DETAIL) flow.retryFailedVisibleCovers()
        if (operation != null && mutation?.phase == DetailMutationPhase.WORKING && loadMutation == null) return
        val generation = ++requestGeneration
        if (requestOwner?.invoke() == false) {
            state = SourceBookState.Loading
            directoryState = SourceBookState.Loading
        }
        requestOwner = flow.operationPackage?.let(flow::controlledBrowserOwner)
        requestPackageRevision = flow.operationPackage?.packageSha256
        val directoryGeneration = ++directoryRequestGeneration
        val directoryOwner = requestOwner
        fun directoryCurrent() = isCurrentDirectory(generation, directoryGeneration, book, directoryOwner)
        flow.prepareDetail(book.identity, offlineOnly = offlineOnly)
        if (!isCurrent(generation, book)) return
        state = (flow.detailState as? SourceBookState.Content)?.takeIf { it.value.summary.identity == book.identity } ?: SourceBookState.Loading
        directoryState = (flow.directoryState as? SourceBookState.Content)?.takeIf { it.value.bookIdentity == book.identity } ?: directoryState
        val previousDetail = (state as? SourceBookState.Content)?.takeIf { it.value.summary.identity == book.identity }
        val previousDirectory = (directoryState as? SourceBookState.Content)?.takeIf { it.value.bookIdentity == book.identity }
        val libraryBookBefore = flow.remoteLibrary.selectedLibraryEntry?.book
        savedState.remove<String>(NativeReadSessionOnlyKey)
        clearReadVerification()
        retireLoadMutation()
        val token = operation?.let { DetailLoadMutationToken(generation, book.identity, it) }
        directoryRefreshFailure = null
        if (token != null) {
            loadMutation = token
            mutation = DetailMutationStatus(token.operation, DetailMutationPhase.WORKING)
        }
        if (previousDetail == null) state = SourceBookState.Loading
        if (previousDirectory == null) directoryState = SourceBookState.Loading
        var directoryRequest: Deferred<SourceBookState<SourceDirectory>>? = null
        suspend fun requestDirectorySurface(): SourceBookState<SourceDirectory> {
            val result = flow.requestDirectory(book, offlineOnly) { error ->
                if (directoryCurrent()) retainReadVerification(error, detail = false)
            }
            if (directoryCurrent()) publishDirectoryResult(result, previousDirectory)
            return result
        }
        try {
            val descriptor = try { if (offlineOnly) null else flow.searchDescriptor() }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: SourceException) { null }
            if (!isCurrent(generation, book)) return
            tagSearchAvailable = descriptor?.queryKinds?.contains(org.tsuyomi.shared.sourcecontract.SourceSearchKind.TAG) == true
            if (!offlineOnly && descriptor?.directoryAvailable == true &&
                (previousDetail == null || operation == DetailMutationOperation.REFRESH_DETAIL) &&
                flow.independentDetailDirectoryRequests(book)) {
                if (!isCurrent(generation, book)) return
                if (directoryCurrent()) directoryRequest = readScope.async { requestDirectorySurface() }
            }
            val requestedDetail = if (previousDetail != null && operation != DetailMutationOperation.REFRESH_DETAIL) previousDetail
            else flow.requestDetail(book, offlineOnly, refreshMetadata = operation == DetailMutationOperation.REFRESH_DETAIL) { error ->
                if (isCurrent(generation, book)) retainReadVerification(error, detail = true)
            }
            if (!isCurrent(generation, book)) {
                abandonLoadMutation(token)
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
                token?.let { completeLoadMutation(it, DetailMutationStatus(it.operation, DetailMutationPhase.ERROR, "source-read-failed")) }
                return
            }
            directoryAvailable = descriptor?.directoryAvailable ?: (nextDetail as? SourceBookState.Content)?.value?.directoryAvailable ?: true
            if (!isCurrent(generation, book)) return
            if (!directoryAvailable) {
                if (directoryCurrent()) directoryState = SourceBookState.Loading
                if (libraryBookBefore != flow.remoteLibrary.selectedLibraryEntry?.book) onLibraryChanged()
                token?.let { completeLoadMutation(it, DetailMutationStatus(it.operation, DetailMutationPhase.SUCCESS)) }
                return
            }
            if (!directoryCurrent()) {
                abandonLoadMutation(token)
                if (libraryBookBefore != flow.remoteLibrary.selectedLibraryEntry?.book) onLibraryChanged()
                return
            }
            val requestedDirectory = directoryRequest?.await() ?: requestDirectorySurface()
            if (!directoryCurrent()) {
                abandonLoadMutation(token)
                return
            }
            publishDirectoryResult(requestedDirectory, previousDirectory)
            if (libraryBookBefore != flow.remoteLibrary.selectedLibraryEntry?.book) onLibraryChanged()
            token?.let { currentToken ->
                completeLoadMutation(
                    currentToken,
                    if (requestedDetail is SourceBookState.Failure || requestedDirectory is SourceBookState.Failure) {
                        DetailMutationStatus(currentToken.operation, DetailMutationPhase.ERROR, "source-read-failed")
                    } else {
                        DetailMutationStatus(currentToken.operation, DetailMutationPhase.SUCCESS)
                    },
                )
            }
        } catch (cancelled: CancellationException) {
            abandonLoadMutation(token)
            if (isCurrent(generation, book)) {
                clearSurfaceReadVerification(detail = true)
                if (directoryCurrent()) clearSurfaceReadVerification(detail = false)
            }
            throw cancelled
        } catch (error: Throwable) {
            token?.let {
                completeLoadMutation(it, DetailMutationStatus(it.operation, DetailMutationPhase.ERROR, "source-read-failed"))
            }
            throw error
        } finally {
            directoryRequest?.cancel()
        }
    }
    suspend fun acceptVerifiedDetailResult() {
        state = flow.detailState
        if (state is SourceBookState.Content && flow.remoteLibrary.selectedLibraryEntry != null) {
            onLibraryChanged()
        }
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

    suspend fun loadDirectory(offlineOnly: Boolean = false) {
        if (admittedDetail?.directoryAvailable == false) return
        val book = selectedBook ?: return
        val generation = requestGeneration
        val directoryGeneration = ++directoryRequestGeneration
        val directoryOwner = flow.operationPackage?.let(flow::controlledBrowserOwner)
        fun directoryCurrent() = isCurrentDirectory(generation, directoryGeneration, book, directoryOwner)
        savedState.remove<String>(NativeReadSessionOnlyKey)
        clearSurfaceReadVerification(detail = false)
        directoryRefreshFailure = null
        val descriptor = try { if (offlineOnly) null else flow.searchDescriptor() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: SourceException) { null }
        if (!directoryCurrent()) return
        directoryAvailable = descriptor?.directoryAvailable ?: admittedDetail?.directoryAvailable ?: true
        if (!directoryAvailable) return
        val previous = (directoryState as? SourceBookState.Content)?.takeIf { it.value.bookIdentity == book.identity }
        if (previous == null) directoryState = SourceBookState.Loading
        val requestedDirectory = flow.requestDirectory(book, offlineOnly) { error ->
            if (directoryCurrent()) retainReadVerification(error, detail = false)
        }
        if (directoryCurrent()) publishDirectoryResult(requestedDirectory, previous)
    }
    suspend fun resumeDirectoryIfNeeded(): Boolean {
        if (!needsDirectoryLoad()) return false
        loadDirectory()
        return true
    }

    suspend fun resumeDirectoryAfterVerifiedDetail() {
        loadDirectory()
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
            Command.REFRESH_DETAIL -> loadAll(operation = DetailMutationOperation.REFRESH_DETAIL)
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

    suspend fun addBookToWebsite(book: SourceBookSummary, directUserLease: org.tsuyomi.source.extensionmanager.SourceFavoriteWriteLease) {
        if (selectedBook?.identity != book.identity) return
        val selection = flow.favoriteSelectionOwner(book)
        mutateRemote(DetailMutationOperation.ADD_TO_REMOTE, directUserLease.nativeCookieCustody) {
            flow.modern.setFavorite(book, true, directUserLease) { !disposed && selection() }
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
        val result = flow.refreshRemoteLibrarySnapshot(packageInfo)
        if (result !is RemoteLibrarySnapshotRefreshResult.Success) return false
        flow.remoteLibrary.refreshSelection(book)
        onLibraryChanged()
        return true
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
            if (renewedRead == null) flow.modern.pullFavorites(recoveryOwnerId) else renewedRead()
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
    suspend fun refreshCachedChapterStatuses() {
        if (cacheState.working) return
        val context = cacheContext() ?: return
        val generation = ++cacheGeneration
        val validChapterIds = context.directory.chapters.mapTo(linkedSetOf()) { it.chapterId }
        val cachedChapterIds = flow.cachedChapterIds(context.book.identity, validChapterIds)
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
                val phase = when (flow.cacheChapter(context.book, chapter)) {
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
                withContext(NonCancellable) { refreshCachedChapterStatuses() }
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

    private fun isCurrentDirectory(generation: Long, directoryGeneration: Long, book: SourceBookSummary, owner: (() -> Boolean)?): Boolean =
        !disposed && generation == requestGeneration && directoryGeneration == directoryRequestGeneration &&
            selectedBook?.identity == book.identity && owner?.invoke() != false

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
    private val preparedResume = flow.consumePreparedResumeLoad()?.takeIf { it.sourceOwner() }
    private var mountedImageOwner = preparedResume?.imageOwner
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
        (flow.directoryState as? SourceBookState.Content)?.value?.takeIf { it.bookIdentity == flow.selectedBook?.identity },
    )
    val chapters: List<SourceChapter> get() = readerDirectory?.chapters.orEmpty()
    val directoryUnit: SourceDirectoryUnit get() = readerDirectory?.unit ?: SourceDirectoryUnit.CHAPTER
    var currentChapter: SourceChapter? by mutableStateOf(flow.selectedChapter)
        private set
    private var requestGeneration = 0L
    var documentGeneration: Long by mutableLongStateOf(0L)
        private set
    private var recordedMountedDocumentGeneration = -1L
    private var imageContentGeneration by mutableLongStateOf(0L)
    var imageStates: Map<String, CoverUiState> by mutableStateOf(emptyMap())
        private set
    private val imageJobs = mutableMapOf<String, Job>()
    private val visibleImageIds = HashSet<String>()
    val imageGeneration: Long get() = imageContentGeneration
    private var pendingLocator: ReaderLocator? = null
    private var pendingFragment: String? = null
    var pendingChapter: SourceChapter? by mutableStateOf(null)
        private set
    var chapterSelectionGeneration: Long by mutableLongStateOf(0L)
        private set
    private var pendingChapterEnd: Boolean? = null
    private var mountedBoundaryLocator: ReaderLocator? = null
    private val prefetchedResponses = ArrayDeque<SourceReaderLoad>(3)
    private var prefetchedSourceOwner = preparedResume?.sourceOwner
    private var preloadJob: Job? = null
    private val preloadImageJobs = mutableMapOf<String, Job>()
    private var preloadContext: ReaderPreloadContext? = null
    private var preloadGeneration = 0L
    private var activePackageRevision: String? = null
    private var routeSourceOwner: (() -> Boolean)? = null
    var sourceReady: Boolean by mutableStateOf(false)
        private set
    private var mountedDocumentOfflineOnly = preparedResume?.offlineOnly ?: savedState.get<Boolean>(ReaderOfflineKey) ?: false
    fun requireExplicitRead() {
        if (document == null && failure == null) failure = SourceException(SourceErrorCode.EXTENSION_CANCELLED,
            SourceDiagnostic("native-read-return", "source-native-read", "cancelled"))
    }

    fun sourceUnavailable() {
        requestGeneration++
        routeSourceOwner = null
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
        val summary = savedState.get<String>(ReaderSummaryKey)
        val chapterBytes = savedState.get<ByteArray>(ReaderChapterKey)
        if (sourceId != packageInfo.manifest.sourceId.value || packageSha != packageInfo.packageSha256 ||
            grant != packageInfo.effectiveGrantFingerprint.orEmpty() || summary == null || chapterBytes == null) {
            sourceUnavailable()
            return
        }
        if (activePackageRevision == packageSha && routeSourceOwner?.invoke() == true &&
            (pendingChapter ?: currentChapter) == flow.selectedChapter) return
        val generation = ++requestGeneration
        savedState.remove<String>(NativeReadSessionOnlyKey)
        clearReadVerification()
        sourceReady = false
        loading = true
        try {
            val selection = withContext(Dispatchers.IO) {
                val book = SourceValueCodec.decodeSummary(Json.parseToJsonElement(summary).jsonObject)
                require(book.identity.sourceId == sourceId)
                SourceFlowSnapshot(book, SourceValueCodec.decodeReaderChapter(chapterBytes, book.identity))
            }
            currentCoroutineContext().ensureActive()
            if (generation != requestGeneration) return
            if (readerDirectory?.bookIdentity != selection.book.identity) readerDirectory = null
            if (document?.identity?.book != selection.book.identity ||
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
            routeSourceOwner = { current() && flow.selectedBook?.identity == selection.book.identity }
            activePackageRevision = packageSha
            if (document == null) currentChapter = selection.chapter
            selection.chapter?.let { updateDirectory(selection.book, it, (flow.directoryState as? SourceBookState.Content)?.value) }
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
        if (savedState.get<String>(ReaderSourceIdKey) != null && routeSourceOwner?.invoke() != true) {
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


    suspend fun load(offlineOnly: Boolean = mountedDocumentOfflineOnly, refresh: Boolean = false) {
        if (!admitReaderRoute()) return
        val book = flow.selectedBook ?: return
        val chapter = pendingChapter ?: currentChapter ?: flow.selectedChapter ?: return
        if (document?.identity?.book?.let { it != book.identity } == true) replaceDocument(null)
        val generation = ++requestGeneration
        savedState.remove<String>(NativeReadSessionOnlyKey)
        loading = true
        failure = null
        if (offlineOnly) {
            imageContentGeneration++
            cancelPreload()
            imageJobs.values.forEach(Job::cancel)
            imageJobs.clear()
            visibleImageIds.clear()
            imageStates = emptyMap()
        }
        var prefetched: SourceReaderLoad? = null
        try {
            val directory = (flow.directoryState as? SourceBookState.Content)
                ?.takeIf { it.value.bookIdentity == book.identity }
                ?: flow.requestDirectory(book, offlineOnly)
            if (!isCurrent(generation, book, chapter)) return
            updateDirectory(book, chapter, (directory as? SourceBookState.Content)?.value)
            prefetched = if (refresh || offlineOnly || prefetchedSourceOwner?.invoke() != true) null
                else cachedResponse(DocumentIdentity(book.identity, chapter.chapterId))
            val result = flow.requestChapter(
                book = book,
                chapter = chapter,
                offlineOnly = offlineOnly,
                prefetchedLoad = prefetched,
                refresh = refresh,
            )
            if (result.failure != null) prefetchedResponses.removeAll { it === prefetched }
            if (!isCurrent(generation, book, chapter)) return
            applyLoadResult(result, book, chapter, generation)
        } catch (cancelled: CancellationException) {
            // Reject this attempt without replay, but let a later explicit read acquire fresh authority.
            prefetchedResponses.removeAll { it === prefetched }
            if (isCurrent(generation, book, chapter)) loading = false
            throw cancelled
        }
    }
    private fun updateDirectory(book: SourceBookSummary, chapter: SourceChapter, directory: SourceDirectory?) {
        val admitted = directory?.takeIf { it.bookIdentity == book.identity }
        val unit = admitted?.unit ?: readerDirectory?.takeIf { it.bookIdentity == book.identity }?.unit
            ?: SourceDirectoryUnit.CHAPTER
        readerDirectory = admitted?.takeIf { it.chapters.isNotEmpty() }
            ?: SourceDirectory(book.identity, listOf(chapter), unit)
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
        val generation = ++requestGeneration
        updateDirectory(book, chapter, (flow.directoryState as? SourceBookState.Content)?.value)
        try {
            applyLoadResult(result, book, chapter, generation)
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
        get() = pendingChapter ?: currentChapter ?: flow.selectedChapter
    val loadTargetChapter: SourceChapter? get() = verificationChapter


    fun dismissFailure() { failure = null }
    fun clearReadVerification() {
        val current = failure ?: return
        if (current.nativeReadVerification() != null) failure = SourceException(current.code, current.diagnostic)
    }
    fun revalidateReadVerification() {
        if (failure?.nativeReadVerification() != null && routeSourceOwner?.invoke() != true) clearReadVerification()
    }

    private suspend fun selectChapter(chapter: SourceChapter, fragment: String?, adjacentEnd: Boolean? = null) {
        if (!admitReaderRoute()) return
        val book = flow.selectedBook ?: return
        currentCoroutineContext().ensureActive()
        val generation = ++requestGeneration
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
            cancelPreload()
        }
        try {
            if (adjacentEnd == null) flow.prepareChapter(chapter)
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            if (generation == requestGeneration) loading = false
            throw cancelled
        }
        if (generation != requestGeneration || flow.selectedBook?.identity != book.identity ||
            (adjacentEnd == null && flow.selectedChapter != chapter)
        ) return
        if (adjacentEnd != null) {
            pendingChapter = chapter
            loading = true
        } else {
            pendingChapter = chapter
            rememberChapter(chapter)
            cancelPreload()
            loading = false
        }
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
        val generation = ++requestGeneration
        pendingFragment = null
        pendingChapter = null
        pendingChapterEnd = null
        mountedBoundaryLocator = null
        cancelPreload()
        val loaded = document
        if (loaded?.identity?.book == book.identity && loaded.identity.contentId == locator.document.contentId
        ) {
            restoredLocator = locator
            restorationGeneration++
            documentGeneration++
            savedState.remove<String>(PendingBookmarkKey)
            pendingLocator = null
            failure = null
            loading = false
            return
        }
        val chapter = chapters.firstOrNull { it.chapterId == locator.document.contentId }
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
            flow.prepareChapter(chapter)
            currentCoroutineContext().ensureActive()
        } catch (cancelled: CancellationException) {
            if (generation == requestGeneration) loading = false
            throw cancelled
        }
        if (generation != requestGeneration || flow.selectedBook?.identity != book.identity) return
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
        generation: Long,
    ) {
        try {
            result.document?.let { precomputeReaderLayoutItems(flow.applicationContext, it) }
            if (!isCurrent(generation, book, chapter)) return
            publishLoadResult(result, book, chapter, generation)
        } catch (cancelled: CancellationException) {
            if (isCurrent(generation, book, chapter)) {
                loading = false
                currentCoroutineContext().ensureActive()
                if (result.sourceOwner()) {
                    failure = SourceException(SourceErrorCode.EXTENSION_CANCELLED,
                        SourceDiagnostic("reader-publication-retired", "reader-publication", "read-authority-retired"))
                }
            }
            throw cancelled
        }
    }

    private suspend fun publishLoadResult(
        result: SourceReaderLoad,
        book: SourceBookSummary,
        chapter: SourceChapter,
        generation: Long,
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
        if (!isCurrent(generation, book, chapter)) return
        currentCoroutineContext().ensureActive()
        if (result.document != null && !result.sourceOwner()) throw CancellationException("Reader document owner retired")
        if (pendingTarget && result.document != null && targetLocator == null) {
            failure = bookmarkUnavailable()
            loading = false
            return
        }
        if (result.document == null && document?.identity?.book == book.identity) {
            failure = result.failure
            loading = false
            return
        }
        val commitAdjacentSelection = result.document != null && pendingChapterEnd != null
        val context = currentCoroutineContext()
        result.publish {
            context.ensureActive()
            if (!isCurrent(generation, book, chapter)) throw CancellationException("Reader request retired")
            if (result.document != null && !result.sourceOwner()) throw CancellationException("Reader document owner retired")
            if (result.document != null) {
                if (prefetchedSourceOwner?.invoke() != true) prefetchedResponses.clear()
                prefetchedSourceOwner = result.sourceOwner
                cacheResponse(result)
            }
            replaceDocument(result.document, if (result.document != null) result.offlineOnly else mountedDocumentOfflineOnly)
            restoredLocator = targetLocator ?: result.restoredLocator
            if (result.document != null) {
                mountedImageOwner = result.imageOwner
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
                if (isCurrent(generation, book, chapter)) flow.prepareChapter(chapter)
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
        val chapter = currentChapter ?: return
        val offlineOnly = mountedDocumentOfflineOnly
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

    fun preloadAdjacent(
        scope: CoroutineScope,
        enabled: Boolean,
        repository: CoverRepository?,
        packageRevision: String?,
        credentialRevision: String?,
        settleDelayMillis: Long = 600L,
    ) {
        val activeDocument = document
        val book = flow.selectedBook
        val chapter = currentChapter
        val sourceOwner = prefetchedSourceOwner
        if (!enabled || loading || mountedDocumentOfflineOnly || settleDelayMillis < 0L || activeDocument == null || book == null || chapter == null ||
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
        if (preloadContext == context) return
        cancelPreload()
        preloadContext = context
        val preloadToken = preloadGeneration
        val chapterIndex = chapters.indexOfFirst { it.chapterId == chapter.chapterId }
        val nextChapter = chapterIndex.takeIf { it >= 0 }?.let { chapters.getOrNull(it + 1) }
        preloadJob = scope.launch {
            if (settleDelayMillis > 0L) delay(settleDelayMillis)
            if (!isPreloadCurrent(preloadToken, expectedDocumentGeneration, activeDocument, book, chapter, sourceOwner)) return@launch

            activeDocument.blocks.asSequence()
                .flatMap { it.nestedBlocks().asSequence() }
                .filterIsInstance<ReaderBlock.Image>()
                .filter { image ->
                    !imageStates.containsKey(image.blockId) && imageJobs[image.blockId]?.isActive != true
                }
                .take(MaxPrefetchedImages)
                .forEach { image ->
                    if (!isPreloadCurrent(preloadToken, expectedDocumentGeneration, activeDocument, book, chapter, sourceOwner)) return@launch
                    loadImage(
                        block = image,
                        repository = repository,
                        packageRevision = packageRevision,
                        credentialRevision = credentialRevision,
                        scope = scope,
                        silentFailure = true,
                    )
                }

            val adjacent = nextChapter ?: return@launch
            if (cachedResponse(DocumentIdentity(book.identity, adjacent.chapterId)) != null) {
                return@launch
            }
            if (!isPreloadCurrent(preloadToken, expectedDocumentGeneration, activeDocument, book, chapter, sourceOwner)) return@launch
            val prefetched = flow.prefetchChapter(book, adjacent, sourceOwner) ?: return@launch
            prefetched.document?.let { precomputeReaderLayoutItems(flow.applicationContext, it) }
            prefetched.publish {
                if (isPreloadCurrent(preloadToken, expectedDocumentGeneration, activeDocument, book, chapter, sourceOwner) &&
                    prefetched.sourceOwner()) cacheResponse(prefetched)
            }
        }
    }

    private fun cachedResponse(identity: DocumentIdentity): SourceReaderLoad? {
        val response = prefetchedResponses.lastOrNull { it.document?.identity == identity } ?: return null
        prefetchedResponses.remove(response)
        if (!response.sourceOwner()) return null
        prefetchedResponses.addLast(response)
        return response
    }

    private fun cacheResponse(response: SourceReaderLoad) {
        val identity = response.document?.identity ?: return
        prefetchedResponses.removeAll { it.document?.identity == identity }
        if (prefetchedResponses.size == 3) prefetchedResponses.removeFirst()
        prefetchedResponses.addLast(response)
    }

    fun dispose() {
        requestGeneration++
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
        mountedDocumentOfflineOnly = offlineOnly
        if (savedState.get<String>(ReaderSourceIdKey) != null) savedState[ReaderOfflineKey] = offlineOnly
        documentGeneration++
    }

    private fun cancelPreload() {
        preloadGeneration++
        preloadJob?.cancel()
        preloadJob = null
        preloadImageJobs.forEach { (blockId, job) ->
            job.cancel()
            if (imageJobs[blockId] === job) imageJobs.remove(blockId)
            imageStates = imageStates - blockId
        }
        preloadImageJobs.clear()
        preloadContext = null
    }

    private fun isPreloadCurrent(
        preloadToken: Long,
        expectedDocumentGeneration: Long,
        expectedDocument: ReaderDocument,
        expectedBook: SourceBookSummary,
        expectedChapter: SourceChapter,
        sourceOwner: () -> Boolean,
    ): Boolean = preloadToken == preloadGeneration &&
        expectedDocumentGeneration == documentGeneration &&
        document == expectedDocument &&
        flow.selectedBook?.identity == expectedBook.identity &&
        currentChapter?.chapterId == expectedChapter.chapterId && sourceOwner()

    private fun isCurrent(
        generation: Long,
        book: SourceBookSummary,
        chapter: SourceChapter,
    ): Boolean = generation == requestGeneration &&
        flow.selectedBook?.identity == book.identity &&
        (pendingChapter ?: currentChapter)?.chapterId == chapter.chapterId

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
    val visibleBooks: List<SourceBookSummary>
        get() = selectedTargetId?.let { targetId -> books.filter { it.remoteTargetId == targetId } } ?: books

    suspend fun restore(sourceId: String) {
        val request = ++requestGeneration
        val packageInfo = packageProvider()?.takeIf { it.manifest.sourceId.value == sourceId }
        val sourceOwner = packageInfo?.let(flow::controlledBrowserOwner)
        if (packageInfo?.sourcePolicy != null && sourceOwner?.invoke() == true) flow.modern.restoreFavorites()
        val nativeOwner = if (packageInfo?.sourcePolicy != null) flow.modern.favoriteSnapshotOwner() else null
        reloadUnresolved(sourceId)
        if (request != requestGeneration) return
        if (mountedMirrorOwner?.invoke() == false) {
            books = emptyList()
            targets = emptyList()
            clearSelection()
            status = RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
        }
        val snapshot = packageInfo?.let { flow.remoteMirrorSnapshot(it) }
        if (request != requestGeneration) return
        if (packageInfo == null || packageProvider()?.packageSha256 != packageInfo.packageSha256 ||
            packageProvider()?.effectiveGrantFingerprint != packageInfo.effectiveGrantFingerprint ||
            (packageInfo.sourcePolicy != null && (snapshot == null || sourceOwner?.invoke() != true || nativeOwner?.invoke() != true))) {
            books = emptyList()
            targets = emptyList()
            clearSelection()
            status = RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
            return
        }
        if (snapshot == null) return
        mountedMirrorOwner = nativeOwner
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
        status = if (books.isEmpty()) RemoteLibraryRouteStatus.Empty else RemoteLibraryRouteStatus.Content
    }

    suspend fun refresh() {
        val request = ++requestGeneration
        val packageInfo = packageProvider() ?: run {
            loading = false
            status = RemoteLibraryRouteStatus.Failure("source-unavailable")
            return
        }
        loading = true
        status = RemoteLibraryRouteStatus.Loading
        try {
            val result = flow.refreshRemoteLibrarySnapshot(packageInfo)
            if (request != requestGeneration) return
            if (mountedMirrorOwner?.invoke() == false) {
                books = emptyList()
                targets = emptyList()
                clearSelection()
            }
            if (packageProvider()?.packageSha256 != packageInfo.packageSha256) {
                status = RemoteLibraryRouteStatus.Failure("source-changed")
                return
            }
            status = when (result) {
                is RemoteLibrarySnapshotRefreshResult.Success -> {
                    val nativeOwner = if (packageInfo.sourcePolicy != null) flow.modern.favoriteSnapshotOwner() else null
                    reloadUnresolved(packageInfo.manifest.sourceId.value)
                    if (request != requestGeneration) return
                    if (nativeOwner != null && !nativeOwner()) {
                        books = emptyList()
                        targets = emptyList()
                        clearSelection()
                        RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
                    } else {
                        mountedMirrorOwner = nativeOwner
                        books = result.books
                        targets = result.targets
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
        } finally {
            if (request == requestGeneration) loading = false
        }
    }
    fun toggleSelection(book: SourceBookSummary) {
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
        val packageInfo = packageProvider()?.takeIf { info -> selected.all { it.identity.sourceId == info.manifest.sourceId.value } }
        val result = packageInfo?.let { flow.copyRemoteLibraryToLocal(it, selected, mountedMirrorOwner) } ?: run {
            if (mountedMirrorOwner?.invoke() == false) {
                books = emptyList()
                targets = emptyList()
                clearSelection()
            }
            status = RemoteLibraryRouteStatus.Failure("mirror-owner-unavailable")
            return null
        }
        status = RemoteLibraryRouteStatus.Copied(result.total, result.added)
        clearSelection()
        return result
    }

    fun selectTarget(targetId: String?) {
        selectedTargetId = targetId
    }

    suspend fun requestRemove(book: SourceBookSummary) {
        val packageInfo = packageProvider() ?: return
        val policy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.REMOVE]
        if (policy == null) return
        removeConfirmationBook = book
    }

    fun dismissRemove() {
        removeConfirmationBook = null
    }

    suspend fun confirmRemove(book: SourceBookSummary): RemoteMutationUiResult {
        if (removeConfirmationBook != book) return RemoteMutationUiResult.Failure("remove-confirmation-retired")
        removeConfirmationBook = null
        val result = flow.removeBookFromWebsite(book)
        if (result is RemoteMutationUiResult.Confirmed) {
            books = books.filterNot { it.identity == book.identity }
            selectedIds = selectedIds - remoteLibrarySelectionId(book)
            persistSelection()
        }
        reloadUnresolved(book.identity.sourceId)
        status = RemoteLibraryRouteStatus.Mutation("remove", result)
        return result
    }

    suspend fun requestMove(book: SourceBookSummary) {
        val packageInfo = packageProvider() ?: return
        val policy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.MOVE]
        if (policy == null) return
        moveTargetSelectionBook = book
    }

    fun dismissMove() {
        moveTargetSelectionBook = null
    }

    suspend fun confirmMove(book: SourceBookSummary, targetId: String, targetName: String): RemoteMutationUiResult {
        moveTargetSelectionBook = null
        val result = flow.moveBookOnWebsite(book, targetId, targetName)
        if (result is RemoteMutationUiResult.Confirmed) {
            books = books.map { if (it.identity == book.identity) it.copy(remoteTargetId = targetId) else it }
        }
        reloadUnresolved(book.identity.sourceId)
        status = RemoteLibraryRouteStatus.Mutation("move", result, targetName)
        return result
    }


    private suspend fun reloadUnresolved(sourceId: String) {
        unresolvedBookOperations = flow.unresolvedReconciliations()
            .asSequence()
            .filter { it.sourceId == sourceId }
            .associate { it.remoteBookId to it.operation }
    }

    private fun persistSelection() {
        savedState[SelectedIdsKey] = selectedIds.toList()
    }

    companion object {
        const val SelectedIdsKey = "source.remote-library.selected"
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
    packageProvider: () -> VerifiedHxpPackage?,
): SourceRemoteLibraryRouteOwner = remember(entry, flow) {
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
