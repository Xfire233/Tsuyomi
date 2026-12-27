/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import org.tsuyomi.core.files.QuotaFileStore
import org.tsuyomi.core.files.StorageException
import org.tsuyomi.core.files.StorageQuota
import org.tsuyomi.core.files.StorageRoot
import org.tsuyomi.core.files.StorageRoots
import org.tsuyomi.core.media.api.OfflineMediaTarget
import org.tsuyomi.reader.engine.ForumCacheReplaced
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.source.extensionmanager.ReaderDocumentJsonCodec
import org.tsuyomi.shared.sourcecontract.ReaderDocument
import org.tsuyomi.shared.sourcecontract.SourceBookDetail
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceDirectoryUnit
import org.tsuyomi.shared.sourcecontract.SourceHomeFeature
import org.tsuyomi.shared.sourcecontract.SourceHomeFilter
import org.tsuyomi.shared.sourcecontract.SourceHomeFilterOption
import org.tsuyomi.shared.sourcecontract.SourceHomePage
import org.tsuyomi.shared.sourcecontract.SourceHomeSection
import org.tsuyomi.source.extensionmanager.decodeUnavailableChapterRanges
import org.tsuyomi.source.extensionmanager.putUnavailableChapterRanges


internal data class TimedSourceCacheEntry<T>(
    val value: T,
    val fetchedAtEpochMillis: Long?,
)

/**
 * Durable admission point for source data that has already passed extension decoding and host DTO
 * validation. Raw HTML and transport responses never enter this store.
 */
internal open class NormalizedSourceStore(context: Context) {
    private val files by lazy {
        val roots = StorageRoots.from(context)
        QuotaFileStore(
            roots = roots,
            root = StorageRoot.NO_BACKUP,
            namespace = "normalized-source-content",
            quota = StorageQuota(maxBytes = 256L * 1024L * 1024L, maxEntries = 20_000),
            incrementalIndex = true,
            recoverable = true,
            reclaim = { group, path -> OfflineMediaTarget.recover(roots, group, path) },
        )
    }
    fun mediaClaims(): QuotaFileStore = files

    // The evidence is disposable and cannot consume any of the saved-body quota.
    private val chapterAcquisitions by lazy {
        try {
            QuotaFileStore(StorageRoots.from(context), StorageRoot.CACHE, "chapter-acquisition",
                StorageQuota(16 * 1024L, 512), incrementalIndex = true)
        } catch (_: IllegalArgumentException) {
            null // An unavailable cache namespace does not make a saved chapter unreadable.
        } catch (_: java.io.IOException) {
            null
        }
    }

    private val aliasLock = Any()
    private val pendingBindings = ConcurrentHashMap<String, MutableList<Pair<String, () -> Boolean>>>()
    private val coordinationRootKey: String = runCatching { context.applicationContext.noBackupFilesDir.canonicalFile.path }
        .getOrElse { System.identityHashCode(this).toString() }

    private class WriteKeyState {
        val lock = Mutex()
        val jobs = mutableListOf<Job>()
        @Volatile var bookStorageKey: String? = null
        var users = 0
    }

    private fun rootInFlightWrites(): ConcurrentHashMap<String, WriteKeyState> =
        inFlightWritesByRoot.computeIfAbsent(coordinationRootKey) { ConcurrentHashMap() }

    private fun isSameOrDescendantJob(registered: Job, current: Job?): Boolean {
        var cursor = current
        while (cursor != null) {
            if (cursor === registered) return true
            cursor = cursor.parent
        }
        return false
    }

    internal fun registerInFlightWrite(storageKey: String, job: Job, bookStorageKey: String? = null) {
        val map = rootInFlightWrites()
        map.compute(storageKey) { _, existing ->
            val state = existing ?: WriteKeyState()
            if (bookStorageKey != null) state.bookStorageKey = bookStorageKey
            state.jobs.add(job)
            state
        }
        job.invokeOnCompletion {
            map.computeIfPresent(storageKey) { _, state ->
                state.jobs.removeAll { it === job }
                if (state.jobs.isEmpty() && state.users == 0) null else state
            }
        }
    }

    internal suspend fun awaitInFlightWrite(storageKey: String) {
        val self = currentCoroutineContext()[Job]
        while (true) {
            val pending = rootInFlightWrites()[storageKey]?.let { state ->
                var result: List<Job> = emptyList()
                rootInFlightWrites().computeIfPresent(storageKey) { _, s ->
                    result = s.jobs.filterNot { isSameOrDescendantJob(it, self) }
                    s
                }
                result
            }.orEmpty()
            if (pending.isEmpty()) return
            for (job in pending) job.join()
        }
    }

    private suspend fun <T> withStorageKeyWriteLock(storageKey: String, block: suspend () -> T): T {
        val map = rootInFlightWrites()
        val self = currentCoroutineContext()[Job]
        var prior: List<Job> = emptyList()
        var barrier: CompletableJob? = null
        val state = requireNotNull(map.compute(storageKey) { _, existing ->
            val current = existing ?: WriteKeyState()
            current.users++
            val idx = if (self == null) -1 else current.jobs.indexOfFirst { isSameOrDescendantJob(it, self) }
            if (idx >= 0) {
                prior = current.jobs.subList(0, idx).toList()
            } else {
                prior = current.jobs.toList()
                barrier = Job().also { current.jobs.add(it) }
            }
            current
        })
        return try {
            for (job in prior) job.join()
            state.lock.withLock {
                block()
            }
        } finally {
            map.computeIfPresent(storageKey) { _, existing ->
                barrier?.let { b -> existing.jobs.removeAll { it === b } }
                existing.users--
                if (existing.jobs.isEmpty() && existing.users == 0) null else existing
            }
            barrier?.complete()
        }
    }

    /** Capture before acquiring the body, not when a later consumer schedules its write. */
    internal fun captureExplicitWriteEpoch(identity: BookIdentity.Remote, chapterId: String, authority: String?): ExpectedExplicitWriteEpoch {
        val path = documentPath(identity, chapterId, authority)
        return ExpectedExplicitWriteEpoch(path, currentExplicitWriteEpoch(path))
    }

    private fun currentExplicitWriteEpoch(storageKey: String): Long =
        explicitWriteEpochsByRoot[coordinationRootKey]?.get(storageKey)?.get() ?: 0L

    internal fun isCurrent(fence: ExpectedExplicitWriteEpoch): Boolean =
        currentExplicitWriteEpoch(fence.storageKey) == fence.epoch

    /** A retained body or already published forum graph can still gain several new images. */
    internal suspend fun acceptDownloadedMedia(target: OfflineMediaTarget, commit: suspend (() -> Unit) -> Unit,
        onAccepted: () -> Unit = {}) {
        val claims = target.claims
        if (claims.isEmpty()) {
            onAccepted()
            target.accept()
        } else {
            files.replaceVerified(emptyMap(), { true }, claims) { publish ->
                commit { publish(); onAccepted(); target.accept() }
            }
        }
    }

    internal suspend fun markExplicitDownloadAndVerify(
        identity: BookIdentity.Remote,
        contentId: String,
        authority: String?,
        target: OfflineMediaTarget,
        commit: suspend (() -> Unit) -> Unit,
        verify: suspend () -> Boolean,
    ): Boolean {
        val path = documentPath(identity, contentId, authority)
        return withStorageKeyWriteLock(path) {
            if (!verify()) return@withStorageKeyWriteLock false
            acceptDownloadedMedia(target, commit) { explicitWriteEpoch(path).incrementAndGet() }
            true
        }
    }

    private fun explicitWriteEpoch(storageKey: String): AtomicLong =
        explicitWriteEpochsByRoot
            .computeIfAbsent(coordinationRootKey) { ConcurrentHashMap() }
            .computeIfAbsent(storageKey) { AtomicLong(0L) }

    internal class ExpectedExplicitWriteEpoch(
        val storageKey: String,
        val epoch: Long,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<ExpectedExplicitWriteEpoch>
    }

    internal fun directoryProofStorageKey(
        identity: BookIdentity.Remote,
        packageSha256: String,
        grantFingerprint: String,
        credentialPartition: String,
    ): String = directoryProofPath(identity, packageSha256, grantFingerprint, credentialPartition)

    internal suspend fun awaitDocumentWrites(identity: BookIdentity.Remote, contentId: String, authority: String?) {
        val keys = (listOf(documentPath(identity, contentId, authority)) +
            authorityCandidates(authority).map { documentPath(identity, contentId, it) }).distinct()
        for (key in keys) awaitInFlightWrite(key)
    }

    internal suspend fun awaitDirectoryProofWrites(
        identity: BookIdentity.Remote,
        packageSha256: String,
        grantFingerprint: String,
        credentialPartition: String,
    ) {
        awaitInFlightWrite(directoryProofPath(identity, packageSha256, grantFingerprint, credentialPartition))
    }

    internal suspend fun awaitBookDocumentWrites(identity: BookIdentity.Remote) {
        val expectedBookKey = identity.storageKey
        while (true) {
            val map = rootInFlightWrites()
            val matching = buildList {
                for (key in map.keys.toList()) {
                    map.computeIfPresent(key) { _, state ->
                        if (state.bookStorageKey == expectedBookKey) addAll(state.jobs)
                        state
                    }
                }
            }
            if (matching.isEmpty()) return
            for (job in matching) job.join()
        }
    }

    internal companion object {
        private val inFlightWritesByRoot = ConcurrentHashMap<String, ConcurrentHashMap<String, WriteKeyState>>()
        private val explicitWriteEpochsByRoot = ConcurrentHashMap<String, ConcurrentHashMap<String, AtomicLong>>()

        internal fun documentWriteTag(identity: BookIdentity.Remote, chapterId: String): String =
            "doc:${identity.storageKey}:$chapterId"

        internal suspend fun awaitAllInFlightWrites(context: Context) {
            val key = runCatching { context.applicationContext.noBackupFilesDir.canonicalFile.path }.getOrNull() ?: return
            while (true) {
                val map = inFlightWritesByRoot[key] ?: return
                val jobs = buildList {
                    for (k in map.keys.toList()) {
                        map.computeIfPresent(k) { _, state ->
                            addAll(state.jobs)
                            state
                        }
                    }
                }
                if (jobs.isEmpty()) return
                for (job in jobs) job.join()
            }
        }
    }

    internal fun deferAuthorityBinding(owner: String, previous: String, current: () -> Boolean) {
        synchronized(aliasLock) {
            pendingBindings.getOrPut(owner) { mutableListOf() }.add(previous to current)
        }
    }

    private fun boundAuthorities(owner: String): List<String> = synchronized(aliasLock) {
        val pending = pendingBindings.remove(owner)
        pending?.forEach { (previous, current) ->
            if (current()) bindAuthority(owner, previous, current)
        }
        ordinaryAuthorities(owner)
    }

    /** Only the current installed owner or an explicitly approved signer transfer may add aliases. */
    fun bindAuthority(owner: String, previous: String) = bindAuthority(owner, previous) { true }

    private fun bindAuthority(owner: String, previous: String, admitted: () -> Boolean) {
        require(owner.matches(Regex("[a-f0-9]{64}")) && previous.matches(Regex("[a-f0-9]{64}")))
        if (owner == previous) return
        synchronized(aliasLock) {
            val current = ordinaryAuthorities(owner)
            val aliases = (current + ordinaryAuthorities(previous)).distinct().filterNot { it == owner }
            if (aliases == current.subList(1, current.size)) return
            files.write("owners/$owner.json", JsonArray(aliases.map(::JsonPrimitive)).toString().encodeToByteArray()) { replace ->
                if (!admitted()) throw kotlinx.coroutines.CancellationException("Source cache owner retired")
                replace()
            }
        }
    }

    private fun readStringListJson(path: String): List<String> = files.read(path)?.let { bytes ->
        runCatching {
            Json.parseToJsonElement(bytes.decodeToString()).jsonArray.map { item -> item.jsonPrimitive.content }
        }.getOrNull()
    }.orEmpty()

    private fun ordinaryAuthorities(owner: String): List<String> = listOf(owner) + readStringListJson("owners/$owner.json")

    // Signer-transfer grants direct access to the approved owner's bytes, never that owner's aliases.
    private fun transferredAuthority(owner: String): Pair<String, String>? = files.read("signer-owners/$owner.json")?.let { bytes ->
        runCatching {
            val binding = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
            binding.getValue("owner").jsonPrimitive.content to binding.getValue("package").jsonPrimitive.content
        }.getOrNull()
    }

    private fun authorityCandidates(owner: String?): List<String?> = if (owner == null) listOf(null) else
        (boundAuthorities(owner) + listOfNotNull(transferredAuthority(owner)?.first)).distinct()

    fun transferSignerOwner(sourceId: String, oldPackage: String, oldGrant: String, oldOwner: String, newOwner: String) {
        require(listOf(oldPackage, oldOwner, newOwner).all { it.matches(Regex("[a-f0-9]{64}")) } && oldOwner != newOwner)
        val existing = transferredAuthority(newOwner)
        if (existing != null && existing != (oldOwner to oldPackage)) return
        migrateForumOwner(sourceId, newOwner, previousOwner = oldOwner, transferPackage = oldPackage, transferGrant = oldGrant)
        if (existing == null) {
            files.write("signer-owners/$newOwner.json", buildJsonObject {
                put("owner", JsonPrimitive(oldOwner)); put("package", JsonPrimitive(oldPackage))
            }.toString().encodeToByteArray())
        }
    }

    fun bindHomeOwner(sourceId: String, packageRevision: String, credentialRevision: String, owner: String) {
        val identity = "$sourceId\u0000$packageRevision\u0000$credentialRevision"
        val id = SourceSearchStore.digest(identity)
        val path = "home-aliases/$owner.json"
        synchronized(aliasLock) {
            val aliases = readStringListJson(path)
            if (identity !in aliases) files.write(path, JsonArray((aliases + identity).map(::JsonPrimitive)).toString().encodeToByteArray())
            if (files.read("home-owners/$id.json")?.decodeToString() != owner)
                files.write("home-owners/$id.json", owner.encodeToByteArray())
        }
    }

    /** Forum migration enumerates records only after their complete stored lease proves custody. */
    private fun forumRecords(): Sequence<Pair<String, ByteArray>> = files.entries().asSequence().filter {
        it.relativePath.startsWith("forum/") && it.relativePath.endsWith(".json")
    }.mapNotNull { entry -> files.read(entry.relativePath)?.let { entry.relativePath.removePrefix("forum/").removeSuffix(".json") to it } }

    /** Rekeys pages, indexes, catalogues, spans and boundaries only after proven owner admission. */
    fun migrateForumOwner(sourceId: String, owner: String, previousOwner: String = owner,
        legacyPackage: String? = null, legacyGrant: String? = null, legacyCredential: String? = null,
        transferPackage: String? = null, transferGrant: String? = null) {
        val transferKey = if (transferPackage == null) "" else "\u0000$transferPackage\u0000$transferGrant"
        val marker = "forum-migrations/${SourceSearchStore.digest("$owner\u0000$previousOwner\u0000$legacyPackage\u0000$legacyGrant\u0000$legacyCredential$transferKey")}.json"
        if (files.read(marker) != null) return
        val priorFingerprint = SourceSearchStore.digest("$sourceId\u0000$previousOwner")
        val nextFingerprint = SourceSearchStore.digest("$sourceId\u0000$owner")
        val legacyFingerprint = if (legacyPackage == null || legacyGrant == null || legacyCredential == null) null else
            SourceSearchStore.digest("$sourceId\u0000$legacyPackage\u0000$legacyGrant\u0000$legacyCredential")
        data class Record(val key: String, val lease: org.tsuyomi.shared.sourcecontract.ForumSourceLease,
            val value: JsonObject, val initial: Boolean)
        val records = forumRecords().mapNotNull { (key, bytes) ->
            runCatching {
                val value = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
                val initial = value["lease"] == null
                val lease = ForumCacheCodec.decodeLease(if (initial) value else value.getValue("lease").jsonObject)
                require(lease.book.sourceId == sourceId && (lease.credentialRevision == previousOwner ||
                    lease.credentialRevision == owner || lease.credentialRevision == legacyCredential))
                Record(key, lease, value, initial)
            }.getOrNull()
        }.toList()
        val admitted = records.filter { (key, lease, value, initial) ->
            val durableOwned = lease.credentialRevision == previousOwner && lease.sourceFingerprint == priorFingerprint &&
                (transferPackage == null || lease.packageRevision == transferPackage && lease.grantRevision == transferGrant)
            val legacyOwned = legacyFingerprint != null && lease.packageRevision == legacyPackage && lease.grantRevision == legacyGrant &&
                lease.credentialRevision == legacyCredential && lease.sourceFingerprint == legacyFingerprint
            if (!durableOwned && !legacyOwned) return@filter false
            if (legacyOwned && !initial) return@filter true
            val expectedKey = if (initial) ForumCacheCodec.initialKey(lease.book, lease.sourceFingerprint) else {
                val suffix = when (val kind = (value["kind"] as? JsonPrimitive)?.content) {
                    "page" -> "page:${(value["page"] as? JsonPrimitive)?.content}"
                    "span" -> "span:${(value["fingerprint"] as? JsonPrimitive)?.content}:${(value["entry"] as? JsonPrimitive)?.content}"
                    "catalogue", "post-index", "story-boundary" -> kind
                    else -> null
                }
                suffix?.let { ForumCacheCodec.key(lease, it) }
            }
            key == expectedKey
        }
        fun rebind(lease: org.tsuyomi.shared.sourcecontract.ForumSourceLease) = lease.copy(credentialRevision = owner, sourceFingerprint = nextFingerprint)
        fun dependencyKey(lease: org.tsuyomi.shared.sourcecontract.ForumSourceLease, page: Int) =
            "${lease.book.storageKey}\u0000${lease.navigationRevision}\u0000${lease.ownerId}\u0000$page"
        val dependencies = if (transferPackage != null) emptyMap() else admitted.filter { !it.initial && it.value["kind"]?.jsonPrimitive?.content == "page" }.associate { record ->
            val page = ForumCacheCodec.decodePage(record.value, record.lease)
            dependencyKey(record.lease, page.physicalPage) to org.tsuyomi.reader.engine.forumPageDependency(page)
        }
        fun reboundDependencies(lease: org.tsuyomi.shared.sourcecontract.ForumSourceLease, values: List<org.tsuyomi.reader.engine.ForumPageDependency>) =
            if (transferPackage != null) values else values.map { dependencies[dependencyKey(lease, it.physicalPage)] ?: it }
        val catalogues = admitted.filter { !it.initial && it.value["kind"]?.jsonPrimitive?.content == "catalogue" }.mapNotNull { record ->
            runCatching {
                val old = ForumCacheCodec.decodeCatalogue(record.value, record.lease)
                val lease = rebind(record.lease)
                val deps = reboundDependencies(record.lease, old.dependencies).filter { it.physicalPage == 1 }
                val fingerprint = org.tsuyomi.reader.engine.forumCatalogueFingerprint(lease, old.entries, deps)
                (record.lease to record.value.getValue("fingerprint").jsonPrimitive.content) to
                    old.copy(lease = lease, dependencies = deps, fingerprint = fingerprint)
            }.getOrNull()
        }.toMap()
        val transfers = mutableMapOf<BookIdentity.Remote, MutableMap<String, JsonObject>>()
        val conflicts = mutableSetOf<BookIdentity.Remote>()
        fun persist(lease: org.tsuyomi.shared.sourcecontract.ForumSourceLease, key: String, value: JsonObject) {
            val path = "forum/$key.json"
            if (transferPackage == null) {
                if (files.read(path) == null) files.write(path, value.toString().encodeToByteArray())
            } else {
                val previousValue = transfers.getOrPut(lease.book) { linkedMapOf() }.putIfAbsent(key, value)
                if (previousValue != null && previousValue != value) conflicts += lease.book
            }
        }
        for (record in admitted) {
            val lease = rebind(record.lease)
            if (record.initial) {
                persist(lease, ForumCacheCodec.initialKey(lease.book, nextFingerprint), ForumCacheCodec.lease(lease))
                continue
            }
            val kind = record.value.getValue("kind").jsonPrimitive.content
            val value: JsonObject
            val suffix: String
            when (kind) {
                "catalogue" -> {
                    val current = catalogues[record.lease to record.value.getValue("fingerprint").jsonPrimitive.content] ?: continue
                    value = ForumCacheCodec.catalogue(current); suffix = "catalogue"
                }
                "span" -> {
                    val old = runCatching { ForumCacheCodec.decodeSpan(record.value, record.lease) }.getOrNull() ?: continue
                    val catalogue = catalogues[record.lease to old.catalogueFingerprint] ?: continue
                    val current = old.copy(lease = lease, catalogueFingerprint = catalogue.fingerprint,
                        dependencies = reboundDependencies(record.lease, old.dependencies))
                    value = ForumCacheCodec.span(current); suffix = "span:${catalogue.fingerprint}:${current.entryId}"
                }
                "page", "post-index", "story-boundary" -> {
                    value = JsonObject(record.value + ("lease" to ForumCacheCodec.lease(lease)))
                    suffix = if (kind == "page") "page:${record.value.getValue("page").jsonPrimitive.content}" else kind
                }
                else -> continue
            }
            persist(lease, ForumCacheCodec.key(lease, suffix), value)
        }
        if (transferPackage != null) {
            // A forum cache is a dependency graph, not independently mergeable page facts.
            val destination = records.filter { it.lease.credentialRevision == owner && it.lease.sourceFingerprint == nextFingerprint }
                .groupBy { it.lease.book }
            for ((book, batch) in transfers) {
                if (book in conflicts || destination[book].orEmpty().any { batch[it.key] != it.value }) continue
                // Also reject a corrupt/unknown file at a destination key; do not mix two graphs.
                val missing = batch.filterKeys { key -> files.read("forum/$key.json") == null }
                if (batch.keys.any { key -> key !in missing && destination[book].orEmpty().none { it.key == key } }) continue
                missing.forEach { (key, value) ->
                    files.write("forum/$key.json", value.toString().encodeToByteArray())
                }
            }
        }
        files.write(marker, byteArrayOf(1))
    }

    private fun readOwned(path: (String?) -> String, authority: String?): ByteArray? {
        files.read(path(authority))?.let { return it }
        if (authority != null) for (candidate in authorityCandidates(authority)) {
            if (candidate != authority) files.read(path(candidate))?.let { return it }
        }
        return null
    }
    internal fun readForumRecord(key: String): ByteArray? = files.read("forum/$key.json")
    /** Stream only a record's leading metadata; the caller never needs to materialize unrelated documents. */
    internal suspend fun <T> readForumHeader(key: String, read: (java.io.InputStream) -> T?): T? {
        currentCoroutineContext().ensureActive()
        return try { files.readStream("forum/$key.json", read) } catch (_: StorageException) { null }
    }
    internal fun forumWriteEpoch(initialKey: String): ExpectedExplicitWriteEpoch {
        val path = "forum/$initialKey.json"
        return ExpectedExplicitWriteEpoch(path, currentExplicitWriteEpoch(path))
    }

    internal suspend fun writeForumRecord(key: String, bytes: ByteArray, epoch: ExpectedExplicitWriteEpoch = forumWriteEpoch(key),
        commit: suspend (() -> Unit) -> Unit) {
        withStorageKeyWriteLock(epoch.storageKey) {
            if (!isCurrent(epoch)) throw ForumCacheReplaced()
            require(bytes.size <= 16 * 1024 * 1024)
            try { files.writeSuspending("forum/$key.json", bytes, commit) }
            catch (error: StorageException) { throw java.io.IOException("forum-private-storage", error) }
        }
    }

    /** Reader publication shares the download lock but never advances the explicit download epoch. */
    internal suspend fun writeForumPage(epoch: ExpectedExplicitWriteEpoch, entries: () -> Map<String, ByteArray>,
        commit: suspend (() -> Unit) -> Unit) {
        withStorageKeyWriteLock(epoch.storageKey) {
            if (!isCurrent(epoch)) throw ForumCacheReplaced()
            try {
                val filesByPath = entries().mapKeys { "forum/${it.key}.json" }
                if (!files.replaceVerified(filesByPath, verify = { true }, commit = commit))
                    throw java.io.IOException("forum-page-readback")
            } catch (error: StorageException) { throw java.io.IOException("forum-private-storage", error) }
        }
    }

    internal suspend fun replaceForumRecords(
        entries: Map<String, ByteArray>, epoch: ExpectedExplicitWriteEpoch,
        compatible: suspend () -> Boolean, verify: suspend () -> Boolean,
        commit: suspend (() -> Unit) -> Unit,
    ): Boolean = withStorageKeyWriteLock(epoch.storageKey) {
        if (!isCurrent(epoch) || !compatible()) return@withStorageKeyWriteLock false
        val target = currentCoroutineContext()[OfflineMediaTarget]
        val claims = target?.claims.orEmpty()
        fun accepted() { explicitWriteEpoch(epoch.storageKey).incrementAndGet(); target?.accept() }
        if (entries.isEmpty() && claims.isEmpty()) {
            if (!verify()) return@withStorageKeyWriteLock false
            commit(::accepted)
            true
        } else files.replaceVerified(entries.mapKeys { "forum/${it.key}.json" }, verify, claims) { publish ->
            commit { publish(); accepted() }
        }
    }

    suspend fun writeDetail(
        detail: SourceBookDetail,
        authority: String? = null,
        commit: suspend (() -> Unit) -> Unit = { it() },
    ) = writeDetail(detail, authority, packageRevision = null, fetchedAtEpochMillis = System.currentTimeMillis(), commit = commit)

    suspend fun writeDetail(
        detail: SourceBookDetail,
        authority: String?,
        packageRevision: String?,
        commit: suspend (() -> Unit) -> Unit = { it() },
    ) = writeDetail(detail, authority, packageRevision, fetchedAtEpochMillis = System.currentTimeMillis(), commit = commit)

    suspend fun writeDetail(
        detail: SourceBookDetail,
        authority: String? = null,
        packageRevision: String? = null,
        fetchedAtEpochMillis: Long,
        commit: suspend (() -> Unit) -> Unit = { it() },
    ) {
        files.writeSuspending(
            detailPath(detail.summary.identity, authority),
            SourceValueCodec.encodeDetail(detail, packageRevision, fetchedAtEpochMillis),
            commit,
        )
    }

    fun readTimedDetail(
        identity: BookIdentity.Remote,
        authority: String? = null,
        expectedPackageRevision: String? = null,
        requirePackageRevision: Boolean = false,
        requireExplicitCoverPurpose: Boolean = false,
    ): TimedSourceCacheEntry<SourceBookDetail>? =
        readDetailRecord(identity, authority, expectedPackageRevision, requirePackageRevision) { value, current ->
            if (!current) null else SourceValueCodec.decodeTimedDetail(value).let { entry ->
                val detail = entry.value
                val sanitized = if (!requireExplicitCoverPurpose || detail.summary.coverUrl == null ||
                    value.requiredObject("summary").nullableString("coverPurpose") != null) detail
                else detail.copy(summary = detail.summary.copy(coverUrl = null))
                if (sanitized == detail) entry else entry.copy(value = sanitized)
            }
        }

    fun readDetail(
        identity: BookIdentity.Remote,
        authority: String? = null,
        expectedPackageRevision: String? = null,
        requirePackageRevision: Boolean = false,
        requireExplicitCoverPurpose: Boolean = false,
    ): SourceBookDetail? = readTimedDetail(
        identity = identity,
        authority = authority,
        expectedPackageRevision = expectedPackageRevision,
        requirePackageRevision = requirePackageRevision,
        requireExplicitCoverPurpose = requireExplicitCoverPurpose,
    )?.value

    class DetailForRestore(
        val summary: SourceBookSummary,
        val currentDetail: SourceBookDetail?,
        val fetchedAtEpochMillis: Long? = null,
    )

    /** The first owned record can seed the summary even when its revision cannot supply Detail. */
    open fun readDetailForRestore(
        identity: BookIdentity.Remote,
        authority: String?,
        expectedPackageRevision: String?,
        requirePackageRevision: Boolean,
    ): DetailForRestore? = readDetailRecord(identity, authority, expectedPackageRevision, requirePackageRevision) { value, current ->
        val entry = SourceValueCodec.decodeTimedDetail(value)
        if (entry.value.summary.identity != identity) null
        else DetailForRestore(
            summary = entry.value.summary,
            currentDetail = if (current) entry.value else null,
            fetchedAtEpochMillis = if (current) entry.fetchedAtEpochMillis else null,
        )
    }

    private inline fun <T> readDetailRecord(
        identity: BookIdentity.Remote,
        authority: String?,
        expectedPackageRevision: String?,
        requirePackageRevision: Boolean,
        project: (JsonObject, Boolean) -> T?,
    ): T? = runCatching {
        val bytes = readOwned({ detailPath(identity, it) }, authority) ?: return null
        val value = SourceValueCodec.parseDetail(bytes)
        project(value, SourceValueCodec.matchesDetailRevision(value, expectedPackageRevision, requirePackageRevision))
    }.getOrNull()

    suspend fun writeDirectory(
        directory: SourceDirectory,
        authority: String? = null,
        commit: suspend (() -> Unit) -> Unit = { it() },
    ) = writeDirectory(directory, authority, fetchedAtEpochMillis = System.currentTimeMillis(), commit = commit)

    suspend fun writeDirectory(
        directory: SourceDirectory,
        authority: String? = null,
        fetchedAtEpochMillis: Long,
        commit: suspend (() -> Unit) -> Unit = { it() },
    ) {
        val path = directoryPath(directory.bookIdentity, authority)
        withStorageKeyWriteLock(path) {
            files.writeSuspending(
                path,
                SourceValueCodec.encodeDirectory(directory, fetchedAtEpochMillis),
                commit,
            )
        }
    }

    open fun readTimedDirectory(
        identity: BookIdentity.Remote,
        authority: String? = null,
    ): TimedSourceCacheEntry<SourceDirectory>? = runCatching {
        readOwned({ directoryPath(identity, it) }, authority)?.let(SourceValueCodec::decodeTimedDirectory)
    }.getOrNull()

    fun readDirectory(identity: BookIdentity.Remote, authority: String? = null): SourceDirectory? =
        readTimedDirectory(identity, authority)?.value

    private fun directoryProofPath(
        identity: BookIdentity.Remote,
        packageSha256: String,
        grantFingerprint: String,
        credentialPartition: String,
    ): String = "directory-proofs/${
        SourceSearchStore.digest(
            "${identity.sourceId}\u0000${identity.remoteBookId}\u0000$packageSha256\u0000$grantFingerprint\u0000$credentialPartition",
        )
    }.json"

    private fun directoryProofDigest(
        directory: SourceDirectory,
        packageSha256: String,
        grantFingerprint: String,
        credentialPartition: String,
    ): String = MessageDigest.getInstance("SHA-256").apply {
        fun addField(value: String) {
            update("${value.length}:$value\u0000".encodeToByteArray())
        }
        addField("directory-proof-v1")
        addField(directory.bookIdentity.sourceId)
        addField(directory.bookIdentity.remoteBookId)
        addField(packageSha256)
        addField(grantFingerprint)
        addField(credentialPartition)
        addField(directory.complete.toString())
        addField(directory.chapters.size.toString())
        for (chapter in directory.chapters) {
            addField(chapter.chapterId)
            addField(chapter.title)
            addField(chapter.url)
            addField(chapter.volumeTitle.orEmpty())
        }
    }.digest().joinToString("") { "%02x".format(it.toInt() and 0xff) }

    suspend fun writeDirectoryProof(
        directory: SourceDirectory,
        packageSha256: String,
        grantFingerprint: String,
        credentialPartition: String,
        commit: suspend (() -> Unit) -> Unit = { it() },
    ) {
        val digest = directoryProofDigest(directory, packageSha256, grantFingerprint, credentialPartition)
        val payload = buildJsonObject {
            put("version", JsonPrimitive(1))
            put("sourceId", JsonPrimitive(directory.bookIdentity.sourceId))
            put("remoteBookId", JsonPrimitive(directory.bookIdentity.remoteBookId))
            put("packageSha256", JsonPrimitive(packageSha256))
            put("grantFingerprint", JsonPrimitive(grantFingerprint))
            put("credentialPartition", JsonPrimitive(credentialPartition))
            put("complete", JsonPrimitive(directory.complete))
            put("chapters", buildJsonArray {
                directory.chapters.forEach { chapter ->
                    add(buildJsonObject {
                        put("chapterId", JsonPrimitive(chapter.chapterId))
                        put("title", JsonPrimitive(chapter.title))
                        put("url", JsonPrimitive(chapter.url))
                        chapter.volumeTitle?.let { put("volumeTitle", JsonPrimitive(it)) }
                    })
                }
            })
            put("proofDigest", JsonPrimitive(digest))
        }.toString().encodeToByteArray()
        val path = directoryProofPath(directory.bookIdentity, packageSha256, grantFingerprint, credentialPartition)
        withStorageKeyWriteLock(path) {
            files.writeSuspending(
                path,
                payload,
                commit,
            )
        }
    }

    fun readDirectoryProof(
        identity: BookIdentity.Remote,
        packageSha256: String,
        grantFingerprint: String,
        credentialPartition: String,
    ): SourceDirectory? = runCatching {
        val path = directoryProofPath(identity, packageSha256, grantFingerprint, credentialPartition)
        val bytes = files.read(path) ?: return null
        val root = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
        if (root["version"]?.jsonPrimitive?.intOrNull != 1) return null
        if (root["sourceId"]?.jsonPrimitive?.contentOrNull != identity.sourceId) return null
        if (root["remoteBookId"]?.jsonPrimitive?.contentOrNull != identity.remoteBookId) return null
        if (root["packageSha256"]?.jsonPrimitive?.contentOrNull != packageSha256) return null
        if (root["grantFingerprint"]?.jsonPrimitive?.contentOrNull != grantFingerprint) return null
        if (root["credentialPartition"]?.jsonPrimitive?.contentOrNull != credentialPartition) return null
        val complete = root["complete"]?.jsonPrimitive?.booleanOrNull ?: return null
        val chapters = root["chapters"]?.jsonArray?.map { element ->
            val obj = element.jsonObject
            SourceChapter(
                chapterId = obj.getValue("chapterId").jsonPrimitive.content,
                title = obj.getValue("title").jsonPrimitive.content,
                url = obj.getValue("url").jsonPrimitive.content,
                volumeTitle = obj["volumeTitle"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull,
            )
        } ?: return null
        val expectedDigest = root["proofDigest"]?.jsonPrimitive?.contentOrNull ?: return null
        val directory = SourceDirectory(bookIdentity = identity, chapters = chapters, complete = complete)
        val actualDigest = directoryProofDigest(directory, packageSha256, grantFingerprint, credentialPartition)
        if (!MessageDigest.isEqual(expectedDigest.encodeToByteArray(), actualDigest.encodeToByteArray())) return null
        directory
    }.getOrNull()

    suspend fun deleteDirectoryProof(
        identity: BookIdentity.Remote,
        packageSha256: String,
        grantFingerprint: String,
        credentialPartition: String,
    ) {
        val path = directoryProofPath(identity, packageSha256, grantFingerprint, credentialPartition)
        withStorageKeyWriteLock(path) {
            files.delete(path)
        }
    }

    data class ChapterAcquisition(val packageRevision: String, val chapter: SourceChapter) {
        fun digestFor(path: String): MessageDigest = MessageDigest.getInstance("SHA-256").apply {
            val (_, title, url, volume) = chapter
            update("$path\u0000$packageRevision\u0000${title.length}:$title${url.length}:$url${volume.orEmpty().length}:${volume.orEmpty()}".encodeToByteArray())
        }
    }

    suspend fun writeDocument(identity: BookIdentity.Remote, document: ReaderDocument, authority: String? = null,
        commit: suspend (() -> Unit) -> Unit = { it() }) = writeDocument(identity, document, authority, null, commit)

    open suspend fun writeDocument(identity: BookIdentity.Remote, document: ReaderDocument, authority: String?,
        acquisition: ChapterAcquisition?, commit: suspend (() -> Unit) -> Unit = { it() }) {
        val chapterId = document.identity.contentId
        val path = documentPath(identity, chapterId, authority)
        val fence = currentCoroutineContext()[ExpectedExplicitWriteEpoch]
        withStorageKeyWriteLock(path) {
            if (fence != null && fence.storageKey == path && !isCurrent(fence)) {
                return@withStorageKeyWriteLock
            }
            writeDocumentLocked(identity, document, path, acquisition, commit)
        }
    }

    private suspend fun writeDocumentLocked(
        identity: BookIdentity.Remote,
        document: ReaderDocument,
        path: String,
        acquisition: ChapterAcquisition?,
        commit: suspend (() -> Unit) -> Unit,
    ) {
        require(document.identity.book == identity) { "Document identity does not match storage identity" }
        val chapterId = document.identity.contentId
        require(acquisition == null || acquisition.chapter.chapterId == chapterId) { "Acquisition does not match chapter" }
        val bytes = SourceValueCodec.encodeDocument(document)
        files.writeSuspending(path, bytes, commit)
        recordAcquisition(acquisition, path, bytes)
    }

    private suspend fun recordAcquisition(acquisition: ChapterAcquisition?, path: String, bytes: ByteArray) {
        if (acquisition != null) {
            // Optional evidence, not a second saved chapter. Preserve the original replay format;
            // a missing/failed/stale sidecar can only make a later download acquire the body again.
            try {
                // The body already passed the publication fence; this evidence only matches those exact bytes.
                chapterAcquisitions?.writeSuspending(acquisitionPath(path), acquisition.digestFor(path).digest(bytes)) { it() }
            } catch (_: StorageException) { }
        }
    }

    fun readDocument(identity: BookIdentity.Remote, contentId: String, authority: String? = null): ReaderDocument? = runCatching {
        readOwned({ documentPath(identity, contentId, it) }, authority)?.let(SourceValueCodec::decodeDocument)
            ?.takeIf { it.identity.book == identity && it.identity.contentId == contentId }
    }.getOrNull()

    class AcquiredDocument(val document: ReaderDocument, val verifyReadback: suspend () -> Boolean)

    /** Replay and download reuse differ: only bytes proven under this package and exact chapter qualify. */
    fun readAcquiredDocument(identity: BookIdentity.Remote, authority: String, acquisition: ChapterAcquisition): AcquiredDocument? = runCatching {
        val chapterId = acquisition.chapter.chapterId
        val path = documentPath(identity, chapterId, authority)
        val proof = chapterAcquisitions?.read(acquisitionPath(path)) ?: return null
        val bytes = files.read(path) ?: return null
        if (!MessageDigest.isEqual(proof, acquisition.digestFor(path).digest(bytes))) return null
        val document = SourceValueCodec.decodeDocument(bytes)
        if (document.identity.book != identity || document.identity.contentId != chapterId) return null
        val size = bytes.size
        AcquiredDocument(document) {
            val context = currentCoroutineContext()
            try {
                files.readStream(path) { stream ->
                    val digest = acquisition.digestFor(path)
                    val buffer = ByteArray(minOf(size, 8 * 1024))
                    var remaining = size
                    while (remaining > 0) {
                        context.ensureActive()
                        val count = stream.read(buffer, 0, minOf(remaining, buffer.size))
                        if (count == -1) return@readStream false
                        digest.update(buffer, 0, count)
                        remaining -= count
                    }
                    stream.read() == -1 && MessageDigest.isEqual(proof, digest.digest())
                } == true
            } catch (_: StorageException) {
                false
            }
        }
    }.getOrNull()

    suspend fun writeHome(
        sourceId: String,
        packageRevision: String,
        credentialRevision: String,
        selectedFilters: Map<String, String>,
        cursor: String?,
        page: SourceHomePage,
        missingMediaPurpose: Boolean = false,
        commit: suspend (() -> Unit) -> Unit = { it() },
    ) {
        require(page.sections.all { section ->
            section.items.all { item -> item.identity.sourceId == sourceId }
        }) { "Source Home page contains a foreign source identity" }
        files.writeSuspending(
            homePaths(sourceId, packageRevision, credentialRevision, selectedFilters, cursor, forWrite = true).single(),
            SourceValueCodec.encodeHome(page, missingMediaPurpose),
            commit,
        )
    }

    open fun readHome(
        sourceId: String,
        packageRevision: String,
        credentialRevision: String,
        selectedFilters: Map<String, String>,
        cursor: String?,
        onMissingMediaPurpose: (SourceHomePage) -> Unit = {},
    ): SourceHomePage? = runCatching {
        var missingMediaPurpose = false
        homePaths(sourceId, packageRevision, credentialRevision, selectedFilters, cursor).firstNotNullOfOrNull(files::read)
            ?.let { bytes -> SourceValueCodec.decodeHome(bytes) { missingMediaPurpose = it } }
            ?.takeIf { page ->
                page.sections.all { section ->
                    section.items.all { item -> item.identity.sourceId == sourceId }
                }
            }
            ?.let { page ->
                val authorities = homeCoverAuthorities(sourceId, packageRevision, credentialRevision)
                page.copy(sections = page.sections.map { section ->
                    section.copy(items = section.items.map { book -> bookWithPersistedCover(book, authorities) })
                })
            }?.also { page -> if (missingMediaPurpose) onMissingMediaPurpose(page) }
    }.getOrNull()


    private fun homePaths(sourceId: String, packageRevision: String, credentialRevision: String,
        selectedFilters: Map<String, String>, cursor: String?, forWrite: Boolean = false): List<String> {
        val identity = "$sourceId\u0000$packageRevision\u0000$credentialRevision"
        val owner = files.read("home-owners/${SourceSearchStore.digest(identity)}.json")?.decodeToString()
        val query = buildString {
            selectedFilters.toSortedMap().forEach { (key, value) ->
                append(key.length).append(':').append(key).append(value.length).append(':').append(value)
            }
        }
        fun path(key: String, page: String? = cursor) = "home/${SourceSearchStore.digest("$key\u0000$query\u0000${page.orEmpty()}")}.json"
        if (owner == null) return listOf(path(identity))
        if (forWrite) return listOf(path("$sourceId\u0000owner:$owner"))
        fun legacyIdentities(alias: String) = readStringListJson("home-aliases/$alias.json")
        val authorities = boundAuthorities(owner)
        val current = authorities.map { "$sourceId\u0000owner:$it" } + authorities.flatMap(::legacyIdentities)
        val currentPaths = current.map { path(it) }.distinct()
        val (old, pkg) = transferredAuthority(owner) ?: return currentPaths
        val oldNamespaces = listOf("$sourceId\u0000owner:$old") +
            legacyIdentities(old).filter {
                it.startsWith("$sourceId\u0000$pkg\u0000") &&
                    files.read("home-owners/${SourceSearchStore.digest(it)}.json")?.decodeToString() == old
            }
        if (cursor == null) return (currentPaths + oldNamespaces.map { path(it) }).distinct()
        // Every cursor follows the namespace that supplied the head, never another snapshot.
        val head = (current + oldNamespaces).firstOrNull { files.readStream(path(it, null)) { true } == true }
        return if (head == null) currentPaths else listOf(path(head))
    }

    /** A book decoration belongs to the actor, not one Home filter/cursor alias. */
    suspend fun persistBookCoverUrl(book: SourceBookSummary, packageRevision: String, credentialRevision: String,
        authority: String? = null, commit: suspend (() -> Unit) -> Unit = { it() }) {
        if (book.coverUrl.isNullOrBlank()) return
        val owner = authority ?: homeCoverAuthorities(book.identity.sourceId, packageRevision, credentialRevision).first()
        val path = "book-covers/${key(book.identity, authority = owner)}.json"
        val bytes = SourceValueCodec.encodeSummary(book).toString().encodeToByteArray()
        if (files.read(path)?.contentEquals(bytes) == true) {
            // Even a no-op must pass the caller's lease before the in-memory cover is adopted.
            val coroutine = currentCoroutineContext()
            commit { coroutine.ensureActive() }
        } else files.writeSuspending(path, bytes, commit)
    }

    fun bookWithPersistedCover(book: SourceBookSummary, authority: String): SourceBookSummary =
        bookWithPersistedCover(book, authorityCandidates(authority).filterNotNull())

    private fun bookWithPersistedCover(book: SourceBookSummary, authorities: List<String>): SourceBookSummary {
        val saved = authorities.firstNotNullOfOrNull { owner ->
            runCatching {
                files.read("book-covers/${key(book.identity, authority = owner)}.json")?.let {
                    val value = Json.parseToJsonElement(it.decodeToString()).jsonObject
                    // A compatibility default is not verified media-purpose provenance.
                    if (value.nullableString("coverPurpose") == null) null else SourceValueCodec.decodeSummary(value)
                }?.takeIf { it.identity == book.identity && !it.coverUrl.isNullOrBlank() }
            }.getOrNull()
        } ?: return book
        return book.copy(coverUrl = saved.coverUrl, coverPurpose = saved.coverPurpose)
    }

    private fun homeCoverAuthorities(sourceId: String, packageRevision: String, credentialRevision: String): List<String> {
        val identity = "$sourceId\u0000$packageRevision\u0000$credentialRevision"
        val owner = files.read("home-owners/${SourceSearchStore.digest(identity)}.json")?.decodeToString()
        return if (owner == null) listOf(SourceSearchStore.digest(identity)) else authorityCandidates(owner).filterNotNull()
    }

    /**
     * Records a chapter only when its persisted normalized representation can immediately be read
     * back as the exact requested document. Callers must perform this potentially large decode off
     * the UI thread.
     */
    suspend fun writeAndVerifyDocument(
        identity: BookIdentity.Remote,
        chapterId: String,
        document: ReaderDocument,
        authority: String?,
        acquisition: ChapterAcquisition? = null,
        expected: ExpectedExplicitWriteEpoch = captureExplicitWriteEpoch(identity, chapterId, authority),
        verifyMedia: suspend () -> Boolean = { true },
        commit: suspend (() -> Unit) -> Unit,
    ): Boolean {
        require(document.identity.book == identity && document.identity.contentId == chapterId)
        require(acquisition == null || acquisition.chapter.chapterId == chapterId)
        val path = documentPath(identity, chapterId, authority)
        require(path == expected.storageKey)
        return withStorageKeyWriteLock(path) {
            if (!isCurrent(expected)) return@withStorageKeyWriteLock false
            val bytes = SourceValueCodec.encodeDocument(document)
            if (SourceValueCodec.decodeDocument(bytes) != document) return@withStorageKeyWriteLock false
            // The store verifies media and compares the exact durable bytes before publication.
            val target = currentCoroutineContext()[OfflineMediaTarget]
            val accepted = files.replaceVerified(mapOf(path to bytes), verifyMedia, target?.claims.orEmpty()) { publish ->
                commit { publish(); explicitWriteEpoch(path).incrementAndGet(); target?.accept() }
            }
            if (accepted) recordAcquisition(acquisition, path, bytes)
            accepted
        }
    }

    /** Reads and validates the full normalized document; callers must use a background dispatcher. */
    fun hasReadableDocument(identity: BookIdentity.Remote, chapterId: String, authority: String? = null): Boolean =
        readDocument(identity, chapterId, authority)?.let { document ->
            document.identity.book == identity && document.identity.contentId == chapterId
        } == true

    /** Presence narrows the candidates; callers must read the body and required media to claim completion. */
    fun cachedDocumentIds(identity: BookIdentity.Remote, chapterIds: Collection<String>, authority: String? = null): Set<String> {
        if (chapterIds.isEmpty()) return emptySet()
        val stored = files.entries()
            .asSequence()
            .filter { entry -> entry.byteCount > 0L && entry.relativePath.startsWith("document/") }
            .mapTo(hashSetOf()) { entry -> entry.relativePath }
        val owners = authorityCandidates(authority)
        return chapterIds.filterTo(linkedSetOf()) { chapterId -> owners.any { documentPath(identity, chapterId, it) in stored } }
    }

    /** Presence only narrows offline verification; corrupt or evicted pages are never a cache claim. */
    fun forumPageCandidates(lease: org.tsuyomi.shared.sourcecontract.ForumSourceLease, physicalPages: Set<Int>): Set<Int> {
        if (physicalPages.isEmpty()) return emptySet()
        val stored = files.entries().asSequence()
            .filter { it.byteCount > 0L && it.relativePath.startsWith("forum/") && it.relativePath.endsWith(".json") }
            .mapTo(hashSetOf()) { it.relativePath }
        val legacy = ForumCacheCodec.compatibleV2(lease)
        return physicalPages.filterTo(linkedSetOf()) { page ->
            "forum/${ForumCacheCodec.key(lease, "page:$page")}.json" in stored ||
                legacy != null && "forum/${ForumCacheCodec.key(legacy, "page:$page")}.json" in stored
        }
    }

    private fun detailPath(identity: BookIdentity.Remote, authority: String?): String = "detail/${key(identity, authority = authority)}.json"

    private fun directoryPath(identity: BookIdentity.Remote, authority: String?): String = "directory/${key(identity, authority = authority)}.json"

    private fun documentPath(identity: BookIdentity.Remote, contentId: String, authority: String?): String =
        "document/${key(identity, contentId, authority)}.json"

    private fun acquisitionPath(bodyPath: String): String = bodyPath.substringAfterLast('/').removeSuffix(".json") + ".sha256"

    private fun key(identity: BookIdentity.Remote, suffix: String = "", authority: String? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(("${identity.sourceId}\u0000${identity.remoteBookId}\u0000$suffix" + (authority?.let { "\u0000$it" } ?: "")).toByteArray(Charsets.UTF_8))
        return digest.toHexString()
    }
}

internal object SourceValueCodec {
    private const val SCHEMA = 1
    private val json = Json { ignoreUnknownKeys = false }

    fun encodeDetail(
        value: SourceBookDetail,
        packageRevision: String? = null,
        fetchedAtEpochMillis: Long = System.currentTimeMillis(),
    ): ByteArray = encode(
        buildJsonObject {
            put("schema", JsonPrimitive(SCHEMA))
            put("kind", JsonPrimitive("detail"))
            putNullableString("packageRevision", packageRevision)
            put("fetchedAtEpochMillis", JsonPrimitive(fetchedAtEpochMillis))
            put("summary", encodeSummary(value.summary))
            putNullableString("description", value.description)
            put("tags", buildJsonArray { value.tags.forEach { add(JsonPrimitive(it)) } })
            putNullableString("status", value.status)
            putNullableString("lastUpdatedDate", value.lastUpdatedDate)
            put("directoryAvailable", JsonPrimitive(value.directoryAvailable))
        },
    )

    fun parseDetail(bytes: ByteArray): JsonObject = decode(bytes, "detail")

    fun matchesDetailRevision(
        value: JsonObject,
        expectedPackageRevision: String?,
        requirePackageRevision: Boolean,
    ): Boolean {
        val storedRevision = value.nullableString("packageRevision")
        return expectedPackageRevision == null ||
            if (storedRevision == null) !requirePackageRevision else storedRevision == expectedPackageRevision
    }

    fun decodeTimedDetail(value: JsonObject): TimedSourceCacheEntry<SourceBookDetail> = TimedSourceCacheEntry(
        value = SourceBookDetail(
            summary = decodeSummary(value.requiredObject("summary")),
            description = value.nullableString("description"),
            tags = value.requiredArray("tags").map { it.jsonPrimitive.content },
            status = value.nullableString("status"),
            lastUpdatedDate = value.nullableString("lastUpdatedDate"),
            directoryAvailable = value["directoryAvailable"]?.jsonPrimitive?.content?.toBooleanStrict() ?: true,
        ),
        fetchedAtEpochMillis = value.nullablePositiveLong("fetchedAtEpochMillis"),
    )

    fun decodeTimedDetail(bytes: ByteArray): TimedSourceCacheEntry<SourceBookDetail> =
        decodeTimedDetail(parseDetail(bytes))

    fun decodeDetail(value: JsonObject): SourceBookDetail = decodeTimedDetail(value).value

    fun encodeDirectory(
        value: SourceDirectory,
        fetchedAtEpochMillis: Long = System.currentTimeMillis(),
    ): ByteArray = encode(
        buildJsonObject {
            put("schema", JsonPrimitive(SCHEMA))
            put("kind", JsonPrimitive("directory"))
            put("fetchedAtEpochMillis", JsonPrimitive(fetchedAtEpochMillis))
            put("identity", encodeIdentity(value.bookIdentity))
            put("unit", JsonPrimitive(value.unit.name))
            put("complete", JsonPrimitive(value.complete))
            putUnavailableChapterRanges(value.unavailableChapterRanges)
            put("chapters", buildJsonArray {
                value.chapters.forEach { chapter ->
                    add(buildJsonObject {
                        put("chapterId", JsonPrimitive(chapter.chapterId))
                        put("title", JsonPrimitive(chapter.title))
                        put("url", JsonPrimitive(chapter.url))
                        putNullableString("volumeTitle", chapter.volumeTitle)
                    })
                }
            })
        },
    )

    fun decodeTimedDirectory(bytes: ByteArray): TimedSourceCacheEntry<SourceDirectory> {
        val value = decode(bytes, "directory")
        return TimedSourceCacheEntry(
            value = SourceDirectory(
                bookIdentity = decodeIdentity(value.requiredObject("identity")),
                // Old directories erased forum provenance. Retire only that cached projection;
                // metadata, documents and durable reading progress remain independently available.
                unit = SourceDirectoryUnit.valueOf(value.requiredString("unit")),
                chapters = value.requiredArray("chapters").map { decodeChapter(it.jsonObject) },
                complete = value["complete"]?.let { field ->
                    when ((field as? JsonPrimitive)?.takeUnless { it.isString }?.content) {
                        "true" -> true
                        "false" -> false
                        else -> error("Expected JSON boolean for directory completeness")
                    }
                } ?: true,
                unavailableChapterRanges = value.decodeUnavailableChapterRanges(),
            ),
            fetchedAtEpochMillis = value.nullablePositiveLong("fetchedAtEpochMillis"),
        )
    }

    fun decodeDirectory(bytes: ByteArray): SourceDirectory = decodeTimedDirectory(bytes).value

    /** A saved Reader target is one exact member, not a directory with count semantics. */
    fun decodeReaderChapter(bytes: ByteArray, identity: BookIdentity.Remote): SourceChapter {
        val value = decode(bytes, "directory")
        require(decodeIdentity(value.requiredObject("identity")) == identity) { "Reader target book mismatch" }
        val chapters = value.requiredArray("chapters")
        require(chapters.size == 1) { "Reader target must contain exactly one member" }
        return decodeChapter(chapters.single().jsonObject)
    }

    private fun decodeChapter(value: JsonObject): SourceChapter = SourceChapter(
        chapterId = value.requiredString("chapterId"),
        title = value.requiredString("title"),
        url = value.requiredString("url"),
        volumeTitle = value.nullableString("volumeTitle"),
    )

    fun encodeDocument(value: ReaderDocument): ByteArray = encode(ReaderDocumentJsonCodec.encodeHost(value))

    fun decodeDocument(bytes: ByteArray): ReaderDocument =
        ReaderDocumentJsonCodec.decodeHost(bytes.toString(Charsets.UTF_8))

    fun encodeHome(value: SourceHomePage, missingMediaPurpose: Boolean = false): ByteArray = encode(
        buildJsonObject {
            put("schema", JsonPrimitive(SCHEMA))
            put("kind", JsonPrimitive("home"))
            put("missingMediaPurpose", JsonPrimitive(missingMediaPurpose))
            put("title", JsonPrimitive(value.title))
            put("homeSchemaVersion", JsonPrimitive(value.schemaVersion))
            put("filters", buildJsonArray {
                value.filters.forEach { filter ->
                    add(buildJsonObject {
                        put("id", JsonPrimitive(filter.id))
                        put("label", JsonPrimitive(filter.label))
                        put("options", buildJsonArray {
                            filter.options.forEach { option ->
                                add(buildJsonObject {
                                    put("value", JsonPrimitive(option.value))
                                    put("label", JsonPrimitive(option.label))
                                })
                            }
                        })
                    })
                }
            })
            put("selectedFilters", encodeStringMap(value.selectedFilters))
            put("sections", buildJsonArray {
                value.sections.forEach { section ->
                    add(buildJsonObject {
                        put("id", JsonPrimitive(section.id))
                        put("title", JsonPrimitive(section.title))
                        put("items", buildJsonArray { section.items.forEach { add(encodeSummary(it)) } })
                    })
                }
            })
            put("features", buildJsonArray {
                value.features.forEach { feature ->
                    add(buildJsonObject {
                        put("id", JsonPrimitive(feature.id))
                        put("title", JsonPrimitive(feature.title))
                        putNullableString("supportingText", feature.supportingText)
                        put("selectedFilters", encodeStringMap(feature.selectedFilters))
                    })
                }
            })
            putNullableString("nextCursor", value.nextCursor)
            put("complete", JsonPrimitive(value.complete))
        },
    )

    fun decodeHome(bytes: ByteArray, onMissingMediaPurpose: (Boolean) -> Unit = {}): SourceHomePage {
        val value = decode(bytes, "home")
        // Inspect serialized summaries before decodeSummary supplies its legacy purpose default.
        onMissingMediaPurpose(value["missingMediaPurpose"]?.jsonPrimitive?.booleanOrNull == true ||
            value.requiredArray("sections").any { section ->
                section.jsonObject.requiredArray("items").any { item ->
                    !item.jsonObject.nullableString("coverUrl").isNullOrBlank() &&
                        item.jsonObject.nullableString("coverPurpose") == null
                }
            })
        return SourceHomePage(
            title = value.requiredString("title"),
            schemaVersion = value.requiredInt("homeSchemaVersion"),
            filters = value.requiredArray("filters").map { element ->
                val filter = element.jsonObject
                SourceHomeFilter(
                    id = filter.requiredString("id"),
                    label = filter.requiredString("label"),
                    options = filter.requiredArray("options").map { optionElement ->
                        val option = optionElement.jsonObject
                        SourceHomeFilterOption(
                            value = option.requiredString("value"),
                            label = option.requiredString("label"),
                        )
                    },
                )
            },
            selectedFilters = decodeStringMap(value.requiredObject("selectedFilters")),
            sections = value.requiredArray("sections").map { element ->
                val section = element.jsonObject
                SourceHomeSection(
                    id = section.requiredString("id"),
                    title = section.requiredString("title"),
                    items = section.requiredArray("items").map { decodeSummary(it.jsonObject) },
                )
            },
            features = value.requiredArray("features").map { element ->
                val feature = element.jsonObject
                SourceHomeFeature(
                    id = feature.requiredString("id"),
                    title = feature.requiredString("title"),
                    supportingText = feature.nullableString("supportingText"),
                    selectedFilters = decodeStringMap(feature.requiredObject("selectedFilters")),
                )
            },
            nextCursor = value.nullableString("nextCursor"),
            complete = value.requiredBoolean("complete"),
        )
    }

    private fun encodeStringMap(value: Map<String, String>): JsonObject = JsonObject(
        value.toSortedMap().mapValues { (_, entry) -> JsonPrimitive(entry) },
    )

    private fun decodeStringMap(value: JsonObject): Map<String, String> =
        value.mapValues { (_, entry) -> entry.jsonPrimitive.content }

    internal fun encodeSummary(value: SourceBookSummary): JsonObject = buildJsonObject {
        put("identity", encodeIdentity(value.identity))
        put("title", JsonPrimitive(value.title))
        putNullableString("author", value.author)
        putNullableString("coverUrl", value.coverUrl)
        put("coverPurpose", JsonPrimitive(value.coverPurpose.name))
        put("canonicalUrl", JsonPrimitive(value.canonicalUrl))
        putNullableString("remoteTargetId", value.remoteTargetId)
        value.authorReference?.let { reference ->
            put("authorReference", buildJsonObject {
                put("sourceId", JsonPrimitive(reference.sourceId))
                putNullableString("id", reference.id)
                put("name", JsonPrimitive(reference.name))
            })
        }
    }

    internal fun decodeSummary(value: JsonObject): SourceBookSummary = SourceBookSummary(
        identity = decodeIdentity(value.requiredObject("identity")),
        title = value.requiredString("title"),
        author = value.nullableString("author"),
        coverUrl = value.nullableString("coverUrl"),
        coverPurpose = value.nullableString("coverPurpose")?.let(org.tsuyomi.shared.sourcecontract.MediaPurpose::valueOf)
            ?: org.tsuyomi.shared.sourcecontract.MediaPurpose.SOURCE_AUTHENTICATED,
        canonicalUrl = value.requiredString("canonicalUrl"),
        remoteTargetId = value.nullableString("remoteTargetId"),
        authorReference = value["authorReference"]?.jsonObject?.let { reference ->
            SourceAuthorReference(reference.requiredString("sourceId"), reference.nullableString("id"), reference.requiredString("name"))
        },
    )

    private fun encodeIdentity(value: BookIdentity.Remote): JsonObject = buildJsonObject {
        put("sourceId", JsonPrimitive(value.sourceId))
        put("remoteBookId", JsonPrimitive(value.remoteBookId))
    }

    private fun decodeIdentity(value: JsonObject): BookIdentity.Remote = BookIdentity.Remote(
        sourceId = value.requiredString("sourceId"),
        remoteBookId = value.requiredString("remoteBookId"),
    )



    private fun encode(value: JsonObject): ByteArray = json.encodeToString(JsonObject.serializer(), value)
        .toByteArray(Charsets.UTF_8)

    private fun decode(bytes: ByteArray, expectedKind: String): JsonObject {
        val value = json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        require(value.requiredInt("schema") == SCHEMA) { "Unsupported normalized source schema" }
        require(value.requiredString("kind") == expectedKind) { "Normalized source kind mismatch" }
        return value
    }
}

private fun JsonObject.requiredObject(name: String): JsonObject = getValue(name).jsonObject
private fun JsonObject.requiredArray(name: String): JsonArray = getValue(name).jsonArray
private fun JsonObject.requiredString(name: String): String = getValue(name).jsonPrimitive.content
private fun JsonObject.requiredInt(name: String): Int =
    getValue(name).jsonPrimitive.intOrNull ?: error("Expected integer: $name")
private fun JsonObject.requiredBoolean(name: String): Boolean =
    getValue(name).jsonPrimitive.content.toBooleanStrict()
private fun JsonObject.nullableString(name: String): String? =
    get(name)?.takeUnless { it is JsonNull }?.jsonPrimitive?.contentOrNull
private fun JsonObject.nullableInt(name: String): Int? =
    get(name)?.takeUnless { it is JsonNull }?.jsonPrimitive?.intOrNull
private fun JsonObject.nullablePositiveLong(name: String): Long? =
    (get(name) as? JsonPrimitive)
        ?.takeUnless { it is JsonNull || it.isString }
        ?.longOrNull
        ?.takeIf { it > 0L }
private fun kotlinx.serialization.json.JsonObjectBuilder.putNullableString(name: String, value: String?) {
    put(name, value?.let(::JsonPrimitive) ?: JsonNull)
}
