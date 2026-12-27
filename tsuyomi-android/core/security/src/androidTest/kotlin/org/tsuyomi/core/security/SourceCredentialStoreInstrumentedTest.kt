/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.security

import android.os.StrictMode
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.KeyStore
import java.security.MessageDigest
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SourceCredentialStoreInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val first = SourceCredentialPartition("fixture.source", HttpsOrigin("https://one.example"))
    private val second = SourceCredentialPartition("fixture.source", HttpsOrigin("https://two.example"))
    private val store = SourceCredentialStore(context)

    @After
    fun cleanUp() {
        store.delete(first)
        store.delete(second)
        KeyStore.getInstance("AndroidKeyStore").apply {
            load(null)
            if (containsAlias(SOURCE_CREDENTIAL_KEY_ALIAS)) deleteEntry(SOURCE_CREDENTIAL_KEY_ALIAS)
        }
    }

    @Test
    fun generatedAesGcmIvsAreTwelveBytesAndUnique() {
        val aead = AndroidKeyStoreAesGcm()
        val aad = first.aad()
        val ivs = (1..64).map { aead.encrypt(byteArrayOf(1), aad).iv }

        assertTrue(ivs.all { it.size == GCM_IV_BYTES })
        assertEquals(ivs.size, ivs.map { it.joinToString(separator = ",") }.toSet().size)
    }

    @Test
    fun cachePartitionSurvivesRefreshesAndOnlyRenewsOnDelete() {
        store.put(first, "session=one".toByteArray(StandardCharsets.UTF_8))
        val created = requireNotNull(store.getSnapshot(first))

        store.put(first, "session=two".toByteArray(StandardCharsets.UTF_8))
        val refreshed = requireNotNull(store.getSnapshot(first))
        assertEquals(created.cachePartitionId, refreshed.cachePartitionId)
        assertNotEquals(created.storageRevision, refreshed.storageRevision)

        store.put(first, "session=three".toByteArray(StandardCharsets.UTF_8), renewCachePartition = true)
        val renewed = requireNotNull(store.getSnapshot(first)).cachePartitionId
        assertNotEquals(created.cachePartitionId, renewed)

        assertTrue(store.delete(first))
        store.put(first, "session=four".toByteArray(StandardCharsets.UTF_8))
        assertNotEquals(renewed, requireNotNull(store.getSnapshot(first)).cachePartitionId)
    }

    @Test
    fun record_revision_is_live_and_matches_the_complete_authenticated_record() {
        assertNull(store.recordRevision(first))
        store.put(first, "session=one".encodeToByteArray())
        val record = requireNotNull(store.noBackupDirectory().listFiles())
            .single { it.isFile && it.name.endsWith(".record") }
        val expected = MessageDigest.getInstance("SHA-256").digest(record.readBytes())
            .joinToString(separator = "") { byte -> "%02x".format(byte) }

        val authenticated = requireNotNull(store.getSnapshot(first))
        assertEquals(expected, authenticated.storageRevision)
        assertEquals(expected, store.recordRevision(first))
        assertEquals(expected, SourceCredentialStore(context).recordRevision(first))
        assertEquals(expected, requireNotNull(store.getSnapshot(first)).storageRevision)

        assertTrue(store.delete(first))
        assertNull(store.recordRevision(first))
        store.put(first, "session=one".encodeToByteArray())
        assertNotEquals(expected, store.recordRevision(first))
    }

    @Test
    fun record_revision_does_not_decrypt_or_mask_authentication_unavailability() {
        val aead = FaultInjectingAead()
        val credentials = SourceCredentialStore(context, aead)
        credentials.put(first, byteArrayOf())
        val revision = requireNotNull(credentials.recordRevision(first))
        aead.decryptionFailure = CredentialStorageException(CredentialStorageError.UNAVAILABLE)

        repeat(2) { assertEquals(revision, credentials.recordRevision(first)) }
        assertEquals(0, aead.decryptions)
        assertEquals(CredentialStorageError.UNAVAILABLE, assertStorageFailure { credentials.getSnapshot(first) }.error)
        assertEquals(1, aead.decryptions)
        assertEquals(revision, credentials.recordRevision(first))

        aead.decryptionFailure = null
        repeat(2) { assertEquals(revision, requireNotNull(credentials.getSnapshot(first)).storageRevision) }
    }

    @Test
    fun same_iv_ciphertext_change_invalidates_revision_but_requires_authentication_to_delete() {
        store.put(first, "session=one".encodeToByteArray())
        val record = requireNotNull(store.noBackupDirectory().listFiles())
            .single { it.isFile && it.name.endsWith(".record") }
        val original = record.readBytes()
        val originalRevision = requireNotNull(store.getSnapshot(first)).storageRevision
        store.put(second, "session=two".encodeToByteArray())
        // Change ciphertext before the 16-byte GCM tag; retain the header, IV and tag verbatim.
        val ciphertextIndex = original.size - 17
        val changed = original.copyOf().apply { this[ciphertextIndex] = (this[ciphertextIndex].toInt() xor 1).toByte() }
        store.withExclusiveAccess {
            record.writeBytes(changed)
            store.invalidateMemoryCache(first)
        }
        assertArrayEquals(original.copyOf(ciphertextIndex), changed.copyOf(ciphertextIndex))
        assertArrayEquals(original.copyOfRange(ciphertextIndex + 1, original.size),
            changed.copyOfRange(ciphertextIndex + 1, changed.size))

        val changedRevision = requireNotNull(store.recordRevision(first))
        assertNotEquals(originalRevision, changedRevision)
        assertEquals(changedRevision, store.recordRevision(first))
        assertTrue(record.exists())
        assertEquals(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED,
            assertStorageFailure { store.getSnapshot(first) }.error)
        assertFalse(record.exists())
        assertNull(store.recordRevision(first))
        assertEquals("session=two", store.get(second)?.decodeToString())
    }

    @Test
    fun changed_ciphertext_cannot_reuse_an_authenticated_snapshot_without_a_revision_probe() {
        store.put(first, "session=original".encodeToByteArray())
        assertEquals("session=original", requireNotNull(store.getSnapshot(first)).plaintext.decodeToString())
        val record = requireNotNull(store.noBackupDirectory().listFiles())
            .single { it.isFile && it.name.endsWith(".record") }
        store.withExclusiveAccess {
            record.writeBytes(record.readBytes().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() })
            store.invalidateMemoryCache(first)
        }

        val other = SourceCredentialStore(context)
        assertEquals(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED,
            assertStorageFailure { other.getSnapshot(first) }.error)
        assertNull(store.getSnapshot(first))
    }

    @Test
    fun revisionProbeCannotRecreateAuthenticationAndMissingOriginsMustStayMissing() {
        val credentials = VerifiedBrowserSessionStore(store)
        credentials.put(first, VerifiedBrowserSession("session=original", "fixture-agent"))
        val generation = store.handoverState(first.sourceId).generation
        val origins = setOf(first.origin, second.origin)
        val versions = requireNotNull(credentials.readySnapshots(first.sourceId, generation, origins)).mapValues { it.value?.storageRevision }
        assertTrue(store.matchesReadySnapshots(first.sourceId, generation, versions))
        store.invalidateMemoryCache(first)
        assertEquals(versions[first.origin], store.recordRevision(first))
        assertFalse(store.matchesReadySnapshots(first.sourceId, generation, versions))
        requireNotNull(credentials.readySnapshots(first.sourceId, generation, origins))
        assertTrue(store.matchesReadySnapshots(first.sourceId, generation, versions))
        assertFalse(SourceCredentialStore(context, FaultInjectingAead()).matchesReadySnapshots(first.sourceId, generation, versions))
        credentials.put(second, VerifiedBrowserSession("session=second", "fixture-agent"))
        assertFalse(store.matchesReadySnapshots(first.sourceId, generation, versions))
    }

    @Test
    fun a_different_aead_cannot_borrow_an_authenticated_snapshot() {
        store.put(first, "session=original".encodeToByteArray())
        requireNotNull(store.getSnapshot(first))
        val unavailable = SourceCredentialStore(context, FaultInjectingAead().apply {
            decryptionFailure = CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        })

        assertEquals(CredentialStorageError.UNAVAILABLE,
            assertStorageFailure { unavailable.getSnapshot(first) }.error)
        assertEquals("session=original", store.get(first)?.decodeToString())
    }

    @Test
    fun returned_mutation_and_other_store_updates_cannot_leave_stale_snapshot_or_owner() {
        val other = SourceCredentialStore(context)
        store.put(first, "session=original".encodeToByteArray())
        store.observeDurableAccount(first, "publisher", "account-one")
        val returned = requireNotNull(store.getSnapshot(first))
        returned.plaintext.fill(0)
        assertEquals("session=original", other.get(first)?.decodeToString())
        assertEquals("account-one", other.durableAccount(first, "publisher"))

        val rollback = other.activationSnapshot(first)
        other.observeDurableAccount(first, "publisher", "account-two")
        assertEquals("account-two", store.durableAccount(first, "publisher"))
        other.restoreActivationSnapshot(first, rollback)
        assertEquals("account-one", store.durableAccount(first, "publisher"))
        other.put(first, "session=replaced".encodeToByteArray())
        assertEquals("session=replaced", store.get(first)?.decodeToString())
        assertEquals("account-one", store.durableAccount(first, "publisher"))
        assertTrue(other.delete(first))
        assertNull(store.getSnapshot(first))
        assertNull(store.durableAccount(first, "publisher"))
    }

    @Test
    fun legacyUnpartitionedRecordStillReadsAndUpgradesOnNextWrite() {
        val aead = AndroidKeyStoreAesGcm()
        val plaintext = "session=legacy".toByteArray(StandardCharsets.UTF_8)
        val encrypted = aead.encrypt(plaintext, first.aad())
        val digest = MessageDigest.getInstance("SHA-256")
            .digest("${first.sourceId}\u0000${first.origin.value}".toByteArray(StandardCharsets.UTF_8))
            .joinToString(separator = "") { byte -> "%02x".format(byte) }
        store.withExclusiveAccess {
            DataOutputStream(FileOutputStream(File(store.noBackupDirectory(), "$digest.record"))).use { output ->
                output.writeInt(0x54534352)
                output.writeShort(1)
                output.writeShort(1)
                output.writeByte(encrypted.iv.size)
                output.writeInt(encrypted.ciphertext.size)
                output.write(encrypted.iv)
                output.write(encrypted.ciphertext)
            }
            store.invalidateMemoryCache(first)
        }

        val legacy = requireNotNull(store.getSnapshot(first))
        assertArrayEquals(plaintext, legacy.plaintext)
        // A v1 record still reports the legacy digest (64 hex chars) until its next write upgrades it.
        assertEquals(64, legacy.cachePartitionId.length)

        store.put(first, plaintext)
        val upgraded = requireNotNull(store.getSnapshot(first)).cachePartitionId
        assertEquals(32, upgraded.length)
        assertNotEquals(legacy.cachePartitionId, upgraded)
        store.put(first, plaintext)
        assertEquals(upgraded, requireNotNull(store.getSnapshot(first)).cachePartitionId)
    }

    @Test
    fun copiedCiphertextCannotMoveToAnotherOriginAndOnlyTargetIsCleared() {
        val firstSecret = "session=first-secret".toByteArray(StandardCharsets.UTF_8)
        val secondSecret = "session=second-secret".toByteArray(StandardCharsets.UTF_8)
        store.put(first, firstSecret)
        val firstRecord = requireNotNull(store.noBackupDirectory().listFiles())
            .single { it.isFile && it.name.endsWith(".record") }
        store.put(second, secondSecret)
        val secondRecord = requireNotNull(store.noBackupDirectory().listFiles())
            .single { it.isFile && it.name.endsWith(".record") && it != firstRecord }
        store.withExclusiveAccess {
            secondRecord.writeBytes(firstRecord.readBytes())
            store.invalidateMemoryCache(second)
        }

        val failure = assertStorageFailure { store.get(second) }
        assertEquals(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED, failure.error)

        assertArrayEquals(firstSecret, store.get(first))
        assertNull(store.get(second))
    }

    @Test
    fun unavailableAeadDoesNotInvalidateExistingRecord() {
        val aead = FaultInjectingAead()
        val faultInjectingStore = SourceCredentialStore(context, aead)
        faultInjectingStore.put(first, byteArrayOf())
        val record = requireNotNull(faultInjectingStore.noBackupDirectory().listFiles())
            .single { it.isFile && it.name.endsWith(".record") }
        aead.decryptionFailure = CredentialStorageException(CredentialStorageError.UNAVAILABLE)

        val failure = assertStorageFailure { faultInjectingStore.get(first) }

        assertEquals(CredentialStorageError.UNAVAILABLE, failure.error)
        assertTrue(record.exists())
    }

    @Test
    fun deletingOnePartitionDoesNotAffectAnotherAndRecordsUseNoBackupDirectory() {
        val firstSecret = "session=first-secret".toByteArray(StandardCharsets.UTF_8)
        val secondSecret = "session=second-secret".toByteArray(StandardCharsets.UTF_8)
        store.put(first, firstSecret)
        store.put(second, secondSecret)

        assertTrue(store.noBackupDirectory().canonicalPath.startsWith(context.noBackupFilesDir.canonicalPath))
        assertTrue(store.delete(first))
        assertNull(store.get(first))
        assertArrayEquals(secondSecret, store.get(second))

        val ciphertext = store.noBackupDirectory().listFiles()
            ?.filter { it.isFile && it.name.endsWith(".record") }
            ?.flatMap { it.readBytes().asIterable() }
            ?.toByteArray()
            ?: byteArrayOf()
        assertFalse(String(ciphertext, StandardCharsets.ISO_8859_1).contains("session=second-secret"))
    }
    @Test
    fun snapshot_cache_partition_is_stable_per_record_and_changes_on_write() {
        val secret = "session=opaque-secret".toByteArray(StandardCharsets.UTF_8)
        store.put(first, secret)

        val initial = requireNotNull(store.getSnapshot(first))
        assertArrayEquals(secret, initial.plaintext)
        // A v2 record carries a 16-byte partition id (32-char hex), never the secret.
        assertEquals(32, initial.cachePartitionId.length)
        assertFalse(initial.cachePartitionId.contains("opaque-secret"))
        assertEquals(initial.cachePartitionId, requireNotNull(store.getSnapshot(first)).cachePartitionId)

        store.put(first, secret)
        assertEquals(initial.cachePartitionId, requireNotNull(store.getSnapshot(first)).cachePartitionId)

        store.put(first, secret, renewCachePartition = true)
        assertNotEquals(initial.cachePartitionId, requireNotNull(store.getSnapshot(first)).cachePartitionId)
    }

    @Test
    fun verified_browser_session_round_trips_inside_one_encrypted_partition() {
        val sessions = VerifiedBrowserSessionStore(store)
        sessions.put(first, VerifiedBrowserSession("session=accepted", "fixture-webview-agent/1"))

        val snapshot = requireNotNull(sessions.getSnapshot(first))

        assertEquals("session=accepted", snapshot.session.requestCookies)
        assertEquals("fixture-webview-agent/1", snapshot.session.userAgent)
        assertEquals(32, snapshot.cachePartitionId.length)
    }

    @Test
    fun durableAccountUsesProvenUidAndSurvivesOwnedCookieEvolutionButNotCredentialRetirement() = runBlocking {
        val sessions = VerifiedBrowserSessionStore(store)
        sessions.put(first, VerifiedBrowserSession("session=a; identity=one", "fixture-agent"))
        val created = requireNotNull(sessions.getSnapshot(first))
        sessions.observeDurableAccount(first, "publisher-a", "42")
        assertEquals("42", sessions.durableAccount(first, "publisher-a"))
        sessions.put(first, VerifiedBrowserSession("entirely-new-cookie=value", "new-agent"))
        val evolved = requireNotNull(sessions.getSnapshot(first))
        assertEquals(created.cachePartitionId, evolved.cachePartitionId)
        assertNotEquals(created.storageRevision, evolved.storageRevision)
        assertEquals("42", sessions.durableAccount(first, "publisher-a"))
        assertNull(sessions.durableAccount(first, "publisher-b"))
        val rollback = sessions.activationSnapshot(first)
        store.withMutation {
            sessions.transferDurableAccount(first, "publisher-a", "publisher-b")
            assertEquals("42", sessions.durableAccount(first, "publisher-b"))
            sessions.delete(first)
            assertNull(sessions.durableAccount(first, "publisher-b"))
            sessions.restoreActivationSnapshot(first, rollback)
        }
        assertEquals(evolved, sessions.getSnapshot(first))
        assertEquals("42", sessions.durableAccount(first, "publisher-a"))
        sessions.observeDurableAccount(first, "publisher-a", "99")
        assertEquals("99", sessions.durableAccount(first, "publisher-a"))
        sessions.delete(first)
        sessions.put(first, VerifiedBrowserSession("entirely-new-cookie=value", "new-agent"))
        assertNotEquals(created.cachePartitionId, sessions.getSnapshot(first)?.cachePartitionId)
        assertNull(sessions.durableAccount(first, "publisher-a"))
    }

    @Test
    fun legacy_owner_upgrades_only_after_authenticated_publisher_match_and_survives_rollback() {
        store.put(first, "session=legacy-owner".encodeToByteArray())
        val custody = requireNotNull(store.getSnapshot(first)).cachePartitionId
        val delegate = AndroidKeyStoreAesGcm()
        val legacyPayload = ByteArrayOutputStream().let { bytes ->
            DataOutputStream(bytes).use { it.writeUTF("publisher-a"); it.writeUTF("42") }
            bytes.toByteArray()
        }
        val encrypted = delegate.encrypt(legacyPayload, first.aad() + "durable-owner:$custody".encodeToByteArray())
        val record = requireNotNull(store.noBackupDirectory().listFiles()).single { it.name.endsWith(".record") }
        val owner = File(record.parentFile, record.name + ".owner")
        DataOutputStream(FileOutputStream(owner)).use { output ->
            output.writeInt(0x54534352) // Historical TSCR owner envelope.
            output.writeShort(1)
            output.writeShort(1)
            output.writeByte(encrypted.iv.size)
            output.writeInt(encrypted.ciphertext.size)
            output.write(encrypted.iv)
            output.write(encrypted.ciphertext)
        }
        val legacy = owner.readBytes()
        val rollback = store.activationSnapshot(first)
        assertNull(store.durableAccount(first, "publisher-b"))
        store.transferDurableAccount(first, "publisher-b", "publisher-c")
        store.observeDurableAccount(first, "publisher-b", "99")
        assertArrayEquals(legacy, owner.readBytes())

        val unreadable = SourceCredentialStore(context, delegate, SourceCredentialStore.ReadPort { file ->
            if (file == owner) throw IOException("fixture unavailable")
            file.readBytes()
        })
        assertEquals(CredentialStorageError.UNAVAILABLE, assertStorageFailure {
            unreadable.durableAccount(first, "publisher-a")
        }.error)
        val upgradeFailure = SourceCredentialStore(context, object : AeadPort by delegate {
            override fun encrypt(plaintext: ByteArray, aad: ByteArray): AeadCiphertext =
                throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        })
        assertEquals(CredentialStorageError.UNAVAILABLE, assertStorageFailure {
            upgradeFailure.durableAccount(first, "publisher-a")
        }.error)
        assertArrayEquals(legacy, owner.readBytes())

        assertEquals("42", store.durableAccount(first, "publisher-a"))
        val upgraded = owner.readBytes()
        DataInputStream(ByteArrayInputStream(upgraded)).use {
            assertEquals(0x54534F57, it.readInt())
            assertEquals(2, it.readUnsignedShort())
        }
        assertNull(store.durableAccount(first, "publisher-b"))
        assertArrayEquals(upgraded, owner.readBytes())

        store.restoreActivationSnapshot(first, rollback)
        assertArrayEquals(legacy, owner.readBytes())
        store.transferDurableAccount(first, "publisher-a", "publisher-b")
        assertEquals("42", store.durableAccount(first, "publisher-b"))
        assertNull(store.durableAccount(first, "publisher-a"))
        assertEquals("session=legacy-owner", store.get(first)?.decodeToString())
    }

    @Test
    fun record_revision_read_failure_is_not_missing_or_corrupt_cleanup() {
        store.put(first, "session=one".encodeToByteArray())
        val record = requireNotNull(store.noBackupDirectory().listFiles())
            .single { it.isFile && it.name.endsWith(".record") }
        store.withExclusiveAccess {
            assertTrue(record.delete())
            assertTrue(record.mkdir())
            store.invalidateMemoryCache(first)
        }
        try {
            assertEquals(CredentialStorageError.UNAVAILABLE,
                assertStorageFailure { store.recordRevision(first) }.error)
            assertTrue(record.isDirectory)
        } finally {
            store.withExclusiveAccess {
                assertTrue(record.delete())
                store.invalidateMemoryCache(first)
            }
        }
    }

    @Test
    fun untyped_legacy_payload_fails_closed_and_is_cleared() {
        store.put(first, "session=legacy".encodeToByteArray())

        assertNull(VerifiedBrowserSessionStore(store).getSnapshot(first))
        assertNull(store.get(first))
    }

    @Test
    fun publication_snapshot_access_is_bound_to_its_directory_across_dispatchers() = runBlocking {
        val otherRoot = File.createTempFile("credential-owner-", "", context.noBackupFilesDir).apply {
            check(delete() && mkdir())
        }
        val otherContext = object : android.content.ContextWrapper(context) {
            override fun getNoBackupFilesDir(): File = otherRoot
        }
        val otherStore = SourceCredentialStore(otherContext)
        try {
            store.put(first, "session=first-directory".encodeToByteArray())
            otherStore.put(first, "session=other-directory".encodeToByteArray())
            val firstRevision = requireNotNull(store.getSnapshot(first)).storageRevision
            val otherRevision = requireNotNull(otherStore.getSnapshot(first)).storageRevision
            store.withPublication {
                otherStore.withPublication {
                    withContext(Dispatchers.Default) {
                        assertEquals("session=first-directory", store.get(first)?.decodeToString())
                        assertEquals("session=other-directory", otherStore.get(first)?.decodeToString())
                        assertEquals(firstRevision, store.recordRevision(first))
                        assertEquals(otherRevision, otherStore.recordRevision(first))
                    }
                }
            }
        } finally {
            otherStore.withExclusiveAccess {
                otherRoot.deleteRecursively()
                otherStore.invalidateMemoryCache()
            }
        }
    }

    @Test
    fun publication_token_cannot_authorize_an_inherited_browser_writer_and_expires_after_release() = runBlocking {
        val browser = VerifiedBrowserSessionStore(SourceCredentialStore(context))
        browser.put(first, VerifiedBrowserSession("session=old", "fixture-agent"))
        val revision = requireNotNull(browser.recordRevision(first))
        val writerScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        var writer: Deferred<Unit>? = null
        try {
            store.withPublication {
                assertEquals("session=old", browser.getSnapshot(first)?.session?.requestCookies)
                val entered = CompletableDeferred<Unit>()
                writer = writerScope.async(currentCoroutineContext().minusKey(Job) + Dispatchers.IO) {
                    entered.complete(Unit)
                    browser.put(first, VerifiedBrowserSession("session=new", "fixture-agent"))
                }
                entered.await()
                assertNull(withTimeoutOrNull(150) { requireNotNull(writer).await() })
                assertEquals("session=old", browser.getSnapshot(first)?.session?.requestCookies)
                assertEquals(revision, browser.recordRevision(first))
            }
            withTimeout(5_000) { requireNotNull(writer).await() }
            assertEquals("session=new", browser.getSnapshot(first)?.session?.requestCookies)
            assertNotEquals(revision, browser.recordRevision(first))
        } finally {
            writerScope.cancel()
            writer?.join()
        }
    }

    @Test
    fun cancelled_publication_acquisition_and_return_release_the_cross_thread_permit() = runBlocking {
        store.put(first, "session=initial".encodeToByteArray())
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = async(Dispatchers.IO) { store.withPublication { held.complete(Unit); release.await() } }
        held.await()
        val entered = CompletableDeferred<Unit>()
        val executed = AtomicBoolean()
        val cancelled = async(Dispatchers.IO) {
            entered.complete(Unit)
            SourceCredentialStore(context).withPublication { executed.set(true) }
        }
        try {
            entered.await()
            cancelled.cancel()
        } finally {
            release.complete(Unit)
            holder.join()
            cancelled.join()
        }
        assertFalse(executed.get())
        val cancelledReturn = async(Dispatchers.IO) {
            SourceCredentialStore(context).withPublication { currentCoroutineContext().job.cancel() }
        }
        cancelledReturn.join()
        withTimeout(5_000) { SourceCredentialStore(context).withPublication { assertTrue(store.getSnapshot(first) != null) } }
    }

    @Test
    fun corrupt_browser_snapshot_is_cleared_under_the_same_publication_owner() = runBlocking {
        store.put(first, "session=untyped".encodeToByteArray())
        store.withPublication {
            assertNull(VerifiedBrowserSessionStore(SourceCredentialStore(context)).getSnapshot(first))
            assertNull(store.get(first))
        }
    }

    @Test
    fun warm_browser_snapshot_revision_and_owner_survive_noncredential_publication_without_io_or_decrypts() {
        val decryptions = AtomicInteger()
        val delegate = AndroidKeyStoreAesGcm()
        val aead = object : AeadPort by delegate {
            override fun decrypt(ciphertext: AeadCiphertext, aad: ByteArray): ByteArray {
                decryptions.incrementAndGet()
                return delegate.decrypt(ciphertext, aad)
            }
        }
        val credentials = SourceCredentialStore(context, aead)
        val sessions = VerifiedBrowserSessionStore(credentials)
        sessions.put(first, VerifiedBrowserSession("session=warm", "fixture-agent"))
        credentials.observeDurableAccount(first, "publisher", "account-one")
        val expected = requireNotNull(sessions.getSnapshot(first))
        assertEquals("account-one", credentials.durableAccount(first, "publisher"))
        assertEquals(expected.storageRevision, credentials.recordRevision(first))
        val initialDecryptions = decryptions.get()
        val diskReads = AtomicInteger()
        val previousPolicy = StrictMode.getThreadPolicy()
        StrictMode.setThreadPolicy(StrictMode.ThreadPolicy.Builder()
            .detectDiskReads()
            .penaltyListener({ it.run() }) { diskReads.incrementAndGet() }
            .build())
        try {
            repeat(5) {
                credentials.withExclusiveAccess { /* Normalized/media publication does not change credentials. */ }
                assertEquals(expected, sessions.getSnapshot(first))
                assertEquals(expected.storageRevision, credentials.recordRevision(first))
                assertEquals("account-one", credentials.durableAccount(first, "publisher"))
            }
        } finally { StrictMode.setThreadPolicy(previousPolicy) }
        assertEquals(0, diskReads.get())
        assertEquals(initialDecryptions, decryptions.get())
    }

    @Test
    fun warm_browser_snapshot_does_not_wait_for_the_io_permit() = runBlocking {
        val sessions = VerifiedBrowserSessionStore(store)
        sessions.put(first, VerifiedBrowserSession("session=warm", "fixture-agent"))
        val expected = requireNotNull(sessions.getSnapshot(first))
        val held = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = async(Dispatchers.IO) {
            store.withPublication { held.complete(Unit); release.await() }
        }
        try {
            held.await()
            val reader = async(Dispatchers.Default) { sessions.getSnapshot(first) }
            assertEquals(expected, withTimeout(5_000) { reader.await() })
        } finally {
            release.complete(Unit)
            holder.join()
        }
    }

    @Test
    fun injected_reads_are_never_hidden_by_another_instances_warm_memo() {
        store.put(first, "session=warm".encodeToByteArray())
        requireNotNull(store.getSnapshot(first))
        val reads = AtomicInteger()
        val fault = SourceCredentialStore.ReadPort {
            reads.incrementAndGet()
            throw IOException("fixture read unavailable")
        }
        val credentials = SourceCredentialStore(context, readPort = fault)
        repeat(2) {
            assertEquals(CredentialStorageError.UNAVAILABLE, assertStorageFailure { credentials.getSnapshot(first) }.error)
            assertEquals(CredentialStorageError.UNAVAILABLE, assertStorageFailure { credentials.recordRevision(first) }.error)
        }
        assertEquals(4, reads.get())
        assertEquals("session=warm", store.get(first)?.decodeToString())
    }

    @Test
    fun corrupt_owner_is_removed_without_retiring_the_usable_credential() {
        store.put(first, "session=valid".encodeToByteArray())
        store.observeDurableAccount(first, "publisher", "account-one")
        assertEquals("account-one", store.durableAccount(first, "publisher"))
        val owner = requireNotNull(store.noBackupDirectory().listFiles()).single { it.name.endsWith(".owner") }
        store.withExclusiveAccess {
            val tampered = owner.readBytes()
            // Change only the nonsecret publisher header; the old tag must not authenticate it.
            val publisherOffset = 4 + 2 + 2 + 2
            assertEquals('p'.code.toByte(), tampered[publisherOffset])
            tampered[publisherOffset] = 'P'.code.toByte()
            owner.writeBytes(tampered)
            store.invalidateMemoryCache(first)
        }
        assertNull(store.durableAccount(first, "Publisher"))
        assertFalse(owner.exists())
        assertNull(store.durableAccount(first, "publisher"))
        assertEquals("session=valid", store.get(first)?.decodeToString())
    }

    @Test
    fun clearing_owner_retires_private_partition_even_without_an_owner() {
        store.put(first, "session=valid".encodeToByteArray())
        store.observeDurableAccount(first, "publisher", "account-one")
        val initial = store.privatePartition(first.sourceId)
        store.clearDurableAccount(first, renewPrivatePartition = false)
        val cleared = store.privatePartition(first.sourceId)
        assertNotEquals(initial, cleared)
        assertNull(store.durableAccount(first, "publisher"))
        assertTrue(requireNotNull(store.noBackupDirectory().listFiles()).none { it.name.endsWith(".owner") })
        store.clearDurableAccount(first)
        assertNotEquals(cleared, store.privatePartition(first.sourceId))
    }

    @Test
    fun malformed_utf_blank_and_control_character_owners_are_deleted() {
        val delegate = AndroidKeyStoreAesGcm()
        var replacement: ByteArray? = null
        val aead = object : AeadPort by delegate {
            override fun decrypt(ciphertext: AeadCiphertext, aad: ByteArray): ByteArray {
                val plaintext = delegate.decrypt(ciphertext, aad)
                val domain = DataInputStream(ByteArrayInputStream(aad)).use { it.readUTF() }
                val malformed = replacement?.takeIf { domain == "tsuyomi-durable-owner" } ?: return plaintext
                plaintext.fill(0)
                return malformed.copyOf()
            }
        }
        val credentials = SourceCredentialStore(context, aead)
        credentials.put(first, "session=valid".encodeToByteArray())
        val malformed = java.io.ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeShort(1)
                output.writeByte(0xff)
            }
            bytes.toByteArray()
        }
        val payloads = listOf("", " ", "bad\u0001owner", "\uD800").map { account ->
            java.io.ByteArrayOutputStream().use { bytes ->
                DataOutputStream(bytes).use { it.writeUTF(account) }
                bytes.toByteArray()
            }
        } + listOf(malformed)
        payloads.forEach { payload ->
            credentials.withExclusiveAccess {
                replacement = null
                credentials.invalidateMemoryCache(first)
            }
            credentials.observeDurableAccount(first, "publisher", "account-one")
            val owner = requireNotNull(credentials.noBackupDirectory().listFiles()).single { it.name.endsWith(".owner") }
            credentials.withExclusiveAccess {
                replacement = payload
                credentials.invalidateMemoryCache(first)
            }
            assertNull(credentials.durableAccount(first, "publisher"))
            assertFalse(owner.exists())
            assertEquals("session=valid", credentials.get(first)?.decodeToString())
        }
    }

    @Test
    fun transportRefreshOverlayPersistsWithoutChangingRecordRevisionAndInvalidatesOnMutationOrHandover() {
        val sessions = VerifiedBrowserSessionStore(store)
        val base = VerifiedBrowserSession("jieqiUserInfo=uid1", "Mozilla/5.0 Chrome/120")
        sessions.put(first, base)
        val initialSnapshot = requireNotNull(sessions.getSnapshot(first))
        val initialGeneration = store.handoverState(first.sourceId).generation

        // Wrong generation or base revision is rejected.
        val rotated = VerifiedBrowserSession("jieqiUserInfo=uid1; cf_clearance=fresh", "Mozilla/5.0 Chrome/120")
        assertFalse(sessions.putTransportRefresh(first, "wrong-gen", initialSnapshot.storageRevision, rotated))
        assertFalse(sessions.putTransportRefresh(first, initialGeneration, "wrong-rev", rotated))
        assertEquals(base, sessions.getEffectiveSession(first))

        // Valid same-session refresh writes encrypted `.refresh` without altering `.record` revision or cache partition.
        assertTrue(sessions.putTransportRefresh(first, initialGeneration, initialSnapshot.storageRevision, rotated))
        val afterRefresh = requireNotNull(sessions.getSnapshot(first))
        assertEquals(initialSnapshot.storageRevision, afterRefresh.storageRevision)
        assertEquals(initialSnapshot.cachePartitionId, afterRefresh.cachePartitionId)
        assertEquals(base, afterRefresh.session)
        assertEquals(rotated, sessions.getEffectiveSession(first))

        // Mismatched user agent on refresh falls back to the base record.
        val wrongUa = VerifiedBrowserSession("jieqiUserInfo=uid1; cf_clearance=other", "OtherAgent/1.0")
        assertTrue(sessions.putTransportRefresh(first, initialGeneration, initialSnapshot.storageRevision, wrongUa))
        assertEquals(base, sessions.getEffectiveSession(first))

        // Tampered `.refresh` fails AEAD authentication, self-deletes, and leaves base `.record` intact.
        assertTrue(sessions.putTransportRefresh(first, initialGeneration, initialSnapshot.storageRevision, rotated))
        val refreshFile = requireNotNull(store.noBackupDirectory().listFiles()).single { it.name.endsWith(".refresh") }
        val bytes = refreshFile.readBytes()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0xFF).toByte()
        refreshFile.writeBytes(bytes)
        assertEquals(base, sessions.getEffectiveSession(first))
        assertFalse(refreshFile.exists())
        assertEquals(base, sessions.getSnapshot(first)?.session)

        // Updating the base record deletes the old `.refresh` sidecar.
        assertTrue(sessions.putTransportRefresh(first, initialGeneration, initialSnapshot.storageRevision, rotated))
        assertTrue(requireNotNull(store.noBackupDirectory().listFiles()).any { it.name.endsWith(".refresh") })
        val updated = VerifiedBrowserSession("jieqiUserInfo=uid2", "Mozilla/5.0 Chrome/120")
        sessions.put(first, updated)
        assertFalse(requireNotNull(store.noBackupDirectory().listFiles()).any { it.name.endsWith(".refresh") })
        assertEquals(updated, sessions.getEffectiveSession(first))

        // Journaled handover also isolates and clears `.refresh` on beginHandover.
        val binding = SourceCredentialHandoverBinding(first.sourceId, "pub", "pkg", "grant", setOf(first.origin.canonical))
        val pending = requireNotNull(store.beginHandover(binding, store.handoverState(first.sourceId).generation))
        assertTrue(sessions.completeHandover(binding, pending, mapOf(first.origin.canonical to base), requiresStableUid = false))
        val jState = store.handoverState(first.sourceId)
        val jBase = requireNotNull(sessions.getSnapshot(first))
        assertTrue(sessions.putTransportRefresh(first, jState.generation, jBase.storageRevision, rotated))
        assertEquals(rotated, sessions.getEffectiveSession(first))
        assertEquals(jBase.storageRevision, store.recordRevision(first))
        assertNotNull(store.beginHandover(binding, jState.generation))
        assertFalse(requireNotNull(store.noBackupDirectory().listFiles()).any { it.name.endsWith(".refresh") })
        store.restoreHandoverActivationSnapshot(first.sourceId, null)
    }

}

    private fun assertStorageFailure(action: () -> Unit): CredentialStorageException = try {
        action()
        throw AssertionError("Expected credential storage failure")
    } catch (failure: CredentialStorageException) {
        failure
    }

    private class FaultInjectingAead : AeadPort {
        var decryptionFailure: CredentialStorageException? = null
        var decryptions = 0

        override fun encrypt(plaintext: ByteArray, aad: ByteArray): AeadCiphertext = AeadCiphertext(
            iv = ByteArray(GCM_IV_BYTES),
            ciphertext = ByteArray(16),
        )

        override fun decrypt(ciphertext: AeadCiphertext, aad: ByteArray): ByteArray {
            decryptions++
            decryptionFailure?.let { throw it }
            return byteArrayOf()
        }
    }
