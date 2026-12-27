/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.CharBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import org.tsuyomi.core.network.ProtectedSourceReadRule
import org.tsuyomi.core.network.ProtectedSourceRequestContext
import org.tsuyomi.core.network.ProtectedSourceSurface
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkCacheMode
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceNetworkRequest
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.SourceChapter
import org.tsuyomi.shared.sourcecontract.SourceDirectory
import org.tsuyomi.shared.sourcecontract.SourceNetworkResponse
import org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor
import org.tsuyomi.shared.sourcecontract.SourceSearchPage
import org.tsuyomi.shared.sourcecontract.SourceSearchRequest

internal class SourcePolicyReadExecution(policy: SourcePolicyV1?) {
    private val sourceId = policy?.sourceId?.value
    private val reads = buildMap<String, SourcePolicyRequest> {
        policy?.account?.let { put("account.read", it.read) }
        policy?.history?.let { put("history.read", it.read) }
        policy?.favorites?.let { put("favorites.read", it.read) }
    }
    val rules = reads.mapValues { (name, read) -> read.rule(name) }
    private val native = policy?.nativeReads?.routes.orEmpty().map {
        it to it.read.rule(it.operation.wireValue, observeRedirect = it.operation == SourcePolicyNativeReadOperation.FORUM_RESOLVE)
    }
    private val chapterOrigins = native.filter { it.first.operation == SourcePolicyNativeReadOperation.CHAPTER }
        .map { it.first.read.destination.origin }.toSet()

    val homeFilterDefaults: Map<String, String> = java.util.Collections.unmodifiableMap(buildMap {
        native.filter { it.first.operation == SourcePolicyNativeReadOperation.HOME }.forEach { (route, _) ->
            route.filters.forEach { require(put(it.id, it.defaultValue)?.let { prior -> prior == it.defaultValue } != false) }
            route.read.uris().flatMap { it.values() }.filterIsInstance<SourcePolicyValue.FilterValue>().forEach {
                require(put(it.id, it.defaultValue)?.let { prior -> prior == it.defaultValue } != false)
            }
        }
    })
    val grantedRules = rules.values.toList() + native.filter { it.first.operation != SourcePolicyNativeReadOperation.CHAPTER }.map { it.second }
    val rootReferrers: Set<String> = buildSet {
        (reads.values + native.map { it.first.read }).forEach { read ->
            read.referrer?.let { referrer ->
                if (referrer.origin.canonical == read.destination.origin.canonical && referrer.path.isEmpty() && referrer.query.isEmpty()) {
                    add(referrer.origin.canonical + "/")
                }
            }
        }
    }
    val surfaces: List<ProtectedSourceSurface> = buildList {
        fun reserve(read: SourcePolicyRequest) = read.forEachUri { add(it.surface()) }
        reads.values.forEach(::reserve); native.filter { it.first.operation != SourcePolicyNativeReadOperation.CHAPTER }.forEach { reserve(it.first.read) }
        listOfNotNull(policy?.favorites?.add, policy?.favorites?.remove).forEach { sequence ->
            reserve(sequence.stateRead); reserve(sequence.verifyRead); sequence.preflight?.let { reserve(it.request) }
        }
    }
    fun context(operation: String, cursor: String?, page: Int): ProtectedSourceRequestContext {
        val read = reads[operation] ?: throw SourceProjectionException(SourceFailureCodeV1.UNSUPPORTED)
        return read.context(requireNotNull(rules[operation]), mapOf(SourcePolicyBindingName.CURSOR to cursor, SourcePolicyBindingName.PAGE to page.toString()), emptyMap())
    }

    /** Producer GET must equal one exact signed rule expanded ONLY with captured native inputs. */
    fun builtContext(operation: SourcePolicyNativeReadOperation, built: SourceNetworkRequest,
        inputs: Map<SourcePolicyBindingName, String?>, selections: Map<String, String> = emptyMap()): ProtectedSourceRequestContext? =
        matchBuilt(operation, built, inputs, selections)

    private fun matchBuilt(operation: SourcePolicyNativeReadOperation, built: SourceNetworkRequest,
        inputs: Map<SourcePolicyBindingName, String?>, selections: Map<String, String>,
        search: SourceSearchRequest? = null): ProtectedSourceRequestContext? {
        val routes = native.filter { it.first.operation == operation }
        if (routes.isEmpty()) return null
        val matches = routes.mapNotNull { (route, rule) ->
            if (route.operation == SourcePolicyNativeReadOperation.SEARCH && (search == null || search.kind !in route.searchKinds ||
                    trimSourcePolicySearchValue(search.value) != route.searchValue)) return@mapNotNull null
            if (route.operation == SourcePolicyNativeReadOperation.SEARCH_AUTHOR && (search == null || search.kind != org.tsuyomi.shared.sourcecontract.SourceSearchKind.AUTHOR ||
                    search.sourceId != sourceId || search.authorId == null || inputs[SourcePolicyBindingName.AUTHOR_ID] != search.authorId)) return@mapNotNull null
            if (route.filters.any { (selections[it.id] ?: it.defaultValue) != it.value }) return@mapNotNull null
            val consumed = route.filters.map { it.id }.toMutableSet()
            route.read.uris().forEach { uri -> uri.values().filterIsInstance<SourcePolicyValue.FilterValue>().forEach { consumed.add(it.id) } }
            if (!consumed.containsAll(selections.keys)) return@mapNotNull null
            val boundary = if (route.read.body?.encoding == SourcePolicyBodyEncoding.MULTIPART_UTF8) {
                val contentType = built.headers.entries.singleOrNull { it.key.equals("Content-Type", true) }?.value ?: return@mapNotNull null
                val prefix = "multipart/form-data; boundary="
                if (!contentType.startsWith(prefix)) return@mapNotNull null
                contentType.removePrefix(prefix)
            } else null
            val context = try { route.read.context(rule, inputs, selections, boundary) } catch (_: IllegalArgumentException) { return@mapNotNull null }
            val canonicalHeaders = linkedMapOf<String, String>()
            for ((name, value) in built.headers) {
                val canonical = when { name.equals("Accept", true) -> "Accept"; name.equals("Content-Type", true) -> "Content-Type"; else -> return@mapNotNull null }
                if (canonicalHeaders.put(canonical, value) != null) return@mapNotNull null
            }
            context.takeIf { it.request == built.copy(headers = canonicalHeaders) }
        }
        if (matches.size != 1) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        return matches.single()
    }

    fun hasNative(operation: SourcePolicyNativeReadOperation): Boolean = native.any { it.first.operation == operation }

    fun hasDirectoryChapters(): Boolean = hasNative(SourcePolicyNativeReadOperation.CHAPTER)

    fun requiresDirectoryChapter(chapter: SourceChapter): Boolean = hasDirectoryChapters()

    /** Select only the closed author route or an existing finite protected Home collision. */
    fun nativeSearchOperation(request: SourceSearchRequest): SourcePolicyNativeReadOperation? {
        if (request.kind == org.tsuyomi.shared.sourcecontract.SourceSearchKind.AUTHOR && hasNative(SourcePolicyNativeReadOperation.SEARCH_AUTHOR))
            return SourcePolicyNativeReadOperation.SEARCH_AUTHOR
        val value = trimSourcePolicySearchValue(request.value)
        return SourcePolicyNativeReadOperation.SEARCH.takeIf {
            native.any { it.first.operation == SourcePolicyNativeReadOperation.SEARCH && request.kind in it.first.searchKinds && it.first.searchValue == value }
        }
    }

    /** Null means neither a native author query nor a finite protected Home collision. */
    suspend fun beginSearch(request: SourceSearchRequest, descriptor: SourceSearchDescriptor, lease: SourceReadLease,
        admission: suspend (SourceReadLease) -> Unit): SourcePolicySearchTraversal? {
        descriptor.validate(request)
        require(request.sourceId == sourceId && lease.sourceId == sourceId)
        val operation = nativeSearchOperation(request) ?: return null
        if (operation == SourcePolicyNativeReadOperation.SEARCH_AUTHOR) {
            require(request.authorId != null && request.filters.all { (id, value) ->
                descriptor.filters.singleOrNull { it.id == id }?.defaultValue == value
            })
        }
        require(request.cursor == null) { "Native search continuation requires a retained admitted lineage" }
        admission(lease)
        val captured = request.copy(filters = java.util.Collections.unmodifiableMap(request.filters.toMap()))
        val selections = if (operation == SourcePolicyNativeReadOperation.SEARCH_AUTHOR) emptyMap() else
            descriptor.filters.associate { filter -> filter.id to (captured.filters[filter.id] ?: filter.defaultValue) }
        native.filter { it.first.operation == operation && (operation != SourcePolicyNativeReadOperation.SEARCH || it.first.searchValue == trimSourcePolicySearchValue(request.value)) }.forEach { (route, _) ->
            route.read.uris().flatMap { it.values() }.filterIsInstance<SourcePolicyValue.FilterValue>().forEach { filter ->
                require(descriptor.filters.singleOrNull { it.id == filter.id }?.defaultValue == filter.defaultValue)
            }
        }
        return SourcePolicySearchTraversal(this, captured, java.util.Collections.unmodifiableMap(selections), lease, admission)
    }

    suspend fun searchContext(traversal: SourcePolicySearchTraversal, built: SourceNetworkRequest,
        lease: SourceReadLease): ProtectedSourceRequestContext {
        admitSearch(traversal, lease)
        require(!traversal.published) { "Search page was already published" }
        val operation = requireNotNull(nativeSearchOperation(traversal.request))
        val context = requireNotNull(matchBuilt(operation, built,
            mapOf(SourcePolicyBindingName.PAGE to traversal.page.toString(), SourcePolicyBindingName.AUTHOR_ID to traversal.request.authorId),
            traversal.selections, traversal.request))
        traversal.context = context
        return context
    }

    /** Only an independently admitted exact page observation may mint the next opaque cursor → ordinal association. */
    suspend fun observeSearchPage(traversal: SourcePolicySearchTraversal, page: SourceSearchPage,
        response: SourceNetworkResponse, lease: SourceReadLease) {
        admitSearch(traversal, lease)
        require(!traversal.published && page.sourceId == sourceId && page.requestId == traversal.request.requestId)
        val context = requireNotNull(traversal.context)
        require(response.cacheState == org.tsuyomi.shared.sourcecontract.NetworkCacheState.BYPASSED && response.status in 200..299 &&
            response.finalUrl == (context.redirects.lastOrNull() ?: context.request.url))
        page.nextCursor?.let { cursor ->
            require(page.items.isNotEmpty() && cursor != traversal.request.cursor && traversal.cursors.add(cursor))
        }
        traversal.nextCursor = page.nextCursor
        traversal.published = true
        admitSearch(traversal, lease)
    }

    suspend fun continueSearch(traversal: SourcePolicySearchTraversal, request: SourceSearchRequest, lease: SourceReadLease) {
        admitSearch(traversal, lease)
        require(traversal.published && request.cursor != null && request.cursor == traversal.nextCursor)
        require(request.copy(requestId = traversal.request.requestId, cursor = traversal.request.cursor) == traversal.request)
        require(traversal.page < 1_000_000_000)
        traversal.page += 1
        traversal.request = request.copy(filters = traversal.request.filters)
        traversal.nextCursor = null; traversal.published = false; traversal.context = null
    }

    suspend fun admitSearch(traversal: SourcePolicySearchTraversal, lease: SourceReadLease) {
        if (traversal.owner !== this || !traversal.lease.sameAuthority(lease)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        traversal.admission(traversal.lease); traversal.admission(lease)
    }

    /** Retain exact admitted same-book members from a host-verified persistent directory proof bound to [lease]. */
    suspend fun admitPersistedDirectoryProof(bookId: String, directory: SourceDirectory, lease: SourceReadLease,
        grantedOrigins: Set<HttpsOrigin> = chapterOrigins,
        admission: suspend (SourceReadLease) -> Unit): SourcePolicyDirectoryEvidence {
        admission(lease)
        require(lease.sourceId == sourceId && directory.bookIdentity == BookIdentity.Remote(requireNotNull(sourceId), bookId))
        require(directory.chapters.size <= 20_000)
        val allowed = chapterOrigins.filterTo(mutableSetOf()) { routeOrigin ->
            grantedOrigins.any { it.canonical == routeOrigin.canonical }
        }
        val chapters = LinkedHashMap<String, String>(directory.chapters.size)
        for (chapter in directory.chapters) {
            SourceSearchJsonCodec.admitUrl(chapter.url, allowed)
            require(chapters.put(chapter.chapterId, chapter.url) == null)
        }
        admission(lease)
        return SourcePolicyDirectoryEvidence(this, bookId, java.util.Collections.unmodifiableMap(chapters), directory.complete, lease, admission, liveNetwork = false)
    }

    /** Retain exact admitted same-book members for reading and the parser's completeness for History. */
    suspend fun admitDirectory(bookId: String, directory: SourceDirectory, context: ProtectedSourceRequestContext,
        response: SourceNetworkResponse, lease: SourceReadLease,
        grantedOrigins: Set<HttpsOrigin> = chapterOrigins,
        admission: suspend (SourceReadLease) -> Unit): SourcePolicyDirectoryEvidence {
        admission(lease)
        require(lease.sourceId == sourceId && directory.bookIdentity == BookIdentity.Remote(requireNotNull(sourceId), bookId))
        val route = native.singleOrNull { it.first.operation == SourcePolicyNativeReadOperation.DIRECTORY && it.second.initial === context.rule.initial }
        requireNotNull(route)
        require(response.cacheState == org.tsuyomi.shared.sourcecontract.NetworkCacheState.BYPASSED && response.status in 200..299 && response.status != 206 &&
            response.finalUrl == (context.redirects.lastOrNull() ?: context.request.url))
        require(directory.chapters.size <= 20_000)
        // Parse each URL once against the intersection of the grant and signed routes.
        val allowed = chapterOrigins.filterTo(mutableSetOf()) { routeOrigin ->
            grantedOrigins.any { it.canonical == routeOrigin.canonical }
        }
        val chapters = LinkedHashMap<String, String>(directory.chapters.size)
        for (chapter in directory.chapters) {
            SourceSearchJsonCodec.admitUrl(chapter.url, allowed)
            require(chapters.put(chapter.chapterId, chapter.url) == null)
        }
        admission(lease)
        return SourcePolicyDirectoryEvidence(this, bookId, java.util.Collections.unmodifiableMap(chapters), directory.complete, lease, admission, liveNetwork = true)
    }

    /** History identifies content; only the retained original-book member supplies its transport URL. */
    suspend fun matchesDirectoryHistoryChapter(bookId: String, history: SourceHistoryChapterV1, chapter: SourceChapter,
        evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease): Boolean {
        admitHistoryDirectory(evidence, lease)
        if (history.chapterId != chapter.chapterId || evidence.bookId != bookId || evidence.chapters[chapter.chapterId] != chapter.url) return false
        val matches = history.canonicalUrl == chapter.url
        admitDirectoryChapter(evidence, lease)
        return matches
    }

    /** Absence is evidence only in this owner's independently admitted complete original-book directory. */
    suspend fun admitHistoryChapterAbsence(bookId: String, history: SourceHistoryChapterV1, directory: SourceDirectory,
        evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease) {
        admitHistoryDirectory(evidence, lease)
        if (!directory.complete) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        if (evidence.bookId != bookId || lease.sourceId != sourceId ||
            directory.bookIdentity.sourceId != sourceId || directory.bookIdentity.remoteBookId != bookId ||
            directory.chapters.size != evidence.chapters.size || evidence.chapters.containsKey(history.chapterId))
            throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        val suppliedIds = HashSet<String>(directory.chapters.size)
        for (chapter in directory.chapters) {
            if (chapter.chapterId == history.chapterId || !suppliedIds.add(chapter.chapterId) ||
                evidence.chapters[chapter.chapterId] != chapter.url)
                throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        }
        admitDirectoryChapter(evidence, lease)
    }

    private suspend fun admitHistoryDirectory(evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease) {
        admitDirectoryChapter(evidence, lease)
        if (!evidence.liveNetwork) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        // A range-only directory is presentable, but does not prove exact-ID absence for import.
        if (!evidence.complete || evidence.chapters.isEmpty()) throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
    }

    /** Exact captured chapter membership plus the same live package/grant/credential/owner authority. */
    suspend fun directoryChapterContext(bookId: String, chapter: SourceChapter, built: SourceNetworkRequest,
        evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease): ProtectedSourceRequestContext {
        admitDirectoryChapter(evidence, lease)
        if (evidence.bookId != bookId || evidence.chapters[chapter.chapterId] != chapter.url)
            throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        require(built.url == chapter.url && built.cache == NetworkCacheMode.NETWORK_ONLY && built.semanticCacheKey == null)
        val uri = URI(built.url)
        val route = native.singleOrNull { it.first.operation == SourcePolicyNativeReadOperation.CHAPTER &&
            it.first.read.destination.origin.canonical == httpsOrigin(uri).canonical && it.first.read.method == built.method }
            ?: throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        require(built.decode == route.first.read.decode)
        built.referrerUrl?.let { require(httpsOrigin(URI(it)) == httpsOrigin(uri)) }
        val rule = ProtectedSourceReadRule("chapter.read", exactSurface(uri), emptyList(), built.referrerUrl?.let { exactSurface(URI(it)) },
            built.headers.entries.singleOrNull { it.key.equals("Accept", true) }?.value, method = built.method,
            contentType = built.headers.entries.singleOrNull { it.key.equals("Content-Type", true) }?.value)
        val context = ProtectedSourceRequestContext(rule, built, emptyList())
        evidence.contexts[chapter.chapterId] = context
        evidence.admission(lease)
        return context
    }

    /** Header-only book/content expansion. Unreserved canonical routes retain ordinary admission. */
    suspend fun mediaReferrerContext(bookId: String, chapter: SourceChapter?, referrer: String,
        lease: SourceReadLease, evidence: SourcePolicyDirectoryEvidence?): ProtectedSourceRequestContext? {
        val uri = URI(referrer)
        if (chapter != null) {
            val captured = evidence ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
            admitDirectoryChapter(captured, lease)
            require(captured.bookId == bookId && captured.chapters[chapter.chapterId] == chapter.url && chapter.url == referrer)
            return captured.contexts[chapter.chapterId] ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE)
        }
        if (surfaces.none { it.matches(uri) }) return null
        val inputs = mapOf(SourcePolicyBindingName.BOOK_ID to bookId)
        for ((route, rule) in native) {
            if (chapter == null) {
                if (route.operation != SourcePolicyNativeReadOperation.DETAIL && route.operation != SourcePolicyNativeReadOperation.DIRECTORY) continue
            } else if (route.operation != SourcePolicyNativeReadOperation.CHAPTER) continue
            val context = try { route.read.context(rule, inputs, emptyMap()) } catch (_: IllegalArgumentException) { continue }
            if (context.request.url != referrer) continue
            return context
        }
        throw SourceProjectionException(SourceFailureCodeV1.INVALID_INPUT)
    }

    /** Recheck the opaque proof before EVERY transport hop and before Reader publication. */
    suspend fun admitDirectoryChapter(evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease) {
        if (evidence.owner !== this || !evidence.lease.sameAuthority(lease)) throw SourceProjectionException(SourceFailureCodeV1.CANCELLED)
        evidence.admission(evidence.lease); evidence.admission(lease)
    }

    /** Admit transport custody before classification, including complete same-target HTTP failures. */
    suspend fun admitDirectoryChapterResponse(evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease,
        context: ProtectedSourceRequestContext, response: SourceNetworkResponse) {
        admitDirectoryChapter(evidence, lease)
        val entry = evidence.chapters.entries.singleOrNull { it.value == context.request.url }
        requireNotNull(entry)
        require(evidence.contexts[entry.key] === context)
        require(response.cacheState == org.tsuyomi.shared.sourcecontract.NetworkCacheState.BYPASSED &&
            response.finalUrl == entry.value)
        admitDirectoryChapter(evidence, lease)
    }

    /** Classification may explain an error, but cannot turn a non-2xx response into chapter content. */
    suspend fun admitDirectoryChapterContent(evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease,
        context: ProtectedSourceRequestContext, response: SourceNetworkResponse) {
        admitDirectoryChapterResponse(evidence, lease, context, response)
        SourceProjectionJsonCodec.httpFailure(response.status)?.let { throw SourceProjectionException(it) }
    }

}

private fun SourcePolicyRequest.rule(operation: String, observeRedirect: Boolean = false): ProtectedSourceReadRule {
    require(headers.isEmpty())
    return ProtectedSourceReadRule(operation, destination.surface(), redirects.map { it.surface() }, referrer?.surface(), accept, observeRedirect, method)
}
internal inline fun SourcePolicyRequest.forEachUri(action: (SourcePolicyUri) -> Unit) {
    action(destination)
    referrer?.let(action)
    redirects.forEach(action)
}

private fun SourcePolicyRequest.uris(): List<SourcePolicyUri> = buildList { forEachUri { add(it) } }
private fun SourcePolicyUri.values(): List<SourcePolicyValue> = path.flatMap {
    if (it is SourcePolicyValue.Template) it.parts else listOf(it)
} + query.map { it.value }
private fun SourcePolicyRequest.context(rule: ProtectedSourceReadRule, inputs: Map<SourcePolicyBindingName, String?>,
    selections: Map<String, String>, multipartBoundary: String? = null): ProtectedSourceRequestContext {
    val request = expandNative(inputs, selections, multipartBoundary)
    val contentType = request.headers["Content-Type"]
    val exactRule = if (contentType == null) rule else ProtectedSourceReadRule(rule.operation, rule.initial, rule.redirects,
        rule.referrer, rule.accept, rule.observeRedirect, rule.method, contentType)
    return ProtectedSourceRequestContext(exactRule, request, redirects.map { it.expand(inputs, selections) })
}
private fun SourcePolicyUri.surface() = ProtectedSourceSurface(origin, path.map {
    when (it) { is SourcePolicyValue.Literal -> it.value; is SourcePolicyValue.Binding, is SourcePolicyValue.FilterValue,
        is SourcePolicyValue.Template -> null }
})
private fun SourcePolicyQueryEncoding.charset(): Charset = Charset.forName(when (this) {
    SourcePolicyQueryEncoding.UTF8 -> "UTF-8"; SourcePolicyQueryEncoding.GB18030 -> "GB18030"; SourcePolicyQueryEncoding.BIG5_HKSCS -> "Big5-HKSCS"
})
internal fun SourcePolicyUri.expand(inputs: Map<SourcePolicyBindingName, String?>, selections: Map<String, String> = emptyMap()): String {
    fun value(part: SourcePolicyValue, segment: Boolean): String {
        val raw = when (part) {
            is SourcePolicyValue.Literal -> part.value
            is SourcePolicyValue.FilterValue -> (selections[part.id] ?: part.defaultValue).also { selected ->
                require(selected.length in 1..64 && selected.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._-" })
            }
            is SourcePolicyValue.Binding -> requireNotNull(inputs[part.name]).also {
                if (part.type == SourcePolicyBindingType.POSITIVE_INTEGER) require(it.matches(Regex("[1-9][0-9]{0,9}")) && it.toLong() <= 1_000_000_000)
                if (part.type == SourcePolicyBindingType.ACTION) require(it == "add" || it == "remove")
            }
            is SourcePolicyValue.Template -> {
                require(segment)
                part.parts.joinToString("") { value(it, false) }
            }
        }
        SourceProjectionJsonCodec.text(raw, 1024, bytes = true)
        if (segment) require(raw != "." && raw != ".." && raw.none { it in "/\\?#%" })
        return raw
    }
    val base = origin.canonical + "/" + path.joinToString("/") { part ->
        value(part, true).encodeToByteArray().joinToString("") { byte ->
            val c = byte.toInt() and 255
            if (c in 65..90 || c in 97..122 || c in 48..57 || c == 45 || c == 46 || c == 95 || c == 126) c.toChar().toString() else "%%%02X".format(c)
        }
    }
    val charset = queryEncoding.charset()
    fun encode(raw: String): String {
        charset.newEncoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).encode(CharBuffer.wrap(raw))
        return URLEncoder.encode(raw, charset.name())
    }
    var rawBytes = 0
    val encoded = query.mapNotNull { field ->
        val binding = field.value as? SourcePolicyValue.Binding
        if (field.presence == SourcePolicyPresence.WHEN_PRESENT && binding?.name == SourcePolicyBindingName.CURSOR && inputs[binding.name] == null) null
        else {
            val raw = value(field.value, false); rawBytes += field.name.encodeToByteArray().size + raw.encodeToByteArray().size
            require(rawBytes <= 64 * 1024); "${encode(field.name)}=${encode(raw)}"
        }
    }.joinToString("&")
    require(encoded.encodeToByteArray().size <= 64 * 1024)
    return if (encoded.isEmpty()) base else "$base?$encoded"
}

/** Host-only proof. Its captured lease callback retires evidence with its client/owner; no JS-visible DTO. */
internal class SourcePolicyDirectoryEvidence internal constructor(
    internal val owner: SourcePolicyReadExecution,
    internal val bookId: String,
    internal val chapters: Map<String, String>,
    internal val complete: Boolean,
    internal val lease: SourceReadLease,
    internal val admission: suspend (SourceReadLease) -> Unit,
    internal val liveNetwork: Boolean = true,
    internal val contexts: MutableMap<String, ProtectedSourceRequestContext> = mutableMapOf(),
) { override fun toString(): String = "SourcePolicyDirectoryEvidence(redacted)" }

private fun httpsOrigin(uri: URI) = org.tsuyomi.shared.sourcecontract.HttpsOrigin(
    "https://${uri.host}${if (uri.port == -1 || uri.port == 443) "" else ":${uri.port}"}")

internal fun exactSurface(uri: URI): ProtectedSourceSurface = ProtectedSourceSurface(httpsOrigin(uri),
    if (uri.path.isNullOrEmpty() || uri.path == "/") emptyList() else uri.path.removePrefix("/").split('/'))

/** Opaque host lineage, retained only by its client. Calls are serialized by the existing search owner. */
internal class SourcePolicySearchTraversal internal constructor(
    internal val owner: SourcePolicyReadExecution,
    internal var request: SourceSearchRequest,
    internal val selections: Map<String, String>,
    internal val lease: SourceReadLease,
    internal val admission: suspend (SourceReadLease) -> Unit,
    // Shared only by serialized continuation attempts; retryable failures precede page observation.
    internal val cursors: MutableSet<String> = mutableSetOf(),
) {
    internal var page = 1
    internal var nextCursor: String? = null
    internal var published = false
    internal var context: ProtectedSourceRequestContext? = null
    /** A failed physical page cannot consume the last admitted page's cursor or ordinal. */
    internal fun forkContinuation(): SourcePolicySearchTraversal =
        SourcePolicySearchTraversal(owner, request, selections, lease, admission, cursors).also { attempt ->
            attempt.page = page
            attempt.nextCursor = nextCursor
            attempt.published = published
        }
    override fun toString(): String = "SourcePolicySearchTraversal(redacted)"
}

/** ECMAScript String.trim, preserving raw query identity separately for the producer cursor binding. */
internal fun trimSourcePolicySearchValue(value: String): String = value.trim { char ->
    char in '\u0009'..'\u000D' || char == '\u0020' || char == '\u00A0' || char == '\u1680' ||
        char in '\u2000'..'\u200A' || char == '\u2028' || char == '\u2029' || char == '\u202F' ||
        char == '\u205F' || char == '\u3000' || char == '\uFEFF'
}

/** Use for host browser/media grants too; this grants NO protected operation execution. */
fun sourcePolicyProtectedSurfaces(policy: SourcePolicyV1?): List<ProtectedSourceSurface> = SourcePolicyReadExecution(policy).surfaces

/** Exact same-origin read-only ROOT header reuse; reserved egress surfaces remain denied. */
fun sourcePolicyProtectedRootReferrers(policy: SourcePolicyV1?): Set<String> = SourcePolicyReadExecution(policy).rootReferrers
