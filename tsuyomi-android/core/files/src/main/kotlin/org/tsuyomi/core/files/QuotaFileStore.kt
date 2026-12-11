/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.core.files

import java.io.DataInput
import java.io.DataInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * A private, per-namespace file store with explicit byte/entry limits. Automatic LRU eviction is
 * limited to [StorageRoot.CACHE], where entries are disposable; durable roots fail before deleting
 * existing data. The store never resolves caller paths outside its namespace.
 */
class QuotaFileStore(
    roots: StorageRoots,
    root: StorageRoot,
    namespace: String,
    private val quota: StorageQuota,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val deleteFile: (File) -> Boolean = File::delete,
) {
    private val namespaceDirectory: File
    private var lastAccessMillis: Long
    private val storageRoot = root

    init {
        require(isSinglePathSegment(namespace)) { "Invalid storage namespace" }
        val rootDirectory = roots.directory(root).canonicalFile
        namespaceDirectory = File(rootDirectory, namespace).canonicalFile
        require(isDescendant(rootDirectory, namespaceDirectory)) { "Invalid storage namespace" }
        require(namespaceDirectory.isDirectory || namespaceDirectory.mkdirs() || namespaceDirectory.isDirectory) {
            "Cannot create storage namespace"
        }
        lastAccessMillis = scanEntries().maxOfOrNull { it.file.lastModified() } ?: 0L
    }

    /** [commit] guards only the final atomic replacement; it must invoke its action once or throw. */
    @Synchronized
    @Throws(StorageException::class)
    fun write(relativePath: String, bytes: ByteArray, commit: ((() -> Unit) -> Unit)? = null): StoredFile =
        withStagedWrite(relativePath, bytes) { staged ->
            if (commit == null) publish(staged) else commit { publish(staged) }
            requirePublished(staged)
        }

    /** Stages bytes before awaiting authority; only final quota validation and replacement are locked. */
    @Throws(StorageException::class)
    suspend fun writeSuspending(
        relativePath: String,
        bytes: ByteArray,
        commit: suspend (() -> Unit) -> Unit,
    ): StoredFile {
        val context = currentCoroutineContext()
        context.ensureActive()
        return withStagedWrite(relativePath, bytes) { staged ->
            context.ensureActive()
            commit { context.ensureActive(); publish(staged) { context.ensureActive() } }
            requirePublished(staged)
        }
    }

    /**
     * Reserves quota on the caller's IO context before [commit] enters its authority scope.
     * Use only where one external writer lock covers every quota-changing operation in this
     * namespace (including across store instances), from reservation through replacement.
     * A refused replacement preserves the target but need not undo disposable LRU evictions.
     */
    @Throws(StorageException::class)
    suspend fun writeWithReservedQuota(
        relativePath: String,
        bytes: ByteArray,
        preflight: suspend () -> Unit,
        commit: suspend (() -> Unit) -> Unit,
    ): StoredFile {
        val context = currentCoroutineContext()
        context.ensureActive()
        return withStagedWrite(relativePath, bytes) { staged ->
            context.ensureActive()
            preflight()
            context.ensureActive()
            synchronized(this) { reserve(staged) }
            context.ensureActive()
            commit { context.ensureActive(); replace(staged) }
            requirePublished(staged)
        }
    }

    private inline fun <T> withStagedWrite(relativePath: String, bytes: ByteArray, action: (StagedWrite) -> T): T {
        if (bytes.size.toLong() > quota.maxBytes) throw StorageException("File exceeds configured byte quota")
        val staged = synchronized(this) {
            val target = resolve(relativePath)
            val parent = target.parentFile ?: throw StorageException("Invalid storage path")
            if (!parent.isDirectory && !parent.mkdirs()) throw StorageException("Cannot create storage directory")
            if (!isDescendant(namespaceDirectory, parent.canonicalFile)) throw StorageException("Invalid storage path")
            val temporary = File(parent, ".${target.name}.${UUID.randomUUID()}.tmp")
            stagedFiles.add(temporary)
            StagedWrite(relativePath, target, temporary, bytes.size.toLong())
        }
        try {
            FileOutputStream(staged.temporary).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            return action(staged)
        } catch (error: IOException) {
            throw StorageException("Unable to write private storage", error)
        } finally {
            synchronized(this) {
                try {
                    if (staged.temporary.exists()) staged.temporary.delete()
                } finally {
                    stagedFiles.remove(staged.temporary)
                }
            }
        }
    }

    @Synchronized
    private fun publish(staged: StagedWrite, beforeMove: (() -> Unit)? = null) {
        reserve(staged)
        beforeMove?.invoke()
        replace(staged)
    }

    private fun reserve(staged: StagedWrite) {
        check(!staged.published) { "Private storage replacement already committed" }
        touch(staged.temporary)
        cleanupForWrite(staged.target, staged.bytes)
    }

    private fun replace(staged: StagedWrite) {
        check(!staged.published) { "Private storage replacement already committed" }
        moveAtomically(staged.temporary, staged.target)
        staged.published = true
    }

    private fun requirePublished(staged: StagedWrite): StoredFile {
        check(staged.published) { "Private storage replacement was not committed" }
        return StoredFile(staged.relativePath, staged.bytes)
    }

    @Synchronized
    @Throws(StorageException::class)
    fun read(relativePath: String): ByteArray? {
        val target = readableFile(relativePath) ?: return null
        return try {
            target.readBytes().also { touch(target) }
        } catch (error: IOException) {
            throw StorageException("Unable to read private storage", error)
        }
    }

    /** Reads through a scoped stream and preserves normal read access/eviction ordering. */
    @Synchronized
    @Throws(StorageException::class)
    fun <T> readStream(relativePath: String, read: (InputStream) -> T): T? {
        val target = readableFile(relativePath) ?: return null
        return try {
            target.inputStream().use(read).also { touch(target) }
        } catch (error: IOException) {
            throw StorageException("Unable to read private storage", error)
        }
    }

    /** Reads binary metadata through a scoped input without changing the entry's LRU timestamp. */
    @Synchronized
    @Throws(StorageException::class)
    fun <T> inspect(relativePath: String, read: (DataInput) -> T): T? {
        return try {
            val target = readableFile(relativePath) ?: return null
            DataInputStream(target.inputStream()).use(read)
        } catch (error: IOException) {
            throw StorageException("Unable to inspect private storage", error)
        }
    }

    /**
     * Atomically renames an entry to an unused path without reserving extra quota. Callers with
     * multiple store instances must coordinate mutations of these paths across instances.
     */
    @Synchronized
    @Throws(StorageException::class)
    fun relocate(relativePath: String, destination: String): Boolean {
        val source = readableFile(relativePath) ?: return false
        val target = resolve(destination)
        if (target.exists()) return false
        moveAtomically(source, target)
        return true
    }

    private fun readableFile(relativePath: String): File? {
        val target = resolve(relativePath)
        if (!target.exists()) return null
        if (!target.isFile || !isDescendant(namespaceDirectory, target.canonicalFile)) {
            throw StorageException("Invalid storage path")
        }
        return target
    }

    @Synchronized
    fun delete(relativePath: String): Boolean {
        val target = resolve(relativePath)
        return target.exists() && target.delete()
    }

    @Synchronized
    fun clear(): CleanupResult {
        val entries = scanEntries()
        var removedBytes = 0L
        var removedEntries = 0
        entries.forEach {
            if (it.file.delete()) {
                removedBytes += it.bytes
                removedEntries++
            }
        }
        namespaceDirectory.walkBottomUp()
            .filter { it != namespaceDirectory && it.isDirectory && isDescendant(namespaceDirectory, it.canonicalFile) }
            .forEach(File::delete)
        val remaining = scanEntries()
        return CleanupResult(
            removedEntries = removedEntries,
            removedBytes = removedBytes,
            remainingEntries = remaining.size,
            remainingBytes = remaining.sumOf { it.bytes },
        )
    }
    /** Automatically evicts LRU entries only from cache storage. Durable roots are diagnostic-only. */
    @Synchronized
    fun cleanup(): CleanupResult {
        val entries = scanEntries()
        val remainingBytes = entries.sumOf { it.bytes }
        if (storageRoot != StorageRoot.CACHE) {
            return CleanupResult(0, 0, entries.size, remainingBytes)
        }
        return cleanupEntries(entries, remainingBytes, entries.size)
    }

    /**
     * Reserves enough capacity for a replacement before it becomes visible. This keeps the
     * previous target intact if undeletable entries prevent the resulting store from fitting.
     */
    private fun cleanupForWrite(target: File, targetBytes: Long) {
        val entries = scanEntries().filter { entry -> entry.file.canonicalFile != target }
        val remainingBytes = entries.sumOf { it.bytes } + targetBytes
        val remainingEntries = entries.size + 1
        if (remainingBytes <= quota.maxBytes && remainingEntries <= quota.maxEntries) return
        if (storageRoot != StorageRoot.CACHE) {
            throw StorageException("Durable storage quota cannot be satisfied without data loss")
        }

        val result = cleanupEntries(entries, remainingBytes, remainingEntries)
        if (result.remainingBytes > quota.maxBytes || result.remainingEntries > quota.maxEntries) {
            throw StorageException("Storage quota cannot be satisfied")
        }
    }

    private fun cleanupEntries(
        entries: List<Entry>,
        remainingBytes: Long,
        remainingEntries: Int,
    ): CleanupResult {
        var currentBytes = remainingBytes
        var currentEntries = remainingEntries
        var removedBytes = 0L
        var removedEntries = 0
        for (entry in entries.sortedWith(compareBy<Entry> { it.file.lastModified() }.thenBy { it.relativePath })) {
            if (currentBytes <= quota.maxBytes && currentEntries <= quota.maxEntries) break
            if (deleteFile(entry.file)) {
                currentBytes -= entry.bytes
                currentEntries--
                removedBytes += entry.bytes
                removedEntries++
            }
        }
        return CleanupResult(removedEntries, removedBytes, currentEntries, currentBytes)
    }

    @Synchronized
    fun entries(): List<StoredFile> = scanEntries()
        .sortedBy { it.relativePath }
        .map { StoredFile(it.relativePath, it.bytes) }

    /** Exposed for diagnostics/tests only; callers must not construct paths below this directory. */
    fun directory(): File = namespaceDirectory

    private fun resolve(relativePath: String): File {
        require(isSafeRelativePath(relativePath)) { "Invalid storage path" }
        val target = File(namespaceDirectory, relativePath).canonicalFile
        require(isDescendant(namespaceDirectory, target)) { "Invalid storage path" }
        return target
    }

    private fun touch(file: File) {
        lastAccessMillis = max(lastAccessMillis + 1L, clockMillis())
        if (!file.setLastModified(lastAccessMillis)) throw StorageException("Unable to update storage access time")
    }

    private fun scanEntries(): List<Entry> = namespaceDirectory.walkTopDown()
        .filter { it.isFile && it !in stagedFiles && isDescendant(namespaceDirectory, it.canonicalFile) }
        .map { file ->
            Entry(
                file = file,
                relativePath = file.canonicalFile.relativeTo(namespaceDirectory).invariantSeparatorsPath,
                bytes = file.length(),
            )
        }
        .toList()

    private fun moveAtomically(from: File, to: File) {
        try {
            Files.move(
                from.toPath(),
                to.toPath(),
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (error: IOException) {
            throw StorageException("Unable to atomically replace private storage", error)
        }
    }

    private data class Entry(val file: File, val relativePath: String, val bytes: Long)

    private data class StagedWrite(
        val relativePath: String,
        val target: File,
        val temporary: File,
        val bytes: Long,
        var published: Boolean = false,
    )

    private companion object {
        val stagedFiles: MutableSet<File> = ConcurrentHashMap.newKeySet()
    }
}

internal fun isSafeRelativePath(path: String): Boolean {
    if (path.isBlank() || File(path).isAbsolute) return false
    return path.split('/', '\\').all { segment -> segment.isNotEmpty() && segment != "." && segment != ".." }
}

private fun isSinglePathSegment(value: String): Boolean =
    value.isNotBlank() && isSafeRelativePath(value) && '/' !in value && '\\' !in value

private fun isDescendant(parent: File, candidate: File): Boolean {
    val parentPath = parent.path.trimEnd(File.separatorChar) + File.separatorChar
    return candidate.path == parent.path || candidate.path.startsWith(parentPath)
}
