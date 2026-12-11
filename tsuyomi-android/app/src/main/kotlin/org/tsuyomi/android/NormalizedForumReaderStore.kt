/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import java.time.Instant
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import org.tsuyomi.core.media.api.CoverRequest
import org.tsuyomi.core.media.api.CoverRepository
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.media.api.MediaKind
import org.tsuyomi.core.media.api.OfflineMediaReadbacks
import kotlinx.serialization.json.*
import org.tsuyomi.reader.engine.*
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.source.extensionmanager.ReaderDocumentJsonCodec

/** The existing normalized-source quota owns these private records, not a second raw response cache. */
internal class NormalizedForumReaderStore(
    private val records: NormalizedSourceStore,
    private val source: InstalledForumReaderSource,
    private val media: SourceCoverCacheState?,
    private val referrerUrl: String,
    private val completedMedia: OfflineMediaReadbacks? = null,
) : ForumReaderStore {
    private fun key(lease: ForumSourceLease, suffix: String) = ForumCacheCodec.key(lease, suffix)
    private val initialKey = ForumCacheCodec.initialKey(source.book, source.fingerprint)
    override suspend fun readInitialLease(): ForumSourceLease? = withContext(Dispatchers.IO) {
        if (!source.isCurrent()) throw CancellationException("Forum offline owner retired")
        runCatching {
            records.readForumRecord(initialKey)?.let {
                require(it.size <= 8192)
                ForumCacheCodec.decodeLease(Json.parseToJsonElement(it.decodeToString()).jsonObject)
                    .let(source::rebindCachedLease)
            }
        }.getOrNull()
    }
    private suspend fun <T> read(lease: ForumSourceLease, suffix: String, decode: (JsonObject) -> T): T? = withContext(Dispatchers.IO) {
        if (!source.isCurrent(lease)) throw CancellationException("Forum cache read retired")
        runCatching {
            val bytes = records.readForumRecord(key(lease, suffix)) ?: if (lease.verifierVersion == 3 && !suffix.startsWith("span:")) {
                records.readForumRecord(key(lease.copy(verifierVersion = 2), suffix))
            } else null
            bytes?.let {
                require(it.size <= 16 * 1024 * 1024)
                val stored = Json.parseToJsonElement(it.decodeToString()).jsonObject
                require(stored.int("schema") == 1 && source.rebindCachedLease(ForumCacheCodec.decodeLease(stored.obj("lease"))) == lease)
                // Rebind durable semantic compatibility only; live package/credential fences stay current.
                decode(if (stored.text("kind") == "catalogue") stored
                    else JsonObject(stored + ("lease" to ForumCacheCodec.lease(lease))))
            }
        }.getOrNull()
    }
    private suspend fun commit(fence: ForumCacheWriteFence, action: () -> Unit) = withContext(Dispatchers.Main.immediate) {
        fence.commit { source.commit(fence, action) }
    }

    private suspend fun commitMedia(fence: ForumCacheWriteFence, action: suspend () -> Unit) = withContext(Dispatchers.Main.immediate) {
        fence.commit(action)
    }

    private suspend fun write(lease: ForumSourceLease, suffix: String, fence: ForumCacheWriteFence, encode: () -> JsonObject) {
        require(fence.lease == lease)
        withContext(Dispatchers.IO) {
            val bytes = encode().toString().encodeToByteArray()
            records.writeForumRecord(key(lease, suffix), bytes) { move ->
                // Stage bytes first; preserve the captured logical operation through the tiny atomic move.
                commit(fence, move)
            }
        }
    }
    override suspend fun readPage(lease: ForumSourceLease, page: Int): ForumPageResult? =
        read(lease, "page:$page") { ForumCacheCodec.decodePage(it, lease) }
    override suspend fun readPostPage(lease: ForumSourceLease, pid: String): Int? = read(lease, "post-index") { index ->
        index.obj("pages").entries.singleOrNull { (_, pids) -> pids.jsonArray.any { it.jsonPrimitive.content == pid } }?.key?.toInt()
    }
    override suspend fun writePage(lease: ForumSourceLease, page: ForumPageResult, fence: ForumCacheWriteFence) {
        withContext(Dispatchers.IO) {
            write(lease, "page:${page.physicalPage}", fence) { ForumCacheCodec.page(lease, page) }
            val previous = read(lease, "post-index") { it.obj("pages") }.orEmpty()
            if (!fence.isCurrent()) throw CancellationException("Forum PID index retired")
            write(lease, "post-index", fence) {
                buildJsonObject {
                    put("schema", 1); put("kind", "post-index"); put("lease", ForumCacheCodec.lease(lease))
                    put("pages", JsonObject(previous + (page.physicalPage.toString() to JsonArray(page.document.blocks.map { JsonPrimitive((it as ReaderBlock.Post).postId) }))))
                }
            }
            if (page.physicalPage == 1) {
                records.writeForumRecord(initialKey, ForumCacheCodec.lease(lease).toString().encodeToByteArray()) { move ->
                    commit(fence, move)
                }
            }
        }
    }
    override suspend fun readCatalogue(lease: ForumSourceLease): VerifiedForumCatalogue? =
        read(lease, "catalogue") { ForumCacheCodec.decodeCatalogue(it, lease) }
    override suspend fun writeCatalogue(lease: ForumSourceLease, catalogue: VerifiedForumCatalogue, fence: ForumCacheWriteFence) {
        require(catalogue.lease == lease)
        write(lease, "catalogue", fence) { ForumCacheCodec.catalogue(catalogue) }
    }
    override suspend fun readSpan(lease: ForumSourceLease, catalogueFingerprint: String, entryId: String): VerifiedForumSpan? =
        read(lease, "span:$catalogueFingerprint:$entryId") {
            ForumCacheCodec.decodeSpan(it, lease).also { span ->
                require(span.catalogueFingerprint == catalogueFingerprint && span.entryId == entryId)
            }
        }
    override suspend fun writeSpan(lease: ForumSourceLease, span: VerifiedForumSpan, fence: ForumCacheWriteFence) {
        require(span.lease == lease)
        write(lease, "span:${span.catalogueFingerprint}:${span.entryId}", fence) { ForumCacheCodec.span(span) }
    }
    override suspend fun readBoundary(lease: ForumSourceLease): ForumStoryBoundary? = read(lease, "story-boundary") {
        ForumCacheCodec.decodeBoundary(it, lease)
    }
    override suspend fun writeBoundary(lease: ForumSourceLease, boundary: ForumStoryBoundary, fence: ForumCacheWriteFence) {
        require(boundary.lease == lease)
        write(lease, "story-boundary", fence) { ForumCacheCodec.boundary(boundary) }
    }
    override suspend fun cacheResources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence): ForumResourceReadback {
        require(fence.lease == lease)
        val readbacks = resourceOperation(remainingMillis) {
            if (images.isEmpty()) emptyList() else {
                val (repository, requests) = resourceRequests(lease, images, fence)
                requests.map { request ->
                    repository.cacheForOffline(request) { action -> commitMedia(fence, action) }
                }
            }
        }
        return ForumResourceReadback { remaining ->
            resourceOperation(remaining) {
                // A later write in the same batch can evict the exact entry we validated.
                for (readback in readbacks) {
                    if (!readback.verify(completedMedia) { admitResourceReadback(lease, fence) })
                        throw java.io.IOException("forum-download-resource-changed")
                }
            }
        }
    }

    override suspend fun verifyResources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence) {
        require(fence.lease == lease)
        resourceOperation(remainingMillis) {
            if (images.isEmpty()) return@resourceOperation
            val (repository, requests) = resourceRequests(lease, images, fence)
            for (request in requests) {
                if (!repository.verifyOffline(request, completedMedia) { admitResourceReadback(lease, fence) })
                    throw java.io.IOException("forum-download-resource-evicted")
            }
        }
    }

    private fun admitResourceReadback(lease: ForumSourceLease, fence: ForumCacheWriteFence) {
        runBlocking(Dispatchers.Main.immediate) {
            if (!source.isCurrent(lease) || !fence.isCurrent()) throw CancellationException("Forum download retired")
        }
    }

    private fun resourceRequests(
        lease: ForumSourceLease,
        images: List<ReaderBlock.Image>,
        fence: ForumCacheWriteFence,
    ): Pair<CoverRepository, List<CoverRequest>> {
        val media = media ?: throw java.io.IOException("forum-resource-cache-unavailable")
        val repository = media.repository ?: throw java.io.IOException("forum-resource-cache-unavailable")
        if (media.sourceId != lease.book.sourceId || media.packageRevision != lease.packageRevision ||
            media.credentialRevision != source.credentialPartition)
            throw CancellationException("Forum resource cache partition retired")
        val requests = images.distinctBy { it.resource }.map { image ->
            val resource = image.resource as? ReaderResourceRef.RemoteHttps
                ?: throw ForumEvidenceException(ForumEvidenceFailureKind.STRUCTURAL)
            if (!source.isMediaGranted(resource.url, resource.purpose)) throw ForumEvidenceException(ForumEvidenceFailureKind.STRUCTURAL)
            CoverRequest(lease.book.sourceId, requireNotNull(media.packageRevision),
                media.credentialRevision ?: throw CancellationException("Forum media credentials retired"),
                resource.url, referrerUrl, 1080, 2400, FallbackSpec(image.altText ?: lease.book.remoteBookId, null),
                mediaKind = MediaKind.READER_ILLUSTRATION,
                purpose = resource.purpose,
                sourceReference = org.tsuyomi.core.media.api.SourceMediaReference.Forum(lease.book.sourceId, lease.book.remoteBookId, image, referrerUrl,
                    networkAdmission = fence.networkAdmission) {
                    if (!source.isCurrent(lease) || !fence.isCurrent()) throw CancellationException("Forum download retired")
                    if (image !in images) throw ForumEvidenceException(ForumEvidenceFailureKind.STRUCTURAL)
                })
        }
        return repository to requests
    }

    private suspend fun <T> resourceOperation(remainingMillis: Long, action: suspend () -> T): T {
        if (remainingMillis <= 0) throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED)
        return try {
            withTimeout(remainingMillis) { action() }
        } catch (_: TimeoutCancellationException) {
            throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: ForumEvidenceException) {
            throw failure
        } catch (failure: Exception) {
            throw java.io.IOException("forum-resource-cache-failed", failure)
        }
    }
}

/** Closed host-cache encoding; SDK response envelope/request IDs and all transport state are discarded. */
internal object ForumCacheCodec {
    fun key(lease: ForumSourceLease, suffix: String) = SourceSearchStore.digest(
        "forum-v2\u0000${lease.book.storageKey}\u0000${lease.sourceFingerprint}\u0000${lease.navigationRevision}\u0000${lease.ownerId}\u0000${lease.verifierVersion}\u0000$suffix")
    fun initialKey(book: BookIdentity.Remote, fingerprint: String) = SourceSearchStore.digest("forum-initial\u0000${book.storageKey}\u0000$fingerprint")
    fun lease(value: ForumSourceLease): JsonObject = buildJsonObject {
        put("source", value.book.sourceId); put("book", value.book.remoteBookId); put("thread", value.threadId)
        put("package", value.packageRevision); put("grant", value.grantRevision); put("credential", value.credentialRevision)
        put("fingerprint", value.sourceFingerprint); put("navigation", value.navigationRevision); put("owner", value.ownerId)
        put("verifier", value.verifierVersion)
    }
    fun decodeLease(v: JsonObject) = ForumSourceLease(BookIdentity.Remote(v.text("source"), v.text("book")),
        v.text("thread"), v.text("package"), v.text("grant"), v.text("credential"), v.text("fingerprint"),
        v.text("navigation"), v.text("owner"), v.int("verifier"))
    private fun record(lease: ForumSourceLease, kind: String, content: JsonObjectBuilder.() -> Unit) = buildJsonObject {
        put("schema", 1); put("kind", kind); put("lease", lease(lease)); content()
    }
    fun boundary(value: ForumStoryBoundary): JsonObject = record(value.lease, "story-boundary") {
        put("pid", value.endPid); put("page", value.physicalPage); put("boundaryKind", value.kind.name)
    }
    fun decodeBoundary(value: JsonObject, lease: ForumSourceLease): ForumStoryBoundary {
        require(value.text("kind") == "story-boundary" && decodeLease(value.obj("lease")) == lease)
        return ForumStoryBoundary(lease, value.text("pid"), value.int("page"), ForumStoryBoundaryKind.valueOf(value.text("boundaryKind")))
    }

    private fun candidate(v: ForumCatalogueCandidate) = buildJsonObject {
        put("id", v.entryId); put("label", v.label); put("pid", v.startPid); put("provenance", v.provenancePostId); put("order", v.displayOrder)
        put("nextStartPid", v.nextStartPid?.let(::JsonPrimitive) ?: JsonNull)
    }
    private fun decodeCandidate(v: JsonObject) = ForumCatalogueCandidate(v.text("id"), v.text("label"), v.text("pid"), v.text("provenance"), v.int("order"),
        v["nextStartPid"]?.takeUnless { it is JsonNull }?.let { require(it is JsonPrimitive && it.isString); it.content })
    private fun dependencies(values: List<ForumPageDependency>) = JsonArray(values.map { v -> buildJsonObject {
        put("page", v.physicalPage); put("content", v.contentId); put("revision", v.revision); put("digest", v.digest)
    } })
    private fun decodeDependencies(v: JsonObject) = v.array("dependencies").map { it.jsonObject.let { d ->
        ForumPageDependency(d.int("page"), d.text("content"), d.text("revision"), d.text("digest"))
    } }
    private fun document(v: JsonObject, key: String = "document") = ReaderDocumentJsonCodec.decodeHost(v.obj(key).toString())
    fun page(lease: ForumSourceLease, v: ForumPageResult): JsonObject {
        require(v.book == lease.book && v.threadId == lease.threadId && v.ownerId == lease.ownerId)
        require(v.candidates.size <= 256 || lease.verifierVersion >= 2)
        return record(lease, "page") {
            put("page", v.physicalPage); put("complete", v.pageComplete); put("next", v.nextPhysicalPage?.let(::JsonPrimitive) ?: JsonNull)
            put("end", v.threadEnd); put("bytes", v.normalizedBytes); put("document", ReaderDocumentJsonCodec.encodeHost(v.document))
            put("navigation", buildJsonObject {
                put("revision", v.navigation.revision)
                put("entries", JsonArray(v.navigation.catalogueEntries.map { e -> buildJsonObject {
                    put("id", e.entryId); put("label", e.label); put("content", e.contentId); put("page", e.physicalPage)
                    put("order", e.order); put("role", e.selectionRole.name); put("post", e.postId?.let(::JsonPrimitive) ?: JsonNull)
                } }))
            })
            put("presentation", JsonArray(v.postPresentation.map { p -> buildJsonObject {
                put("post", p.postId); put("avatar", p.avatarUrl?.let(::JsonPrimitive) ?: JsonNull)
                put("avatarPurpose", p.avatarPurpose.name)
                put("signature", p.signature?.let { blocks -> ReaderDocumentJsonCodec.encodeHost(v.document.copy(blocks = blocks, anchors = emptyMap())) } ?: JsonNull)
            } }))
            put("candidates", JsonArray(v.candidates.map(::candidate))); put("candidatesComplete", v.candidatesComplete)
            put("catalogueBoundariesAvailable", v.catalogueBoundariesAvailable)
            v.postOrder?.let { put("postOrder", JsonArray(it.map(::JsonPrimitive))) }
            put("catalogueSource", v.catalogueSource?.let { selected -> buildJsonObject {
                put("kind", selected.kind.wireValue); put("postId", selected.postId); put("authorId", selected.authorId)
                put("listedIndex", selected.listedIndex); put("floor", selected.floor?.let(::JsonPrimitive) ?: JsonNull)
            } } ?: JsonNull)
            put("cover", when (val cover = v.coverEvidence) {
                is ForumCoverEvidence.Present -> buildJsonObject { put("kind", "present"); put("url", cover.url); put("post", cover.postId); put("purpose", cover.purpose.name) }
                ForumCoverEvidence.Absent -> buildJsonObject { put("kind", "absent") }
                ForumCoverEvidence.Unresolved -> buildJsonObject { put("kind", "unresolved") }
            })
        }
    }
    fun decodePage(v: JsonObject, lease: ForumSourceLease): ForumPageResult {
        require(v.text("kind") == "page")
        require(v.array("candidates").size <= 256 || lease.verifierVersion >= 2)
        val nav = v.obj("navigation")
        val boundariesAvailable = v["catalogueBoundariesAvailable"]?.jsonPrimitive?.boolean ?: false
        val candidates = v.array("candidates").map { value ->
            val candidate = value.jsonObject
            if (boundariesAvailable) require("nextStartPid" in candidate)
            decodeCandidate(candidate)
        }
        return ForumPageResult(lease.book, lease.threadId, v.int("page"), lease.ownerId, v.bool("complete"), v.nullInt("next"),
            v.bool("end"), document(v), ForumThreadNavigation(lease.book, lease.threadId, nav.text("revision"), nav.array("entries").map {
                it.jsonObject.let { e -> ForumNavigationEntry(e.text("id"), e.text("label"), e.text("content"), e.int("page"), e.int("order"),
                    ForumSelectionRole.valueOf(e.text("role")), e.nullText("post")) }
            }), v.array("presentation").map { it.jsonObject.let { p ->
                ForumPostPresentation(p.text("post"), p.nullText("avatar"), p["signature"]?.takeUnless { s -> s is JsonNull }?.let {
                    ReaderDocumentJsonCodec.decodeHost(it.toString()).blocks
                }, p["avatarPurpose"]?.jsonPrimitive?.content?.let(MediaPurpose::valueOf) ?: MediaPurpose.SOURCE_AUTHENTICATED)
            } }, candidates, v.bool("candidatesComplete"),
            v["catalogueSource"]?.takeUnless { it is JsonNull }?.jsonObject?.let { selected ->
                require(selected.keys == setOf("kind", "postId", "authorId", "listedIndex", "floor"))
                ForumCatalogueSource(ForumCatalogueSourceKind.entries.single { it.wireValue == selected.text("kind") },
                    selected.text("postId"), selected.text("authorId"), selected.int("listedIndex"), selected.nullInt("floor"))
            },
            v.obj("cover").let { c -> when (c.text("kind")) {
                "present" -> ForumCoverEvidence.Present(c.text("url"), c.text("post"),
                    c["purpose"]?.jsonPrimitive?.content?.let(MediaPurpose::valueOf) ?: MediaPurpose.SOURCE_AUTHENTICATED)
                "absent" -> ForumCoverEvidence.Absent
                "unresolved" -> ForumCoverEvidence.Unresolved
                else -> error("Unknown cached cover evidence")
            } }, v.int("bytes"), boundariesAvailable,
            v["postOrder"]?.jsonArray?.map { it.jsonPrimitive.content })
    }
    fun catalogue(v: VerifiedForumCatalogue) = record(v.lease, "catalogue") {
        require(v.entries.size <= if (v.lease.verifierVersion >= 2) 4096 else 256)
        put("catalogueFormat", 2)
        put("fingerprint", v.fingerprint); put("verifiedAt", v.verifiedAt.toString()); put("dependencies", dependencies(v.dependencies))
        put("entries", JsonArray(v.entries.map { e -> buildJsonObject {
            put("candidate", candidate(e.candidate)); put("page", e.physicalPage?.let(::JsonPrimitive) ?: JsonNull)
            put("content", e.contentId?.let(::JsonPrimitive) ?: JsonNull); put("index", e.postIndex?.let(::JsonPrimitive) ?: JsonNull)
        } }))
    }
    fun decodeCatalogue(v: JsonObject, lease: ForumSourceLease): VerifiedForumCatalogue {
        require(v.text("kind") == "catalogue")
        require(v.array("entries").size <= if (lease.verifierVersion >= 2) 4096 else 256)
        val format = v["catalogueFormat"]?.jsonPrimitive?.int ?: 1
        require(format in 1..2)
        var entries = v.array("entries").map { element ->
            val entry = element.jsonObject
            if (format == 2) require("nextStartPid" in entry.obj("candidate"))
            VerifiedForumEntry(decodeCandidate(entry.obj("candidate")), entry.nullInt("page"), entry.nullText("content"), entry.nullInt("index"))
        }
        val storedDependencies = decodeDependencies(v)
        val dependencies = if (format == 1) storedDependencies.filter { it.physicalPage == 1 } else storedDependencies
        require(dependencies.size == 1 && dependencies.single().physicalPage == 1)
        if (format == 1) {
            // Old catalogues were committed only after every exact start had been physically verified.
            require(entries.isNotEmpty() && entries.all { it.physicalPage != null && it.contentId != null && it.postIndex != null })
            val chronological = entries.sortedWith(compareBy<VerifiedForumEntry> { requireNotNull(it.physicalPage) }.thenBy { requireNotNull(it.postIndex) })
            require(chronological.zipWithNext().all { (a, b) -> a.physicalPage != b.physicalPage || a.postIndex != b.postIndex })
            val next = chronological.mapIndexed { index, entry -> entry.candidate.entryId to chronological.getOrNull(index + 1)?.candidate?.startPid }.toMap()
            entries = entries.map { it.copy(candidate = it.candidate.copy(nextStartPid = next[it.candidate.entryId])) }
        }
        val fingerprint = if (format == 1 || decodeLease(v.obj("lease")).verifierVersion != lease.verifierVersion)
            org.tsuyomi.reader.engine.forumCatalogueFingerprint(lease, entries, dependencies) else v.text("fingerprint")
        return VerifiedForumCatalogue(lease, fingerprint, Instant.parse(v.text("verifiedAt")), entries, dependencies)
    }
    fun span(v: VerifiedForumSpan) = record(v.lease, "span") {
        put("fingerprint", v.catalogueFingerprint); put("entry", v.entryId); put("start", v.startPid)
        put("end", v.endPidExclusive?.let(::JsonPrimitive) ?: JsonNull)
        put("pids", JsonArray(v.orderedOwnerPids.map(::JsonPrimitive))); put("dependencies", dependencies(v.dependencies))
        put("document", ReaderDocumentJsonCodec.encodeHost(v.document))
        put("presentation", JsonArray(v.postPresentation.map { p -> buildJsonObject {
            put("post", p.postId); put("avatar", p.avatarUrl?.let(::JsonPrimitive) ?: JsonNull)
            put("avatarPurpose", p.avatarPurpose.name)
            put("signature", p.signature?.let { blocks -> ReaderDocumentJsonCodec.encodeHost(v.document.copy(blocks = blocks, anchors = emptyMap())) } ?: JsonNull)
        } }))
    }
    fun decodeSpan(v: JsonObject, lease: ForumSourceLease): VerifiedForumSpan {
        require(v.text("kind") == "span")
        return VerifiedForumSpan(lease, v.text("fingerprint"), v.text("entry"), v.text("start"), v.nullText("end"),
            v.array("pids").map { it.jsonPrimitive.content }, decodeDependencies(v), document(v),
            v.array("presentation").map { it.jsonObject.let { p ->
                ForumPostPresentation(p.text("post"), p.nullText("avatar"), p["signature"]?.takeUnless { s -> s is JsonNull }?.let {
                    ReaderDocumentJsonCodec.decodeHost(it.toString()).blocks
                }, p["avatarPurpose"]?.jsonPrimitive?.content?.let(MediaPurpose::valueOf) ?: MediaPurpose.SOURCE_AUTHENTICATED)
            } })
    }
}

private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
private fun JsonObject.int(key: String) = getValue(key).jsonPrimitive.int
private fun JsonObject.bool(key: String) = getValue(key).jsonPrimitive.boolean
private fun JsonObject.obj(key: String) = getValue(key).jsonObject
private fun JsonObject.array(key: String) = getValue(key).jsonArray
private fun JsonObject.nullText(key: String) = getValue(key).takeUnless { it is JsonNull }?.jsonPrimitive?.content
private fun JsonObject.nullInt(key: String) = getValue(key).takeUnless { it is JsonNull }?.jsonPrimitive?.int
