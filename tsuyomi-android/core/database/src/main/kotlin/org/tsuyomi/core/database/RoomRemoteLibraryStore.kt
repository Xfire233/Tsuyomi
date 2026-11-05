/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.core.database

import androidx.room.withTransaction
import java.time.Instant
import java.util.UUID
import org.tsuyomi.core.database.room.LibraryDao
import org.tsuyomi.core.database.room.LibraryEntryEntity
import org.tsuyomi.core.database.room.RemoteLibraryReconciliationEntity
import org.tsuyomi.core.database.room.SourceAvailabilityEntity
import org.tsuyomi.core.database.room.SourceRemotePolicyEntity
import org.tsuyomi.core.database.room.RemoteMirrorBindingEntity
import org.tsuyomi.core.database.room.RemoteMirrorItemEntity
import org.tsuyomi.core.database.room.RemoteMirrorTargetEntity
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.SourceAvailability
import org.tsuyomi.shared.librarydomain.SourceRemotePolicy
import org.tsuyomi.shared.librarydomain.RemoteMirrorBinding
import org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot
import org.tsuyomi.shared.librarydomain.RemoteMirrorTargetSnapshot
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.shared.librarydomain.RemoteReconciliationRecord
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState

/** One lease-checked remote library snapshot accepted into local persistence. */
data class RemoteLibraryMergeRequest(
    val sourceId: String,
    val books: List<LibraryBook>,
    val expectedVersion: String,
    val expectedCapabilityFingerprint: String,
    val expectedGeneration: Long,
    val importedAt: Instant,
) {
    init {
        require(books.all { it.identity is BookIdentity.Remote }) { "Remote library merges cannot contain local publications" }
    }
}

/** Durable identity and package lease for one user-authorized remote mutation (add, remove, move). */
data class RemoteMutationRequest(
    val book: LibraryBook,
    val operation: String = "ADD",
    val targetId: String? = null,
    val targetName: String? = null,
    val packageDigest: String,
    val packageVersion: String,
    val capabilitySetFingerprint: String,
    val registryGeneration: Long,
    val startedAt: Instant,
    /** Legacy website ADD also pins locally; native desired-state actions are website-only. */
    val pinLocalBook: Boolean = true,
    val credentialAuthority: String? = null,
    val credentialStorageRevision: String? = null,
    val accountId: String? = null,
    val writeIdentityMode: String? = null,
    val capturedOwnerGeneration: Long? = null,
) {
    init {
        require(book.identity is BookIdentity.Remote) { "Remote mutations cannot contain local publications" }
    }
}

data class RemoteMirrorReplaceRequest(
    val sourceId: String,
    val sourceName: String,
    val books: List<RemoteMirrorBookSnapshot>,
    val targets: List<RemoteMirrorTargetSnapshot>,
    val updatedAt: Instant,
)

typealias RemoteAddRequest = RemoteMutationRequest

internal class RoomRemoteLibraryStore(
    private val database: TsuyomiDatabase,
    private val dao: LibraryDao,
    private val catalog: RoomLibraryCatalogStore,
) {
    suspend fun setSourceAvailability(sourceId: String, version: String?, available: Boolean, generation: Long) {
        dao.upsertSourceAvailability(SourceAvailabilityEntity(sourceId, version, available, generation))
    }

    suspend fun sourceAvailability(sourceId: String): SourceAvailability? = dao.sourceAvailability(sourceId)?.let {
        SourceAvailability(it.sourceId, it.verifiedVersion, it.available, it.generation)
    }

    suspend fun markMissingSourcesUnavailable(installedSourceIds: List<String>): Int =
        dao.markMissingSourcesUnavailable(installedSourceIds)

    suspend fun sourceRemotePolicy(sourceId: String): SourceRemotePolicy? = dao.sourceRemotePolicy(sourceId)?.toPolicy()

    private fun SourceRemotePolicyEntity.toPolicy(): SourceRemotePolicy = SourceRemotePolicy(
        sourceId,
        trustedPublisherFingerprint,
        capabilitySetFingerprint,
        approvedOrigin,
        addWritebackEnabled,
        firstImportPromptDismissed,
        removeWritebackEnabled,
        moveWritebackEnabled,
        sourceEnabled,
        favoritesPullEnabled,
        sourceEnabledRevision,
        favoritesPullRevision,
    )

    suspend fun setSourceEnabled(sourceId: String, enabled: Boolean): SourceRemotePolicy? = database.withTransaction {
        dao.setSourceEnabled(sourceId, enabled)
        sourceRemotePolicy(sourceId)
    }

    suspend fun setFavoritesPullEnabled(sourceId: String, enabled: Boolean): SourceRemotePolicy? = database.withTransaction {
        dao.setFavoritesPullEnabled(sourceId, enabled)
        sourceRemotePolicy(sourceId)
    }


    suspend fun saveRemoteMirrorSnapshot(request: RemoteMirrorReplaceRequest) = database.withTransaction {
        replaceRemoteMirrorSnapshot(request)
    }

    suspend fun saveRemoteMirrorSnapshotIfSourceCurrent(
        request: RemoteMirrorReplaceRequest,
        expectedVersion: String,
        expectedGeneration: Long,
        expectedCapabilityFingerprint: String,
        expectedSourceEnabledRevision: Long? = null,
        expectedFavoritesPullRevision: Long? = null,
    ): Boolean = database.withTransaction {
        val availability = dao.sourceAvailability(request.sourceId) ?: return@withTransaction false
        val policy = dao.sourceRemotePolicy(request.sourceId) ?: return@withTransaction false
        if (!availability.available || availability.verifiedVersion != expectedVersion ||
            availability.generation != expectedGeneration ||
            policy.capabilitySetFingerprint != expectedCapabilityFingerprint
        ) return@withTransaction false
        if (expectedSourceEnabledRevision != null &&
            (!policy.sourceEnabled || policy.sourceEnabledRevision != expectedSourceEnabledRevision)
        ) return@withTransaction false
        if (expectedFavoritesPullRevision != null &&
            (!policy.favoritesPullEnabled || policy.favoritesPullRevision != expectedFavoritesPullRevision)
        ) return@withTransaction false
        replaceRemoteMirrorSnapshot(request)
        true
    }

    private suspend fun replaceRemoteMirrorSnapshot(request: RemoteMirrorReplaceRequest) {
        require(request.sourceId.isNotBlank() && request.sourceName.isNotBlank())
        require(request.books.map { it.book.identity }.distinct().size == request.books.size)
        require(request.books.all { it.book.identity.requireRemoteIdentity().sourceId == request.sourceId })
        require(request.targets.all { it.sourceId == request.sourceId })
        val updatedAt = request.updatedAt.epochSecond
        dao.upsertRemoteMirrorBinding(
            RemoteMirrorBindingEntity(request.sourceId, request.sourceName, frozen = false, updatedAt),
        )
        dao.freezeRemoteMirrorTargets(request.sourceId)
        if (request.targets.isNotEmpty()) {
            dao.upsertRemoteMirrorTargets(
                request.targets.map {
                    RemoteMirrorTargetEntity(
                        sourceId = it.sourceId,
                        targetId = it.targetId,
                        displayName = it.displayName,
                        parentId = it.parentId,
                        kind = it.kind,
                        frozen = false,
                        updatedAtEpochSecond = updatedAt,
                    )
                },
            )
        }
        request.books.forEach { saveRemoteBook(it.book) }
        dao.deleteRemoteMirrorItems(request.sourceId)
        if (request.books.isNotEmpty()) {
            dao.upsertRemoteMirrorItems(
                request.books.map {
                    RemoteMirrorItemEntity(
                        sourceId = request.sourceId,
                        remoteBookId = it.book.identity.requireRemoteIdentity().remoteBookId,
                        targetId = it.targetId,
                        updatedAtEpochSecond = updatedAt,
                    )
                },
            )
        }
    }

    suspend fun ensureRemoteMirrorBinding(sourceId: String, sourceName: String, now: Instant = Instant.now()) {
        val current = dao.remoteMirrorBinding(sourceId)
        dao.upsertRemoteMirrorBinding(
            RemoteMirrorBindingEntity(
                sourceId = sourceId,
                displayName = sourceName,
                frozen = current?.frozen ?: false,
                updatedAtEpochSecond = current?.updatedAtEpochSecond ?: now.epochSecond,
            ),
        )
    }

    suspend fun remoteMirrorBindings(): List<RemoteMirrorBinding> = dao.remoteMirrorBindings().map {
        RemoteMirrorBinding(it.sourceId, it.displayName, it.frozen, it.updatedAtEpochSecond)
    }

    suspend fun remoteMirrorSnapshot(sourceId: String, authority: ProtectedSourceAuthority? = null): RemoteMirrorSnapshot? = database.withTransaction {
        val owner = dao.protectedObservation(sourceId, "favorites")
        if (authority != null) {
            if (authority.sourceId != sourceId || owner == null || !owner.ownedBy(authority)) return@withTransaction null
        } else if (owner != null) return@withTransaction null
        val binding = dao.remoteMirrorBinding(sourceId) ?: return@withTransaction null
        RemoteMirrorSnapshot(
            binding = RemoteMirrorBinding(binding.sourceId, binding.displayName, binding.frozen, binding.updatedAtEpochSecond),
            targets = dao.remoteMirrorTargets(sourceId).map {
                RemoteMirrorTargetSnapshot(
                    sourceId = it.sourceId,
                    targetId = it.targetId,
                    displayName = it.displayName,
                    parentId = it.parentId,
                    kind = it.kind,
                    frozen = it.frozen,
                    updatedAtEpochSecond = it.updatedAtEpochSecond,
                )
            },
            books = dao.remoteMirrorBooks(sourceId).map { RemoteMirrorBookSnapshot(it.book.toDomain(), it.targetId) },
        )
    }

    suspend fun updateRemoteMirrorBookTarget(identity: BookIdentity.Remote, targetId: String?, now: Instant): Boolean =
        dao.updateRemoteMirrorBookTarget(identity.sourceId, identity.remoteBookId, targetId, now.epochSecond) == 1

    suspend fun upsertRemoteMirrorBook(book: LibraryBook, targetId: String?, now: Instant) = database.withTransaction {
        val identity = book.identity.requireRemoteIdentity()
        saveRemoteBook(book)
        dao.upsertRemoteMirrorItems(
            listOf(
                RemoteMirrorItemEntity(
                    sourceId = identity.sourceId,
                    remoteBookId = identity.remoteBookId,
                    targetId = targetId,
                    updatedAtEpochSecond = now.epochSecond,
                ),
            ),
        )
    }

    suspend fun removeRemoteMirrorBook(identity: BookIdentity.Remote): Boolean =
        dao.deleteRemoteMirrorBook(identity.sourceId, identity.remoteBookId) == 1

    suspend fun remoteMirrorTargetCount(sourceId: String, targetId: String): Int =
        dao.remoteMirrorTargetCount(sourceId, targetId)
    suspend fun merge(request: RemoteLibraryMergeRequest): Int = database.withTransaction {
        require(request.sourceId.isNotBlank()) { "Remote library source is required" }
        require(request.books.map { it.identity }.distinct().size == request.books.size) {
            "Duplicate remote library identity"
        }
        require(request.books.all { it.identity.requireRemoteIdentity().sourceId == request.sourceId }) { "Remote library source mismatch" }
        suspend fun leaseValid(): Boolean {
            val availability = dao.sourceAvailability(request.sourceId) ?: return false
            val policy = dao.sourceRemotePolicy(request.sourceId) ?: return false
            return availability.available && availability.verifiedVersion == request.expectedVersion &&
                availability.generation == request.expectedGeneration &&
                policy.capabilitySetFingerprint == request.expectedCapabilityFingerprint
        }
        check(leaseValid()) { "Source changed before remote merge" }
        var added = 0
        request.books.forEach { book ->
            saveRemoteBook(book)
            if (insertOrPinLibraryEntry(book, request.importedAt)) {
                added++
            }
        }
        check(leaseValid()) { "Source changed during remote merge" }
        added
    }

    suspend fun dismissFirstRemoteImportPrompt(sourceId: String, capabilityFingerprint: String): Boolean =
        dao.dismissFirstImportPrompt(sourceId, capabilityFingerprint) == 1

    suspend fun setAddWritebackEnabled(sourceId: String, capabilityFingerprint: String, enabled: Boolean): Boolean =
        dao.setAddWritebackEnabled(sourceId, capabilityFingerprint, enabled) == 1

    suspend fun setRemoveWritebackEnabled(sourceId: String, capabilityFingerprint: String, enabled: Boolean): Boolean =
        dao.setRemoveWritebackEnabled(sourceId, capabilityFingerprint, enabled) == 1

    suspend fun setMoveWritebackEnabled(sourceId: String, capabilityFingerprint: String, enabled: Boolean): Boolean =
        dao.setMoveWritebackEnabled(sourceId, capabilityFingerprint, enabled) == 1

    suspend fun saveSourceRemotePolicy(policy: SourceRemotePolicy) = database.withTransaction {
        val current = dao.sourceRemotePolicy(policy.sourceId)
        dao.upsertSourceRemotePolicy(
            SourceRemotePolicyEntity(
                policy.sourceId,
                policy.trustedPublisherFingerprint,
                policy.capabilitySetFingerprint,
                policy.approvedOrigin,
                policy.addWritebackEnabled,
                policy.firstImportPromptDismissed,
                policy.removeWritebackEnabled,
                policy.moveWritebackEnabled,
                sourceEnabled = current?.sourceEnabled ?: policy.sourceEnabled,
                favoritesPullEnabled = current?.favoritesPullEnabled ?: policy.favoritesPullEnabled,
                sourceEnabledRevision = current?.sourceEnabledRevision ?: policy.sourceEnabledRevision,
                favoritesPullRevision = current?.favoritesPullRevision ?: policy.favoritesPullRevision,
            ),
        )
    }

    suspend fun synchronizeSourceRemotePolicy(
        sourceId: String,
        trustedPublisherFingerprint: String,
        capabilitySetFingerprint: String,
        approvedOrigin: String,
        preserveWriteback: Boolean,
    ): SourceRemotePolicy = database.withTransaction {
        val current = dao.sourceRemotePolicy(sourceId)
        val retained = current?.takeIf {
            preserveWriteback && it.trustedPublisherFingerprint == trustedPublisherFingerprint &&
                it.capabilitySetFingerprint == capabilitySetFingerprint
        }
        val synchronized = SourceRemotePolicyEntity(
            sourceId = sourceId,
            trustedPublisherFingerprint = trustedPublisherFingerprint,
            capabilitySetFingerprint = capabilitySetFingerprint,
            approvedOrigin = approvedOrigin,
            addWritebackEnabled = retained?.addWritebackEnabled == true,
            firstImportPromptDismissed = retained?.firstImportPromptDismissed == true,
            removeWritebackEnabled = retained?.removeWritebackEnabled == true,
            moveWritebackEnabled = retained?.moveWritebackEnabled == true,
            sourceEnabled = current?.sourceEnabled ?: true,
            favoritesPullEnabled = current?.favoritesPullEnabled ?: true,
            sourceEnabledRevision = current?.sourceEnabledRevision ?: 0L,
            favoritesPullRevision = current?.favoritesPullRevision ?: 0L,
        )
        dao.upsertSourceRemotePolicy(synchronized)
        synchronized.toPolicy()
    }

    suspend fun beginRemoteMutation(
        request: RemoteMutationRequest,
        retryingUnresolvedId: String? = null,
    ): String = database.withTransaction {
        val book = request.book
        val identity = book.identity.requireRemoteIdentity()
        val isAdd = request.operation.equals("ADD", ignoreCase = true)
        if (request.credentialAuthority != null || isAdd) saveRemoteBook(book)
        if (isAdd && request.pinLocalBook) insertOrPinLibraryEntry(book, request.startedAt)
        val active = dao.activeReconciliation(identity.sourceId, identity.remoteBookId)
        if (retryingUnresolvedId == null) {
            check(active == null) { "Remote operation already active or unresolved for this book" }
        } else {
            check(
                active?.id == retryingUnresolvedId &&
                    active.state == RemoteReconciliationState.UNRESOLVED.name &&
                    active.operation.equals(request.operation, ignoreCase = true),
            ) { "Remote retry does not match the current unresolved operation" }
        }
        val id = UUID.randomUUID().toString()
        dao.insertReconciliation(
            RemoteLibraryReconciliationEntity(
                id = id,
                sourceId = identity.sourceId,
                remoteBookId = identity.remoteBookId,
                packageDigest = request.packageDigest,
                packageVersion = request.packageVersion,
                capabilitySetFingerprint = request.capabilitySetFingerprint,
                registryGeneration = request.registryGeneration,
                state = RemoteReconciliationState.PENDING_USER_ACTION.name,
                createdAtEpochSecond = request.startedAt.epochSecond,
                updatedAtEpochSecond = request.startedAt.epochSecond,
                diagnosticId = null,
                operation = request.operation,
                targetId = request.targetId,
                targetName = request.targetName,
                credentialAuthority = request.credentialAuthority,
                credentialStorageRevision = request.credentialStorageRevision,
                accountId = request.accountId,
                writeIdentityMode = request.writeIdentityMode,
                capturedOwnerGeneration = request.capturedOwnerGeneration,
            ),
        )
        id
    }

    suspend fun beginRemoteAdd(request: RemoteAddRequest, retryingUnresolvedAddId: String? = null): String =
        beginRemoteMutation(request, retryingUnresolvedAddId)

    suspend fun transitionRemoteMutation(
        id: String,
        expected: RemoteReconciliationState,
        next: RemoteReconciliationState,
        now: Instant,
        diagnosticId: String? = null,
        expectedSourceEnabledRevision: Long? = null,
    ): Boolean = database.withTransaction {
        if (expected == RemoteReconciliationState.UNRESOLVED && next == RemoteReconciliationState.CANCELLED) {
            check(dao.reconciliation(id)?.operation?.uppercase() != "ADD") {
                "Accepted remote ADD cannot be cancelled"
            }
        }
        require(next in expected.allowedNextStates()) { "Invalid reconciliation transition: $expected -> $next" }
        if (expectedSourceEnabledRevision != null) {
            val row = dao.reconciliation(id) ?: return@withTransaction false
            val policy = dao.sourceRemotePolicy(row.sourceId) ?: return@withTransaction false
            if (!policy.sourceEnabled || policy.sourceEnabledRevision != expectedSourceEnabledRevision) return@withTransaction false
            val writeAllowed = when (row.operation.uppercase()) {
                "ADD" -> policy.addWritebackEnabled
                "REMOVE" -> policy.removeWritebackEnabled
                "MOVE" -> policy.moveWritebackEnabled
                else -> false
            }
            if (!writeAllowed) return@withTransaction false
        }
        dao.transitionReconciliation(id, expected.name, next.name, now.epochSecond, diagnosticId) == 1
    }

    suspend fun transitionRemoteAdd(
        id: String,
        expected: RemoteReconciliationState,
        next: RemoteReconciliationState,
        now: Instant,
        diagnosticId: String? = null,
        expectedSourceEnabledRevision: Long? = null,
    ): Boolean = transitionRemoteMutation(id, expected, next, now, diagnosticId, expectedSourceEnabledRevision)

    suspend fun confirmRemoteMutation(
        id: String,
        identity: BookIdentity.Remote,
        operation: String,
        resolvesPriorUnresolved: Boolean,
        now: Instant,
    ): Boolean = database.withTransaction {
        if (dao.transitionReconciliation(
                id,
                RemoteReconciliationState.IN_FLIGHT.name,
                RemoteReconciliationState.CONFIRMED.name,
                now.epochSecond,
                null,
            ) != 1
        ) return@withTransaction false
        if (resolvesPriorUnresolved) {
            check(
                dao.confirmUnresolvedMutations(
                    identity.sourceId,
                    identity.remoteBookId,
                    operation,
                    now.epochSecond,
                ) > 0,
            ) { "Remote retry lost its unresolved predecessor" }
        }
        true
    }

    suspend fun cancelUnresolvedMutations(
        identity: BookIdentity.Remote,
        operation: String,
        now: Instant,
    ): Boolean = database.withTransaction {
        require(!operation.equals("ADD", ignoreCase = true)) { "Accepted remote ADD cannot be cancelled" }
        dao.cancelUnresolvedMutations(
            identity.sourceId,
            identity.remoteBookId,
            operation,
            now.epochSecond,
        ) > 0
    }

    suspend fun confirmRemoteAdd(
        id: String,
        identity: BookIdentity.Remote,
        resolvesPriorUnresolved: Boolean,
        now: Instant,
    ): Boolean = confirmRemoteMutation(id, identity, "ADD", resolvesPriorUnresolved, now)

    suspend fun unresolvedReconciliations(): List<RemoteReconciliationRecord> =
        dao.unresolvedReconciliations().map { it.toDomain() }

    suspend fun unresolvedReconciliationsForSource(sourceId: String): List<RemoteReconciliationRecord> =
        dao.unresolvedReconciliationsForSource(sourceId).map { it.toDomain() }

    suspend fun bookReconciliation(sourceId: String, remoteBookId: String): RemoteReconciliationRecord? =
        (dao.activeReconciliation(sourceId, remoteBookId) ?: dao.latestReconciliation(sourceId, remoteBookId))?.toDomain()
    private suspend fun saveRemoteBook(incoming: LibraryBook) {
        val identity = incoming.identity.requireRemoteIdentity()
        val existing = catalog.book(identity)
        val merged = existing?.let { current ->
            incoming.copy(
                author = incoming.author ?: current.author,
                authors = current.authors + incoming.authors,
                coverUrl = incoming.coverUrl ?: current.coverUrl,
                canonicalUrl = incoming.canonicalUrl ?: current.canonicalUrl,
                status = current.status,
                remoteTags = current.remoteTags,
            )
        } ?: incoming
        catalog.saveBook(merged)
    }

    private suspend fun insertOrPinLibraryEntry(book: LibraryBook, addedAt: Instant): Boolean {
        val identity = book.identity.requireRemoteIdentity()
        return dao.insertLibraryEntry(
            LibraryEntryEntity(
                identityKey = identity.storageKey,
                sourceId = identity.sourceId,
                remoteBookId = identity.remoteBookId,
                addedAtEpochSecond = addedAt.epochSecond,
                addedAtNano = addedAt.nano,
                rating = null,
            ),
        ) != -1L || dao.pinLibraryEntryByIdentityKey(identity.storageKey) != 0
    }

}

private fun RemoteReconciliationState.allowedNextStates(): Set<RemoteReconciliationState> = when (this) {
    RemoteReconciliationState.PENDING_USER_ACTION ->
        setOf(RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.CANCELLED)
    RemoteReconciliationState.IN_FLIGHT ->
        setOf(RemoteReconciliationState.CONFIRMED, RemoteReconciliationState.UNRESOLVED)
    RemoteReconciliationState.UNRESOLVED ->
        setOf(RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.CONFIRMED, RemoteReconciliationState.CANCELLED)
    RemoteReconciliationState.CONFIRMED,
    RemoteReconciliationState.CANCELLED,
    -> emptySet()
}

internal fun RemoteLibraryReconciliationEntity.toDomain(): RemoteReconciliationRecord = RemoteReconciliationRecord(
    id = id,
    sourceId = sourceId,
    remoteBookId = remoteBookId,
    state = runCatching { RemoteReconciliationState.valueOf(state) }.getOrDefault(RemoteReconciliationState.UNRESOLVED),
    operation = operation,
    targetId = targetId,
    targetName = targetName,
    diagnosticId = diagnosticId,
    updatedAtEpochSecond = updatedAtEpochSecond,
    packageDigest = packageDigest,
    capabilitySetFingerprint = capabilitySetFingerprint,
    credentialAuthority = credentialAuthority,
    credentialStorageRevision = credentialStorageRevision,
    accountId = accountId,
    writeIdentityMode = writeIdentityMode,
    capturedOwnerGeneration = capturedOwnerGeneration,
)

private fun BookIdentity.requireRemoteIdentity(): BookIdentity.Remote =
    this as? BookIdentity.Remote ?: throw IllegalArgumentException("Remote operations require a remote book")
