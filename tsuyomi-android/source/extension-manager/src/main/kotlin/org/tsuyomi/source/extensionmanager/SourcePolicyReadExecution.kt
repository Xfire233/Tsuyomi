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
    private val directoryNativeOrigin = native.singleOrNull { it.first.directoryChapterFamily == "esjzone" }?.first?.read?.destination?.origin?.canonical
    private val externalDirectoryChapters = native.any { it.first.directoryChapterFamily == "wenku8" }
    private val responseRules = java.util.IdentityHashMap<ProtectedSourceReadRule, SourcePolicyRequest>().apply {
        reads.forEach { (name, read) -> put(requireNotNull(rules[name]), read) }
        native.forEach { (route, rule) -> put(rule, route.read) }
    }

    /** Response custody selects only this executor's retained authenticated rule identity. */
    fun publicResponseRule(context: ProtectedSourceRequestContext?): SourcePolicyRequest? {
        if (context == null) return null
        return responseRules[context.rule] ?: throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
    }

    val homeFilterDefaults: Map<String, String> = java.util.Collections.unmodifiableMap(buildMap {
        native.filter { it.first.operation == SourcePolicyNativeReadOperation.HOME }.forEach { (route, _) ->
            route.filters.forEach { require(put(it.id, it.defaultValue)?.let { prior -> prior == it.defaultValue } != false) }
            route.read.uris().flatMap { it.values() }.filterIsInstance<SourcePolicyValue.FilterValue>().forEach {
                require(put(it.id, it.defaultValue)?.let { prior -> prior == it.defaultValue } != false)
            }
        }
    })
    val grantedRules = rules.values.toList() + native.map { it.second }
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
        fun reserve(read: SourcePolicyRequest) {
            add(read.destination.surface()); read.referrer?.let { add(it.surface()) }; read.redirects.forEach { add(it.surface()) }
        }
        reads.values.forEach(::reserve); native.forEach { reserve(it.first.read) }
        listOfNotNull(policy?.favorites?.add, policy?.favorites?.remove).forEach { sequence ->
            reserve(sequence.stateRead); reserve(sequence.verifyRead); reserve(sequence.mutate); sequence.preflight?.let { reserve(it.request) }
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
            if (route.directoryChapter) return@mapNotNull null // No ordinary host/producer map may expand external identity.
            if (route.operation == SourcePolicyNativeReadOperation.SEARCH && (search == null || search.kind !in route.searchKinds ||
                    trimSourcePolicySearchValue(search.value) != route.searchValue)) return@mapNotNull null
            if (route.operation == SourcePolicyNativeReadOperation.SEARCH_AUTHOR && (search == null || search.kind != org.tsuyomi.shared.sourcecontract.SourceSearchKind.AUTHOR ||
                    search.sourceId != sourceId || search.authorId == null || inputs[SourcePolicyBindingName.AUTHOR_ID] != search.authorId)) return@mapNotNull null
            if (route.filters.any { (selections[it.id] ?: it.defaultValue) != it.value }) return@mapNotNull null
            val consumed = route.filters.map { it.id }.toMutableSet()
            route.read.uris().forEach { uri -> uri.values().filterIsInstance<SourcePolicyValue.FilterValue>().forEach { consumed.add(it.id) } }
            if (!consumed.containsAll(selections.keys)) return@mapNotNull null
            val context = try { route.read.context(rule, inputs, selections) } catch (_: IllegalArgumentException) { return@mapNotNull null }
            val canonicalHeaders = when {
                built.headers.isEmpty() -> emptyMap()
                built.headers.size == 1 && built.headers.keys.single().equals("Accept", ignoreCase = true) -> mapOf("Accept" to built.headers.values.single())
                else -> return@mapNotNull null
            }
            context.takeIf { it.request == built.copy(headers = canonicalHeaders) }
        }
        if (matches.size != 1) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        return matches.single()
    }

    fun hasNative(operation: SourcePolicyNativeReadOperation): Boolean = native.any { it.first.operation == operation }

    fun hasDirectoryChapters(): Boolean = native.any { it.first.directoryChapter }

    fun requiresDirectoryChapter(chapter: SourceChapter): Boolean = directoryNativeOrigin != null ||
        externalDirectoryChapters && SourcePolicyWenku8.isExternal(chapter.url, chapter.chapterId)

    private fun directoryTarget(chapterUrl: String, bookId: String, chapterId: String): SourcePolicyDirectoryTarget =
        if (SourcePolicyWenku8.isExternal(chapterUrl, chapterId)) SourcePolicyWenku8.extract(chapterUrl, chapterId)
        else {
            val match = requireNotNull(directoryNativeChapterUrl.matchEntire(chapterUrl))
            require(chapterId == match.groupValues[3])
            SourcePolicyDirectoryTarget(match.groupValues[1], mapOf(SourcePolicyBindingName.BOOK_ID to bookId,
                SourcePolicyBindingName.DIRECTORY_BOOK_ID to match.groupValues[2], SourcePolicyBindingName.CHAPTER_ID to chapterId))
        }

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

    /**
     * Called only after an independently executed complete DIRECTORY GET and same-book parser admission.
     * The context/response must be the actual native transport observation, not a parser-built URL.
     * Keep only validated membership and opaque live authority: never HTML, response headers or credentials.
     */
    suspend fun admitDirectory(bookId: String, directory: SourceDirectory, context: ProtectedSourceRequestContext,
        response: SourceNetworkResponse, lease: SourceReadLease,
        admission: suspend (SourceReadLease) -> Unit): SourcePolicyDirectoryEvidence {
        admission(lease)
        require(lease.sourceId == sourceId && directory.bookIdentity == BookIdentity.Remote(requireNotNull(sourceId), bookId))
        val route = native.singleOrNull { it.first.operation == SourcePolicyNativeReadOperation.DIRECTORY && it.second === context.rule }
        requireNotNull(route) { "Directory lacks independent native transport authority" }
        val expected = route.first.read.context(route.second, mapOf(SourcePolicyBindingName.BOOK_ID to bookId), emptyMap())
        require(context.request == expected.request && context.redirects == expected.redirects)
        require(route.first.read.redirects.all { uri -> uri.values().any { it is SourcePolicyValue.Binding && it.name == SourcePolicyBindingName.BOOK_ID } })
        require(response.cacheState == org.tsuyomi.shared.sourcecontract.NetworkCacheState.BYPASSED && response.status in 200..299 &&
            response.finalUrl == (context.redirects.lastOrNull() ?: context.request.url))
        require(directory.chapters.size <= 20_000)
        val observed = SourcePolicyDirectoryLinks.chapterUrls(requireNotNull(response.text), response.finalUrl, bookId, directoryNativeOrigin)
        val parsed = linkedSetOf<String>()
        val chapters = directory.chapters.associate { chapter ->
            if (requiresDirectoryChapter(chapter)) {
                val target = directoryTarget(chapter.url, bookId, chapter.chapterId)
                require(native.count { it.first.directoryChapter && it.first.read.destination.origin.canonical == target.origin } == 1)
                require(parsed.add(chapter.url)) { "Duplicate directory chapter URL" }
            } else chapterInputs(chapter.url, bookId, chapter.chapterId)
            chapter.chapterId to chapter.url
        }
        require(chapters.size == directory.chapters.size)
        require(parsed == observed) { "Producer directory does not equal independently observed chapterList links" }
        admission(lease)
        return SourcePolicyDirectoryEvidence(this, bookId, java.util.Collections.unmodifiableMap(chapters), lease, admission)
    }

    /** History identifies content; only the retained original-book member supplies its transport URL. */
    suspend fun matchesDirectoryHistoryChapter(bookId: String, history: SourceHistoryChapterV1, chapter: SourceChapter,
        evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease): Boolean {
        admitDirectoryChapter(evidence, lease)
        if (history.chapterId != chapter.chapterId || evidence.bookId != bookId || evidence.chapters[chapter.chapterId] != chapter.url) return false
        val matches = if (directoryNativeOrigin != null && !SourcePolicyWenku8.isExternal(chapter.url, chapter.chapterId)) {
            try {
                directoryTarget(history.canonicalUrl, bookId, history.chapterId).origin == directoryNativeOrigin &&
                    directoryTarget(chapter.url, bookId, chapter.chapterId).origin == directoryNativeOrigin
            } catch (_: IllegalArgumentException) { false }
        } else history.canonicalUrl == chapter.url
        admitDirectoryChapter(evidence, lease)
        return matches
    }

    /** Absence is evidence only in this owner's independently admitted complete original-book directory. */
    suspend fun admitHistoryChapterAbsence(bookId: String, history: SourceHistoryChapterV1, directory: SourceDirectory,
        evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease) {
        admitDirectoryChapter(evidence, lease)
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

    /** Exact captured chapter membership plus the same live package/grant/credential/owner authority. */
    suspend fun directoryChapterContext(bookId: String, chapter: SourceChapter, built: SourceNetworkRequest,
        evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease): ProtectedSourceRequestContext {
        admitDirectoryChapter(evidence, lease)
        if (evidence.bookId != bookId || evidence.chapters[chapter.chapterId] != chapter.url)
            throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        val target = try { directoryTarget(chapter.url, bookId, chapter.chapterId) }
            catch (_: IllegalArgumentException) { throw SourceProjectionException(SourceFailureCodeV1.MALFORMED) }
        val route = native.singleOrNull { it.first.directoryChapter && it.first.read.destination.origin.canonical == target.origin }
            ?: throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        val context = route.first.read.context(route.second, target.inputs, emptyMap())
        val headers = if (built.headers.size == 1 && built.headers.keys.single().equals("Accept", ignoreCase = true))
            mapOf("Accept" to built.headers.values.single()) else built.headers
        if (context.request != built.copy(headers = headers)) throw SourceProjectionException(SourceFailureCodeV1.MALFORMED)
        evidence.admission(lease)
        return context
    }

    /** Header-only book/content expansion. Unreserved canonical routes retain ordinary admission. */
    suspend fun mediaReferrerContext(bookId: String, chapter: SourceChapter?, referrer: String,
        lease: SourceReadLease, evidence: SourcePolicyDirectoryEvidence?): ProtectedSourceRequestContext? {
        val uri = URI(referrer)
        if (surfaces.none { it.matches(uri) }) return null
        val inputs = if (chapter == null) mapOf(SourcePolicyBindingName.BOOK_ID to bookId)
            else if (requiresDirectoryChapter(chapter)) directoryTarget(chapter.url, bookId, chapter.chapterId).inputs
            else chapterInputs(chapter.url, bookId, chapter.chapterId)
        for ((route, rule) in native) {
            if (chapter == null) {
                if (route.operation != SourcePolicyNativeReadOperation.DETAIL && route.operation != SourcePolicyNativeReadOperation.DIRECTORY) continue
            } else if (route.operation != SourcePolicyNativeReadOperation.CHAPTER) continue
            val context = try { route.read.context(rule, inputs, emptyMap()) } catch (_: IllegalArgumentException) { continue }
            if (context.request.url != referrer) continue
            if (route.directoryChapter) return directoryChapterContext(bookId, requireNotNull(chapter), context.request,
                evidence ?: throw SourceProjectionException(SourceFailureCodeV1.INCOMPLETE), lease)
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
        val target = directoryTarget(entry.value, evidence.bookId, entry.key)
        val route = native.singleOrNull { it.first.directoryChapter && it.second === context.rule }
        requireNotNull(route)
        val expected = route.first.read.context(route.second, target.inputs, emptyMap())
        require(context.request == expected.request && context.redirects.isEmpty())
        require(response.cacheState == org.tsuyomi.shared.sourcecontract.NetworkCacheState.BYPASSED &&
            response.finalUrl == entry.value && (route.first.read.decode == org.tsuyomi.shared.sourcecontract.DecodeMode.AUTO ||
                response.decodeUsed == route.first.read.decode))
        admitDirectoryChapter(evidence, lease)
    }

    /** Classification may explain an error, but cannot turn a non-2xx response into chapter content. */
    suspend fun admitDirectoryChapterContent(evidence: SourcePolicyDirectoryEvidence, lease: SourceReadLease,
        context: ProtectedSourceRequestContext, response: SourceNetworkResponse) {
        admitDirectoryChapterResponse(evidence, lease, context, response)
        SourceProjectionJsonCodec.httpFailure(response.status)?.let { throw SourceProjectionException(it) }
    }

    /** Inverse PAGE extraction is from a captured admitted chapter URL, never a producer request. */
    fun chapterInputs(chapterUrl: String, bookId: String, chapterId: String): Map<SourcePolicyBindingName, String?> {
        val fixed = mapOf(SourcePolicyBindingName.BOOK_ID to bookId, SourcePolicyBindingName.CHAPTER_ID to chapterId)
        val uri = URI(chapterUrl)
        val candidates = native.filter { it.first.operation == SourcePolicyNativeReadOperation.CHAPTER && !it.first.directoryChapter }.mapNotNull { (route, _) ->
            try {
                val values = mutableListOf<String>()
                val segments = uri.path.removePrefix("/").split('/')
                route.read.destination.path.forEachIndexed { index, value ->
                    val segment = segments.getOrElse(index) { error("Missing page") }
                    when (value) {
                        is SourcePolicyValue.Binding -> if (value.name == SourcePolicyBindingName.PAGE) values.add(segment)
                        is SourcePolicyValue.Template -> {
                            val pageParts = value.parts.withIndex().filter { it.value is SourcePolicyValue.Binding &&
                                (it.value as SourcePolicyValue.Binding).name == SourcePolicyBindingName.PAGE }
                            if (pageParts.isNotEmpty()) {
                                require(pageParts.size == 1 && value.parts.withIndex().all { it.index == pageParts.single().index ||
                                    it.value is SourcePolicyValue.Literal })
                                val prefix = value.parts.take(pageParts.single().index).joinToString("") { (it as SourcePolicyValue.Literal).value }
                                val suffix = value.parts.drop(pageParts.single().index + 1).joinToString("") { (it as SourcePolicyValue.Literal).value }
                                require(segment.startsWith(prefix) && segment.endsWith(suffix) && segment.length > prefix.length + suffix.length)
                                values.add(segment.substring(prefix.length, segment.length - suffix.length))
                            }
                        }
                        else -> Unit
                    }
                }
                val query = linkedMapOf<String, String>()
                uri.rawQuery?.split('&')?.forEach { pair ->
                    val separator = pair.indexOf('='); require(separator > 0)
                    val charset = route.read.destination.queryEncoding.charset()
                    val key = URLDecoder.decode(pair.substring(0, separator), charset.name())
                    require(key !in query); query[key] = URLDecoder.decode(pair.substring(separator + 1), charset.name())
                }
                route.read.destination.query.forEach { field ->
                    val value = field.value
                    if (value is SourcePolicyValue.Binding && value.name == SourcePolicyBindingName.PAGE) values.add(requireNotNull(query[field.name]))
                }
                require(values.isEmpty() || values.toSet().size == 1)
                val captured = fixed + (SourcePolicyBindingName.PAGE to values.firstOrNull())
                if (route.read.destination.expand(captured, emptyMap()) == chapterUrl) captured else null
            } catch (_: IllegalArgumentException) { null } catch (_: IllegalStateException) { null }
        }
        require(candidates.size == 1) { "Unadmitted chapter URL" }
        return candidates.single()
    }
}

private fun SourcePolicyRequest.rule(operation: String, observeRedirect: Boolean = false): ProtectedSourceReadRule {
    require(method == NetworkMethod.GET && body == null && headers.isEmpty())
    return ProtectedSourceReadRule(operation, destination.surface(), redirects.map { it.surface() }, referrer?.surface(), accept, observeRedirect)
}
private fun SourcePolicyRequest.uris(): List<SourcePolicyUri> = listOf(destination) + listOfNotNull(referrer) + redirects
private fun SourcePolicyUri.values(): List<SourcePolicyValue> = path.flatMap {
    if (it is SourcePolicyValue.Template) it.parts else listOf(it)
} + query.map { it.value }
private fun SourcePolicyRequest.context(rule: ProtectedSourceReadRule, inputs: Map<SourcePolicyBindingName, String?>,
    selections: Map<String, String>): ProtectedSourceRequestContext {
    val request = SourceNetworkRequest(url = destination.expand(inputs, selections), method = NetworkMethod.GET,
        headers = accept?.let { mapOf("Accept" to it) }.orEmpty(), decode = decode, cache = NetworkCacheMode.NETWORK_ONLY, referrerUrl = referrer?.expand(inputs, selections))
    return ProtectedSourceRequestContext(rule, request, redirects.map { it.expand(inputs, selections) })
}
private fun SourcePolicyUri.surface() = ProtectedSourceSurface(origin, path.map {
    when (it) { is SourcePolicyValue.Literal -> it.value; is SourcePolicyValue.Binding, is SourcePolicyValue.FilterValue,
        is SourcePolicyValue.Template -> null; is SourcePolicyValue.Secret -> error("Secret path") }
})
private fun SourcePolicyQueryEncoding.charset(): Charset = Charset.forName(when (this) {
    SourcePolicyQueryEncoding.UTF8 -> "UTF-8"; SourcePolicyQueryEncoding.GB18030 -> "GB18030"; SourcePolicyQueryEncoding.BIG5_HKSCS -> "Big5-HKSCS"
})
private fun SourcePolicyUri.expand(inputs: Map<SourcePolicyBindingName, String?>, selections: Map<String, String>): String {
    fun value(part: SourcePolicyValue, segment: Boolean): String {
        val raw = when (part) {
            is SourcePolicyValue.Literal -> part.value
            is SourcePolicyValue.Secret -> error("Read secret")
            is SourcePolicyValue.FilterValue -> (selections[part.id] ?: part.defaultValue).also { selected ->
                require(selected.length in 1..64 && selected.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it in "._-" })
            }
            is SourcePolicyValue.Binding -> requireNotNull(inputs[part.name]).also {
                if (part.type == SourcePolicyBindingType.POSITIVE_INTEGER) require(it.matches(Regex("[1-9][0-9]{0,9}")) && it.toLong() <= 1_000_000_000)
                when (part.name) {
                    SourcePolicyBindingName.DIRECTORY_GROUP -> require(it.length in 1..6 && it.all { char -> char in '0'..'9' })
                    SourcePolicyBindingName.DIRECTORY_BOOK_ID, SourcePolicyBindingName.DIRECTORY_CHAPTER_ID -> require(it.length in 1..20 && it.all { char -> char in '0'..'9' })
                    else -> Unit
                }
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
    internal val lease: SourceReadLease,
    internal val admission: suspend (SourceReadLease) -> Unit,
) { override fun toString(): String = "SourcePolicyDirectoryEvidence(redacted)" }

internal class SourcePolicyDirectoryTarget(val origin: String, val inputs: Map<SourcePolicyBindingName, String?>)

private val directoryNativeChapterUrl = Regex("^(https://www\\.esjzone\\.one)/forum/([0-9]{1,20})/([0-9]{1,20})\\.html$")

/** Not a URL permission: extraction is useful only AFTER independent directory membership admission. */
internal object SourcePolicyWenku8 {
    val origins = setOf("https://www.wenku8.net", "https://wenku8.net", "https://www.wenku8.cc", "https://wenku8.cc")
    private val url = Regex("^(https://(?:www\\.)?wenku8\\.(?:net|cc))/novel/([0-9]{1,6})/([0-9]{1,20})/([0-9]{1,20})\\.htm$")
    fun isExternal(chapterUrl: String, chapterId: String): Boolean = chapterId.startsWith("wenku8:") ||
        runCatching { URI(chapterUrl).host?.lowercase()?.let { it == "wenku8.net" || it == "www.wenku8.net" || it == "wenku8.cc" || it == "www.wenku8.cc" } == true }.getOrDefault(false)
    fun extract(chapterUrl: String, chapterId: String): SourcePolicyDirectoryTarget {
        require(chapterUrl.length <= 128 && chapterUrl.all { it.code in 33..126 })
        val match = requireNotNull(url.matchEntire(chapterUrl)) { "Noncanonical external chapter URL" }
        // These URLs use only encodeURIComponent's unescaped ASCII set plus ':' and '/'.
        val encoded = chapterUrl.replace(":", "%3A").replace("/", "%2F")
        require(chapterId == "wenku8:$encoded") { "External chapter identity does not equal its exact directory URL" }
        return SourcePolicyDirectoryTarget(match.groupValues[1], mapOf(SourcePolicyBindingName.DIRECTORY_GROUP to match.groupValues[2],
            SourcePolicyBindingName.DIRECTORY_BOOK_ID to match.groupValues[3], SourcePolicyBindingName.DIRECTORY_CHAPTER_ID to match.groupValues[4]))
    }
}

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
