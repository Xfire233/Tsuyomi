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
import org.json.JSONObject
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
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.smartshelf.SmartRule

/**
 * The only public persistence boundary for the initial library schema. It exposes stable identities
 * and semantic locators, never Room entities or storage row identifiers.
 */
class RoomLibraryRepository(private val database: TsuyomiDatabase) {
    private val dao = database.libraryDao()
    private val catalog = RoomLibraryCatalogStore(database, dao)
    private val remote = RoomRemoteLibraryStore(database, dao, catalog)
    private val collections = RoomCollectionStore(database, dao, catalog)
    private val progress = RoomReadingProgressStore(database, dao)
    private val bookmarks = RoomReaderBookmarkStore(database, dao)
    private val readerHistory = RoomReaderHistoryStore(database, dao)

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
    suspend fun libraryEntries(): List<LibraryEntry> = catalog.libraryEntries()
    suspend fun readLaterEntries(): List<LibraryEntry> = catalog.readLaterEntries()
    suspend fun readerHistoryEntries(): List<LibraryEntry> = catalog.readerHistoryEntries()
    suspend fun readerHistoryEntry(identity: BookIdentity): LibraryEntry? = catalog.readerHistoryEntry(identity)
    suspend fun libraryEntry(identity: BookIdentity): LibraryEntry? = catalog.libraryEntry(identity)
    suspend fun addToLibrary(book: LibraryBook): Boolean = catalog.addToLibrary(book)
    suspend fun removeFromLibrary(identity: BookIdentity): Boolean = catalog.removeFromLibrary(identity)
    suspend fun removeFromLibrary(identities: Set<BookIdentity>): Int = catalog.removeFromLibrary(identities)
    suspend fun reorderLibrary(identities: List<BookIdentity>) = catalog.reorderLibrary(identities)
    suspend fun setRating(identity: BookIdentity, rating: Int?) = catalog.setRating(identity, rating)
    suspend fun setReadLater(identity: BookIdentity, readLater: Boolean) = catalog.setReadLater(identity, readLater)
    suspend fun setLocalTags(identity: BookIdentity, tags: Collection<String>) = catalog.setLocalTags(identity, tags)

    suspend fun setSourceAvailability(sourceId: String, version: String?, available: Boolean, generation: Long) =
        remote.setSourceAvailability(sourceId, version, available, generation)
    suspend fun sourceAvailability(sourceId: String): SourceAvailability? = remote.sourceAvailability(sourceId)
    /** Caller must serialize this complete active-archive snapshot with package mutations. */
    suspend fun markMissingSourcesUnavailable(installedSourceIds: List<String>): Int =
        remote.markMissingSourcesUnavailable(installedSourceIds)
    suspend fun sourceRemotePolicy(sourceId: String): SourceRemotePolicy? = remote.sourceRemotePolicy(sourceId)
    /**
     * Serializes a tiny atomic publication with source-option writes. Stage/decode/network work
     * belongs outside this transaction; the action may switch to Main only for the final commit.
     */
    suspend fun <T> withSourceEnabledRevision(sourceId: String, expectedRevision: Long, action: suspend () -> T): T =
        database.withTransaction {
            val policy = dao.sourceRemotePolicy(sourceId)
            if (policy?.sourceEnabled == false || (policy?.sourceEnabledRevision ?: 0L) != expectedRevision)
                throw CancellationException("source-disabled")
            action()
        }

    suspend fun setSourceEnabled(sourceId: String, enabled: Boolean): SourceRemotePolicy? =
        remote.setSourceEnabled(sourceId, enabled)
    suspend fun setFavoritesPullEnabled(sourceId: String, enabled: Boolean): SourceRemotePolicy? =
        remote.setFavoritesPullEnabled(sourceId, enabled)
    suspend fun mergeRemoteLibrary(request: RemoteLibraryMergeRequest): Int = remote.merge(request)
    suspend fun saveSourceRemotePolicy(policy: SourceRemotePolicy) = remote.saveSourceRemotePolicy(policy)
    /** Restores only the source installation's captured local policy/availability, never books. */
    suspend fun restoreSourceActivationState(sourceId: String, policy: SourceRemotePolicy?, availability: SourceAvailability?) = database.withTransaction {
        require(policy == null || policy.sourceId == sourceId)
        require(availability == null || availability.sourceId == sourceId)
        if (policy == null) dao.deleteSourceRemotePolicy(sourceId) else remote.saveSourceRemotePolicy(policy)
        if (availability == null) dao.deleteSourceAvailability(sourceId) else
            remote.setSourceAvailability(sourceId, availability.verifiedVersion, availability.available, availability.generation)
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
    ): Boolean = remote.transitionRemoteAdd(id, expected, next, now, diagnosticId, expectedSourceEnabledRevision)
    suspend fun confirmRemoteAdd(
        id: String,
        identity: BookIdentity.Remote,
        resolvesPriorUnresolved: Boolean,
        now: Instant,
        addMirrorTargetId: String? = null,
    ): Boolean = remote.confirmRemoteAdd(id, identity, resolvesPriorUnresolved, now, addMirrorTargetId)
    suspend fun confirmRemoteMutation(
        id: String,
        identity: BookIdentity.Remote,
        operation: String,
        resolvesPriorUnresolved: Boolean,
        now: Instant,
        moveMirrorBook: LibraryBook? = null,
    ): Boolean = remote.confirmRemoteMutation(id, identity, operation, resolvesPriorUnresolved, now, moveMirrorBook = moveMirrorBook)

    /** Native result confirmation rolls back if its captured owner retires before commit. */
    suspend fun confirmNativeFavoriteMutation(
        id: String,
        identity: BookIdentity.Remote,
        operation: String,
        accepted: Boolean,
        now: Instant,
        displayAuthority: ProtectedSourceAuthority? = null,
        admission: suspend () -> Unit,
    ): Boolean = database.withTransaction {
        admission()
        if (!accepted && !remote.transitionRemoteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, now))
            return@withTransaction false
        val confirmed = remote.confirmRemoteMutation(id, identity, operation, false, now)
        if (confirmed && displayAuthority != null) {
            val record = requireNotNull(dao.reconciliation(id))
            val owner = requireNotNull(record.durableOwner)
            require(displayAuthority.sourceId == identity.sourceId)
            dao.upsertProtectedObservation(displayAuthority.observation(
                "favorite-target:$owner:${identity.remoteBookId}", id, now.toEpochMilli()))
        }
        admission()
        confirmed
    }

    suspend fun transitionNativeFavoriteMutation(
        id: String,
        expected: RemoteReconciliationState,
        next: RemoteReconciliationState,
        now: Instant,
        expectedSourceEnabledRevision: Long? = null,
        admission: suspend () -> Unit,
    ): Boolean = database.withTransaction {
        admission()
        val changed = remote.transitionRemoteMutation(id, expected, next, now,
            expectedSourceEnabledRevision = expectedSourceEnabledRevision)
        admission()
        changed
    }

    suspend fun transitionRemoteMutation(
        id: String,
        expected: RemoteReconciliationState,
        next: RemoteReconciliationState,
        now: Instant,
        diagnosticId: String? = null,
        expectedSourceEnabledRevision: Long? = null,
    ): Boolean = remote.transitionRemoteMutation(id, expected, next, now, diagnosticId, expectedSourceEnabledRevision)
    suspend fun unresolvedReconciliations(): List<RemoteReconciliationRecord> = remote.unresolvedReconciliations()
    suspend fun unresolvedReconciliationsForSource(sourceId: String, owner: String? = null): List<RemoteReconciliationRecord> = remote.unresolvedReconciliationsForSource(sourceId, owner)
    suspend fun bookReconciliation(sourceId: String, remoteBookId: String, owner: String? = null): RemoteReconciliationRecord? = remote.bookReconciliation(sourceId, remoteBookId, owner)
    suspend fun observeRemoteMutation(record: RemoteReconciliationRecord, now: Instant): Boolean = remote.observeRemoteMutation(record, now)
    suspend fun ensureRemoteMirrorBinding(sourceId: String, sourceName: String, now: Instant = Instant.now()) =
        remote.ensureRemoteMirrorBinding(sourceId, sourceName, now)
    suspend fun saveRemoteMirrorSnapshot(request: RemoteMirrorReplaceRequest) { remote.saveRemoteMirrorSnapshot(request) }
    suspend fun saveRemoteMirrorSnapshotIfSourceCurrent(
        request: RemoteMirrorReplaceRequest,
        expectedVersion: String,
        expectedGeneration: Long,
        expectedCapabilityFingerprint: String,
        expectedSourceEnabledRevision: Long? = null,
        expectedFavoritesPullRevision: Long? = null,
    ): Boolean = remote.saveRemoteMirrorSnapshotIfSourceCurrent(
        request,
        expectedVersion,
        expectedGeneration,
        expectedCapabilityFingerprint,
        expectedSourceEnabledRevision,
        expectedFavoritesPullRevision,
    )

    /** Positive observations merge for the same durable owner until complete membership supersedes them. */
    suspend fun publishProtectedMirror(
        request: RemoteMirrorReplaceRequest,
        authority: ProtectedSourceAuthority,
        observation: ProtectedSourceObservation? = null,
        expectedSourceEnabledRevision: Long? = null,
        expectedFavoritesPullRevision: Long? = null,
        durableOwner: String? = null,
        membershipComplete: Boolean = request.membershipComplete,
        displayAuthority: ProtectedSourceAuthority? = null,
        browserObservation: Boolean = false,
        admission: suspend () -> Unit,
    ) = database.withTransaction {
        require(request.sourceId == authority.sourceId && request.targets.isEmpty())
        require(request.books.all { it.targetId == null })
        require(observation == null || observation.observedAtEpochMilli == request.updatedAt.toEpochMilli())
        require(observation == null || observation.normalizedJson.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024)
        require(displayAuthority == null || displayAuthority.sourceId == authority.sourceId)
        require(!browserObservation || (displayAuthority != null && !membershipComplete))
        admission()
        if (expectedSourceEnabledRevision != null || expectedFavoritesPullRevision != null) {
            val policy = checkNotNull(remote.sourceRemotePolicy(authority.sourceId))
            check(expectedSourceEnabledRevision == null ||
                (policy.sourceEnabled && policy.sourceEnabledRevision == expectedSourceEnabledRevision))
            check(expectedFavoritesPullRevision == null ||
                (policy.favoritesPullEnabled && policy.favoritesPullRevision == expectedFavoritesPullRevision))
        }
        val prior = dao.protectedObservation(authority.sourceId, "favorites")
        val priorDisplay = dao.protectedObservation(authority.sourceId, "favorites-display")
        val sameNativeCredential = prior?.sameCredential(authority) == true
        val sameDisplayCredential = displayAuthority != null && priorDisplay?.sameCredentialCustody(displayAuthority) == true
        val canMerge = displayAuthority == null || sameNativeCredential || sameDisplayCredential ||
            (prior?.accountId != null && prior.accountId == authority.accountId &&
                prior.packageSha256 == authority.packageSha256 && prior.effectiveGrant == authority.effectiveGrantFingerprint)
        val retainedUnobserved = remote.saveRemoteMirrorSnapshot(request.copy(durableOwner = durableOwner, membershipComplete = membershipComplete),
            allowRetainingUnobserved = canMerge)
        // Retained display rows do not inherit a new native COPY lineage (including browser positives).
        val copyAvailable = !browserObservation && (!retainedUnobserved ||
            (sameNativeCredential && priorDisplay?.normalizedJson != "display-only" && priorDisplay?.normalizedJson != "browser"))
        dao.upsertProtectedObservation(authority.observation("favorites", observation?.normalizedJson.orEmpty(), request.updatedAt.toEpochMilli()))
        if (displayAuthority != null) {
            dao.upsertProtectedObservation(displayAuthority.observation("favorites-display",
                when {
                    browserObservation -> "browser"
                    copyAvailable -> "native"
                    else -> "display-only"
                }, request.updatedAt.toEpochMilli()))
        } else {
            dao.deleteProtectedObservationPrefix(authority.sourceId, "favorites-display")
        }
        if (durableOwner != null) {
            if (membershipComplete) {
                dao.deleteProtectedObservationPrefix(authority.sourceId, "favorite-target:$durableOwner:")
            } else if (!browserObservation) {
                request.books.forEach { item ->
                    val identity = item.book.identity as BookIdentity.Remote
                    dao.upsertProtectedObservation(authority.observation(
                        "favorite-target:$durableOwner:${identity.remoteBookId}", "confirmed-add", request.updatedAt.toEpochMilli()))
                }
            }
            val actor = JSONObject().put("durableOwner", durableOwner).put("membershipComplete", membershipComplete).toString()
            dao.upsertProtectedObservation(authority.observation("favorites-actor", actor, request.updatedAt.toEpochMilli()))
        } else {
            dao.deleteProtectedObservationPrefix(authority.sourceId, "favorites-actor")
        }
        admission()
        copyAvailable
    }

    suspend fun protectedMirrorSnapshot(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): RemoteMirrorSnapshot? =
        database.withTransaction {
            admission()
            val result = remote.remoteMirrorSnapshot(authority.sourceId, authority)
            admission()
            result
        }

    /** Favorite metadata revisions/marks share the complete mirror's exact publication owner. */
    suspend fun protectedFavoritesSnapshot(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): Pair<RemoteMirrorSnapshot, ProtectedSourceObservation>? =
        database.withTransaction {
            admission()
            val row = dao.protectedObservation(authority.sourceId, "favorites")?.takeIf { it.ownedBy(authority) }
            val snapshot = row?.let { remote.remoteMirrorSnapshot(authority.sourceId, authority) }
            admission()
            if (row == null || snapshot == null) null
            else snapshot to ProtectedSourceObservation(row.normalizedJson, row.observedAtEpochMilli)
        }

    suspend fun protectedFavoritesMembershipComplete(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): Boolean? =
        database.withTransaction {
            admission()
            val snapshot = dao.protectedObservation(authority.sourceId, "favorites")?.takeIf { it.ownedBy(authority) }
            val actor = dao.protectedObservation(authority.sourceId, "favorites-actor")?.takeIf { it.ownedBy(authority) }
            val complete = if (snapshot == null) null else actor?.normalizedJson?.takeIf { it.startsWith("{") }?.let {
                runCatching { JSONObject(it).getBoolean("membershipComplete") }.getOrDefault(false)
            } ?: true
            admission()
            complete
        }

    suspend fun protectedFavoritesCopyAvailable(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): Boolean =
        database.withTransaction {
            admission()
            val available = dao.protectedObservation(authority.sourceId, "favorites")?.ownedBy(authority) == true &&
                allowsProtectedFavoritesCopy(authority.sourceId)
            admission()
            available
        }

    private suspend fun allowsProtectedFavoritesCopy(sourceId: String): Boolean =
        when (dao.protectedObservation(sourceId, "favorites-display")?.normalizedJson) {
            null, "native" -> true
            else -> false
        }

    /** Revision baseline of the last complete mirror published under the same site credential. */
    suspend fun protectedFavoritesBaseline(authority: ProtectedSourceAuthority, admission: suspend () -> Unit): String? =
        database.withTransaction {
            admission()
            val row = dao.protectedObservation(authority.sourceId, "favorites")?.takeIf { it.sameCredential(authority) }
            admission()
            row?.normalizedJson
        }

    /** Read-only retained content; matching custody never adopts the stored account or live owner. */
    suspend fun retainedProtectedFavoritesSnapshot(
        expected: ProtectedSourceAuthority,
        admission: suspend () -> Unit,
    ): Triple<ProtectedSourceAuthority, RemoteMirrorSnapshot, ProtectedSourceObservation>? = database.withTransaction {
        require(expected.accountId == null)
        admission()
        if (dao.protectedObservation(expected.sourceId, "favorites-display") != null) return@withTransaction null
        val row = dao.protectedObservation(expected.sourceId, "favorites")?.takeIf { it.sameCredentialCustody(expected) }
        val storedAuthority = row?.let { expected.copy(ownerGeneration = it.ownerGeneration, accountId = it.accountId) }
        val snapshot = storedAuthority?.let { remote.remoteMirrorSnapshot(expected.sourceId, it) }
        admission()
        if (row == null || storedAuthority == null || snapshot == null) null
        else Triple(storedAuthority, snapshot, ProtectedSourceObservation(row.normalizedJson, row.observedAtEpochMilli))
    }

    /** Offline display only: the browser credential record is not an account, COPY or mutation lease. */
    suspend fun displayedProtectedFavoritesSnapshot(
        expected: ProtectedSourceAuthority,
        durableOwner: String,
        admission: suspend () -> Unit,
    ): Triple<ProtectedSourceAuthority, RemoteMirrorSnapshot, ProtectedSourceObservation>? = database.withTransaction {
        admission()
        val display = dao.protectedObservation(expected.sourceId, "favorites-display")
            ?.takeIf { it.sameCredentialCustody(expected) } ?: return@withTransaction null
        val row = dao.protectedObservation(expected.sourceId, "favorites") ?: return@withTransaction null
        if (display.observedAtEpochMilli != row.observedAtEpochMilli) return@withTransaction null
        val authority = expected.copy(credentialAuthorityHmac = row.credentialHmac,
            ownerGeneration = row.ownerGeneration, accountId = row.accountId)
        val snapshot = remote.remoteMirrorSnapshot(expected.sourceId, authority, durableOwner) ?: return@withTransaction null
        admission()
        Triple(authority, snapshot, ProtectedSourceObservation(row.normalizedJson, row.observedAtEpochMilli))
    }

    /** Display knowledge only: a later complete snapshot atomically supersedes older target pointers. */
    suspend fun knownFavoriteMembership(
        identity: BookIdentity.Remote,
        durableOwner: String,
        baselineAuthority: ProtectedSourceAuthority? = null,
        displayAuthority: ProtectedSourceAuthority? = null,
        admission: suspend () -> Unit,
    ): Boolean? = database.withTransaction {
        admission()
        val target = dao.protectedObservation(identity.sourceId, "favorite-target:$durableOwner:${identity.remoteBookId}")
        val confirmed = target?.let { dao.reconciliation(it.normalizedJson) }?.takeIf {
            it.sourceId == identity.sourceId && it.remoteBookId == identity.remoteBookId &&
                it.durableOwner == durableOwner && it.state == RemoteReconciliationState.CONFIRMED.name
        }
        val present = when {
            target?.normalizedJson == "confirmed-add" -> true
            target?.normalizedJson == "confirmed-remove" -> false
            confirmed != null && confirmed.operation.equals("ADD", true) -> true
            confirmed != null && confirmed.operation.equals("REMOVE", true) -> false
            else -> {
                val actor = dao.protectedObservation(identity.sourceId, "favorites-actor")
                val snapshot = dao.protectedObservation(identity.sourceId, "favorites")
                if (snapshot == null) {
                    val legacyOwner = dao.protectedObservation(identity.sourceId, "legacy-mirror-owner")?.normalizedJson
                    return@withTransaction if (legacyOwner == durableOwner) {
                        val listed = dao.remoteMirrorContains(identity.sourceId, identity.remoteBookId)
                        admission()
                        listed
                    } else null
                }
                val actorJson = actor?.normalizedJson?.takeIf { it.startsWith("{") }?.let { runCatching { JSONObject(it) }.getOrNull() }
                val actorOwner = actorJson?.optString("durableOwner") ?: actor?.normalizedJson
                val membershipComplete = actorJson?.optBoolean("membershipComplete", true) ?: true
                val display = dao.protectedObservation(identity.sourceId, "favorites-display")
                val matchingDisplay = displayAuthority != null && display?.sameCredentialCustody(displayAuthority) == true
                val owned = actorOwner == durableOwner || actor == null && baselineAuthority != null && snapshot.ownedBy(baselineAuthority)
                if (!owned || display?.normalizedJson == "browser" && !matchingDisplay) null
                else {
                    val listed = dao.remoteMirrorContains(identity.sourceId, identity.remoteBookId)
                    val legacy = if (actor == null) dao.latestConfirmedFavorite(identity.sourceId, identity.remoteBookId, durableOwner) else null
                    // Historical rows have no causal marker. Never choose an older opposite fact by a tied clock.
                    if (legacy != null && legacy.operation.equals("ADD", true) != listed) null
                    else if (listed) true else if (membershipComplete) false else null
                }
            }
        }
        admission()
        present
    }

    /** Rewrites only the owned favorites observation (marks); membership and observation time are unchanged. */
    suspend fun replaceProtectedFavoritesObservation(
        authority: ProtectedSourceAuthority,
        normalizedJson: String,
        admission: suspend () -> Unit,
    ): Boolean = database.withTransaction {
        require(normalizedJson.toByteArray(Charsets.UTF_8).size <= 4 * 1024 * 1024)
        admission()
        val row = dao.protectedObservation(authority.sourceId, "favorites")?.takeIf { it.ownedBy(authority) }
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
        check(dao.protectedObservation(authority.sourceId, "favorites")?.ownedBy(authority) == true)
        val mirrored = remote.remoteMirrorSnapshot(authority.sourceId, authority)?.books.orEmpty()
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
            val row = dao.protectedObservation(authority.sourceId, "history")?.takeIf { it.ownedBy(authority) }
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
        check(dao.protectedObservation(authority.sourceId, "history")?.ownedBy(authority) == true)
        val outcomes = linkedMapOf<BookIdentity.Remote, ProtectedHistoryImportOutcome>()
        var changed = false
        imports.forEach { item ->
            val identity = item.book.identity
            require(identity is BookIdentity.Remote && identity.sourceId == authority.sourceId)
            require(item.locator.document.book == identity)
            val local = progress.progress(identity)
            var outcome = ProtectedHistoryImportOutcome.PRESERVED
            if (item.adopt || local == null && catalog.readerHistoryEntry(identity) == null) {
                catalog.saveBook(item.book)
                changed = true
                val locator = local?.locator?.takeIf { it.document.namesSameDocumentAs(item.locator.document) }
                    ?.copy(capturedAt = item.locator.capturedAt) ?: item.locator
                if (progress.saveProgress(ReadingProgress(identity, locator)) == ProgressWriteResult.APPLIED)
                    outcome = ProtectedHistoryImportOutcome.IMPORTED
            }
            outcomes[identity] = outcome
        }
        admission()
        currentCoroutineContext().ensureActive()
        ProtectedHistoryImportResult(outcomes, changed)
    }

    suspend fun copyProtectedMirror(
        authority: ProtectedSourceAuthority,
        identities: Set<BookIdentity.Remote>,
        admission: suspend () -> Unit,
    ): Int = database.withTransaction {
        admission()
        check(allowsProtectedFavoritesCopy(authority.sourceId)) { "Protected mirror is display-only" }
        val snapshot = remote.remoteMirrorSnapshot(authority.sourceId, authority)
            ?: error("Protected mirror owner retired")
        var added = 0
        snapshot.books.filter { it.book.identity in identities }.forEach {
            if (catalog.addToLibrary(it.book)) added++
        }
        admission()
        added
    }
    suspend fun remoteMirrorBindings(): List<RemoteMirrorBinding> = remote.remoteMirrorBindings()
    suspend fun remoteMirrorSnapshot(sourceId: String, authority: ProtectedSourceAuthority? = null,
        expectedDurableOwner: String? = null): RemoteMirrorSnapshot? = remote.remoteMirrorSnapshot(sourceId, authority, expectedDurableOwner)
    suspend fun updateRemoteMirrorBookTarget(identity: BookIdentity.Remote, targetId: String?, now: Instant = Instant.now()): Boolean =
        remote.updateRemoteMirrorBookTarget(identity, targetId, now)
    suspend fun removeRemoteMirrorBook(identity: BookIdentity.Remote): Boolean = remote.removeRemoteMirrorBook(identity)
    suspend fun upsertRemoteMirrorBook(book: LibraryBook, targetId: String?, now: Instant = Instant.now()) =
        remote.upsertRemoteMirrorBook(book, targetId, now)
    suspend fun remoteMirrorTargetCount(sourceId: String, targetId: String): Int = remote.remoteMirrorTargetCount(sourceId, targetId)

    suspend fun collections(): List<LibraryCollection> = collections.collections()
    suspend fun collectionEntries(collectionId: String, now: Instant = Instant.now()): List<LibraryEntry> =
        collections.collectionEntries(collectionId, now)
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
    ) = collections.createManualCollectionWithMemberships(collection, identities)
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
            catalog.saveBook(merged)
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
    ): Boolean = progress.markChapterCompleted(identity, chapterId, completedAt)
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
