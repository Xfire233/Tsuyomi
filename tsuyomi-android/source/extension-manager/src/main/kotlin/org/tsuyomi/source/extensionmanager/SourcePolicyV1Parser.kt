/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Collections
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.erdtman.jcs.JsonCanonicalizer
import org.tsuyomi.shared.sourcecontract.DecodeMode
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceId
import org.tsuyomi.shared.sourcecontract.SourceSearchKind

internal object SourcePolicyV1Parser {
    private val json = Json { isLenient = false; ignoreUnknownKeys = false }
    private val namePattern = Regex("^[A-Za-z0-9._~-]+$")
    private val bodyNamePattern = Regex("^[A-Za-z0-9._~-]+(?:\\[\\])?$")
    private val slotPattern = Regex("^[A-Za-z0-9._-]{1,64}$")
    private val originPattern = Regex("^https://[A-Za-z0-9.-]+(?::[0-9]{1,5})?$")
    private val minimumHost = SemanticVersion.parse("1.4.0")
    private val largeForumMinimumHost = SemanticVersion.parse("1.5.0")
    private val orderedForumMinimumHost = SemanticVersion.parse("1.6.0")
    private val uriKeys = setOf("origin", "path", "query", "queryEncoding")
    private val requestKeys = uriKeys + setOf("method", "body", "headers", "decode", "cache", "referrer", "redirects")
    private val requiredPolicyKeys = setOf("schemaVersion", "revision", "sourceId", "home", "account", "history", "favorites", "forum")
    private val optionalPolicyKeys = setOf("nativeReads", "recognizedBookUrls")
    private val bookUrlPartPattern = Regex("^[A-Za-z0-9._~-]{0,64}$")
    private val bookIdPattern = Regex("^[1-9][0-9]{0,19}$")
    private fun SourcePolicyValue.leaves(): List<SourcePolicyValue> =
        if (this is SourcePolicyValue.Template) parts else listOf(this)

    private fun safeUnicodeSegment(value: String): Boolean {
        if (value.codePointCount(0, value.length) !in 1..128 || value == "." || value == "..") return false
        var index = 0
        while (index < value.length) {
            val point = value.codePointAt(index)
            val type = Character.getType(point)
            if (!Character.isLetterOrDigit(point) && type != Character.LETTER_NUMBER.toInt() && type != Character.OTHER_NUMBER.toInt() &&
                point != '.'.code && point != '_'.code && point != '~'.code && point != '-'.code) return false
            index += Character.charCount(point)
        }
        return true
    }

    fun parse(bytes: ByteArray, manifest: HxpManifest, authenticatedPublisher: HxpPublisherIdentity.Signed?): SourcePolicyV1 = try {
        check(bytes.size <= SourcePolicyV1.MAX_BYTES)
        val text = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)).toString()
        StrictJson.validate(text, maxDepth = 16)
        val root = json.parseToJsonElement(text).objectValue()
        check(root.keys.containsAll(requiredPolicyKeys) && root.keys.all { it in requiredPolicyKeys || it in optionalPolicyKeys })
        check(root.integer("schemaVersion", 1, 1) == 1)
        check(root.integer("revision", 2, 2) == 2)
        val sourceId = SourceId(root.string("sourceId", 1, 128))
        check(sourceId == manifest.sourceId)
        check(authenticatedPublisher?.keyId == manifest.publisherKeyId)
        if (manifest.hostApiMinInclusive < minimumHost) {
            throw HxpVerificationException(HxpVerificationError.HOST_API_INCOMPATIBLE)
        }
        val admission = Admission(manifest.capabilities.network.origins)
        val home = root.nullableObject("home")?.let {
            it.keysExactly("version"); it.integer("version", 2, 2)
            check(manifest.capabilities.home.enabled)
            SourcePolicyHome()
        }
        fun read(name: String, available: Set<SourcePolicyBindingName>): SourcePolicyRead? = root.nullableObject(name)?.let {
            it.keysExactly("version", "read"); it.integer("version", 1, 1)
            SourcePolicyRead(admission.request(it.obj("read"), available))
        }
        val account = read("account", setOf(SourcePolicyBindingName.ACCOUNT_ID))
        val paged = setOf(SourcePolicyBindingName.ACCOUNT_ID, SourcePolicyBindingName.CURSOR, SourcePolicyBindingName.PAGE)
        val history = read("history", paged)
        val favorites = root.nullableObject("favorites")?.let {
            val keys = setOf("version", "topology", "read", "add", "remove")
            check(it.keys.containsAll(keys) && it.keys.all { key -> key in keys || key in setOf("nativeRouting", "writeIdentity") })
            it.integer("version", 1, 1); check(it.string("topology") == "flat")
            val legacy = manifest.capabilities.remoteLibrary
            check(!legacy.read && legacy.writeOperations.isEmpty() && legacy.policies.isEmpty())
            val writeIdentity = it["writeIdentity"]?.objectValue()?.let { identity ->
                identity.keysExactly("version", "mode"); identity.integer("version", 1, 1)
                check(identity.string("mode") == "credential-bound")
                SourcePolicyFavoriteWriteIdentity()
            }
            SourcePolicyFavorites(
                admission.request(it.obj("read"), if (writeIdentity == null) paged else paged - SourcePolicyBindingName.ACCOUNT_ID),
                it.nullableObject("add")?.let { sequence -> admission.sequence(sequence, writeIdentity != null) },
                it.nullableObject("remove")?.let { sequence -> admission.sequence(sequence, writeIdentity != null) },
                it["nativeRouting"]?.objectValue()?.let { routing ->
                    routing.keysExactly("version"); routing.integer("version", 1, 1)
                    SourcePolicyFavoriteNativeRouting()
                },
                writeIdentity,
            )
        }
        check(account != null || history == null && favorites == null)
        val forum = root.nullableObject("forum")?.let {
            it.keysExactly("version", "modes", "navigationVersion", "pageVersion", "ownerCatalogueCandidates", "limits")
            it.integer("version", 1, 1); it.integer("navigationVersion", 1, 1)
            val pageVersion = it.integer("pageVersion", 1, 3)
            if (pageVersion == 3 && manifest.hostApiMinInclusive < orderedForumMinimumHost) {
                throw HxpVerificationException(HxpVerificationError.HOST_API_INCOMPATIBLE)
            }
            val modes = it.array("modes", 1, 2).map { mode ->
                SourcePolicyForumMode.entries.single { value -> value.wireValue == mode.stringValue() }
            }.unique().immutable()
            val limits = it.obj("limits")
            limits.keysExactly("maxCandidates", "maxDistinctPagesPerBuild", "maxPhysicalPagesPerSpan", "maxPostsPerOperation", "maxNormalizedBytesPerOperation", "deadlineMs")
            val maxCandidates = limits.integer("maxCandidates", 1, if (pageVersion >= 2) 4096 else 256)
            if (maxCandidates > 256 && manifest.hostApiMinInclusive < largeForumMinimumHost) {
                throw HxpVerificationException(HxpVerificationError.HOST_API_INCOMPATIBLE)
            }
            SourcePolicyForum(modes, it.boolean("ownerCatalogueCandidates"), SourcePolicyForumLimits(
                maxCandidates, limits.integer("maxDistinctPagesPerBuild", 1, 256),
                limits.integer("maxPhysicalPagesPerSpan", 1, 128), limits.integer("maxPostsPerOperation", 1, 2000),
                limits.integer("maxNormalizedBytesPerOperation", 1, 16777216), limits.integer("deadlineMs", 1, 120000),
            ), pageVersion)
        }
        val nativeReads = root["nativeReads"]?.objectValue()?.let { native ->
            native.keysExactly("version", "routes"); native.integer("version", 1, 1)
            val routes = native.array("routes", 1, 64)
            check(routes.map { JsonCanonicalizer(it.toString()).encodedString }.toSet().size == routes.size)
            SourcePolicyNativeReads(routes.map { element ->
                val route = element.objectValue()
                check(route.keys.containsAll(setOf("operation", "read", "filters")) &&
                    route.keys.all { it in setOf("operation", "read", "filters", "searchKinds", "searchValue") })
                val operation = SourcePolicyNativeReadOperation.entries.single { it.wireValue == route.string("operation") }
                val searchKinds = route["searchKinds"]?.let {
                    check(operation == SourcePolicyNativeReadOperation.SEARCH)
                    route.array("searchKinds", 1, 2).map { kind -> SourceSearchKind.entries.single { it.wireValue == kind.stringValue() } }
                        .also { kinds -> check(kinds.all { it == SourceSearchKind.KEYWORD || it == SourceSearchKind.TAG }); kinds.unique() }.immutable()
                }.orEmpty()
                check((operation == SourcePolicyNativeReadOperation.SEARCH) == searchKinds.isNotEmpty())
                val searchValue = route["searchValue"]?.stringValue()?.also {
                    check(operation == SourcePolicyNativeReadOperation.SEARCH && safeUnicodeSegment(it))
                }
                check((operation == SourcePolicyNativeReadOperation.SEARCH) == (searchValue != null))
                val available = when (operation) {
                    SourcePolicyNativeReadOperation.SEARCH -> setOf(SourcePolicyBindingName.PAGE)
                    SourcePolicyNativeReadOperation.SEARCH_AUTHOR -> setOf(SourcePolicyBindingName.AUTHOR_ID, SourcePolicyBindingName.PAGE)
                    SourcePolicyNativeReadOperation.HOME -> {
                        check(home != null)
                        setOf(SourcePolicyBindingName.PAGE, SourcePolicyBindingName.CURSOR)
                    }
                    SourcePolicyNativeReadOperation.DETAIL, SourcePolicyNativeReadOperation.DIRECTORY,
                    SourcePolicyNativeReadOperation.UPDATE_CHECK -> setOf(SourcePolicyBindingName.BOOK_ID)
                    SourcePolicyNativeReadOperation.CHAPTER -> setOf(SourcePolicyBindingName.BOOK_ID, SourcePolicyBindingName.CHAPTER_ID, SourcePolicyBindingName.PAGE)
                    SourcePolicyNativeReadOperation.FORUM_PAGE -> {
                        check(forum != null)
                        setOf(SourcePolicyBindingName.BOOK_ID, SourcePolicyBindingName.THREAD_ID, SourcePolicyBindingName.PAGE)
                    }
                    SourcePolicyNativeReadOperation.FORUM_RESOLVE -> {
                        check(forum != null)
                        setOf(SourcePolicyBindingName.BOOK_ID, SourcePolicyBindingName.THREAD_ID, SourcePolicyBindingName.PID)
                    }
                    SourcePolicyNativeReadOperation.FORUM_BOUNDARY -> {
                        check(forum != null)
                        setOf(SourcePolicyBindingName.BOOK_ID, SourcePolicyBindingName.THREAD_ID,
                            SourcePolicyBindingName.PAGE, SourcePolicyBindingName.OWNER_ID)
                    }
                }
                val hasFilters = operation == SourcePolicyNativeReadOperation.HOME || operation == SourcePolicyNativeReadOperation.SEARCH
                val filters = route.array("filters", 0, if (hasFilters) 16 else 0).map { filter ->
                    val obj = filter.objectValue(); obj.keysExactly("id", "value", "defaultValue")
                    SourcePolicyFilterConstraint(obj.slotId("id"), obj.slotId("value"), obj.slotId("defaultValue"))
                }
                filters.map { it.id }.unique()
                val read = if (operation == SourcePolicyNativeReadOperation.CHAPTER) admission.chapterRead(route.obj("read"))
                    else admission.request(route.obj("read"), available, hasFilters, templates = true)
                val filterDefaults = (listOfNotNull(read.destination, read.referrer) + read.redirects).flatMap { uri ->
                    (uri.path.flatMap { it.leaves() } + uri.query.map { it.value }).filterIsInstance<SourcePolicyValue.FilterValue>().map { it.id to it.defaultValue }
                } + filters.map { it.id to it.defaultValue }
                check(filterDefaults.map { it.first }.toSet().size <= 16)
                check(filterDefaults.groupBy { it.first }.values.all { entries -> entries.map { it.second }.toSet().size == 1 })
                SourcePolicyNativeReadRoute(operation, read, filters.immutable(), searchKinds, searchValue)
            }.immutable())
        }
        admission.admitUpdateRouting(nativeReads, manifest.capabilities.updateCheck?.nativeRouting != null)
        admission.rejectConflictingHomeDefaults(nativeReads)
        val recognizedBookUrls = root["recognizedBookUrls"]?.objectValue()?.let { declaration ->
            val preflights = listOfNotNull(favorites?.add?.preflight?.request, favorites?.remove?.preflight?.request)
            val privateUris = buildList {
                fun reserve(read: SourcePolicyRequest?) { read?.forEachUri { add(it) } }
                fun reserveFavorite(sequence: SourcePolicyFavoriteSequence?) {
                    if (sequence == null) return
                    reserve(sequence.stateRead)
                    reserve(sequence.verifyRead)
                }
                reserve(account?.read)
                reserve(history?.read)
                reserve(favorites?.read)
                reserveFavorite(favorites?.add)
                reserveFavorite(favorites?.remove)
                preflights.forEach { preflight ->
                    preflight.referrer?.let { add(it) }
                    addAll(preflight.redirects)
                }
            }
            admission.bookUrls(declaration, privateUris, preflights, nativeReads)
        }
        check(listOf(home, account, history, favorites, forum, nativeReads, recognizedBookUrls).any { it != null })
        SourcePolicyV1(sourceId, home, account, history, favorites, forum,
            JsonCanonicalizer(root.toString()).encodedString, nativeReads, recognizedBookUrls)
    } catch (error: HxpVerificationException) {
        throw error
    } catch (_: Exception) {
        throw HxpVerificationException(HxpVerificationError.CAPABILITY_POLICY_VIOLATION)
    }


    private class Admission(private val origins: Set<HttpsOrigin>) {
        fun request(value: JsonObject, available: Set<SourcePolicyBindingName>, filters: Boolean = false,
            templates: Boolean = false): SourcePolicyRequest {
            check(value.keys.containsAll(requestKeys) && value.keys.all { it in requestKeys || it == "accept" })
            val destination = uri(value, available, exactKeys = false, filters = filters, templates = templates)
            val method = NetworkMethod.entries.single { it.name == value.string("method") && it != NetworkMethod.HEAD }
            val body = value.nullableObject("body")?.let {
                it.keysExactly("encoding", "fields")
                val encoding = SourcePolicyBodyEncoding.entries.single { e -> e.wireValue == it.string("encoding") }
                val fields = it.array("fields", 1, 32).map { field ->
                    val obj = field.objectValue().also { f -> f.keysExactly("name", "value") }
                    SourcePolicyBodyField(obj.bodyFieldName(), parseValue(obj.obj("value"), available))
                }
                fields.map { f -> f.name.removeSuffix("[]") }.unique()
                SourcePolicyBody(encoding, fields.immutable())
            }
            if (method == NetworkMethod.GET) check(body == null)
            check(value.array("headers", 0, 0).isEmpty())
            val decode = DecodeMode.entries.single { it.wireValue == value.string("decode") }
            check(value.string("cache") == "network-only")
            val referrer = value.nullableObject("referrer")?.let { uri(it, available, filters = filters, templates = templates) }
            val redirects = value.array("redirects", 0, 5).map {
                val obj = it.objectValue().also { r -> r.keysExactly("method", "destination") }
                check(obj.string("method") == "GET")
                uri(obj.obj("destination"), available, filters = filters, templates = templates)
            }
            val accept = value["accept"]?.stringValue()?.also { check(it in setOf("application/json", "text/html", "text/plain", "text/html,application/xhtml+xml")) }
            return SourcePolicyRequest(destination, method, body, emptyList(), decode, referrer, redirects.immutable(), accept)
        }

        private fun uri(obj: JsonObject, available: Set<SourcePolicyBindingName>, exactKeys: Boolean = true,
            filters: Boolean = false, templates: Boolean = false): SourcePolicyUri {
            if (exactKeys) check(obj.keys == uriKeys)
            val origin = origin(obj)
            val path = obj.array("path", 0, 32).map { segment ->
                val obj = segment.objectValue()
                val result = if (obj.string("kind") == "template") {
                    check(templates)
                    obj.keysExactly("kind", "parts")
                    val parts = obj.array("parts", 2, 8).map { part ->
                        parseValue(part.objectValue(), available, filters = filters).also { value ->
                            if (value is SourcePolicyValue.Literal) check(value.value.length in 1..64 && namePattern.matches(value.value))
                        }
                    }
                    check(parts.any { it is SourcePolicyValue.Binding || it is SourcePolicyValue.FilterValue })
                    // Adjacent opaque IDs cannot be inverse-bound unambiguously. Only captured Home filters may concatenate.
                    check(parts.zipWithNext().none { (a, b) -> a !is SourcePolicyValue.Literal && b !is SourcePolicyValue.Literal &&
                        (a !is SourcePolicyValue.FilterValue || b !is SourcePolicyValue.FilterValue) })
                    SourcePolicyValue.Template(parts.immutable())
                } else parseValue(obj, available, filters = filters)
                if (result is SourcePolicyValue.Literal) {
                    check(safeUnicodeSegment(result.value))
                }
                result
            }
            val query = obj.array("query", 0, 32).map {
                val field = it.objectValue().also { q -> q.keysExactly("name", "value", "presence") }
                val result = parseValue(field.obj("value"), available, filters = filters)
                val presence = SourcePolicyPresence.entries.single { p -> p.wireValue == field.string("presence") }
                if (presence == SourcePolicyPresence.WHEN_PRESENT) {
                    check(result is SourcePolicyValue.Binding && result.name == SourcePolicyBindingName.CURSOR)
                }
                SourcePolicyQueryField(field.fieldName(), result, presence)
            }
            query.map { it.name }.unique()
            val encoding = SourcePolicyQueryEncoding.entries.single { it.wireValue == obj.string("queryEncoding") }
            return SourcePolicyUri(origin, path.immutable(), query.immutable(), encoding)
        }

        private fun origin(obj: JsonObject): HttpsOrigin {
            val raw = obj.string("origin", 1, 2048)
            check(originPattern.matches(raw))
            return HttpsOrigin(raw).also { check(raw == it.canonical && origins.any { allowed -> allowed.canonical == raw }) }
        }

        fun chapterRead(value: JsonObject): SourcePolicyRequest {
            value.keysExactly("origin", "method", "decode", "cache")
            check(value.string("cache") == "network-only")
            val method = NetworkMethod.entries.single { it.name == value.string("method") && it != NetworkMethod.HEAD }
            return SourcePolicyRequest(SourcePolicyUri(origin(value), emptyList(), emptyList(), SourcePolicyQueryEncoding.UTF8),
                method, null, emptyList(), DecodeMode.entries.single { it.wireValue == value.string("decode") }, null, emptyList())
        }


        fun rejectConflictingHomeDefaults(nativeReads: SourcePolicyNativeReads?) {
            val defaults = mutableMapOf<String, String>()
            nativeReads?.routes.orEmpty().filter { it.operation == SourcePolicyNativeReadOperation.HOME }.forEach { route ->
                val pairs = route.filters.map { it.id to it.defaultValue } +
                    (listOfNotNull(route.read.destination, route.read.referrer) + route.read.redirects).flatMap { uri ->
                        (uri.path.flatMap { it.leaves() } + uri.query.map { it.value }).filterIsInstance<SourcePolicyValue.FilterValue>()
                            .map { it.id to it.defaultValue }
                    }
                pairs.forEach { (id, value) -> check(defaults.put(id, value)?.let { it == value } != false) }
            }
        }

        fun bookUrls(obj: JsonObject, privateUris: List<SourcePolicyUri>, preflights: List<SourcePolicyRequest>,
            nativeReads: SourcePolicyNativeReads?): SourcePolicyRecognizedBookUrls {
            obj.keysExactly("version", "routes"); obj.integer("version", 1, 1)
            val declarations = obj.array("routes", 1, 32)
            check(declarations.map { JsonCanonicalizer(it.toString()).encodedString }.toSet().size == declarations.size)
            fun value(obj: JsonObject, segment: Boolean): SourcePolicyBookUrlValue = when (obj.string("kind")) {
                "literal" -> {
                    obj.keysExactly("kind", "value")
                    val text = obj.string("value", 1, if (segment) 128 else 64)
                    check(namePattern.matches(text) && (!segment || text !in setOf(".", "..")))
                    SourcePolicyBookUrlValue.Literal(text)
                }
                "bookId" -> {
                    if (segment) {
                        obj.keysExactly("kind", "prefix", "suffix")
                        val prefix = obj.string("prefix", 0, 64); val suffix = obj.string("suffix", 0, 64)
                        check(bookUrlPartPattern.matches(prefix) && bookUrlPartPattern.matches(suffix))
                        SourcePolicyBookUrlValue.BookId(prefix, suffix)
                    } else {
                        obj.keysExactly("kind")
                        SourcePolicyBookUrlValue.BookId("", "")
                    }
                }
                else -> error("Unsupported public book URL value")
            }
            val routes = declarations.map { element ->
                val route = element.objectValue(); route.keysExactly("origin", "path", "query")
                val path = route.array("path", 1, 32).map { value(it.objectValue(), true) }.immutable()
                val query = route.array("query", 0, 32).map {
                    val field = it.objectValue(); field.keysExactly("name", "value")
                    SourcePolicyBookUrlQueryField(field.fieldName(), value(field.obj("value"), false))
                }.immutable()
                query.map { it.name }.unique()
                check((path + query.map { it.value }).count { it is SourcePolicyBookUrlValue.BookId } == 1)
                val rule = SourcePolicyBookUrlRule(origin(route), path, query)
                // Query changes cannot relabel a private route. Separately prove any public Detail
                // URL sharing a path family with a book-bound POST preflight primary.
                check(privateUris.none { rule.overlapsPath(it) })
                check(preflights.none { rule.overlapsPath(it.destination) && !isSeparateDetailUrl(rule, it, nativeReads) })
                rule
            }.immutable()
            for (left in routes.indices) for (right in left + 1 until routes.size) {
                val a = routes[left]; val b = routes[right]
                val overlap = a.origin.canonical == b.origin.canonical && a.path.size == b.path.size &&
                    a.path.indices.all { bookUrlValuesOverlap(a.path[it], b.path[it]) } && a.query.size == b.query.size &&
                    a.query.indices.all { a.query[it].name == b.query[it].name && bookUrlValuesOverlap(a.query[it].value, b.query[it].value) }
                check(!overlap)
            }
            return SourcePolicyRecognizedBookUrls(routes)
        }

        private fun SourcePolicyBookUrlRule.overlapsPath(uri: SourcePolicyUri): Boolean =
            uri.origin.canonical == origin.canonical && uri.path.size == path.size && path.indices.all { index ->
                val reserved = uri.path[index] as? SourcePolicyValue.Literal
                reserved == null || when (val segment = path[index]) {
                    is SourcePolicyBookUrlValue.Literal -> segment.value == reserved.value
                    is SourcePolicyBookUrlValue.BookId -> acceptsBookId(segment, reserved.value)
                }
            }

        private fun isSeparateDetailUrl(rule: SourcePolicyBookUrlRule, preflight: SourcePolicyRequest,
            nativeReads: SourcePolicyNativeReads?): Boolean {
            if (preflight.method != NetworkMethod.POST || rule.query.isNotEmpty()) return false
            // The POST uses the bare captured ID; public Detail must add a fixed decoration.
            if (!rule.matchesQuerylessPath(preflight.destination) { value, segment ->
                    value.isBookIdBinding() && (segment.prefix.isNotEmpty() || segment.suffix.isNotEmpty())
                }) return false
            return nativeReads?.routes.orEmpty().any { route ->
                val read = route.read
                route.operation == SourcePolicyNativeReadOperation.DETAIL && read.method == NetworkMethod.GET &&
                    read.redirects.isEmpty() && rule.matchesQuerylessPath(read.destination, ::matchesDecoratedBookId)
            }
        }

        private inline fun SourcePolicyBookUrlRule.matchesQuerylessPath(uri: SourcePolicyUri,
            matchesBookId: (SourcePolicyValue, SourcePolicyBookUrlValue.BookId) -> Boolean): Boolean =
            uri.query.isEmpty() && uri.origin.canonical == origin.canonical && uri.path.size == path.size &&
                path.indices.all { index ->
                    val value = uri.path[index]
                    when (val segment = path[index]) {
                        is SourcePolicyBookUrlValue.Literal -> (value as? SourcePolicyValue.Literal)?.value == segment.value
                        is SourcePolicyBookUrlValue.BookId -> matchesBookId(value, segment)
                    }
                }

        private fun matchesDecoratedBookId(value: SourcePolicyValue, bookId: SourcePolicyBookUrlValue.BookId): Boolean {
            val parts = (value as? SourcePolicyValue.Template)?.parts ?: return false
            var seenBookId = false
            var offset = 0
            for (part in parts) {
                val decoration = if (seenBookId) bookId.suffix else bookId.prefix
                when {
                    part is SourcePolicyValue.Literal && decoration.startsWith(part.value, offset) -> offset += part.value.length
                    !seenBookId && part.isBookIdBinding() && offset == decoration.length -> {
                        seenBookId = true
                        offset = 0
                    }
                    else -> return false
                }
            }
            return seenBookId && offset == bookId.suffix.length
        }

        private fun SourcePolicyValue?.isBookIdBinding(): Boolean =
            this is SourcePolicyValue.Binding && name == SourcePolicyBindingName.BOOK_ID && type == SourcePolicyBindingType.ID

        private fun acceptsBookId(value: SourcePolicyBookUrlValue.BookId, text: String): Boolean =
            text.length > value.prefix.length + value.suffix.length && text.startsWith(value.prefix) && text.endsWith(value.suffix) &&
                bookIdPattern.matches(text.substring(value.prefix.length, text.length - value.suffix.length))

        private fun bookUrlValuesOverlap(a: SourcePolicyBookUrlValue, b: SourcePolicyBookUrlValue): Boolean = when {
            a is SourcePolicyBookUrlValue.Literal && b is SourcePolicyBookUrlValue.Literal -> a.value == b.value
            a is SourcePolicyBookUrlValue.BookId && b is SourcePolicyBookUrlValue.Literal -> acceptsBookId(a, b.value)
            b is SourcePolicyBookUrlValue.BookId && a is SourcePolicyBookUrlValue.Literal -> acceptsBookId(b, a.value)
            a is SourcePolicyBookUrlValue.BookId && b is SourcePolicyBookUrlValue.BookId ->
                (a.prefix.startsWith(b.prefix) || b.prefix.startsWith(a.prefix)) &&
                    (a.suffix.endsWith(b.suffix) || b.suffix.endsWith(a.suffix))
            else -> false
        }



        private fun parseValue(obj: JsonObject, available: Set<SourcePolicyBindingName>, filters: Boolean = false): SourcePolicyValue = when (obj.string("kind")) {
            "literal" -> {
                obj.keysExactly("kind", "value")
                SourcePolicyValue.Literal(obj.string("value", 0, 1024).also { check(it.toByteArray(StandardCharsets.UTF_8).size <= 1024) })
            }
            "binding" -> {
                obj.keysExactly("kind", "name", "type")
                val name = SourcePolicyBindingName.entries.single { it.wireValue == obj.string("name") }
                val type = SourcePolicyBindingType.entries.single { it.wireValue == obj.string("type") }
                val expected = when (name) {
                    SourcePolicyBindingName.CURSOR -> SourcePolicyBindingType.CURSOR
                    SourcePolicyBindingName.PAGE -> SourcePolicyBindingType.POSITIVE_INTEGER
                    SourcePolicyBindingName.ACTION -> SourcePolicyBindingType.ACTION
                    else -> SourcePolicyBindingType.ID
                }
                check(type == expected && name in available)
                SourcePolicyValue.Binding(name, type)
            }
            "filterValue" -> {
                check(filters); obj.keysExactly("kind", "id", "defaultValue")
                SourcePolicyValue.FilterValue(obj.slotId("id"), obj.string("defaultValue", 1, 64).also { check(slotPattern.matches(it)) })
            }
            else -> error("Unsupported value")
        }

        fun sequence(obj: JsonObject, credentialBound: Boolean = false): SourcePolicyFavoriteSequence {
            obj.keysExactly("stateRead", "verifyRead", "preflight", "mutate", "maxMutations")
            obj.integer("maxMutations", 1, 1)
            val stateBindings = setOf(SourcePolicyBindingName.BOOK_ID, SourcePolicyBindingName.ACTION,
                SourcePolicyBindingName.PAGE, SourcePolicyBindingName.CURSOR) +
                if (credentialBound) emptySet() else setOf(SourcePolicyBindingName.ACCOUNT_ID)
            val mutationBindings = stateBindings - setOf(SourcePolicyBindingName.PAGE, SourcePolicyBindingName.CURSOR) + SourcePolicyBindingName.RECORD_ID
            val state = request(obj.obj("stateRead"), stateBindings)
            val verify = request(obj.obj("verifyRead"), stateBindings)
            val preflight = obj.nullableObject("preflight")?.let {
                it.keysExactly("request", "nonMutating"); check(it.boolean("nonMutating"))
                SourcePolicyPreflight(request(it.obj("request"), mutationBindings))
            }
            val mutation = obj.obj("mutate")
            mutation.keysExactly("origin", "method")
            val method = NetworkMethod.entries.single { it.name == mutation.string("method") && it != NetworkMethod.HEAD }
            return SourcePolicyFavoriteSequence(state, verify, preflight, SourcePolicyMutation(origin(mutation), method))
        }


        fun admitUpdateRouting(nativeReads: SourcePolicyNativeReads?, optedIn: Boolean) {
            val routes = nativeReads?.routes.orEmpty()
            val updates = routes.filter { it.operation == SourcePolicyNativeReadOperation.UPDATE_CHECK }
            check(if (optedIn) updates.size == 1 else updates.isEmpty())
            updates.singleOrNull()?.let { update ->
                check(update.filters.isEmpty() && update.read.redirects.isEmpty())
                check(routes.count { it.operation == SourcePolicyNativeReadOperation.DIRECTORY &&
                    sameCompleteRead(update.read, it.read) } == 1)
            }
        }


        private fun sameReadObservation(a: SourcePolicyRequest, b: SourcePolicyRequest): Boolean =
            a.method == b.method && a.body == b.body && a.decode == b.decode && a.accept == b.accept &&
                a.destination.queryEncoding == b.destination.queryEncoding && sameNullableUri(a.referrer, b.referrer) &&
                a.redirects.size == b.redirects.size && a.redirects.indices.all { sameUri(a.redirects[it], b.redirects[it]) }


        private fun sameCompleteRead(a: SourcePolicyRequest, b: SourcePolicyRequest): Boolean =
            sameReadObservation(a, b) && sameUri(a.destination, b.destination)


        private fun sameNullableUri(a: SourcePolicyUri?, b: SourcePolicyUri?): Boolean =
            if (a == null || b == null) a == null && b == null else sameUri(a, b)

        private fun sameUri(a: SourcePolicyUri, b: SourcePolicyUri): Boolean =
            a.origin.canonical == b.origin.canonical && a.queryEncoding == b.queryEncoding && a.path.size == b.path.size &&
                a.path.indices.all { sameValue(a.path[it], b.path[it]) } && a.query.size == b.query.size &&
                a.query.indices.all {
                    val first = a.query[it]
                    val second = b.query[it]
                    first.name == second.name && first.presence == second.presence && sameValue(first.value, second.value)
                }

        private fun sameValue(a: SourcePolicyValue, b: SourcePolicyValue): Boolean = when (a) {
            is SourcePolicyValue.Literal -> b is SourcePolicyValue.Literal && a.value == b.value
            is SourcePolicyValue.Binding -> b is SourcePolicyValue.Binding && a.name == b.name && a.type == b.type
            is SourcePolicyValue.FilterValue -> b is SourcePolicyValue.FilterValue && a.id == b.id && a.defaultValue == b.defaultValue
            is SourcePolicyValue.Template -> b is SourcePolicyValue.Template && a.parts.size == b.parts.size &&
                a.parts.indices.all { sameValue(a.parts[it], b.parts[it]) }
        }

    }


    private fun JsonObject.keysExactly(vararg expected: String) { check(keys == expected.toSet()) }
    private fun JsonElement.objectValue(): JsonObject = this as? JsonObject ?: error("Expected object")
    private fun JsonObject.obj(name: String): JsonObject = getValue(name).objectValue()
    private fun JsonObject.nullableObject(name: String): JsonObject? = getValue(name).takeUnless { it == JsonNull }?.objectValue()
    private fun JsonObject.array(name: String, min: Int, max: Int): JsonArray = (getValue(name) as JsonArray).also { check(it.size in min..max) }
    private fun JsonObject.string(name: String, min: Int = 0, max: Int = 2048): String = getValue(name).stringValue(min, max)
    private fun JsonElement.stringValue(min: Int = 0, max: Int = 2048): String {
        val primitive = this as JsonPrimitive
        check(primitive.isString)
        val value = primitive.content
        check(value.codePointCount(0, value.length) in min..max)
        // JSON escape sequences must not create unpaired UTF-16 surrogates.
        var index = 0
        while (index < value.length) {
            val char = value[index++]
            if (Character.isHighSurrogate(char)) check(index < value.length && Character.isLowSurrogate(value[index++]))
            else check(!Character.isLowSurrogate(char))
        }
        return value
    }
    private fun JsonObject.integer(name: String, min: Int, max: Int): Int = getValue(name).integerValue(min, max)
    private fun JsonElement.integerValue(min: Int, max: Int): Int {
        val primitive = this as JsonPrimitive
        check(!primitive.isString)
        return requireNotNull(primitive.content.toIntOrNull()).also { check(it in min..max) }
    }
    private fun JsonObject.boolean(name: String): Boolean {
        val primitive = getValue(name) as JsonPrimitive
        check(!primitive.isString)
        return when (primitive.content) { "true" -> true; "false" -> false; else -> error("Expected boolean") }
    }
    private fun JsonObject.fieldName(): String = string("name", 1, 64).also { check(namePattern.matches(it)) }
    private fun JsonObject.bodyFieldName(): String = string("name", 1, 64).also { check(bodyNamePattern.matches(it)) }
    private fun JsonObject.slotId(name: String): String = string(name, 1, 64).also { check(slotPattern.matches(it)) }
    private fun <T> List<T>.unique(): List<T> = also { check(toSet().size == size) }
    private fun <T> List<T>.immutable(): List<T> = Collections.unmodifiableList(this)
}
