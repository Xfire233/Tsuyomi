/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import kotlin.coroutines.ContinuationInterceptor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.core.database.RemoteAddRequest
import org.tsuyomi.core.database.RemoteMutationRequest
import org.tsuyomi.shared.librarydomain.RemoteReconciliationRecord
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.shared.librarydomain.SourceAvailability
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.core.database.RemoteMirrorReplaceRequest
import org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot
import org.tsuyomi.shared.librarydomain.RemoteMirrorTargetSnapshot
import org.tsuyomi.shared.librarydomain.RemoteLibraryTraversal
import org.tsuyomi.shared.librarydomain.SourceRemotePolicy
import org.tsuyomi.core.network.DirectActionBinding
import org.tsuyomi.core.security.CredentialStorageException
import org.tsuyomi.core.security.SourceCredentialPartition
import org.tsuyomi.core.security.VerifiedBrowserSessionStore
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.RemoteTarget
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceDiagnostic
import org.tsuyomi.shared.sourcecontract.SourceErrorCode
import org.tsuyomi.shared.sourcecontract.SourceException
import org.tsuyomi.source.extensionmanager.HxpRemoteOperationPolicy
import org.tsuyomi.source.extensionmanager.RemoteOperation
import org.tsuyomi.source.extensionmanager.VerifiedHxpPackage

internal class SourceRemoteLibraryCoordinator(
    private val context: Context,
    private val library: RoomLibraryRepository,
    private val sessionOwner: SourceSessionOwner,
    private val remoteCapabilitySetFingerprint: (VerifiedHxpPackage) -> String,
    private val requestCoalescer: SourceRequestCoalescer? = null,
    private val clockEpochMillis: () -> Long = System::currentTimeMillis,
    private val isOnlineCheck: () -> Boolean = { isNetworkOnline(context) },
) {
    private val credentialStore = VerifiedBrowserSessionStore(context)
    private val remoteAddMutex = Mutex()
    private val remoteRefreshMutex = Mutex()
    private var selectedIdentity: BookIdentity.Remote? = null
    private data class CapturedRemoteClient(
        val active: ActiveSourceSession,
        val packageInfo: VerifiedHxpPackage,
        val client: SourceFlowSession,
        val sourceId: String,
        val lease: RemoteExecutionLease,
        val sourceEnabledRevision: Long,
        val favoritesPullRevision: Long,
        val durableOwner: String,
        val mirrorAlignment: String?,
        val credentialRevision: String,
        val routeCurrent: (() -> Boolean)? = null,
    )

    private sealed interface RemoteClientCapture {
        data class Ready(val session: CapturedRemoteClient) : RemoteClientCapture
        data class Failure(val safeCode: String) : RemoteClientCapture
    }

    var selectedLibraryEntry: LibraryEntry? by mutableStateOf(null)
        private set
    var selectedBookInLibrary: Boolean by mutableStateOf(false)
        private set
    var selectedBookReconciliation: RemoteReconciliationState? by mutableStateOf(null)
        private set
    var selectedBookReconciliationOperation: String? by mutableStateOf(null)
        private set
    var selectedBookReconciliationReadOnly: Boolean by mutableStateOf(false)
        private set
    var selectedBookAddWritesRemote: Boolean by mutableStateOf(false)
        private set
    var selectedBookRemoveWritesRemote: Boolean by mutableStateOf(false)
        private set
    var selectedBookMoveWritesRemote: Boolean by mutableStateOf(false)
        private set

    fun reset() {
        selectedIdentity = null
        selectedLibraryEntry = null
        selectedBookInLibrary = false
        selectedBookReconciliation = null
        selectedBookReconciliationOperation = null
        selectedBookReconciliationReadOnly = false
        selectedBookAddWritesRemote = false
        selectedBookRemoveWritesRemote = false
        selectedBookMoveWritesRemote = false
    }

    fun beginSelection(identity: BookIdentity.Remote) {
        selectedIdentity = identity
        selectedLibraryEntry = null
        selectedBookInLibrary = false
        selectedBookReconciliation = null
        selectedBookReconciliationOperation = null
        selectedBookReconciliationReadOnly = false
        selectedBookAddWritesRemote = false
        selectedBookRemoveWritesRemote = false
        selectedBookMoveWritesRemote = false
    }

    suspend fun refreshSelection(summary: SourceBookSummary) {
        val active = sessionOwner.active()
        refreshSelection(summary, active, active?.let(sessionOwner::clientFor))
    }

    private suspend fun refreshSelection(
        summary: SourceBookSummary,
        active: ActiveSourceSession?,
        client: SourceFlowSession?,
    ) {
        if (selectedIdentity != summary.identity) return
        val activePackage = active?.packageInfo
        val addPolicy = activePackage?.manifest?.capabilities?.remoteLibrary?.policies?.get(RemoteOperation.ADD)
        val availability = library.sourceAvailability(summary.identity.sourceId)
        val addWritesRemote =
            availability?.available == true && activePackage != null && addPolicy != null &&
            remoteAddCredentialReady(activePackage, addPolicy.origin)
        val removePolicy = activePackage?.manifest?.capabilities?.remoteLibrary?.policies?.get(RemoteOperation.REMOVE)
        val removeWritesRemote =
            availability?.available == true && activePackage != null && removePolicy != null &&
            remoteAddCredentialReady(activePackage, removePolicy.origin)
        val movePolicy = activePackage?.manifest?.capabilities?.remoteLibrary?.policies?.get(RemoteOperation.MOVE)
        val moveWritesRemote =
            availability?.available == true && activePackage != null && movePolicy != null &&
            remoteAddCredentialReady(activePackage, movePolicy.origin)
        val entry = library.libraryEntry(summary.identity)
        val reconciliation = activePackage?.let { reconciliation(it, summary.identity) }
        val sourceEnabled = library.sourceRemotePolicy(summary.identity.sourceId)?.sourceEnabled == true
        val publishSelection = {
            if (selectedIdentity == summary.identity) {
                selectedLibraryEntry = entry
                selectedBookAddWritesRemote = addWritesRemote && sourceEnabled
                selectedBookRemoveWritesRemote = removeWritesRemote && sourceEnabled
                selectedBookMoveWritesRemote = moveWritesRemote && sourceEnabled
                selectedBookInLibrary = entry?.localMembership == true
                selectedBookReconciliation = reconciliation?.state
                selectedBookReconciliationOperation = reconciliation?.operation
                selectedBookReconciliationReadOnly = reconciliation?.credentialAuthority != null
            }
        }
        if (active == null) publishSelection()
        else if (client != null) sessionOwner.performWithCurrentClient(active, client, publishSelection)
    }

    suspend fun pull(
        packageInfo: VerifiedHxpPackage,
        aggregateLimitBytes: Long = MAX_REMOTE_LIBRARY_AGGREGATE_BYTES,
    ): RemoteLibraryPullResult {
        require(aggregateLimitBytes in 1..MAX_REMOTE_LIBRARY_AGGREGATE_BYTES)
        return when (val captured = captureRemoteClient(packageInfo, favoritesPull = true)) {
            is RemoteClientCapture.Failure -> RemoteLibraryPullResult.Failure(captured.safeCode)
            is RemoteClientCapture.Ready -> pullCaptured(captured.session, aggregateLimitBytes)
        }
    }

    suspend fun refreshRemoteLibrarySnapshot(
        packageInfo: VerifiedHxpPackage,
        routeCurrent: (() -> Boolean)? = null,
        intent: SourceRequestIntent = SourceRequestIntent.FOLDER_PULL,
    ): RemoteLibrarySnapshotRefreshResult {
        if (routeCurrent?.let { withContext(Dispatchers.Main.immediate) { it() } } == false) {
            return RemoteLibrarySnapshotRefreshResult.Failure("source-changed")
        }
        val session = when (val captured = captureRemoteClient(packageInfo, favoritesPull = true)) {
            is RemoteClientCapture.Failure -> return RemoteLibrarySnapshotRefreshResult.Failure(captured.safeCode)
            is RemoteClientCapture.Ready -> captured.session
        }
        if (!isOnlineCheck()) {
            return RemoteLibrarySnapshotRefreshResult.Failure("network-offline")
        }
        suspend fun executeRefresh(): RemoteLibrarySnapshotRefreshResult {
            return remoteRefreshMutex.withLock refreshLock@ {
                remoteAdmissionFailure(session, favoritesPull = true)?.let {
                    return@refreshLock RemoteLibrarySnapshotRefreshResult.Failure(it)
                }
                if (!isOnlineCheck()) {
                    return@refreshLock RemoteLibrarySnapshotRefreshResult.Failure("network-offline")
                }
                remoteAddMutex.withLock snapshotLock@ {
                    remoteAdmissionFailure(session, favoritesPull = true)?.let {
                        return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure(it)
                    }
                    val recovery = legacyRecoveryRecords(session)
                    val pull = pullCaptured(session, MAX_REMOTE_LIBRARY_AGGREGATE_BYTES, recovery = emptyList())
                    if (pull !is RemoteLibraryPullResult.Success) return@snapshotLock pull.toSnapshotRefreshResult()
                    if (!pull.membershipComplete && pull.books.isEmpty()) return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure("incomplete-page")
                    remoteAdmissionFailure(session, favoritesPull = true)?.let {
                        return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure(it)
                    }
                    val targetRead = readRemoteTargets(session, favoritesPull = true)
                    val targets = when (targetRead) {
                        is RemoteTargetReadResult.Success -> targetRead.targets
                        RemoteTargetReadResult.Unsupported -> library.remoteMirrorSnapshot(session.sourceId,
                            expectedDurableOwner = session.durableOwner, mirrorAlignment = session.mirrorAlignment)
                            ?.targets
                            ?.map { RemoteTarget(it.targetId, it.displayName, it.parentId, it.kind) }
                            .orEmpty()
                        RemoteTargetReadResult.LoginRequired -> return@snapshotLock RemoteLibrarySnapshotRefreshResult.LoginRequired
                        RemoteTargetReadResult.VerificationRequired -> return@snapshotLock RemoteLibrarySnapshotRefreshResult.VerificationRequired
                        RemoteTargetReadResult.Cancelled -> return@snapshotLock RemoteLibrarySnapshotRefreshResult.Cancelled
                        is RemoteTargetReadResult.Failure -> return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure(targetRead.safeCode)
                    }
                    remoteAdmissionFailure(session, favoritesPull = true)?.let {
                        return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure(it)
                    }
                    val savedBooks = try {
                        persistRemoteMirrorSnapshot(session, pull.books, targets, pull.membershipComplete)
                    } catch (error: SourceException) {
                        return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure(error.diagnostic.safeCode)
                    } catch (_: android.database.sqlite.SQLiteException) {
                        return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure("mirror-storage-unavailable")
                    }
                    remoteAdmissionFailure(session, favoritesPull = true)?.let {
                        return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure(it)
                    }
                    if (savedBooks == null) {
                        if (pull.membershipComplete) return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure("source-changed")
                        return@snapshotLock RemoteLibrarySnapshotRefreshResult.Success(pull.books, emptyList(), membershipComplete = false)
                    }
                    if (pull.membershipComplete) {
                        try { observeLegacyTraversal(session, normalizeRemoteTargetMembership(pull.books, targets), recovery) }
                        catch (error: SourceException) { return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure(error.diagnostic.safeCode) }
                    }
                    remoteAdmissionFailure(session, favoritesPull = true)?.let {
                        return@snapshotLock RemoteLibrarySnapshotRefreshResult.Failure(it)
                    }
                    RemoteLibrarySnapshotRefreshResult.Success(savedBooks, targets, membershipComplete = pull.membershipComplete)
                }
            }
        }
        val coalescer = requestCoalescer
        val result = if (coalescer == null) {
            executeRefresh()
        } else {
            val handoverGeneration = SourceGatewayFactory.ownerGeneration(context, session.packageInfo) ?: "unverified"
            val key = SourceRequestKey(
                sourceId = session.sourceId,
                durableOwner = session.durableOwner,
                ownerGeneration = buildString {
                    append(handoverGeneration)
                    append('\u0000')
                    append(session.active.ownerGeneration)
                    append('\u0000')
                    append(session.packageInfo.packageSha256)
                    append('\u0000')
                    append(session.sourceEnabledRevision)
                    append('\u0000')
                    append(session.favoritesPullRevision)
                    append('\u0000')
                    append(session.credentialRevision)
                },
                targetKey = session.mirrorAlignment ?: "mirror",
                intent = intent,
            )
            val callerContext = currentCoroutineContext().minusKey(Job).minusKey(ContinuationInterceptor)
            try {
                coalescer.coalesce(key) { withContext(callerContext) { executeRefresh() } }
            } catch (cancelled: CancellationException) {
                currentCoroutineContext().ensureActive()
                val failure = remoteAdmissionFailure(session, favoritesPull = true)
                    ?: if (routeCurrent?.let { withContext(Dispatchers.Main.immediate) { it() } } == false) "source-changed" else null
                if (failure != null || cancelled.isCoalescedOwnerRetired()) {
                    RemoteLibrarySnapshotRefreshResult.Failure(failure ?: "source-changed")
                } else {
                    throw cancelled
                }
            }
        }
        if (routeCurrent?.let { withContext(Dispatchers.Main.immediate) { it() } } == false) {
            return RemoteLibrarySnapshotRefreshResult.Failure("source-changed")
        }
        return result
    }

    private suspend fun pullCaptured(
        session: CapturedRemoteClient,
        aggregateLimitBytes: Long,
        recovery: List<RemoteReconciliationRecord>? = null,
    ): RemoteLibraryPullResult {
        if (session.packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.READ] == null) {
            return RemoteLibraryPullResult.Failure("remote-read-not-granted")
        }
        val records = recovery ?: legacyRecoveryRecords(session)
        val traversal = RemoteLibraryTraversal(session.sourceId, aggregateLimitBytes, MAX_REMOTE_LIBRARY_RECORDS)
        var cursor: String? = null
        while (true) {
            remoteAdmissionFailure(session, favoritesPull = true)?.let { return RemoteLibraryPullResult.Failure(it) }
            val page = try {
                session.client.listRemoteLibrary(cursor, admission = { requireRemoteAdmission(session, favoritesPull = true) })
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: SourceException) {
                remoteAdmissionFailure(session, favoritesPull = true)?.let { return RemoteLibraryPullResult.Failure(it) }
                return error.toPullResult()
            }
            remoteAdmissionFailure(session, favoritesPull = true)?.let { return RemoteLibraryPullResult.Failure(it) }
            when (val decision = traversal.accept(page)) {
                is RemoteLibraryTraversal.Decision.Failure -> return RemoteLibraryPullResult.Failure(decision.safeCode)
                is RemoteLibraryTraversal.Decision.Continue -> cursor = decision.cursor
                is RemoteLibraryTraversal.Decision.Complete -> {
                    if (decision.membershipComplete) {
                        try { observeLegacyTraversal(session, decision.books, records) }
                        catch (error: SourceException) { return RemoteLibraryPullResult.Failure(error.diagnostic.safeCode) }
                    }
                    remoteAdmissionFailure(session, favoritesPull = true)?.let { return RemoteLibraryPullResult.Failure(it) }
                    return RemoteLibraryPullResult.Success(decision.books, decision.membershipComplete)
                }
            }
        }
    }

    private suspend fun legacyRecoveryRecords(session: CapturedRemoteClient): List<RemoteReconciliationRecord> =
        library.unresolvedReconciliationsForSource(session.sourceId, session.durableOwner).filter { it.credentialAuthority == null }

    private suspend fun observeLegacyTraversal(session: CapturedRemoteClient, books: List<SourceBookSummary>, recovery: List<RemoteReconciliationRecord>) {
        if (recovery.isEmpty()) return
        val byId = books.associateBy { it.identity.remoteBookId }
        val identity = selectedIdentity?.takeIf { it.sourceId == session.sourceId }
        for (record in recovery) {
            // A positive listing with unknown grouping cannot settle a previously targeted MOVE.
            val listed = byId[record.remoteBookId]
            if (record.operation.equals("MOVE", ignoreCase = true) && listed != null && listed.remoteTargetId == null) continue
            val observed = SourceGatewayFactory.withSourcePublication(context) {
                library.observeRemoteMutation(record, Instant.now()) { requireRemoteAdmission(session, favoritesPull = true) }
            }
            if (observed && identity?.remoteBookId == record.remoteBookId && remoteAdmissionFailure(session, favoritesPull = true) == null) {
                sessionOwner.performWithCurrentClient(session.active, session.client) {
                    if (selectedIdentity == identity) {
                        selectedBookReconciliation = RemoteReconciliationState.CURRENT_STATE_OBSERVED
                        selectedBookReconciliationOperation = record.operation
                    }
                }
            }
        }
    }

    private suspend fun captureRemoteClient(
        expectedPackage: VerifiedHxpPackage?,
        favoritesPull: Boolean = false,
    ): RemoteClientCapture {
        val active = sessionOwner.active() ?: return RemoteClientCapture.Failure("source-not-open")
        val packageInfo = active.packageInfo
        if (expectedPackage != null && (
                packageInfo.packageSha256 != expectedPackage.packageSha256 ||
                    packageInfo.manifest.sourceId.value != expectedPackage.manifest.sourceId.value ||
                    packageInfo.effectiveGrantFingerprint != expectedPackage.effectiveGrantFingerprint
                )
        ) return RemoteClientCapture.Failure("source-changed")
        val client = sessionOwner.clientFor(active) ?: return RemoteClientCapture.Failure("source-changed")
        val sourceId = packageInfo.manifest.sourceId.value
        val (durableOwner, mirrorAlignment, credentialRevision) = try {
            Triple(SourceGatewayFactory.durableOwner(context, packageInfo), SourceGatewayFactory.mirrorAlignment(context, packageInfo),
                SourceGatewayFactory.credentialStorageRevision(context, packageInfo))
        } catch (_: CredentialStorageException) {
            return RemoteClientCapture.Failure("source-reverification-required")
        }
        if (client.credentialStorageRevision?.let { it != credentialRevision } == true) return RemoteClientCapture.Failure("source-changed")
        val availability = library.sourceAvailability(sourceId)
            ?: return RemoteClientCapture.Failure("source-unavailable")
        val policy = library.sourceRemotePolicy(sourceId)
            ?: return RemoteClientCapture.Failure("remote-policy-missing")
        if (!policy.sourceEnabled) return RemoteClientCapture.Failure("source-disabled")
        if (favoritesPull && !policy.favoritesPullEnabled) return RemoteClientCapture.Failure("favorites-pull-disabled")
        if (!availability.available || availability.verifiedVersion != packageInfo.manifest.version.original) {
            return RemoteClientCapture.Failure("source-unavailable")
        }
        val lease = RemoteExecutionLease(
            packageInfo.packageSha256,
            packageInfo.manifest.version.original,
            policy.capabilitySetFingerprint,
            availability.generation,
            active.ownerGeneration,
        )
        val captured = CapturedRemoteClient(
            active, packageInfo, client, sourceId, lease, policy.sourceEnabledRevision, policy.favoritesPullRevision,
            durableOwner, mirrorAlignment, credentialRevision,
        )
        remoteAdmissionFailure(captured, favoritesPull)?.let { return RemoteClientCapture.Failure(it) }
        return RemoteClientCapture.Ready(captured)
    }

    private suspend fun readRemoteTargets(
        session: CapturedRemoteClient,
        favoritesPull: Boolean = false,
    ): RemoteTargetReadResult {
        remoteAdmissionFailure(session, favoritesPull)?.let { return RemoteTargetReadResult.Failure(it) }
        if (session.packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.TARGETS] == null) {
            return RemoteTargetReadResult.Unsupported
        }
        val targets = try {
            session.client.listRemoteTargets(admission = { requireRemoteAdmission(session, favoritesPull) })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: SourceException) {
            remoteAdmissionFailure(session, favoritesPull)?.let { return RemoteTargetReadResult.Failure(it) }
            return error.toTargetReadResult()
        }
        remoteAdmissionFailure(session, favoritesPull)?.let { return RemoteTargetReadResult.Failure(it) }
        if (targets.sourceId != session.sourceId) return RemoteTargetReadResult.Failure("source-identity-mismatch")
        return RemoteTargetReadResult.Success(session.sourceId, targets.targets)
    }

    private suspend fun persistRemoteMirrorSnapshot(
        session: CapturedRemoteClient,
        books: List<SourceBookSummary>,
        targets: List<RemoteTarget>,
        membershipComplete: Boolean,
        updatedAt: Instant = Instant.ofEpochMilli(clockEpochMillis()),
    ): List<SourceBookSummary>? {
        if (remoteAdmissionFailure(session, favoritesPull = true) != null) return null
        val normalizedBooks = if (membershipComplete) normalizeRemoteTargetMembership(books, targets) else books
        val enrichedBooks = normalizedBooks.map { summary ->
            val existing = library.book(summary.identity)
            summary.copy(
                author = summary.author ?: existing?.author,
                coverUrl = summary.coverUrl ?: existing?.coverUrl,
                coverPurpose = if (summary.coverUrl != null) summary.coverPurpose else existing?.coverPurpose ?: summary.coverPurpose,
                canonicalUrl = summary.canonicalUrl.takeIf(String::isNotBlank) ?: existing?.canonicalUrl.orEmpty(),
            )
        }
        return SourceGatewayFactory.withSourcePublication(context) {
            if (remoteAdmissionFailure(session, favoritesPull = true) != null) return@withSourcePublication null
            val saved = library.saveRemoteMirrorSnapshotIfSourceCurrent(
                RemoteMirrorReplaceRequest(
                    sourceId = session.sourceId,
                    sourceName = session.packageInfo.manifest.displayName,
                    books = enrichedBooks.map { RemoteMirrorBookSnapshot(it.toLibraryBook(updatedAt), it.remoteTargetId) },
                    targets = targets.map {
                        RemoteMirrorTargetSnapshot(
                            sourceId = session.sourceId,
                            targetId = it.targetId,
                            displayName = it.displayName,
                            parentId = it.parentId,
                            kind = it.kind,
                            updatedAtEpochSecond = updatedAt.epochSecond,
                        )
                    },
                    updatedAt = updatedAt,
                    durableOwner = session.durableOwner,
                    membershipComplete = membershipComplete,
                ),
                expectedVersion = session.lease.packageVersion,
                expectedGeneration = session.lease.sourceGeneration,
                expectedCapabilityFingerprint = session.lease.capabilitySetFingerprint,
                expectedSourceEnabledRevision = session.sourceEnabledRevision,
                expectedFavoritesPullRevision = session.favoritesPullRevision,
                mirrorAlignment = session.mirrorAlignment,
                admission = { requireRemoteAdmission(session, favoritesPull = true) },
            )
            if (!saved || remoteAdmissionFailure(session, favoritesPull = true) != null) return@withSourcePublication null
            if (membershipComplete) enrichedBooks else library.remoteMirrorSnapshot(session.sourceId, session.durableOwner,
                mirrorAlignment = session.mirrorAlignment)?.books?.map { item ->
                SourceBookSummary(item.book.identity as BookIdentity.Remote, item.book.title, item.book.author,
                    item.book.coverUrl, item.book.canonicalUrl.orEmpty(), remoteTargetId = item.targetId, coverPurpose = item.book.coverPurpose)
            }
        }
    }

    suspend fun copyToLocal(
        packageInfo: VerifiedHxpPackage,
        selected: Set<BookIdentity.Remote>,
        routeCurrent: (() -> Boolean)?,
    ): RemoteLibraryCopyResult? = try {
        val sourceId = packageInfo.manifest.sourceId.value
        val generation = SourceGatewayFactory.ownerGeneration(context, packageInfo)
            ?: throw CredentialStorageException(org.tsuyomi.core.security.CredentialStorageError.UNAVAILABLE)
        val owner = SourceGatewayFactory.durableOwner(context, packageInfo)
        val alignment = SourceGatewayFactory.mirrorAlignment(context, packageInfo)
        suspend fun admit() {
            currentCoroutineContext().ensureActive()
            if (routeCurrent?.let { withContext(Dispatchers.Main.immediate) { it() } } == false ||
                SourceGatewayFactory.ownerGeneration(context, packageInfo) != generation ||
                SourceGatewayFactory.durableOwner(context, packageInfo) != owner ||
                SourceGatewayFactory.mirrorAlignment(context, packageInfo) != alignment)
                throw CancellationException("Mirror selection retired")
        }
        SourceGatewayFactory.withSourcePublication(context) {
            library.copyRemoteMirrorToLocal(sourceId, owner, alignment, selected, ::admit)
        }?.let { RemoteLibraryCopyResult(selected.size, it) }
    } catch (_: CredentialStorageException) { null }
    catch (_: CancellationException) { currentCoroutineContext().ensureActive(); null }
    catch (_: android.database.sqlite.SQLiteException) { null }

    suspend fun addLocalBook(summary: SourceBookSummary?, importedAt: Instant = Instant.now()): RemoteAddUiResult =
        remoteAddMutex.withLock {
            val selected = summary?.takeIf { selectedIdentity == it.identity }
                ?: return@withLock RemoteAddUiResult.Failure("book-not-selected")
            if (selectedBookInLibrary) return@withLock RemoteAddUiResult.Failure("book-already-added")
            library.addToLibrary(selected.toLibraryBook(importedAt))
            if (selectedIdentity == selected.identity) {
                selectedLibraryEntry = library.libraryEntry(selected.identity)
                selectedBookInLibrary = true
            }
            RemoteAddUiResult.LocalOnly
        }

    suspend fun toggleReadLater(summary: SourceBookSummary?, importedAt: Instant = Instant.now()): Boolean =
        remoteAddMutex.withLock {
            val selected = summary?.takeIf { selectedIdentity == it.identity }
                ?: error("Book is not selected")
            val current = library.libraryEntry(selected.identity)
            val next = !(current?.readLater ?: false)
            library.setReadLater(selected.toLibraryBook(importedAt), next, importedAt)
            val updated = requireNotNull(library.libraryEntry(selected.identity)) { "Book is not in library" }
            if (selectedIdentity == selected.identity) {
                selectedLibraryEntry = updated
                selectedBookInLibrary = updated.localMembership
            }
            next
        }

    suspend fun addBookToWebsite(summary: SourceBookSummary?, importedAt: Instant = Instant.now()): RemoteAddUiResult =
        withRemoteMutationClient({ RemoteAddUiResult.Failure(it) }) withLock@ { session ->
            val selected = summary ?: return@withLock RemoteAddUiResult.Failure("book-not-selected")
            addBookToWebsiteLocked(selected, importedAt, expectedSession = session)
        }

    private suspend inline fun <T> withRemoteMutationClient(
        onFailure: (String) -> T,
        action: (CapturedRemoteClient) -> T,
    ): T {
        // Capture before queueing: a later off/on cannot adopt a fresh epoch for an old intent.
        val session = when (val captured = captureRemoteClient(null)) {
            is RemoteClientCapture.Failure -> return onFailure(captured.safeCode)
            is RemoteClientCapture.Ready -> captured.session
        }
        return remoteAddMutex.withLock {
            remoteAdmissionFailure(session)?.let { return@withLock onFailure(it) }
            action(session)
        }
    }

    suspend fun retryBook(summary: SourceBookSummary?, importedAt: Instant = Instant.now()): RemoteAddUiResult =
        withRemoteMutationClient({ RemoteAddUiResult.Failure(it) }) withLock@ { session ->
            val selected = summary?.takeIf { selectedIdentity == it.identity }
                ?: return@withLock RemoteAddUiResult.Failure("book-not-selected")
            val existing = library.book(selected.identity)
                ?: return@withLock RemoteAddUiResult.Failure("book-not-local")
            retryRemoteAddLocked(selected, existing, importedAt, expectedSession = session)
        }

    suspend fun retryLocalBook(book: LibraryBook, importedAt: Instant = Instant.now()): RemoteAddUiResult =
        withRemoteMutationClient({ RemoteAddUiResult.Failure(it) }) withLock@ { session ->
            val identity = book.identity as? BookIdentity.Remote
                ?: return@withLock RemoteAddUiResult.Failure("book-not-remote")
            if (session.sourceId != identity.sourceId) {
                return@withLock RemoteAddUiResult.Failure("remote-add-source-not-open")
            }
            val currentEntry = library.libraryEntries().firstOrNull { it.book.identity == book.identity }
                ?: return@withLock RemoteAddUiResult.Failure("book-not-local")
            val currentBook = currentEntry.book
            val summary = SourceBookSummary(
                identity = identity,
                title = currentBook.title,
                author = currentBook.author,
                coverUrl = currentBook.coverUrl,
                coverPurpose = currentBook.coverPurpose,
                canonicalUrl = currentBook.canonicalUrl.orEmpty(),
            )
            retryRemoteAddLocked(summary, currentBook, importedAt, expectedSession = session)
        }

    suspend fun removeBook(summary: SourceBookSummary?): Boolean {
        val selected = summary ?: return false
        val removed = library.removeFromLibrary(selected.identity)
        if (removed && selectedIdentity == selected.identity) refreshSelection(selected)
        return removed
    }



    suspend fun removeBookFromWebsite(summary: SourceBookSummary?, importedAt: Instant = Instant.now()): RemoteMutationUiResult =
        withRemoteMutationClient({ RemoteMutationUiResult.Failure(it) }) withLock@ { session ->
            val selected = summary ?: return@withLock RemoteMutationUiResult.Failure("book-not-selected")
            if (remoteMutationBlocked(selected.identity, session)) {
                return@withLock RemoteMutationUiResult.Failure("remote-mutation-blocked-unresolved")
            }
            val packageInfo = session.packageInfo
            if (packageInfo.manifest.sourceId.value != selected.identity.sourceId) {
                return@withLock RemoteMutationUiResult.Failure("source-changed")
            }
            val policy = library.sourceRemotePolicy(selected.identity.sourceId)
            val availability = library.sourceAvailability(selected.identity.sourceId)
            val removePolicy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.REMOVE]
            val credentialReady = removePolicy != null && remoteAddCredentialReady(packageInfo, removePolicy.origin)
            if (policy == null || availability?.available != true || removePolicy == null ||
                policy.capabilitySetFingerprint.isBlank() || !credentialReady
            ) {
                return@withLock RemoteMutationUiResult.Failure("remote-remove-not-authorized")
            }
            executeRemoteRemove(selected, packageInfo, policy, availability, removePolicy, importedAt, expectedSession = session)
        }

    suspend fun removeBookForBatch(
        summary: SourceBookSummary,
        expectedSessionRevision: String,
        importedAt: Instant = Instant.now(),
    ): BatchRemoteRemoveStep = withRemoteMutationClient({ BatchRemoteRemoveStep.NotAttempted(it) }) withLock@ { session ->
        if (session.sourceId != summary.identity.sourceId) {
            return@withLock BatchRemoteRemoveStep.NotAttempted("source-changed")
        }
        if (session.credentialRevision != expectedSessionRevision) {
            return@withLock BatchRemoteRemoveStep.NotAttempted("session-revision-mismatch")
        }
        if (remoteMutationBlocked(summary.identity, session)) {
            return@withLock BatchRemoteRemoveStep.NotAttempted("remote-mutation-blocked-unresolved")
        }
        val packageInfo = session.packageInfo
        val policy = library.sourceRemotePolicy(summary.identity.sourceId)
        val availability = library.sourceAvailability(summary.identity.sourceId)
        val removePolicy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.REMOVE]
        val credentialReady = removePolicy != null && remoteAddCredentialReady(packageInfo, removePolicy.origin)
        if (policy == null || availability?.available != true || removePolicy == null ||
            policy.capabilitySetFingerprint.isBlank() || !credentialReady
        ) {
            return@withLock BatchRemoteRemoveStep.NotAttempted("remote-remove-not-authorized")
        }
        val preHandoverGeneration = withContext(Dispatchers.IO) {
            SourceGatewayFactory.ownerGeneration(context, packageInfo)
        } ?: return@withLock BatchRemoteRemoveStep.NotAttempted("source-reverification-required")
        when (val result = executeRemoteRemove(summary, packageInfo, policy, availability, removePolicy, importedAt, expectedSession = session)) {
            RemoteMutationUiResult.Confirmed -> {
                val postSnapshot = withContext(Dispatchers.IO) {
                    try {
                        Triple(
                            SourceGatewayFactory.credentialStorageRevision(context, packageInfo),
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
                    return@withLock BatchRemoteRemoveStep.Unresolved("post-write-revision-unavailable")
                }
                if (postOwner == session.durableOwner &&
                    postHandover == preHandoverGeneration &&
                    postRevision != expectedSessionRevision
                ) {
                    val updated = sessionOwner.updateSessionCredentialStorageRevision(
                        sourceId = session.sourceId,
                        packageSha256 = packageInfo.packageSha256,
                        expectedEffectiveGrantFingerprint = packageInfo.effectiveGrantFingerprint,
                        expectedOwnerGeneration = session.active.ownerGeneration,
                        expectedHandoverGeneration = postHandover,
                        expectedDurableOwner = session.durableOwner,
                        fromRevision = expectedSessionRevision,
                        toRevision = postRevision,
                    )
                    if (!updated && sessionOwner.clientFor(session.active)?.credentialStorageRevision != null) {
                        return@withLock BatchRemoteRemoveStep.Unresolved("post-write-revision-unavailable")
                    }
                }
                BatchRemoteRemoveStep.Confirmed(postRevision)
            }
            RemoteMutationUiResult.Unresolved -> BatchRemoteRemoveStep.Unresolved()
            RemoteMutationUiResult.Cancelled -> BatchRemoteRemoveStep.NotAttempted("cancelled")
            RemoteMutationUiResult.CurrentStateObserved -> BatchRemoteRemoveStep.NotAttempted("current-state-observed")
            is RemoteMutationUiResult.Failure -> BatchRemoteRemoveStep.NotAttempted(result.safeCode)
        }
    }

    suspend fun moveBookOnWebsite(
        summary: SourceBookSummary?,
        targetId: String,
        targetName: String,
        importedAt: Instant = Instant.now(),
    ): RemoteMutationUiResult = withRemoteMutationClient({ RemoteMutationUiResult.Failure(it) }) withLock@ { session ->
        val selected = summary ?: return@withLock RemoteMutationUiResult.Failure("book-not-selected")
        if (remoteMutationBlocked(selected.identity, session)) {
            return@withLock RemoteMutationUiResult.Failure("remote-mutation-blocked-unresolved")
        }
        executeAuthorizedMoveLocked(selected, targetId, targetName, importedAt, expectedSession = session)
    }

    suspend fun listRemoteTargets(): RemoteTargetReadResult = when (val captured = captureRemoteClient(null)) {
        is RemoteClientCapture.Failure -> RemoteTargetReadResult.Failure(captured.safeCode)
        is RemoteClientCapture.Ready -> readRemoteTargets(captured.session)
    }

    suspend fun remoteMirrorSnapshot(packageInfo: VerifiedHxpPackage): RemoteMirrorSnapshot? =
        readOwnedMirror(packageInfo) { owner, alignment ->
            library.remoteMirrorSnapshot(packageInfo.manifest.sourceId.value,
                expectedDurableOwner = owner, mirrorAlignment = alignment)
        }

    suspend fun knownFavoriteMembership(packageInfo: VerifiedHxpPackage, identity: BookIdentity.Remote): Boolean? {
        if (packageInfo.manifest.sourceId.value != identity.sourceId || !packageInfo.hasWebsiteFavorites) return null
        return readOwnedMirror(packageInfo) { owner, alignment ->
            library.knownFavoriteMembership(identity, owner, mirrorAlignment = alignment) {}
        }
    }

    suspend fun reconciliation(packageInfo: VerifiedHxpPackage, identity: BookIdentity.Remote): RemoteReconciliationRecord? {
        if (packageInfo.manifest.sourceId.value != identity.sourceId) return null
        return readOwnedMirror(packageInfo) { owner, _ -> library.bookReconciliation(identity.sourceId, identity.remoteBookId, owner) }
    }

    private suspend fun <T> readOwnedMirror(packageInfo: VerifiedHxpPackage, read: suspend (String, String?) -> T?): T? =
        withContext(Dispatchers.IO) {
            try {
                val generation = SourceGatewayFactory.ownerGeneration(context, packageInfo) ?: return@withContext null
                val owner = SourceGatewayFactory.durableOwner(context, packageInfo)
                val alignment = SourceGatewayFactory.mirrorAlignment(context, packageInfo)
                val result = read(owner, alignment)
                result.takeIf { SourceGatewayFactory.ownerGeneration(context, packageInfo) == generation &&
                    SourceGatewayFactory.mirrorAlignment(context, packageInfo) == alignment &&
                    SourceGatewayFactory.durableOwner(context, packageInfo) == owner }
            } catch (_: CredentialStorageException) { null }
        }

    suspend fun addBookToWebsiteTarget(
        summary: SourceBookSummary,
        targetId: String,
        targetName: String,
        defaultTargetId: String,
        importedAt: Instant = Instant.now(),
        pinLocally: Boolean = false,
    ): RemoteTargetedAddResult = withRemoteMutationClient({ RemoteTargetedAddResult.Failure(it) }) withLock@ { session ->
        if (session.sourceId != summary.identity.sourceId) {
            return@withLock RemoteTargetedAddResult.Failure("source-changed")
        }
        val pendingTarget = targetId.takeIf { it != defaultTargetId }
        var pinnedLocally = false
        val add = addBookToWebsiteLocked(
            summary = summary,
            importedAt = importedAt,
            continuationTargetId = pendingTarget,
            continuationTargetName = targetName.takeIf { pendingTarget != null },
            expectedSession = session,
            pinLocally = pinLocally,
            onPinnedLocally = { pinnedLocally = true },
        )
        when (add) {
            RemoteAddUiResult.Confirmed -> RemoteTargetedAddResult.Unresolved
            RemoteAddUiResult.CurrentStateObserved -> RemoteTargetedAddResult.Failure("current-state-observed-prior-outcome-unknown")
            RemoteAddUiResult.Unresolved -> if (pinnedLocally) RemoteTargetedAddResult.PinnedPendingRemoteVerify else RemoteTargetedAddResult.Unresolved
            RemoteAddUiResult.Cancelled -> RemoteTargetedAddResult.Cancelled
            is RemoteAddUiResult.Failure -> RemoteTargetedAddResult.Failure(add.safeCode)
            RemoteAddUiResult.LocalOnly -> RemoteTargetedAddResult.Failure("local-only")
        }
    }

    suspend fun retryRemoteMutation(
        summary: SourceBookSummary?,
        importedAt: Instant = Instant.now(),
        expectedOperation: RemoteOperation? = null,
    ): RemoteMutationUiResult =
        withRemoteMutationClient({ RemoteMutationUiResult.Failure(it) }) withLock@ { capturedSession ->
            val selected = summary ?: return@withLock RemoteMutationUiResult.Failure("book-not-selected")
            if (capturedSession.sourceId != selected.identity.sourceId) {
                return@withLock RemoteMutationUiResult.Failure("source-changed")
            }
            val record = library.bookReconciliation(selected.identity.sourceId, selected.identity.remoteBookId, capturedSession.durableOwner)
                ?: return@withLock RemoteMutationUiResult.Failure("no-reconciliation-record")
            if (record.credentialAuthority != null) return@withLock RemoteMutationUiResult.Unresolved
            if (expectedOperation != null && !record.operation.equals(expectedOperation.name, ignoreCase = true)) {
                return@withLock RemoteMutationUiResult.Failure("reconciliation-operation-changed")
            }
            if (record.state == RemoteReconciliationState.UNRESOLVED) {
                return@withLock if (observeCurrentState(capturedSession, record)) RemoteMutationUiResult.CurrentStateObserved
                else RemoteMutationUiResult.Unresolved
            }
            if (record.state !in RETRYABLE_RECONCILIATION_STATES) {
                return@withLock RemoteMutationUiResult.Failure("reconciliation-not-retryable")
            }
            if (!record.hasWriteAuthority(capturedSession)) return@withLock RemoteMutationUiResult.Failure("source-changed")
            if (selectedIdentity == selected.identity) {
                selectedBookReconciliationOperation = record.operation
            }
            when (record.operation.lowercase()) {
                "remove" -> {
                    val packageInfo = capturedSession.packageInfo
                    val policy = library.sourceRemotePolicy(selected.identity.sourceId)
                    val availability = library.sourceAvailability(selected.identity.sourceId)
                    val removePolicy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.REMOVE]
                    val credentialReady = removePolicy != null && remoteAddCredentialReady(packageInfo, removePolicy.origin)
                    if (policy == null || availability?.available != true || removePolicy == null || !credentialReady) {
                        return@withLock RemoteMutationUiResult.Failure("remote-remove-not-authorized")
                    }
                    executeRemoteRemove(
                        selected,
                        packageInfo,
                        policy,
                        availability,
                        removePolicy,
                        importedAt,
                        expectedSession = capturedSession,
                    )
                }
                "move" -> {
                    val targetId = record.targetId ?: return@withLock RemoteMutationUiResult.Failure("missing-target-id")
                    executeAuthorizedMoveLocked(
                        selected,
                        targetId,
                        record.targetName ?: targetId,
                        importedAt,
                        expectedSession = capturedSession,
                    )
                }
                "add" -> {
                    val existing = library.book(selected.identity)
                        ?: return@withLock RemoteMutationUiResult.Failure("book-not-local")
                    when (val addResult = retryRemoteAddLocked(selected, existing, importedAt, expectedSession = capturedSession)) {
                        RemoteAddUiResult.Confirmed -> RemoteMutationUiResult.Confirmed
                        RemoteAddUiResult.CurrentStateObserved -> RemoteMutationUiResult.CurrentStateObserved
                        RemoteAddUiResult.Unresolved -> RemoteMutationUiResult.Unresolved
                        RemoteAddUiResult.Cancelled -> RemoteMutationUiResult.Cancelled
                        is RemoteAddUiResult.Failure -> RemoteMutationUiResult.Failure(addResult.safeCode)
                        RemoteAddUiResult.LocalOnly -> RemoteMutationUiResult.Failure("local-only")
                    }
                }
                else -> RemoteMutationUiResult.Failure("unknown-reconciliation-operation")
            }
        }

    suspend fun acknowledgeUnresolved(identity: BookIdentity.Remote): Boolean =
        withRemoteMutationClient({ false }) withLock@ { session ->
            if (session.sourceId != identity.sourceId) return@withLock false
            val record = library.bookReconciliation(identity.sourceId, identity.remoteBookId, session.durableOwner)
                ?: return@withLock false
            record.credentialAuthority == null && record.state == RemoteReconciliationState.UNRESOLVED &&
                observeCurrentState(session, record)
        }

    private suspend fun observeCurrentState(session: CapturedRemoteClient, record: RemoteReconciliationRecord): Boolean {
        val result = pullCaptured(session, MAX_REMOTE_LIBRARY_AGGREGATE_BYTES, recovery = listOf(record))
        if (result !is RemoteLibraryPullResult.Success || !result.membershipComplete) return false
        val observed = library.bookReconciliation(record.sourceId, record.remoteBookId, session.durableOwner)
        return observed?.id == record.id && observed.state == RemoteReconciliationState.CURRENT_STATE_OBSERVED &&
            remoteAdmissionFailure(session, favoritesPull = true) == null
    }

    private fun RemoteReconciliationRecord.hasWriteAuthority(session: CapturedRemoteClient): Boolean =
        packageDigest == session.lease.packageSha256 && capabilitySetFingerprint == session.lease.capabilitySetFingerprint

    private suspend fun executeAuthorizedMoveLocked(
        selected: SourceBookSummary,
        targetId: String,
        targetName: String,
        importedAt: Instant,
        expectedSession: CapturedRemoteClient,
    ): RemoteMutationUiResult {
        val session = expectedSession
        if (session.sourceId != selected.identity.sourceId) return RemoteMutationUiResult.Failure("source-changed")
        remoteAdmissionFailure(session)?.let { return RemoteMutationUiResult.Failure(it) }
        val packageInfo = session.packageInfo
        val policy = library.sourceRemotePolicy(selected.identity.sourceId)
        val availability = library.sourceAvailability(selected.identity.sourceId)
        val movePolicy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.MOVE]
        val credentialReady = movePolicy != null && remoteAddCredentialReady(packageInfo, movePolicy.origin)
        if (policy == null || availability?.available != true || movePolicy == null ||
            policy.capabilitySetFingerprint.isBlank() || !credentialReady
        ) {
            return RemoteMutationUiResult.Failure("remote-move-not-authorized")
        }
        return executeRemoteMove(
            selected,
            targetId,
            targetName,
            packageInfo,
            policy,
            availability,
            movePolicy,
            importedAt,
            session,
        )
    }


    private suspend fun executeRemoteRemove(
        summary: SourceBookSummary,
        packageInfo: VerifiedHxpPackage,
        policy: SourceRemotePolicy,
        availability: SourceAvailability,
        removePolicy: HxpRemoteOperationPolicy,
        importedAt: Instant,
        expectedSession: CapturedRemoteClient,
    ): RemoteMutationUiResult {
        val session = expectedSession
        if (session.packageInfo.packageSha256 != packageInfo.packageSha256 || session.sourceId != summary.identity.sourceId) {
            return RemoteMutationUiResult.Failure("source-changed")
        }
        val client = session.client
        val lease = session.lease
        remoteAdmissionFailure(session)?.let { return RemoteMutationUiResult.Failure(it) }
        val reconciliationId = library.beginRemoteMutation(
            RemoteMutationRequest(
                book = summary.toLibraryBook(importedAt),
                operation = "remove",
                packageDigest = packageInfo.packageSha256,
                packageVersion = packageInfo.manifest.version.original,
                capabilitySetFingerprint = policy.capabilitySetFingerprint,
                registryGeneration = availability.generation,
                startedAt = importedAt,
                durableOwner = session.durableOwner,
            ),
        )
        val token = sessionOwner.directActionTokens.mint(
            DirectActionBinding(
                summary.identity.sourceId,
                summary.identity.remoteBookId,
                reconciliationId,
                lease.packageSha256,
                lease.packageVersion,
                lease.capabilitySetFingerprint,
                lease.sourceGeneration,
                lease.ownerGeneration,
            ),
        ) {
            if (!remoteClientLeaseStillValid(session) ||
                !remoteAddCredentialReady(packageInfo, removePolicy.origin)
            ) return@mint false
            library.transitionRemoteMutation(
                reconciliationId,
                RemoteReconciliationState.PENDING_USER_ACTION,
                RemoteReconciliationState.IN_FLIGHT,
                Instant.now(),
                expectedSourceEnabledRevision = session.sourceEnabledRevision,
                admission = { requireRemoteAdmission(session, favoritesPull = false) },
            )
        }
        return try {
            if (selectedIdentity == summary.identity && remoteClientLeaseStillValid(session)) {
                selectedBookReconciliation = RemoteReconciliationState.PENDING_USER_ACTION
                selectedBookReconciliationOperation = "remove"
            }
            if (remoteAdmissionFailure(session) != null) {
                return settleFailedRemoteMutation(
                    session,
                    token,
                    reconciliationId,
                    summary.identity,
                    null,
                )
            }
            val result = client.removeRemoteLibrary(summary.identity.remoteBookId, token)
            check(result.identity == summary.identity)
            // The legacy grant has a list read but no exact independent write readback.
            // A signed acknowledgement (even "already absent") cannot settle the effect.
            settleFailedRemoteMutation(session, token, reconciliationId, summary.identity, null)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                settleFailedRemoteMutation(
                    session,
                    token,
                    reconciliationId,
                    summary.identity,
                    null,
                )
            }
            throw cancelled
        } catch (error: Throwable) {
            settleFailedRemoteMutation(
                session,
                token,
                reconciliationId,
                summary.identity,
                (error as? SourceException)?.diagnostic?.correlationId,
            )
        }
    }

    private suspend fun executeRemoteMove(
        summary: SourceBookSummary,
        targetId: String,
        targetName: String,
        packageInfo: VerifiedHxpPackage,
        policy: SourceRemotePolicy,
        availability: SourceAvailability,
        movePolicy: HxpRemoteOperationPolicy,
        importedAt: Instant,
        expectedSession: CapturedRemoteClient,
    ): RemoteMutationUiResult {
        val session = expectedSession
        if (session.packageInfo.packageSha256 != packageInfo.packageSha256 || session.sourceId != summary.identity.sourceId) {
            return RemoteMutationUiResult.Failure("source-changed")
        }
        val client = session.client
        val lease = session.lease
        remoteAdmissionFailure(session)?.let { return RemoteMutationUiResult.Failure(it) }
        val reconciliationId = library.beginRemoteMutation(
            RemoteMutationRequest(
                book = summary.toLibraryBook(importedAt),
                operation = "move",
                targetId = targetId,
                targetName = targetName,
                packageDigest = packageInfo.packageSha256,
                packageVersion = packageInfo.manifest.version.original,
                capabilitySetFingerprint = policy.capabilitySetFingerprint,
                registryGeneration = availability.generation,
                startedAt = importedAt,
                durableOwner = session.durableOwner,
            ),
        )
        val token = sessionOwner.directActionTokens.mint(
            DirectActionBinding(
                summary.identity.sourceId,
                summary.identity.remoteBookId,
                reconciliationId,
                lease.packageSha256,
                lease.packageVersion,
                lease.capabilitySetFingerprint,
                lease.sourceGeneration,
                lease.ownerGeneration,
            ),
        ) {
            if (!remoteClientLeaseStillValid(session) ||
                !remoteAddCredentialReady(packageInfo, movePolicy.origin)
            ) return@mint false
            library.transitionRemoteMutation(
                reconciliationId,
                RemoteReconciliationState.PENDING_USER_ACTION,
                RemoteReconciliationState.IN_FLIGHT,
                Instant.now(),
                expectedSourceEnabledRevision = session.sourceEnabledRevision,
                admission = { requireRemoteAdmission(session, favoritesPull = false) },
            )
        }
        return try {
            if (selectedIdentity == summary.identity && remoteClientLeaseStillValid(session)) {
                selectedBookReconciliation = RemoteReconciliationState.PENDING_USER_ACTION
                selectedBookReconciliationOperation = "move"
            }
            if (remoteAdmissionFailure(session) != null) {
                return settleFailedRemoteMutation(
                    session,
                    token,
                    reconciliationId,
                    summary.identity,
                    null,
                )
            }
            val result = client.moveRemoteLibrary(summary.identity.remoteBookId, targetId, token)
            check(result.identity == summary.identity && result.targetId == targetId)
            settleFailedRemoteMutation(session, token, reconciliationId, summary.identity, null)
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                settleFailedRemoteMutation(
                    session,
                    token,
                    reconciliationId,
                    summary.identity,
                    null,
                )
            }
            throw cancelled
        } catch (error: Throwable) {
            settleFailedRemoteMutation(
                session,
                token,
                reconciliationId,
                summary.identity,
                (error as? SourceException)?.diagnostic?.correlationId,
            )
        }
    }

    private suspend fun settleFailedRemoteMutation(
        session: CapturedRemoteClient,
        token: String,
        reconciliationId: String,
        identity: BookIdentity.Remote,
        diagnosticId: String?,
    ): RemoteMutationUiResult = withContext(NonCancellable) {
        sessionOwner.directActionTokens.revoke(token)
        val cancelled = library.transitionRemoteMutation(
            reconciliationId,
            RemoteReconciliationState.PENDING_USER_ACTION,
            RemoteReconciliationState.CANCELLED,
            Instant.now(),
        )
        if (cancelled) {
            updateReconciliation(session, identity, RemoteReconciliationState.CANCELLED)
            RemoteMutationUiResult.Cancelled
        } else {
            val changed = library.transitionRemoteMutation(
                reconciliationId,
                RemoteReconciliationState.IN_FLIGHT,
                RemoteReconciliationState.UNRESOLVED,
                Instant.now(),
                diagnosticId,
            )
            if (changed) updateReconciliation(session, identity, RemoteReconciliationState.UNRESOLVED)
            RemoteMutationUiResult.Unresolved
        }
    }

    private suspend fun retryRemoteAddLocked(
        summary: SourceBookSummary,
        existing: LibraryBook,
        importedAt: Instant,
        expectedSession: CapturedRemoteClient,
    ): RemoteAddUiResult {
        val session = expectedSession
        val reconciliation = library.bookReconciliation(summary.identity.sourceId, summary.identity.remoteBookId, session.durableOwner)
        if (reconciliation?.operation?.uppercase() != "ADD" ||
            reconciliation.state !in RETRYABLE_RECONCILIATION_STATES
        ) {
            return RemoteAddUiResult.Failure("remote-add-not-retryable")
        }
        if (session.sourceId != summary.identity.sourceId) return RemoteAddUiResult.Failure("source-changed")
        if (reconciliation.credentialAuthority != null) return RemoteAddUiResult.Unresolved
        if (reconciliation.state == RemoteReconciliationState.UNRESOLVED) {
            return if (observeCurrentState(session, reconciliation)) RemoteAddUiResult.CurrentStateObserved
            else RemoteAddUiResult.Unresolved
        }
        val packageInfo = session.packageInfo
        if (!reconciliation.hasWriteAuthority(session)) return RemoteAddUiResult.Failure("source-changed")
        remoteAdmissionFailure(session)?.let { return RemoteAddUiResult.Failure(it) }
        val policy = library.sourceRemotePolicy(summary.identity.sourceId)
        val availability = library.sourceAvailability(summary.identity.sourceId)
        val addPolicy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.ADD]
        val credentialReady = addPolicy != null && remoteAddCredentialReady(packageInfo, addPolicy.origin)
        if (policy == null || availability?.available != true || addPolicy == null ||
            policy.capabilitySetFingerprint.isBlank() || !credentialReady
        ) {
            if (selectedIdentity == summary.identity) selectedBookAddWritesRemote = false
            return RemoteAddUiResult.Failure("remote-add-not-authorized")
        }
        return executeRemoteAdd(
            summary,
            existing,
            packageInfo,
            policy,
            availability,
            addPolicy,
            importedAt,
            continuationTargetId = reconciliation.targetId,
            continuationTargetName = reconciliation.targetName,
            expectedSession = session,
        )
    }

    private suspend fun addBookToWebsiteLocked(
        summary: SourceBookSummary,
        importedAt: Instant,
        continuationTargetId: String? = null,
        continuationTargetName: String? = null,
        expectedSession: CapturedRemoteClient,
        pinLocally: Boolean = false,
        onPinnedLocally: () -> Unit = {},
    ): RemoteAddUiResult {
        val session = expectedSession
        if (session.sourceId != summary.identity.sourceId) return RemoteAddUiResult.Failure("source-changed")
        val reconciliation = library.bookReconciliation(summary.identity.sourceId, summary.identity.remoteBookId, session.durableOwner)
        if (reconciliation?.state in BLOCKING_RECONCILIATION_STATES) {
            return RemoteAddUiResult.Failure("remote-mutation-blocked-unresolved")
        }
        val packageInfo = session.packageInfo
        remoteAdmissionFailure(session)?.let { return RemoteAddUiResult.Failure(it) }
        val book = summary.toLibraryBook(importedAt)
        val policy = library.sourceRemotePolicy(summary.identity.sourceId)
        val availability = library.sourceAvailability(summary.identity.sourceId)
        val addPolicy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.ADD]
        val credentialReady = addPolicy != null && remoteAddCredentialReady(packageInfo, addPolicy.origin)
        if (policy == null || availability?.available != true || addPolicy == null ||
            policy.capabilitySetFingerprint.isBlank() || !credentialReady
        ) {
            if (selectedIdentity == summary.identity) selectedBookAddWritesRemote = false
            return RemoteAddUiResult.Failure("remote-add-not-authorized")
        }
        return executeRemoteAdd(
            summary,
            book,
            packageInfo,
            policy,
            availability,
            addPolicy,
            importedAt,
            continuationTargetId = continuationTargetId,
            continuationTargetName = continuationTargetName,
            expectedSession = session,
            pinLocally = pinLocally,
            onPinnedLocally = onPinnedLocally,
        )
    }

    private suspend fun executeRemoteAdd(
        summary: SourceBookSummary,
        book: LibraryBook,
        packageInfo: VerifiedHxpPackage,
        policy: SourceRemotePolicy,
        availability: SourceAvailability,
        addPolicy: HxpRemoteOperationPolicy,
        importedAt: Instant,
        continuationTargetId: String? = null,
        continuationTargetName: String? = null,
        expectedSession: CapturedRemoteClient,
        pinLocally: Boolean = false,
        onPinnedLocally: () -> Unit = {},
    ): RemoteAddUiResult {
        val session = expectedSession
        if (session.packageInfo.packageSha256 != packageInfo.packageSha256 || session.sourceId != summary.identity.sourceId) {
            return RemoteAddUiResult.Failure("source-changed")
        }
        val client = session.client
        val lease = session.lease
        remoteAdmissionFailure(session)?.let { return RemoteAddUiResult.Failure(it) }
        val reconciliationId = library.beginRemoteAdd(
            RemoteAddRequest(
                book = book,
                targetId = continuationTargetId,
                targetName = continuationTargetName,
                packageDigest = packageInfo.packageSha256,
                packageVersion = packageInfo.manifest.version.original,
                capabilitySetFingerprint = policy.capabilitySetFingerprint,
                registryGeneration = availability.generation,
                startedAt = importedAt,
                durableOwner = session.durableOwner,
                pinLocalBook = false,
            ),
        )
        val token = sessionOwner.directActionTokens.mint(
            DirectActionBinding(
                summary.identity.sourceId,
                summary.identity.remoteBookId,
                reconciliationId,
                lease.packageSha256,
                lease.packageVersion,
                lease.capabilitySetFingerprint,
                lease.sourceGeneration,
                lease.ownerGeneration,
            ),
        ) {
            if (!remoteClientLeaseStillValid(session) ||
                !remoteAddCredentialReady(packageInfo, addPolicy.origin)
            ) return@mint false
            library.transitionRemoteAdd(
                reconciliationId,
                RemoteReconciliationState.PENDING_USER_ACTION,
                RemoteReconciliationState.IN_FLIGHT,
                Instant.now(),
                expectedSourceEnabledRevision = session.sourceEnabledRevision,
                admission = { requireRemoteAdmission(session, favoritesPull = false) },
            )
        }
        return try {
            if (selectedIdentity == summary.identity && remoteClientLeaseStillValid(session)) {
                val currentEntry = library.libraryEntry(summary.identity)
                selectedLibraryEntry = currentEntry
                selectedBookInLibrary = currentEntry?.localMembership == true
                selectedBookReconciliation = RemoteReconciliationState.PENDING_USER_ACTION
                selectedBookReconciliationOperation = "add"
            }
            if (remoteAdmissionFailure(session) != null) {
                return settleFailedRemoteAdd(
                    session,
                    token,
                    reconciliationId,
                    summary.identity,
                    null,
                )
            }
            val result = client.addRemoteLibrary(summary.identity.remoteBookId, token)
            check(result.identity == summary.identity)
            val leaseValidForPin = if (pinLocally) remoteAdmissionFailure(session) == null else false
            val settled = settleFailedRemoteAdd(session, token, reconciliationId, summary.identity, null)
            if (pinLocally && leaseValidForPin && settled == RemoteAddUiResult.Unresolved) {
                withContext(NonCancellable) {
                    library.addToLibrary(book)
                    val updatedEntry = library.libraryEntry(summary.identity)
                    if (selectedIdentity == summary.identity && sameSelectedOwner(session)) {
                        sessionOwner.performWithCurrentClient(session.active, session.client) {
                            if (selectedIdentity == summary.identity) {
                                selectedLibraryEntry = updatedEntry
                                selectedBookInLibrary = updatedEntry?.localMembership == true
                            }
                        }
                    }
                    if (updatedEntry?.localMembership == true) {
                        onPinnedLocally()
                    }
                }
            }
            settled
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                settleFailedRemoteAdd(
                    session,
                    token,
                    reconciliationId,
                    summary.identity,
                    null,
                )
            }
            throw cancelled
        } catch (error: Throwable) {
            settleFailedRemoteAdd(
                session,
                token,
                reconciliationId,
                summary.identity,
                (error as? SourceException)?.diagnostic?.correlationId,
            )
        }
    }

    private suspend fun settleFailedRemoteAdd(
        session: CapturedRemoteClient,
        token: String,
        reconciliationId: String,
        identity: BookIdentity.Remote,
        diagnosticId: String?,
    ): RemoteAddUiResult = withContext(NonCancellable) {
        sessionOwner.directActionTokens.revoke(token)
        val cancelled = library.transitionRemoteAdd(
            reconciliationId,
            RemoteReconciliationState.PENDING_USER_ACTION,
            RemoteReconciliationState.CANCELLED,
            Instant.now(),
        )
        if (cancelled) {
            updateReconciliation(session, identity, RemoteReconciliationState.CANCELLED)
            RemoteAddUiResult.Cancelled
        } else {
            val changed = library.transitionRemoteAdd(
                reconciliationId,
                RemoteReconciliationState.IN_FLIGHT,
                RemoteReconciliationState.UNRESOLVED,
                Instant.now(),
                diagnosticId,
            )
            if (changed) updateReconciliation(session, identity, RemoteReconciliationState.UNRESOLVED)
            RemoteAddUiResult.Unresolved
        }
    }

    private suspend fun remoteMutationBlocked(identity: BookIdentity.Remote, session: CapturedRemoteClient): Boolean {
        val record = library.bookReconciliation(identity.sourceId, identity.remoteBookId, session.durableOwner)
        return record?.state in BLOCKING_RECONCILIATION_STATES
    }

    private suspend fun remoteClientLeaseStillValid(session: CapturedRemoteClient): Boolean = try {
        leaseStillValid(session.sourceId, session.lease) &&
            SourceGatewayFactory.durableOwner(context, session.packageInfo) == session.durableOwner &&
            SourceGatewayFactory.mirrorAlignment(context, session.packageInfo) == session.mirrorAlignment &&
            SourceGatewayFactory.credentialStorageRevision(context, session.packageInfo) == session.credentialRevision &&
            sessionOwner.clientFor(session.active) === session.client
    } catch (_: CredentialStorageException) { false }

    private suspend fun remoteAdmissionFailure(
        session: CapturedRemoteClient,
        favoritesPull: Boolean = false,
    ): String? {
        currentCoroutineContext().ensureActive()
        if (session.routeCurrent?.let { withContext(Dispatchers.Main.immediate) { it() } } == false) return "source-changed"
        if (!remoteClientLeaseStillValid(session)) return "source-changed"
        val policy = library.sourceRemotePolicy(session.sourceId) ?: return "source-changed"
        if (!policy.sourceEnabled) return "source-disabled"
        if (policy.sourceEnabledRevision != session.sourceEnabledRevision) return "source-changed"
        if (favoritesPull) {
            if (!policy.favoritesPullEnabled) return "favorites-pull-disabled"
            if (policy.favoritesPullRevision != session.favoritesPullRevision) return "source-changed"
        }
        return null
    }

    private suspend fun requireRemoteAdmission(session: CapturedRemoteClient, favoritesPull: Boolean) {
        remoteAdmissionFailure(session, favoritesPull)?.let { reason ->
            throw SourceException(SourceErrorCode.EXTENSION_CANCELLED, SourceDiagnostic(reason, "remote-options", reason))
        }
    }

    private suspend fun leaseStillValid(sourceId: String, lease: RemoteExecutionLease): Boolean {
        val availability = library.sourceAvailability(sourceId)
        val policy = library.sourceRemotePolicy(sourceId)
        val active = sessionOwner.active()
        return active != null && active.packageInfo.manifest.sourceId.value == sourceId && lease.matches(
            active.packageInfo.packageSha256,
            active.packageInfo.manifest.version.original,
            availability?.verifiedVersion,
            policy?.capabilitySetFingerprint,
            availability?.generation,
            active.ownerGeneration,
        ) && availability?.available == true
    }
    private fun SourceException.toPullResult(): RemoteLibraryPullResult = when (code) {
        SourceErrorCode.SESSION_REQUIRED -> RemoteLibraryPullResult.LoginRequired
        SourceErrorCode.VERIFICATION_REQUIRED -> RemoteLibraryPullResult.VerificationRequired
        SourceErrorCode.EXTENSION_CANCELLED -> RemoteLibraryPullResult.Cancelled
        else -> RemoteLibraryPullResult.Failure(diagnostic.safeCode)
    }

    private fun SourceException.toTargetReadResult(): RemoteTargetReadResult = when (code) {
        SourceErrorCode.SESSION_REQUIRED -> RemoteTargetReadResult.LoginRequired
        SourceErrorCode.VERIFICATION_REQUIRED -> RemoteTargetReadResult.VerificationRequired
        SourceErrorCode.EXTENSION_CANCELLED -> RemoteTargetReadResult.Cancelled
        else -> RemoteTargetReadResult.Failure(diagnostic.safeCode)
    }

    private fun RemoteLibraryPullResult.toSnapshotRefreshResult(): RemoteLibrarySnapshotRefreshResult = when (this) {
        is RemoteLibraryPullResult.Failure -> RemoteLibrarySnapshotRefreshResult.Failure(safeCode)
        RemoteLibraryPullResult.LoginRequired -> RemoteLibrarySnapshotRefreshResult.LoginRequired
        RemoteLibraryPullResult.VerificationRequired -> RemoteLibrarySnapshotRefreshResult.VerificationRequired
        RemoteLibraryPullResult.Cancelled -> RemoteLibrarySnapshotRefreshResult.Cancelled
        is RemoteLibraryPullResult.Success -> RemoteLibrarySnapshotRefreshResult.Failure("invalid-refresh-state")
    }

    private suspend fun sameSelectedOwner(session: CapturedRemoteClient): Boolean = withContext(Dispatchers.IO) {
        try {
            SourceGatewayFactory.durableOwner(context, session.packageInfo) == session.durableOwner &&
                SourceGatewayFactory.mirrorAlignment(context, session.packageInfo) == session.mirrorAlignment &&
                SourceGatewayFactory.credentialStorageRevision(context, session.packageInfo) == session.credentialRevision
        } catch (_: CredentialStorageException) { false }
    }

    private suspend fun updateReconciliation(session: CapturedRemoteClient, identity: BookIdentity.Remote, state: RemoteReconciliationState) {
        if (selectedIdentity != identity || !sameSelectedOwner(session)) return
        sessionOwner.performWithCurrentClient(session.active, session.client) {
            if (selectedIdentity == identity) selectedBookReconciliation = state
        }
    }

    private fun remoteAddCredentialReady(packageInfo: VerifiedHxpPackage, origin: HttpsOrigin): Boolean = runCatching {
        credentialStore.getSnapshot(SourceCredentialPartition(packageInfo.manifest.sourceId.value, origin)) != null
    }.getOrDefault(false)

    internal suspend fun isLegacyBatchRemoveAuthorized(packageInfo: VerifiedHxpPackage): Boolean = withContext(Dispatchers.IO) {
        val sourceId = packageInfo.manifest.sourceId.value
        if (!SourceGatewayFactory.canUseOwner(context, packageInfo)) return@withContext false
        val removePolicy = packageInfo.manifest.capabilities.remoteLibrary.policies[RemoteOperation.REMOVE]
            ?: return@withContext false
        val policy = library.sourceRemotePolicy(sourceId) ?: return@withContext false
        val availability = library.sourceAvailability(sourceId) ?: return@withContext false
        policy.sourceEnabled &&
            policy.capabilitySetFingerprint.isNotBlank() &&
            availability.available &&
            availability.verifiedVersion == packageInfo.manifest.version.original &&
            remoteAddCredentialReady(packageInfo, removePolicy.origin)
    }

    private fun SourceBookSummary.toLibraryBook(importedAt: Instant) = LibraryBook(
        identity = identity,
        title = title,
        addedAt = importedAt,
        metadataUpdatedAt = importedAt,
        author = author,
        coverUrl = coverUrl,
        coverPurpose = coverPurpose,
        canonicalUrl = canonicalUrl,
    )

    private companion object {
        const val MAX_REMOTE_LIBRARY_AGGREGATE_BYTES = 8L * 1024 * 1024
        const val MAX_REMOTE_LIBRARY_RECORDS = 5_000
        val BLOCKING_RECONCILIATION_STATES = setOf(
            RemoteReconciliationState.PENDING_USER_ACTION,
            RemoteReconciliationState.IN_FLIGHT,
            RemoteReconciliationState.UNRESOLVED,
        )
        val RETRYABLE_RECONCILIATION_STATES = setOf(
            RemoteReconciliationState.UNRESOLVED,
            RemoteReconciliationState.CANCELLED,
        )
    }
}

internal fun defaultRemoteTarget(targets: List<RemoteTarget>): RemoteTarget? =
    targets.firstOrNull { it.kind == "default" || it.displayName.contains("默认") }
        ?: targets.firstOrNull()

internal fun normalizeRemoteTargetMembership(
    books: List<SourceBookSummary>,
    targets: List<RemoteTarget>,
): List<SourceBookSummary> {
    val defaultTargetId = targets.singleOrNull { it.kind == "default" || it.displayName.contains("默认") }?.targetId ?: return books
    return books.map { book ->
        if (book.remoteTargetId == null) book.copy(remoteTargetId = defaultTargetId) else book
    }
}

sealed interface RemoteLibraryPullResult {
    data class Success(val books: List<SourceBookSummary>, val membershipComplete: Boolean = true) : RemoteLibraryPullResult
    data class Failure(val safeCode: String) : RemoteLibraryPullResult
    data object LoginRequired : RemoteLibraryPullResult
    data object VerificationRequired : RemoteLibraryPullResult
    data object Cancelled : RemoteLibraryPullResult
}

internal sealed interface RemoteTargetReadResult {
    data class Success(val sourceId: String, val targets: List<RemoteTarget>) : RemoteTargetReadResult
    data object Unsupported : RemoteTargetReadResult
    data class Failure(val safeCode: String) : RemoteTargetReadResult
    data object LoginRequired : RemoteTargetReadResult
    data object VerificationRequired : RemoteTargetReadResult
    data object Cancelled : RemoteTargetReadResult
}

internal sealed interface RemoteLibrarySnapshotRefreshResult {
    data class Success(val books: List<SourceBookSummary>, val targets: List<RemoteTarget>, val membershipComplete: Boolean = true) : RemoteLibrarySnapshotRefreshResult
    data class Failure(val safeCode: String) : RemoteLibrarySnapshotRefreshResult
    data object LoginRequired : RemoteLibrarySnapshotRefreshResult
    data object VerificationRequired : RemoteLibrarySnapshotRefreshResult
    data object Cancelled : RemoteLibrarySnapshotRefreshResult
}

data class RemoteLibraryCopyResult(val total: Int, val added: Int)

sealed interface RemoteAddUiResult {
    data object LocalOnly : RemoteAddUiResult
    data object Confirmed : RemoteAddUiResult
    data object CurrentStateObserved : RemoteAddUiResult
    data object Unresolved : RemoteAddUiResult
    data object Cancelled : RemoteAddUiResult
    data class Failure(val safeCode: String) : RemoteAddUiResult
}

sealed interface RemoteTargetedAddResult {
    data object PinnedPendingRemoteVerify : RemoteTargetedAddResult
    data object Unresolved : RemoteTargetedAddResult
    data object Cancelled : RemoteTargetedAddResult
    data class Failure(val safeCode: String) : RemoteTargetedAddResult
}

sealed interface RemoteMutationUiResult {
    data object Confirmed : RemoteMutationUiResult
    data object CurrentStateObserved : RemoteMutationUiResult
    data object Unresolved : RemoteMutationUiResult
    data object Cancelled : RemoteMutationUiResult
    data class Failure(val safeCode: String) : RemoteMutationUiResult
}
