/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.time.OffsetDateTime
import org.tsuyomi.core.network.SourceReadTrace
import org.tsuyomi.core.network.responseUtf8Size
import kotlinx.serialization.json.*
import org.tsuyomi.shared.sourcecontract.*
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.exact
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.string
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.integer
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.boolean
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.nullableString
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.array
import org.tsuyomi.source.extensionmanager.SourceSearchJsonCodec.shape

internal object SourceProjectionJsonCodec {
    private val json = Json { ignoreUnknownKeys = false; isLenient = false }
    private val shortId = Regex("[A-Za-z0-9._-]{1,64}")
    private val requestId = Regex("[A-Za-z0-9._:-]{1,128}")

    fun decode(raw: String, physicalPage: Boolean = false): JsonObject {
        require(raw.encodeToByteArray().size <= if (physicalPage) 4 * 1024 * 1024 else 256 * 1024)
        val root = decodeObject(raw, if (physicalPage) 398 else 16)
        if (physicalPage && root["kind"] == JsonPrimitive("error")) {
            require(raw.encodeToByteArray().size <= 256 * 1024)
            StrictJson.validate(raw, 16)
        }
        return root
    }

    private fun decodeObject(raw: String, maximum: Int): JsonObject {
        unicode(raw)
        var depth = 0; var quoted = false; var escaped = false
        raw.forEach { c ->
            if (quoted) {
                if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == '"') quoted = false
            } else when (c) {
                '"' -> quoted = true
                '{', '[' -> {
                    depth++
                    require(depth <= maximum)
                }
                '}', ']' -> { depth--; require(depth >= 0) }
            }
        }
        require(depth == 0 && !quoted)
        StrictJson.validate(raw, maximum)
        val root = json.parseToJsonElement(raw).jsonObject
        val pending = java.util.ArrayDeque<JsonElement>()
        pending.add(root)
        while (pending.isNotEmpty()) {
            when (val value = pending.removeLast()) {
                is JsonObject -> { value.keys.forEach(::unicode); value.values.forEach { pending.add(it) } }
                is JsonArray -> value.forEach { pending.add(it) }
                is JsonPrimitive -> if (value.isString) unicode(value.content)
            }
        }
        return root
    }

    /** Extension code owns site syntax; the host only bounds live/captured text and its envelope. */
    fun rawResponse(response: SourceNetworkResponse): SourceNetworkResponse {
        require(response.cacheState == NetworkCacheState.BYPASSED && response.bytes == null && response.text != null)
        boundedBody(requireNotNull(response.text))
        return response
    }

    fun boundedBody(raw: String, maxResponseBytes: Int = 16 * 1024 * 1024): String {
        val bytes = raw.responseUtf8Size()
        require(bytes >= 0) { "Response text is not valid Unicode" }
        if (bytes > minOf(maxResponseBytes, 16 * 1024 * 1024)) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        return raw
    }

    fun httpFailure(status: Int): SourceFailureCodeV1? = when {
        status in 200..299 -> null
        status == 401 -> SourceFailureCodeV1.LOGIN_REQUIRED
        status == 403 -> SourceFailureCodeV1.ACCESS_DENIED
        status == 405 -> SourceFailureCodeV1.METHOD_REJECTED
        status == 429 -> SourceFailureCodeV1.RATE_LIMITED
        status in 500..599 -> SourceFailureCodeV1.SERVER_UNAVAILABLE
        else -> SourceFailureCodeV1.MALFORMED
    }

    fun text(value: String, maximum: Int = 1024, bytes: Boolean = false): String {
        require(value.isNotBlank() && value.none { it.code < 32 || it.code == 127 })
        require((if (bytes) value.encodeToByteArray().size else value.codePointCount(0, value.length)) <= maximum)
        unicode(value)
        return value
    }
    private fun unicode(value: String) {
        var index = 0
        while (index < value.length) {
            val c = value[index++]
            if (c.isHighSurrogate()) require(index < value.length && value[index++].isLowSurrogate())
            else require(!c.isLowSurrogate())
        }
    }
    private fun JsonObject.t(name: String, maximum: Int = 1024) = text(string(name), maximum, bytes = maximum == 1024)
    private fun JsonObject.n(name: String, maximum: Int = 1024) = nullableString(name)?.let { text(it, maximum, bytes = maximum == 1024) }
    private fun JsonObject.ni(name: String): Int? = getValue(name).let { if (it == JsonNull) null else requireNotNull((it as? JsonPrimitive)?.takeUnless { p -> p.isString }?.intOrNull) }
    private fun JsonObject.obj(name: String) = getValue(name).jsonObject
    private fun id(value: String) = text(value, 1024, bytes = true)
    private fun small(value: String) = value.also { require(shortId.matches(it)) }
    private fun page(value: Int) = value.also { require(it in 1..1_000_000_000) }
    private fun <T> unique(values: List<T>) { require(values.toSet().size == values.size) }

    fun identity(root: JsonObject, source: String, attempt: String, version: Int) {
        require(requestId.matches(attempt))
        require(root.integer("schemaVersion") == version && root.t("sourceId", 128) == source && root.t("requestId", 128) == attempt)
    }
    fun failure(root: JsonObject, source: String, attempt: String, trace: SourceReadTrace.Handle? = null) {
        trace?.begin(SourceReadTrace.Stage.RESPONSE_CLASSIFICATION)
        try {
            if (root["kind"] != JsonPrimitive("error")) {
                trace?.pass(SourceReadTrace.Stage.RESPONSE_CLASSIFICATION)
                trace?.begin(SourceReadTrace.Stage.PROJECTION_VALIDATION)
                return
            }
            root.shape(setOf("kind", "sourceId", "requestId", "code"), setOf("retryAfterMs"))
            require(root.t("sourceId", 128) == source && root.t("requestId", 128) == attempt && requestId.matches(attempt))
            val code = SourceFailureCodeV1.entries.single { it.wireValue == root.string("code") }
            val retry = root["retryAfterMs"]?.let { root.integer("retryAfterMs").also { require(code == SourceFailureCodeV1.RATE_LIMITED && it in 1..120_000) } }
            throw SourceProjectionException(code, retry)
        } catch (failure: Exception) {
            trace?.failure(if (failure is SourceProjectionException) SourceReadTrace.sourceReason(failure.code.wireValue) else SourceReadTrace.Reason.MALFORMED)
            throw failure
        }
    }
    private fun paging(root: JsonObject, previous: String?): Pair<String?, Boolean> {
        val cursor = root.n("nextCursor")?.let(::id)
        val complete = root.boolean("complete")
        require(complete == (cursor == null) && (cursor == null || cursor != previous))
        return cursor to complete
    }
    fun request(source: String, attempt: String, version: Int = 1, fields: Map<String, JsonElement> = emptyMap()): JsonObject {
        require(requestId.matches(attempt))
        return JsonObject(linkedMapOf("schemaVersion" to JsonPrimitive(version), "sourceId" to JsonPrimitive(source), "requestId" to JsonPrimitive(attempt)) + fields)
    }
    fun selection(root: JsonObject): Map<String, String> {
        require(root.size <= 16)
        return root.mapValues { (key, value) -> small(key); small(value.jsonPrimitive.also { require(it.isString) }.content) }
    }
    private fun summary(root: JsonObject, source: String, origins: Set<HttpsOrigin>, flat: Boolean = false): SourceBookSummary {
        val summary = SourceSearchJsonCodec.summary(root, origins, version = 2)
        require(summary.identity.sourceId == source)
        id(summary.identity.remoteBookId); text(summary.title, 512)
        summary.author?.let { text(it, 256) }
        summary.authorReference?.let { text(it.name, 256); it.id?.let(::id) }
        if (flat) require(summary.remoteTargetId == null)
        return summary
    }
    fun account(root: JsonObject, source: String, attempt: String, trace: SourceReadTrace.Handle? = null): Triple<String, String?, String?> {
        failure(root, source, attempt, trace)
        root.exact("schemaVersion", "sourceId", "requestId", "state", "account")
        identity(root, source, attempt, 1)
        return when (root.string("state")) {
            "anonymous" -> { require(root["account"] == JsonNull); Triple("anonymous", null, null) }
            "authenticated" -> root.obj("account").also { it.exact("id", "displayName") }.let { Triple("authenticated", it.n("id")?.let(::id), it.t("displayName", 256)) }
            else -> error("Invalid account state")
        }
    }
    fun home(root: JsonObject, source: String, attempt: String, selected: Map<String, String>, cursor: String?, origins: Set<HttpsOrigin>,
        trace: SourceReadTrace.Handle? = null): SourceHomePageV2 {
        failure(root, source, attempt, trace)
        root.exact("schemaVersion", "sourceId", "requestId", "title", "filters", "selectedFilters", "sections", "features", "tagReferences", "nextCursor", "complete")
        identity(root, source, attempt, 2)
        val filters = root.array("filters").also { require(it.size <= 16) }.map { element ->
            val filter = element.jsonObject; filter.shape(setOf("id", "label", "options", "defaultValue"), setOf("resetFilters"))
            val options = filter.array("options").also { require(it.size in 1..128) }.map { option ->
                option.jsonObject.also { it.exact("value", "label") }.let { SourceHomeOptionV2(small(it.string("value")), it.t("label", 128)) }
            }
            unique(options.map { it.value })
            val default = small(filter.string("defaultValue")); require(options.any { it.value == default })
            val resets = if ("resetFilters" in filter) filter.array("resetFilters").also { require(it.size <= 15) }
                .map { small(it.jsonPrimitive.also { value -> require(value.isString) }.content) } else emptyList()
            unique(resets)
            SourceHomeFilterV2(small(filter.string("id")), filter.t("label", 128), options, default, resets)
        }
        unique(filters.map { it.id })
        val byId = filters.associateBy { it.id }
        val visiting = mutableSetOf<String>(); val visited = mutableSetOf<String>()
        fun admitDependencies(id: String) {
            if (id in visited) return
            require(visiting.add(id))
            byId.getValue(id).resetFilters.forEach { target ->
                require(target != id && target in byId)
                admitDependencies(target)
            }
            visiting.remove(id); visited.add(id)
        }
        filters.forEach { admitDependencies(it.id) }
        fun admitSelection(values: Map<String, String>) {
            values.forEach { (key, value) -> require(filters.singleOrNull { it.id == key }?.options?.any { it.value == value } == true) }
        }
        val echo = selection(root.obj("selectedFilters")); require(echo == selected); admitSelection(echo)
        var count = 0
        val sections = root.array("sections").also { require(it.size <= 16) }.map { element ->
            val section = element.jsonObject; section.exact("id", "title", "items")
            val items = section.array("items"); count += items.size; require(count <= 100)
            SourceHomeSectionV2(small(section.string("id")), section.t("title", 128), items.map { item ->
                val value = item.jsonObject; value.exact("summary", "thread")
                val book = summary(value.obj("summary"), source, origins)
                SourceHomeItemV2(book, value.getValue("thread").takeUnless { it == JsonNull }?.jsonObject?.let { thread(it, book) })
            })
        }
        unique(sections.map { it.id })
        val features = root.array("features").also { require(it.size <= 4) }.map { element ->
            element.jsonObject.also { it.exact("id", "title", "selectedFilters") }.let {
                SourceHomeFeatureV2(small(it.string("id")), it.t("title", 128), selection(it.obj("selectedFilters")).also(::admitSelection))
            }
        }
        unique(features.map { it.id })
        val tags = root.array("tagReferences").also { require(it.size <= 128) }.map { element ->
            element.jsonObject.also { it.exact("id", "name") }.let { SourceTagReferenceV1(small(it.string("id")), it.t("name", 128)) }
        }
        unique(tags.map { it.id })
        val (next, complete) = paging(root, cursor)
        return SourceHomePageV2(source, attempt, root.t("title", 512), filters, echo, sections, features, tags, next, complete)
    }
    private fun thread(root: JsonObject, summary: SourceBookSummary): SourceThreadMetadataV1 {
        root.exact("threadId", "authorReference", "boardId", "boardLabel", "typeId", "typeLabel", "replyCount", "viewCount", "lastActivity", "pinned", "digest")
        require(root.t("threadId") == summary.identity.remoteBookId)
        val author = SourceSearchJsonCodec.authorReference(root["authorReference"])
        require(author == null || author.sourceId == summary.identity.sourceId)
        require(summary.authorReference == null || author == summary.authorReference)
        author?.let { text(it.name, 256); it.id?.let(::id) }
        val typeId = root.n("typeId"); val typeLabel = root.n("typeLabel", 128); require(typeLabel == null || typeId != null)
        val replies = root.ni("replyCount"); val views = root.ni("viewCount"); require(replies == null || replies >= 0); require(views == null || views >= 0)
        val activity = root.n("lastActivity", 128)?.also { value ->
            try { OffsetDateTime.parse(value).toInstant().toEpochMilli() }
            catch (_: java.time.format.DateTimeParseException) { throw IllegalArgumentException("Invalid last activity timestamp") }
            catch (_: ArithmeticException) { throw IllegalArgumentException("Invalid last activity timestamp") }
        }
        return SourceThreadMetadataV1(root.t("threadId"), author, root.t("boardId"), root.t("boardLabel", 128), typeId, typeLabel, replies, views, activity, root.boolean("pinned"), root.boolean("digest"))
    }
    private fun listHeader(root: JsonObject, source: String, attempt: String, accountId: String?, cursor: String?): Pair<String?, Boolean> {
        identity(root, source, attempt, 1)
        val account = root.n("accountId")?.let(::id)
        require(account == null || account == accountId && accountId != null)
        return paging(root, cursor)
    }
    fun history(root: JsonObject, source: String, attempt: String, accountId: String?, cursor: String?, origins: Set<HttpsOrigin>,
        trace: SourceReadTrace.Handle? = null): SourceHistoryPageV1 {
        failure(root, source, attempt, trace)
        root.exact("schemaVersion", "sourceId", "requestId", "accountId", "items", "nextCursor", "complete")
        val (next, complete) = listHeader(root, source, attempt, accountId, cursor)
        val items = root.array("items").also { require(it.size <= 100) }.map { element ->
            val item = element.jsonObject; item.exact("summary", "chapter", "precision", "remoteReadAt")
            require(item.string("precision") == "chapter" && item["remoteReadAt"] == JsonNull)
            val book = summary(item.obj("summary"), source, origins)
            val chapter = item.obj("chapter"); chapter.exact("chapterId", "title", "canonicalUrl")
            SourceHistoryItemV1(book, SourceHistoryChapterV1(id(chapter.string("chapterId")), chapter.t("title", 512), chapter.t("canonicalUrl", 4096).also { SourceSearchJsonCodec.admitUrl(it, origins) }))
        }
        unique(items.map { it.summary.identity.remoteBookId })
        return SourceHistoryPageV1(source, attempt, root.n("accountId"), items, next, complete)
    }
    fun favorites(root: JsonObject, source: String, attempt: String, accountId: String?, cursor: String?, origins: Set<HttpsOrigin>,
        trace: SourceReadTrace.Handle? = null): SourceFavoritesPageV1 {
        failure(root, source, attempt, trace)
        root.shape(setOf("schemaVersion", "sourceId", "requestId", "accountId", "topology", "items", "nextCursor", "complete"), setOf("membershipComplete"))
        require(root.string("topology") == "flat")
        val (next, complete) = listHeader(root, source, attempt, accountId, cursor)
        val items = root.array("items").also { require(it.size <= 100) }.map { element ->
            val item = element.jsonObject; item.exact("summary", "recordId", "metadataRevision")
            SourceFavoriteItemV1(summary(item.obj("summary"), source, origins, flat = true), item.n("recordId")?.let(::id), item.n("metadataRevision", 256))
        }
        unique(items.map { it.summary.identity.remoteBookId })
        unique(items.mapNotNull { it.recordId })
        // Row integrity is independent of whether this is the terminal pagination page.
        val membershipComplete = if ("membershipComplete" in root) {
            val value = root["membershipComplete"] as? JsonPrimitive
            value?.takeUnless { it.isString }?.booleanOrNull
                ?: throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        } else true
        return SourceFavoritesPageV1(source, attempt, root.n("accountId"), items, next, complete, membershipComplete)
    }
    fun boundaryRequest(request: SourceForumBoundaryRequestV1): JsonObject {
        require(request.remoteBookId == request.threadId)
        return this.request(request.sourceId, request.requestId, fields = mapOf(
            "remoteBookId" to JsonPrimitive(id(request.remoteBookId)), "threadId" to JsonPrimitive(id(request.threadId)),
            "ownerId" to JsonPrimitive(id(request.ownerId)), "ownerPage" to JsonPrimitive(page(request.ownerPage))))
    }
    fun boundary(root: JsonObject, request: SourceForumBoundaryRequestV1): SourceForumOwnerEvidenceV1 {
        failure(root, request.sourceId, request.requestId)
        root.exact("schemaVersion", "sourceId", "requestId", "remoteBookId", "threadId", "ownerId", "ownerPage", "ownerPages", "lastPid", "kind")
        identity(root, request.sourceId, request.requestId, 1)
        require(root.t("remoteBookId") == request.remoteBookId && root.t("threadId") == request.threadId && root.t("ownerId") == request.ownerId)
        val ownerPage = page(root.integer("ownerPage")); val ownerPages = root.ni("ownerPages")?.let(::page)
        val kind = root.string("kind"); require(kind == "lastOwner" || kind == "explicitEnd" && ownerPage == 1)
        require(ownerPage == request.ownerPage && (ownerPages == null && kind == "explicitEnd" || ownerPages != null && ownerPage <= ownerPages))
        return SourceForumOwnerEvidenceV1(ownerPage, ownerPages, root.t("lastPid"), kind)
    }

    fun forumRequest(request: SourceForumRequestV1): JsonObject {
        id(request.remoteBookId); id(request.threadId); require(request.remoteBookId == request.threadId)
        val target = when (val target = request.target) {
            is SourceForumTargetV1.PhysicalPage -> { require(request.resolvedPhysicalPage == null); JsonObject(mapOf("kind" to JsonPrimitive("physicalPage"), "page" to JsonPrimitive(page(target.page)))) }
            is SourceForumTargetV1.Post -> { request.resolvedPhysicalPage?.let(::page); JsonObject(mapOf("kind" to JsonPrimitive("post"), "pid" to JsonPrimitive(id(target.pid)))) }
        }
        return this.request(request.sourceId, request.requestId, fields = mapOf("remoteBookId" to JsonPrimitive(request.remoteBookId), "threadId" to JsonPrimitive(request.threadId), "target" to target,
            "resolvedPhysicalPage" to (request.resolvedPhysicalPage?.let(::JsonPrimitive) ?: JsonNull)))
    }
    fun resolution(root: JsonObject, request: SourceForumRequestV1): SourceForumPostResolutionV1 {
        require(request.target is SourceForumTargetV1.Post && request.resolvedPhysicalPage == null)
        failure(root, request.sourceId, request.requestId)
        root.exact("schemaVersion", "sourceId", "requestId", "threadId", "pid", "physicalPage")
        identity(root, request.sourceId, request.requestId, 1)
        require(root.t("threadId") == request.threadId && root.t("pid") == request.target.pid)
        return SourceForumPostResolutionV1(request.sourceId, request.requestId, request.threadId, request.target.pid, page(root.integer("physicalPage")))
    }
    fun forum(root: JsonObject, request: SourceForumRequestV1, origins: Set<HttpsOrigin>, limits: SourcePolicyForumLimits,
        pageVersion: Int = 1): SourceForumPage {
        require(pageVersion in 1..3)
        failure(root, request.sourceId, request.requestId)
        val fields = arrayOf("schemaVersion", "sourceId", "requestId", "remoteBookId", "threadId", "physicalPage", "ownerId", "pageComplete", "nextPhysicalPage", "threadEnd", "document", "navigation", "postPresentation", "candidates", "candidatesComplete", "coverEvidence")
        root.exact(*(when (pageVersion) {
            3 -> fields + arrayOf("catalogueSource", "postOrder")
            2 -> fields + "catalogueSource"
            else -> fields
        }))
        identity(root, request.sourceId, request.requestId, pageVersion)
        require(root.t("remoteBookId") == request.remoteBookId && root.t("threadId") == request.threadId)
        val physical = page(root.integer("physicalPage"))
        val expected = when (val target = request.target) { is SourceForumTargetV1.PhysicalPage -> target.page; is SourceForumTargetV1.Post -> requireNotNull(request.resolvedPhysicalPage) }
        require(physical == expected)
        reserveReaderBlocks(root)
        val documentRoot = root.obj("document"); require(documentRoot.integer("version") == 2 && documentRoot.string("kind") == "threadPage")
        requireReaderJsonNesting(documentRoot.toString())
        val contentId = documentRoot.obj("identity").t("contentId")
        val document = ReaderDocumentJsonCodec.decodeRemote(documentRoot, request.sourceId, request.remoteBookId, contentId)
        val posts = document.blocks.filterIsInstance<ReaderBlock.Post>()
        require(posts.isNotEmpty() && posts.all { it.authorId != null })
        if (posts.size > limits.maxPostsPerOperation) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        unique(posts.map { it.postId })
        if (request.target is SourceForumTargetV1.Post) require(posts.any { it.postId == request.target.pid })
        val owner = root.t("ownerId")
        val postOrder = if (pageVersion == 3) root.array("postOrder").let { order ->
            require(order.size == posts.size && order.size <= 2000)
            val postIds = posts.mapTo(HashSet(posts.size)) { it.postId }
            order.map { element ->
                require(element is JsonPrimitive && element.isString)
                id(element.content).also { require(postIds.remove(it)) }
            }.also { require(postIds.isEmpty()) }
        } else null
        val complete = root.boolean("pageComplete"); val end = root.boolean("threadEnd"); val next = root.ni("nextPhysicalPage")?.let(::page)
        require(!end || complete && next == null)
        require(!complete || end || next != null && next > physical)
        require(next == null || next > physical)
        val navigation = navigation(root.obj("navigation"), request, physical, contentId)
        val allBlocks = document.blocks.flatMap { it.nestedBlocks() }.toMutableList()
        val presentations = root.array("postPresentation").also { require(it.size <= 2000) }.map { element ->
            val item = element.jsonObject; item.exact("postId", "avatar", "signature")
            val pid = item.t("postId"); require(posts.any { it.postId == pid })
            val signature = item.getValue("signature").takeUnless { it == JsonNull }?.jsonArray?.let { blocks ->
                require(blocks.size in 1..96)
                val wrapper = JsonObject(documentRoot + ("blocks" to blocks) + ("anchors" to JsonArray(emptyList())))
                requireReaderJsonNesting(wrapper.toString())
                ReaderDocumentJsonCodec.decodeRemote(wrapper, request.sourceId, request.remoteBookId, contentId).blocks.also { decoded ->
                    require(decoded.flatMap { it.nestedBlocks() }.none { it is ReaderBlock.Post })
                    allBlocks.addAll(decoded.flatMap { it.nestedBlocks() })
                }
            }
            val avatar = item.getValue("avatar").takeUnless { it == JsonNull }?.jsonObject?.let { SourceSearchJsonCodec.media(it, origins) }
            SourceForumPresentationV1(pid, avatar?.url, signature,
                avatar?.purpose ?: org.tsuyomi.shared.sourcecontract.MediaPurpose.PUBLIC)
        }
        unique(presentations.map { it.postId }); unique(allBlocks.map { it.blockId })
        require(allBlocks.size <= MAX_READER_NESTED_BLOCKS)
        unique(allBlocks.mapNotNull { it.anchorId })
        allBlocks.flatMap { it.inlineSpans() }.forEach { span ->
            val link = span.kind as? ReaderInlineKind.Link
            val target = link?.target as? ReaderLinkTarget.ExternalHttps
            target?.let { SourceSearchJsonCodec.admitUrl(it.url, origins) }
        }
        allBlocks.filterIsInstance<ReaderBlock.Image>().forEach { image ->
            val media = image.resource as ReaderResourceRef.RemoteHttps
            if (media.purpose == org.tsuyomi.shared.sourcecontract.MediaPurpose.SOURCE_AUTHENTICATED)
                SourceSearchJsonCodec.admitUrl(media.url, origins)
        }
        val catalogueSource = if (pageVersion >= 2) catalogueSource(root, physical, owner, posts) else null
        val candidates = root.array("candidates").also {
            require(it.size <= if (pageVersion >= 2) 4096 else 256)
            if (it.size > limits.maxCandidates) throw SourceProjectionException(SourceFailureCodeV1.CAPPED)
        }.map { element ->
            val candidate = element.jsonObject
            val candidateFields = arrayOf("entryId", "label", "startPid", "provenancePostId", "displayOrder")
            candidate.exact(*(if (pageVersion >= 2) candidateFields + "nextStartPid" else candidateFields))
            val provenance = candidate.t("provenancePostId")
            if (pageVersion == 1) require(
                posts.getOrNull(0)?.let { it.postId == provenance && it.authorId == owner } == true ||
                    posts.getOrNull(1)?.let { it.postId == provenance && it.authorId == owner } == true)
            else require(provenance == requireNotNull(catalogueSource).postId)
            val nextStart = if (pageVersion >= 2) candidate.getValue("nextStartPid").takeUnless { it == JsonNull }?.let {
                require(it is JsonPrimitive && it.isString)
                id(it.content)
            } else null
            val start = candidate.t("startPid"); require(nextStart != start)
            SourceForumCandidateV1(candidate.t("entryId"), candidate.t("label", 512), start, provenance,
                candidate.integer("displayOrder").also { require(it in 0..1_000_000_000) }, nextStart)
        }
        unique(candidates.map { it.entryId }); unique(candidates.map { it.startPid }); unique(candidates.map { it.displayOrder })
        val candidatesComplete = root.boolean("candidatesComplete")
        if (pageVersion >= 2 && candidatesComplete && candidates.isNotEmpty()) {
            val byStart = candidates.associateBy { it.startPid }
            val incoming = HashSet<String>()
            candidates.forEach { candidate -> candidate.nextStartPid?.let { next -> require(next in byStart && incoming.add(next)) } }
            var current = candidates.singleOrNull { it.startPid !in incoming }
                ?: error("Catalogue must have one chronological root")
            val seen = HashSet<String>()
            while (true) {
                require(seen.add(current.startPid))
                current = current.nextStartPid?.let { byStart.getValue(it) } ?: break
            }
            require(seen.size == candidates.size)
        }
        val cover = root.obj("coverEvidence").let {
            when (it.string("state")) {
                "present" -> {
                    it.exact("state", "resource", "postId"); val pid = it.t("postId")
                    require(posts.any { post -> post.postId == pid })
                    val media = SourceSearchJsonCodec.media(it.obj("resource"), origins)
                    SourceForumCoverV1.Present(media.url, pid, media.purpose)
                }
                "absent" -> { it.exact("state"); require(complete); SourceForumCoverV1.Absent }
                "unresolved" -> { it.exact("state"); SourceForumCoverV1.Unresolved }
                else -> error("Invalid cover evidence")
            }
        }
        val bytes = root.toString().encodeToByteArray().size; require(bytes <= limits.maxNormalizedBytesPerOperation)
        return SourceForumPage(request.sourceId, request.requestId, request.remoteBookId, request.threadId, physical, owner, complete, next, end, document, navigation, presentations, candidates, candidatesComplete, catalogueSource, cover, bytes, pageVersion, postOrder)
    }

    private fun catalogueSource(root: JsonObject, physical: Int, owner: String, posts: List<ReaderBlock.Post>): ForumCatalogueSource? {
        val value = root.getValue("catalogueSource")
        if (root.array("candidates").isEmpty()) { require(value == JsonNull); return null }
        require(physical == 1)
        val proof = value.jsonObject
        proof.exact("kind", "postId", "authorId", "listedIndex", "floor")
        val selected = ForumCatalogueSource(requireNotNull(ForumCatalogueSourceKind.entries.singleOrNull { it.wireValue == proof.string("kind") }),
            proof.t("postId"), proof.t("authorId"), proof.integer("listedIndex"), proof.ni("floor"))
        require(selected.authorId == owner && selected.listedIndex >= 0)
        posts.firstOrNull { it.postId == selected.postId }?.let { require(it.authorId == owner) }
        return selected
    }

    private fun reserveReaderBlocks(root: JsonObject) {
        var count = 0
        val pending = java.util.ArrayDeque<JsonElement>()
        pending.add(root.getValue("document"))
        pending.add(root.getValue("postPresentation"))
        while (pending.isNotEmpty()) {
            when (val value = pending.removeLast()) {
                is JsonObject -> {
                    if ("kind" in value && "id" in value) {
                        count++; require(count <= MAX_READER_NESTED_BLOCKS)
                    }
                    value.values.forEach { pending.add(it) }
                }
                is JsonArray -> value.forEach { pending.add(it) }
                is JsonPrimitive -> Unit
            }
        }
    }

    private fun navigation(root: JsonObject, request: SourceForumRequestV1, physical: Int, contentId: String): SourceForumNavigationV1 {
        root.exact("kind", "identity", "revision", "catalogueEntries"); require(root.string("kind") == "forumThreadNavigation")
        val identity = root.obj("identity"); identity.exact("sourceId", "remoteBookId", "threadId")
        require(identity.t("sourceId") == request.sourceId && identity.t("remoteBookId") == request.remoteBookId && identity.t("threadId") == request.threadId)
        val entries = root.array("catalogueEntries").also { require(it.size in 1..100_000) }.map { element ->
            val entry = element.jsonObject; entry.shape(setOf("entryId", "label", "contentId", "physicalPage", "order", "selectionRole"), setOf("postId"))
            SourceForumNavigationEntryV1(entry.t("entryId"), entry.t("label", 4096), entry.t("contentId"), page(entry.integer("physicalPage")), entry.integer("order").also { require(it in 0..1_000_000_000) }, entry.string("selectionRole").also { require(it == "canonical" || it == "alias") }, entry["postId"]?.let { entry.t("postId") })
        }
        unique(entries.map { it.entryId })
        entries.groupBy { it.physicalPage }.values.forEach { aliases -> require(aliases.count { it.selectionRole == "canonical" } <= 1 && aliases.map { it.contentId }.toSet().size == 1) }
        require(entries.any { it.physicalPage == physical && it.contentId == contentId })
        require(entries.filter { it.physicalPage == physical }.all { it.contentId == contentId })
        return SourceForumNavigationV1(request.sourceId, request.remoteBookId, request.threadId, root.t("revision", 256), entries)
    }
}

