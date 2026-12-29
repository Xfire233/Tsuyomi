/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.database

import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.time.Instant
import java.util.concurrent.Executor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.database.room.RemoteLibraryReconciliationEntity
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.librarydomain.LocalPublicationFormat
import org.tsuyomi.shared.librarydomain.LocalPublicationMetadata
import org.tsuyomi.shared.librarydomain.ProgressWriteResult
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.smartshelf.SmartPredicate
import org.tsuyomi.shared.smartshelf.SmartRule
import org.tsuyomi.shared.smartshelf.SmartRuleNode

@RunWith(AndroidJUnit4::class)
class RoomLibraryProjectionInstrumentedTest {
    @Volatile private var onQuery: ((String) -> Unit)? = null
    private val statements = mutableListOf<String>()
    private val database = Room.inMemoryDatabaseBuilder(
        InstrumentationRegistry.getInstrumentation().targetContext, TsuyomiDatabase::class.java,
    ).allowMainThreadQueries().setQueryCallback({ sql, _ ->
        val trimmed = sql.trimStart()
        onQuery?.invoke(trimmed)
        if (!sql.contains("room_table_modification_log", ignoreCase = true)) {
            synchronized(statements) { statements.add(trimmed) }
        }
    }, Executor { it.run() }).build()
    private val repository = RoomLibraryRepository(database)
    private val at = Instant.ofEpochSecond(1_700_000_000, 123)

    @After
    fun close() = database.close()

    private fun drain(): List<String> = synchronized(statements) { statements.toList().also { statements.clear() } }

    @Test
    fun historyBatchesPreserveExplicitVisitsNanosAndIdentityTiesAcrossPages() = runBlocking {
        val ids = (0..256).map { BookIdentity.Remote("fixture.source", it.toString().padStart(3, '0')) }
        database.withTransaction {
            for (id in ids.asReversed()) {
                repository.saveBook(LibraryBook(id, "Same", at, at))
                repository.recordReaderVisit(id, at)
            }
            repository.saveProgress(progress(ids.first(), "finished", 90, 1.0, at.plusSeconds(3)))
            repository.recordReaderVisit(ids.last(), at.plusNanos(1))
        }
        val legacy = BookIdentity.Remote("other.source", "000")
        repository.saveBook(LibraryBook(legacy, "Same", at, at))
        repository.saveProgress(progress(legacy, "legacy", 20, 0.2, at.minusNanos(1)))
        val invalid = BookIdentity.Remote("other.source", "invalid")
        repository.saveBook(LibraryBook(invalid, "Invalid", at, at))
        val dao = database.libraryDao()
        dao.insertProgressIfAbsent(requireNotNull(dao.progressByIdentityKey(legacy.storageKey)).copy(
            identityKey = invalid.storageKey, remoteBookId = invalid.remoteBookId, characterOffset = -1,
        ))
        drain()
        val history = repository.readerHistoryEntries()
        val reads = drain().filter { it.startsWith("SELECT", true) }
        assertTrue(reads.size in 1..7)
        assertEquals(listOf(ids.last()) + ids.dropLast(1) + legacy, history.map { it.book.identity })
        assertEquals(at, history[1].readerVisitedAt)
        assertEquals(1.0, history[1].progress?.locator?.bookProgress)
        assertFalse(history[1].localMembership)
        assertEquals(history.last(), repository.readerHistoryEntry(legacy))
        assertEquals(null, repository.readerHistoryEntry(invalid))
        repository.recordReaderVisit(invalid, at.plusSeconds(10))
        assertEquals(invalid, repository.readerHistoryEntries().first().book.identity)
        assertEquals(null, repository.readerHistoryEntry(invalid)?.progress)
    }

    @Test
    fun directCountsExcludeStaleNonPinsAndDoNotHydrateClosedShelves() = runBlocking {
        val first = BookIdentity.Remote("alpha.source", "same")
        val second = BookIdentity.Remote("bravo.source", "same")
        val local = BookIdentity.Local("f2b8ef64-9375-4fc1-b7c9-274b4beafed1")
        val stale = BookIdentity.Remote("retired.source", "same")
        for (id in listOf(first, second, stale)) repository.addToLibrary(LibraryBook(id, "Same", at, at))
        repository.addToLibrary(LibraryBook(local, "Same", at, at, localPublication =
            LocalPublicationMetadata(LocalPublicationFormat.EPUB, "a".repeat(64), 42, false)))
        repository.setSourceAvailability(first.sourceId, "1", true, 3)
        repository.setLocalTags(first, listOf("Zulu", "alpha"))
        repository.setRating(first, 4)
        repository.setReadLater(second, true)
        repository.setReadLater(stale, true)
        repository.createCollection(LibraryCollection("empty", CollectionKind.MANUAL, "Parent", null, 0))
        repository.createManualCollectionWithMemberships(LibraryCollection("full", CollectionKind.MANUAL, "Child", "empty", 0),
            linkedSetOf(second, local, first, stale))
        repository.createManualCollectionWithMemberships(LibraryCollection("one", CollectionKind.MANUAL, "One", null, 1), setOf(first))
        repository.createSmartCollection(LibraryCollection("smart", CollectionKind.SMART, "Smart", null, 2),
            SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.TitleContains(setOf("Same")))))
        database.libraryDao().unpinLibraryEntryByIdentityKey(stale.storageKey)
        drain()
        assertEquals(mapOf("empty" to 0, "full" to 3, "one" to 1), repository.manualCollectionCounts())
        assertEquals(1, drain().count { it.startsWith("SELECT", true) })
        assertEquals(mapOf("smart" to 3), repository.smartCollectionCounts(setOf("smart"), at, emptyMap(), emptyMap()))
        assertTrue(drain().count { it.startsWith("SELECT", true) } in 1..2)
        val members = repository.collectionEntries("full")
        assertTrue(drain().count { it.startsWith("SELECT", true) } in 1..5)
        assertEquals(listOf(second, local, first), members.map { it.book.identity })
        assertEquals(listOf("alpha", "Zulu"), members.last().localTags.toList())
        assertEquals(4, members.last().rating)
        assertTrue(members.last().sourceAvailable)
        assertFalse(members.first().sourceAvailable)
        assertEquals(setOf(first.sourceId, second.sourceId), repository.pinnedSourceIds())
        repository.reorderLibrary(listOf(second, first, local))
        assertEquals(listOf(second, first, local), repository.libraryEntries().map { it.book.identity })
        assertEquals(listOf(second, stale), repository.readLaterEntries().map { it.book.identity })
    }

    @Test
    fun reconciliationBatchesPreferActiveThenInsertionOrderWithoutCrossingActorOrSource() = runBlocking {
        val row = RemoteLibraryReconciliationEntity("pending", "fixture.source", "a", "digest", "1", "caps", 1,
            "PENDING_USER_ACTION", 10, 100, null, durableOwner = "owner")
        val active = row.copy(id = "active", state = "UNRESOLVED", updatedAtEpochSecond = 1, operation = "MOVE",
            targetId = "t", revision = 7, credentialStorageRevision = "rev", capturedOwnerGeneration = 42)
        val last = row.copy(id = "last", remoteBookId = "b", state = "CANCELLED", updatedAtEpochSecond = 2)
        val rows = listOf(row, active, row.copy(id = "newer", state = "CONFIRMED"),
            last.copy(id = "older", updatedAtEpochSecond = 200), last,
            row.copy(id = "other", durableOwner = "other"), row.copy(id = "unknown", durableOwner = null),
            row.copy(id = "crossed", sourceId = "other.source"), row.copy(id = "not-requested", remoteBookId = "c"))
        for (record in rows) database.libraryDao().insertReconciliation(record)
        val ids = linkedSetOf("a").apply { repeat(897) { add("absent-$it") }; add("b") }
        drain()
        val result = repository.bookReconciliations(row.sourceId, ids, "owner")
        val reads = drain().filter { it.startsWith("SELECT", true) && it.contains("remote_library_reconciliation") }
        assertEquals(2, reads.size)
        assertTrue(reads.all { it.count { ch -> ch == '?' } <= 900 })
        assertEquals(mapOf("a" to active.toDomain(), "b" to last.toDomain()), result)
        assertEquals(result["a"], repository.bookReconciliation(row.sourceId, "a", "owner"))
        assertEquals("other", repository.bookReconciliations(row.sourceId, ids, "other")["a"]?.id)
        drain()
        for (owner in listOf(" ", LEGACY_UNOWNED_MIRROR_OWNER, "$LEGACY_UNOWNED_MIRROR_OWNER:conflict")) {
            assertTrue(repository.bookReconciliations(row.sourceId, ids, owner).isEmpty())
        }
        assertTrue(repository.bookReconciliations(row.sourceId, emptySet(), "owner").isEmpty())
        assertTrue(drain().none { it.contains("remote_library_reconciliation") })
    }

    @Test
    fun equalMountedMergeStillCommitsOrRollsBackProgressAndVisitWithoutTouchingBooks() = runBlocking {
        val id = BookIdentity.Remote("fixture.forum", "mounted")
        repository.saveBook(LibraryBook(id, "Title", at, at))
        val initial = repository.libraryInvalidations().first()
        assertTrue(initial.containsAll(setOf("books", "reading_progress", "reader_history", "smart_rules", "source_remote_policy")))
        val incoming = progress(id, "chapter", 2, 0.5, at)
        drain()
        var checks = 0
        val failure = runCatching {
            repository.saveMountedReaderProgress(incoming, at, bookMetadata = { requireNotNull(it).copy() }) {
                if (++checks == 8) throw CancellationException("retired before commit")
            }
        }
        assertTrue(failure.exceptionOrNull() is CancellationException)
        assertEquals(null, repository.readerHistoryEntry(id))
        assertEquals(null, repository.progress(id))
        assertEquals(ProgressWriteResult.APPLIED, repository.saveMountedReaderProgress(incoming, at,
            bookMetadata = { requireNotNull(it).copy() }) {})
        assertEquals(at, repository.readerHistoryEntry(id)?.readerVisitedAt)
        assertEquals(incoming, repository.progress(id))
        val bookWrites = drain().filter { sql ->
            (sql.startsWith("INSERT", true) || sql.startsWith("UPDATE", true)) && sql.contains("books", true)
        }
        assertTrue(bookWrites.isEmpty())
    }

    @Test
    fun libraryChangesTrackIdentityKeysCascadesAndRollbacks() = runBlocking {
        val id = BookIdentity.Remote("fixture.forum", "journaled")
        val local = BookIdentity.Local("e1b2c3d4-1234-4abc-9def-0123456789ab")
        repository.saveBook(LibraryBook(id, "Journal Title", at, at))
        repository.addToLibrary(LibraryBook(local, "Local Cascade", at, at, localPublication =
            LocalPublicationMetadata(LocalPublicationFormat.EPUB, "b".repeat(64), 99, true)))
        repository.withLibraryChanges { changes ->
            assertTrue(changes.unchanged())

            val newer = at.plusSeconds(10)
            assertEquals(ProgressWriteResult.APPLIED, repository.saveProgress(progress(id, "ch1", 1, 0.25, newer)))
            assertFalse(changes.unchanged())
            assertEquals(setOf("reading_progress") to setOf(id.storageKey), changes.take())
            assertTrue(changes.unchanged())

            // KEPT_EXISTING writes must not advance or dirty the change log.
            assertEquals(ProgressWriteResult.KEPT_EXISTING, repository.saveProgress(progress(id, "ch0", 0, 0.1, at)))
            assertTrue(changes.unchanged())

            val manualId = "manual-shelf-journal"
            repository.createManualCollectionWithMemberships(
                LibraryCollection(
                    collectionId = manualId,
                    kind = CollectionKind.MANUAL,
                    title = "Shelf",
                    parentCollectionId = null,
                    displayOrder = 0L,
                    createdAt = at,
                    updatedAt = at,
                ),
                setOf(id, local),
            )
            assertTrue(changes.take().first.containsAll(setOf("collections", "library_entries", "manual_collection_memberships")))

            // ON DELETE CASCADE from deleteLocalPublication must also notify manual_collection_memberships and library_entries.
            assertTrue(repository.deleteLocalPublication(local))
            val cascadeScopes = changes.take().first
            assertTrue(cascadeScopes.containsAll(setOf("books", "library_entries", "manual_collection_memberships")))

            assertTrue(repository.deleteCollection(manualId))
            assertTrue(changes.take().first.containsAll(setOf("collections", "manual_collection_memberships", "smart_rules")))
        }
    }

    @Test
    fun rolledBackAdmissionDoesNotDirtyLibraryChangesJournal() = runBlocking {
        val id = BookIdentity.Remote("fixture.forum", "rollback-journal")
        val remoteId = BookIdentity.Remote("fixture.source", "rollback-pin")
        repository.saveBook(LibraryBook(id, "Rollback Title", at, at))
        repository.withLibraryChanges { changes ->
            assertTrue(changes.unchanged())

            var mountedChecks = 0
            val incoming = progress(id, "ch1", 4, 0.4, at)
            val mountedFailure = runCatching {
                repository.saveMountedReaderProgress(incoming, at, bookMetadata = { requireNotNull(it).copy() }) {
                    if (++mountedChecks == 8) throw CancellationException("retired before commit")
                }
            }
            assertTrue(mountedFailure.exceptionOrNull() is CancellationException)
            assertEquals(null, repository.progress(id))
            assertEquals(null, repository.readerHistoryEntry(id))
            assertTrue(changes.unchanged())

            var pinChecks = 0
            val pinFailure = runCatching {
                repository.pinRemoteBook(
                    remoteId,
                    at,
                    missingBook = LibraryBook(remoteId, "Pin Rollback", at, at),
                ) {
                    if (++pinChecks == 2) throw IllegalStateException("retired before commit")
                }
            }
            assertTrue(pinFailure.exceptionOrNull() is IllegalStateException)
            assertEquals(null, repository.libraryEntry(remoteId))
            assertTrue(changes.unchanged())

            assertEquals(ProgressWriteResult.APPLIED, repository.saveMountedReaderProgress(incoming, at) {})
            assertFalse(changes.unchanged())
            val (scopes, keys) = changes.take()
            assertTrue(scopes.containsAll(setOf("reading_progress", "reader_history")))
            assertEquals(setOf(id.storageKey), keys)
            assertTrue(changes.unchanged())
        }
    }

    @Test
    fun unsubscribedWritesDoNotGrowChangeLogWhileSubsequentSubscriberCapturesUpdates() = runBlocking {
        val id = BookIdentity.Remote("fixture.forum", "idle-changelog")
        repository.saveBook(LibraryBook(id, "Idle Changelog Title", at, at))
        // Install TEMP triggers once by observing, then exit so 0 subscribers remain active.
        repository.withLibraryChanges { changes ->
            assertTrue(changes.unchanged())
        }
        val db = database.openHelper.writableDatabase
        fun changeLogCount(): Long = db.query("SELECT COUNT(*) FROM shelf_changed_log").use { cursor ->
            if (cursor.moveToFirst()) cursor.getLong(0) else 0L
        }
        assertEquals(0L, changeLogCount())

        // Writes performed while 0 subscribers are active must not accumulate rows in shelf_changed_log.
        for (step in 1..5) {
            assertEquals(
                ProgressWriteResult.APPLIED,
                repository.saveProgress(progress(id, "ch$step", step, 0.25, at.plusSeconds(step.toLong()))),
            )
        }
        assertEquals(0L, changeLogCount())

        // Re-subscribing afterwards still captures subsequent writes cleanly.
        repository.withLibraryChanges { changes ->
            assertTrue(changes.unchanged())
            assertEquals(
                ProgressWriteResult.APPLIED,
                repository.saveProgress(progress(id, "ch6", 6, 0.5, at.plusSeconds(10L))),
            )
            val (scopes, keys) = changes.take()
            assertEquals(setOf("reading_progress"), scopes)
            assertEquals(setOf(id.storageKey), keys)
            assertTrue(changes.unchanged())
        }
        assertEquals(0L, changeLogCount())
    }

    @Test
    fun cancelledRegistrationInWithLibraryChangesLeavesZeroActiveGateRowsOrChangeLogGrowth() = runBlocking {
        val id = BookIdentity.Remote("fixture.cancel", "reg-cancel")
        repository.saveBook(LibraryBook(id, "Reg Cancel Title", at, at))
        val cancelledInsideTx = kotlinx.coroutines.CompletableDeferred<Unit>()
        lateinit var observeJob: kotlinx.coroutines.Job
        onQuery = { sql ->
            if (sql.contains("INSERT OR IGNORE INTO shelf_changed_active", ignoreCase = true) && !cancelledInsideTx.isCompleted) {
                observeJob.cancel()
                cancelledInsideTx.complete(Unit)
            }
        }
        try {
            observeJob = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                repository.withLibraryChanges {
                    error("block must never be entered after cancellation during registration")
                }
            }
            kotlinx.coroutines.withTimeout(5_000) { cancelledInsideTx.await() }
            observeJob.join()
        } finally {
            onQuery = null
        }
        val db = database.openHelper.writableDatabase
        val activeCount = db.query("SELECT COUNT(*) FROM shelf_changed_active").use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
        assertEquals("shelf_changed_active must be empty after cancelled registration", 0L, activeCount)

        repository.saveProgress(progress(id, "ch1", 1, 0.1, at.plusSeconds(1L)))
        val logCount = db.query("SELECT COUNT(*) FROM shelf_changed_log").use { c -> if (c.moveToFirst()) c.getLong(0) else -1L }
        assertEquals("shelf_changed_log must not grow after cancelled registration", 0L, logCount)

        repository.withLibraryChanges { changes ->
            assertTrue(changes.unchanged())
            repository.saveProgress(progress(id, "ch2", 2, 0.2, at.plusSeconds(2L)))
            val (scopes, keys) = changes.take()
            assertEquals(setOf("reading_progress"), scopes)
            assertEquals(setOf(id.storageKey), keys)
        }
    }
}
