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

    @After
    fun closeDatabase() = fixture.close()

    @Test
    fun partialFavoritesPreserveConfirmedAddsAndDoNotInventAbsence() = runBlocking {
        val sourceId = "fixture.partial-favorites"
        val authority = ProtectedSourceAuthority(sourceId, "a".repeat(64), "grant", "b".repeat(64), "revision", 4)
        val owner = "private:owner-a"
        fun book(id: String) = LibraryBook(BookIdentity.Remote(sourceId, id), id, Instant.EPOCH, Instant.EPOCH)
        val retained = book("retained")
        val observed = book("observed")
        val removed = book("removed")
        val mutation = repository.beginRemoteMutation(RemoteMutationRequest(retained, packageDigest = "package",
            packageVersion = "1", capabilitySetFingerprint = "grant", registryGeneration = 4,
            startedAt = Instant.EPOCH, pinLocalBook = false, durableOwner = owner))
        assertTrue(repository.confirmNativeFavoriteMutation(mutation, retained.identity as BookIdentity.Remote,
            "ADD", accepted = false, now = Instant.EPOCH, displayAuthority = authority) {})
        val remove = repository.beginRemoteMutation(RemoteMutationRequest(removed, operation = "REMOVE", packageDigest = "package",
            packageVersion = "1", capabilitySetFingerprint = "grant", registryGeneration = 4,
            startedAt = Instant.EPOCH, pinLocalBook = false, durableOwner = owner))
        assertTrue(repository.confirmNativeFavoriteMutation(remove, removed.identity as BookIdentity.Remote,
            "REMOVE", accepted = false, now = Instant.EPOCH, displayAuthority = authority) {})
        val partial = RemoteMirrorReplaceRequest(sourceId, "Source", listOf(RemoteMirrorBookSnapshot(observed, null)),
            emptyList(), Instant.ofEpochSecond(30), membershipComplete = false)
        repository.publishProtectedMirror(partial, authority, durableOwner = owner) {}
        assertEquals(false, repository.protectedFavoritesMembershipComplete(authority) {})
        suspend fun present(id: String) = repository.knownFavoriteMembership(BookIdentity.Remote(sourceId, id), owner) {}
        assertEquals(true, present("retained"))
        assertEquals(true, present("observed"))
        assertEquals(false, present("removed"))
        assertNull(present("unknown"))
        repository.publishProtectedMirror(partial.copy(books = emptyList()), authority, durableOwner = owner) {}
        assertEquals(true, present("observed"))
        repository.publishProtectedMirror(partial.copy(books = emptyList(), membershipComplete = true), authority, durableOwner = owner) {}
        assertEquals(true, repository.protectedFavoritesMembershipComplete(authority) {})
        assertEquals(false, present("retained"))
        assertEquals(false, present("unknown"))
        assertNull(repository.knownFavoriteMembership(BookIdentity.Remote(sourceId, "retained"), "private:owner-b") {})
    }

    @Test
    fun partialProtectedMirrorMergesSameActorUntilCompleteSyncAndReplacesChangedActor() = runBlocking {
        val sourceId = "fixture.partial-mirror"
        val authority = ProtectedSourceAuthority(sourceId, "a".repeat(64), "grant", "b".repeat(64), "revision", 4)
        val owner = "private:owner-a"
        fun book(id: String, title: String = id) = LibraryBook(BookIdentity.Remote(sourceId, id), title, Instant.EPOCH, Instant.EPOCH)
        fun request(vararg books: LibraryBook, complete: Boolean = true) = RemoteMirrorReplaceRequest(sourceId, "Source",
            books.map { RemoteMirrorBookSnapshot(it, null) }, emptyList(), Instant.EPOCH, membershipComplete = complete)
        suspend fun mirrored() = requireNotNull(repository.protectedMirrorSnapshot(authority) {}).books.associateBy { it.book.identity }
        val retained = book("retained")
        val observed = book("observed")
        val added = book("added")
        repository.publishProtectedMirror(request(retained, observed), authority, durableOwner = owner) {}
        val refreshed = observed.copy(title = "Refreshed positive observation")
        repository.publishProtectedMirror(request(refreshed, added, complete = false), authority, durableOwner = owner) {}
        assertEquals(setOf(retained.identity, observed.identity, added.identity), mirrored().keys)
        assertEquals(refreshed.title, mirrored().getValue(observed.identity).book.title)
        repository.publishProtectedMirror(request(complete = false), authority, durableOwner = owner) {}
        assertEquals(setOf(retained.identity, observed.identity, added.identity), mirrored().keys)
        repository.publishProtectedMirror(request(refreshed), authority, durableOwner = owner) {}
        assertEquals(setOf(observed.identity), mirrored().keys)
        val nextActor = book("other-actor")
        repository.publishProtectedMirror(request(nextActor, complete = false), authority, durableOwner = "private:owner-b") {}
        assertEquals(setOf(nextActor.identity), mirrored().keys)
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
        assertNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = owner))
        assertEquals(listOf(retained.identity), repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-b")?.books?.map { it.book.identity })
        assertTrue(requireNotNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-b")).targets.isEmpty())
    }

    @Test
    fun legacyMirrorIsHiddenAfterDurableOwnerRotation() = runBlocking {
        val sourceId = "fixture.legacy-owner"
        val policy = SourceRemotePolicy(sourceId, "publisher", "grant", "https://example.invalid")
        repository.saveSourceRemotePolicy(policy)
        repository.setSourceAvailability(sourceId, "1", true, 4)
        val book = LibraryBook(BookIdentity.Remote(sourceId, "account-a-book"), "A", Instant.EPOCH, Instant.EPOCH)
        val request = RemoteMirrorReplaceRequest(sourceId, "Source", listOf(RemoteMirrorBookSnapshot(book, null)),
            emptyList(), Instant.EPOCH, durableOwner = "private:owner-a")
        // Historical mirrors have no owner marker, and neither interactive partition may adopt them.
        repository.saveRemoteMirrorSnapshot(request.copy(durableOwner = null))
        assertEquals(book.identity, repository.remoteMirrorSnapshot(sourceId)?.books?.single()?.book?.identity)
        assertNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-a"))
        assertNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-b"))
        assertTrue(repository.saveRemoteMirrorSnapshotIfSourceCurrent(request, "1", 4, "grant"))
        assertEquals(book.identity, repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-a")?.books?.single()?.book?.identity)
        assertNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-b"))
        assertEquals(book.identity, repository.remoteMirrorSnapshot(sourceId)?.books?.single()?.book?.identity)
        repository.saveRemoteMirrorSnapshot(request.copy(books = emptyList(), durableOwner = "private:owner-b"))
        assertNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-a"))
        assertTrue(requireNotNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-b")).books.isEmpty())
        // An out-of-band/unowned replacement must not inherit the preceding partition's marker.
        repository.saveRemoteMirrorSnapshot(request.copy(durableOwner = null))
        assertNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-a"))
        assertNull(repository.remoteMirrorSnapshot(sourceId, expectedDurableOwner = "private:owner-b"))
    }

    @Test
    fun durableOwnerScopesConflictsLatestAndRecoveryWhileUnknownHistoryStaysUnknown() = runBlocking {
        val identity = BookIdentity.Remote("fixture.durable-owner", "book")
        val book = LibraryBook(identity, "Retained", Instant.EPOCH, Instant.EPOCH)
        fun request(owner: String?, digest: String = "package-a") = RemoteMutationRequest(book,
            packageDigest = digest, packageVersion = "1", capabilitySetFingerprint = "grant-$digest",
            registryGeneration = 4, startedAt = Instant.EPOCH, durableOwner = owner)
        suspend fun unresolved(owner: String?): org.tsuyomi.shared.librarydomain.RemoteReconciliationRecord {
            val id = repository.beginRemoteMutation(request(owner))
            assertTrue(repository.transitionRemoteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH))
            assertTrue(repository.transitionRemoteMutation(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(1)))
            return requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, owner))
        }
        val unknown = unresolved(null)
        val actorA = unresolved("publisher-a/account-42")
        val actorB = unresolved("publisher-a/account-99")
        assertEquals(unknown.id, repository.bookReconciliation(identity.sourceId, identity.remoteBookId)?.id)
        assertEquals(listOf(actorA.id), repository.unresolvedReconciliationsForSource(identity.sourceId, actorA.durableOwner).map { it.id })
        assertTrue(runCatching { repository.beginRemoteMutation(request(actorA.durableOwner, "compatible-new-package")) }.isFailure)
        assertTrue(!repository.observeRemoteMutation(actorA.copy(revision = actorA.revision - 1), Instant.ofEpochSecond(2)))
        assertTrue(!repository.observeRemoteMutation(actorA.copy(durableOwner = actorB.durableOwner), Instant.ofEpochSecond(2)))
        assertTrue(repository.observeRemoteMutation(actorA, Instant.ofEpochSecond(2)))
        assertTrue(!repository.observeRemoteMutation(actorA, Instant.ofEpochSecond(2)))
        val observed = requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, actorA.durableOwner))
        assertEquals(RemoteReconciliationState.CURRENT_STATE_OBSERVED, observed.state)
        assertEquals("prior-outcome-unknown", observed.diagnosticId)
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId, actorB.durableOwner)?.state)
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId)?.state)
        val next = repository.beginRemoteMutation(request(actorA.durableOwner, "compatible-new-package"))
        val beforeAcceptance = requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId, actorA.durableOwner))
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
                listOf(RemoteMirrorBookSnapshot(book, null)), emptyList(), Instant.EPOCH))
            assertEquals(purpose, requireNotNull(repository.remoteMirrorSnapshot(sourceId)).books.single().book.coverPurpose)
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
            assertEquals(RemoteReconciliationState.PENDING_USER_ACTION, repository.bookReconciliation(sourceId, identity.remoteBookId)?.state)
            repository.setSourceEnabled(sourceId, true)
            assertTrue(!transition(RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, 0))
            assertEquals(RemoteReconciliationState.PENDING_USER_ACTION, repository.bookReconciliation(sourceId, identity.remoteBookId)?.state)
            repository.setFavoritesPullEnabled(sourceId, false)
            assertTrue(transition(RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, 2))
            repository.setSourceEnabled(sourceId, false)
            val stoppedPolicy = requireNotNull(repository.sourceRemotePolicy(sourceId))
            assertTrue(transition(RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED))
            assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(sourceId, identity.remoteBookId)?.state)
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
        val display = ProtectedSourceAuthority(policy.sourceId, "a".repeat(64), "grant", "b".repeat(64), "saved-custody", 1)
        val native = display.copy(credentialAuthorityHmac = "c".repeat(64))
        val rotatedNative = display.copy(credentialAuthorityHmac = "e".repeat(64), ownerGeneration = 2)
        val browser = display.copy(credentialAuthorityHmac = "d".repeat(64))
        val actor = "private:fixture-retained"
        val observed = book.copy(identity = BookIdentity.Remote(policy.sourceId, "browser-positive"), title = "Browser observation")
        val nativePositive = book.copy(identity = BookIdentity.Remote(policy.sourceId, "native-positive"), title = "Native observation")
        val nativeSnapshot = RemoteMirrorReplaceRequest(policy.sourceId, "Retained source",
            listOf(RemoteMirrorBookSnapshot(book, null)), emptyList(), Instant.ofEpochSecond(20))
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
                publishProtectedMirror(nativeSnapshot, native, durableOwner = actor, displayAuthority = display) {}
                val partialNative = nativeSnapshot.copy(books = listOf(RemoteMirrorBookSnapshot(nativePositive, null)),
                    updatedAt = Instant.ofEpochSecond(25), membershipComplete = false)
                assertFalse(publishProtectedMirror(partialNative, rotatedNative, durableOwner = actor, displayAuthority = display) {})
                assertEquals(setOf(book.identity, nativePositive.identity),
                    requireNotNull(displayedProtectedFavoritesSnapshot(display, actor) {}).second.books.map { it.book.identity }.toSet())
                assertNull(protectedFavoritesSnapshot(native) {})
                assertFalse(protectedFavoritesCopyAvailable(rotatedNative) {})
                publishProtectedMirror(nativeSnapshot.copy(books = listOf(RemoteMirrorBookSnapshot(observed, null)),
                    updatedAt = Instant.ofEpochSecond(30), membershipComplete = false), browser,
                    durableOwner = actor, displayAuthority = display, browserObservation = true) {}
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
            val reopened = requireNotNull(restored.displayedProtectedFavoritesSnapshot(display.copy(ownerGeneration = 99), actor) {})
            assertEquals(setOf(book.identity, nativePositive.identity, observed.identity), reopened.second.books.map { it.book.identity }.toSet())
            assertNull(restored.displayedProtectedFavoritesSnapshot(display.copy(credentialRevision = "other-actor"), actor) {})
            assertNull(restored.displayedProtectedFavoritesSnapshot(display, "private:other") {})
            assertNull(restored.protectedFavoritesSnapshot(native) {})
            assertNull(restored.remoteMirrorSnapshot(policy.sourceId))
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
        val initial = RemoteMirrorReplaceRequest(policy.sourceId, "Source", listOf(RemoteMirrorBookSnapshot(retained, null)), emptyList(), Instant.EPOCH)
        repository.saveRemoteMirrorSnapshot(initial)
        val replacement = initial.copy(books = listOf(RemoteMirrorBookSnapshot(late, null)))
        suspend fun publish(sourceRevision: Long?, pullRevision: Long?) = repository.saveRemoteMirrorSnapshotIfSourceCurrent(
            replacement, "1", 4, "grant", sourceRevision, pullRevision)
        repository.setFavoritesPullEnabled(policy.sourceId, false)
        assertTrue(!publish(0, 0))
        repository.setFavoritesPullEnabled(policy.sourceId, true)
        assertTrue(!publish(0, 0))
        assertEquals(listOf(retained.identity), repository.remoteMirrorSnapshot(policy.sourceId)?.books?.map { it.book.identity })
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
    fun remoteLibraryMergeRejectsStaleOrUnavailableLeaseWithoutPartialRows() = runBlocking {
        val sourceId = "org.tsuyomi.wenku8"
        val identity = BookIdentity.Remote(sourceId, "remote-42")
        repository.setSourceAvailability(sourceId, "0.2.0", true, 4)
        repository.saveSourceRemotePolicy(SourceRemotePolicy(sourceId, "publisher", "capability", "https://www.wenku8.net"))
        val book = LibraryBook(identity, "远程收藏", Instant.EPOCH, Instant.EPOCH)
        fun request(
            version: String,
            capability: String,
            generation: Long,
            books: List<LibraryBook> = listOf(book),
        ) = RemoteLibraryMergeRequest(sourceId, books, version, capability, generation, Instant.EPOCH)

        val staleVersion = runCatching { repository.mergeRemoteLibrary(request("0.1.0", "capability", 4)) }
        val staleCapability = runCatching { repository.mergeRemoteLibrary(request("0.2.0", "other", 4)) }
        val staleGeneration = runCatching { repository.mergeRemoteLibrary(request("0.2.0", "capability", 3)) }
        repository.setSourceAvailability(sourceId, "0.2.0", false, 4)
        val unavailableSource = runCatching { repository.mergeRemoteLibrary(request("0.2.0", "capability", 4)) }
        val unavailableEmptySource = runCatching { repository.mergeRemoteLibrary(request("0.2.0", "capability", 4, emptyList())) }

        assertTrue(staleVersion.isFailure)
        assertTrue(staleCapability.isFailure)
        assertTrue(staleGeneration.isFailure)
        assertTrue(unavailableSource.isFailure)
        assertTrue(unavailableEmptySource.isFailure)
        assertTrue(repository.libraryEntries().none { it.book.identity == identity })
        repository.setSourceAvailability(sourceId, "0.2.0", true, 4)
        assertEquals(1, repository.mergeRemoteLibrary(request("0.2.0", "capability", 4)))
        assertEquals(0, repository.mergeRemoteLibrary(request("0.2.0", "capability", 4, emptyList())))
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
            ),
        )

        assertTrue(repository.transitionRemoteAdd(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(1)))
        assertTrue(repository.transitionRemoteAdd(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))
        val illegalCancellation = runCatching {
            repository.transitionRemoteAdd(id, RemoteReconciliationState.UNRESOLVED, RemoteReconciliationState.CANCELLED, Instant.EPOCH.plusSeconds(3))
        }
        assertTrue(illegalCancellation.isFailure)
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId)?.state)
    }

    @Test
    fun confirmedRemoteAddRetryClosesEveryPriorUnresolvedAttempt() = runBlocking {
        val identity = BookIdentity.Remote("org.tsuyomi.wenku8", "retry-add-42")
        fun request(startedAt: Instant) = RemoteAddRequest(
            book = LibraryBook(identity, "重试同步", Instant.EPOCH, Instant.EPOCH),
            packageDigest = "digest",
            packageVersion = "0.2.0",
            capabilitySetFingerprint = "capability",
            registryGeneration = 2,
            startedAt = startedAt,
        )
        val first = repository.beginRemoteAdd(request(Instant.EPOCH))
        assertTrue(repository.transitionRemoteAdd(first, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(1)))
        assertTrue(repository.transitionRemoteAdd(first, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))

        val cancelledRetry = repository.beginRemoteAdd(request(Instant.EPOCH.plusSeconds(3)), first)
        assertTrue(repository.transitionRemoteAdd(cancelledRetry, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.CANCELLED, Instant.EPOCH.plusSeconds(4)))
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId)?.state)

        val second = repository.beginRemoteAdd(request(Instant.EPOCH.plusSeconds(5)), first)
        assertTrue(first != second)
        assertTrue(repository.transitionRemoteAdd(second, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(6)))
        assertTrue(repository.confirmRemoteAdd(second, identity, resolvesPriorUnresolved = true, Instant.EPOCH.plusSeconds(7)))

        assertTrue(repository.unresolvedReconciliationsForSource(identity.sourceId).isEmpty())
        assertEquals(RemoteReconciliationState.CONFIRMED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId)?.state)
        assertEquals(RemoteReconciliationState.CONFIRMED, repository.libraryEntry(identity)?.reconciliation)
    }

    @Test
    fun genericMutationRetryPreservesPriorUnresolvedUntilConfirmation() = runBlocking {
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
        )
        val first = repository.beginRemoteMutation(request(Instant.EPOCH))
        assertTrue(repository.transitionRemoteMutation(first, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(1)))
        assertTrue(repository.transitionRemoteMutation(first, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))

        val cancelledRetry = repository.beginRemoteMutation(request(Instant.EPOCH.plusSeconds(3)), first)
        assertTrue(repository.transitionRemoteMutation(cancelledRetry, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.CANCELLED, Instant.EPOCH.plusSeconds(4)))
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId)?.state)

        val confirmedRetry = repository.beginRemoteMutation(request(Instant.EPOCH.plusSeconds(5)), first)
        assertTrue(repository.transitionRemoteMutation(confirmedRetry, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(6)))
        assertTrue(repository.confirmRemoteMutation(confirmedRetry, identity, "move", resolvesPriorUnresolved = true, Instant.EPOCH.plusSeconds(7)))

        assertTrue(repository.unresolvedReconciliationsForSource(identity.sourceId).isEmpty())
        assertEquals(RemoteReconciliationState.CONFIRMED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId)?.state)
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
            ),
        )

        val restored = requireNotNull(repository.remoteMirrorSnapshot(sourceId))
        assertEquals(listOf("0", "1"), restored.targets.map { it.targetId }.sorted())
        assertEquals("1", restored.books.single { it.book.identity == first.identity }.targetId)
        val preserved = requireNotNull(repository.book(first.identity))
        assertEquals(setOf("作者甲", "作者乙"), preserved.authors)
        assertEquals("ongoing", preserved.status)
        assertEquals(setOf("奇幻"), preserved.remoteTags)

        assertTrue(repository.updateRemoteMirrorBookTarget(first.identity as BookIdentity.Remote, "0", Instant.ofEpochSecond(20)))
        assertTrue(repository.removeRemoteMirrorBook(second.identity as BookIdentity.Remote))
        repository.saveRemoteMirrorSnapshot(
            RemoteMirrorReplaceRequest(
                sourceId,
                "文库8",
                listOf(RemoteMirrorBookSnapshot(first, "0")),
                listOf(initialTargets.first().copy(updatedAtEpochSecond = 30)),
                Instant.ofEpochSecond(30),
            ),
        )

        val refreshed = requireNotNull(repository.remoteMirrorSnapshot(sourceId))
        assertEquals(1, refreshed.books.size)
        assertEquals("0", refreshed.books.single().targetId)
        assertTrue(refreshed.targets.single { it.targetId == "1" }.frozen)
        assertEquals(1, repository.remoteMirrorTargetCount(sourceId, "0"))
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
            ),
        )
        assertTrue(repository.transitionRemoteAdd(receipt, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH.plusSeconds(1)))
        assertTrue(repository.transitionRemoteAdd(receipt, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))

        repository.saveRemoteMirrorSnapshot(
            RemoteMirrorReplaceRequest(
                sourceId, "文库8", listOf(RemoteMirrorBookSnapshot(book, null)), emptyList(), Instant.EPOCH.plusSeconds(3),
            ),
        )
        assertEquals(1, requireNotNull(repository.remoteMirrorSnapshot(sourceId)).books.size)
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(sourceId, (book.identity as BookIdentity.Remote).remoteBookId)?.state)

        repository.saveRemoteMirrorSnapshot(
            RemoteMirrorReplaceRequest(sourceId, "文库8", emptyList(), emptyList(), Instant.EPOCH.plusSeconds(4)),
        )
        assertTrue(requireNotNull(repository.remoteMirrorSnapshot(sourceId)).books.isEmpty())
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.bookReconciliation(sourceId, (book.identity as BookIdentity.Remote).remoteBookId)?.state)
        assertEquals(RemoteReconciliationState.UNRESOLVED, repository.libraryEntry(book.identity)?.reconciliation)
    }

    @Test
    fun nativeWebsiteOnlyAddCapturesNullableIdentityWithoutPinningOrMirrorMembership() = runBlocking {
        val identity = BookIdentity.Remote("fixture.native", "website-only")
        val id = repository.beginRemoteMutation(RemoteMutationRequest(
            book = LibraryBook(identity, "Website only", Instant.EPOCH, Instant.EPOCH),
            packageDigest = "package", packageVersion = "1", capabilitySetFingerprint = "grant", registryGeneration = 4,
            startedAt = Instant.EPOCH, pinLocalBook = false, credentialAuthority = "a".repeat(64),
            credentialStorageRevision = "opaque-revision", accountId = null, writeIdentityMode = "credential-bound", capturedOwnerGeneration = 4,
        ))
        val record = requireNotNull(repository.bookReconciliation(identity.sourceId, identity.remoteBookId))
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
        assertEquals(null, repository.remoteMirrorSnapshot(identity.sourceId))
    }

    @Test
    fun nativeConfirmationRollsBackAfterRetirementAndCapturedAcceptanceCanSettleUnresolved() = runBlocking {
        val identity = BookIdentity.Remote("fixture.native", "retired")
        val id = repository.beginRemoteMutation(RemoteMutationRequest(
            book = LibraryBook(identity, "Retired", Instant.EPOCH, Instant.EPOCH),
            packageDigest = "package", packageVersion = "1", capabilitySetFingerprint = "grant", registryGeneration = 4,
            startedAt = Instant.EPOCH, pinLocalBook = false, credentialAuthority = "a".repeat(64),
            credentialStorageRevision = "opaque-revision", accountId = "42", writeIdentityMode = "stable-site-account", capturedOwnerGeneration = 4,
        ))
        assertTrue(repository.transitionNativeFavoriteMutation(id, RemoteReconciliationState.PENDING_USER_ACTION, RemoteReconciliationState.IN_FLIGHT, Instant.EPOCH) {})
        var admissions = 0
        val denied = runCatching {
            repository.confirmNativeFavoriteMutation(id, identity, "ADD", true, Instant.EPOCH.plusSeconds(1)) {
                check(++admissions == 1) { "Captured authority retired before commit" }
            }
        }
        assertTrue(denied.isFailure)
        assertEquals(RemoteReconciliationState.IN_FLIGHT, repository.bookReconciliation(identity.sourceId, identity.remoteBookId)?.state)
        assertTrue(repository.transitionRemoteMutation(id, RemoteReconciliationState.IN_FLIGHT, RemoteReconciliationState.UNRESOLVED, Instant.EPOCH.plusSeconds(2)))
        assertEquals("42", repository.bookReconciliation(identity.sourceId, identity.remoteBookId)?.accountId)
        assertTrue(repository.libraryEntries().none { it.book.identity == identity })
    }

    @Test
    fun nativeNoChangeConfirmationUsesAllowedPendingInFlightConfirmedTransitions() = runBlocking {
        val identity = BookIdentity.Remote("fixture.native", "already-present")
        val id = repository.beginRemoteMutation(RemoteMutationRequest(
            book = LibraryBook(identity, "Already present", Instant.EPOCH, Instant.EPOCH),
            packageDigest = "package", packageVersion = "1", capabilitySetFingerprint = "grant", registryGeneration = 4,
            startedAt = Instant.EPOCH, pinLocalBook = false, credentialAuthority = "a".repeat(64),
            credentialStorageRevision = "opaque-revision", writeIdentityMode = "credential-bound", capturedOwnerGeneration = 4,
        ))
        assertTrue(repository.confirmNativeFavoriteMutation(id, identity, "ADD", false, Instant.EPOCH.plusSeconds(1)) {})
        assertEquals(RemoteReconciliationState.CONFIRMED, repository.bookReconciliation(identity.sourceId, identity.remoteBookId)?.state)
        assertTrue(repository.libraryEntries().none { it.book.identity == identity })
    }
    @Test
    fun confirmedMembershipPointersSurviveRecreationAndOnlyLaterCompleteSameActorSnapshotReconciles() = runBlocking {
        val identity = BookIdentity.Remote("fixture.native.known-membership", "book")
        val book = LibraryBook(identity, "Retained", Instant.EPOCH, Instant.EPOCH)
        val actor = "a".repeat(64)
        val otherActor = "b".repeat(64)
        val authority = ProtectedSourceAuthority(identity.sourceId, "c".repeat(64), "grant", "d".repeat(64), "credential", 4, "42")
        suspend fun snapshot(present: Boolean, owner: String = actor, admission: suspend () -> Unit = {}) {
            repository.publishProtectedMirror(RemoteMirrorReplaceRequest(identity.sourceId, "Native",
                if (present) listOf(RemoteMirrorBookSnapshot(book, null)) else emptyList(), emptyList(), Instant.EPOCH),
                authority, durableOwner = owner, admission = admission)
        }
        suspend fun confirm(present: Boolean): String {
            val id = repository.beginRemoteMutation(RemoteMutationRequest(book, operation = if (present) "ADD" else "REMOVE",
                packageDigest = authority.packageSha256, packageVersion = "1", capabilitySetFingerprint = "grant",
                registryGeneration = 4, startedAt = Instant.EPOCH, pinLocalBook = false, durableOwner = actor))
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
        assertTrue(requireNotNull(repository.protectedMirrorSnapshot(authority) {}).books.isEmpty())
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
        assertNull(recreated.knownFavoriteMembership(identity, actor) {})
        assertEquals(false, recreated.knownFavoriteMembership(identity, otherActor) {})
    }
    @Test
    fun historicalFavoriteSnapshotNeedsAdmittedAuthorityAndNeverOverridesConflictingUnorderedConfirmation() = runBlocking {
        val identity = BookIdentity.Remote("fixture.native.historical-membership", "book")
        val book = LibraryBook(identity, "Historical", Instant.EPOCH, Instant.EPOCH)
        val actor = "a".repeat(64)
        val authority = ProtectedSourceAuthority(identity.sourceId, "b".repeat(64), "grant", "c".repeat(64), "credential", 4, "42")
        suspend fun snapshot(present: Boolean) = repository.publishProtectedMirror(
            RemoteMirrorReplaceRequest(identity.sourceId, "Native", if (present) listOf(RemoteMirrorBookSnapshot(book, null)) else emptyList(),
                emptyList(), Instant.EPOCH), authority) {}
        snapshot(false)
        assertNull(repository.knownFavoriteMembership(identity, actor) {})
        assertEquals(false, repository.knownFavoriteMembership(identity, actor, baselineAuthority = authority) {})
        val id = repository.beginRemoteMutation(RemoteMutationRequest(book, packageDigest = authority.packageSha256,
            packageVersion = "1", capabilitySetFingerprint = "grant", registryGeneration = 4, startedAt = Instant.EPOCH,
            pinLocalBook = false, durableOwner = actor))
        assertTrue(repository.confirmNativeFavoriteMutation(id, identity, "ADD", false, Instant.EPOCH) {})
        assertNull(repository.knownFavoriteMembership(identity, actor, baselineAuthority = authority) {})
        assertEquals(false, repository.knownFavoriteMembership(identity.copy(remoteBookId = "unrelated"), actor,
            baselineAuthority = authority) {})
        snapshot(true)
        assertEquals(true, repository.knownFavoriteMembership(identity, actor, baselineAuthority = authority) {})
    }
}
