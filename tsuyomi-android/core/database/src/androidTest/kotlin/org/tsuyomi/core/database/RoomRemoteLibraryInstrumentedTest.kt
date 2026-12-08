/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import org.tsuyomi.shared.librarydomain.SourceRemotePolicy
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.RemoteReconciliationState
import org.tsuyomi.shared.librarydomain.RemoteMirrorTargetSnapshot
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.time.Instant
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.shared.model.BookIdentity

@RunWith(AndroidJUnit4::class)
class RoomRemoteLibraryInstrumentedTest {
    private val fixture = RoomLibraryRepositoryInstrumentedTestFixture()
    private val repository get() = fixture.repository
    private val fixtureOwner = "fixture-owner"

    @After
    fun closeDatabase() = fixture.close()

    private fun nativeFavoriteRequest(
        book: LibraryBook,
        authority: ProtectedSourceAuthority,
        operation: String = "ADD",
        startedAt: Instant = Instant.EPOCH,
    ) = RemoteMutationRequest(book, operation = operation, packageDigest = authority.packageSha256,
        packageVersion = "1", capabilitySetFingerprint = authority.effectiveGrantFingerprint,
        registryGeneration = authority.ownerGeneration, startedAt = startedAt, pinLocalBook = false,
        credentialAuthority = if (authority.accountId == null) "f".repeat(64) else authority.credentialAuthorityHmac,
        credentialStorageRevision = authority.credentialRevision, accountId = authority.accountId,
        writeIdentityMode = if (authority.accountId == null) "credential-bound" else "stable-site-account",
        capturedOwnerGeneration = authority.ownerGeneration, durableOwner = authority.durableOwner)

    @Test
    fun partialFavoritesPreserveConfirmedAddsAndDoNotInventAbsence() = runBlocking {
        val sourceId = "fixture.partial-favorites"
        val owner = "private:owner-a"
        val authority = ProtectedSourceAuthority(sourceId, "a".repeat(64), "grant", "b".repeat(64), "revision", 4, owner)
        fun book(id: String) = LibraryBook(BookIdentity.Remote(sourceId, id), id, Instant.EPOCH, Instant.EPOCH)
        val retained = book("retained")
        val observed = book("observed")
        val removed = book("removed")
        val mutation = repository.beginRemoteMutation(nativeFavoriteRequest(retained, authority))
        assertTrue(repository.confirmNativeFavoriteMutation(mutation, retained.identity as BookIdentity.Remote,
            "ADD", accepted = false, now = Instant.EPOCH, displayAuthority = authority) {})
        val remove = repository.beginRemoteMutation(nativeFavoriteRequest(removed, authority, "REMOVE"))
        assertTrue(repository.confirmNativeFavoriteMutation(remove, removed.identity as BookIdentity.Remote,
            "REMOVE", accepted = false, now = Instant.EPOCH, displayAuthority = authority) {})
        val partial = RemoteMirrorReplaceRequest(sourceId, "Source", listOf(RemoteMirrorBookSnapshot(observed, null)),
            emptyList(), Instant.ofEpochSecond(30), owner, membershipComplete = false)
        repository.publishProtectedMirror(partial, authority) {}
        assertEquals(false, repository.protectedFavoritesMembershipComplete(authority) {})
        suspend fun present(id: String) = repository.knownFavoriteMembership(BookIdentity.Remote(sourceId, id), owner, displayAuthority = authority) {}
        assertEquals(true, present("retained"))
        assertEquals(true, present("observed"))
        assertEquals(false, present("removed"))
        assertNull(present("unknown"))
        repository.publishProtectedMirror(partial.copy(books = emptyList()), authority) {}
        assertEquals(true, present("observed"))
        repository.publishProtectedMirror(partial.copy(books = emptyList(), membershipComplete = true), authority) {}
        assertEquals(true, repository.protectedFavoritesMembershipComplete(authority) {})
        assertEquals(false, present("retained"))
        assertEquals(false, present("unknown"))
        assertNull(repository.knownFavoriteMembership(BookIdentity.Remote(sourceId, "retained"), "private:owner-b") {})
    }

    @Test
    fun partialProtectedMirrorMergesSameActorAndPreservesOtherOwners() = runBlocking {
        val sourceId = "fixture.partial-mirror"
        val owner = "private:owner-a"
        val authority = ProtectedSourceAuthority(sourceId, "a".repeat(64), "grant", "b".repeat(64), "revision", 4, owner)
        fun book(id: String, title: String = id) = LibraryBook(BookIdentity.Remote(sourceId, id), title, Instant.EPOCH, Instant.EPOCH)
        fun request(vararg books: LibraryBook, complete: Boolean = true) = RemoteMirrorReplaceRequest(sourceId, "Source",
            books.map { RemoteMirrorBookSnapshot(it, null) }, emptyList(), Instant.EPOCH, owner, membershipComplete = complete)
        suspend fun mirrored(actor: ProtectedSourceAuthority = authority) =
            requireNotNull(repository.protectedMirrorSnapshot(actor) {}).books.associateBy { it.book.identity }
        val retained = book("retained")
        val observed = book("observed")
        val added = book("added")
        repository.publishProtectedMirror(request(retained, observed), authority) {}
        val refreshed = observed.copy(title = "Refreshed positive observation")
        assertFalse(repository.publishProtectedMirror(request(refreshed, added, complete = false), authority) {})
        assertEquals(setOf(retained.identity, observed.identity, added.identity), mirrored().keys)
        assertEquals(refreshed.title, mirrored().getValue(observed.identity).book.title)
        repository.publishProtectedMirror(request(complete = false), authority) {}
        assertEquals(setOf(retained.identity, observed.identity, added.identity), mirrored().keys)
        repository.publishProtectedMirror(request(refreshed), authority) {}
        assertEquals(setOf(observed.identity), mirrored().keys)
        val nextActor = book("other-actor")
        val actorB = authority.copy(durableOwner = "private:owner-b")
        repository.publishProtectedMirror(request(nextActor, complete = false).copy(durableOwner = actorB.durableOwner), actorB) {}
        assertEquals(setOf(nextActor.identity), mirrored(actorB).keys)
        assertEquals(setOf(observed.identity), mirrored().keys)
    }

    @Test
    fun partialLegacyMirrorMergesOnlyKnownSameOwnerAndCompleteSyncRemovesUnobservedBooks() = runBlocking {
        val sourceId = "fixture.partial-legacy-mirror"
        val owner = "private:owner-a"
        fun book(id: String) = LibraryBook(BookIdentity.Remote(sourceId, id), id, Instant.EPOCH, Instant.EPOCH)
        val retained = book("retained")
        val observed = book("observed")
        val folder = RemoteMirrorTargetSnapshot(sourceId, "existing-target", "Account A folder", null, "folder", false, 0)
        val initial = RemoteMirrorReplaceRequest(sourceId, "Source", listOf(RemoteMirrorBookSnapshot(retained, folder.targetId)),
            listOf(folder), Instant.EPOCH, durableOwner = owner)
        repository.saveRemoteMirrorSnapshot(initial)
        val partial = initial.copy(books = listOf(RemoteMirrorBookSnapshot(observed, "new-target")), targets = emptyList(), membershipComplete = false)
        repository.saveRemoteMirrorSnapshot(partial)
        val merged = requireNotNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = owner))
        assertEquals(setOf(retained.identity, observed.identity), merged.books.map { it.book.identity }.toSet())
        assertEquals("new-target", merged.books.single { it.book.identity == observed.identity }.targetId)
        assertEquals(listOf(folder), merged.targets)
        repository.saveRemoteMirrorSnapshot(partial.copy(membershipComplete = true))
        assertEquals(listOf(observed.identity), repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = owner)?.books?.map { it.book.identity })
        repository.saveRemoteMirrorSnapshot(initial.copy(books = listOf(RemoteMirrorBookSnapshot(retained, null)),
            targets = emptyList(), durableOwner = "private:owner-b", membershipComplete = false))
        assertEquals(listOf(observed.identity), repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = owner)?.books?.map { it.book.identity })
        assertEquals(listOf(retained.identity), repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-b")?.books?.map { it.book.identity })
        assertTrue(requireNotNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-b")).targets.isEmpty())
    }

    @Test
    fun staleAlignmentHidesRetainedSnapshotUntilCompleteSameOwnerSyncAndOtherOwnerRemainsIndependent() = runBlocking {
        val sourceId = "fixture.legacy-owner"
        val policy = SourceRemotePolicy(sourceId, "publisher", "grant", "https://example.invalid")
        repository.saveSourceRemotePolicy(policy)
        repository.setSourceAvailability(sourceId, "1", true, 4)
        val book = LibraryBook(BookIdentity.Remote(sourceId, "account-a-book"), "A", Instant.EPOCH, Instant.EPOCH)
        val request = RemoteMirrorReplaceRequest(sourceId, "Source", listOf(RemoteMirrorBookSnapshot(book, null)),
            emptyList(), Instant.EPOCH, durableOwner = "private:owner-a")
        suspend fun publish(value: RemoteMirrorReplaceRequest, era: String) =
            repository.saveRemoteMirrorSnapshotIfSourceCurrent(value, "1", 4, "grant", mirrorAlignment = era) {}
        val ownerA = request.durableOwner
        val ownerB = "private:owner-b"
        assertTrue(publish(request, "era-a"))
        assertEquals(book.identity, repository.remoteMirrorSnapshot(sourceId, ownerA, "era-a")?.books?.single()?.book?.identity)
        assertNull(repository.remoteMirrorSnapshot(sourceId, ownerA, "era-new"))
        assertFalse(publish(request.copy(membershipComplete = false), "era-new"))
        assertNull(repository.remoteMirrorSnapshot(sourceId, ownerA, "era-new"))
        assertTrue(publish(request.copy(books = emptyList(), durableOwner = ownerB), "era-b"))
        val empty = requireNotNull(repository.remoteMirrorSnapshot(sourceId, ownerB, "era-b"))
        assertTrue(empty.membershipComplete && empty.books.isEmpty())
        assertEquals(listOf(sourceId), repository.remoteMirrorBindings(mapOf(sourceId to ReadableMirrorOwner(ownerB, "era-b"))).map { it.sourceId })
        assertTrue(repository.remoteMirrorBindings(mapOf(sourceId to ReadableMirrorOwner(ownerA, "era-new"))).isEmpty())
        assertTrue(publish(request, "era-new"))
        assertNull(repository.remoteMirrorSnapshot(sourceId, ownerA, "era-a"))
        assertEquals(book.identity, repository.remoteMirrorSnapshot(sourceId, ownerA, "era-new")?.books?.single()?.book?.identity)
        assertTrue(requireNotNull(repository.remoteMirrorSnapshot(sourceId, ownerB, "era-b")).books.isEmpty())
    }

    @Test
    fun signerRoomStepRekeysOnlyExactOwnerAndRetiresRecordedRevisions() = runBlocking {
        val source = "fixture.signer-transfer"
        val oldOwner = "a".repeat(64)
        val newOwner = "b".repeat(64)
        val dormantOwner = "c".repeat(64)
        val packageDigest = "d".repeat(64)
        val partition = "private-transfer-era"
        val alignment = java.security.MessageDigest.getInstance("SHA-256")
            .digest("source-mirror-alignment-v1\u0000$partition".encodeToByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        fun book(id: String) = LibraryBook(BookIdentity.Remote(source, id), id, Instant.EPOCH, Instant.EPOCH)
        fun snapshot(owner: String, book: LibraryBook) = RemoteMirrorReplaceRequest(source, "Source",
            listOf(RemoteMirrorBookSnapshot(book, "folder")),
            listOf(RemoteMirrorTargetSnapshot(source, "folder", "Folder", updatedAtEpochSecond = 10)),
            Instant.ofEpochSecond(10), owner)
        val original = book("original")
        val dormant = book("dormant")
        repository.saveRemoteMirrorSnapshot(snapshot(oldOwner, original))
        repository.saveRemoteMirrorSnapshot(snapshot(dormantOwner, dormant))
        val pending = repository.beginRemoteMutation(RemoteMutationRequest(book("pending"), packageDigest = packageDigest,
            packageVersion = "1", capabilitySetFingerprint = "grant", registryGeneration = 1,
            startedAt = Instant.EPOCH, pinLocalBook = false, durableOwner = oldOwner))
        val inFlight = repository.beginRemoteMutation(RemoteMutationRequest(book("flight"), packageDigest = packageDigest,
            packageVersion = "1", capabilitySetFingerprint = "grant", registryGeneration = 1,
            startedAt = Instant.EPOCH, pinLocalBook = false, durableOwner = oldOwner))
        assertTrue(repository.transitionRemoteMutation(inFlight, RemoteReconciliationState.PENDING_USER_ACTION,
            RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH))
        repeat(2) { repository.transferSignerMirror(source, oldOwner, newOwner, partition, fromLegacySession = true) }

        assertNull(repository.remoteMirrorSnapshot(source, oldOwner))
        val moved = requireNotNull(repository.remoteMirrorSnapshot(source, newOwner, alignment))
        assertTrue(moved.membershipComplete)
        assertEquals(original.identity, moved.books.single().book.identity)
        assertEquals(10L, moved.books.single().firstObservedAtEpochSecond)
        assertEquals("folder", moved.targets.single().targetId)
        assertEquals(dormant.identity, repository.remoteMirrorSnapshot(source, dormantOwner)?.books?.single()?.book?.identity)
        val dao = fixture.database.libraryDao()
        assertEquals(newOwner, dao.reconciliation(pending)?.durableOwner)
        assertEquals(RemoteReconciliationState.CANCELLED.name, dao.reconciliation(pending)?.state)
        assertEquals(1L, dao.reconciliation(pending)?.revision)
        assertEquals(RemoteReconciliationState.UNRESOLVED.name, dao.reconciliation(inFlight)?.state)
        assertEquals(2L, dao.reconciliation(inFlight)?.revision)
        assertFalse(repository.transitionRemoteMutation(pending, RemoteReconciliationState.PENDING_USER_ACTION,
            RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH))
        val retiredAuthority = ProtectedSourceAuthority(source, packageDigest, "grant", "e".repeat(64), "revision", 1, oldOwner)
        assertFalse(repository.confirmNativeFavoriteMutation(inFlight, book("flight").identity as BookIdentity.Remote,
            "ADD", true, Instant.EPOCH, retiredAuthority) {})
    }

    @Test
    fun signerRoomStepQuarantinesConflictsAndDoesNotAlignJournaledSnapshots() = runBlocking {
        val source = "fixture.signer-conflict"
        val oldOwner = "a".repeat(64)
        val newOwner = "b".repeat(64)
        val thirdOwner = "c".repeat(64)
        val packageDigest = "d".repeat(64)
        val partition = "partition"
        fun snapshot(owner: String, id: String) = RemoteMirrorReplaceRequest(source, "Source",
            listOf(RemoteMirrorBookSnapshot(LibraryBook(BookIdentity.Remote(source, id), id, Instant.EPOCH, Instant.EPOCH), null)),
            emptyList(), Instant.EPOCH, owner)
        val original = snapshot(oldOwner, "original")
        val destination = snapshot(newOwner, "destination")
        repository.saveRemoteMirrorSnapshot(original, "expired-era")
        repository.saveRemoteMirrorSnapshot(destination, "destination-era")
        repository.transferSignerMirror(source, oldOwner, newOwner, partition, fromLegacySession = false)
        val dao = fixture.database.libraryDao()
        assertNull(repository.remoteMirrorSnapshot(source, oldOwner, "expired-era"))
        assertNull(repository.remoteMirrorSnapshot(source, newOwner, "destination-era"))
        assertEquals(listOf("destination"), dao.remoteMirrorItems(source, newOwner).map { it.remoteBookId })
        assertTrue(runCatching {
            repository.saveRemoteMirrorSnapshot(destination.copy(membershipComplete = false), "new-era")
        }.isFailure)
        repository.saveRemoteMirrorSnapshot(destination.copy(books = emptyList()), "new-era")
        assertTrue(requireNotNull(repository.remoteMirrorSnapshot(source, newOwner, "new-era")).books.isEmpty())

        repository.saveRemoteMirrorSnapshot(original, "expired-era")
        repository.transferSignerMirror(source, oldOwner, thirdOwner, partition, fromLegacySession = false)
        assertNull(repository.remoteMirrorSnapshot(source, thirdOwner, "new-era"))
        assertEquals("expired-era", dao.remoteMirrorBinding(source, thirdOwner)?.mirrorAlignment)
    }

    @Test
    fun durableOwnerScopesConflictsLatestAndRecoveryWhileUnknownHistoryStaysUnknown() = runBlocking {
        val identity = BookIdentity.Remote("fixture.durable-owner", "book")
        val book = LibraryBook(identity, "Retained", Instant.EPOCH, Instant.EPOCH)
        fun request(owner: String, digest: String = "package-a") = RemoteMutationRequest(book,
            packageDigest = digest, packageVersion = "1", capabilitySetFingerprint = "grant-$digest",
            registryGeneration = 4, startedAt = Instant.EPOCH, durableOwner = owner)
        suspend fun unresolved(owner: String): org.tsuyomi.shared.librarydomain.RemoteReconciliationRecord {
            val id = repository.beginRemoteMutation(request(owner))
            assertTrue(repository.transitionRemoteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH))
            assertTrue(repository.transitionRemoteMutation(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(1)))
            return requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, owner))
        }
        assertTrue(runCatching { request(LEGACY_UNOWNED_MIRROR_OWNER) }.isFailure)
        val actorA = unresolved("publisher-a/account-42")
        val actorB = unresolved("publisher-a/account-99")
        assertNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, LEGACY_UNOWNED_MIRROR_OWNER))
        val ownerA = requireNotNull(actorA.durableOwner)
        val ownerB = requireNotNull(actorB.durableOwner)
        assertEquals(listOf(actorA.id), repository.unresolvedReconciliationsForSource(identity.sourceId, ownerA).map { it.id })
        assertTrue(runCatching { repository.beginRemoteMutation(request(ownerA, "compatible-new-package")) }.isFailure)
        assertTrue(!repository.observeRemoteMutation(actorA.copy(revision = actorA.revision - 1), Instant.ofEpochSecond(2)))
        assertTrue(!repository.observeRemoteMutation(actorA.copy(durableOwner = actorB.durableOwner), Instant.ofEpochSecond(2)))
        assertTrue(repository.observeRemoteMutation(actorA, Instant.ofEpochSecond(2)))
        assertTrue(!repository.observeRemoteMutation(actorA, Instant.ofEpochSecond(2)))
        val observed = requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, ownerA))
        assertEquals(RemoteReconciliationState.CURRENT_STATE_OBSERVED, observed.state)
        assertEquals("prior-outcome-unknown", observed.diagnosticId)
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId, ownerB)?.state)
        val next = repository.beginRemoteMutation(request(ownerA, "compatible-new-package"))
        val beforeAcceptance = requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, ownerA))
        assertTrue(!repository.observeRemoteMutation(beforeAcceptance, Instant.ofEpochSecond(2)))
        assertTrue(repository.transitionRemoteMutation(next, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH))
        assertTrue(!repository.observeRemoteMutation(beforeAcceptance, Instant.ofEpochSecond(2)))
        assertTrue(repository.transitionRemoteMutation(next, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH))
        assertTrue(!repository.observeRemoteMutation(beforeAcceptance.copy(state = RemoteReconciliationState.UNRESOLVED), Instant.ofEpochSecond(2)))
    }

    @Test
    fun catalogAndMirrorPreservePurposeWhenTheSameCoverUrlChangesPurpose() = runBlocking {
        val sourceId = "fixture.cover-purpose"
        repository.saveSourceRemotePolicy(SourceRemotePolicy(sourceId, "publisher", "grant", "https://example.invalid"))
        val base = LibraryBook(BookIdentity.Remote(sourceId, "book"), "Cover", Instant.EPOCH, Instant.EPOCH,
            coverUrl = "https://images.example.org/cover.png")
        for (purpose in org.tsuyomi.shared.sourcecontract.MediaPurpose.entries) {
            val book = base.copy(coverPurpose = purpose)
            repository.saveBook(book)
            assertEquals(purpose, requireNotNull(repository.book(book.identity)).coverPurpose)
            repository.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(sourceId, "Source",
                listOf(RemoteMirrorBookSnapshot(book, null)), emptyList(), Instant.EPOCH, fixtureOwner))
            assertEquals(purpose, requireNotNull(repository.remoteMirrorSnapshot(sourceId, fixtureOwner)).books.single().book.coverPurpose)
        }
    }

    @Test
    fun durableAcceptanceRequiresCurrentSourceOptionsButPreservesSettlement() = runBlocking {
        listOf("add", "remove", "move", "native").forEach { kind ->
            val sourceId = "fixture.options.$kind"
            val policy = SourceRemotePolicy(sourceId, "publisher", "grant", "https://example.invalid")
            repository.saveSourceRemotePolicy(policy)
            val identity = BookIdentity.Remote(sourceId, "pending")
            val request = RemoteMutationRequest(
                book = LibraryBook(identity, "Pending $kind", Instant.EPOCH, Instant.EPOCH),
                operation = if (kind == "native") "ADD" else kind.uppercase(),
                packageDigest = "package", packageVersion = "1", capabilitySetFingerprint = "grant", registryGeneration = 4,
                startedAt = Instant.EPOCH, pinLocalBook = kind != "native",
                credentialAuthority = if (kind == "native") "a".repeat(64) else null,
                durableOwner = fixtureOwner,
            )
            val id = if (kind == "add") repository.beginRemoteAdd(request) else repository.beginRemoteMutation(request)
            suspend fun transition(expected: RemoteReconciliationState, next: RemoteReconciliationState, revision: Long? = null): Boolean =
                when (kind) {
                    "add" -> repository.transitionRemoteAdd(id, expected, next, Instant.ofEpochSecond(10),
                        expectedSourceEnabledRevision = revision)
                    "native" -> repository.transitionNativeFavoriteMutation(id, expected, next, Instant.ofEpochSecond(10),
                        expectedSourceEnabledRevision = revision) {}
                    else -> repository.transitionRemoteMutation(id, expected, next, Instant.ofEpochSecond(10),
                        expectedSourceEnabledRevision = revision)
                }

            repository.setSourceEnabled(sourceId, false)
            assertTrue(!transition(RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, 0))
            assertEquals(RemoteReconciliationState.PENDING_USER_ACTION, repository.bookReconciliation(sourceId, identity.remoteBookId, fixtureOwner)?.state)
            repository.setSourceEnabled(sourceId, true)
            assertTrue(!transition(RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, 0))
            assertEquals(RemoteReconciliationState.PENDING_USER_ACTION, repository.bookReconciliation(sourceId, identity.remoteBookId, fixtureOwner)?.state)
            repository.setFavoritesPullEnabled(sourceId, false)
            assertTrue(transition(RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, 2))
            repository.setSourceEnabled(sourceId, false)
            val stoppedPolicy = requireNotNull(repository.sourceRemotePolicy(sourceId))
            assertTrue(transition(RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED))
            assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(sourceId, identity.remoteBookId, fixtureOwner)?.state)
            assertEquals(stoppedPolicy, repository.sourceRemotePolicy(sourceId))
            assertTrue(!stoppedPolicy.sourceEnabled && !stoppedPolicy.favoritesPullEnabled)
            assertEquals(3L, stoppedPolicy.sourceEnabledRevision)
            assertEquals(1L, stoppedPolicy.favoritesPullRevision)
        }
    }

    @Test
    fun sourceOptionsDefaultOnAndUnknownSettersDoNotCreatePolicies() = runBlocking {
        assertNull(repository.setSourceEnabled("missing", false))
        assertNull(repository.setFavoritesPullEnabled("missing", false))
        assertNull(repository.sourceRemotePolicy("missing"))
        val policy = SourceRemotePolicy("fixture.options", "publisher", "grant", "https://example.invalid")
        repository.saveSourceRemotePolicy(policy)
        assertEquals(policy, repository.sourceRemotePolicy(policy.sourceId))
        assertTrue(policy.sourceEnabled)
        assertTrue(policy.favoritesPullEnabled)
        assertEquals(0L, policy.sourceEnabledRevision)
        assertEquals(0L, policy.favoritesPullRevision)
    }

    @Test
    fun sourceOptionRevisionsChangeIndependentlyOnlyOnValueTransitions() = runBlocking {
        val initial = SourceRemotePolicy("fixture.options", "publisher", "grant", "https://example.invalid")
        repository.saveSourceRemotePolicy(initial)
        assertEquals(initial, repository.setSourceEnabled(initial.sourceId, true))
        assertEquals(initial, repository.setFavoritesPullEnabled(initial.sourceId, true))
        val sourceOff = initial.copy(sourceEnabled = false, sourceEnabledRevision = 1)
        assertEquals(sourceOff, repository.setSourceEnabled(initial.sourceId, false))
        assertEquals(sourceOff, repository.setSourceEnabled(initial.sourceId, false))
        val bothOff = sourceOff.copy(favoritesPullEnabled = false, favoritesPullRevision = 1)
        assertEquals(bothOff, repository.setFavoritesPullEnabled(initial.sourceId, false))
        assertEquals(bothOff, repository.setFavoritesPullEnabled(initial.sourceId, false))
        val sourceOn = bothOff.copy(sourceEnabled = true, sourceEnabledRevision = 2)
        assertEquals(sourceOn, repository.setSourceEnabled(initial.sourceId, true))
        val bothOn = sourceOn.copy(favoritesPullEnabled = true, favoritesPullRevision = 2)
        assertEquals(bothOn, repository.setFavoritesPullEnabled(initial.sourceId, true))
        assertEquals(bothOn, repository.sourceRemotePolicy(initial.sourceId))
    }

    @Test
    fun staleFullPolicyAndConcurrentOptionWritesPreserveLatestUserChoices() = runBlocking {
        val initial = SourceRemotePolicy("fixture.options", "publisher", "grant", "https://example.invalid")
        val other = initial.copy(sourceId = "fixture.other")
        repository.saveSourceRemotePolicy(initial)
        repository.saveSourceRemotePolicy(other)
        val updatedWritePolicy = initial.copy(capabilitySetFingerprint = "replacement-grant")
        concurrently(
            { repository.setSourceEnabled(initial.sourceId, false) },
            { repository.setFavoritesPullEnabled(initial.sourceId, false) },
            { repository.saveSourceRemotePolicy(updatedWritePolicy) },
        )
        val disabled = updatedWritePolicy.copy(sourceEnabled = false, favoritesPullEnabled = false,
            sourceEnabledRevision = 1, favoritesPullRevision = 1)
        assertEquals(disabled, repository.sourceRemotePolicy(initial.sourceId))
        assertEquals(other, repository.sourceRemotePolicy(other.sourceId))

        repository.setSourceEnabled(initial.sourceId, true)
        repository.setFavoritesPullEnabled(initial.sourceId, true)
        val replacementPackage = initial.copy(trustedPublisherFingerprint = "new-publisher",
            capabilitySetFingerprint = "replacement-grant", approvedOrigin = "https://replacement.invalid")
        repository.saveSourceRemotePolicy(replacementPackage)
        val reenabled = replacementPackage.copy(sourceEnabledRevision = 2, favoritesPullRevision = 2)
        assertEquals(reenabled, repository.sourceRemotePolicy(initial.sourceId))
    }

    @Test
    fun sourceSynchronizationRetainsSourceOptionsWithoutOperationReceipts() = runBlocking {
        val initial = SourceRemotePolicy("fixture.sync", "publisher", "complete-grant", "https://example.invalid")
        val fresh = repository.synchronizeSourceRemotePolicy(initial.sourceId, initial.trustedPublisherFingerprint,
            initial.capabilitySetFingerprint, initial.approvedOrigin)
        assertEquals(initial, fresh)
        assertEquals(fresh, repository.sourceRemotePolicy(initial.sourceId))
        val other = initial.copy(sourceId = "fixture.other")
        repository.saveSourceRemotePolicy(other)
        repository.setSourceEnabled(initial.sourceId, false)
        repository.setSourceEnabled(initial.sourceId, true)
        repository.setSourceEnabled(initial.sourceId, false)
        repository.setFavoritesPullEnabled(initial.sourceId, false)
        val expected = initial.copy(sourceEnabled = false, favoritesPullEnabled = false,
            sourceEnabledRevision = 3, favoritesPullRevision = 1)
        val synchronized = repository.synchronizeSourceRemotePolicy(initial.sourceId, initial.trustedPublisherFingerprint,
            initial.capabilitySetFingerprint, initial.approvedOrigin)
        assertEquals(expected, synchronized)
        assertEquals(expected, repository.sourceRemotePolicy(initial.sourceId))
        assertEquals(other, repository.sourceRemotePolicy(other.sourceId))

        val reenabled = requireNotNull(repository.setSourceEnabled(initial.sourceId, true))
        assertEquals(reenabled, repository.sourceRemotePolicy(initial.sourceId))
        // A returned projection describes its own transaction, not a later option change.
        assertEquals(expected, synchronized)
        assertEquals(reenabled, repository.synchronizeSourceRemotePolicy(initial.sourceId, initial.trustedPublisherFingerprint,
            initial.capabilitySetFingerprint, initial.approvedOrigin))
    }

    @Test
    fun sourceSynchronizationPreservesOptionsForChangedAuthority() = runBlocking {
        val initial = SourceRemotePolicy("fixture.sync", "publisher", "complete-grant", "https://example.invalid",
            sourceEnabled = false, favoritesPullEnabled = false, sourceEnabledRevision = 2, favoritesPullRevision = 4)
        for ((publisher, grant) in listOf(
            "replacement-publisher" to initial.capabilitySetFingerprint,
            initial.trustedPublisherFingerprint to "replacement-complete-grant",
        )) {
            // Explicit generic replacement remains distinct from package synchronization.
            repository.saveSourceRemotePolicy(initial)
            assertEquals(initial, repository.sourceRemotePolicy(initial.sourceId))
            val expected = initial.copy(trustedPublisherFingerprint = publisher, capabilitySetFingerprint = grant)
            val synchronized = repository.synchronizeSourceRemotePolicy(initial.sourceId, publisher, grant,
                initial.approvedOrigin)
            assertEquals(expected, synchronized)
            assertEquals(expected, repository.sourceRemotePolicy(initial.sourceId))
        }
    }


    @Test
    fun sourceOptionsSurviveDatabaseRecreationWithoutChangingLocalDataOrGrants() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "source-options-${UUID.randomUUID()}"
        val policy = SourceRemotePolicy("fixture.options", "publisher", "grant", "https://example.invalid")
        val book = LibraryBook(BookIdentity.Remote(policy.sourceId, "retained"), "Retained", Instant.EPOCH, Instant.EPOCH)
        val reading = progress(book.identity, "chapter-1", 7, 0.5, Instant.ofEpochSecond(10))
        val actor = "private:fixture-retained"
        val display = ProtectedSourceAuthority(policy.sourceId, "a".repeat(64), "grant", "b".repeat(64), "saved-custody", 1, actor)
        val native = display.copy(credentialAuthorityHmac = "c".repeat(64))
        val rotatedNative = display.copy(credentialAuthorityHmac = "e".repeat(64), ownerGeneration = 2)
        val browser = display.copy(credentialAuthorityHmac = "d".repeat(64))
        val observed = book.copy(identity = BookIdentity.Remote(policy.sourceId, "browser-positive"), title = "Browser observation")
        val nativePositive = book.copy(identity = BookIdentity.Remote(policy.sourceId, "native-positive"), title = "Native observation")
        val nativeSnapshot = RemoteMirrorReplaceRequest(policy.sourceId, "Retained source",
            listOf(RemoteMirrorBookSnapshot(book, null)), emptyList(), Instant.ofEpochSecond(20), actor)
        var opened: TsuyomiDatabase? = null
        try {
            val initial = Room.databaseBuilder(context, TsuyomiDatabase::class.java, databaseName).build()
            opened = initial
            RoomLibraryRepository(initial).apply {
                saveSourceRemotePolicy(policy)
                saveSourceRemotePolicy(policy.copy(sourceId = "fixture.other"))
                setSourceAvailability(policy.sourceId, "1", true, 4)
                addToLibrary(book)
                saveProgress(reading)
                publishProtectedMirror(nativeSnapshot, native, displayAuthority = display) {}
                val partialNative = nativeSnapshot.copy(books = listOf(RemoteMirrorBookSnapshot(nativePositive, null)),
                    updatedAt = Instant.ofEpochSecond(25), membershipComplete = false)
                assertFalse(publishProtectedMirror(partialNative, rotatedNative, displayAuthority = display) {})
                assertEquals(setOf(book.identity, nativePositive.identity),
                    requireNotNull(displayedProtectedFavoritesSnapshot(display) {}).second.books.map { it.book.identity }.toSet())
                assertNull(protectedFavoritesSnapshot(native) {})
                assertFalse(protectedFavoritesCopyAvailable(rotatedNative) {})
                publishProtectedMirror(nativeSnapshot.copy(books = listOf(RemoteMirrorBookSnapshot(observed, null)),
                    updatedAt = Instant.ofEpochSecond(30), membershipComplete = false), browser,
                    displayAuthority = display, browserObservation = true) {}
                setSourceEnabled(policy.sourceId, false)
                setFavoritesPullEnabled(policy.sourceId, false)
            }
            initial.close()
            opened = null
            val recreated = Room.databaseBuilder(context, TsuyomiDatabase::class.java, databaseName).build()
            opened = recreated
            val restored = RoomLibraryRepository(recreated)
            assertEquals(policy.copy(sourceEnabled = false, favoritesPullEnabled = false,
                sourceEnabledRevision = 1, favoritesPullRevision = 1), restored.sourceRemotePolicy(policy.sourceId))
            assertEquals(policy.copy(sourceId = "fixture.other"), restored.sourceRemotePolicy("fixture.other"))
            assertTrue(requireNotNull(restored.sourceAvailability(policy.sourceId)).available)
            assertEquals(4L, restored.sourceAvailability(policy.sourceId)?.generation)
            assertTrue(requireNotNull(restored.libraryEntry(book.identity)).localMembership)
            assertEquals(reading, restored.progress(book.identity))
            val reopened = requireNotNull(restored.displayedProtectedFavoritesSnapshot(display.copy(ownerGeneration = 99)) {})
            assertEquals(setOf(book.identity, nativePositive.identity, observed.identity), reopened.second.books.map { it.book.identity }.toSet())
            assertNull(restored.displayedProtectedFavoritesSnapshot(display.copy(credentialRevision = "other-actor")) {})
            assertNull(restored.displayedProtectedFavoritesSnapshot(display.copy(durableOwner = "private:other")) {})
            assertNull(restored.protectedFavoritesSnapshot(native) {})
            assertNull(restored.remoteMirrorSnapshot(policy.sourceId, actor))
            assertEquals(false, restored.protectedFavoritesMembershipComplete(browser) {})
            assertFalse(restored.protectedFavoritesCopyAvailable(browser) {})
            assertTrue(runCatching { restored.copyProtectedMirror(browser, setOf(observed.identity as BookIdentity.Remote)) {} }.isFailure)
            assertEquals(true, restored.knownFavoriteMembership(observed.identity as BookIdentity.Remote, actor, displayAuthority = display) {})
            assertNull(restored.knownFavoriteMembership(observed.identity as BookIdentity.Remote, actor) {})
            assertNull(restored.libraryEntry(observed.identity))
        } finally {
            opened?.close()
            context.deleteDatabase(databaseName)
        }
    }

    @Test
    fun mirrorPublicationChecksCapturedOptionsAtomicallyWithoutFencingWriteSettlement() = runBlocking {
        val policy = SourceRemotePolicy("fixture.options", "publisher", "grant", "https://example.invalid")
        repository.saveSourceRemotePolicy(policy)
        repository.setSourceAvailability(policy.sourceId, "1", true, 4)
        val retained = LibraryBook(BookIdentity.Remote(policy.sourceId, "retained"), "Retained", Instant.EPOCH, Instant.EPOCH)
        val late = retained.copy(identity = BookIdentity.Remote(policy.sourceId, "late"), title = "Late")
        val initial = RemoteMirrorReplaceRequest(policy.sourceId, "Source", listOf(RemoteMirrorBookSnapshot(retained, null)), emptyList(), Instant.EPOCH, fixtureOwner)
        repository.saveRemoteMirrorSnapshot(initial)
        val replacement = initial.copy(books = listOf(RemoteMirrorBookSnapshot(late, null)))
        suspend fun publish(sourceRevision: Long?, pullRevision: Long?) = repository.saveRemoteMirrorSnapshotIfSourceCurrent(
            replacement, "1", 4, "grant", sourceRevision, pullRevision) {}
        repository.setFavoritesPullEnabled(policy.sourceId, false)
        assertTrue(!publish(0, 0))
        repository.setFavoritesPullEnabled(policy.sourceId, true)
        assertTrue(!publish(0, 0))
        assertEquals(listOf(retained.identity), repository.remoteMirrorSnapshot(policy.sourceId, fixtureOwner)?.books?.map { it.book.identity })
        assertNull(repository.book(late.identity))
        repository.setFavoritesPullEnabled(policy.sourceId, false)
        assertTrue(publish(0, null))
        repository.setSourceEnabled(policy.sourceId, false)
        assertTrue(!publish(0, null))
        repository.setSourceEnabled(policy.sourceId, true)
        assertTrue(!publish(0, null))
        assertTrue(publish(2, null))
        repository.setSourceEnabled(policy.sourceId, false)
        assertTrue(publish(null, null))
    }

    @Test
    fun localCopyRequiresCompleteAlignedMembershipAndAnExactSelection() = runBlocking {
        val sourceId = "org.tsuyomi.wenku8"
        val identity = BookIdentity.Remote(sourceId, "remote-42")
        val book = LibraryBook(identity, "远程收藏", Instant.EPOCH, Instant.EPOCH)
        val partial = RemoteMirrorReplaceRequest(sourceId, "Source", listOf(RemoteMirrorBookSnapshot(book, null)),
            emptyList(), Instant.EPOCH, fixtureOwner, membershipComplete = false)
        repository.saveRemoteMirrorSnapshot(partial, "era")
        suspend fun copy(owner: String = fixtureOwner, era: String = "era", selected: Set<BookIdentity.Remote> = setOf(identity),
            admission: suspend () -> Unit = {},
        ) = repository.copyRemoteMirrorToLocal(sourceId, owner, era, selected, admission)

        assertNull(copy())
        repository.saveRemoteMirrorSnapshot(partial.copy(membershipComplete = true), "era")
        assertNull(copy(owner = "other-owner"))
        assertNull(copy(era = "retired-era"))
        assertNull(copy(selected = setOf(identity, identity.copy(remoteBookId = "not-listed"))))
        var admissions = 0
        assertTrue(runCatching { copy { check(++admissions == 1) } }.isFailure)
        assertNull(repository.libraryEntry(identity))
        assertEquals(1, copy())
        assertTrue(requireNotNull(repository.libraryEntry(identity)).localMembership)
    }

    @Test
    fun remoteAddTransitionNeverTreatsPostAcceptanceFailureAsSafeCancellation() = runBlocking {
        val identity = BookIdentity.Remote("org.tsuyomi.wenku8", "add-42")
        val id = repository.beginRemoteAdd(
            RemoteAddRequest(
                book = LibraryBook(identity, "待同步", Instant.EPOCH, Instant.EPOCH),
                packageDigest = "digest",
                packageVersion = "0.2.0",
                capabilitySetFingerprint = "capability",
                registryGeneration = 2,
                startedAt = Instant.EPOCH,
                durableOwner = fixtureOwner,
            ),
        )

        assertTrue(repository.transitionRemoteAdd(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(1)))
        assertTrue(repository.transitionRemoteAdd(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))
        val illegalCancellation = runCatching {
            repository.transitionRemoteAdd(id, RemoteReconciliationState.UNRESOLVED, RemoteReconciliationState.CANCELLED, Instant.EPOCH.plusSeconds(3))
        }
        assertTrue(illegalCancellation.isFailure)
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId, fixtureOwner)?.state)
    }

    @Test
    fun independentlyConfirmedNativeAddRetryDoesNotSettlePriorAttempt() = runBlocking {
        val identity = BookIdentity.Remote("org.tsuyomi.wenku8", "retry-add-42")
        val book = LibraryBook(identity, "重试同步", Instant.EPOCH, Instant.EPOCH)
        val authority = ProtectedSourceAuthority(identity.sourceId, "a".repeat(64), "grant", "b".repeat(64), "revision", 2, fixtureOwner)
        fun request(startedAt: Instant) = nativeFavoriteRequest(book, authority, startedAt = startedAt)
        val first = repository.beginRemoteAdd(request(Instant.EPOCH))
        assertTrue(repository.transitionRemoteAdd(first, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(1)))
        assertTrue(repository.transitionRemoteAdd(first, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))

        val cancelledRetry = repository.beginRemoteAdd(request(Instant.EPOCH.plusSeconds(3)), first)
        assertTrue(repository.transitionRemoteAdd(cancelledRetry, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.CANCELLED, Instant.EPOCH.plusSeconds(4)))
        val prior = requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, fixtureOwner))
        assertEquals(RemoteReconciliationState.UNRESOLVED, prior.state)

        val second = repository.beginRemoteAdd(request(Instant.EPOCH.plusSeconds(5)), first)
        assertTrue(first != second)
        assertTrue(repository.transitionRemoteAdd(second, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(6)))
        assertTrue(repository.confirmNativeFavoriteMutation(second, identity, "ADD", true, Instant.EPOCH.plusSeconds(7), authority) {})

        assertEquals(listOf(prior), repository.unresolvedReconciliationsForSource(identity.sourceId, fixtureOwner))
        assertEquals(RemoteReconciliationState.CONFIRMED.name, fixture.database.libraryDao().reconciliation(second)?.state)
        assertNull(repository.libraryEntry(identity))
    }

    @Test
    fun genericMutationRetryPreservesPriorUnresolvedUntilExactCurrentStateObservation() = runBlocking {
        val identity = BookIdentity.Remote("org.tsuyomi.wenku8", "retry-move-42")
        fun request(startedAt: Instant) = RemoteMutationRequest(
            book = LibraryBook(identity, "重试移动", Instant.EPOCH, Instant.EPOCH),
            operation = "move",
            targetId = "favorites",
            targetName = "特别收藏",
            packageDigest = "digest",
            packageVersion = "0.2.0",
            capabilitySetFingerprint = "capability",
            registryGeneration = 2,
            startedAt = startedAt,
            durableOwner = fixtureOwner,
        )
        val first = repository.beginRemoteMutation(request(Instant.EPOCH))
        assertTrue(repository.transitionRemoteMutation(first, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(1)))
        assertTrue(repository.transitionRemoteMutation(first, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))

        val cancelledRetry = repository.beginRemoteMutation(request(Instant.EPOCH.plusSeconds(3)), first)
        assertTrue(repository.transitionRemoteMutation(cancelledRetry, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.CANCELLED, Instant.EPOCH.plusSeconds(4)))
        val prior = requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, fixtureOwner))
        assertEquals(RemoteReconciliationState.UNRESOLVED, prior.state)

        val acceptedRetry = repository.beginRemoteMutation(request(Instant.EPOCH.plusSeconds(5)), first)
        assertTrue(repository.transitionRemoteMutation(acceptedRetry, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(6)))

        assertEquals(listOf(prior), repository.unresolvedReconciliationsForSource(identity.sourceId, fixtureOwner))
        assertTrue(repository.observeRemoteMutation(prior, Instant.EPOCH.plusSeconds(8)))
        assertTrue(repository.unresolvedReconciliationsForSource(identity.sourceId, fixtureOwner).isEmpty())
        assertEquals(RemoteReconciliationState.IN_FLIGHT, repository.bookReconciliation(identity.sourceId, identity.remoteBookId, fixtureOwner)?.state)
    }

    @Test
    fun completeReadbackClosesCapturedUnresolvedAttemptsWithoutClaimingTheirOutcome() = runBlocking {
        val identity = BookIdentity.Remote("org.tsuyomi.wenku8", "ack-move-42")
        val owner = "publisher/private-actor"
        fun request(startedAt: Instant) = RemoteMutationRequest(
            book = LibraryBook(identity, "解除移动锁", Instant.EPOCH, Instant.EPOCH),
            operation = "move",
            targetId = "favorites",
            targetName = "特别收藏",
            packageDigest = "digest",
            packageVersion = "0.2.0",
            capabilitySetFingerprint = "capability",
            registryGeneration = 2,
            startedAt = startedAt,
            durableOwner = owner,
        )
        val first = repository.beginRemoteMutation(request(Instant.EPOCH))
        assertTrue(repository.transitionRemoteMutation(first, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(1)))
        assertTrue(repository.transitionRemoteMutation(first, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))
        val second = repository.beginRemoteMutation(request(Instant.EPOCH.plusSeconds(3)), first)
        assertTrue(repository.transitionRemoteMutation(second, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(4)))
        assertTrue(repository.transitionRemoteMutation(second, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(5)))

        val captured = repository.unresolvedReconciliationsForSource(identity.sourceId, owner)
        assertEquals(setOf(first, second), captured.map { it.id }.toSet())
        assertTrue(captured.all { repository.observeRemoteMutation(it, Instant.EPOCH.plusSeconds(6)) })

        assertTrue(repository.unresolvedReconciliationsForSource(identity.sourceId, owner).isEmpty())
        val observed = requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, owner))
        assertEquals(RemoteReconciliationState.CURRENT_STATE_OBSERVED, observed.state)
        assertEquals("prior-outcome-unknown", observed.diagnosticId)
    }

    @Test
    fun remoteMirrorSnapshotRestoresTargetsAndAppliesIncrementalWrites() = runBlocking {
        val sourceId = "org.tsuyomi.wenku8"
        val first = LibraryBook(BookIdentity.Remote(sourceId, "book-1"), "第一本", Instant.EPOCH, Instant.EPOCH)
        val second = LibraryBook(BookIdentity.Remote(sourceId, "book-2"), "第二本", Instant.EPOCH, Instant.EPOCH)
        repository.saveBook(
            first.copy(
                author = "作者甲",
                authors = setOf("作者甲", "作者乙"),
                status = "ongoing",
                remoteTags = setOf("奇幻"),
            ),
        )
        val initialTargets = listOf(
            RemoteMirrorTargetSnapshot(sourceId, "0", "默认书架", kind = "default", updatedAtEpochSecond = 10),
            RemoteMirrorTargetSnapshot(sourceId, "1", "收藏夹", updatedAtEpochSecond = 10),
        )
        repository.saveRemoteMirrorSnapshot(
            RemoteMirrorReplaceRequest(
                sourceId,
                "文库8",
                listOf(RemoteMirrorBookSnapshot(first, "1"), RemoteMirrorBookSnapshot(second, "0")),
                initialTargets,
                Instant.ofEpochSecond(10),
                durableOwner = fixtureOwner,
            ),
        )

        val restored = requireNotNull(repository.remoteMirrorSnapshot(sourceId, fixtureOwner))
        assertEquals(listOf("0", "1"), restored.targets.map { it.targetId }.sorted())
        assertEquals("1", restored.books.single { it.book.identity == first.identity }.targetId)
        val preserved = requireNotNull(repository.book(first.identity))
        assertEquals(setOf("作者甲", "作者乙"), preserved.authors)
        assertEquals("ongoing", preserved.status)
        assertEquals(setOf("奇幻"), preserved.remoteTags)

        assertTrue(repository.updateRemoteMirrorBookTarget(first.identity as BookIdentity.Remote, "0", fixtureOwner, Instant.ofEpochSecond(20)))
        assertTrue(repository.removeRemoteMirrorBook(second.identity as BookIdentity.Remote, fixtureOwner))
        repository.saveRemoteMirrorSnapshot(
            RemoteMirrorReplaceRequest(
                sourceId,
                "文库8",
                listOf(RemoteMirrorBookSnapshot(first, "0")),
                listOf(initialTargets.first().copy(updatedAtEpochSecond = 30)),
                Instant.ofEpochSecond(30),
                durableOwner = fixtureOwner,
            ),
        )

        val refreshed = requireNotNull(repository.remoteMirrorSnapshot(sourceId, fixtureOwner))
        assertEquals(1, refreshed.books.size)
        assertEquals("0", refreshed.books.single().targetId)
        assertEquals(10L, refreshed.books.single().firstObservedAtEpochSecond)
        assertEquals(listOf("0"), refreshed.targets.map { it.targetId })
        assertTrue(fixture.database.libraryDao().remoteMirrorTargets(sourceId, fixtureOwner).single { it.targetId == "1" }.frozen)
    }

    @Test
    fun mirrorReadAndSuccessfulEmptyReplaceNeverAcknowledgeUnresolvedAdd() = runBlocking {
        val sourceId = "org.tsuyomi.wenku8"
        val book = LibraryBook(BookIdentity.Remote(sourceId, "pending-add"), "待确认网站收藏", Instant.EPOCH, Instant.EPOCH)
        val receipt = repository.beginRemoteAdd(
            RemoteAddRequest(
                book = book,
                packageDigest = "digest",
                packageVersion = "0.2.0",
                capabilitySetFingerprint = "capability",
                registryGeneration = 2,
                startedAt = Instant.EPOCH,
                durableOwner = fixtureOwner,
            ),
        )
        assertTrue(repository.transitionRemoteAdd(receipt, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(1)))
        assertTrue(repository.transitionRemoteAdd(receipt, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))

        repository.saveRemoteMirrorSnapshot(
            RemoteMirrorReplaceRequest(
                sourceId, "文库8", listOf(RemoteMirrorBookSnapshot(book, null)), emptyList(), Instant.EPOCH.plusSeconds(3),
                durableOwner = fixtureOwner,
            ),
        )
        assertEquals(1, requireNotNull(repository.remoteMirrorSnapshot(sourceId, fixtureOwner)).books.size)
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(sourceId, (book.identity as BookIdentity.Remote).remoteBookId, fixtureOwner)?.state)

        repository.saveRemoteMirrorSnapshot(
            RemoteMirrorReplaceRequest(sourceId, "文库8", emptyList(), emptyList(), Instant.EPOCH.plusSeconds(4), fixtureOwner),
        )
        assertTrue(requireNotNull(repository.remoteMirrorSnapshot(sourceId, fixtureOwner)).books.isEmpty())
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(sourceId, (book.identity as BookIdentity.Remote).remoteBookId, fixtureOwner)?.state)
        assertTrue(requireNotNull(repository.libraryEntry(book.identity)).localMembership)
    }

    @Test
    fun nativeWebsiteOnlyAddCapturesNullableIdentityWithoutPinningOrMirrorMembership() = runBlocking {
        val identity = BookIdentity.Remote("fixture.native", "website-only")
        val id = repository.beginRemoteMutation(RemoteMutationRequest(
            book = LibraryBook(identity, "Website only", Instant.EPOCH, Instant.EPOCH),
            packageDigest = "package", packageVersion = "1", capabilitySetFingerprint = "grant", registryGeneration = 4,
            startedAt = Instant.EPOCH, pinLocalBook = false, credentialAuthority = "a".repeat(64),
            credentialStorageRevision = "opaque-revision", accountId = null, writeIdentityMode = "credential-bound", capturedOwnerGeneration = 4,
            durableOwner = fixtureOwner,
        ))
        val record = requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, fixtureOwner))
        assertEquals(id, record.id)
        assertEquals("a".repeat(64), record.credentialAuthority)
        assertEquals("opaque-revision", record.credentialStorageRevision)
        assertEquals(null, record.accountId)
        assertEquals("credential-bound", record.writeIdentityMode)
        assertEquals(4L, record.capturedOwnerGeneration)
        assertEquals("package", record.packageDigest)
        assertEquals("grant", record.capabilitySetFingerprint)
        assertEquals("Website only", repository.book(identity)?.title)
        assertTrue(repository.libraryEntries().none { it.book.identity == identity })
        assertNull(repository.remoteMirrorSnapshot(identity.sourceId, fixtureOwner))
    }

    @Test
    fun nativeConfirmationRollsBackAfterRetirementAndLeavesAcceptedWriteUnresolved() = runBlocking {
        val identity = BookIdentity.Remote("fixture.native", "retired")
        val authority = ProtectedSourceAuthority(identity.sourceId, "b".repeat(64), "grant", "a".repeat(64), "opaque-revision", 4, fixtureOwner, "42")
        val id = repository.beginRemoteMutation(nativeFavoriteRequest(LibraryBook(identity, "Retired", Instant.EPOCH, Instant.EPOCH), authority))
        assertTrue(repository.transitionNativeFavoriteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH) {})
        var admissions = 0
        val denied = runCatching {
            repository.confirmNativeFavoriteMutation(id, identity, "ADD", true, Instant.EPOCH.plusSeconds(1), authority) {
                check(++admissions == 1) { "Captured authority retired before commit" }
            }
        }
        assertTrue(denied.isFailure)
        assertEquals(RemoteReconciliationState.IN_FLIGHT, repository.bookReconciliation(identity.sourceId, identity.remoteBookId, fixtureOwner)?.state)
        assertTrue(repository.transitionRemoteMutation(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))
        assertEquals("42", repository.bookReconciliation(identity.sourceId, identity.remoteBookId, fixtureOwner)?.accountId)
        assertTrue(repository.libraryEntries().none { it.book.identity == identity })
    }

    @Test
    fun nativeNoChangeConfirmationSettlesOnlyTheMatchedPendingOperation() = runBlocking {
        val identity = BookIdentity.Remote("fixture.native", "already-present")
        val authority = ProtectedSourceAuthority(identity.sourceId, "a".repeat(64), "grant", "b".repeat(64), "opaque-revision", 4, fixtureOwner)
        val id = repository.beginRemoteMutation(nativeFavoriteRequest(LibraryBook(identity, "Already present", Instant.EPOCH, Instant.EPOCH), authority))
        assertFalse(repository.confirmNativeFavoriteMutation(id, identity.copy(remoteBookId = "another"), "ADD", false, Instant.EPOCH, authority) {})
        assertFalse(repository.confirmNativeFavoriteMutation(id, identity, "ADD", false, Instant.EPOCH,
            authority.copy(credentialRevision = "retired-revision")) {})
        assertEquals(RemoteReconciliationState.PENDING_USER_ACTION, repository.bookReconciliation(identity.sourceId, identity.remoteBookId, fixtureOwner)?.state)
        assertTrue(repository.confirmNativeFavoriteMutation(id, identity, "ADD", false, Instant.EPOCH.plusSeconds(1), authority) {})
        assertEquals(RemoteReconciliationState.CONFIRMED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId, fixtureOwner)?.state)
        assertTrue(repository.libraryEntries().none { it.book.identity == identity })
    }

    @Test
    fun legacyAcknowledgementCannotSupplyCurrentMembershipOrTransferItsPointer() = runBlocking {
        val source = "fixture.legacy-ack"
        val oldOwner = "a".repeat(64)
        val newOwner = "b".repeat(64)
        val partition = "partition"
        val alignment = java.security.MessageDigest.getInstance("SHA-256")
            .digest("source-mirror-alignment-v1\u0000$partition".encodeToByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val identity = BookIdentity.Remote(source, "book")
        val authority = ProtectedSourceAuthority(source, "c".repeat(64), "grant", "d".repeat(64), "revision", 4, oldOwner,
            mirrorAlignment = alignment)
        val book = LibraryBook(identity, "ACK only", Instant.EPOCH, Instant.EPOCH)
        val request = nativeFavoriteRequest(book, authority).copy(credentialAuthority = null, credentialStorageRevision = null,
            writeIdentityMode = null, capturedOwnerGeneration = null)
        val id = repository.beginRemoteMutation(request)
        assertFalse(repository.confirmNativeFavoriteMutation(id, identity, "ADD", false, Instant.EPOCH, authority) {})
        val dao = fixture.database.libraryDao()
        val record = requireNotNull(dao.reconciliation(id))
        // Seed the historical ACK path; the production API no longer allows this transition.
        assertEquals(1, dao.transitionReconciliation(id, record.state, RemoteReconciliationState.CONFIRMED.name,
            Instant.EPOCH.epochSecond, null, oldOwner, record.revision))
        val kind = "favorite-target:$oldOwner:${identity.remoteBookId}"
        dao.upsertProtectedObservation(ProtectedSourceObservationEntity(source, oldOwner, kind, "", "", "", alignment, 0,
            null, id, Instant.EPOCH.toEpochMilli()))
        assertNull(repository.knownFavoriteMembership(identity, oldOwner, mirrorAlignment = alignment) {})
        val verified = identity.copy(remoteBookId = "independently-observed")
        val verifiedId = repository.beginRemoteMutation(nativeFavoriteRequest(book.copy(identity = verified), authority))
        assertTrue(repository.confirmNativeFavoriteMutation(verifiedId, verified, "ADD", false, Instant.EPOCH, authority) {})
        assertEquals(true, repository.knownFavoriteMembership(verified, oldOwner, mirrorAlignment = alignment) {})

        repository.transferSignerMirror(source, oldOwner, newOwner, partition, fromLegacySession = false)
        assertEquals(RemoteReconciliationState.CONFIRMED.name, dao.reconciliation(id)?.state)
        assertNull(dao.protectedObservation(source, newOwner, "favorite-target:$newOwner:${identity.remoteBookId}"))
        assertNull(repository.knownFavoriteMembership(identity, newOwner, mirrorAlignment = alignment) {})
        assertNull(repository.knownFavoriteMembership(verified, oldOwner, mirrorAlignment = alignment) {})
        assertEquals(true, repository.knownFavoriteMembership(verified, newOwner, mirrorAlignment = alignment) {})
    }

    @Test
    fun confirmedMembershipPointersSurviveRecreationAndOnlyLaterCompleteSameActorSnapshotReconciles() = runBlocking {
        val identity = BookIdentity.Remote("fixture.native.known-membership", "book")
        val book = LibraryBook(identity, "Retained", Instant.EPOCH, Instant.EPOCH)
        val actor = "a".repeat(64)
        val otherActor = "b".repeat(64)
        val authority = ProtectedSourceAuthority(identity.sourceId, "c".repeat(64), "grant", "d".repeat(64), "credential", 4, actor, "42")
        suspend fun snapshot(present: Boolean, owner: String = actor, admission: suspend () -> Unit = {}) {
            repository.publishProtectedMirror(RemoteMirrorReplaceRequest(identity.sourceId, "Native",
                if (present) listOf(RemoteMirrorBookSnapshot(book, null)) else emptyList(), emptyList(), Instant.EPOCH, owner),
                authority.copy(durableOwner = owner), admission = admission)
        }
        suspend fun confirm(present: Boolean): String {
            val id = repository.beginRemoteMutation(nativeFavoriteRequest(book, authority, if (present) "ADD" else "REMOVE"))
            assertTrue(repository.confirmNativeFavoriteMutation(id, identity, if (present) "ADD" else "REMOVE", false,
                Instant.EPOCH, displayAuthority = authority) {})
            return id
        }
        snapshot(false)
        assertEquals(false, repository.knownFavoriteMembership(identity, actor) {})
        val added = confirm(true)
        val recreated = RoomLibraryRepository(fixture.database)
        assertEquals(true, recreated.knownFavoriteMembership(identity, actor) {})
        assertNull(recreated.knownFavoriteMembership(identity, otherActor) {})
        assertEquals(listOf(identity), requireNotNull(repository.protectedMirrorSnapshot(authority) {}).books.map { it.book.identity })
        var admissions = 0
        assertTrue(runCatching { snapshot(false, admission = {
            if (++admissions == 2) throw kotlinx.coroutines.CancellationException("Retired complete publication")
        }) }.isFailure)
        assertEquals(true, recreated.knownFavoriteMembership(identity, actor) {})
        confirm(false)
        assertEquals(false, recreated.knownFavoriteMembership(identity, actor) {})
        // All timestamps deliberately tie: transaction order, not wall-clock resolution, decides.
        snapshot(true)
        assertEquals(true, recreated.knownFavoriteMembership(identity, actor) {})
        assertEquals(RemoteReconciliationState.CONFIRMED.name, fixture.database.libraryDao().reconciliation(added)?.state)
        snapshot(false, owner = otherActor)
        assertEquals(true, recreated.knownFavoriteMembership(identity, actor) {})
        assertEquals(false, recreated.knownFavoriteMembership(identity, otherActor) {})
    }
    @Test
    fun completeFavoriteSnapshotIsOwnerQualifiedAndScopedTargetReadbackTakesPrecedence() = runBlocking {
        val identity = BookIdentity.Remote("fixture.native.historical-membership", "book")
        val book = LibraryBook(identity, "Historical", Instant.EPOCH, Instant.EPOCH)
        val actor = "a".repeat(64)
        val authority = ProtectedSourceAuthority(identity.sourceId, "b".repeat(64), "grant", "c".repeat(64), "credential", 4, actor, "42")
        suspend fun snapshot(present: Boolean) = repository.publishProtectedMirror(
            RemoteMirrorReplaceRequest(identity.sourceId, "Native", if (present) listOf(RemoteMirrorBookSnapshot(book, null)) else emptyList(),
                emptyList(), Instant.EPOCH, actor), authority) {}
        snapshot(false)
        assertNull(repository.knownFavoriteMembership(identity, fixtureOwner) {})
        assertEquals(false, repository.knownFavoriteMembership(identity, actor, baselineAuthority = authority) {})
        val id = repository.beginRemoteMutation(nativeFavoriteRequest(book, authority))
        assertTrue(repository.confirmNativeFavoriteMutation(id, identity, "ADD", false, Instant.EPOCH, displayAuthority = authority) {})
        assertEquals(true, repository.knownFavoriteMembership(identity, actor, baselineAuthority = authority) {})
        assertEquals(false, repository.knownFavoriteMembership(identity.copy(remoteBookId = "unrelated"), actor,
            baselineAuthority = authority) {})
        snapshot(true)
        assertEquals(true, repository.knownFavoriteMembership(identity, actor, baselineAuthority = authority) {})
    }
}
