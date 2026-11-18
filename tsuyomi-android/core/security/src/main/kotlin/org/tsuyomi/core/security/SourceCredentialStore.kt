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
    private val aead: AeadPort = defaultAead,
    private val readPort: ReadPort = defaultRead,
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
        if (lifecycle.access.get()?.let { it.active && it.mutating } == true) {
            return synchronized(lifecycle) { block() }
        }
        lifecycle.permit.acquire()
        lifecycle.access.set(lifecycle.synchronousAccess)
        try { return synchronized(lifecycle) { block() } }
        finally { lifecycle.access.remove(); lifecycle.permit.release() }
    }
    /** Cold reads and corrupt cleanup share the directory's IO exclusion with credential writers. */
    internal fun <T> withSnapshotAccess(block: () -> T): T {
        if (lifecycle.access.get()?.active == true) return synchronized(lifecycle) { block() }
        lifecycle.permit.acquire()
        lifecycle.access.set(CredentialAccess())
        try { return synchronized(lifecycle) { block() } }
        finally { lifecycle.access.remove(); lifecycle.permit.release() }
    }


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
        val snapshots = HashMap<String, CachedSnapshot>()
        val owners = HashMap<String, CachedOwner>()
        val revisions = HashMap<String, String?>()
        val files = HashMap<SourceCredentialPartition, File>()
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

    private sealed interface CachedSnapshot {
        class Present(val aead: AeadPort, val snapshot: SourceCredentialSnapshot) : CachedSnapshot
        data object Absent : CachedSnapshot
    }
    private sealed interface CachedOwner {
        class Present(val aead: AeadPort, val custody: String, val publisher: String, val account: String?) : CachedOwner
        data object Absent : CachedOwner
    }

    /** Custom read ports deliberately bypass memoization so injected IO failures stay observable. */
    fun interface ReadPort { fun readBytes(file: File): ByteArray }

    private fun clearMemo() {
        lifecycle.snapshots.values.forEach { (it as? CachedSnapshot.Present)?.snapshot?.plaintext?.fill(0) }
        lifecycle.snapshots.clear()
        lifecycle.owners.clear()
        lifecycle.revisions.clear()
    }

    /** Invalidate shared memos after an out-of-band credential-file change, without touching files. */
    fun invalidateMemoryCache(partition: SourceCredentialPartition? = null) = withSnapshotAccess {
        if (partition == null) clearMemo() else forget(fileFor(partition))
    }

    private fun forget(file: File) {
        (lifecycle.snapshots.remove(file.name) as? CachedSnapshot.Present)?.snapshot?.plaintext?.fill(0)
        lifecycle.revisions.remove(file.name)
        lifecycle.owners.remove(file.name)
        lifecycle.owners.remove(file.name + ".owner")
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
    fun getSnapshot(partition: SourceCredentialPartition): SourceCredentialSnapshot? {
        synchronized(lifecycle) {
            cachedSnapshot(partition)?.let { return copySnapshot(it) }
            if (readPort === defaultRead && lifecycle.snapshots[fileFor(partition).name] === CachedSnapshot.Absent) return null
        }
        return withSnapshotAccess { authenticatedSnapshot(partition)?.let(::copySnapshot) }
    }

    private fun copySnapshot(snapshot: SourceCredentialSnapshot) = SourceCredentialSnapshot(
        snapshot.plaintext.copyOf(), snapshot.cachePartitionId, snapshot.storageRevision,
    )

    private fun cachedSnapshot(partition: SourceCredentialPartition): SourceCredentialSnapshot? =
        if (readPort !== defaultRead) null else
            (lifecycle.snapshots[fileFor(partition).name] as? CachedSnapshot.Present)
                ?.takeIf { it.aead === aead }?.snapshot

    private fun authenticatedSnapshot(partition: SourceCredentialPartition): SourceCredentialSnapshot? {
        cachedSnapshot(partition)?.let { return it }
        val source = fileFor(partition)
        if (readPort === defaultRead && lifecycle.snapshots[source.name] === CachedSnapshot.Absent) return null
        if (!source.exists()) {
            forget(source)
            if (readPort === defaultRead) {
                lifecycle.snapshots[source.name] = CachedSnapshot.Absent
                lifecycle.revisions[source.name] = null
            }
            return null
        }
        val encoded = readRecord(source)
        val record = try {
            CredentialRecord.decode(encoded)
        } catch (_: IOException) {
            invalidate(source)
            throw CredentialStorageException(CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED)
        }
        val plaintext = try {
            aead.decrypt(AeadCiphertext(record.iv, record.ciphertext), partition.aad(record.schemaVersion, record.cachePartitionId))
        } catch (failure: CredentialStorageException) {
            if (failure.error == CredentialStorageError.CORRUPT_OR_UNAUTHENTICATED) invalidate(source)
            throw failure
        }
        val revision = sha256(encoded)
        val snapshot = SourceCredentialSnapshot(plaintext, record.cachePartitionId?.toHex() ?: revision, revision)
        if (readPort === defaultRead) {
            forget(source)
            lifecycle.snapshots[source.name] = CachedSnapshot.Present(aead, snapshot)
            lifecycle.revisions[source.name] = revision
        }
        return snapshot
    }

    /** Live change detection only: this fingerprint does not decode or authenticate the record. */
    fun recordRevision(partition: SourceCredentialPartition): String? {
        synchronized(lifecycle) {
            val name = fileFor(partition).name
            if (readPort === defaultRead && lifecycle.revisions.containsKey(name)) return lifecycle.revisions[name]
        }
        return withSnapshotAccess {
            val source = fileFor(partition)
            if (readPort === defaultRead && lifecycle.revisions.containsKey(source.name)) return@withSnapshotAccess lifecycle.revisions[source.name]
            val revision = if (source.exists()) sha256(readRecord(source)) else null
            if (readPort === defaultRead) lifecycle.revisions[source.name] = revision
            revision
        }
    }

    private fun readRecord(source: File): ByteArray = try {
        readPort.readBytes(source)
    } catch (_: IOException) {
        throw CredentialStorageException(CredentialStorageError.UNAVAILABLE)
    }

    /** Returns null only for a missing partition. Confirmed corrupt records are cleared in-place. */
    fun get(partition: SourceCredentialPartition): ByteArray? = getSnapshot(partition)?.plaintext

    /** Deletes exactly one source/origin partition and leaves every other record untouched. */
    fun delete(partition: SourceCredentialPartition): Boolean = withExclusiveAccess { deleteLocked(partition) }

    internal fun discardCorruptSnapshot(partition: SourceCredentialPartition, storageRevision: String): Boolean =
        withSnapshotAccess {
            if (recordRevision(partition) == storageRevision) deleteLocked(partition) else false
        }

    private fun deleteLocked(partition: SourceCredentialPartition): Boolean {
        val target = fileFor(partition)
        val owner = File(directory, target.name + ".owner")
        forget(target)
        forget(owner)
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
            forget(file)
            if (record == null) {
                if (file.exists() && !file.delete()) throw CredentialStorageException(CredentialStorageError.DELETE_FAILED)
            } else writeAtomically(file, record)
        }
    }

    /** Account ownership metadata has a separate encrypted envelope, never a live request revision. */
    fun durableAccount(partition: SourceCredentialPartition, publisher: String): String? {
        synchronized(lifecycle) {
            if (readPort === defaultRead) {
                val name = fileFor(partition).name
                if (lifecycle.snapshots[name] === CachedSnapshot.Absent) return null
                val custody = cachedSnapshot(partition)?.cachePartitionId
                when (val owner = lifecycle.owners[name + ".owner"]) {
                    CachedOwner.Absent -> if (custody != null) return null
                    is CachedOwner.Present -> if (owner.aead === aead && owner.custody == custody) return owner.account.takeIf { owner.publisher == publisher }
                    null -> Unit
                }
            }
        }
        return withSnapshotAccess { readDurableAccount(partition, publisher) }
    }

    fun observeDurableAccount(partition: SourceCredentialPartition, publisher: String, accountId: String) = withExclusiveAccess {
        require(publisher.isNotBlank() && publisher.none(Char::isISOControl) &&
            accountId.isNotBlank() && accountId.length <= 4096 && accountId.none(Char::isISOControl))
        val custody = authenticatedSnapshot(partition)?.cachePartitionId ?: return@withExclusiveAccess
        if (readDurableAccount(partition, publisher) == accountId) return@withExclusiveAccess
        writeDurableAccount(partition, publisher, custody, accountId)
    }

    /** Explicit signer transfer only. Cookies, UA and metadata remain in their original envelope. */
    fun transferDurableAccount(partition: SourceCredentialPartition, oldPublisher: String, newPublisher: String) = withExclusiveAccess {
        val custody = authenticatedSnapshot(partition)?.cachePartitionId ?: return@withExclusiveAccess
        val account = readDurableAccount(partition, oldPublisher)
        writeDurableAccount(partition, newPublisher, custody, account)
    }

    /** Interactive identity handoff retires proof even if no replacement cookies were captured. */
    fun clearDurableAccount(partition: SourceCredentialPartition, renewPrivatePartition: Boolean = true) = withExclusiveAccess {
        val file = File(directory, fileFor(partition).name + ".owner")
        val existed = file.exists()
        invalidate(file)
        if (existed || renewPrivatePartition) retirePrivatePartition(partition.sourceId)
    }

    fun clearDurableAccounts(partitions: Collection<SourceCredentialPartition>) = withExclusiveAccess {
        partitions.forEach { invalidate(File(directory, fileFor(it).name + ".owner")) }
        partitions.map { it.sourceId }.distinct().forEach(::retirePrivatePartition)
    }

    private fun readDurableAccount(partition: SourceCredentialPartition, publisher: String): String? {
        val custody = authenticatedSnapshot(partition)?.cachePartitionId ?: return null
        val file = File(directory, fileFor(partition).name + ".owner")
        if (readPort === defaultRead) when (val owner = lifecycle.owners[file.name]) {
            CachedOwner.Absent -> return null
            is CachedOwner.Present -> if (owner.aead === aead && owner.custody == custody) return owner.account.takeIf { owner.publisher == publisher }
            null -> Unit
        }
        if (!file.exists()) {
            if (readPort === defaultRead) lifecycle.owners[file.name] = CachedOwner.Absent
            return null
        }
        try {
            val record = CredentialRecord.decode(readRecord(file))
            val bytes = aead.decrypt(AeadCiphertext(record.iv, record.ciphertext),
                partition.aad() + "durable-owner:$custody".encodeToByteArray())
            return try {
                DataInputStream(ByteArrayInputStream(bytes)).use { input ->
                    val savedPublisher = input.readUTF()
                    val account = input.readUTF().takeIf(String::isNotEmpty)
                    savedPublisher.encodeToByteArray(throwOnInvalidSequence = true)
                    account?.encodeToByteArray(throwOnInvalidSequence = true)
                    require(savedPublisher.isNotBlank() && savedPublisher.none(Char::isISOControl))
                    require(account != null && account.isNotBlank() && account.none(Char::isISOControl))
                    require(input.read() == -1)
                    if (readPort === defaultRead) lifecycle.owners[file.name] = CachedOwner.Present(aead, custody, savedPublisher, account)
                    account.takeIf { savedPublisher == publisher }
                }
            } finally { bytes.fill(0) }
        } catch (_: CredentialStorageException) {
            // A poisoned ownership envelope must not keep an old actor alive.
        } catch (_: IOException) {
        } catch (_: IllegalArgumentException) {
        }
        invalidate(file)
        if (readPort === defaultRead) lifecycle.owners[file.name] = CachedOwner.Absent
        return null
    }

    private fun writeDurableAccount(partition: SourceCredentialPartition, publisher: String, custody: String, account: String?) {
        if (account == null) {
            invalidate(File(directory, fileFor(partition).name + ".owner"))
            return
        }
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
        forget(file)
        // Failure remains scoped to this file. Do not scan or clear adjacent source partitions.
        if (file.exists() && !file.delete()) {
            throw CredentialStorageException(CredentialStorageError.DELETE_FAILED)
        }
        if (readPort === defaultRead && file.name.endsWith(".record")) {
            lifecycle.snapshots[file.name] = CachedSnapshot.Absent
            lifecycle.revisions[file.name] = null
        }
    }

    private fun fileFor(partition: SourceCredentialPartition): File = lifecycle.files.getOrPut(partition) {
        val digest = sha256("${partition.sourceId}\u0000${partition.origin.value}".toByteArray(StandardCharsets.UTF_8))
        File(directory, "$digest.record")
    }

    private fun writeAtomically(destination: File, content: ByteArray) {
        forget(destination)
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
        val defaultAead: AeadPort = AndroidKeyStoreAesGcm()
        val defaultRead = ReadPort { it.readBytes() }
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
