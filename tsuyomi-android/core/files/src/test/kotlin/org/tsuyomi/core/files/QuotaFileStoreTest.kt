/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.files

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class QuotaFileStoreTest {
    private lateinit var temporaryRoot: File
    private lateinit var roots: StorageRoots

    @Before
    fun setUp() {
        temporaryRoot = Files.createTempDirectory("tsuyomi-files-test").toFile()
        roots = StorageRoots(
            noBackupDirectory = File(temporaryRoot, "no-backup"),
            cacheDirectory = File(temporaryRoot, "cache"),
        )
    }

    @After
    fun tearDown() {
        temporaryRoot.deleteRecursively()
    }

    @Test
    fun durableSetStaysOldThroughVerificationAndFailedCommit() = runBlocking {
        fun open() = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "chapters", StorageQuota(12, 4), recoverable = true)
        val store = open()
        val old = byteArrayOf(1, 2)
        store.write("page/one", old)
        val replacement = mapOf("page/one" to byteArrayOf(3, 4), "index" to byteArrayOf(5))
        fun assertOld() {
            assertArrayEquals(old, open().read("page/one"))
            assertEquals(null, open().read("index"))
        }
        assertFalse(store.replaceVerified(replacement, verify = {
            assertOld()
            open().write("unrelated", byteArrayOf(7))
            false
        }) { error("Failed readback cannot reach publication") })
        assertOld()
        assertFalse(store.replaceVerified(replacement, verify = {
            File(store.directory(), "page/one").writeBytes(byteArrayOf(4, 3))
            true
        }) { error("Corrupt durable body must not publish") })
        assertOld()
        val denied = runCatching { store.replaceVerified(mapOf("page/one" to ByteArray(12)), { true }) { it() } }
        assertTrue(denied.exceptionOrNull() is StorageException)
        assertOld()
        val entered = CompletableDeferred<Unit>()
        val job = async { store.replaceVerified(replacement, { true }) {
            entered.complete(Unit)
            kotlinx.coroutines.awaitCancellation()
        } }
        entered.await()
        assertOld()
        job.cancelAndJoin()
        assertOld()
        assertTrue(store.replaceVerified(replacement, { true }) { publish -> assertOld(); publish() })
        replacement.forEach { (path, value) -> assertArrayEquals(value, open().read(path)) }
        assertArrayEquals(byteArrayOf(7), open().read("unrelated"))
    }

    @Test
    fun reopeningInterruptedPublicationRestoresOnlyPendingTargets() {
        for (committed in listOf(false, true)) {
            val name = "restart-$committed"
            val dir = File(roots.directory(StorageRoot.NO_BACKUP), name)
            val journal = File(dir, if (committed) ".replacement-committed" else ".replacement-pending")
            fun seed(path: String, value: String) {
                val file = File(dir, path)
                file.parentFile!!.mkdirs()
                file.writeText(value)
            }
            seed("page/one", "new")
            seed("page/two", "sibling")
            seed("index", "partial")
            seed("${journal.name}/old/page/one", "old")
            seed("${journal.name}/absent/index", "")
            val store = QuotaFileStore(roots, StorageRoot.NO_BACKUP, name, StorageQuota(128, 3), recoverable = true)
            assertEquals(if (committed) "new" else "old", store.read("page/one")?.decodeToString())
            assertEquals(if (committed) "partial" else null, store.read("index")?.decodeToString())
            assertEquals("sibling", store.read("page/two")?.decodeToString())
            assertFalse(journal.exists())
        }
    }

    @Test
    fun interruptedDownloadReclaimsOnlyFilesOutsideCommittedSet() = runBlocking {
        for (committed in listOf(false, true)) {
            val name = "reclaim-$committed"
            val dir = File(roots.noBackupDirectory, name)
            val images = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "images-$committed", StorageQuota(3, 3))
            for (path in listOf("prior", "unrelated", "new")) images.write(path, byteArrayOf(1))
            fun marker(path: String) {
                val file = File(dir, path)
                file.parentFile!!.mkdirs()
                check(file.createNewFile())
            }
            val stale = File(images.directory(), ".second.image.1c4c968a-4946-4d92-b717-2d9a489bdd29.tmp")
            stale.writeBytes(byteArrayOf(7))
            marker(".replacement-unclaimed/media/new")
            marker(".replacement-unclaimed/media/unrelated")
            val state = if (committed) "committed" else "pending"
            marker(".replacement-$state/accepted/media/new")
            val store = QuotaFileStore(roots, StorageRoot.NO_BACKUP, name, StorageQuota(1, 1), recoverable = true,
                reclaim = { group, path -> assertEquals("media", group); images.delete(path) })
            assertEquals(committed, images.read("new") != null)
            assertEquals(null, images.read("unrelated"))
            assertArrayEquals(byteArrayOf(1), images.read("prior"))
            val claim = store.claim("media", "next")
            images.write("next", byteArrayOf(2))
            assertTrue(store.replaceVerified(mapOf("chapter" to byteArrayOf(1)), { true }, listOf(claim)) { it() })
            assertFalse(File(dir, ".replacement-unclaimed/media/next").exists())
            assertArrayEquals(byteArrayOf(2), images.read("next"))
            assertFalse(stale.exists())
            val reused = store.claim("media", "retained")
            assertTrue(store.replaceVerified(emptyMap(), { true }, listOf(reused)) { it() })
            assertFalse(File(dir, ".replacement-unclaimed/media/retained").exists())
            assertArrayEquals(byteArrayOf(1), store.read("chapter"))
        }
    }

    @Test
    fun quotaReservationPrecedesFinalAuthorityAndDenialKeepsTarget() = runBlocking {
        var evicted = false
        val store = QuotaFileStore(roots, StorageRoot.CACHE, "guard-final-move", StorageQuota(6, 2),
            deleteFile = { file -> file.delete().also { evicted = it } })
        val original = byteArrayOf(1, 2, 3)
        store.write("target", original)
        store.write("disposable", original)
        var guarded = false
        val failure = runCatching {
            store.writeWithReservedQuota("target", ByteArray(6), preflight = { assertFalse(evicted) }) {
                assertTrue(evicted)
                guarded = true
                throw kotlinx.coroutines.CancellationException("Retired at the owner fence")
            }
        }.exceptionOrNull()
        assertTrue(guarded)
        assertTrue(failure is kotlinx.coroutines.CancellationException)
        assertArrayEquals(original, store.read("target"))
        assertEquals(listOf("target"), store.entries().map(StoredFile::relativePath))
    }

    @Test
    fun cancellationDuringFinalQuotaCleanupCannotReplaceThePreviousTarget() = runBlocking {
        var cancelWrite: (() -> Unit)? = null
        val store = QuotaFileStore(roots, StorageRoot.CACHE, "cancel-final-move", StorageQuota(6, 2),
            deleteFile = { file -> file.delete().also { if (it) cancelWrite?.invoke() } })
        val original = byteArrayOf(1, 2, 3)
        store.write("target", original)
        store.write("disposable", byteArrayOf(4, 5, 6))
        val write = async(start = CoroutineStart.UNDISPATCHED) {
            val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
            cancelWrite = { requireNotNull(job).cancel() }
            store.writeSuspending("target", ByteArray(6)) { it() }
        }
        assertTrue(runCatching { write.await() }.exceptionOrNull() is kotlinx.coroutines.CancellationException)
        assertArrayEquals(original, store.read("target"))
        assertEquals(listOf("target"), store.entries().map(StoredFile::relativePath))
        assertEquals(1, store.directory().walkTopDown().count { it.isFile })
    }

    @Test
    fun suspendedCommitKeepsOldDataAndRevalidatesConcurrentCacheQuota() = runBlocking {
        val store = QuotaFileStore(roots, StorageRoot.CACHE, "suspended-cache", StorageQuota(7, 2))
        val concurrentStore = QuotaFileStore(roots, StorageRoot.CACHE, "suspended-cache", StorageQuota(7, 2))
        store.write("target", byteArrayOf(1, 2, 3))
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val write = async(start = CoroutineStart.UNDISPATCHED) {
            store.writeSuspending("target", byteArrayOf(4, 5, 6, 7, 8)) { move ->
                entered.complete(Unit)
                release.await()
                move()
            }
        }
        try {
            entered.await()
            assertArrayEquals(byteArrayOf(1, 2, 3), store.read("target"))
            assertEquals(listOf("target"), store.entries().map(StoredFile::relativePath))
            assertEquals(listOf("target"), concurrentStore.entries().map(StoredFile::relativePath))
            concurrentStore.write("concurrent", byteArrayOf(9, 9, 9, 9))
            assertArrayEquals(byteArrayOf(1, 2, 3), store.read("target"))
            release.complete(Unit)
            write.await()
            assertArrayEquals(byteArrayOf(4, 5, 6, 7, 8), store.read("target"))
            assertEquals(null, store.read("concurrent"))
            assertEquals(listOf("target"), store.entries().map(StoredFile::relativePath))
        } finally { release.complete(Unit); write.cancelAndJoin() }
    }

    @Test
    fun suspendedDurableCommitRejectsNewQuotaStateWithoutLosingEitherFile() = runBlocking {
        val store = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "suspended-durable", StorageQuota(7, 2))
        val original = byteArrayOf(1, 2, 3)
        val concurrent = byteArrayOf(9, 9, 9, 9)
        store.write("target", original)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val write = async(start = CoroutineStart.UNDISPATCHED) {
            runCatching {
                store.writeSuspending("target", ByteArray(5)) { move ->
                    entered.complete(Unit)
                    release.await()
                    move()
                }
            }
        }
        try {
            entered.await()
            store.write("concurrent", concurrent)
            release.complete(Unit)
            assertTrue(write.await().exceptionOrNull() is StorageException)
            assertArrayEquals(original, store.read("target"))
            assertArrayEquals(concurrent, store.read("concurrent"))
            assertEquals(2, store.directory().walkTopDown().count { it.isFile })
        } finally { release.complete(Unit); write.cancelAndJoin() }
    }

    @Test
    fun overlappingStoresRespectReplacementDeleteAndRelocationDuringAuthorityWait() = runBlocking {
        val quota = StorageQuota(6, 2)
        val first = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "overlap", quota)
        val second = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "overlap", quota)
        first.write("old", ByteArray(4))
        first.writeSuspending("saved", ByteArray(5)) { replace ->
            assertTrue(second.relocate("old", "moved"))
            assertTrue(second.delete("moved"))
            second.writeSuspending("other", byteArrayOf(7)) { it() }
            replace()
        }
        assertArrayEquals(ByteArray(5), second.read("saved"))
        assertArrayEquals(byteArrayOf(7), first.read("other"))
        assertStorageFailure { second.write("other", byteArrayOf(8, 9)) }
        assertArrayEquals(byteArrayOf(7), first.read("other"))
    }

    @Test
    fun suspendedCommitCancellationOrDenialRemovesOnlyItsStageWithoutEviction() = runBlocking {
        for (cancel in listOf(false, true)) {
            val store = QuotaFileStore(roots, StorageRoot.CACHE, "suspended-rejected-$cancel", StorageQuota(6, 2))
            val original = byteArrayOf(1, 2, 3)
            val retained = byteArrayOf(4, 5, 6)
            store.write("target", original)
            store.write("retained", retained)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val write = async(start = CoroutineStart.UNDISPATCHED) {
                runCatching {
                    store.writeSuspending("target", ByteArray(6)) {
                        entered.complete(Unit)
                        release.await()
                        throw IllegalStateException("retired")
                    }
                }
            }
            try {
                entered.await()
                assertArrayEquals(original, store.read("target"))
                if (cancel) write.cancelAndJoin() else {
                    release.complete(Unit)
                    assertTrue(write.await().exceptionOrNull() is IllegalStateException)
                }
                assertArrayEquals(original, store.read("target"))
                assertArrayEquals(retained, store.read("retained"))
                assertEquals(2, store.directory().walkTopDown().count { it.isFile })
            } finally { release.complete(Unit); write.cancelAndJoin() }
        }
    }

    @Test
    fun cacheCleanupEvictsLeastRecentlyUsedEntryDeterministically() {
        val store = QuotaFileStore(
            roots = roots,
            root = StorageRoot.CACHE,
            namespace = "chapter-cache",
            quota = StorageQuota(maxBytes = 8, maxEntries = 2),
            clockMillis = { 10L },
        )

        store.write("a", byteArrayOf(1, 1, 1, 1))
        store.write("b", byteArrayOf(2, 2, 2, 2))
        assertArrayEquals(byteArrayOf(1, 1, 1, 1), store.read("a"))
        store.write("c", byteArrayOf(3, 3, 3, 3))

        val remaining = store.entries()
        assertEquals(listOf("a", "c"), remaining.map(StoredFile::relativePath))
        assertEquals(8L, remaining.sumOf(StoredFile::byteCount))
        assertEquals(null, store.read("b"))
    }

    @Test
    fun writeFailsWithoutReplacingDataWhenUndeletableEntryPreventsQuota() {
        val store = QuotaFileStore(
            roots = roots,
            root = StorageRoot.CACHE,
            namespace = "chapter-cache",
            quota = StorageQuota(maxBytes = 8, maxEntries = 2),
            deleteFile = { file -> file.name != "pinned" && file.delete() },
        )
        val originalBytes = byteArrayOf(1, 1, 1, 1)
        val pinnedBytes = byteArrayOf(2, 2, 2, 2)
        store.write("target", originalBytes)
        store.write("pinned", pinnedBytes)

        assertStorageFailure { store.write("target", ByteArray(8)) }

        assertEquals(
            listOf(StoredFile("pinned", 4), StoredFile("target", 4)),
            store.entries(),
        )
        assertArrayEquals(originalBytes, store.read("target"))
        assertArrayEquals(pinnedBytes, store.read("pinned"))
    }

    @Test
    fun cacheQuotaFailureMayDiscardOnlyDisposableEntriesAndKeepsPreviousTarget() {
        val store = QuotaFileStore(
            roots = roots,
            root = StorageRoot.CACHE,
            namespace = "chapter-cache-partial",
            quota = StorageQuota(maxBytes = 12, maxEntries = 3),
            deleteFile = { file -> file.name != "pinned" && file.delete() },
        )
        val target = byteArrayOf(1, 1, 1, 1)
        store.write("target", target)
        store.write("old", byteArrayOf(2, 2, 2, 2))
        store.write("pinned", byteArrayOf(3, 3, 3, 3))

        assertStorageFailure { store.write("target", ByteArray(12)) }

        assertArrayEquals(target, store.read("target"))
        assertEquals(null, store.read("old"))
        assertArrayEquals(byteArrayOf(3, 3, 3, 3), store.read("pinned"))
    }

    @Test
    fun durableQuotaFailureNeverEvictsExistingEntries() {
        val store = QuotaFileStore(
            roots = roots,
            root = StorageRoot.NO_BACKUP,
            namespace = "source-state-durable",
            quota = StorageQuota(maxBytes = 12, maxEntries = 3),
        )
        val target = byteArrayOf(1, 1, 1, 1)
        store.write("target", target)
        store.write("old", byteArrayOf(2, 2, 2, 2))
        store.write("pinned", byteArrayOf(3, 3, 3, 3))

        assertStorageFailure { store.write("target", ByteArray(12)) }

        assertArrayEquals(target, store.read("target"))
        assertArrayEquals(byteArrayOf(2, 2, 2, 2), store.read("old"))
        assertArrayEquals(byteArrayOf(3, 3, 3, 3), store.read("pinned"))
    }

    @Test
    fun rejectedCommitPreservesPreviousTargetAndRemovesTemporaryFile() {
        val store = QuotaFileStore(roots, StorageRoot.CACHE, "search-cache", StorageQuota(64, 2))
        store.write("result", byteArrayOf(1, 2, 3))

        try {
            store.write("result", byteArrayOf(4, 5, 6)) { throw IllegalStateException("retired") }
            throw AssertionError("Expected commit rejection")
        } catch (_: IllegalStateException) {
            assertArrayEquals(byteArrayOf(1, 2, 3), store.read("result"))
            assertEquals(listOf("result"), store.entries().map(StoredFile::relativePath))
        }
    }


    @Test
    fun durableCleanupReportsOverageWithoutEvictingData() {
        val store = QuotaFileStore(
            roots = roots,
            root = StorageRoot.NO_BACKUP,
            namespace = "source-state-cleanup",
            quota = StorageQuota(maxBytes = 4, maxEntries = 1),
        )
        store.write("kept", byteArrayOf(1, 1, 1, 1))
        File(store.directory(), "legacy").writeBytes(byteArrayOf(2, 2, 2, 2))

        val result = store.cleanup()

        assertEquals(CleanupResult(0, 0, 2, 8), result)
        assertArrayEquals(byteArrayOf(1, 1, 1, 1), store.read("kept"))
        assertArrayEquals(byteArrayOf(2, 2, 2, 2), store.read("legacy"))
    }
    @Test
    fun rejectsEscapingPathsBeforeAnyWrite() {
        val store = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "source-state", StorageQuota(64, 2))

        assertInvalidPath { store.write("../outside", byteArrayOf(1)) }
        assertInvalidPath { store.write("nested/../../outside", byteArrayOf(1)) }
        assertInvalidPath { store.read("./outside") }
        assertFalse(File(temporaryRoot, "outside").exists())
    }

    @Test
    fun noBackupStoreAlwaysUsesConfiguredNoBackupRoot() {
        val store = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "source-state", StorageQuota(64, 2))
        store.write("state", byteArrayOf(7))

        assertTrue(store.directory().canonicalPath.startsWith(roots.noBackupDirectory.canonicalPath))
        assertFalse(store.directory().canonicalPath.startsWith(roots.cacheDirectory.canonicalPath))
    }

    @Test
    fun persistentIncrementalInventoryTracksWritesDeletesRelocatesAcrossOperations() = runBlocking {
        val durable = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "incremental-durable", StorageQuota(10, 3),
            incrementalIndex = true)
        durable.write("a", byteArrayOf(1, 2, 3, 4))
        durable.write("b", byteArrayOf(5, 6, 7, 8))
        assertTrue(durable.relocate("b", "b2"))
        assertTrue(durable.delete("a"))
        durable.writeSuspending("c", byteArrayOf(9, 10, 11, 12, 13, 14)) { it() }
        assertStorageFailure { durable.write("d", byteArrayOf(1)) }
        assertEquals(listOf("b2", "c"), durable.entries().map(StoredFile::relativePath))

        val cache = QuotaFileStore(roots, StorageRoot.CACHE, "incremental-cache", StorageQuota(8, 2),
            clockMillis = { 20L }, incrementalIndex = true)
        cache.write("x", byteArrayOf(1, 2, 3, 4))
        cache.write("y", byteArrayOf(5, 6, 7, 8))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), cache.read("x"))
        cache.write("z", byteArrayOf(9, 10, 11, 12))
        assertEquals(listOf("x", "z"), cache.entries().map(StoredFile::relativePath))
        // Appending under quota pressure via writeSuspending evicts cleanly inside commit without rescanning.
        cache.writeSuspending("w", byteArrayOf(1, 2, 3, 4)) { commit -> commit() }
        assertEquals(listOf("w", "z"), cache.entries().map(StoredFile::relativePath))
    }

    @Test
    fun nonIncrementalStoreNeverRetainsInventoryAfterQuotaRejection() {
        val store = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "non-inc-quota", StorageQuota(64, 2), incrementalIndex = false)
        val dir = store.directory()
        val ext1 = File(dir, "ext1").apply { writeText("1") }
        val ext2 = File(dir, "ext2").apply { writeText("2") }
        assertStorageFailure { store.write("candidate", byteArrayOf(9)) }
        ext1.delete()
        ext2.delete()
        store.write("a", byteArrayOf(1))
        val ext3 = File(dir, "ext3").apply { writeText("3") }
        // Even with a subsequent external file filling quota back to 2 entries, non-incremental write detects it on disk.
        assertStorageFailure { store.write("b", byteArrayOf(2)) }
        ext3.delete()
        store.write("b", byteArrayOf(2))
        assertEquals(listOf("a", "b"), store.entries().map(StoredFile::relativePath))
    }

    private fun assertInvalidPath(action: () -> Unit) {
        try {
            action()
            throw AssertionError("Expected invalid path rejection")
        } catch (_: IllegalArgumentException) {
            // Expected: public path input may not escape the namespace.
        }
    }

    private fun assertStorageFailure(action: () -> Unit) {
        try {
            action()
            throw AssertionError("Expected storage quota failure")
        } catch (_: StorageException) {
            // Expected: the write cannot establish the requested quota invariant.
        }
    }
}
