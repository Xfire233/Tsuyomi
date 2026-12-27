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
import java.lang.ref.WeakReference
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * A private, per-namespace file store with explicit byte/entry limits. Automatic LRU eviction is
 * limited to [StorageRoot.CACHE], where entries are disposable; durable roots fail before deleting
 * existing data. The store never resolves caller paths outside its namespace.
 */
class QuotaFileStore(
    roots: StorageRoots,
    root: StorageRoot,
    private val namespace: String,
    private val quota: StorageQuota,
    private val clockMillis: () -> Long = System::currentTimeMillis,
    private val deleteFile: (File) -> Boolean = File::delete,
    private val incrementalIndex: Boolean = false,
    private val recoverable: Boolean = false,
    private val reclaim: ((group: String, name: String) -> Unit)? = null,
) {
    private val namespaceDirectory: File
    private val state: Namespace
    private val storageRoot = root

    init {
        require(isSinglePathSegment(namespace)) { "Invalid storage namespace" }
        val rootDirectory = roots.directory(root).canonicalFile
        namespaceDirectory = File(rootDirectory, namespace).canonicalFile
        require(isDescendant(rootDirectory, namespaceDirectory)) { "Invalid storage namespace" }
        require(namespaceDirectory.isDirectory || namespaceDirectory.mkdirs() || namespaceDirectory.isDirectory) {
            "Cannot create storage namespace"
        }
        require(!recoverable || root == StorageRoot.NO_BACKUP)
        state = synchronized(namespaces) {
            namespaces[namespaceDirectory]?.get() ?: Namespace(namespaceDirectory).also {
                // Replace the key as well as the cleared value; this live state keeps its own key alive.
                if (recoverable) {
                    restorePending()
                    finishCommitted()
                    if (reclaim != null) for (marker in unclaimed.walkBottomUp().filter(File::isFile)) {
                        reclaim.invoke(marker.parentFile!!.name, marker.name)
                        removeMarker(marker)
                    }
                }
                namespaces.remove(namespaceDirectory)
                namespaces[it.directory] = WeakReference(it)
            }
        }
    }

    private val pending get() = File(namespaceDirectory, ".replacement-pending")
    private val committed get() = File(namespaceDirectory, ".replacement-committed")
    private val unclaimed get() = File(namespaceDirectory, ".replacement-unclaimed")

    /** Logical identity for coordinating a named dependency across live handles of this namespace. */
    class EntryKey internal constructor(private val store: QuotaFileStore, val name: String) {
        val namespace: String get() = store.namespace

        override fun equals(other: Any?): Boolean =
            other is EntryKey && store.state === other.store.state && name == other.name

        override fun hashCode(): Int = 31 * store.state.hashCode() + name.hashCode()
    }

    fun entryKey(name: String): EntryKey {
        require(isSinglePathSegment(name)) { "Invalid dependency name" }
        requireUnreserved(name)
        return EntryKey(this, name)
    }

    /** Opaque dependency names only. The caller, not this store, owns the other namespace. */
    class Claim internal constructor(internal val file: File) {
        fun release() = removeMarker(file)
    }

    fun claim(group: String, name: String): Claim {
        require(recoverable && reclaim != null && isSinglePathSegment(group) && isSinglePathSegment(name))
        val dir = File(unclaimed, group)
        if (!dir.mkdirs() && !dir.isDirectory) throw StorageException("Cannot prepare dependency claim")
        val marker = File(dir, name)
        if (!marker.createNewFile()) throw StorageException("Dependency already claimed")
        return Claim(marker)
    }

    // Adoption shares the normalized set's one atomic decision. A crash during cleanup replays it.
    private fun finishCommitted() {
        if (!committed.exists()) return
        val accepted = File(committed, "accepted")
        for (marker in accepted.walkTopDown().filter(File::isFile)) {
            removeMarker(File(unclaimed, marker.relativeTo(accepted).path))
        }
        if (!committed.deleteRecursively()) throw StorageException("Cannot reclaim previous replacement")
    }

    /** Backups move out one at a time. A process death during rollback simply resumes this walk. */
    private fun restorePending() {
        if (!pending.exists()) return
        for (kind in listOf("old", "absent")) {
            val root = File(pending, kind)
            for (backup in root.walkBottomUp().filter(File::isFile)) {
                val target = resolve(backup.relativeTo(root).invariantSeparatorsPath)
                if (kind == "old") moveAtomically(backup, target)
                else if (target.exists() && !target.delete()) throw StorageException("Cannot remove unfinished entry")
            }
        }
        if (!pending.deleteRecursively()) throw StorageException("Cannot finish replacement recovery")
    }

    /**
     * One durable dependency set, never a network operation. Readers keep opening the old inodes
     * until the guarded directory rename. The only files needed for rollback are the replaced ones.
     * The caller owns logical write ordering; [verify] runs on the staging dispatcher before commit.
     */
    suspend fun replaceVerified(
        entries: Map<String, ByteArray>,
        verify: suspend () -> Boolean,
        claims: Collection<Claim> = emptyList(),
        commit: suspend (() -> Unit) -> Unit,
    ): Boolean = state.replacements.withLock {
        require(recoverable && (entries.isNotEmpty() || claims.isNotEmpty()))
        val context = currentCoroutineContext()
        val targets = entries.mapKeys { resolve(it.key) }
        require(targets.size == entries.size)
        finishCommitted()
        check(!pending.exists())
        var accepted = false
        try {
            synchronized(state) {
                val existing = state.inventory ?: inventory().also { state.inventory = it }
                var bytes = existing.bytes
                var count = existing.entries.size
                for ((target, value) in targets) {
                    val previous = existing.entries[target]
                    if (previous == null) count++
                    bytes += value.size - (previous?.bytes ?: 0L)
                }
                if (bytes > quota.maxBytes || count > quota.maxEntries) throw StorageException("Durable replacement exceeds quota")
                state.replacing = targets.keys
                state.reservedBytes = max(0L, bytes - existing.bytes)
                state.reservedEntries = count - existing.entries.size
            }
            for ((path, value) in entries) {
                context.ensureActive()
                withStagedWrite(path, value) { staged ->
                    synchronized(state) {
                        val exists = staged.target.isFile
                        val backup = File(File(pending, if (exists) "old" else "absent"), path)
                        if (!backup.parentFile!!.mkdirs() && !backup.parentFile!!.isDirectory) throw StorageException("Cannot prepare replacement")
                        if (exists) moveAtomically(staged.target, backup) else check(backup.createNewFile())
                        state.previous[staged.target] = if (exists) backup else null
                        state.reservedBytes += (if (exists) backup.length() else 0L) - staged.bytes
                        if (!exists) state.reservedEntries--
                        replace(staged)
                    }
                }
            }
            if (!verify()) return@withLock false
            for (claim in claims) {
                require(claim.file.parentFile?.parentFile == unclaimed)
                val marker = File(File(pending, "accepted"), claim.file.relativeTo(unclaimed).path)
                if (!marker.parentFile!!.mkdirs() && !marker.parentFile!!.isDirectory || !marker.createNewFile())
                    throw StorageException("Cannot record accepted dependency")
            }
            val buffer = ByteArray(minOf(8192, targets.values.maxOfOrNull { it.size } ?: 0))
            for ((file, expected) in targets) {
                file.inputStream().use { input ->
                    var offset = 0
                    while (offset < expected.size) {
                        context.ensureActive()
                        val count = input.read(buffer, 0, minOf(buffer.size, expected.size - offset))
                        if (count <= 0) return@withLock false
                        for (i in 0 until count) if (buffer[i] != expected[offset + i]) return@withLock false
                        offset += count
                    }
                    if (input.read() != -1) return@withLock false
                }
            }
            commit {
                synchronized(state) {
                    context.ensureActive()
                    moveAtomically(pending, committed)
                    accepted = true
                    state.finishReplacement()
                }
            }
            check(accepted)
            true
        } finally {
            if (accepted) finishCommitted() else synchronized(state) {
                restorePending()
                state.finishReplacement()
                state.inventory = null
            }
        }
    }

    /** [commit] guards only the final atomic replacement; it must invoke its action once or throw. */
    @Synchronized
    @Throws(StorageException::class)
    fun write(relativePath: String, bytes: ByteArray, commit: ((() -> Unit) -> Unit)? = null): StoredFile =
        withStagedWrite(relativePath, bytes) { staged ->
            if (commit == null) publish(staged) else commit { publish(staged) }
            requirePublished(staged)
        }

    /** Inventory on the staging thread; quota and cancellation are still checked at the final move. */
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
            synchronized(state) {
                val existing = state.inventory
                if (existing == null || (incrementalIndex && wouldExceedQuota(existing, staged.target, staged.bytes))) {
                    state.inventory = inventory()
                }
                state.writers++
            }
            try {
                context.ensureActive()
                commit { context.ensureActive(); publish(staged, allowRescan = true) { context.ensureActive() } }
                requirePublished(staged)
            } finally {
                synchronized(state) {
                    if (--state.writers == 0 && !incrementalIndex) state.inventory = null
                }
            }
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
            synchronized(state) { reserve(staged) }
            context.ensureActive()
            commit { synchronized(state) { context.ensureActive(); replace(staged) } }
            requirePublished(staged)
        }
    }

    private inline fun <T> withStagedWrite(relativePath: String, bytes: ByteArray, action: (StagedWrite) -> T): T {
        if (bytes.size.toLong() > quota.maxBytes) throw StorageException("File exceeds configured byte quota")
        val staged = synchronized(state) {
            val target = resolve(relativePath)
            val parent = target.parentFile ?: throw StorageException("Invalid storage path")
            if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) throw StorageException("Cannot create storage directory")
            if (!isDescendant(namespaceDirectory, parent.canonicalFile)) throw StorageException("Invalid storage path")
            val temporary = File(parent, ".${target.name}.${UUID.randomUUID()}.tmp").canonicalFile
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
            synchronized(state) {
                try {
                    if (staged.temporary.exists()) staged.temporary.delete()
                } finally {
                    stagedFiles.remove(staged.temporary)
                    if (staged.temporary.isFile) {
                        val canonical = staged.temporary.canonicalFile
                        state.inventory?.put(Entry(canonical,
                            canonical.relativeTo(namespaceDirectory).invariantSeparatorsPath,
                            canonical.length(), canonical.lastModified()))
                    }
                }
            }
        }
    }

    private fun publish(staged: StagedWrite, allowRescan: Boolean = true, beforeMove: (() -> Unit)? = null) =
        synchronized(state) {
            reserve(staged, allowRescan)
            beforeMove?.invoke()
            replace(staged)
        }

    private fun reserve(staged: StagedWrite, allowRescan: Boolean = true) {
        check(!staged.published) { "Private storage replacement already committed" }
        if (staged.target in state.replacing) throw StorageException("Entry replacement in progress")
        val inventory = state.inventory ?: inventory().also { if (incrementalIndex) state.inventory = it }
        touch(staged.temporary)
        cleanupForWrite(inventory, staged.target, staged.bytes, allowRescan)
    }

    private fun replace(staged: StagedWrite) {
        check(!staged.published) { "Private storage replacement already committed" }
        moveAtomically(staged.temporary, staged.target)
        state.inventory?.put(Entry(staged.target, staged.relativePath, staged.bytes, staged.target.lastModified()))
        staged.published = true
    }

    private fun requirePublished(staged: StagedWrite): StoredFile {
        check(staged.published) { "Private storage replacement was not committed" }
        return StoredFile(staged.relativePath, staged.bytes)
    }

    @Synchronized
    @Throws(StorageException::class)
    fun read(relativePath: String): ByteArray? {
        if (recoverable) return readStream(relativePath) { it.readBytes() }
        val target = readableFile(relativePath) ?: return null
        return try {
            target.readBytes().also { touch(target, ignoreMissing = true) }
        } catch (error: IOException) {
            throw StorageException("Unable to read private storage", error)
        }
    }

    /** Reads through a scoped stream and preserves normal read access/eviction ordering. */
    @Synchronized
    @Throws(StorageException::class)
    fun <T> readStream(relativePath: String, read: (InputStream) -> T): T? {
        return try {
            val target: File
            val stream = synchronized(state) {
                target = readableFile(relativePath) ?: return null
                target.inputStream()
            }
            stream.use(read).also { touch(target, ignoreMissing = true) }
        } catch (error: IOException) {
            throw StorageException("Unable to read private storage", error)
        }
    }

    /** Reads binary metadata through a scoped input without changing the entry's LRU timestamp. */
    @Synchronized
    @Throws(StorageException::class)
    fun <T> inspect(relativePath: String, read: (DataInput) -> T): T? {
        return try {
            val stream = synchronized(state) { readableFile(relativePath)?.inputStream() ?: return null }
            DataInputStream(stream).use(read)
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
    fun relocate(relativePath: String, destination: String): Boolean = synchronized(state) {
        val target = resolve(destination)
        if (resolve(relativePath) in state.replacing || target in state.replacing) return false
        val source = readableFile(relativePath) ?: return false
        if (target.exists()) return false
        moveAtomically(source, target)
        state.inventory?.apply {
            remove(source)
            put(Entry(target, destination, target.length(), target.lastModified()))
        }
        true
    }

    private fun readableFile(relativePath: String): File? {
        val target = resolve(relativePath)
        if (recoverable && state.previous.containsKey(target)) return state.previous[target]
        if (!target.exists()) return null
        if (!target.isFile || !isDescendant(namespaceDirectory, target.canonicalFile)) {
            throw StorageException("Invalid storage path")
        }
        return target
    }

    @Synchronized
    fun delete(relativePath: String): Boolean = synchronized(state) {
        val target = resolve(relativePath)
        if (target in state.replacing) throw StorageException("Entry replacement in progress")
        (target.exists() && target.delete()).also { if (it) state.inventory?.remove(target) }
    }

    @Synchronized
    fun clear(): CleanupResult = synchronized(state) {
        if (state.replacing.isNotEmpty()) throw StorageException("Entry replacement in progress")
        val entries = scanEntries()
        var removedBytes = 0L
        var removedEntries = 0
        entries.forEach {
            if (it.file.delete()) {
                state.inventory?.remove(it.file)
                removedBytes += it.bytes
                removedEntries++
            }
        }
        namespaceDirectory.walkBottomUp()
            .filter { it != namespaceDirectory && it.isDirectory && isDescendant(namespaceDirectory, it.canonicalFile) }
            .forEach(File::delete)
        val remaining = scanEntries()
        if (incrementalIndex) state.inventory = Inventory().apply { remaining.forEach(::put) }
        CleanupResult(
            removedEntries = removedEntries,
            removedBytes = removedBytes,
            remainingEntries = remaining.size,
            remainingBytes = remaining.sumOf { it.bytes },
        )
    }
    /** Automatically evicts LRU entries only from cache storage. Durable roots are diagnostic-only. */
    @Synchronized
    fun cleanup(): CleanupResult = synchronized(state) {
        val entries = scanEntries()
        if (incrementalIndex) state.inventory = Inventory().apply { entries.forEach(::put) }
        val remainingBytes = entries.sumOf { it.bytes }
        if (storageRoot != StorageRoot.CACHE) {
            return CleanupResult(0, 0, entries.size, remainingBytes)
        }
        cleanupEntries(entries, remainingBytes, entries.size)
    }

    private fun wouldExceedQuota(inventory: Inventory, target: File, targetBytes: Long): Boolean {
        val replacing = inventory.entries[target]
        val remainingBytes = inventory.bytes - (replacing?.bytes ?: 0L) + targetBytes
        val remainingEntries = inventory.entries.size + if (replacing == null) 1 else 0
        return remainingBytes > quota.maxBytes || remainingEntries > quota.maxEntries
    }

    /**
     * Reserves enough capacity for a replacement before it becomes visible. This keeps the
     * previous target intact if undeletable entries prevent the resulting store from fitting.
     */
    private fun cleanupForWrite(inventory: Inventory, target: File, targetBytes: Long, allowRescan: Boolean = true) {
        var active = inventory
        var replacing = active.entries[target]
        var remainingBytes = active.bytes - (replacing?.bytes ?: 0L) + targetBytes + state.reservedBytes
        var remainingEntries = active.entries.size + state.reservedEntries + if (replacing == null) 1 else 0
        if (remainingBytes <= quota.maxBytes && remainingEntries <= quota.maxEntries) return
        if (allowRescan && incrementalIndex && state.replacing.isEmpty()) {
            // Refresh incremental index once on apparent quota pressure before failing or evicting.
            active = inventory().also { state.inventory = it }
            replacing = active.entries[target]
            remainingBytes = active.bytes - (replacing?.bytes ?: 0L) + targetBytes
            remainingEntries = active.entries.size + if (replacing == null) 1 else 0
            if (remainingBytes <= quota.maxBytes && remainingEntries <= quota.maxEntries) return
        }
        if (storageRoot != StorageRoot.CACHE) {
            throw StorageException("Durable storage quota cannot be satisfied without data loss")
        }

        val result = cleanupEntries(active.entries.values.filter { it.file != target }, remainingBytes, remainingEntries)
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
        for (entry in entries.sortedWith(compareBy<Entry> { it.accessMillis }.thenBy { it.relativePath })) {
            if (currentBytes <= quota.maxBytes && currentEntries <= quota.maxEntries) break
            if (deleteFile(entry.file)) {
                state.inventory?.remove(entry.file)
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

    private fun requireUnreserved(relativePath: String) {
        require(!recoverable || !relativePath.startsWith(".replacement-")) { "Reserved storage path" }
    }

    private fun resolve(relativePath: String): File {
        require(isSafeRelativePath(relativePath)) { "Invalid storage path" }
        requireUnreserved(relativePath)
        val target = File(namespaceDirectory, relativePath).canonicalFile
        require(isDescendant(namespaceDirectory, target)) { "Invalid storage path" }
        return target
    }

    private fun touch(file: File, ignoreMissing: Boolean = false) {
        // Durable roots never evict. Neither reads nor writes need LRU mtime updates or full-tree scans.
        if (storageRoot != StorageRoot.CACHE) return
        val canonical = file.canonicalFile
        synchronized(state) {
            if (ignoreMissing && !canonical.exists()) return
            if (state.lastAccessMillis == null) {
                state.lastAccessMillis = scanEntries().maxOfOrNull { it.accessMillis } ?: 0L
            }
            val time = max((state.lastAccessMillis ?: canonical.lastModified()) + 1L, clockMillis())
            if (!canonical.setLastModified(time)) {
                if (ignoreMissing && !canonical.exists()) return
                throw StorageException("Unable to update storage access time")
            }
            state.lastAccessMillis = time
            state.inventory?.entries?.get(canonical)?.accessMillis = time
        }
    }

    private fun scanEntries(): List<Entry> = walkEntries().toList()

    private fun walkEntries(): Sequence<Entry> = namespaceDirectory.walkTopDown()
        .onEnter { !recoverable || it.parentFile != namespaceDirectory || !it.name.startsWith(".replacement-") }
        .mapNotNull { file ->
            if (!file.isFile) return@mapNotNull null
            val canonical = file.canonicalFile
            if (canonical in stagedFiles || file in stagedFiles) return@mapNotNull null
            if (!isDescendant(namespaceDirectory, canonical)) return@mapNotNull null
            // A process death can leave the fsynced temporary before quota admission. Match
            // only our reserved staging shape and recheck live writers under their exclusion.
            if (file.name.endsWith(".tmp") && stagingName.matches(file.name) && synchronized(state) {
                    canonical in stagedFiles || !canonical.exists() || canonical.delete()
                }) return@mapNotNull null
            Entry(canonical, canonical.relativeTo(namespaceDirectory).invariantSeparatorsPath, canonical.length(),
                if (storageRoot == StorageRoot.CACHE) canonical.lastModified() else 0L)
        }

    private fun inventory(): Inventory {
        val result = Inventory()
        var newest = 0L
        for (entry in walkEntries()) {
            result.put(entry)
            newest = max(newest, entry.accessMillis)
        }
        if (storageRoot == StorageRoot.CACHE && state.lastAccessMillis == null) state.lastAccessMillis = newest
        return result
    }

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

    private data class Entry(val file: File, val relativePath: String, val bytes: Long, var accessMillis: Long)

    // Only live while a staged writer awaits its authority. All stores for this private namespace
    // update the same inventory at each move/removal. An idle namespace never trusts stale sizes.
    private class Inventory {
        val entries = mutableMapOf<File, Entry>()
        var bytes = 0L
        fun put(entry: Entry) {
            bytes += entry.bytes - (entries.put(entry.file, entry)?.bytes ?: 0L)
        }
        fun remove(file: File) {
            bytes -= entries.remove(file)?.bytes ?: 0L
        }
    }

    private class Namespace(val directory: File) {
        val replacements = Mutex()
        var replacing: Set<File> = emptySet()
        val previous = mutableMapOf<File, File?>()
        var reservedBytes = 0L
        var reservedEntries = 0
        fun finishReplacement() {
            previous.clear()
            replacing = emptySet()
            reservedBytes = 0L
            reservedEntries = 0
        }
        var lastAccessMillis: Long? = null
        var writers = 0
        var inventory: Inventory? = null
    }

    private data class StagedWrite(
        val relativePath: String,
        val target: File,
        val temporary: File,
        val bytes: Long,
        var published: Boolean = false,
    )

    private companion object {
        val namespaces = WeakHashMap<File, WeakReference<Namespace>>()
        val stagingName = Regex("""\..+\.[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}\.tmp""")
        val stagedFiles: MutableSet<File> = ConcurrentHashMap.newKeySet()
        fun removeMarker(marker: File) {
            if (!marker.delete() && marker.exists()) throw StorageException("Cannot release dependency claim")
        }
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
