/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.time.Instant
import java.util.UUID
import java.util.concurrent.Executor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.tsuyomi.core.database.RemoteMirrorReplaceRequest
import org.tsuyomi.core.database.RoomLibraryRepository
import org.tsuyomi.core.database.TsuyomiDatabase
import org.tsuyomi.core.database.libraryMirrorSummary
import org.tsuyomi.core.preferences.LibraryPreferencesRepository
import org.tsuyomi.feature.library.LibraryUpdateFilter
import org.tsuyomi.feature.library.SystemLibraryFilter
import org.tsuyomi.feature.library.projectedEntries
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.LibraryBook
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.librarydomain.ReadingProgress
import org.tsuyomi.shared.librarydomain.RemoteMirrorBookSnapshot
import org.tsuyomi.shared.librarydomain.UnresolvedUpdate
import org.tsuyomi.shared.locator.DocumentIdentity
import org.tsuyomi.shared.locator.ReaderLocator
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.smartshelf.SmartPredicate
import org.tsuyomi.shared.smartshelf.SmartRule
import org.tsuyomi.shared.smartshelf.SmartRuleNode

@RunWith(AndroidJUnit4::class)
class LibrarySubscriptionInstrumentedTest {
    private fun withRetainedShelf(block: suspend CoroutineScope.(RoomLibraryRepository, LibraryFlowController) -> Unit) = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val database = Room.inMemoryDatabaseBuilder(context, TsuyomiDatabase::class.java).build()
        val prefsJob = SupervisorJob()
        val file = File(context.cacheDir, "library-${UUID.randomUUID()}.preferences_pb")
        val preferences = LibraryPreferencesRepository(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + prefsJob), produceFile = { file }))
        val repo = RoomLibraryRepository(database)
        try {
            block(repo, LibraryFlowController(repo, preferences))
        } finally {
            prefsJob.cancelAndJoin()
            database.close()
            file.delete()
        }
    }

    private fun failRead(): Nothing = throw android.database.sqlite.SQLiteException("controlled read failure")

    @Test
    fun lastInvalidatedPinDoesNotHideAnotherSourcesMirrorUpdate() = withRetainedShelf { repo, shelf ->
        val owner = "private:fixture"
        val pin = LibraryBook(BookIdentity.Remote("fixture.pin", "a"), "A", Instant.EPOCH, Instant.EPOCH)
        val mirror = LibraryBook(BookIdentity.Remote("fixture.mirror", "b"), "B", Instant.EPOCH, Instant.EPOCH)
        repo.addToLibrary(pin)
        repo.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest("fixture.mirror", "Fixture",
            listOf(RemoteMirrorBookSnapshot(mirror, null)), emptyList(), Instant.EPOCH,
            durableOwner = owner, membershipComplete = true))
        shelf.configureMirrorSummaries { repo.libraryMirrorSummary(it, owner) }
        shelf.updateUnresolved(listOf(pin, mirror).map {
            UnresolvedUpdate(it.identity as BookIdentity.Remote, it.title, "anchor", emptyList(), listOf("new"), null, 1L)
        }, null)
        shelf.reload("failed")
        shelf.setUpdateFilter(LibraryUpdateFilter.UPDATES_ONLY)
        assertEquals(2, shelf.state.projectedEntries().size)
        shelf.releaseBookLists(retainCaller = true)
        repo.saveBook(pin.copy(title = "changed"))
        shelf.bookChanged(pin.identity, ShelfChange.Metadata)
        fun assertMirror() {
            val state = shelf.rootScreenState()
            assertFalse(state.loading)
            assertEquals(null, state.failure)
            assertEquals(listOf(mirror.identity), state.projectedEntries().map { it.book.identity })
        }
        assertMirror()
        shelf.configureMirrorSummaries { failRead() }
        shelf.reload("failed")
        assertEquals("failed", shelf.state.refreshFailure)
        assertMirror()
        shelf.setUpdateFilter(LibraryUpdateFilter.ALL)
        assertEquals("failed", shelf.state.failure)
        assertTrue(shelf.state.projectedEntries().isEmpty())
        shelf.setUpdateFilter(LibraryUpdateFilter.UPDATES_ONLY)
        assertMirror()
        shelf.dismissRefreshFailure("failed")
        shelf.configureMirrorSummaries { repo.libraryMirrorSummary(it, owner) }
        shelf.setUpdateFilter(LibraryUpdateFilter.ALL)
        assertFalse(shelf.state.loading)
        assertEquals("changed", shelf.state.projectedEntries().single().book.title)
    }

    @Test
    fun manualWritesPreserveOtherMembershipsAndPartialFoldersCannotProveAbsence() = withRetainedShelf { repo, shelf ->
        val source = "fixture.manual"
        val first = LibraryBook(BookIdentity.Remote(source, "a"), "A", Instant.EPOCH, Instant.EPOCH)
        val other = LibraryBook(BookIdentity.Remote(source, "b"), "B", Instant.EPOCH, Instant.EPOCH)
        val pins = setOf(first.identity, other.identity)
        repo.addToLibrary(first)
        repo.addToLibrary(other)
        repo.createManualCollectionWithMemberships(LibraryCollection("old", CollectionKind.MANUAL, "Old", null, 0), pins)
        repo.createManualCollectionWithMemberships(LibraryCollection("new", CollectionKind.MANUAL, "New", null, 1), emptySet())
        repo.createSmartCollection(LibraryCollection("smart", CollectionKind.SMART, "Smart", null, 2),
            SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.InManualCollection(setOf("new")))))
        shelf.reload("failed")
        shelf.selectCollection("old")
        shelf.reload("failed")
        shelf.selectTab(SystemLibraryFilter.ALL)
        assertEquals(0, shelf.state.collectionCounts["smart"])
        shelf.configureSourceReconciliationOwners { failRead() }
        shelf.longPressBook(first.identity)
        assertTrue(shelf.addSelectionToCollection("new", "failed"))
        assertEquals("failed", shelf.state.refreshFailure)
        assertEquals(pins, shelf.state.entries.map { it.book.identity }.toSet())
        assertEquals(mapOf("old" to 2), shelf.state.collectionCounts)
        shelf.selectCollection("old")
        assertEquals(pins, shelf.state.entries.map { it.book.identity }.toSet())
        repo.saveBook(first.copy(title = "changed"))
        shelf.bookChanged(first.identity, ShelfChange.Metadata)
        assertEquals(listOf(other.identity), shelf.state.entries.map { it.book.identity })
        shelf.configureSourceReconciliationOwners { null }
        shelf.selectTab(SystemLibraryFilter.ALL)
        assertEquals(mapOf("old" to 2, "new" to 1, "smart" to 1), shelf.state.collectionCounts)
        shelf.configureSourceReconciliationOwners { failRead() }
        repo.removeFromLibrary(first.identity)
        shelf.bookChanged(first.identity, ShelfChange.Unpin)
        shelf.reload("failed")
        assertEquals("failed", shelf.state.refreshFailure)
        assertEquals(null, shelf.state.collectionCounts["old"])
        assertEquals(listOf(other.identity), shelf.state.entries.map { it.book.identity })
    }

    @Test
    fun committedMetadataCannotReturnThroughRetainedCardsOrUpdateSnapshots() = withRetainedShelf { repo, shelf ->
        val source = "fixture.retained"
        val owner = "private:fixture"
        fun book(id: String) = LibraryBook(BookIdentity.Remote(source, id), id, Instant.EPOCH, Instant.EPOCH)
        val rewritten = book("rewritten")
        val safe = book("safe")
        val mirror = book("mirror")
        val pins = setOf(rewritten.identity, safe.identity)
        val updates = listOf(safe, mirror).map {
            UnresolvedUpdate(it.identity as BookIdentity.Remote, it.title, "anchor", emptyList(), listOf("new"), null, 1L)
        }
        suspend fun replace(vararg books: LibraryBook) = repo.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(
            source, "Fixture", books.map { RemoteMirrorBookSnapshot(it, null) }, emptyList(), Instant.EPOCH,
            durableOwner = owner, membershipComplete = true))
        withTimeout(30_000) {
            repo.setSourceAvailability(source, "1", true, 1L)
            for (pin in listOf(rewritten, safe)) {
                repo.addToLibrary(pin)
                repo.setReadLater(pin.identity, true)
                repo.recordReaderVisit(pin.identity, Instant.ofEpochSecond(1))
            }
            repo.createManualCollectionWithMemberships(LibraryCollection("manual", CollectionKind.MANUAL, "Manual", null, 0), pins)
            repo.createSmartCollection(LibraryCollection("smart", CollectionKind.SMART, "Smart", null, 1),
                SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf(source)))))
            replace(rewritten, mirror)
            shelf.configureMirrorSummaries { repo.libraryMirrorSummary(it, owner) }
            shelf.configureSourceReconciliationOwners { owner }
            shelf.updateUnresolved(updates, null)
            shelf.reload("failed")
            shelf.setUpdateFilter(LibraryUpdateFilter.UPDATES_ONLY)
            assertEquals(setOf(safe.identity, mirror.identity), shelf.state.projectedEntries().map { it.book.identity }.toSet())
            shelf.releaseBookLists(retainCaller = true)
            shelf.longPressBook(mirror.identity)
            repo.saveBook(mirror.copy(title = "new mirror"))
            shelf.bookChanged(mirror.identity, ShelfChange.Metadata)
            fun assertSafeUpdates() {
                assertEquals(listOf(safe.identity), shelf.rootScreenState().projectedEntries().map { it.book.identity })
                assertFalse(mirror.identity in shelf.updatePresentationBooks)
                assertTrue(shelf.state.selectedBookIds.isEmpty())
                assertEquals(null, shelf.state.collectionCounts["smart"])
                assertEquals(2, shelf.state.collectionCounts["manual"])
            }
            assertSafeUpdates()
            shelf.updateUnresolved(updates, null)
            shelf.configureMirrorSummaries { failRead() }
            shelf.reload("failed")
            assertEquals("failed", shelf.state.refreshFailure)
            assertSafeUpdates()
            shelf.configureMirrorSummaries { repo.libraryMirrorSummary(it, owner) }
            shelf.reload("failed")
            assertEquals("new mirror", shelf.state.updateOnlyEntries.single().book.title)
            repo.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(source, "Fixture",
                listOf(RemoteMirrorBookSnapshot(rewritten.copy(title = "partial"), null)), emptyList(), Instant.EPOCH,
                durableOwner = owner, membershipComplete = false))
            shelf.mirrorPublished(source, setOf(rewritten.identity as BookIdentity.Remote), MirrorPublication.MERGE)
            assertEquals("new mirror", shelf.state.updateOnlyEntries.single().book.title)
            assertFalse(shelf.state.entries.any { it.book.identity == rewritten.identity })
            shelf.reload("failed")
            shelf.setUpdateFilter(LibraryUpdateFilter.ALL)
            shelf.selectTab(SystemLibraryFilter.CONTINUE)
            shelf.selectTab(SystemLibraryFilter.READ_LATER)
            shelf.selectCollection("manual")
            shelf.reload("failed")
            assertEquals(pins, shelf.state.entries.map { it.book.identity }.toSet())
            shelf.openOrToggleEntry(shelf.state.entries.single { it.book.identity == rewritten.identity })
            // Suspend after Room returned the old folder rows. A late successful read
            // cannot put those rows back after a replacement committed elsewhere.
            val pending = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            shelf.configureSourceReconciliationOwners {
                pending.complete(Unit)
                resume.await()
                owner
            }
            val oldRead = launch { shelf.reload("failed") }
            withTimeout(10_000) { pending.await() }
            replace(rewritten.copy(title = "new pin", coverUrl = "https://fixture.invalid/new.png"))
            shelf.mirrorPublished(source, setOf(rewritten.identity as BookIdentity.Remote), MirrorPublication.REPLACE)
            fun assertSafePin() {
                assertEquals(listOf(safe.identity), shelf.state.entries.map { it.book.identity })
                assertEquals(null, shelf.selectedEntry)
                assertTrue(shelf.state.updateOnlyEntries.isEmpty())
            }
            assertSafePin()
            resume.complete(Unit)
            oldRead.join()
            assertSafePin()
            for (page in shelf.primaryTabStates().values) {
                assertEquals(listOf(safe.identity), page.entries.map { it.book.identity })
            }
            shelf.releaseBookLists(retainCaller = true)
            shelf.configureSourceReconciliationOwners { failRead() }
            shelf.reload("failed")
            assertEquals("failed", shelf.state.refreshFailure)
            assertSafePin()
            shelf.configureSourceReconciliationOwners { owner }
            shelf.reload("failed")
            assertEquals("new pin", shelf.state.entries.single { it.book.identity == rewritten.identity }.book.title)
        }
    }

    @Test
    fun activePagesReadOnlyChangedCardsAndDoNotHydrateMirrorCounts() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val reads = mutableListOf<Pair<String, Int>>()
        fun drain() = synchronized(reads) { reads.toList().also { reads.clear() } }
        val database = Room.inMemoryDatabaseBuilder(context, TsuyomiDatabase::class.java)
            .setQueryCallback({ sql, args ->
                if (sql.trimStart().startsWith("SELECT", true)) synchronized(reads) { reads.add(sql to args.size) }
            }, Executor { it.run() }).build()
        val prefsJob = SupervisorJob()
        val file = File(context.cacheDir, "library-${UUID.randomUUID()}.preferences_pb")
        val preferences = LibraryPreferencesRepository(PreferenceDataStoreFactory.create(
            scope = CoroutineScope(Dispatchers.IO + prefsJob), produceFile = { file }))
        val repo = RoomLibraryRepository(database)
        val controller = LibraryFlowController(repo, preferences)
        val source = "fixture.subscription"
        val owner = "private:fixture"
        fun book(index: Int) = LibraryBook(BookIdentity.Remote(source, "id$index"), "Book $index", Instant.EPOCH, Instant.EPOCH)
        suspend fun progress(index: Int, second: Long) {
            val id = book(index).identity
            repo.saveProgress(ReadingProgress(id, ReaderLocator(document = DocumentIdentity(id, "chapter"),
                blockId = "block", characterOffset = second.toInt(), bookProgress = 0.5, capturedAt = Instant.ofEpochSecond(second))))
        }
        suspend fun until(predicate: () -> Boolean) = withTimeout(10_000) {
            while (controller.state.loading || controller.state.refreshing || !predicate()) delay(10)
            assertEquals(null, controller.state.failure)
            assertEquals(null, controller.state.refreshFailure)
        }
        val target = book(0).identity
        suspend fun checkDelta(second: Long) {
            drain()
            progress(0, second)
            until { controller.state.entries.any { it.book.identity == target && it.progress?.updatedAt?.epochSecond == second } }
            val statements = drain()
            assertFalse(statements.any { it.first.contains("FROM books INNER JOIN library_entries", true) })
            val positions = statements.filter { it.first.contains("FROM reading_progress WHERE identity_key IN", true) }
            assertEquals(listOf(1), positions.map { it.second })
        }
        try {
            fun restoredAll() = LibraryFlowController.restored(repo, preferences, "STANDARD", "", "", "ALL",
                "GRID", "SMART", "false", "3", "17", "CHIPS")
            val restored = restoredAll()
            val picker = launch { restored.observe(Routes.CollectionBookPicker, null, "failed") { true } }
            try {
                withTimeout(10_000) {
                    while (restored.state.loading) delay(10)
                }
                val empty = restored.collectionBookPickerState(emptySet())
                assertEquals(null, empty.failure)
                assertTrue(empty.entries.isEmpty())
            } finally { picker.cancelAndJoin() }
            repo.setSourceAvailability(source, "1", true, 1L)
            repeat(48) { index ->
                if (index < 24) repo.addToLibrary(book(index)) else repo.saveBook(book(index))
                repo.recordReaderVisit(book(index).identity, Instant.ofEpochSecond(index.toLong() + 1))
            }
            repo.createManualCollectionWithMemberships(LibraryCollection("manual", CollectionKind.MANUAL, "Manual", null, 0),
                (0 until 24).mapTo(linkedSetOf()) { book(it).identity })
            repo.createSmartCollection(LibraryCollection("smart", CollectionKind.SMART, "Smart", null, 1),
                SmartRule(root = SmartRuleNode.Predicate(SmartPredicate.SourceIn(setOf(source)))))
            repo.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(source, "Fixture",
                List(96) { RemoteMirrorBookSnapshot(book(100 + it), null) }, emptyList(), Instant.EPOCH,
                durableOwner = owner, membershipComplete = true))
            val cold = restoredAll()
            val selection = launch { cold.observe(Routes.CollectionBookPicker, null, "failed") { true } }
            try {
                withTimeout(10_000) { while (cold.state.loading) delay(10) }
                val page = cold.collectionBookPickerState(setOf(target))
                assertEquals((0 until 24).mapTo(hashSetOf()) { book(it).identity }, page.entries.map { it.book.identity }.toSet())
                assertEquals(setOf(target), page.selectedBookIds)
            } finally { selection.cancelAndJoin() }
            val returning = launch { cold.observe(Routes.Library, null, "failed") { true } }
            try {
                withTimeout(10_000) { while (cold.state.entries.isEmpty()) delay(10) }
                assertEquals(3, cold.state.firstVisibleIndex)
                assertEquals(17, cold.state.firstVisibleOffset)
                assertTrue(cold.state.selectedBookIds.isEmpty())
            } finally { returning.cancelAndJoin() }
            controller.configureMirrorSummaries { repo.libraryMirrorSummary(it, owner) }
            controller.configureSourceReconciliationOwners { owner }
            drain()
            val home = launch { controller.observe(Routes.Library, null, "failed") { true } }
            try {
                until { controller.state.entries.size == 24 }
                assertEquals(96, controller.state.mirrorShortcuts.single().count)
                assertEquals(mapOf("manual" to 24, "smart" to 120), controller.state.collectionCounts)
                val initial = drain()
                assertFalse(initial.any { it.first.contains("JOIN remote_mirror_items i ON i.source_id = b.source_id", true) })
                assertFalse(initial.any { it.first.contains("FROM reader_history", true) })
                assertEquals(listOf(24), initial.filter { it.first.contains("SELECT b.*, le.local_pin", true) }.map { it.second })
                checkDelta(100)
                controller.selectTab(SystemLibraryFilter.CONTINUE)
                until { controller.state.entries.size == 48 }
                assertEquals((47 downTo 0).map { book(it).identity }, controller.state.entries.map { it.book.identity })
                assertTrue(drain().count { it.first.contains("FROM remote_library_reconciliation", true) } <= 1)
                checkDelta(101)
                repo.recordReaderVisit(target, Instant.ofEpochSecond(200))
                until { controller.state.entries.first().book.identity == target }
                val done = CompletableDeferred<Unit>()
                var fallback = false
                controller.openFromShelf(this, controller.state.entries.first(), { true }, {
                    try { awaitCancellation() } finally { done.complete(Unit) }
                }, { fallback = true; true })
                controller.selectTab(SystemLibraryFilter.ALL)
                withTimeout(5_000) { done.await() }
                assertFalse(fallback)
            } finally { home.cancelAndJoin() }
            for ((index, id) in listOf("manual", "smart").withIndex()) {
                controller.selectCollection(id)
                val folder = launch { controller.observe(Routes.LibraryCollection, id, "failed") { true } }
                try {
                    until { controller.state.entries.size == if (index == 0) 24 else 120 }
                    checkDelta(300L + index)
                } finally { folder.cancelAndJoin() }
            }
            // Detail has no shelf observer. A committed replacement must retire the old smart
            // result even if the very next read fails.
            controller.releaseBookLists(retainCaller = true)
            val removed = book(100).identity
            assertTrue(controller.state.entries.any { it.book.identity == removed })
            repo.saveRemoteMirrorSnapshot(RemoteMirrorReplaceRequest(source, "Fixture", emptyList(), emptyList(),
                Instant.ofEpochSecond(400), durableOwner = owner, membershipComplete = true))
            controller.mirrorPublished(source, emptySet(), MirrorPublication.REPLACE)
            assertFalse(controller.state.entries.any { it.book.identity == removed })
            controller.configureMirrorSummaries { throw android.database.sqlite.SQLiteException("controlled read failure") }
            val failed = launch { controller.observe(Routes.LibraryCollection, "smart", "failed") { true } }
            try {
                withTimeout(10_000) { while (controller.state.refreshFailure == null) delay(10) }
                assertEquals("failed", controller.state.refreshFailure)
                assertEquals((0 until 24).map { book(it).identity }.toSet(), controller.state.entries.map { it.book.identity }.toSet())
            } finally { failed.cancelAndJoin() }
            controller.configureMirrorSummaries { repo.libraryMirrorSummary(it, owner) }
            val recovered = launch { controller.observe(Routes.LibraryCollection, "smart", "failed") { true } }
            try {
                until { controller.state.refreshFailure == null && controller.state.entries.size == 24 }
                assertEquals((0 until 24).map { book(it).identity }.toSet(), controller.state.entries.map { it.book.identity }.toSet())
            } finally { recovered.cancelAndJoin() }
        } finally {
            prefsJob.cancelAndJoin()
            database.close()
            file.delete()
        }
    }
}
