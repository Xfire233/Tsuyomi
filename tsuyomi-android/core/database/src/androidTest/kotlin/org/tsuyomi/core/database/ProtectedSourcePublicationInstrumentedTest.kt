/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.librarydomain.SourceRemotePolicy
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.LocatorPrecision
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity

@RunWith(AndroidJUnit4::class)
class ProtectedSourcePublicationInstrumentedTest {
    private val fixture = RoomLibraryRepositoryInstrumentedTestFixture()
    private val repository get() = fixture.repository
    private val sourceId = "org.tsuyomi.test.modern"
    private val authority = ProtectedSourceAuthority(sourceId, "a".repeat(64), "grant", "b".repeat(64), "revision", 4, "owner-a")
    private fun book(id: String) = LibraryBook(BookIdentity.Remote(sourceId, id), id, Instant.EPOCH, Instant.EPOCH)
    private fun mirror(vararg books: LibraryBook) = RemoteMirrorReplaceRequest(sourceId, "Modern source",
        books.map { RemoteMirrorBookSnapshot(it, null) }, emptyList(), Instant.ofEpochSecond(30), authority.durableOwner)
    @After fun close() = fixture.close()

    @Test fun sourceRevisionGuardPreservesDefaultAdmissionAndRejectsDisabledAndAbaPublication() = runBlocking {
        val retained = book("guarded-revision")
        repository.withSourceEnabledRevision(sourceId, 0) { repository.saveBook(retained) }
        assertNull(repository.sourceRemotePolicy(sourceId))
        assertEquals(retained, repository.book(retained.identity))
        val rejected = retained.copy(title = "Rejected")
        assertTrue(runCatching { repository.withSourceEnabledRevision(sourceId, 1) { repository.saveBook(rejected) } }.exceptionOrNull() is CancellationException)
        repository.saveSourceRemotePolicy(SourceRemotePolicy(sourceId, "publisher", "grant", "https://example.invalid"))
        repository.setSourceEnabled(sourceId, false)
        assertTrue(runCatching { repository.withSourceEnabledRevision(sourceId, 0) { repository.saveBook(rejected) } }.exceptionOrNull() is CancellationException)
        repository.setSourceEnabled(sourceId, true)
        assertTrue(runCatching { repository.withSourceEnabledRevision(sourceId, 0) { repository.saveBook(rejected) } }.exceptionOrNull() is CancellationException)
        assertEquals(retained, repository.book(retained.identity))
        repository.setFavoritesPullEnabled(sourceId, false)
        repository.setSourceEnabled(sourceId, true)
        val admitted = retained.copy(title = "Admitted current revision")
        repository.withSourceEnabledRevision(sourceId, 2) { repository.saveBook(admitted) }
        assertEquals(admitted, repository.book(retained.identity))
        assertEquals(2L, repository.sourceRemotePolicy(sourceId)?.sourceEnabledRevision)
    }

    @Test fun sourceRevisionGuardSerializesOptOutThroughMainAtomicFilePublication() = runBlocking {
        repository.saveSourceRemotePolicy(SourceRemotePolicy(sourceId, "publisher", "grant", "https://example.invalid"))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val staged = File.createTempFile("source-revision-", ".staged", context.cacheDir)
        val committed = File(staged.absolutePath + ".committed")
        val guardEntered = CompletableDeferred<Unit>()
        val releaseCommit = CompletableDeferred<Unit>()
        staged.writeText("admitted")
        try {
            withTimeout(5_000) {
                val publication = async(Dispatchers.IO) {
                    repository.withSourceEnabledRevision(sourceId, 0) {
                        guardEntered.complete(Unit)
                        releaseCommit.await()
                        withContext(Dispatchers.Main) { staged.renameTo(committed) }
                    }
                }
                guardEntered.await()
                val optOut = async(start = CoroutineStart.UNDISPATCHED) { repository.setSourceEnabled(sourceId, false) }
                assertFalse(optOut.isCompleted)
                releaseCommit.complete(Unit)
                assertTrue(publication.await())
                val disabled = requireNotNull(optOut.await())
                assertFalse(disabled.sourceEnabled)
                assertEquals(1L, disabled.sourceEnabledRevision)
                assertEquals("admitted", committed.readText())
                staged.writeText("retired")
                val rejected = runCatching {
                    repository.withSourceEnabledRevision(sourceId, 0) {
                        withContext(Dispatchers.Main) { staged.renameTo(committed) }
                    }
                }
                assertTrue(rejected.exceptionOrNull() is CancellationException)
                assertEquals("admitted", committed.readText())
                assertEquals("retired", staged.readText())
            }
        } finally {
            staged.delete()
            committed.delete()
        }
    }

    @Test fun retainedFavoritesReadUsesStoredOwnerWithoutAdoptingItOrRequiringEnabledOptions() = runBlocking {
        val storedAuthority = authority.copy(accountId = "stored-site-account")
        val storedObservation = ProtectedSourceObservation("{\"retained\":true}", 30_000)
        val retained = book("retained-cold")
        repository.saveSourceRemotePolicy(SourceRemotePolicy(sourceId, "publisher", "grant", "https://example.invalid"))
        repository.publishProtectedMirror(mirror(retained), storedAuthority, storedObservation) {}
        repository.setSourceEnabled(sourceId, false)
        repository.setFavoritesPullEnabled(sourceId, false)

        val freshRepository = RoomLibraryRepository(fixture.database)
        val expected = authority.copy(ownerGeneration = 99, accountId = null)
        assertNull(freshRepository.protectedFavoritesSnapshot(expected) {})
        val restored = requireNotNull(freshRepository.retainedProtectedFavoritesSnapshot(expected) {})
        assertEquals(storedAuthority, restored.first)
        assertEquals(listOf(retained.identity), restored.second.books.map { it.book.identity })
        assertEquals(storedObservation, restored.third)
        assertNull(freshRepository.protectedFavoritesSnapshot(expected) {})
        assertFalse(freshRepository.replaceProtectedFavoritesObservation(expected, "[]") {})
        val unchanged = requireNotNull(repository.protectedFavoritesSnapshot(storedAuthority) {})
        assertEquals(restored.second, unchanged.first)
        assertEquals(storedObservation, unchanged.second)
        assertTrue(repository.libraryEntries().isEmpty())
    }

    @Test fun retainedFavoritesReadRejectsEveryStableProofMismatchAndNeverFallsBackToLegacyMirror() = runBlocking {
        val storedAuthority = authority.copy(accountId = "stored-site-account")
        repository.publishProtectedMirror(mirror(book("protected")), storedAuthority, ProtectedSourceObservation("[]", 30_000)) {}
        val expected = authority.copy(ownerGeneration = 99, accountId = null)
        listOf(
            expected.copy(sourceId = "$sourceId.other"),
            expected.copy(packageSha256 = "c".repeat(64)),
            expected.copy(effectiveGrantFingerprint = "different-grant"),
            expected.copy(credentialAuthorityHmac = "d".repeat(64)),
            expected.copy(credentialRevision = "different-custody-revision"),
        ).forEach { mismatch -> assertNull(repository.retainedProtectedFavoritesSnapshot(mismatch) {}) }
        val legacySourceId = "$sourceId.legacy"
        val legacy = book("legacy").copy(identity = BookIdentity.Remote(legacySourceId, "legacy"))
        repository.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(legacySourceId, "Legacy source",
            listOf(RemoteMirrorBookSnapshot(legacy, null)), emptyList(), Instant.ofEpochSecond(30), expected.durableOwner))
        assertNull(repository.retainedProtectedFavoritesSnapshot(expected.copy(sourceId = legacySourceId)) {})
        assertEquals(listOf(legacy.identity), repository.remoteMirrorSnapshot(legacySourceId, expected.durableOwner)?.books?.map { it.book.identity })
        assertEquals(listOf(book("protected").identity), repository.protectedMirrorSnapshot(storedAuthority) {}?.books?.map { it.book.identity })
    }

    @Test fun protectedPublicationsFenceOnlyTheirCapturedOptionsAndRetainCachedContent() = runBlocking {
        repository.saveSourceRemotePolicy(SourceRemotePolicy(sourceId, "publisher", "grant", "https://example.invalid"))
        val retained = book("retained")
        val original = ProtectedSourceObservation("[]", 30_000)
        repository.publishProtectedMirror(mirror(retained), authority, original, 0, 0) {}
        repository.publishProtectedHistory(authority, original, 0) {}
        repository.setFavoritesPullEnabled(sourceId, false)
        val rejected = mirror(book("rejected"))
        assertTrue(runCatching { repository.publishProtectedMirror(rejected, authority, original, 0, 0) {} }.isFailure)
        repository.setFavoritesPullEnabled(sourceId, true)
        assertTrue(runCatching { repository.publishProtectedMirror(rejected, authority, original, 0, 0) {} }.isFailure)
        assertEquals(listOf(retained.identity), repository.protectedMirrorSnapshot(authority) {}?.books?.map { it.book.identity })
        assertNull(repository.book(book("rejected").identity))

        repository.setFavoritesPullEnabled(sourceId, false)
        val history = ProtectedSourceObservation("[{}]", 40_000)
        repository.publishProtectedHistory(authority, history, 0) {}
        assertEquals(history, repository.protectedHistory(authority) {})
        assertEquals(1, repository.updateProtectedMirrorBooks(authority, listOf(retained.copy(title = "Updated")), 0) {})
        repository.setSourceEnabled(sourceId, false)
        assertTrue(runCatching { repository.publishProtectedHistory(authority, original, 0) {} }.isFailure)
        assertTrue(runCatching { repository.updateProtectedMirrorBooks(authority, listOf(retained), 0) {} }.isFailure)
        repository.setSourceEnabled(sourceId, true)
        assertTrue(runCatching { repository.publishProtectedHistory(authority, original, 0) {} }.isFailure)
        assertTrue(runCatching { repository.updateProtectedMirrorBooks(authority, listOf(retained), 0) {} }.isFailure)
        assertEquals(history, repository.protectedHistory(authority) {})
        assertEquals("Updated", repository.book(retained.identity)?.title)

        repository.setSourceEnabled(sourceId, false)
        val settlement = book("accepted-write-settlement")
        repository.publishProtectedMirror(mirror(settlement), authority) {}
        assertEquals(listOf(settlement.identity), repository.protectedMirrorSnapshot(authority) {}?.books?.map { it.book.identity })
    }

    @Test fun completeMirrorAndOwnerCommitAtomicallyAndEveryOwnerDimensionIsChecked() = runBlocking {
        val first = book("first")
        val firstObservation = ProtectedSourceObservation("{\"first\":\"元数据已变化\"}", 30_000)
        repository.publishProtectedMirror(mirror(first), authority, firstObservation) {}
        val initial = requireNotNull(repository.protectedFavoritesSnapshot(authority) {})
        assertEquals(listOf(first.identity), initial.first.books.map { it.book.identity })
        assertEquals(firstObservation, initial.second)
        assertNull(repository.remoteMirrorSnapshot(sourceId, authority.durableOwner))
        listOf(authority.copy(packageSha256 = "c".repeat(64)), authority.copy(effectiveGrantFingerprint = "changed"),
            authority.copy(credentialAuthorityHmac = "d".repeat(64)), authority.copy(credentialRevision = "rotated"),
            authority.copy(ownerGeneration = 5), authority.copy(accountId = "different-site-account")).forEach { changed ->
            assertNull(repository.protectedMirrorSnapshot(changed) {})
            assertNull(repository.protectedFavoritesSnapshot(changed) {})
        }
        var admissions = 0
        val lateObservation = ProtectedSourceObservation("{\"late\":\"不得覆盖原观察\"}", 30_000)
        val result = runCatching { repository.publishProtectedMirror(mirror(book("late")), authority, lateObservation) {
            if (++admissions == 2) throw CancellationException("Retired before commit")
        } }
        assertTrue(result.isFailure)
        val afterCancellation = requireNotNull(repository.protectedFavoritesSnapshot(authority) {})
        assertEquals(listOf(first.identity), afterCancellation.first.books.map { it.book.identity })
        assertEquals(firstObservation, afterCancellation.second)
        assertNull(repository.book(book("late").identity))
        val replacement = authority.copy(accountId = "replacement-site-account", durableOwner = "owner-b")
        val replacementObservation = ProtectedSourceObservation("{\"replacement\":\"新账户独立观察\"}", 30_000)
        repository.publishProtectedMirror(mirror(book("replacement")).copy(durableOwner = replacement.durableOwner), replacement, replacementObservation) {}
        assertEquals(initial, repository.protectedFavoritesSnapshot(authority) {})
        val replaced = requireNotNull(repository.protectedFavoritesSnapshot(replacement) {})
        assertEquals(listOf(book("replacement").identity), replaced.first.books.map { it.book.identity })
        assertEquals(replacementObservation, replaced.second)
    }

    @Test fun retiredAuthorityCannotReadOrCopyEvenWhenItChangesAfterSnapshotSelection() = runBlocking {
        val saved = book("saved")
        repository.publishProtectedMirror(mirror(saved), authority) {}
        var current = authority
        var admissions = 0
        val result = runCatching { repository.protectedMirrorSnapshot(authority) {
            if (++admissions == 2) current = authority.copy(credentialAuthorityHmac = "c".repeat(64))
            check(current == authority)
        } }
        assertTrue(result.isFailure)
        assertNull(repository.protectedMirrorSnapshot(current) {})
        assertTrue(runCatching { repository.copyProtectedMirror(current, setOf(saved.identity as BookIdentity.Remote)) {} }.isFailure)
        assertNull(repository.libraryEntry(saved.identity))
    }

    @Test fun flatReplacementAndCopyNeverDeleteIndependentlyOrganizedBooks() = runBlocking {
        val saved = book("saved")
        repository.publishProtectedMirror(mirror(saved), authority) {}
        assertEquals(1, repository.copyProtectedMirror(authority, setOf(saved.identity as BookIdentity.Remote)) {})
        repository.publishProtectedMirror(mirror(), authority) {}
        assertTrue(repository.protectedMirrorSnapshot(authority) {}!!.books.isEmpty())
        assertTrue(repository.libraryEntry(saved.identity)!!.localMembership)
        assertEquals(saved.identity, repository.book(saved.identity)?.identity)
    }

    @Test fun historyImportIsMissingOnlyAndExplicitAdoptionPreservesSameChapterLocator() = runBlocking {
        val saved = book("history")
        val identity = saved.identity as BookIdentity.Remote
        val exact = ReaderLocator(DocumentIdentity(saved.identity, "chapter-1"), "paragraph", "e".repeat(64), 12,
            capturedAt = Instant.ofEpochSecond(40))
        repository.saveBook(saved)
        repository.saveProgress(ReadingProgress(saved.identity, exact))
        repository.publishProtectedHistory(authority, ProtectedSourceObservation("[]", 30_000)) {}
        val chapterStart = ReaderLocator(DocumentIdentity(saved.identity, "chapter-1"), chapterProgress = 0.0,
            capturedAt = Instant.ofEpochSecond(50))
        val preserved = repository.importProtectedHistory(authority, listOf(ProtectedHistoryImport(saved, chapterStart))) {}
        assertEquals(mapOf(identity to ProtectedHistoryImportOutcome.PRESERVED), preserved.outcomes)
        assertFalse(preserved.changed)
        assertEquals(exact, repository.progress(saved.identity)?.locator)
        val adopted = repository.importProtectedHistory(authority, listOf(ProtectedHistoryImport(saved, chapterStart, adopt = true))) {}
        assertEquals(mapOf(identity to ProtectedHistoryImportOutcome.IMPORTED), adopted.outcomes)
        assertTrue(adopted.changed)
        assertEquals(exact.copy(capturedAt = chapterStart.capturedAt), repository.progress(saved.identity)?.locator)
        val next = chapterStart.copy(document = DocumentIdentity(saved.identity, "chapter-2"), capturedAt = Instant.ofEpochSecond(60))
        val nextAdopted = repository.importProtectedHistory(authority, listOf(ProtectedHistoryImport(saved, next, adopt = true))) {}
        assertEquals(mapOf(identity to ProtectedHistoryImportOutcome.IMPORTED), nextAdopted.outcomes)
        assertTrue(nextAdopted.changed)
        assertEquals(LocatorPrecision.DEGRADED, repository.progress(saved.identity)?.locator?.precision)
        assertEquals(0.0, repository.progress(saved.identity)?.locator?.chapterProgress)
        assertEquals(30_000L, repository.protectedHistory(authority) {}?.observedAtEpochMilli)
    }

    @Test fun missingOnlyImportDoesNotInventProgressForExistingLocalVisit() = runBlocking {
        val saved = book("visited")
        val identity = saved.identity as BookIdentity.Remote
        val refreshed = saved.copy(title = "Website title")
        repository.saveBook(saved)
        repository.recordReaderVisit(saved.identity, Instant.ofEpochSecond(10))
        repository.publishProtectedHistory(authority, ProtectedSourceObservation("[]", 30_000)) {}
        val start = ReaderLocator(DocumentIdentity(saved.identity, "chapter"), chapterProgress = 0.0,
            capturedAt = Instant.ofEpochSecond(50))
        val preserved = repository.importProtectedHistory(authority, listOf(ProtectedHistoryImport(refreshed, start))) {}
        assertEquals(mapOf(identity to ProtectedHistoryImportOutcome.PRESERVED), preserved.outcomes)
        assertFalse(preserved.changed)
        assertNull(repository.progress(identity))
        assertEquals(saved, repository.book(identity))
        val missing = book("missing")
        val missingIdentity = missing.identity as BookIdentity.Remote
        val missingStart = start.copy(document = DocumentIdentity(missingIdentity, "chapter"))
        val mixed = repository.importProtectedHistory(authority, listOf(
            ProtectedHistoryImport(refreshed, start),
            ProtectedHistoryImport(missing, missingStart),
        )) {}
        assertEquals(mapOf(identity to ProtectedHistoryImportOutcome.PRESERVED,
            missingIdentity to ProtectedHistoryImportOutcome.IMPORTED), mixed.outcomes)
        assertTrue(mixed.changed)
        assertNull(repository.progress(identity))
        assertEquals(saved, repository.book(identity))
        assertEquals(Instant.ofEpochSecond(10), repository.readerHistoryEntry(identity)?.readerVisitedAt)
        assertEquals(missingStart, repository.progress(missingIdentity)?.locator)
        val adopted = repository.importProtectedHistory(authority, listOf(ProtectedHistoryImport(refreshed, start, adopt = true))) {}
        assertEquals(mapOf(identity to ProtectedHistoryImportOutcome.IMPORTED), adopted.outcomes)
        assertTrue(adopted.changed)
        assertEquals(start, repository.progress(identity)?.locator)
        assertEquals(refreshed, repository.book(identity))
    }

    @Test fun protectedHistoryNeverUsesAnotherOwnersPublication() = runBlocking {
        val ownerB = authority.copy(durableOwner = "owner-b")
        val a = ProtectedSourceObservation("a", 30_000)
        val b = ProtectedSourceObservation("b", 30_000)
        repository.publishProtectedHistory(authority, a) {}
        assertNull(repository.protectedHistory(ownerB) {})
        assertTrue(runCatching { repository.importProtectedHistory(ownerB, emptyList()) {} }.isFailure)
        repository.publishProtectedHistory(ownerB, b) {}
        assertEquals(a, repository.protectedHistory(authority) {})
        assertEquals(b, repository.protectedHistory(ownerB) {})
    }

    @Test fun historyAdoptionReportsPreservedWhenProgressIsKeptButMetadataCommits() = runBlocking {
        val tied = book("tied")
        val newer = book("newer")
        val existing = listOf(tied, newer).associate { saved ->
            val identity = saved.identity as BookIdentity.Remote
            val locator = ReaderLocator(DocumentIdentity(identity, "chapter-1"), "paragraph", "e".repeat(64), 12,
                capturedAt = Instant.ofEpochSecond(50))
            repository.saveBook(saved)
            repository.saveProgress(ReadingProgress(identity, locator))
            identity to locator
        }
        repository.publishProtectedHistory(authority, ProtectedSourceObservation("[]", 30_000)) {}
        val refreshed = listOf(tied, newer).map { it.copy(title = "Updated ${it.title}") }
        val result = repository.importProtectedHistory(authority, refreshed.map { saved ->
            val tiedTimestamp = saved.identity == tied.identity
            ProtectedHistoryImport(saved,
                ReaderLocator(DocumentIdentity(saved.identity, if (tiedTimestamp) "chapter-1" else "chapter-2"),
                    chapterProgress = 0.0, capturedAt = Instant.ofEpochSecond(if (tiedTimestamp) 50 else 49)),
                adopt = true)
        }) {}
        assertEquals(existing.keys.associateWith { ProtectedHistoryImportOutcome.PRESERVED }, result.outcomes)
        assertTrue(result.changed)
        refreshed.forEach { saved ->
            val identity = saved.identity as BookIdentity.Remote
            assertEquals(saved, repository.book(saved.identity))
            assertEquals(existing.getValue(identity), repository.progress(identity)?.locator)
        }
        assertEquals(30_000L, repository.protectedHistory(authority) {}?.observedAtEpochMilli)
    }

    @Test fun cancelledHistoryImportRollsBackEveryBookAndProgressWrite() = runBlocking {
        repository.publishProtectedHistory(authority, ProtectedSourceObservation("[]", 30_000)) {}
        val retained = book("retained")
        val retainedLocator = ReaderLocator(DocumentIdentity(retained.identity, "chapter"), "paragraph", "e".repeat(64), 12,
            capturedAt = Instant.ofEpochSecond(60))
        repository.saveBook(retained)
        repository.saveProgress(ReadingProgress(retained.identity, retainedLocator))
        val metadataOnly = ProtectedHistoryImport(retained.copy(title = "Cancelled metadata"),
            retainedLocator.copy(capturedAt = Instant.ofEpochSecond(50)), adopt = true)
        val items = listOf(book("one"), book("two")).map { saved -> ProtectedHistoryImport(saved,
            ReaderLocator(DocumentIdentity(saved.identity, "chapter"), chapterProgress = 0.0, capturedAt = Instant.ofEpochSecond(50))) }
        var admissions = 0
        assertTrue(runCatching { repository.importProtectedHistory(authority, items + metadataOnly) {
            if (++admissions == 2) throw CancellationException("Cancelled publication")
        } }.exceptionOrNull() is CancellationException)
        items.forEach { assertNull(repository.book(it.book.identity)); assertNull(repository.progress(it.book.identity)) }
        assertEquals(retained, repository.book(retained.identity))
        assertEquals(retainedLocator, repository.progress(retained.identity)?.locator)
    }

    @Test fun guardedBookMetadataRollsBackWhenAuthorityRetiresBeforeOrAfterDaoWrite() = runBlocking {
        listOf(1, 2).forEach { retiredAt ->
            val original = book("guarded-$retiredAt")
            repository.saveBook(original)
            val current = AtomicBoolean(true)
            val suspended = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            var admissions = 0
            val update = async {
                runCatching {
                    repository.saveBook(original.copy(title = "Rejected metadata")) {
                        if (++admissions == retiredAt) {
                            suspended.complete(Unit)
                            resume.await()
                        }
                        if (!current.get()) throw CancellationException("Native response retired")
                    }
                }.exceptionOrNull()
            }
            suspended.await()
            current.set(false)
            resume.complete(Unit)
            assertTrue(update.await() is CancellationException)
            assertEquals(original, repository.book(original.identity))
        }
    }

    @Test fun autoAdoptHistoryAdvancesOnlyWhenMissingOrStrictlyLaterAndRevalidatesInTransaction() = runBlocking {
        repository.publishProtectedHistory(authority, ProtectedSourceObservation("[]", 30_000)) {}
        val target = book("auto-adopt")
        val order = listOf("ch-1", "ch-2", "ch-3", "ch-4")

        // 1. Missing local progress -> adopts without confirmation.
        val loc2 = ReaderLocator(DocumentIdentity(target.identity, "ch-2"), chapterProgress = 0.0, capturedAt = Instant.ofEpochSecond(10))
        val r1 = repository.importProtectedHistory(
            authority,
            listOf(ProtectedHistoryImport(target, loc2, adopt = true, strictlyLaterDirectoryOrder = order, autoAdoptOnlyIfStrictlyLaterOrMissing = true)),
        ) {}
        assertEquals(ProtectedHistoryImportOutcome.IMPORTED, r1.outcomes[target.identity])
        assertEquals(0, r1.skippedDueToLocalProgress)
        assertEquals("ch-2", repository.progress(target.identity)?.locator?.document?.contentId)

        // 2. Strictly later chapter in complete directory -> adopts without confirmation.
        val loc4 = ReaderLocator(DocumentIdentity(target.identity, "ch-4"), chapterProgress = 0.0, capturedAt = Instant.ofEpochSecond(20))
        val r2 = repository.importProtectedHistory(
            authority,
            listOf(ProtectedHistoryImport(target, loc4, adopt = true, strictlyLaterDirectoryOrder = order, autoAdoptOnlyIfStrictlyLaterOrMissing = true)),
        ) {}
        assertEquals(ProtectedHistoryImportOutcome.IMPORTED, r2.outcomes[target.identity])
        assertEquals(0, r2.skippedDueToLocalProgress)
        assertEquals("ch-4", repository.progress(target.identity)?.locator?.document?.contentId)

        // 3. Same chapter preserves local intra-chapter progress without flagging confirmation.
        val loc4Mid = ReaderLocator(DocumentIdentity(target.identity, "ch-4"), chapterProgress = 0.6, capturedAt = Instant.ofEpochSecond(25))
        repository.saveProgress(ReadingProgress(target.identity, loc4Mid))
        val loc4Start = ReaderLocator(DocumentIdentity(target.identity, "ch-4"), chapterProgress = 0.0, capturedAt = Instant.ofEpochSecond(30))
        val r3 = repository.importProtectedHistory(
            authority,
            listOf(ProtectedHistoryImport(target, loc4Start, adopt = true, strictlyLaterDirectoryOrder = order, autoAdoptOnlyIfStrictlyLaterOrMissing = true)),
        ) {}
        assertEquals(ProtectedHistoryImportOutcome.PRESERVED, r3.outcomes[target.identity])
        assertEquals(0, r3.skippedDueToLocalProgress)
        assertEquals(0.6, requireNotNull(repository.progress(target.identity)?.locator?.chapterProgress), 0.0001)

        // 4. Local already further ahead (ch-4 vs remote ch-3) -> never silently regresses, reports skippedDueToLocalProgress = 1.
        val loc3 = ReaderLocator(DocumentIdentity(target.identity, "ch-3"), chapterProgress = 0.0, capturedAt = Instant.ofEpochSecond(40))
        val r4 = repository.importProtectedHistory(
            authority,
            listOf(ProtectedHistoryImport(target, loc3, adopt = true, strictlyLaterDirectoryOrder = order, autoAdoptOnlyIfStrictlyLaterOrMissing = true)),
        ) {}
        assertEquals(ProtectedHistoryImportOutcome.PRESERVED, r4.outcomes[target.identity])
        assertEquals(1, r4.skippedDueToLocalProgress)
        assertEquals("ch-4", repository.progress(target.identity)?.locator?.document?.contentId)
    }
}
