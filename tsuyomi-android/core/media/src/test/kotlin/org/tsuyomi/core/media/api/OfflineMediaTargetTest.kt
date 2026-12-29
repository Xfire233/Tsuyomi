/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.media.api

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageException
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots

class OfflineMediaTargetTest {
    private val root = Files.createTempDirectory("tsuyomi-offline-media").toFile()
    private val roots = StorageRoots(File(root, "data"), File(root, "cache"))
    private val namespace = "offline-cover-${"a".repeat(24)}"
    private val name = "${"b".repeat(64)}.image"
    private val quota = StorageQuota(128, 4)
    private val journal = QuotaFileStore(roots, StorageRoot.NO_BACKUP, "chapters", quota, recoverable = true,
        reclaim = { group, key -> OfflineMediaTarget.recover(roots, group, key) })

    private fun open(location: StorageRoots = roots) = QuotaFileStore(location, StorageRoot.NO_BACKUP, namespace, quota)

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun reopenedWriterAdoptsPendingImageWithoutAdoptingSameNameInAnotherRoot() = runBlocking {
        val original = open()
        val reopened = open(roots.copy(noBackupDirectory = File(root, "cache/../data")))
        val separate = open(roots.copy(noBackupDirectory = File(root, "other")))
        val bytes = byteArrayOf(1, 2)
        val rejected = OfflineMediaTarget()
        rejected.track({ journal }) {
            OfflineMediaTarget.install(original, name, rejected, null, false) { original.write(name, bytes) }
            OfflineMediaTarget.removeCorrupt(reopened, name, bytes)
            assertArrayEquals(bytes, original.read(name))
            val accepted = OfflineMediaTarget()
            accepted.track({ journal }) {
                OfflineMediaTarget.install(reopened, name, accepted, null, false) { error("Late miss overwrote image") }
                assertSame(rejected.claims.single(), accepted.claims.single())
                val unrelated = OfflineMediaTarget()
                unrelated.track {
                    OfflineMediaTarget.install(separate, name, unrelated, null, false) { separate.write(name, byteArrayOf(3)) }
                }
                assertNull(separate.read(name))
                assertTrue(journal.replaceVerified(emptyMap(), { true }, accepted.claims) { publish ->
                    publish()
                    accepted.accept()
                })
            }
        }
        assertArrayEquals(bytes, reopened.read(name))
    }

    @Test
    fun lateMissCannotMistakeAnInvalidEntryForAConcurrentPublication() = runBlocking {
        val store = open()
        val sibling = "$name/child"
        store.write(sibling, byteArrayOf(7))
        val failure = runCatching {
            OfflineMediaTarget.install(open(), name, null, null, false) { error("Overwrote invalid entry") }
        }.exceptionOrNull()
        assertTrue(failure is StorageException)
        assertArrayEquals(byteArrayOf(7), store.read(sibling))
    }

    @Test
    fun refusedClaimCannotPublishAndInterruptedWriterReleasesItsOwnImage() = runBlocking {
        val store = open()
        val held = journal.claim(namespace, name)
        val target = OfflineMediaTarget()
        val failure = runCatching {
            target.track({ journal }) {
                OfflineMediaTarget.install(store, name, target, null, false) { error("Published without a claim") }
            }
        }.exceptionOrNull()
        assertTrue(failure is StorageException)
        held.release()
        val interrupted = OfflineMediaTarget()
        var moved = false
        val interruptedWrite = runCatching {
            interrupted.track({ journal }) {
                OfflineMediaTarget.install(store, name, interrupted, null, false) {
                    store.write(name, byteArrayOf(1))
                    moved = true
                    error("Interrupted after move")
                }
            }
        }.exceptionOrNull()
        assertTrue(moved && interruptedWrite is IllegalStateException)
        assertNull(open().read(name))
        journal.claim(namespace, name).release()
    }
}
