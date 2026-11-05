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
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.media.api.MediaKind
import kotlinx.serialization.json.*
import org.tsuyomi.reader.engine.*
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.source.extensionmanager.ReaderDocumentJsonCodec

/** The existing normalized-source quota owns these private records, not a second raw response cache. */
internal class NormalizedForumReaderStore(
    private val records: NormalizedSourceStore,
    private val source: InstalledForumReaderSource,
    private val media: SourceCoverCacheState,
    private val referrerUrl: String,
) : ForumReaderStore {
    private fun key(lease: ForumSourceLease, suffix: String) =
        SourceSearchStore.digest("${ForumCacheCodec.lease(lease)}\u0000$suffix")
    private val initialKey = SourceSearchStore.digest("forum-initial\u0000${source.book.storageKey}\u0000${source.fingerprint}")
    override suspend fun readInitialLease(): ForumSourceLease? = withContext(Dispatchers.IO) {
        if (!source.isCurrent()) throw CancellationException("Forum offline owner retired")
        runCatching {
            records.readForumRecord(initialKey)?.let {
                require(it.size <= 8192)
                ForumCacheCodec.decodeLease(Json.parseToJsonElement(it.decodeToString()).jsonObject)
                    .takeIf(source::isCurrent)
            }
        }.getOrNull()
    }
    private suspend fun <T> read(lease: ForumSourceLease, suffix: String, decode: (JsonObject) -> T): T? = withContext(Dispatchers.IO) {
        if (!source.isCurrent(lease)) throw CancellationException("Forum cache read retired")
        runCatching {
            records.readForumRecord(key(lease, suffix))?.let {
                require(it.size <= 16 * 1024 * 1024)
                val value = Json.parseToJsonElement(it.decodeToString()).jsonObject
                require(value.int("schema") == 1 && ForumCacheCodec.decodeLease(value.obj("lease")) == lease)
                // Return the decoded host DTO, never a body tree for parsing on the caller's Main dispatcher.
                decode(value)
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
    override suspend fun cacheResources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence) =
        resources(lease, images, remainingMillis, fence, download = true)
    override suspend fun verifyResources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence) =
        resources(lease, images, remainingMillis, fence, download = false)
    private suspend fun resources(lease: ForumSourceLease, images: List<ReaderBlock.Image>, remainingMillis: Long, fence: ForumCacheWriteFence, download: Boolean) {
        require(fence.lease == lease)
        if (remainingMillis <= 0) throw ForumEvidenceException(ForumEvidenceFailureKind.CAPPED)
        if (images.isEmpty()) return
        val repository = media.repository ?: throw java.io.IOException("forum-resource-cache-unavailable")
        if (media.sourceId != lease.book.sourceId || media.packageRevision != lease.packageRevision ||
            media.credentialRevision != source.credentialPartition)
            throw CancellationException("Forum resource cache partition retired")
        try {
            withTimeout(remainingMillis) {
                val requests = images.distinctBy { it.resource }.map { image ->
                    val resource = image.resource as? ReaderResourceRef.RemoteHttps
                        ?: throw ForumEvidenceException(ForumEvidenceFailureKind.STRUCTURAL)
                    if (!source.isMediaGranted(resource.url)) throw ForumEvidenceException(ForumEvidenceFailureKind.STRUCTURAL)
                    CoverRequest(lease.book.sourceId, requireNotNull(media.packageRevision),
                        media.credentialRevision ?: throw CancellationException("Forum media credentials retired"),
                        resource.url, referrerUrl, 1080, 2400, FallbackSpec(image.altText ?: lease.book.remoteBookId, null),
                        mediaKind = MediaKind.READER_ILLUSTRATION,
                        sourceReference = org.tsuyomi.core.media.api.SourceMediaReference.Forum(lease.book.sourceId, lease.book.remoteBookId, image, referrerUrl,
                            networkAdmission = fence.networkAdmission) {
                            if (!source.isCurrent(lease) || !fence.isCurrent()) throw CancellationException("Forum download retired")
                            if (image !in images) throw ForumEvidenceException(ForumEvidenceFailureKind.STRUCTURAL)
                        })
                }
                if (download) for (request in requests) {
                    repository.cacheForOffline(request) { action ->
                        commitMedia(fence, action)
                    }
                }
                // Later writes in this very batch may evict earlier bytes under the shared quota.
                for (request in requests) {
                    val available = repository.readOffline(request) {
                        runBlocking(Dispatchers.Main.immediate) {
                            if (!source.isCurrent(lease) || !fence.isCurrent()) throw CancellationException("Forum download retired")
                        }
                    }
                    if (available == null) throw java.io.IOException("forum-download-resource-evicted")
                }
            }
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
    }
    private fun decodeCandidate(v: JsonObject) = ForumCatalogueCandidate(v.text("id"), v.text("label"), v.text("pid"), v.text("provenance"), v.int("order"))
    private fun dependencies(values: List<ForumPageDependency>) = JsonArray(values.map { v -> buildJsonObject {
        put("page", v.physicalPage); put("content", v.contentId); put("revision", v.revision); put("digest", v.digest)
    } })
    private fun decodeDependencies(v: JsonObject) = v.array("dependencies").map { it.jsonObject.let { d ->
        ForumPageDependency(d.int("page"), d.text("content"), d.text("revision"), d.text("digest"))
    } }
    private fun document(v: JsonObject, key: String = "document") = ReaderDocumentJsonCodec.decodeHost(v.obj(key).toString())
    fun page(lease: ForumSourceLease, v: ForumPageResult): JsonObject {
        require(v.book == lease.book && v.threadId == lease.threadId && v.ownerId == lease.ownerId)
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
                put("signature", p.signature?.let { blocks -> ReaderDocumentJsonCodec.encodeHost(v.document.copy(blocks = blocks, anchors = emptyMap())) } ?: JsonNull)
            } }))
            put("candidates", JsonArray(v.candidates.map(::candidate))); put("candidatesComplete", v.candidatesComplete)
            put("catalogueSource", v.catalogueSource?.let { selected -> buildJsonObject {
                put("kind", selected.kind.wireValue); put("postId", selected.postId); put("authorId", selected.authorId)
                put("listedIndex", selected.listedIndex); put("floor", selected.floor?.let(::JsonPrimitive) ?: JsonNull)
            } } ?: JsonNull)
            put("cover", when (val cover = v.coverEvidence) {
                is ForumCoverEvidence.Present -> buildJsonObject { put("kind", "present"); put("url", cover.url); put("post", cover.postId) }
                ForumCoverEvidence.Absent -> buildJsonObject { put("kind", "absent") }
                ForumCoverEvidence.Unresolved -> buildJsonObject { put("kind", "unresolved") }
            })
        }
    }
    fun decodePage(v: JsonObject, lease: ForumSourceLease): ForumPageResult {
        require(v.text("kind") == "page")
        val nav = v.obj("navigation")
        return ForumPageResult(lease.book, lease.threadId, v.int("page"), lease.ownerId, v.bool("complete"), v.nullInt("next"),
            v.bool("end"), document(v), ForumThreadNavigation(lease.book, lease.threadId, nav.text("revision"), nav.array("entries").map {
                it.jsonObject.let { e -> ForumNavigationEntry(e.text("id"), e.text("label"), e.text("content"), e.int("page"), e.int("order"),
                    ForumSelectionRole.valueOf(e.text("role")), e.nullText("post")) }
            }), v.array("presentation").map { it.jsonObject.let { p ->
                ForumPostPresentation(p.text("post"), p.nullText("avatar"), p["signature"]?.takeUnless { s -> s is JsonNull }?.let {
                    ReaderDocumentJsonCodec.decodeHost(it.toString()).blocks
                })
            } }, v.array("candidates").map { decodeCandidate(it.jsonObject) }, v.bool("candidatesComplete"),
            v["catalogueSource"]?.takeUnless { it is JsonNull }?.jsonObject?.let { selected ->
                require(selected.keys == setOf("kind", "postId", "authorId", "listedIndex", "floor"))
                ForumCatalogueSource(ForumCatalogueSourceKind.entries.single { it.wireValue == selected.text("kind") },
                    selected.text("postId"), selected.text("authorId"), selected.int("listedIndex"), selected.nullInt("floor"))
            },
            v.obj("cover").let { c -> when (c.text("kind")) {
                "present" -> ForumCoverEvidence.Present(c.text("url"), c.text("post"))
                "absent" -> ForumCoverEvidence.Absent
                "unresolved" -> ForumCoverEvidence.Unresolved
                else -> error("Unknown cached cover evidence")
            } }, v.int("bytes"))
    }
    fun catalogue(v: VerifiedForumCatalogue) = record(v.lease, "catalogue") {
        put("fingerprint", v.fingerprint); put("verifiedAt", v.verifiedAt.toString()); put("dependencies", dependencies(v.dependencies))
        put("entries", JsonArray(v.entries.map { e -> buildJsonObject {
            put("candidate", candidate(e.candidate)); put("page", e.physicalPage); put("content", e.contentId); put("index", e.postIndex)
        } }))
    }
    fun decodeCatalogue(v: JsonObject, lease: ForumSourceLease): VerifiedForumCatalogue {
        require(v.text("kind") == "catalogue")
        return VerifiedForumCatalogue(lease, v.text("fingerprint"), Instant.parse(v.text("verifiedAt")), v.array("entries").map {
            it.jsonObject.let { e -> VerifiedForumEntry(decodeCandidate(e.obj("candidate")), e.int("page"), e.text("content"), e.int("index")) }
        }, decodeDependencies(v))
    }
    fun span(v: VerifiedForumSpan) = record(v.lease, "span") {
        put("fingerprint", v.catalogueFingerprint); put("entry", v.entryId); put("start", v.startPid)
        put("end", v.endPidExclusive?.let(::JsonPrimitive) ?: JsonNull)
        put("pids", JsonArray(v.orderedOwnerPids.map(::JsonPrimitive))); put("dependencies", dependencies(v.dependencies))
        put("document", ReaderDocumentJsonCodec.encodeHost(v.document))
        put("presentation", JsonArray(v.postPresentation.map { p -> buildJsonObject {
            put("post", p.postId); put("avatar", p.avatarUrl?.let(::JsonPrimitive) ?: JsonNull)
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
                })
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
