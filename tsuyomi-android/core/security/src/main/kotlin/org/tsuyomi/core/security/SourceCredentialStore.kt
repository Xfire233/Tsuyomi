/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.security

import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Semaphore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.job
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Source/origin-partitioned protected credential store. Files are rooted in noBackupFilesDir, are
 * opaque by name, and hold only a versioned AEAD record. It never uses Room, DataStore, or logs.
 */
class SourceCredentialStore(
    context: Context,
    private val aead: AeadPort = AndroidKeyStoreAesGcm(),
) {
    private val directory: File = File(context.noBackupFilesDir, DIRECTORY_NAME).canonicalFile
    private val random = SecureRandom()
    private val lifecycle = lifecycles.computeIfAbsent(directory.path) { CredentialLifecycle() }
    private val privatePartitions = context.getSharedPreferences("source-private-partitions", Context.MODE_PRIVATE)

    fun privatePartition(sourceId: String): String = withSnapshotAccess {
        privatePartitions.getString(sourceId, null) ?: java.util.UUID.randomUUID().toString().also {
            restorePrivatePartition(sourceId, it)
        }
    }

    fun restorePrivatePartition(sourceId: String, partition: String) {
        check(privatePartitions.edit().putString(sourceId, partition).commit())
    }

    fun retirePrivatePartition(sourceId: String) = restorePrivatePartition(sourceId, java.util.UUID.randomUUID().toString())

    /** All store instances share this directory owner, including replacement and corrupt deletion. */
    fun <T> withExclusiveAccess(block: () -> T): T {
        if (lifecycle.access.get()?.let { it.active && it.mutating } == true) return block()
        lifecycle.permit.acquire()
        lifecycle.access.set(lifecycle.synchronousAccess)
        try { return block() }
        finally { lifecycle.access.remove(); lifecycle.permit.release() }
    }
    /** Publication tokens permit admission reads and their proven-corrupt cleanup, never put/delete. */
    internal fun <T> withSnapshotAccess(block: () -> T): T =
        if (lifecycle.access.get()?.active == true) block() else withExclusiveAccess(block)


    /** Acquire/release on IO so a synchronous browser writer cannot block the releasing UI thread. */
    suspend fun <T> withPublication(block: suspend () -> T): T = withAccess(false, block)

    /** Existing custody owner also serializes the installer snapshot/activation/rollback window. */
    suspend fun <T> withMutation(block: suspend () -> T): T = withAccess(true, block)

    private suspend fun <T> withAccess(mutating: Boolean, block: suspend () -> T): T {
        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val access = CredentialAccess(currentCoroutineContext().job, mutating)
            lifecycle.permit.acquire()
            try {
                currentCoroutineContext().ensureActive()
                withContext(PublicationContext(lifecycle, access)) { block() }
            } finally {
                access.active = false
                lifecycle.permit.release()
            }
        }
    }

    private class CredentialAccess(val owner: Job? = null, val mutating: Boolean = false) {
        @Volatile
        var active = true
    }
    private class CredentialLifecycle : CoroutineContext.Key<PublicationContext> {
        val permit = Semaphore(1)
        val access = ThreadLocal<CredentialAccess?>()
        val synchronousAccess = CredentialAccess(mutating = true)
    }

    /** A copied context on a foreign writer Job has no snapshot/cleanup access to this owner. */
    private class PublicationContext(private val lifecycle: CredentialLifecycle, private val access: CredentialAccess) :
        ThreadContextElement<CredentialAccess?>, AbstractCoroutineContextElement(lifecycle) {
        @OptIn(ExperimentalCoroutinesApi::class)
        override fun updateThreadContext(context: CoroutineContext): CredentialAccess? {
            val previous = lifecycle.access.get()
            var job = context[Job]
            while (job != null && job !== access.owner) job = job.parent
            lifecycle.access.set(access.takeIf { it.active && job === it.owner })
            return previous
        }
        override fun restoreThreadContext(context: CoroutineContext, oldState: CredentialAccess?) {
            lifecycle.access.set(oldState)
        }
    }

    init {
        require(directory.isDirectory || directory.mkdirs()) { "Credential storage is unavailable" }
        require(isInside(context.noBackupFilesDir.canonicalFile, directory)) { "Credential storage is unavailable" }
    }

    /**
     * Writes one partition. The record carries a stable cache partition id that every later write
     * reuses, so a credential refresh (for example a rotated challenge cookie) can no longer orphan
     * credential-bound caches. [renewCachePartition] mints a fresh id when the credential identity
     * itself changed, which keeps partitions isolated across logins.
     */
    fun put(
        partition: SourceCredentialPartition,
        plaintext: ByteArray,
        renewCachePartition: Boolean = false,
    ): Unit = withExclusiveAccess {
        require(plaintext.size <= MAX_PLAINTEXT_BYTES) { "Credential payload exceeds storage limit" }
        val reused = if (renewCachePartition) null else existingCachePartitionId(partition)
        val cachePartitionId = reused ?: ByteArray(CREDENTIAL_CACHE_PARTITION_BYTES).also(random::nextBytes)
        val encrypted = aead.encrypt(
            plaintext,
            partition.aad(CREDENTIAL_PARTITIONED_SCHEMA_VERSION, cachePartitionId),
        )
        if (encrypted.iv.size != GCM_IV_BYTES || encrypted.ciphertext.size > MAX_CIPHERTEXT_BYTES) {
            throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        }
        val destination = fileFor(partition)
        try {
            writeAtomically(
                destination,
                CredentialRecord(
                    schemaVersion = CREDENTIAL_PARTITIONED_SCHEMA_VERSION,
                    iv = encrypted.iv,
                    ciphertext = encrypted.ciphertext,
                    cachePartitionId = cachePartitionId,
                ).encode(),
            )
        } catch (_: IOException) {
            throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
        }
        if (renewCachePartition) retirePrivatePartition(partition.sourceId)
    }

    private fun existingCachePartitionId(partition: SourceCredentialPartition): ByteArray? {
        val source = fileFor(partition)
        if (!source.exists()) return null
        return runCatching { CredentialRecord.decode(source.readBytes()) }
            .getOrNull()
            ?.cachePartitionId
    }

    /** Returns the decrypted value together with an opaque revision for credential-bound caches. */
    fun getSnapshot(partition: SourceCredentialPartition): SourceCredentialSnapshot? = withSnapshotAccess {
        val source = fileFor(partition)
        if (!source.exists()) return@withSnapshotAccess null
        val encoded = readRecord(source)
        val record = try {
            CredentialRecord.decode(encoded)
        } catch (_: IOException) {
            invalidate(source)
            throw CredentialStorageException(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED)
        }
        val plaintext = try {
            aead.decrypt(
                AeadCiphertext(record.iv, record.ciphertext),
                partition.aad(record.schemaVersion, record.cachePartitionId),
            )
        } catch (failure: CredentialStorageException) {
            if (failure.error == CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED) {
                invalidate(source)
            }
            throw failure
        }
        val revision = sha256(encoded)
        SourceCredentialSnapshot(
            plaintext = plaintext,
            cachePartitionId = record.cachePartitionId?.toHex() ?: revision,
            storageRevision = revision,
        )
    }

    /** Live change detection only: this fingerprint does not decode or authenticate the record. */
    fun recordRevision(partition: SourceCredentialPartition): String? = withSnapshotAccess {
        val source = fileFor(partition)
        if (!source.exists()) return@withSnapshotAccess null
        sha256(readRecord(source))
    }

    private fun readRecord(source: File): ByteArray = try {
        source.readBytes()
    } catch (_: IOException) {
        throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
    }

    /** Returns null only for a missing partition. Confirmed corrupt records are cleared in-place. */
    fun get(partition: SourceCredentialPartition): ByteArray? = getSnapshot(partition)?.plaintext

    /** Deletes exactly one source/origin partition and leaves every other record untouched. */
    fun delete(partition: SourceCredentialPartition): Boolean = withExclusiveAccess { deleteLocked(partition) }

    internal fun discardCorruptSnapshot(partition: SourceCredentialPartition): Boolean =
        withSnapshotAccess { deleteLocked(partition) }

    private fun deleteLocked(partition: SourceCredentialPartition): Boolean {
        val target = fileFor(partition)
        val owner = File(directory, target.name + ".owner")
        val existed = target.exists() || owner.exists()
        if (target.exists() && !target.delete() || owner.exists() && !owner.delete())
            throw CredentialStorageException(CredentialStorageError.DELETE_FAILED)
        if (existed) retirePrivatePartition(partition.sourceId)
        return existed
    }

    /** Installer rollback only: encrypted envelopes, not a portable session export or history vault. */
    fun activationSnapshot(partition: SourceCredentialPartition): ByteArray = withSnapshotAccess {
        ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                val target = fileFor(partition)
                for (file in listOf(target, File(directory, target.name + ".owner"))) {
                    val record = if (file.exists()) readRecord(file) else null
                    output.writeInt(record?.size ?: -1)
                    if (record != null) output.write(record)
                }
            }
            bytes.toByteArray()
        }
    }

    fun restoreActivationSnapshot(partition: SourceCredentialPartition, bytes: ByteArray) = withExclusiveAccess {
        val records = DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            List(2) {
                val size = input.readInt()
                if (size == -1) null else {
                    require(size in MIN_RECORD_BYTES..MAX_RECORD_BYTES)
                    ByteArray(size).also { input.readFully(it); CredentialRecord.decode(it) }
                }
            }.also { require(input.read() == -1) }
        }
        val target = fileFor(partition)
        listOf(target, File(directory, target.name + ".owner")).zip(records).forEach { (file, record) ->
            if (record == null) {
                if (file.exists() && !file.delete()) throw CredentialStorageException(CredentialStorageError.DELETE_FAILED)
            } else writeAtomically(file, record)
        }
    }

    /** Account ownership metadata has a separate encrypted envelope, never a live request revision. */
    fun durableAccount(partition: SourceCredentialPartition, publisher: String): String? = withSnapshotAccess {
        readDurableAccount(partition, publisher)
    }

    fun observeDurableAccount(partition: SourceCredentialPartition, publisher: String, accountId: String) = withExclusiveAccess {
        require(publisher.isNotBlank() && accountId.isNotBlank() && accountId.length <= 4096)
        val custody = getSnapshot(partition)?.cachePartitionId ?: return@withExclusiveAccess
        if (readDurableAccount(partition, publisher) == accountId) return@withExclusiveAccess
        writeDurableAccount(partition, publisher, custody, accountId)
    }

    /** Explicit signer transfer only. Cookies, UA and metadata remain in their original envelope. */
    fun transferDurableAccount(partition: SourceCredentialPartition, oldPublisher: String, newPublisher: String) = withExclusiveAccess {
        val custody = getSnapshot(partition)?.cachePartitionId ?: return@withExclusiveAccess
        val account = readDurableAccount(partition, oldPublisher)
        writeDurableAccount(partition, newPublisher, custody, account)
    }

    private fun readDurableAccount(partition: SourceCredentialPartition, publisher: String): String? {
        val custody = getSnapshot(partition)?.cachePartitionId ?: return null
        val file = File(directory, fileFor(partition).name + ".owner")
        if (!file.exists()) return null
        val record = CredentialRecord.decode(readRecord(file))
        val bytes = aead.decrypt(AeadCiphertext(record.iv, record.ciphertext),
            partition.aad() + "durable-owner:$custody".encodeToByteArray())
        return DataInputStream(ByteArrayInputStream(bytes)).use { input ->
            val savedPublisher = input.readUTF()
            val account = input.readUTF().takeIf(String::isNotEmpty)
            require(input.read() == -1)
            account.takeIf { savedPublisher == publisher }
        }
    }

    private fun writeDurableAccount(partition: SourceCredentialPartition, publisher: String, custody: String, account: String?) {
        val bytes = ByteArrayOutputStream().use { output ->
            DataOutputStream(output).use { it.writeUTF(publisher); it.writeUTF(account.orEmpty()) }
            output.toByteArray()
        }
        val encrypted = aead.encrypt(bytes, partition.aad() + "durable-owner:$custody".encodeToByteArray())
        writeAtomically(File(directory, fileFor(partition).name + ".owner"),
            CredentialRecord(CREDENTIAL_SCHEMA_VERSION, encrypted.iv, encrypted.ciphertext, null).encode())
    }
    /** The credential directory is itself below [Context.noBackupFilesDir]. */
    fun noBackupDirectory(): File = directory

    private fun invalidate(file: File) {
        // Failure remains scoped to this file. Do not scan or clear adjacent source partitions.
        if (file.exists() && !file.delete()) {
            throw CredentialStorageException(CredentialStorageError.DELETE_FAILED)
        }
    }

    private fun fileFor(partition: SourceCredentialPartition): File {
        val digest = sha256("${partition.sourceId}\u0000${partition.origin.value}".toByteArray(StandardCharsets.UTF_8))
        return File(directory, "$digest.record")
    }

    private fun writeAtomically(destination: File, content: ByteArray) {
        val temporary = File(directory, ".${destination.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(temporary).use { output ->
                output.write(content)
                output.fd.sync()
            }
            Files.move(
                temporary.toPath(),
                destination.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }

    private data class CredentialRecord(
        val schemaVersion: Int,
        val iv: ByteArray,
        val ciphertext: ByteArray,
        val cachePartitionId: ByteArray?,
    ) {
        fun encode(): ByteArray = ByteArrayOutputStream().use { bytes ->
            DataOutputStream(bytes).use { output ->
                output.writeInt(RECORD_MAGIC)
                output.writeShort(schemaVersion)
                output.writeShort(CREDENTIAL_KEY_VERSION)
                output.writeByte(iv.size)
                output.writeInt(ciphertext.size)
                cachePartitionId?.let(output::write)
                output.write(iv)
                output.write(ciphertext)
            }
            bytes.toByteArray()
        }

        companion object {
            fun decode(encoded: ByteArray): CredentialRecord {
                if (encoded.size !in MIN_RECORD_BYTES..MAX_RECORD_BYTES) throw IOException("Invalid credential record")
                return DataInputStream(ByteArrayInputStream(encoded)).use { input ->
                    if (input.readInt() != RECORD_MAGIC) throw IOException("Invalid credential record")
                    val schemaVersion = input.readUnsignedShort()
                    if (schemaVersion != CREDENTIAL_SCHEMA_VERSION &&
                        schemaVersion != CREDENTIAL_PARTITIONED_SCHEMA_VERSION
                    ) {
                        throw IOException("Invalid credential record")
                    }
                    if (input.readUnsignedShort() != CREDENTIAL_KEY_VERSION) throw IOException("Invalid credential record")
                    val ivLength = input.readUnsignedByte()
                    val ciphertextLength = input.readInt()
                    if (ivLength != GCM_IV_BYTES || ciphertextLength !in 16..MAX_CIPHERTEXT_BYTES) {
                        throw IOException("Invalid credential record")
                    }
                    val cachePartitionId = if (schemaVersion == CREDENTIAL_PARTITIONED_SCHEMA_VERSION) {
                        ByteArray(CREDENTIAL_CACHE_PARTITION_BYTES).also(input::readFully)
                    } else {
                        null
                    }
                    if (encoded.size != recordHeaderBytes(schemaVersion) + ivLength + ciphertextLength) {
                        throw IOException("Invalid credential record")
                    }
                    val iv = ByteArray(ivLength).also(input::readFully)
                    val ciphertext = ByteArray(ciphertextLength).also(input::readFully)
                    if (input.read() != -1) throw IOException("Invalid credential record")
                    CredentialRecord(schemaVersion, iv, ciphertext, cachePartitionId)
                }
            }

            private fun recordHeaderBytes(schemaVersion: Int): Int =
                RECORD_HEADER_BYTES +
                    if (schemaVersion == CREDENTIAL_PARTITIONED_SCHEMA_VERSION) CREDENTIAL_CACHE_PARTITION_BYTES else 0
        }
    }

    private companion object {
        val lifecycles = ConcurrentHashMap<String, CredentialLifecycle>()
        const val DIRECTORY_NAME = "source-credentials"
        const val RECORD_MAGIC = 0x54534352 // TSCR
        const val RECORD_HEADER_BYTES = 4 + 2 + 2 + 1 + 4
        const val MIN_RECORD_BYTES = RECORD_HEADER_BYTES + GCM_IV_BYTES + 16
        const val MAX_PLAINTEXT_BYTES = 1024 * 1024
        const val MAX_CIPHERTEXT_BYTES = MAX_PLAINTEXT_BYTES + 16
        const val MAX_RECORD_BYTES = RECORD_HEADER_BYTES + CREDENTIAL_CACHE_PARTITION_BYTES +
            GCM_IV_BYTES + MAX_CIPHERTEXT_BYTES
    }
}

/**
 * Decrypted credentials. [cachePartitionId] remains stable across refreshes; [storageRevision] is
 * the opaque SHA-256 fingerprint of the complete authenticated encrypted record. It is only a
 * memoization invalidator, never a credential authority or cache partition; callers must not parse it.
 */
class SourceCredentialSnapshot internal constructor(
    val plaintext: ByteArray,
    val cachePartitionId: String,
    val storageRevision: String,
)

internal fun SourceCredentialPartition.aad(
    schemaVersion: Int = CREDENTIAL_SCHEMA_VERSION,
    cachePartitionId: ByteArray? = null,
): ByteArray = ByteArrayOutputStream().use { bytes ->
    DataOutputStream(bytes).use { output ->
        output.writeUTF("tsuyomi-source-credentials")
        output.writeInt(schemaVersion)
        output.writeInt(CREDENTIAL_KEY_VERSION)
        output.writeUTF(sourceId)
        output.writeUTF(origin.value)
        if (cachePartitionId != null) output.write(cachePartitionId)
    }
    bytes.toByteArray()
}

private fun ByteArray.toHex(): String = joinToString(separator = "") { byte -> "%02x".format(byte) }

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

private fun isInside(parent: File, child: File): Boolean {
    val prefix = parent.path.trimEnd(File.separatorChar) + File.separatorChar
    return child.path.startsWith(prefix)
}
