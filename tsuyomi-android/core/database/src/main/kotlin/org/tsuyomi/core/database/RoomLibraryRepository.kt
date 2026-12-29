/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */

package org.tsuyomi.core.database

import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant
import kotlinx.coroutines.flow.Flow
import org.tsuyomi.shared.librarydomain.LocalPublicationFormat
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.librarydomain.ProgressWriteResult
import org.tsuyomi.shared.librarydomain.RemoteMirrorBinding
import org.tsuyomi.shared.librarydomain.RemoteMirrorSnapshot
import org.tsuyomi.shared.librarydomain.RemoteReconciliationRecord
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.shared.librarydomain.SourceAvailability
import org.tsuyomi.shared.librarydomain.SourceRemotePolicy
import org.tsuyomi.shared.librarydomain.UpdateResultScope
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.smartshelf.SmartRule

/**
 * The only public persistence boundary for the initial library schema. It exposes stable identities
 * and semantic locators, never Room entities or storage row identifiers.
 */
class RoomLibraryRepository(
    internal val database: TsuyomiDatabase,
) {
    private val dao = database.libraryDao()
    private val catalog = RoomLibraryCatalogStore(database, dao)
    private val remote = RoomRemoteLibraryStore(database, dao, catalog)
    private val collections = RoomCollectionStore(database, dao, catalog)
    private val progress = RoomReadingProgressStore(database, dao)
    private val bookmarks = RoomReaderBookmarkStore(database, dao)
    private val readerHistory = RoomReaderHistoryStore(database, dao)

    /** Fence a shelf mutation that lacks its own admission hook, including time queued for Room. */
    suspend fun <T> withShelfTransaction(admit: () -> Unit, write: suspend () -> T): T = database.withTransaction {
        admit()
        val result = write()
        admit()
        result
    }

    suspend fun saveBook(book: LibraryBook, admission: (suspend () -> Unit)? = null) {
        if (admission == null) catalog.saveBook(book)
        else database.withTransaction {
            admission()
            catalog.saveBook(book)
            admission()
        }
    }
    suspend fun ensureRetainedLibraryEntry(book: LibraryBook): Boolean = catalog.ensureRetainedLibraryEntry(book)
    suspend fun book(identity: BookIdentity): LibraryBook? = catalog.book(identity)
    /** All local publication metadata records, including unpinned and original-missing books. */
    suspend fun localPublications(): List<LibraryBook> = catalog.localPublications()
    suspend fun setLocalOriginalAvailable(identity: BookIdentity.Local, available: Boolean): Boolean =
        catalog.setLocalOriginalAvailable(identity, available)
    suspend fun compareAndSetLocalCoverResourceId(
        identity: BookIdentity.Local,
        format: LocalPublicationFormat,
        originalSha256: String,
        originalSizeBytes: Long,
        expectedResourceId: String?,
        resourceId: String,
    ): Boolean = catalog.compareAndSetLocalCoverResourceId(identity, format, originalSha256, originalSizeBytes, expectedResourceId, resourceId)
    suspend fun deleteLocalPublication(identity: BookIdentity.Local): Boolean =
        catalog.deleteLocalPublication(identity)
    /** Subscribe before loading; the first emission includes every observed table. */
    fun libraryInvalidations(): Flow<Set<String>> = database.invalidationTracker.createFlow(
        "books", "library_entries", "reading_progress", "reader_history", "local_book_tags", "source_availability",
        "collections", "manual_collection_memberships", "smart_rules", "unresolved_updates", "source_remote_policy",
        "remote_mirror_bindings", "remote_mirror_targets", "remote_mirror_items", "remote_library_reconciliation",
        "protected_source_observations",
    )
    suspend fun libraryEntries(): List<LibraryEntry> = catalog.libraryEntries()
    suspend fun pinnedSourceIds(): Set<String> = dao.pinnedSourceIds().toSet()
    suspend fun activeMirrorEntries(activeOwners: Map<String, String>): List<LibraryEntry> =
        catalog.activeMirrorEntries(activeOwners)
    suspend fun readLaterEntries(): List<LibraryEntry> = catalog.readLaterEntries()
    suspend fun readerHistoryEntries(): List<LibraryEntry> = catalog.readerHistoryEntries()
    suspend fun readerHistoryEntry(identity: BookIdentity): LibraryEntry? = catalog.readerHistoryEntry(identity)
    suspend fun libraryEntry(identity: BookIdentity): LibraryEntry? = catalog.libraryEntry(identity)
    suspend fun addToLibrary(book: LibraryBook): Boolean = catalog.addToLibrary(book)
    suspend fun pinPreviewBook(identity: BookIdentity.Remote, title: String, author: String?, canonicalUrl: String?,
        now: Instant, admission: suspend () -> Unit): Boolean =
        catalog.pinPreviewBook(identity, title, author, canonicalUrl, now, admission)
    suspend fun removeFromLibrary(identity: BookIdentity): Boolean = catalog.removeFromLibrary(identity)
    suspend fun removeFromLibrary(identities: Set<BookIdentity>): Int = catalog.removeFromLibrary(identities)
    suspend fun reorderLibrary(identities: List<BookIdentity>) = catalog.reorderLibrary(identities)
    suspend fun setRating(identity: BookIdentity, rating: Int?) = catalog.setRating(identity, rating)
    suspend fun setReadLater(identity: BookIdentity, readLater: Boolean) = catalog.setReadLater(identity, readLater)
    suspend fun setReadLater(book: LibraryBook, enabled: Boolean, now: Instant = Instant.now()) = database.withTransaction {
        val identity = book.identity
        if (dao.libraryEntryByIdentityKey(identity.storageKey) == null) {
            if (!enabled) return@withTransaction
            catalog.ensureRetainedLibraryEntry((catalog.book(identity) ?: book).copy(addedAt = now))
        }
        catalog.setReadLater(identity, enabled)
    }
    suspend fun setLocalTags(identity: BookIdentity, tags: Collection<String>) = catalog.setLocalTags(identity, tags)

    suspend fun setSourceAvailability(sourceId: String, version: String?, available: Boolean, generation: Long) =
        remote.setSourceAvailability(sourceId, version, available, generation)

    suspend fun sourceAvailability(sourceId: String): SourceAvailability? = remote.sourceAvailability(sourceId)

    /** Caller must serialize this complete active-archive snapshot with package mutations. */
    suspend fun markMissingSourcesUnavailable(installedSourceIds: List<String>): Int =
        remote.markMissingSourcesUnavailable(installedSourceIds)

    suspend fun sourceRemotePolicy(sourceId: String): SourceRemotePolicy? =
        remote.sourceRemotePolicy(sourceId)

    /**
     * Serializes a tiny atomic publication with source-option writes. Stage/decode/network work
     * belongs outside this gate; the action may switch to Main only for the final commit.
     */
    suspend fun <T> withSourceEnabledRevision(sourceId: String, expectedRevision: Long, action: suspend () -> T): T =
        database.withTransaction {
            val policy = remote.sourceRemotePolicy(sourceId)
            if (policy?.sourceEnabled == false || (policy?.sourceEnabledRevision ?: 0L) != expectedRevision)
                throw CancellationException("source-disabled")
            action()
        }

    suspend fun setSourceEnabled(sourceId: String, enabled: Boolean): SourceRemotePolicy? =
        remote.setSourceEnabled(sourceId, enabled)

    suspend fun setFavoritesPullEnabled(sourceId: String, enabled: Boolean): SourceRemotePolicy? =
        remote.setFavoritesPullEnabled(sourceId, enabled)

    suspend fun saveSourceRemotePolicy(policy: SourceRemotePolicy) =
        remote.saveSourceRemotePolicy(policy)

    /** Restores only the source installation's captured local policy/availability, never books. */
    suspend fun restoreSourceActivationState(sourceId: String, policy: SourceRemotePolicy?, availability: SourceAvailability?) {
        database.withTransaction {
            require(policy == null || policy.sourceId == sourceId)
            require(availability == null || availability.sourceId == sourceId)
            if (policy == null) {
                dao.deleteSourceRemotePolicy(sourceId)
            } else {
                remote.saveSourceRemotePolicy(policy)
            }
            if (availability == null) {
                dao.deleteSourceAvailability(sourceId)
            } else {
                remote.setSourceAvailability(sourceId, availability.verifiedVersion, availability.available, availability.generation)
            }
        }
    }

    /** Installer rollforward only; this does not renew native observation or mutation authority. */
    suspend fun transferSignerMirror(sourceId: String, oldOwner: String,
        newOwner: String, privatePartition: String, fromLegacySession: Boolean) = database.withTransaction {
        dao.transferSignerMirror(sourceId, oldOwner, newOwner, privatePartition, fromLegacySession)
    }

    suspend fun synchronizeSourceRemotePolicy(
        sourceId: String,
        trustedPublisherFingerprint: String,
        capabilitySetFingerprint: String,
        approvedOrigin: String,
    ): SourceRemotePolicy = remote.synchronizeSourceRemotePolicy(
        sourceId, trustedPublisherFingerprint, capabilitySetFingerprint, approvedOrigin,
    )
    suspend fun beginRemoteAdd(request: RemoteAddRequest, retryingUnresolvedAddId: String? = null): String =
        remote.beginRemoteAdd(request, retryingUnresolvedAddId)
    suspend fun beginRemoteMutation(request: RemoteMutationRequest, retryingUnresolvedId: String? = null): String =
        remote.beginRemoteMutation(request, retryingUnresolvedId)
    suspend fun transitionRemoteAdd(
        id: String,
        expected: RemoteReconciliationState,
        next: RemoteReconciliationState,
        now: Instant,
        diagnosticId: String? = null,
        expectedSourceEnabledRevision: Long? = null,
        admission: suspend () -> Unit = {},
    ): Boolean = remote.transitionRemoteAdd(id, expected, next, now, diagnosticId, expectedSourceEnabledRevision, admission)
    /** Native result confirmation rolls back if its captured owner retires before commit. */
    suspend fun confirmNativeFavoriteMutation(
        id: String,
        identity: BookIdentity.Remote,
        operation: String,
        accepted: Boolean,
        now: Instant,
        displayAuthority: ProtectedSourceAuthority,
        mirrorAlignment: String? = displayAuthority.mirrorAlignment,
        admission: suspend () -> Unit,
    ): Boolean = remote.confirmNativeFavoriteMutation(
        id, identity, operation, accepted, now, displayAuthority, mirrorAlignment, admission,
    )

    /** Local effect only. An existing catalogue row always outranks a website summary. */
    suspend fun pinRemoteBook(
        identity: BookIdentity.Remote,
        now: Instant,
        missingBook: LibraryBook? = null,
        admission: suspend () -> Unit = {},
    ) = database.withTransaction {
        admission()
        if (missingBook != null && dao.bookByIdentityKey(identity.storageKey) == null) {
            require(missingBook.identity == identity)
            catalog.saveBook(missingBook)
        }
        catalog.ensurePinnedEntry(identity, now)
        currentCoroutineContext().ensureActive()
        admission()
    }

    suspend fun transitionNativeFavoriteMutation(
        id: String,
        expected: RemoteReconciliationState,
        next: RemoteReconciliationState,
        now: Instant,
        expectedSourceEnabledRevision: Long? = null,
        admission: suspend () -> Unit,
    ): Boolean = remote.transitionRemoteMutation(id, expected, next, now,
        expectedSourceEnabledRevision = expectedSourceEnabledRevision, admission = admission)

    suspend fun transitionRemoteMutation(
        id: String,
        expected: RemoteReconciliationState,
        next: RemoteReconciliationState,
        now: Instant,
        diagnosticId: String? = null,
        expectedSourceEnabledRevision: Long? = null,
        admission: suspend () -> Unit = {},
    ): Boolean = remote.transitionRemoteMutation(id, expected, next, now, diagnosticId, expectedSourceEnabledRevision, admission)
    suspend fun unresolvedReconciliationsForSource(sourceId: String, owner: String): List<RemoteReconciliationRecord> = remote.unresolvedReconciliationsForSource(sourceId, owner)
    suspend fun bookReconciliation(sourceId: String, remoteBookId: String, owner: String): RemoteReconciliationRecord? = remote.bookReconciliation(sourceId, remoteBookId, owner)
    suspend fun bookReconciliations(
        sourceId: String,
        remoteBookIds: Set<String>,
        durableOwner: String,
    ): Map<String, RemoteReconciliationRecord> = remote.bookReconciliations(sourceId, remoteBookIds, durableOwner)
    suspend fun observeRemoteMutation(record: RemoteReconciliationRecord, now: Instant, admission: suspend () -> Unit = {}): Boolean =
        remote.observeRemoteMutation(record, now, admission)
    suspend fun ensureRemoteMirrorBinding(sourceId: String, sourceName: String, durableOwner: String, now: Instant = Instant.now()) =
        remote.ensureRemoteMirrorBinding(sourceId, sourceName, durableOwner, now)
    suspend fun saveRemoteMirrorSnapshot(request: RemoteMirrorReplaceRequest, mirrorAlignment: String? = null) =
        remote.saveRemoteMirrorSnapshot(request, mirrorAlignment)
    suspend fun saveRemoteMirrorSnapshotIfSourceCurrent(
        request: RemoteMirrorReplaceRequest,
        expectedVersion: String,
        expectedGeneration: Long,
        expectedCapabilityFingerprint: String,
        expectedSourceEnabledRevision: Long? = null,
        expectedFavoritesPullRevision: Long? = null,
        mirrorAlignment: String? = null,
        admission: suspend () -> Unit,
    ): Boolean = remote.saveRemoteMirrorSnapshotIfSourceCurrent(
        request,
        expectedVersion,
        expectedGeneration,
        expectedCapabilityFingerprint,
        expectedSourceEnabledRevision,
        expectedFavoritesPullRevision,
        mirrorAlignment,
        admission,
    )

    /** Positive observations merge for the same durable owner until complete membership supersedes them. */
    suspend fun publishProtectedMirror(
        request: RemoteMirrorReplaceRequest,
        authority: ProtectedSourceAuthority,
        observation: ProtectedSourceObservation? = null,
        expectedSourceEnabledRevision: Long? = null,
        expectedFavoritesPullRevision: Long? = null,
        displayAuthority: ProtectedSourceAuthority? = null,
        browserObservation: Boolean = false,
        mirrorAlignment: String? = authority.mirrorAlignment,
        admission: suspend () -> Unit,
    ) = database.withTransaction {
        require(request.sourceId == authority.sourceId && request.durableOwner == authority.durableOwner && request.targets.isEmpty())
        require(request.books.all { it.targetId == null })
        require(observation == null || observation.observedAtEpochMilli == request.updatedAt.toEpochMilli())
        require(observation == null || observation.normalizedJson.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024)
        require(displayAuthority == null || displayAuthority.sourceId == authority.sourceId && displayAuthority.durableOwner == authority.durableOwner)
        require(mirrorAlignment == authority.mirrorAlignment)
        require(!browserObservation || (displayAuthority != null && !request.membershipComplete))
        admission()
        if (expectedSourceEnabledRevision != null || expectedFavoritesPullRevision != null) {
            val policy = checkNotNull(remote.sourceRemotePolicy(authority.sourceId))
            check(expectedSourceEnabledRevision == null ||
                (policy.sourceEnabled && policy.sourceEnabledRevision == expectedSourceEnabledRevision))
            check(expectedFavoritesPullRevision == null ||
                (policy.favoritesPullEnabled && policy.favoritesPullRevision == expectedFavoritesPullRevision))
        }
        val owner = authority.durableOwner
        if (!remote.canPublishMirror(request, mirrorAlignment)) throw RemoteMirrorNeedsAlignmentException()
        remote.writeMirrorSnapshot(request, mirrorAlignment)
        // A weak positive cannot re-authorize old rows for COPY.
        val copyAvailable = request.membershipComplete && !browserObservation
        val observedAt = request.updatedAt.toEpochMilli()
        dao.upsertProtectedObservation(authority.observation("favorites", observation?.normalizedJson.orEmpty(), observedAt))
        if (displayAuthority != null) {
            dao.upsertProtectedObservation(displayAuthority.observation("favorites-display", when {
                browserObservation -> "browser"
                copyAvailable -> "native"
                else -> "display-only"
            }, observedAt))
        } else {
            dao.deleteProtectedObservation(authority.sourceId, owner, "favorites-display")
        }
        dao.upsertProtectedObservation(authority.observation("favorites-actor", mirrorCompleteness(owner, request.membershipComplete), observedAt))
        admission()
        copyAvailable
    }

    suspend fun protectedMirrorSnapshot(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): RemoteMirrorSnapshot? =
        database.withTransaction {
            admission()
            val result = exactProtectedMirror(authority)
            admission()
            result
        }

    /** Favorite metadata revisions/marks share the complete mirror's exact publication owner. */
    suspend fun protectedFavoritesSnapshot(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): Pair<RemoteMirrorSnapshot, ProtectedSourceObservation>? =
        database.withTransaction {
            admission()
            val row = dao.protectedObservation(authority.sourceId, authority.durableOwner, "favorites")?.takeIf { it.ownedBy(authority) }
            val snapshot = row?.let { exactProtectedMirror(authority) }
            admission()
            if (row == null || snapshot == null) null
            else snapshot to ProtectedSourceObservation(row.normalizedJson, row.observedAtEpochMilli)
        }

    suspend fun protectedFavoritesMembershipComplete(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): Boolean? =
        database.withTransaction {
            admission()
            val complete = exactProtectedMirror(authority)?.membershipComplete
            admission()
            complete
        }

    suspend fun protectedFavoritesCopyAvailable(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): Boolean =
        database.withTransaction {
            admission()
            val available = exactProtectedMirror(authority)?.membershipComplete == true && allowsProtectedFavoritesCopy(authority)
            admission()
            available
        }

    private suspend fun exactProtectedMirror(authority: ProtectedSourceAuthority): RemoteMirrorSnapshot? =
        remote.remoteMirrorSnapshot(authority.sourceId, authority.durableOwner, authority.mirrorAlignment, authority)

    private suspend fun allowsProtectedFavoritesCopy(authority: ProtectedSourceAuthority): Boolean =
        when (dao.protectedObservation(authority.sourceId, authority.durableOwner, "favorites-display")?.normalizedJson) {
            null, "native" -> true
            else -> false
        }

    /** Last aligned revision baseline under the same site credential. */
    suspend fun protectedFavoritesBaseline(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): String? =
        database.withTransaction {
            admission()
            val aligned = remote.alignedBinding(authority.sourceId, authority.durableOwner, authority.mirrorAlignment)
            val row = aligned?.let { dao.protectedObservation(authority.sourceId, authority.durableOwner, "favorites") }
                ?.takeIf { it.sameCredential(authority) }
            admission()
            row?.normalizedJson
        }

    /** Read-only retained content; matching custody never adopts the stored account or live owner. */
    suspend fun retainedProtectedFavoritesSnapshot(
        expected: ProtectedSourceAuthority,
        mirrorAlignment: String? = expected.mirrorAlignment,
        admission: suspend () -> Unit,
    ): Triple<ProtectedSourceAuthority, RemoteMirrorSnapshot, ProtectedSourceObservation>? = database.withTransaction {
        require(expected.accountId == null)
        admission()
        val display = dao.protectedObservation(expected.sourceId, expected.durableOwner, "favorites-display")
        if (display != null) return@withTransaction null
        val row = dao.protectedObservation(expected.sourceId, expected.durableOwner, "favorites")?.takeIf { it.sameCredentialCustody(expected) }
        val storedAuthority = row?.let { expected.copy(ownerGeneration = it.ownerGeneration, accountId = it.accountId) }
        val snapshot = storedAuthority?.let { remote.remoteMirrorSnapshot(expected.sourceId, expected.durableOwner, mirrorAlignment, it) }
        admission()
        if (row == null || storedAuthority == null || snapshot == null) null
        else Triple(storedAuthority, snapshot, ProtectedSourceObservation(row.normalizedJson, row.observedAtEpochMilli))
    }

    /** Offline display only: the browser credential record is not an account, COPY or mutation lease. */
    suspend fun displayedProtectedFavoritesSnapshot(
        expected: ProtectedSourceAuthority,
        mirrorAlignment: String? = expected.mirrorAlignment,
        admission: suspend () -> Unit,
    ): Triple<ProtectedSourceAuthority, RemoteMirrorSnapshot, ProtectedSourceObservation>? = database.withTransaction {
        admission()
        val display = dao.protectedObservation(expected.sourceId, expected.durableOwner, "favorites-display") ?: return@withTransaction null
        if (mirrorAlignment == null && !display.sameCredentialCustody(expected)) return@withTransaction null
        val row = dao.protectedObservation(expected.sourceId, expected.durableOwner, "favorites") ?: return@withTransaction null
        // An aligned journaled shelf can be displayed under compatible current custody. Return the
        // original native authority unchanged, so a display match cannot renew a native COPY proof.
        if (!display.sameMirrorPublication(row)) return@withTransaction null
        val authority = expected.copy(
            packageSha256 = if (mirrorAlignment != null) row.packageSha256 else expected.packageSha256,
            effectiveGrantFingerprint = if (mirrorAlignment != null) row.effectiveGrant else expected.effectiveGrantFingerprint,
            credentialAuthorityHmac = row.credentialHmac,
            credentialRevision = if (mirrorAlignment != null) row.credentialRevision else expected.credentialRevision,
            ownerGeneration = row.ownerGeneration,
            accountId = row.accountId,
        )
        val snapshot = remote.remoteMirrorSnapshot(expected.sourceId, expected.durableOwner, mirrorAlignment, authority)
            ?: return@withTransaction null
        admission()
        Triple(authority, snapshot, ProtectedSourceObservation(row.normalizedJson, row.observedAtEpochMilli))
    }

    /** Display knowledge only: a later complete snapshot atomically supersedes older target pointers. */
    suspend fun knownFavoriteMembership(
        identity: BookIdentity.Remote,
        durableOwner: String,
        baselineAuthority: ProtectedSourceAuthority? = null,
        displayAuthority: ProtectedSourceAuthority? = null,
        mirrorAlignment: String? = null,
        admission: suspend () -> Unit,
    ): Boolean? = database.withTransaction {
        admission()
        val sourceId = identity.sourceId
        val bookId = identity.remoteBookId
        if (!isQueryableMirrorOwner(durableOwner)) return@withTransaction null
        if (dao.protectedObservation(sourceId, durableOwner, "mirror-conflict") != null) return@withTransaction null
        val aligned = remote.alignedBinding(sourceId, durableOwner, mirrorAlignment) != null
        val target = dao.protectedObservation(sourceId, durableOwner, "favorite-target:$durableOwner:$bookId")
        val confirmed = target?.let { evidence ->
            dao.reconciliation(evidence.normalizedJson)?.takeIf {
                it.sourceId == sourceId && it.remoteBookId == bookId && it.durableOwner == durableOwner &&
                    it.state == RemoteReconciliationState.CONFIRMED.name && it.hasNativeFavoriteWriteProof() && when {
                        evidence.packageSha256.isBlank() -> mirrorAlignment != null && evidence.credentialRevision == mirrorAlignment
                        displayAuthority != null -> evidence.sameCredentialCustody(displayAuthority)
                        else -> aligned && mirrorAlignment == null
                    }
            }
        }
        val present = when {
            confirmed?.operation.equals("ADD", true) -> true
            confirmed?.operation.equals("REMOVE", true) -> false
            !aligned -> null
            else -> {
                val snapshot = dao.protectedObservation(sourceId, durableOwner, "favorites")
                val display = dao.protectedObservation(sourceId, durableOwner, "favorites-display")
                val matchingDisplay = displayAuthority != null && displayAuthority.sourceId == sourceId &&
                    displayAuthority.durableOwner == durableOwner && display != null && snapshot != null &&
                    display.sameMirrorPublication(snapshot) && (mirrorAlignment != null || display.sameCredentialCustody(displayAuthority))
                val matchingBaseline = baselineAuthority != null && snapshot?.ownedBy(baselineAuthority) == true
                if (display?.normalizedJson == "browser" && !matchingDisplay || baselineAuthority != null && !matchingBaseline) null
                else if (dao.remoteMirrorContains(sourceId, durableOwner, bookId)) true
                else if (remote.hasCompleteMirrorEvidence(sourceId, durableOwner, snapshot)) false else null
            }
        }
        admission()
        present
    }

    private fun ProtectedSourceObservationEntity.sameMirrorPublication(row: ProtectedSourceObservationEntity): Boolean =
        packageSha256 == row.packageSha256 && effectiveGrant == row.effectiveGrant && observedAtEpochMilli == row.observedAtEpochMilli

    /** Rewrites only the owned favorites observation (marks); membership and observation time are unchanged. */
    suspend fun replaceProtectedFavoritesObservation(
        authority: ProtectedSourceAuthority,
        normalizedJson: String,
        admission: suspend () -> Unit,
    ): Boolean = database.withTransaction {
        require(normalizedJson.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024)
        admission()
        if (remote.alignedBinding(authority.sourceId, authority.durableOwner, authority.mirrorAlignment) == null) return@withTransaction false
        val row = dao.protectedObservation(authority.sourceId, authority.durableOwner, "favorites")?.takeIf { it.ownedBy(authority) }
            ?: return@withTransaction false
        dao.upsertProtectedObservation(row.copy(normalizedJson = normalizedJson))
        admission()
        true
    }

    /** Replaces only existing mirrored books' metadata; never membership, targets or the protected observation. */
    suspend fun updateProtectedMirrorBooks(
        authority: ProtectedSourceAuthority,
        books: List<LibraryBook>,
        expectedSourceEnabledRevision: Long? = null,
        admission: suspend () -> Unit,
    ): Int = database.withTransaction {
        admission()
        if (expectedSourceEnabledRevision != null) {
            val policy = checkNotNull(remote.sourceRemotePolicy(authority.sourceId))
            check(policy.sourceEnabled && policy.sourceEnabledRevision == expectedSourceEnabledRevision)
        }
        check(dao.protectedObservation(authority.sourceId, authority.durableOwner, "favorites")?.ownedBy(authority) == true)
        val mirrored = exactProtectedMirror(authority)?.books.orEmpty()
            .mapTo(hashSetOf()) { it.book.identity }
        var updated = 0
        books.forEach { book ->
            require((book.identity as? BookIdentity.Remote)?.sourceId == authority.sourceId)
            if (book.identity in mirrored) { catalog.saveBook(book); updated++ }
        }
        admission()
        updated
    }

    suspend fun publishProtectedHistory(
        authority: ProtectedSourceAuthority,
        observation: ProtectedSourceObservation,
        expectedSourceEnabledRevision: Long? = null,
        admission: suspend () -> Unit,
    ) = database.withTransaction {
        require(observation.normalizedJson.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024)
        admission()
        if (expectedSourceEnabledRevision != null) {
            val policy = checkNotNull(remote.sourceRemotePolicy(authority.sourceId))
            check(policy.sourceEnabled && policy.sourceEnabledRevision == expectedSourceEnabledRevision)
        }
        dao.upsertProtectedObservation(authority.observation("history", observation.normalizedJson, observation.observedAtEpochMilli))
        admission()
    }

    suspend fun protectedHistory(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): ProtectedSourceObservation? =
        database.withTransaction {
            admission()
            val row = dao.protectedObservation(authority.sourceId, authority.durableOwner, "history")?.takeIf { it.ownedBy(authority) }
            admission()
            row?.let { ProtectedSourceObservation(it.normalizedJson, it.observedAtEpochMilli) }
        }

    /** Missing-only by default; explicit adoption preserves a same-chapter local locator. */
    suspend fun importProtectedHistory(
        authority: ProtectedSourceAuthority,
        imports: List<ProtectedHistoryImport>,
        admission: suspend () -> Unit,
    ): ProtectedHistoryImportResult = database.withTransaction {
        admission()
        check(dao.protectedObservation(authority.sourceId, authority.durableOwner, "history")?.ownedBy(authority) == true)
        val outcomes = linkedMapOf<BookIdentity.Remote, ProtectedHistoryImportOutcome>()
        var changed = false
        var skippedDueToLocalProgress = 0
        imports.forEach { item ->
            val identity = item.book.identity
            require(identity is BookIdentity.Remote && identity.sourceId == authority.sourceId)
            require(item.locator.document.book == identity)
            val existingProgress = progress.progress(identity)
            val existingVisit = if (existingProgress == null) dao.readerHistoryByIdentityKey(identity.storageKey) else null
            var outcome = ProtectedHistoryImportOutcome.PRESERVED
            if (item.autoAdoptOnlyIfStrictlyLaterOrMissing) {
                val sameDocument = existingProgress?.locator?.document?.namesSameDocumentAs(item.locator.document) == true
                if (sameDocument) {
                    // Same chapter always retains the local intra-chapter locator without confirmation or regression.
                } else {
                    val canAdopt = when {
                        existingProgress == null && existingVisit == null -> true
                        existingProgress != null && item.strictlyLaterDirectoryOrder != null -> {
                            val localIndex = item.strictlyLaterDirectoryOrder.indexOf(existingProgress.locator.document.contentId)
                            val remoteIndex = item.strictlyLaterDirectoryOrder.indexOf(item.locator.document.contentId)
                            localIndex >= 0 && remoteIndex > localIndex
                        }
                        else -> false
                    }
                    val notOlderThanLocal = existingProgress == null || item.locator.capturedAt >= existingProgress.updatedAt
                    if (canAdopt && notOlderThanLocal) {
                        catalog.saveBook(item.book)
                        if (progress.saveProgress(ReadingProgress(identity, item.locator)) == ProgressWriteResult.APPLIED) {
                            changed = true
                            outcome = ProtectedHistoryImportOutcome.IMPORTED
                        } else {
                            skippedDueToLocalProgress++
                        }
                    } else {
                        skippedDueToLocalProgress++
                    }
                }
            } else if (item.adopt || existingProgress == null && existingVisit == null) {
                catalog.saveBook(item.book)
                changed = true
                val locator = existingProgress?.locator?.takeIf { it.document.namesSameDocumentAs(item.locator.document) }
                    ?.copy(capturedAt = item.locator.capturedAt) ?: item.locator
                if (progress.saveProgress(ReadingProgress(identity, locator)) == ProgressWriteResult.APPLIED) {
                    outcome = ProtectedHistoryImportOutcome.IMPORTED
                }
            }
            outcomes[identity] = outcome
        }
        admission()
        currentCoroutineContext().ensureActive()
        ProtectedHistoryImportResult(outcomes, changed, skippedDueToLocalProgress)
    }

    suspend fun copyProtectedMirror(
        authority: ProtectedSourceAuthority,
        identities: Set<BookIdentity.Remote>,
        admission: suspend () -> Unit,
    ): Int = database.withTransaction {
        admission()
        check(allowsProtectedFavoritesCopy(authority)) { "Protected mirror is display-only" }
        val snapshot = exactProtectedMirror(authority) ?: error("Protected mirror owner retired")
        val added = checkNotNull(copyCompleteMirror(snapshot, identities)) { "Selected books are not in the complete mirror" }
        admission()
        added
    }

    suspend fun copyRemoteMirrorToLocal(
        sourceId: String, durableOwner: String, mirrorAlignment: String?, selected: Set<BookIdentity.Remote>,
        admission: suspend () -> Unit,
    ): Int? = database.withTransaction {
        admission()
        val snapshot = remote.remoteMirrorSnapshot(sourceId, durableOwner, mirrorAlignment) ?: return@withTransaction null
        val added = copyCompleteMirror(snapshot, selected)
        admission()
        added
    }

    private suspend fun copyCompleteMirror(snapshot: RemoteMirrorSnapshot, identities: Set<BookIdentity.Remote>): Int? {
        if (!snapshot.membershipComplete) return null
        val selected = snapshot.books.filter { it.book.identity in identities }
        if (selected.size != identities.size) return null
        val addedAt = Instant.now()
        return selected.count { catalog.addToLibrary(it.book.copy(addedAt = addedAt)) }
    }

    suspend fun remoteMirrorBindings(owners: Map<String, ReadableMirrorOwner>): List<RemoteMirrorBinding> = remote.remoteMirrorBindings(owners)
    suspend fun remoteMirrorSourceRoots(): Map<String, String> = dao.remoteMirrorSourceRoots().associate { it.sourceId to it.displayName }
    suspend fun remoteMirrorSnapshot(sourceId: String, expectedDurableOwner: String, mirrorAlignment: String? = null): RemoteMirrorSnapshot? =
        remote.remoteMirrorSnapshot(sourceId, expectedDurableOwner, mirrorAlignment)
    suspend fun mirrorSnapshotUpdatedAt(sourceId: String, durableOwner: String): Instant? =
        remote.mirrorSnapshotUpdatedAt(sourceId, durableOwner)
    suspend fun updateRemoteMirrorBookTarget(identity: BookIdentity.Remote, targetId: String?, durableOwner: String, now: Instant = Instant.now()): Boolean =
        remote.updateRemoteMirrorBookTarget(identity, targetId, durableOwner, now)
    suspend fun removeRemoteMirrorBook(identity: BookIdentity.Remote, durableOwner: String): Boolean = remote.removeRemoteMirrorBook(identity, durableOwner)
    suspend fun upsertRemoteMirrorBook(book: LibraryBook, targetId: String?, durableOwner: String, now: Instant = Instant.now()) =
        remote.upsertRemoteMirrorBook(book, targetId, durableOwner, now)

    suspend fun collections(): List<LibraryCollection> = collections.collections()
    suspend fun manualCollectionCounts(): Map<String, Int> = collections.manualCollectionCounts()
    suspend fun smartCollectionCounts(
        collectionIds: Set<String>,
        now: Instant,
        updateScopes: Map<String, UpdateResultScope>,
        activeMirrorOwners: Map<String, String>,

        onSourceDependency: ((collectionId: String, sourceId: String, retired: Boolean, updates: Boolean) -> Unit)? = null,
    ): Map<String, Int> = collections.smartCollectionCounts(
        collectionIds, now, updateScopes, activeMirrorOwners, onSourceDependency,
    )
    suspend fun nextSmartRuleExpiry(
        collectionIds: Set<String>,
        now: Instant,
        activeMirrorOwners: Map<String, String>,
    ): Instant? = collections.nextSmartRuleExpiry(collectionIds, now, activeMirrorOwners)
    suspend fun collectionEntries(
        collectionId: String,
        now: Instant = Instant.now(),
        updateScopes: Map<String, UpdateResultScope> = emptyMap(),
        activeMirrorOwners: Map<String, String> = emptyMap(),
        onExcludedSource: ((String) -> Unit)? = null,
    ): List<LibraryEntry> = collections.collectionEntries(collectionId, now, updateScopes, activeMirrorOwners, onExcludedSource)
    suspend fun createSmartCollection(collection: LibraryCollection, rule: SmartRule) =
        collections.createSmartCollection(collection, rule)
    suspend fun smartRule(collectionId: String): SmartRule? = collections.smartRule(collectionId)
    suspend fun updateSmartCollection(collectionId: String, title: String, rule: SmartRule) =
        collections.updateSmartCollection(collectionId, title, rule)

    suspend fun renameCollection(collectionId: String, title: String, updatedAt: Instant = Instant.now()) =
        collections.renameCollection(collectionId, title, updatedAt)
    suspend fun previewCollectionDeletion(ids: Set<String>, policy: CollectionDeletionPolicy): CollectionDeletionPlan =
        collections.previewDeletion(ids, policy)
    suspend fun deleteCollections(plan: CollectionDeletionPlan): Boolean = collections.deleteCollections(plan)
    suspend fun deleteCollection(collectionId: String): Boolean = collections.deleteCollection(collectionId)
    suspend fun createCollection(collection: LibraryCollection) = collections.createCollection(collection)
    suspend fun updateCollectionPresentation(
        collectionId: String,
        parentCollectionId: String?,
        displayOrder: Long,
    ) = collections.updateCollectionPresentation(collectionId, parentCollectionId, displayOrder)
    suspend fun manualCollectionIds(identity: BookIdentity): Set<String> = collections.manualCollectionIds(identity)
    suspend fun addManualMembership(collectionId: String, identity: BookIdentity): Boolean =
        collections.addManualMembership(collectionId, identity)
    suspend fun removeManualMembership(collectionId: String, identity: BookIdentity): Boolean =
        collections.removeManualMembership(collectionId, identity)
    suspend fun createManualCollectionWithMemberships(
        collection: LibraryCollection,
        identities: Set<BookIdentity>,
        missingBook: LibraryBook? = null,
        admission: (() -> Unit)? = null,
    ) = collections.createManualCollectionWithMemberships(collection, identities, missingBook, admission)
    suspend fun joinManualCollection(collectionId: String, book: LibraryBook, admission: () -> Unit) =
        collections.joinManualCollection(collectionId, book, admission)
    suspend fun addManualMemberships(collectionId: String, identities: Set<BookIdentity>): Int =
        collections.addManualMemberships(collectionId, identities)
    suspend fun removeManualMemberships(collectionId: String, identities: Set<BookIdentity>): Int =
        collections.removeManualMemberships(collectionId, identities)
    suspend fun reorderManualMemberships(collectionId: String, identities: List<BookIdentity>) =
        collections.reorderManualMemberships(collectionId, identities)

    suspend fun saveProgress(incoming: ReadingProgress, admission: (() -> Unit)? = null): ProgressWriteResult =
        progress.saveProgress(incoming, admission)
    suspend fun recordReaderVisit(identity: BookIdentity, visitedAt: Instant = Instant.now(), admission: (() -> Unit)? = null) =
        readerHistory.recordReaderVisit(identity, visitedAt, admission)

    /** Commits mounted metadata, progress and visit atomically; forum callers may retain exact body precision. */
    suspend fun saveMountedReaderProgress(
        incoming: ReadingProgress,
        visitedAt: Instant?,
        preserveExact: Boolean = false,
        bookMetadata: ((LibraryBook?) -> LibraryBook)? = null,
        admission: () -> Unit,
    ): ProgressWriteResult = database.withTransaction {
        currentCoroutineContext().ensureActive()
        admission()
        if (bookMetadata != null) {
            val existing = catalog.book(incoming.identity)
            currentCoroutineContext().ensureActive()
            admission()
            val merged = bookMetadata(existing)
            require(merged.identity == incoming.identity) { "Mounted metadata must name the observed book" }
            if (merged != existing) catalog.saveBook(merged)
            currentCoroutineContext().ensureActive()
            admission()
        }
        val result = progress.saveProgress(incoming, admission, preserveExact)
        if (visitedAt != null) readerHistory.recordReaderVisit(incoming.identity, visitedAt, admission)
        currentCoroutineContext().ensureActive()
        admission()
        result
    }
    suspend fun progress(identity: BookIdentity): ReadingProgress? = progress.progress(identity)
    suspend fun markChapterCompleted(
        identity: BookIdentity,
        chapterId: String,
        completedAt: Instant = Instant.now(),
        bookMetadata: (() -> LibraryBook)? = null,
        admission: (() -> Unit)? = null,
    ): Boolean {
        if (bookMetadata == null && admission == null) return progress.markChapterCompleted(identity, chapterId, completedAt)
        return database.withTransaction {
            currentCoroutineContext().ensureActive()
            admission?.invoke()
            if (bookMetadata != null && catalog.book(identity) == null) {
                val book = bookMetadata()
                require(book.identity == identity) { "Completion metadata must name the completed book" }
                admission?.invoke()
                catalog.saveBook(book)
            }
            admission?.invoke()
            val inserted = progress.markChapterCompleted(identity, chapterId, completedAt)
            currentCoroutineContext().ensureActive()
            admission?.invoke()
            inserted
        }
    }
    suspend fun completedChapterIds(identity: BookIdentity): Set<String> = progress.completedChapterIds(identity)
    fun observeBookmarks(identity: BookIdentity): Flow<List<ReaderLocator>> = bookmarks.observeBookmarks(identity)
    suspend fun bookmarks(identity: BookIdentity): List<ReaderLocator> = bookmarks.bookmarks(identity)
    suspend fun toggleBookmark(locator: ReaderLocator): Boolean = database.withTransaction {
        check(book(locator.document.book) != null) { "Bookmark requires retained book metadata" }
        bookmarks.toggleBookmark(locator)
    }
    suspend fun removeBookmark(locator: ReaderLocator): Boolean = bookmarks.removeBookmark(locator)
    suspend fun addBookmarks(identity: BookIdentity, locators: List<ReaderLocator>) = database.withTransaction {
        check(book(identity) != null) { "Bookmark requires retained book metadata" }
        bookmarks.addBookmarks(identity, locators)
    }
}
