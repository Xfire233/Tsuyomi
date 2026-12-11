/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import java.security.MessageDigest
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
    private val files = QuotaFileStore(
        roots = StorageRoots.from(context),
        root = StorageRoot.NO_BACKUP,
        namespace = "normalized-source-content",
        quota = StorageQuota(maxBytes = 256L * 1024L * 1024L, maxEntries = 20_000),
    )
    // The evidence is disposable and cannot consume any of the saved-body quota.
    private val chapterAcquisitions by lazy {
        try {
            QuotaFileStore(StorageRoots.from(context), StorageRoot.CACHE, "chapter-acquisition", StorageQuota(16 * 1024L, 512))
        } catch (_: IllegalArgumentException) {
            null // An unavailable cache namespace does not make a saved chapter unreadable.
        } catch (_: java.io.IOException) {
            null
        }
    }

    /** Only the current installed owner or an explicitly approved signer transfer may add aliases. */
    fun bindAuthority(owner: String, previous: String) {
        require(owner.matches(Regex("[a-f0-9]{64}")) && previous.matches(Regex("[a-f0-9]{64}")))
        if (owner == previous) return
        val aliases = (ordinaryAuthorities(owner) + ordinaryAuthorities(previous)).distinct().filterNot { it == owner }
        files.write("owners/$owner.json", JsonArray(aliases.map(::JsonPrimitive)).toString().encodeToByteArray())
    }

    private fun ordinaryAuthorities(owner: String): List<String> {
        val aliases = files.read("owners/$owner.json")?.let {
            Json.parseToJsonElement(it.decodeToString()).jsonArray.map { item -> item.jsonPrimitive.content }
        }.orEmpty()
        return listOf(owner) + aliases
    }

    // Signer-transfer grants direct access to the approved owner's bytes, never that owner's aliases.
    private fun transferredAuthority(owner: String): Pair<String, String>? = files.read("signer-owners/$owner.json")?.let {
        val binding = Json.parseToJsonElement(it.decodeToString()).jsonObject
        binding.getValue("owner").jsonPrimitive.content to binding.getValue("package").jsonPrimitive.content
    }

    private fun authorityCandidates(owner: String?): List<String?> = if (owner == null) listOf(null) else
        (ordinaryAuthorities(owner) + listOfNotNull(transferredAuthority(owner)?.first)).distinct()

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
        val aliases = files.read(path)?.let { Json.parseToJsonElement(it.decodeToString()).jsonArray.map { v -> v.jsonPrimitive.content } }.orEmpty()
        if (identity !in aliases) files.write(path, JsonArray((aliases + identity).map(::JsonPrimitive)).toString().encodeToByteArray())
        if (files.read("home-owners/$id.json")?.decodeToString() != owner)
            files.write("home-owners/$id.json", owner.encodeToByteArray())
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
        for (candidate in authorityCandidates(authority)) files.read(path(candidate))?.let { return it }
        return null
    }
    internal fun readForumRecord(key: String): ByteArray? = files.read("forum/$key.json")
    internal suspend fun writeForumRecord(key: String, bytes: ByteArray, commit: suspend (() -> Unit) -> Unit) {
        require(bytes.size <= 16 * 1024 * 1024)
        try { files.writeSuspending("forum/$key.json", bytes, commit) }
        catch (error: org.tsuyomi.core.files.StorageException) { throw java.io.IOException("forum-private-storage", error) }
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
    fun readDetailForRestore(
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
        files.writeSuspending(
            directoryPath(directory.bookIdentity, authority),
            SourceValueCodec.encodeDirectory(directory, fetchedAtEpochMillis),
            commit,
        )
    }

    fun readTimedDirectory(
        identity: BookIdentity.Remote,
        authority: String? = null,
    ): TimedSourceCacheEntry<SourceDirectory>? = runCatching {
        readOwned({ directoryPath(identity, it) }, authority)?.let(SourceValueCodec::decodeTimedDirectory)
    }.getOrNull()

    fun readDirectory(identity: BookIdentity.Remote, authority: String? = null): SourceDirectory? =
        readTimedDirectory(identity, authority)?.value

    data class ChapterAcquisition(val packageRevision: String, val chapter: SourceChapter) {
        fun digestFor(path: String): MessageDigest = MessageDigest.getInstance("SHA-256").apply {
            val (_, title, url, volume) = chapter
            update("$path\u0000$packageRevision\u0000${title.length}:$title${url.length}:$url${volume.orEmpty().length}:${volume.orEmpty()}".encodeToByteArray())
        }
    }

    suspend fun writeDocument(identity: BookIdentity.Remote, document: ReaderDocument, authority: String? = null,
        commit: suspend (() -> Unit) -> Unit = { it() }) = writeDocument(identity, document, authority, null, commit)

    suspend fun writeDocument(identity: BookIdentity.Remote, document: ReaderDocument, authority: String?,
        acquisition: ChapterAcquisition?, commit: suspend (() -> Unit) -> Unit = { it() }) {
        require(document.identity.book == identity) { "Document identity does not match storage identity" }
        val chapterId = document.identity.contentId
        require(acquisition == null || acquisition.chapter.chapterId == chapterId) { "Acquisition does not match chapter" }
        val bytes = SourceValueCodec.encodeDocument(document)
        val path = documentPath(identity, chapterId, authority)
        files.writeSuspending(path, bytes, commit)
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
        fun legacyIdentities(alias: String) = files.read("home-aliases/$alias.json")?.let {
            Json.parseToJsonElement(it.decodeToString()).jsonArray.map { v -> v.jsonPrimitive.content }
        }.orEmpty()
        val current = ordinaryAuthorities(owner).map { "$sourceId\u0000owner:$it" } + ordinaryAuthorities(owner).flatMap(::legacyIdentities)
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
        files.writeSuspending("book-covers/${key(book.identity, authority = owner)}.json",
            SourceValueCodec.encodeSummary(book).toString().encodeToByteArray(), commit)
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
        commit: suspend (() -> Unit) -> Unit,
    ): Boolean {
        require(document.identity.contentId == chapterId) { "Document content ID does not match chapter" }
        writeDocument(identity, document, authority, acquisition, commit)
        return runCatching {
            files.read(documentPath(identity, chapterId, authority))?.let(SourceValueCodec::decodeDocument) == document
        }.getOrDefault(false)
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
        return physicalPages.filterTo(linkedSetOf()) { page -> "forum/${ForumCacheCodec.key(lease, "page:$page")}.json" in stored }
    }

    private fun detailPath(identity: BookIdentity.Remote, authority: String?): String = "detail/${key(identity, authority = authority)}.json"

    private fun directoryPath(identity: BookIdentity.Remote, authority: String?): String = "directory/${key(identity, authority = authority)}.json"

    private fun documentPath(identity: BookIdentity.Remote, contentId: String, authority: String?): String =
        "document/${key(identity, contentId, authority)}.json"

    private fun acquisitionPath(bodyPath: String): String = bodyPath.substringAfterLast('/').removeSuffix(".json") + ".sha256"

    private fun key(identity: BookIdentity.Remote, suffix: String = "", authority: String? = null): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(("${identity.sourceId}\u0000${identity.remoteBookId}\u0000$suffix" + (authority?.let { "\u0000$it" } ?: "")).toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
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
