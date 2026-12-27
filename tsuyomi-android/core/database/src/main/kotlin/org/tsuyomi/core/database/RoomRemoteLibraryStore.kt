/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.core.database

import androidx.room.withTransaction
import androidx.sqlite.db.SimpleSQLiteQuery
import org.json.JSONObject
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.tsuyomi.core.database.room.LibraryDao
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
    /** Optional accompanying local pin, applied only after website ADD confirmation succeeds. */
    val pinLocalBook: Boolean = false,
    val credentialAuthority: String? = null,
    val credentialStorageRevision: String? = null,
    val accountId: String? = null,
    val writeIdentityMode: String? = null,
    val capturedOwnerGeneration: Long? = null,
    val durableOwner: String,
) {
    init {
        require(book.identity is BookIdentity.Remote) { "Remote mutations cannot contain local publications" }
        require(isQueryableMirrorOwner(durableOwner))
    }
}

data class RemoteMirrorReplaceRequest(
    val sourceId: String,
    val sourceName: String,
    val books: List<RemoteMirrorBookSnapshot>,
    val targets: List<RemoteMirrorTargetSnapshot>,
    val updatedAt: Instant,
    val durableOwner: String,
    val membershipComplete: Boolean = true,
)

typealias RemoteAddRequest = RemoteMutationRequest

data class ReadableMirrorOwner(val durableOwner: String, val mirrorAlignment: String? = null)

class RemoteMirrorNeedsAlignmentException : IllegalStateException("Complete synchronization is required to realign the retained mirror")

internal class RoomRemoteLibraryStore(
    private val database: TsuyomiDatabase,
    private val dao: LibraryDao,
    private val catalog: RoomLibraryCatalogStore,
) {
    suspend fun setSourceAvailability(sourceId: String, version: String?, available: Boolean, generation: Long) {
        database.withTransaction {
            dao.upsertSourceAvailability(SourceAvailabilityEntity(sourceId, version, available, generation))
        }
    }

    suspend fun sourceAvailability(sourceId: String): SourceAvailability? = dao.sourceAvailability(sourceId)?.let {
        SourceAvailability(it.sourceId, it.verifiedVersion, it.available, it.generation)
    }

    suspend fun markMissingSourcesUnavailable(installedSourceIds: List<String>): Int = database.withTransaction {
        dao.markMissingSourcesUnavailable(installedSourceIds)
    }

    suspend fun sourceRemotePolicy(sourceId: String): SourceRemotePolicy? = dao.sourceRemotePolicy(sourceId)?.toPolicy()

    private fun SourceRemotePolicyEntity.toPolicy(): SourceRemotePolicy = SourceRemotePolicy(
        sourceId,
        trustedPublisherFingerprint,
        capabilitySetFingerprint,
        approvedOrigin,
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


    suspend fun saveRemoteMirrorSnapshot(request: RemoteMirrorReplaceRequest, mirrorAlignment: String?) = database.withTransaction {
        check(saveLegacyMirrorSnapshot(request, mirrorAlignment))
    }

    suspend fun saveRemoteMirrorSnapshotIfSourceCurrent(
        request: RemoteMirrorReplaceRequest,
        expectedVersion: String,
        expectedGeneration: Long,
        expectedCapabilityFingerprint: String,
        expectedSourceEnabledRevision: Long? = null,
        expectedFavoritesPullRevision: Long? = null,
        mirrorAlignment: String? = null,
        admission: suspend () -> Unit,
    ): Boolean = database.withTransaction {
        admission()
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
        val saved = saveLegacyMirrorSnapshot(request, mirrorAlignment)
        admission()
        saved
    }

    private suspend fun saveLegacyMirrorSnapshot(request: RemoteMirrorReplaceRequest, mirrorAlignment: String?): Boolean {
        val (sourceId, owner) = request.sourceId to request.durableOwner
        // Weak reads do not replace an exact native projection. A verified complete traversal
        // may switch producer modes without attributing old credentials to the new snapshot.
        if (dao.protectedObservation(sourceId, owner, "favorites") != null) {
            if (!request.membershipComplete) return false
            dao.deleteProtectedObservation(sourceId, owner, "favorites")
            dao.deleteProtectedObservation(sourceId, owner, "favorites-display")
        }
        if (!canPublishMirror(request, mirrorAlignment)) return false
        writeMirrorSnapshot(request, mirrorAlignment)
        dao.upsertProtectedObservation(ProtectedSourceObservationEntity(
            sourceId, owner, "favorites-actor", "", "", "", "", 0, null,
            mirrorCompleteness(owner, request.membershipComplete), request.updatedAt.toEpochMilli(),
        ))
        return true
    }

    /** A positive read can start a new scope, but cannot make a stale snapshot current. */
    suspend fun canPublishMirror(request: RemoteMirrorReplaceRequest, mirrorAlignment: String?): Boolean {
        require(isQueryableMirrorOwner(request.durableOwner))
        val current = dao.remoteMirrorBinding(request.sourceId, request.durableOwner)
        return request.membershipComplete ||
            dao.protectedObservation(request.sourceId, request.durableOwner, "mirror-conflict") == null &&
            (current == null || !current.frozen && current.mirrorAlignment == mirrorAlignment)
    }

    /** Caller holds the transaction and has checked the publication's alignment and authority. */
    suspend fun writeMirrorSnapshot(request: RemoteMirrorReplaceRequest, mirrorAlignment: String?) {
        val (sourceId, owner) = request.sourceId to request.durableOwner
        require(sourceId.isNotBlank() && request.sourceName.isNotBlank() && isQueryableMirrorOwner(owner))
        require(request.books.map { it.book.identity }.distinct().size == request.books.size)
        require(request.books.all { it.book.identity.requireRemoteIdentity().sourceId == sourceId })
        require(request.targets.all { it.sourceId == sourceId })
        require(request.targets.map { it.targetId }.distinct().size == request.targets.size)
        val previous = dao.remoteMirrorItems(sourceId, owner).associateBy { it.remoteBookId }
        val updatedAt = request.updatedAt.epochSecond
        dao.upsertRemoteMirrorBinding(RemoteMirrorBindingEntity(
            sourceId = sourceId, durableOwner = owner, displayName = request.sourceName, frozen = false,
            updatedAtEpochSecond = updatedAt, mirrorAlignment = mirrorAlignment,
        ))
        if (request.membershipComplete) {
            dao.freezeRemoteMirrorTargets(sourceId, owner)
            dao.deleteRemoteMirrorItems(sourceId, owner)
            dao.deleteProtectedObservationPrefix(sourceId, owner, "favorite-target:$owner:")
            dao.deleteProtectedObservation(sourceId, owner, "mirror-conflict")
        }
        if (request.targets.isNotEmpty()) {
            dao.upsertRemoteMirrorTargets(request.targets.map {
                RemoteMirrorTargetEntity(sourceId, owner, it.targetId, it.displayName, it.parentId, it.kind,
                    frozen = false, updatedAtEpochSecond = updatedAt)
            })
        }
        val items = request.books.map {
            saveRemoteBook(it.book)
            val id = it.book.identity.requireRemoteIdentity().remoteBookId
            val prior = previous[id]
            RemoteMirrorItemEntity(
                sourceId = sourceId, durableOwner = owner, remoteBookId = id,
                targetId = if (request.membershipComplete) it.targetId else it.targetId ?: prior?.targetId,
                updatedAtEpochSecond = updatedAt,
                firstObservedAtEpochSecond = if (prior == null) updatedAt else prior.firstObservedAtEpochSecond,
            )
        }
        if (items.isNotEmpty()) dao.upsertRemoteMirrorItems(items)
    }

    suspend fun alignedBinding(sourceId: String, owner: String, mirrorAlignment: String?): RemoteMirrorBindingEntity? =
        dao.remoteMirrorBinding(sourceId, owner).takeIf { it != null && !it.frozen && it.mirrorAlignment == mirrorAlignment }

    suspend fun ensureRemoteMirrorBinding(sourceId: String, sourceName: String, durableOwner: String, now: Instant) =
        database.withTransaction {
            require(sourceId.isNotBlank() && sourceName.isNotBlank() && isQueryableMirrorOwner(durableOwner))
            val binding = dao.remoteMirrorBinding(sourceId, durableOwner)
            dao.upsertRemoteMirrorBinding(binding?.copy(displayName = sourceName) ?: RemoteMirrorBindingEntity(
                sourceId = sourceId, durableOwner = durableOwner, displayName = sourceName, frozen = false,
                updatedAtEpochSecond = now.epochSecond, mirrorAlignment = null,
            ))
        }

    suspend fun remoteMirrorBindings(owners: Map<String, ReadableMirrorOwner>): List<RemoteMirrorBinding> =
        database.withTransaction {
            val requested = owners.asSequence().filter { isQueryableMirrorOwner(it.value.durableOwner) }
            val context = currentCoroutineContext()
            val db = database.openHelper.writableDatabase
            val bindings = ArrayList<RemoteMirrorBinding>()
            for (batch in requested.chunked(LIBRARY_BIND_LIMIT / 3)) {
                context.ensureActive()
                val args = ArrayList<Any?>(batch.size * 3)
                val values = batch.joinToString { (sourceId, owner) ->
                    args += sourceId
                    args += owner.durableOwner
                    args += owner.mirrorAlignment
                    "(?, ?, ?)"
                }
                val query = SimpleSQLiteQuery("""
                    WITH requested(source_id, durable_owner, alignment) AS (VALUES $values)
                    SELECT b.source_id, b.display_name, b.frozen, b.updated_at_epoch_second
                    FROM requested r CROSS JOIN remote_mirror_bindings b
                      ON b.source_id = r.source_id AND b.durable_owner = r.durable_owner
                    WHERE b.frozen = 0 AND b.mirror_alignment IS r.alignment
                """.trimIndent(), args.toTypedArray())
                db.query(query).use { cursor ->
                    while (cursor.moveToNext()) {
                        context.ensureActive()
                        bindings += RemoteMirrorBinding(cursor.getString(0), cursor.getString(1), cursor.getInt(2) != 0, cursor.getLong(3))
                    }
                }
            }
            bindings.sortBy { it.sourceId }
            bindings
        }

    suspend fun mirrorSnapshotUpdatedAt(sourceId: String, durableOwner: String): Instant? =
        if (!isQueryableMirrorOwner(durableOwner)) null
        else dao.remoteMirrorBinding(sourceId, durableOwner)
            ?.takeUnless { it.frozen }
            ?.updatedAtEpochSecond
            ?.let(Instant::ofEpochSecond)

    suspend fun remoteMirrorSnapshot(
        sourceId: String,
        expectedDurableOwner: String,
        mirrorAlignment: String? = null,
        authority: ProtectedSourceAuthority? = null,
    ): RemoteMirrorSnapshot? = database.withTransaction {
        val favorites = dao.protectedObservation(sourceId, expectedDurableOwner, "favorites")
        if (authority != null) {
            if (favorites?.ownedBy(authority) != true) return@withTransaction null
        } else if (favorites != null) return@withTransaction null
        val binding = alignedBinding(sourceId, expectedDurableOwner, mirrorAlignment)
        binding ?: return@withTransaction null
        RemoteMirrorSnapshot(
            binding = binding.toDomain(),
            targets = if (authority != null) emptyList() else dao.remoteMirrorTargets(sourceId, expectedDurableOwner)
                .filterNot { it.frozen }.map {
                    RemoteMirrorTargetSnapshot(it.sourceId, it.targetId, it.displayName, it.parentId, it.kind,
                        it.frozen, it.updatedAtEpochSecond)
                },
            books = dao.remoteMirrorBooks(sourceId, expectedDurableOwner).map {
                RemoteMirrorBookSnapshot(it.book.toDomain(), it.targetId, it.firstObservedAtEpochSecond)
            },
            membershipComplete = hasCompleteMirrorEvidence(sourceId, expectedDurableOwner, favorites),
        )
    }

    suspend fun hasCompleteMirrorEvidence(sourceId: String, owner: String, favorites: ProtectedSourceObservationEntity?): Boolean {
        val actor = dao.protectedObservation(sourceId, owner, "favorites-actor") ?: return false
        if (favorites != null && actor.copy(kind = favorites.kind, normalizedJson = favorites.normalizedJson) != favorites) return false
        return runCatching {
            val evidence = JSONObject(actor.normalizedJson)
            evidence.optString("durableOwner") == owner && evidence.opt("membershipComplete") == true
        }.getOrDefault(false)
    }

    private fun RemoteMirrorBindingEntity.toDomain() =
        RemoteMirrorBinding(sourceId, displayName, frozen, updatedAtEpochSecond)

    suspend fun updateRemoteMirrorBookTarget(identity: BookIdentity.Remote, targetId: String?, durableOwner: String, now: Instant): Boolean =
        database.withTransaction {
            dao.updateRemoteMirrorBookTarget(identity.sourceId, durableOwner, identity.remoteBookId, targetId, now.epochSecond) == 1
        }

    suspend fun upsertRemoteMirrorBook(book: LibraryBook, targetId: String?, durableOwner: String, now: Instant) = database.withTransaction {
        val identity = book.identity.requireRemoteIdentity()
        require(isQueryableMirrorOwner(durableOwner))
        checkNotNull(dao.remoteMirrorBinding(identity.sourceId, durableOwner))
        saveRemoteBook(book)
        upsertMirrorMember(identity, durableOwner, targetId, now)
    }

    private suspend fun upsertMirrorMember(identity: BookIdentity.Remote, owner: String, targetId: String?, now: Instant) {
        val prior = dao.remoteMirrorItem(identity.sourceId, owner, identity.remoteBookId)
        dao.upsertRemoteMirrorItems(listOf(RemoteMirrorItemEntity(
            sourceId = identity.sourceId, durableOwner = owner, remoteBookId = identity.remoteBookId,
            targetId = targetId, updatedAtEpochSecond = now.epochSecond,
            firstObservedAtEpochSecond = if (prior == null) now.epochSecond else prior.firstObservedAtEpochSecond,
        )))
    }

    suspend fun removeRemoteMirrorBook(identity: BookIdentity.Remote, durableOwner: String): Boolean =
        database.withTransaction {
            dao.deleteRemoteMirrorBook(identity.sourceId, durableOwner, identity.remoteBookId) == 1
        }

    suspend fun saveSourceRemotePolicy(policy: SourceRemotePolicy) = database.withTransaction {
        val current = dao.sourceRemotePolicy(policy.sourceId)
        dao.upsertSourceRemotePolicy(
            SourceRemotePolicyEntity(
                policy.sourceId,
                policy.trustedPublisherFingerprint,
                policy.capabilitySetFingerprint,
                policy.approvedOrigin,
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
    ): SourceRemotePolicy = database.withTransaction {
        val current = dao.sourceRemotePolicy(sourceId)
        val synchronized = SourceRemotePolicyEntity(
            sourceId = sourceId,
            trustedPublisherFingerprint = trustedPublisherFingerprint,
            capabilitySetFingerprint = capabilitySetFingerprint,
            approvedOrigin = approvedOrigin,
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
        // A legacy intent carries only a summary; it must not replace a retained detail or its clock.
        if (request.credentialAuthority != null) saveRemoteBook(book)
        else if (isAdd && dao.bookByIdentityKey(identity.storageKey) == null) catalog.saveBook(book)
        val active = dao.activeReconciliation(identity.sourceId, identity.remoteBookId, request.durableOwner)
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
                durableOwner = request.durableOwner,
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
        admission: suspend () -> Unit = {},
    ): Boolean = database.withTransaction {
        admission()
        val row = dao.reconciliation(id) ?: return@withTransaction false
        val owner = row.durableOwner?.takeIf(::isQueryableMirrorOwner) ?: return@withTransaction false
        require(next in expected.allowedNextStates()) { "Invalid reconciliation transition: $expected -> $next" }
        if (expectedSourceEnabledRevision != null) {
            val policy = dao.sourceRemotePolicy(row.sourceId) ?: return@withTransaction false
            if (!policy.sourceEnabled || policy.sourceEnabledRevision != expectedSourceEnabledRevision) return@withTransaction false
        }
        val changed = dao.transitionReconciliation(id, expected.name, next.name, now.epochSecond, diagnosticId, owner, row.revision) == 1
        admission()
        changed
    }

    suspend fun transitionRemoteAdd(
        id: String,
        expected: RemoteReconciliationState,
        next: RemoteReconciliationState,
        now: Instant,
        diagnosticId: String? = null,
        expectedSourceEnabledRevision: Long? = null,
        admission: suspend () -> Unit = {},
    ): Boolean = transitionRemoteMutation(id, expected, next, now, diagnosticId, expectedSourceEnabledRevision, admission)

    suspend fun confirmNativeFavoriteMutation(
        id: String,
        identity: BookIdentity.Remote,
        operation: String,
        accepted: Boolean,
        now: Instant,
        displayAuthority: ProtectedSourceAuthority,
        mirrorAlignment: String?,
        admission: suspend () -> Unit,
    ): Boolean = database.withTransaction {
        admission()
        val row = dao.reconciliation(id) ?: return@withTransaction false
        val owner = displayAuthority.durableOwner
        val sourceId = identity.sourceId
        val bookId = identity.remoteBookId
        if (!row.hasNativeFavoriteWriteProof() || row.sourceId != sourceId || row.remoteBookId != bookId ||
            row.durableOwner != owner || !row.operation.equals(operation, true) || displayAuthority.sourceId != sourceId ||
            row.packageDigest != displayAuthority.packageSha256 || row.capabilitySetFingerprint != displayAuthority.effectiveGrantFingerprint ||
            row.credentialStorageRevision != displayAuthority.credentialRevision || row.capturedOwnerGeneration != displayAuthority.ownerGeneration ||
            row.accountId != displayAuthority.accountId || displayAuthority.mirrorAlignment != mirrorAlignment ||
            (row.writeIdentityMode == "stable-site-account" && row.credentialAuthority != displayAuthority.credentialAuthorityHmac)
        ) return@withTransaction false
        val expected = if (accepted) RemoteReconciliationState.IN_FLIGHT else RemoteReconciliationState.PENDING_USER_ACTION
        if (dao.transitionReconciliation(id, expected.name, RemoteReconciliationState.CONFIRMED.name,
                now.epochSecond, null, owner, row.revision) != 1
        ) return@withTransaction false
        val kind = "favorite-target:$owner:$bookId"
        val pointer = if (mirrorAlignment == null) displayAuthority.observation(kind, id, now.toEpochMilli())
            else ProtectedSourceObservationEntity(sourceId, owner, kind, "", "", "", mirrorAlignment, 0, null, id, now.toEpochMilli())
        dao.upsertProtectedObservation(pointer)
        // An exact result is not a complete snapshot and may not align a stale binding.
        if (alignedBinding(sourceId, owner, mirrorAlignment) != null) {
            if (operation.equals("REMOVE", true)) {
                dao.deleteRemoteMirrorBook(sourceId, owner, bookId)
            } else if (catalog.book(identity) != null) {
                val prior = dao.remoteMirrorItem(identity.sourceId, owner, identity.remoteBookId)
                dao.upsertRemoteMirrorItems(listOf(RemoteMirrorItemEntity(
                    sourceId = identity.sourceId, durableOwner = owner, remoteBookId = identity.remoteBookId,
                    targetId = null, updatedAtEpochSecond = now.epochSecond,
                    firstObservedAtEpochSecond = if (prior == null) now.epochSecond else prior.firstObservedAtEpochSecond,
                )))
            }
        }
        admission()
        true
    }

    suspend fun unresolvedReconciliationsForSource(sourceId: String, owner: String): List<RemoteReconciliationRecord> =
        if (!isQueryableMirrorOwner(owner)) emptyList() else dao.unresolvedReconciliationsForSource(sourceId, owner).map { it.toDomain() }

    suspend fun bookReconciliation(sourceId: String, remoteBookId: String, owner: String): RemoteReconciliationRecord? =
        if (!isQueryableMirrorOwner(owner)) null else dao.bookReconciliations(sourceId, listOf(remoteBookId), owner).singleOrNull()?.toDomain()

    suspend fun bookReconciliations(
        sourceId: String,
        remoteBookIds: Set<String>,
        durableOwner: String,
    ): Map<String, RemoteReconciliationRecord> {
        if (remoteBookIds.isEmpty() || !isQueryableMirrorOwner(durableOwner)) return emptyMap()
        return database.withTransaction {
            buildMap {
                // Two binds belong to source and durable actor. Never combine different actor snapshots.
                for (ids in remoteBookIds.asSequence().chunked(LIBRARY_BIND_LIMIT - 2)) {
                    currentCoroutineContext().ensureActive()
                    for (row in dao.bookReconciliations(sourceId, ids, durableOwner)) put(row.remoteBookId, row.toDomain())
                }
            }
        }
    }

    /** The caller captures this exact unresolved record before beginning its current-state read. */
    suspend fun observeRemoteMutation(record: RemoteReconciliationRecord, now: Instant, admission: suspend () -> Unit): Boolean = database.withTransaction {
        admission()
        if (record.state != RemoteReconciliationState.UNRESOLVED || record.durableOwner?.let(::isQueryableMirrorOwner) != true) return@withTransaction false
        val current = dao.reconciliation(record.id) ?: return@withTransaction false
        if (current.toDomain() != record) return@withTransaction false
        val observed = dao.transitionReconciliation(record.id, RemoteReconciliationState.UNRESOLVED.name,
            RemoteReconciliationState.CURRENT_STATE_OBSERVED.name, now.epochSecond, "prior-outcome-unknown", record.durableOwner, record.revision) == 1
        admission()
        observed
    }
    private suspend fun saveRemoteBook(incoming: LibraryBook) {
        val identity = incoming.identity.requireRemoteIdentity()
        val existing = catalog.book(identity)
        val merged = existing?.let { current ->
            incoming.copy(
                author = incoming.author ?: current.author,
                authors = current.authors + incoming.authors,
                coverUrl = incoming.coverUrl ?: current.coverUrl,
                coverPurpose = if (incoming.coverUrl != null) incoming.coverPurpose else current.coverPurpose,
                canonicalUrl = incoming.canonicalUrl ?: current.canonicalUrl,
                status = current.status,
                remoteTags = current.remoteTags,
            )
        } ?: incoming
        catalog.saveBook(merged)
    }

}

private fun RemoteReconciliationState.allowedNextStates(): Set<RemoteReconciliationState> = when (this) {
    RemoteReconciliationState.PENDING_USER_ACTION ->
        setOf(RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.CANCELLED)
    RemoteReconciliationState.IN_FLIGHT ->
        setOf(RemoteReconciliationState.UNRESOLVED)
    // Only the readback CAS may settle an already accepted and unresolved operation.
    RemoteReconciliationState.UNRESOLVED,
    RemoteReconciliationState.CONFIRMED,
    RemoteReconciliationState.CANCELLED,
    RemoteReconciliationState.CURRENT_STATE_OBSERVED,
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
    durableOwner = durableOwner,
    revision = revision,
)

private fun BookIdentity.requireRemoteIdentity(): BookIdentity.Remote =
    this as? BookIdentity.Remote ?: throw IllegalArgumentException("Remote operations require a remote book")

internal fun mirrorCompleteness(owner: String, complete: Boolean): String =
    JSONObject().put("durableOwner", owner).put("membershipComplete", complete).toString()
