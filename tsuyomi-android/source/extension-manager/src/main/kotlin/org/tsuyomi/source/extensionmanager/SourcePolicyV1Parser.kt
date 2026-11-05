/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.util.Collections
import java.util.Locale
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
    private val headerPattern = Regex("^[A-Za-z][A-Za-z0-9-]*$")
    private val originPattern = Regex("^https://[A-Za-z0-9.-]+(?::[0-9]{1,5})?$")
    private val positiveIntegerPattern = Regex("^[1-9][0-9]*$")
    private val minimumHost = SemanticVersion.parse("1.4.0")
    private val forbiddenHeader = Regex("^(cookie|set-cookie|host|origin|referer|user-agent|content-length|content-type|connection|proxy-.*|sec-.*|transfer-encoding|te|trailer|upgrade|keep-alive)$")
    private val uriKeys = setOf("origin", "path", "query", "queryEncoding")
    private val requestKeys = uriKeys + setOf("method", "body", "headers", "decode", "cache", "referrer", "redirects")
    private val requiredPolicyKeys = setOf("schemaVersion", "sourceId", "home", "account", "history", "favorites", "forum")
    private val optionalPolicyKeys = setOf("nativeReads", "recognizedBookUrls")
    private val bookUrlPartPattern = Regex("^[A-Za-z0-9._~-]{0,64}$")
    private val bookIdPattern = Regex("^[1-9][0-9]{0,19}$")
    private val favoriteTokenPath = listOf("Variables", "formhash")
    private val favoriteAccountPath = listOf("Variables", "member_uid")
    private val mobilePath = listOf("api", "mobile", "index.php").map { SourcePolicyValue.Literal(it) }
    private val profileModule = SourcePolicyValue.Literal("profile")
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
        val sourceId = SourceId(root.string("sourceId", 1, 128))
        check(sourceId == manifest.sourceId)
        check(authenticatedPublisher?.keyId == manifest.publisherKeyId)
        if (manifest.hostApiMinInclusive < minimumHost) {
            throw HxpVerificationException(HxpVerificationError.HOST_API_INCOMPATIBLE)
        }
        val admission = Admission(manifest.capabilities.network.origins, authenticatedPublisher != null)
        val home = root.nullableObject("home")?.let {
            it.keysExactly("version"); it.integer("version", 2, 2)
            check(manifest.capabilities.home.enabled)
            SourcePolicyHome()
        }
        fun read(name: String, available: Set<SourcePolicyBindingName>): SourcePolicyRead? = root.nullableObject(name)?.let {
            it.keysExactly("version", "read"); it.integer("version", 1, 1)
            SourcePolicyRead(admission.request(it.obj("read"), RequestKind.READ, available, accountRead = name == "account"))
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
            if (writeIdentity != null && it["add"] != JsonNull && it["remove"] != JsonNull) {
                check(JsonCanonicalizer(normalizeHeaders(it.getValue("add")).toString()).encodedString ==
                    JsonCanonicalizer(normalizeHeaders(it.getValue("remove")).toString()).encodedString)
            }
            SourcePolicyFavorites(
                admission.request(it.obj("read"), RequestKind.READ, if (writeIdentity == null) paged else paged - SourcePolicyBindingName.ACCOUNT_ID),
                it.nullableObject("add")?.let { sequence -> admission.sequence(sequence, writeIdentity != null) },
                it.nullableObject("remove")?.let { sequence -> admission.sequence(sequence, writeIdentity != null) },
                it["nativeRouting"]?.objectValue()?.let { routing ->
                    routing.keysExactly("version"); routing.integer("version", 1, 1)
                    SourcePolicyFavoriteNativeRouting()
                },
                writeIdentity,
            ).also(admission::admitFavoriteIdentity)
        }
        check(account != null || history == null && favorites == null)
        val forum = root.nullableObject("forum")?.let {
            it.keysExactly("version", "modes", "navigationVersion", "pageVersion", "ownerCatalogueCandidates", "limits")
            it.integer("version", 1, 1); it.integer("navigationVersion", 1, 1)
            val pageVersion = it.integer("pageVersion", 1, 2)
            val modes = it.array("modes", 1, 2).map { mode ->
                SourcePolicyForumMode.entries.single { value -> value.wireValue == mode.stringValue() }
            }.unique().immutable()
            val limits = it.obj("limits")
            limits.keysExactly("maxCandidates", "maxDistinctPagesPerBuild", "maxPhysicalPagesPerSpan", "maxPostsPerOperation", "maxNormalizedBytesPerOperation", "deadlineMs")
            SourcePolicyForum(modes, it.boolean("ownerCatalogueCandidates"), SourcePolicyForumLimits(
                limits.integer("maxCandidates", 2, 256), limits.integer("maxDistinctPagesPerBuild", 1, 256),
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
                    route.keys.all { it in setOf("operation", "read", "filters", "directoryChapter", "searchKinds", "searchValue") })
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
                val directoryFamily = route["directoryChapter"]?.objectValue()?.let {
                    it.keysExactly("version", "family"); it.integer("version", 1, 1)
                    check(operation == SourcePolicyNativeReadOperation.CHAPTER)
                    it.string("family").also { family -> check(family in setOf("wenku8", "esjzone")) }
                }
                val available = if (directoryFamily != null) when (directoryFamily) {
                    "wenku8" -> setOf(SourcePolicyBindingName.DIRECTORY_GROUP, SourcePolicyBindingName.DIRECTORY_BOOK_ID, SourcePolicyBindingName.DIRECTORY_CHAPTER_ID)
                    else -> setOf(SourcePolicyBindingName.BOOK_ID, SourcePolicyBindingName.DIRECTORY_BOOK_ID, SourcePolicyBindingName.CHAPTER_ID)
                } else when (operation) {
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
                val read = admission.request(route.obj("read"), RequestKind.READ, available, hasFilters, templates = true)
                val destinationValues = read.destination.path.flatMap { it.leaves() } + read.destination.query.map { it.value }
                val names = destinationValues.filterIsInstance<SourcePolicyValue.Binding>().map { it.name }.toSet()
                when (operation) {
                    SourcePolicyNativeReadOperation.SEARCH -> check(SourcePolicyBindingName.PAGE in names &&
                        read.destination.path.any { it is SourcePolicyValue.Literal && it.value == searchValue })
                    SourcePolicyNativeReadOperation.SEARCH_AUTHOR -> check(names.containsAll(setOf(SourcePolicyBindingName.AUTHOR_ID, SourcePolicyBindingName.PAGE)))
                    SourcePolicyNativeReadOperation.HOME -> check(SourcePolicyBindingName.PAGE in names || SourcePolicyBindingName.CURSOR in names)
                    SourcePolicyNativeReadOperation.DETAIL, SourcePolicyNativeReadOperation.DIRECTORY,
                    SourcePolicyNativeReadOperation.UPDATE_CHECK -> check(SourcePolicyBindingName.BOOK_ID in names)
                    SourcePolicyNativeReadOperation.CHAPTER -> if (directoryFamily != null) admission.closedDirectoryChapter(read, directoryFamily) else
                        check(SourcePolicyBindingName.BOOK_ID in names &&
                            (SourcePolicyBindingName.PAGE in names || SourcePolicyBindingName.CHAPTER_ID in names))
                    SourcePolicyNativeReadOperation.FORUM_PAGE -> check(names.containsAll(setOf(SourcePolicyBindingName.THREAD_ID, SourcePolicyBindingName.PAGE)))
                    SourcePolicyNativeReadOperation.FORUM_RESOLVE -> check(names.containsAll(setOf(SourcePolicyBindingName.THREAD_ID, SourcePolicyBindingName.PID)))
                    SourcePolicyNativeReadOperation.FORUM_BOUNDARY -> check(names.containsAll(setOf(
                        SourcePolicyBindingName.THREAD_ID, SourcePolicyBindingName.PAGE, SourcePolicyBindingName.OWNER_ID)))
                }
                val filterDefaults = (listOfNotNull(read.destination, read.referrer) + read.redirects).flatMap { uri ->
                    (uri.path.flatMap { it.leaves() } + uri.query.map { it.value }).filterIsInstance<SourcePolicyValue.FilterValue>().map { it.id to it.defaultValue }
                } + filters.map { it.id to it.defaultValue }
                check(filterDefaults.map { it.first }.toSet().size <= 16)
                check(filterDefaults.groupBy { it.first }.values.all { entries -> entries.map { it.second }.toSet().size == 1 })
                SourcePolicyNativeReadRoute(operation, read, filters.immutable(), directoryFamily, searchKinds, searchValue)
            }.immutable())
        }
        admission.admitUpdateRouting(nativeReads, manifest.capabilities.updateCheck?.nativeRouting != null)
        admission.rejectUnbackedSearch(nativeReads)
        admission.rejectConflictingHomeDefaults(nativeReads)
        check(nativeReads?.routes.orEmpty().none { it.directoryChapter } ||
            nativeReads?.routes.orEmpty().any { route -> route.operation == SourcePolicyNativeReadOperation.DIRECTORY && !route.directoryChapter &&
                route.read.redirects.all { uri -> (uri.path.flatMap { it.leaves() } + uri.query.map { it.value }).any {
                    it is SourcePolicyValue.Binding && it.name == SourcePolicyBindingName.BOOK_ID
                } } })
        nativeReads?.routes.orEmpty().filter { it.directoryChapterFamily == "esjzone" }.forEach { chapter ->
            check(nativeReads?.routes.orEmpty().any { it.operation == SourcePolicyNativeReadOperation.DIRECTORY &&
                it.read.destination.origin == chapter.read.destination.origin })
        }
        val recognizedBookUrls = root["recognizedBookUrls"]?.objectValue()?.let(admission::bookUrls)
        check(listOf(home, account, history, favorites, forum, nativeReads, recognizedBookUrls).any { it != null })
        admission.rejectUnrelatedOverlap(account, history, favorites, nativeReads)
        admission.rejectCredentialBookUrls(recognizedBookUrls, account, history, favorites)
        SourcePolicyV1(sourceId, home, account, history, favorites, forum,
            JsonCanonicalizer(normalizeHeaders(root).toString()).encodedString, nativeReads, recognizedBookUrls)
    } catch (error: HxpVerificationException) {
        throw error
    } catch (_: Exception) {
        throw HxpVerificationException(HxpVerificationError.CAPABILITY_POLICY_VIOLATION)
    }

    private enum class RequestKind { READ, PREFLIGHT, MUTATION }

    private class Admission(private val origins: Set<HttpsOrigin>, private val authenticatedSigned: Boolean) {
        fun request(value: JsonObject, kind: RequestKind, available: Set<SourcePolicyBindingName>, filters: Boolean = false,
            templates: Boolean = false, credentialBoundMutation: Boolean = false, accountRead: Boolean = false): SourcePolicyRequest {
            check(value.keys.containsAll(requestKeys) && value.keys.all {
                it in requestKeys || kind == RequestKind.READ && it in setOf("accept", "publicResponseView")
            })
            check(!templates || kind == RequestKind.READ)
            check(!credentialBoundMutation || kind == RequestKind.MUTATION)
            val destination = uri(value, available, exactKeys = false, filters = filters, templates = templates)
            val method = NetworkMethod.entries.single { it.name == value.string("method") && it != NetworkMethod.HEAD }
            if (kind == RequestKind.READ) check(method == NetworkMethod.GET)
            if (kind == RequestKind.MUTATION) check(method == NetworkMethod.POST)
            val body = value.nullableObject("body")?.let {
                it.keysExactly("encoding", "fields")
                val encoding = SourcePolicyBodyEncoding.entries.single { e -> e.wireValue == it.string("encoding") }
                val fields = it.array("fields", 1, 32).map { field ->
                    val obj = field.objectValue().also { f -> f.keysExactly("name", "value") }
                    SourcePolicyBodyField(obj.bodyFieldName(), parseValue(obj.obj("value"), available, secret = kind == RequestKind.MUTATION))
                }
                fields.map { f -> f.name.removeSuffix("[]") }.unique()
                SourcePolicyBody(encoding, fields.immutable())
            }
            if (method == NetworkMethod.GET) check(body == null)
            val headers = value.array("headers", 0, if (kind == RequestKind.MUTATION) 8 else 0).map {
                val obj = it.objectValue().also { h -> h.keysExactly("name", "prefix", "slot") }
                val name = obj.string("name", 1, 64).also { n -> check(headerPattern.matches(n)) }.lowercase(Locale.ROOT)
                check(!forbiddenHeader.matches(name))
                check(name != "authorization" || authenticatedSigned || credentialBoundMutation)
                val prefix = obj.string("prefix", 0, 64).also { p -> check(p.none { it == '\r' || it == '\n' || it == '\u0000' }) }
                SourcePolicyHeader(name, prefix, obj.slotId("slot"))
            }
            headers.map { it.name }.unique()
            val decode = DecodeMode.entries.single { it.wireValue == value.string("decode") }
            check(value.string("cache") == "network-only")
            val referrer = value.nullableObject("referrer")?.let { uri(it, available, filters = filters, templates = templates) }
            val redirects = value.array("redirects", 0, if (kind == RequestKind.MUTATION) 0 else 5).map {
                val obj = it.objectValue().also { r -> r.keysExactly("method", "destination") }
                check(obj.string("method") == "GET")
                uri(obj.obj("destination"), available, filters = filters, templates = templates)
            }
            val accept = value["accept"]?.stringValue()?.also { check(it in setOf("application/json", "text/html", "text/plain", "text/html,application/xhtml+xml")) }
            val publicResponseView = value["publicResponseView"]?.objectValue()?.let {
                it.keysExactly("version", "profile"); it.integer("version", 1, 1)
                check(it.string("profile") == "discuz-mobile")
                check(kind == RequestKind.READ && method == NetworkMethod.GET && body == null && headers.isEmpty() &&
                    destination.path.size == mobilePath.size && destination.path.indices.all { index -> sameValue(destination.path[index], mobilePath[index]) } &&
                    destination.queryEncoding == SourcePolicyQueryEncoding.UTF8 && accept == "application/json" &&
                    redirects.isEmpty() && decode in setOf(DecodeMode.UTF8, DecodeMode.AUTO))
                fun requiredLiteral(name: String): String? = destination.query.singleOrNull { field ->
                    field.name == name && field.presence == SourcePolicyPresence.REQUIRED
                }?.value?.let { literal -> (literal as? SourcePolicyValue.Literal)?.value }
                val module = requiredLiteral("module")
                val apiVersion = requiredLiteral("version")
                check(module in setOf("forumdisplay", "myfavthread", "viewthread", "profile") &&
                    (apiVersion == "1" || module == "forumdisplay" && apiVersion == "4"))
                SourcePolicyPublicResponseView()
            }
            // Profile may never reach JavaScript through an unprotected or differently owned rule.
            fun maySelectProfile(uri: SourcePolicyUri): Boolean = uri.query.any { field ->
                field.name == "module" && uri.path.size == mobilePath.size &&
                    uri.path.indices.all { valuesOverlap(uri.path[it], mobilePath[it]) } && valuesOverlap(field.value, profileModule)
            }
            check(redirects.none(::maySelectProfile))
            if (maySelectProfile(destination)) {
                check(accountRead && kind == RequestKind.READ && publicResponseView != null &&
                    destination.query.size == 2 && destination.query[0].let {
                        it.name == "module" && (it.value as? SourcePolicyValue.Literal)?.value == "profile" && it.presence == SourcePolicyPresence.REQUIRED
                    } && destination.query[1].let {
                        it.name == "version" && (it.value as? SourcePolicyValue.Literal)?.value == "1" && it.presence == SourcePolicyPresence.REQUIRED
                    })
            }
            return SourcePolicyRequest(destination, method, body, headers.immutable(), decode, referrer, redirects.immutable(), accept, publicResponseView)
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

        fun closedDirectoryChapter(read: SourcePolicyRequest, family: String) {
            check(read.accept == "text/html,application/xhtml+xml" && read.redirects.isEmpty())
            fun binding(name: SourcePolicyBindingName) = SourcePolicyValue.Binding(name, SourcePolicyBindingType.ID)
            if (family == "esjzone") {
                check(read.destination.origin.canonical == "https://www.esjzone.one" && read.decode == DecodeMode.AUTO)
                val chapter = SourcePolicyValue.Template(listOf(binding(SourcePolicyBindingName.CHAPTER_ID), SourcePolicyValue.Literal(".html")))
                val book = SourcePolicyValue.Template(listOf(binding(SourcePolicyBindingName.BOOK_ID), SourcePolicyValue.Literal(".html")))
                val destination = SourcePolicyUri(read.destination.origin, listOf(SourcePolicyValue.Literal("forum"),
                    binding(SourcePolicyBindingName.DIRECTORY_BOOK_ID), chapter), emptyList(), SourcePolicyQueryEncoding.UTF8)
                val referrer = SourcePolicyUri(read.destination.origin, listOf(SourcePolicyValue.Literal("detail"), book), emptyList(), SourcePolicyQueryEncoding.UTF8)
                check(sameUri(read.destination, destination) && read.referrer?.let { sameUri(it, referrer) } == true)
                return
            }
            check(family == "wenku8" && read.destination.origin.canonical in SourcePolicyWenku8.origins && read.decode == DecodeMode.GB18030)
            val prefix = listOf(SourcePolicyValue.Literal("novel"), binding(SourcePolicyBindingName.DIRECTORY_GROUP),
                binding(SourcePolicyBindingName.DIRECTORY_BOOK_ID))
            val chapter = SourcePolicyValue.Template(listOf(binding(SourcePolicyBindingName.DIRECTORY_CHAPTER_ID), SourcePolicyValue.Literal(".htm")))
            val destination = SourcePolicyUri(read.destination.origin, prefix + chapter, emptyList(), SourcePolicyQueryEncoding.UTF8)
            val referrer = SourcePolicyUri(read.destination.origin, prefix + SourcePolicyValue.Literal("index.htm"), emptyList(), SourcePolicyQueryEncoding.UTF8)
            check(sameUri(read.destination, destination) && read.referrer?.let { sameUri(it, referrer) } == true)
        }

        fun rejectUnbackedSearch(nativeReads: SourcePolicyNativeReads?) {
            val routes = nativeReads?.routes.orEmpty()
            routes.filter { it.operation == SourcePolicyNativeReadOperation.SEARCH }.forEach { search ->
                check(routes.any { it.operation == SourcePolicyNativeReadOperation.HOME && sameCompleteRead(search.read, it.read) })
            }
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

        fun bookUrls(obj: JsonObject): SourcePolicyRecognizedBookUrls {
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
                SourcePolicyBookUrlRule(origin(route), path, query)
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

        fun rejectCredentialBookUrls(recognition: SourcePolicyRecognizedBookUrls?, account: SourcePolicyRead?, history: SourcePolicyRead?, favorites: SourcePolicyFavorites?) {
            val requests = listOfNotNull(account?.read, history?.read, favorites?.read) +
                listOfNotNull(favorites?.add, favorites?.remove).flatMap { sequence ->
                    listOfNotNull(sequence.stateRead, sequence.verifyRead, sequence.preflight?.request, sequence.mutate)
                }
            for (route in recognition?.routes.orEmpty()) for (request in requests) {
                for (uri in listOfNotNull(request.destination, request.referrer) + request.redirects) {
                    val overlap = route.origin.canonical == uri.origin.canonical && route.path.size == uri.path.size &&
                        route.path.indices.all { index ->
                            val public = route.path[index]; val protected = uri.path[index]
                            when {
                                public is SourcePolicyBookUrlValue.Literal && protected is SourcePolicyValue.Literal -> public.value == protected.value
                                public is SourcePolicyBookUrlValue.BookId && protected is SourcePolicyValue.Literal -> acceptsBookId(public, protected.value)
                                public is SourcePolicyBookUrlValue.Literal && protected is SourcePolicyValue.Binding -> accepts(protected, public.value)
                                public is SourcePolicyBookUrlValue.BookId && protected is SourcePolicyValue.Binding -> protected.type != SourcePolicyBindingType.ACTION &&
                                    (protected.type != SourcePolicyBindingType.POSITIVE_INTEGER || (public.prefix + public.suffix).all(Char::isDigit))
                                protected is SourcePolicyValue.FilterValue -> true
                                protected is SourcePolicyValue.Template -> valuesOverlap(bookUrlPolicyValue(public), protected)
                                else -> false
                            }
                        }
                    val credentialPublicPreflight = favorites?.writeIdentity != null && uri === request.destination &&
                        listOfNotNull(favorites.add, favorites.remove).any { it.preflight?.request === request } &&
                        route.origin == uri.origin && route.query.isEmpty() && uri.query.isEmpty() && uri.queryEncoding == SourcePolicyQueryEncoding.UTF8 &&
                        (route.path.size == uri.path.size && route.path.indices.all { sameValue(bookUrlPolicyValue(route.path[it]), uri.path[it]) } ||
                            route.path.size == 2 && (route.path[0] as? SourcePolicyBookUrlValue.Literal)?.value == "detail" &&
                            (route.path[1] as? SourcePolicyBookUrlValue.BookId)?.let { it.prefix.isEmpty() && it.suffix == ".html" } == true)
                    check(!overlap || credentialPublicPreflight)
                }
            }
        }

        private fun bookUrlPolicyValue(value: SourcePolicyBookUrlValue): SourcePolicyValue = when (value) {
            is SourcePolicyBookUrlValue.Literal -> SourcePolicyValue.Literal(value.value)
            is SourcePolicyBookUrlValue.BookId -> {
                val binding = SourcePolicyValue.Binding(SourcePolicyBindingName.BOOK_ID, SourcePolicyBindingType.ID)
                if (value.prefix.isEmpty() && value.suffix.isEmpty()) binding else SourcePolicyValue.Template(buildList {
                    if (value.prefix.isNotEmpty()) add(SourcePolicyValue.Literal(value.prefix))
                    add(binding)
                    if (value.suffix.isNotEmpty()) add(SourcePolicyValue.Literal(value.suffix))
                })
            }
        }

        private fun parseValue(obj: JsonObject, available: Set<SourcePolicyBindingName>, secret: Boolean = false, filters: Boolean = false): SourcePolicyValue = when (obj.string("kind")) {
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
            "secret" -> {
                check(secret); obj.keysExactly("kind", "slot")
                SourcePolicyValue.Secret(obj.slotId("slot"))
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
            val state = request(obj.obj("stateRead"), RequestKind.READ, stateBindings)
            val verify = request(obj.obj("verifyRead"), RequestKind.READ, stateBindings)
            val preflight = obj.nullableObject("preflight")?.let {
                it.keysExactly("request", "response", "nonMutating"); check(it.boolean("nonMutating"))
                SourcePolicyPreflight(request(it.obj("request"), RequestKind.PREFLIGHT, mutationBindings),
                    response(it.obj("response"), credentialBound))
            }
            val mutate = request(obj.obj("mutate"), RequestKind.MUTATION, mutationBindings, credentialBoundMutation = credentialBound)
            val inserted = mutate.headers.map { it.slot } + mutate.body?.fields.orEmpty().mapNotNull { (it.value as? SourcePolicyValue.Secret)?.slot }
            inserted.unique()
            check(inserted.toSet() == preflight?.response?.slots.orEmpty().map { it.id }.toSet())
            return SourcePolicyFavoriteSequence(state, verify, preflight, mutate)
        }

        private fun response(obj: JsonObject, credentialBound: Boolean): SourcePolicyResponse {
            obj.keysExactly("statuses", "mediaType", "maxBytes", "maxFields", "slots", "identityAssertions")
            val statuses = obj.array("statuses", 1, 8).map { it.integerValue(200, 299) }.unique().immutable()
            val media = obj.string("mediaType").also { check(it in setOf("text/html", "application/json", "text/plain")) }
            val maxBytes = obj.integer("maxBytes", 1, 65536)
            val maxFields = obj.integer("maxFields", 1, 16)
            val slots = obj.array("slots", 1, 8).map {
                val slot = it.objectValue().also { s -> s.keysExactly("id", "extract", "maxBytes", "lifetimeMs", "singleUse") }
                check(slot.boolean("singleUse"))
                SourcePolicySlot(slot.slotId("id"), extract(slot.obj("extract"), media), slot.integer("maxBytes", 1, 4096), slot.integer("lifetimeMs", 1, 120000))
            }
            slots.map { it.id }.unique()
            val assertions = obj.array("identityAssertions", 0, 3).map {
                val assertion = it.objectValue().also { a -> a.keysExactly("binding", "extract", "maxBytes") }
                val binding = SourcePolicyBindingName.entries.single { b -> b.wireValue == assertion.string("binding") }
                check(binding in setOf(SourcePolicyBindingName.BOOK_ID, SourcePolicyBindingName.ACCOUNT_ID, SourcePolicyBindingName.ACTION))
                SourcePolicyIdentityAssertion(binding, extract(assertion.obj("extract"), media), assertion.integer("maxBytes", 1, 1024))
            }
            assertions.map { it.binding }.unique()
            check(if (credentialBound) assertions.isEmpty() else assertions.any { it.binding == SourcePolicyBindingName.ACCOUNT_ID })
            check(slots.size + assertions.size <= maxFields)
            return SourcePolicyResponse(statuses, media, maxBytes, maxFields, slots.immutable(), assertions.immutable(), credentialBound)
        }

        fun admitFavoriteIdentity(favorite: SourcePolicyFavorites) {
            if (favorite.writeIdentity == null) return
            check(favorite.nativeRouting != null)
            val root = requireNotNull(favorite.read.referrer)
            check(root.origin == favorite.read.destination.origin && root.path.isEmpty() && root.query.isEmpty() &&
                root.queryEncoding == SourcePolicyQueryEncoding.UTF8)
            listOfNotNull(favorite.add, favorite.remove).forEach { sequence ->
                check(sameCompleteRead(sequence.stateRead, favorite.read) && sameCompleteRead(sequence.verifyRead, favorite.read))
                val preflight = requireNotNull(sequence.preflight)
                val request = preflight.request
                check(request.method == NetworkMethod.POST && request.destination.origin == favorite.read.destination.origin &&
                    request.destination.path.size == 2 && (request.destination.path[0] as? SourcePolicyValue.Literal)?.value == "detail")
                val book = request.destination.path[1] as? SourcePolicyValue.Binding ?: error("Credential book binding")
                check(book.name == SourcePolicyBindingName.BOOK_ID && book.type == SourcePolicyBindingType.ID)
                check(request.destination.query.isEmpty() && request.destination.queryEncoding == SourcePolicyQueryEncoding.UTF8 &&
                    request.headers.isEmpty() && request.decode == DecodeMode.UTF8 && sameNullableUri(request.referrer, root) && request.redirects.isEmpty())
                val body = requireNotNull(request.body)
                check(body.encoding == SourcePolicyBodyEncoding.MULTIPART_UTF8 && body.fields.size == 1 &&
                    body.fields.single().name == "plxf" && (body.fields.single().value as? SourcePolicyValue.Literal)?.value == "getAuthToken")
                val response = preflight.response
                val slot = response.slots.single()
                val extraction = slot.extract as? SourcePolicyExtraction.LiteralMarkers ?: error("Credential token extraction")
                check(response.statuses == listOf(200) && response.mediaType == "text/html" && response.identityAssertions.isEmpty() &&
                    extraction.before == "<JinJing>" && extraction.after == "</JinJing>")
                val mutation = sequence.mutate
                check(mutation.method == NetworkMethod.POST && mutation.destination.origin == request.destination.origin &&
                    mutation.destination.path.size == 2 && (mutation.destination.path[0] as? SourcePolicyValue.Literal)?.value == "inc" &&
                    (mutation.destination.path[1] as? SourcePolicyValue.Literal)?.value == "mem_favorite.php" &&
                    mutation.destination.query.isEmpty() && mutation.destination.queryEncoding == SourcePolicyQueryEncoding.UTF8 &&
                    mutation.body == null && mutation.decode == DecodeMode.UTF8 && sameNullableUri(mutation.referrer, root) && mutation.redirects.isEmpty())
                check(mutation.headers.size == 1 && mutation.headers.single().let {
                    it.name == "authorization" && it.prefix.isEmpty() && it.slot == slot.id
                })
            }
        }

        /** Private JSON extraction is anchored to an admitted, natively projected complete read. */
        private fun favoriteReadPreflight(favorite: SourcePolicyFavorites, sequence: SourcePolicyFavoriteSequence): Boolean {
            if (favorite.nativeRouting == null || favorite.writeIdentity != null || favorite.read.publicResponseView == null) return false
            val preflight = sequence.preflight ?: return false
            val request = preflight.request; val read = favorite.read
            val response = preflight.response
            return sameCompleteRead(sequence.stateRead, read) && sameCompleteRead(sequence.verifyRead, read) &&
                request.method == NetworkMethod.GET && request.body == null && request.headers.isEmpty() &&
                request.accept == null && request.publicResponseView == null && request.decode == read.decode &&
                sameFirstPageUri(request.destination, read.destination) &&
                (if (request.referrer == null || read.referrer == null) request.referrer == null && read.referrer == null else
                    sameFirstPageUri(request.referrer, read.referrer)) &&
                request.redirects.size == read.redirects.size && request.redirects.indices.all { sameFirstPageUri(request.redirects[it], read.redirects[it]) } &&
                response.statuses.size == 1 && response.statuses.single() == 200 && response.maxFields == 2 &&
                response.mediaType == "application/json" && response.slots.size == 1 && response.identityAssertions.size == 1 &&
                (response.slots.single().extract as? SourcePolicyExtraction.JsonStringField)?.path == favoriteTokenPath &&
                response.identityAssertions.single().binding == SourcePolicyBindingName.ACCOUNT_ID &&
                (response.identityAssertions.single().extract as? SourcePolicyExtraction.JsonStringField)?.path == favoriteAccountPath
        }

        private fun sameFirstPageUri(actual: SourcePolicyUri, read: SourcePolicyUri): Boolean {
            fun value(a: SourcePolicyValue, b: SourcePolicyValue): Boolean = when (b) {
                is SourcePolicyValue.Literal -> sameValue(a, b)
                is SourcePolicyValue.Binding -> when (b.name) {
                    SourcePolicyBindingName.PAGE -> b.type == SourcePolicyBindingType.POSITIVE_INTEGER &&
                        a is SourcePolicyValue.Literal && a.value == "1"
                    SourcePolicyBindingName.ACCOUNT_ID -> b.type == SourcePolicyBindingType.ID && sameValue(a, b)
                    else -> false
                }
                else -> false
            }
            return actual.origin == read.origin && actual.queryEncoding == read.queryEncoding && actual.path.size == read.path.size &&
                actual.path.indices.all { value(actual.path[it], read.path[it]) } && actual.query.size == read.query.size &&
                actual.query.indices.all { index ->
                    val a = actual.query[index]; val b = read.query[index]
                    a.name == b.name && a.presence == SourcePolicyPresence.REQUIRED && b.presence == SourcePolicyPresence.REQUIRED && value(a.value, b.value)
                }
        }

        private fun sameJsonReadPreflight(a: SourcePolicyPreflight, b: SourcePolicyPreflight): Boolean {
            val x = a.response; val y = b.response
            val slot = x.slots.single(); val other = y.slots.single()
            val assertion = x.identityAssertions.single(); val otherAssertion = y.identityAssertions.single()
            return sameCompleteRead(a.request, b.request) && x.statuses == y.statuses && x.mediaType == y.mediaType &&
                x.maxBytes == y.maxBytes && x.maxFields == y.maxFields && slot.id == other.id && slot.maxBytes == other.maxBytes &&
                slot.lifetimeMs == other.lifetimeMs && (slot.extract as SourcePolicyExtraction.JsonStringField).path ==
                    (other.extract as SourcePolicyExtraction.JsonStringField).path && assertion.binding == otherAssertion.binding &&
                assertion.maxBytes == otherAssertion.maxBytes && (assertion.extract as SourcePolicyExtraction.JsonStringField).path ==
                    (otherAssertion.extract as SourcePolicyExtraction.JsonStringField).path
        }

        private fun extract(obj: JsonObject, media: String): SourcePolicyExtraction = when (obj.string("kind")) {
            "literalMarkers" -> {
                obj.keysExactly("kind", "before", "after")
                val before = obj.string("before", 1, 256); val after = obj.string("after", 1, 256)
                check(before != after)
                SourcePolicyExtraction.LiteralMarkers(before, after)
            }
            "jsonStringField" -> {
                obj.keysExactly("kind", "path"); check(media == "application/json")
                SourcePolicyExtraction.JsonStringField(obj.array("path", 1, 8).map { it.stringValue(1, 64) }.immutable())
            }
            "htmlHiddenField" -> {
                obj.keysExactly("kind", "name", "formStart", "formEnd"); check(media == "text/html")
                val start = obj.string("formStart", 1, 256); val end = obj.string("formEnd", 1, 256)
                check(start != end)
                SourcePolicyExtraction.HtmlHiddenField(obj.string("name", 1, 64), start, end)
            }
            "htmlBoundFormHiddenField" -> {
                obj.keysExactly("kind", "version", "formId", "name"); obj.integer("version", 1, 1)
                check(media == "text/html")
                val form = obj.obj("formId"); form.keysExactly("binding", "prefix", "suffix")
                val binding = SourcePolicyBindingName.entries.single { it.wireValue == form.string("binding") }
                check(binding in setOf(SourcePolicyBindingName.BOOK_ID, SourcePolicyBindingName.RECORD_ID))
                val prefix = form.string("prefix", 0, 64); val suffix = form.string("suffix", 0, 64)
                check(bookUrlPartPattern.matches(prefix) && bookUrlPartPattern.matches(suffix))
                SourcePolicyExtraction.HtmlBoundFormHiddenField(binding, prefix, suffix, obj.string("name", 1, 64))
            }
            else -> error("Unsupported extraction")
        }

        private enum class SurfaceRole { PRIMARY, REFERRER, REDIRECT }
        private class Stage(val request: SourcePolicyRequest, val nativeRead: Boolean = false, val favoriteRead: Boolean = false,
            val operation: SourcePolicyNativeReadOperation? = null, val directoryChapter: Boolean = false,
            val favoriteSequence: SourcePolicyFavoriteSequence? = null, val favoriteAction: String? = null,
            val credentialBound: Boolean = false, val readPreflight: SourcePolicyPreflight? = null, val readFamily: SourcePolicyRequest? = null) {
            val readOnly: Boolean get() = nativeRead || favoriteRead
            val surfaces: List<Pair<SurfaceRole, SourcePolicyUri>> = buildList {
                add(SurfaceRole.PRIMARY to request.destination)
                request.referrer?.let { add(SurfaceRole.REFERRER to it) }
                request.redirects.forEach { add(SurfaceRole.REDIRECT to it) }
            }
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

        fun rejectUnrelatedOverlap(account: SourcePolicyRead?, history: SourcePolicyRead?, favorites: SourcePolicyFavorites?, nativeReads: SourcePolicyNativeReads?) {
            val stages = buildList {
                account?.let { add(Stage(it.read, nativeRead = true)) }
                history?.let { add(Stage(it.read, nativeRead = true)) }
                nativeReads?.routes?.forEach { add(Stage(it.read, nativeRead = true, operation = it.operation, directoryChapter = it.directoryChapterFamily == "wenku8")) }
                favorites?.let { favorite ->
                    add(Stage(favorite.read, nativeRead = true, favoriteRead = true))
                    listOf("add" to favorite.add, "remove" to favorite.remove).forEach { (action, sequence) ->
                        if (sequence == null) return@forEach
                        val opted = favorite.nativeRouting != null
                        add(Stage(sequence.stateRead, nativeRead = opted && sameCompleteRead(sequence.stateRead, favorite.read), favoriteRead = true))
                        add(Stage(sequence.verifyRead, nativeRead = opted && sameCompleteRead(sequence.verifyRead, favorite.read), favoriteRead = true))
                        val routing = sequence.takeIf { opted }
                        sequence.preflight?.let { add(Stage(it.request, favoriteSequence = routing, favoriteAction = action.takeIf { opted },
                            credentialBound = favorite.writeIdentity != null,
                            readPreflight = it.takeIf { favoriteReadPreflight(favorite, sequence) }, readFamily = favorite.read)) }
                        add(Stage(sequence.mutate, favoriteSequence = routing, favoriteAction = action.takeIf { opted },
                            credentialBound = favorite.writeIdentity != null, readFamily = favorite.read))
                    }
                }
            }
            for (left in stages.indices) for (right in left + 1 until stages.size) {
                val a = stages[left]
                val b = stages[right]
                for ((firstRole, first) in a.surfaces) for ((secondRole, second) in b.surfaces) {
                    if (!overlaps(first, second)) continue
                    // The complete closed external path family belongs exclusively to directory-proven chapters.
                    check(!a.directoryChapter && !b.directoryChapter)
                    val favoriteReuse = a.favoriteRead && b.favoriteRead && sameCompleteRead(a.request, b.request)
                    val sharedReferrer = a.readOnly && b.readOnly && firstRole == SurfaceRole.REFERRER &&
                        secondRole == SurfaceRole.REFERRER && immutableUri(first) && sameUri(first, second)
                    val sharedPrimary = a.nativeRead && b.nativeRead && firstRole == SurfaceRole.PRIMARY &&
                        secondRole == SurfaceRole.PRIMARY && (!queriesOverlap(first, second) || sameReadObservation(a.request, b.request))
                    val sameBookReferrer = ((a.operation == SourcePolicyNativeReadOperation.CHAPTER && firstRole == SurfaceRole.REFERRER &&
                        b.operation in setOf(SourcePolicyNativeReadOperation.DETAIL, SourcePolicyNativeReadOperation.DIRECTORY, SourcePolicyNativeReadOperation.UPDATE_CHECK) && secondRole == SurfaceRole.PRIMARY) ||
                        (b.operation == SourcePolicyNativeReadOperation.CHAPTER && secondRole == SurfaceRole.REFERRER &&
                            a.operation in setOf(SourcePolicyNativeReadOperation.DETAIL, SourcePolicyNativeReadOperation.DIRECTORY, SourcePolicyNativeReadOperation.UPDATE_CHECK) && firstRole == SurfaceRole.PRIMARY)) &&
                        a.request.redirects.isEmpty() && b.request.redirects.isEmpty() && sameUri(first, second) &&
                        first.query.all { it.presence == SourcePolicyPresence.REQUIRED } &&
                        (first.path.flatMap { it.leaves() } + first.query.map { it.value }).filterNot { it is SourcePolicyValue.Literal }
                            .let { it.size == 1 && it.single() is SourcePolicyValue.Binding &&
                                (it.single() as SourcePolicyValue.Binding).name == SourcePolicyBindingName.BOOK_ID }
                    val nativeWritePrimary = firstRole == SurfaceRole.PRIMARY && secondRole == SurfaceRole.PRIMARY &&
                        nativeWriteRouting(a, b)
                    val authorWritePrimary = firstRole == SurfaceRole.PRIMARY && secondRole == SurfaceRole.PRIMARY &&
                        ((a.nativeRead && a.operation == SourcePolicyNativeReadOperation.SEARCH_AUTHOR && b.favoriteSequence != null && b.readPreflight == null) ||
                            (b.nativeRead && b.operation == SourcePolicyNativeReadOperation.SEARCH_AUTHOR && a.favoriteSequence != null && a.readPreflight == null)) &&
                        first.query.all { it.presence == SourcePolicyPresence.REQUIRED } &&
                        second.query.all { it.presence == SourcePolicyPresence.REQUIRED } && first.query.any { field ->
                            val literal = field.value as? SourcePolicyValue.Literal
                            literal != null && second.query.any { other ->
                                other.name == field.name && other.value is SourcePolicyValue.Literal && other.value.value != literal.value
                            }
                        }
                    val credentialPrimary = firstRole == SurfaceRole.PRIMARY && secondRole == SurfaceRole.PRIMARY &&
                        ((a.credentialBound && b.credentialBound && a.favoriteAction != b.favoriteAction &&
                            sameUri(first, second) && a.request.method == b.request.method) ||
                            credentialBookRead(a, b) || credentialBookRead(b, a))
                    val credentialReferrer = firstRole == SurfaceRole.PRIMARY && secondRole == SurfaceRole.REFERRER && credentialChapterReferrer(a, b) ||
                        secondRole == SurfaceRole.PRIMARY && firstRole == SurfaceRole.REFERRER && credentialChapterReferrer(b, a)
                    val credentialRootReferrer = firstRole == SurfaceRole.REFERRER && secondRole == SurfaceRole.REFERRER &&
                        (credentialFavoriteRoot(a, b, first, second) || credentialFavoriteRoot(b, a, second, first))
                    val jsonReadPrimary = firstRole == SurfaceRole.PRIMARY && secondRole == SurfaceRole.PRIMARY &&
                        (jsonFavoriteRead(a, b) || jsonFavoriteRead(b, a) || a.readPreflight != null && b.readPreflight != null &&
                            sameJsonReadPreflight(a.readPreflight, b.readPreflight))
                    val jsonRootReferrer = firstRole == SurfaceRole.REFERRER && secondRole == SurfaceRole.REFERRER &&
                        (jsonFavoriteRoot(a, b, first, second) || jsonFavoriteRoot(b, a, second, first))
                    check(favoriteReuse || sharedReferrer || sharedPrimary || sameBookReferrer || nativeWritePrimary || authorWritePrimary || credentialPrimary || credentialReferrer || credentialRootReferrer || jsonReadPrimary || jsonRootReferrer)
                }
            }
        }
        private fun jsonFavoriteRead(preflight: Stage, read: Stage): Boolean {
            val family = preflight.readFamily ?: return false
            return preflight.readPreflight != null && read.nativeRead && overlaps(family.destination, read.request.destination) &&
                (!queriesOverlap(family.destination, read.request.destination) || sameReadObservation(family, read.request))
        }
        private fun jsonFavoriteRoot(preflight: Stage, other: Stage, first: SourcePolicyUri, second: SourcePolicyUri): Boolean {
            val family = preflight.readFamily ?: return false
            return preflight.readPreflight != null && first.origin == family.destination.origin && first.path.isEmpty() &&
                first.query.isEmpty() && first.queryEncoding == SourcePolicyQueryEncoding.UTF8 && sameNullableUri(family.referrer, first) &&
                sameUri(first, second) && (other.readOnly || other.readPreflight?.let { sameJsonReadPreflight(preflight.readPreflight, it) } == true)
        }
        private fun credentialFavoriteRoot(write: Stage, other: Stage, first: SourcePolicyUri, second: SourcePolicyUri): Boolean {
            val family = write.readFamily ?: return false
            return write.credentialBound && first.origin == family.destination.origin && first.path.isEmpty() &&
                first.query.isEmpty() && first.queryEncoding == SourcePolicyQueryEncoding.UTF8 && sameNullableUri(family.referrer, first) &&
                sameUri(first, second) && (other.readOnly || other.credentialBound &&
                    other.readFamily?.let { sameCompleteRead(family, it) } == true)
        }
        /** Closed co-location, not disjointness: opaque IDs still reserve the whole segment family. */
        private fun credentialBookCounterpart(preflight: SourcePolicyUri, public: SourcePolicyUri): Boolean {
            if (sameUri(preflight, public)) return true
            if (preflight.origin != public.origin || public.queryEncoding != SourcePolicyQueryEncoding.UTF8 ||
                public.query.isNotEmpty() || public.path.size != 2 || (public.path[0] as? SourcePolicyValue.Literal)?.value != "detail") return false
            val parts = (public.path[1] as? SourcePolicyValue.Template)?.parts ?: return false
            val book = parts.firstOrNull() as? SourcePolicyValue.Binding ?: return false
            return parts.size == 2 && book.name == SourcePolicyBindingName.BOOK_ID && book.type == SourcePolicyBindingType.ID &&
                (parts[1] as? SourcePolicyValue.Literal)?.value == ".html"
        }
        private fun credentialBookRead(preflight: Stage, read: Stage): Boolean =
            preflight.credentialBound && preflight.request === preflight.favoriteSequence?.preflight?.request && read.nativeRead &&
                read.operation in setOf(SourcePolicyNativeReadOperation.DETAIL, SourcePolicyNativeReadOperation.DIRECTORY, SourcePolicyNativeReadOperation.UPDATE_CHECK) &&
                read.request.method == NetworkMethod.GET && read.request.body == null && read.request.headers.isEmpty() &&
                (read.request.referrer == null || read.request.referrer.let { it.origin == read.request.destination.origin &&
                    it.path.isEmpty() && it.query.isEmpty() && it.queryEncoding == SourcePolicyQueryEncoding.UTF8 }) &&
                read.request.redirects.isEmpty() && credentialBookCounterpart(preflight.request.destination, read.request.destination)
        private fun credentialChapterReferrer(preflight: Stage, read: Stage): Boolean =
            preflight.credentialBound && preflight.request === preflight.favoriteSequence?.preflight?.request && read.nativeRead &&
                !read.directoryChapter && read.operation == SourcePolicyNativeReadOperation.CHAPTER && read.request.method == NetworkMethod.GET &&
                read.request.body == null && read.request.headers.isEmpty() && read.request.redirects.isEmpty() &&
                read.request.referrer?.let { credentialBookCounterpart(preflight.request.destination, it) } == true
        private fun nativeWriteRouting(a: Stage, b: Stage): Boolean {
            val first = a.favoriteSequence ?: return false
            val second = b.favoriteSequence ?: return false
            val left = a.request; val right = b.request
            if (a.favoriteAction != b.favoriteAction) {
                return left.destination.query.all { it.presence == SourcePolicyPresence.REQUIRED } &&
                    right.destination.query.all { it.presence == SourcePolicyPresence.REQUIRED } &&
                    !queriesOverlap(left.destination, right.destination)
            }
            if (first !== second) return false
            val preflight = first.preflight?.request ?: return false
            val mutation = first.mutate
            if (!(left === preflight && right === mutation || right === preflight && left === mutation)) return false
            return preflight.method == NetworkMethod.GET && preflight.body == null && preflight.headers.isEmpty() &&
                mutation.method == NetworkMethod.POST && sameUri(preflight.destination, mutation.destination) &&
                preflight.decode == mutation.decode && preflight.accept == mutation.accept && samePublicView(preflight, mutation) &&
                sameNullableUri(preflight.referrer, mutation.referrer) && preflight.redirects.isEmpty() && mutation.redirects.isEmpty()
        }


        private fun immutableUri(uri: SourcePolicyUri): Boolean = uri.path.all { it is SourcePolicyValue.Literal } &&
            uri.query.all { it.value is SourcePolicyValue.Literal && it.presence == SourcePolicyPresence.REQUIRED }

        private fun sameReadObservation(a: SourcePolicyRequest, b: SourcePolicyRequest): Boolean =
            a.method == NetworkMethod.GET && b.method == NetworkMethod.GET && a.body == null && b.body == null &&
                a.headers.isEmpty() && b.headers.isEmpty() && a.decode == b.decode && a.accept == b.accept && samePublicView(a, b) &&
                a.destination.queryEncoding == b.destination.queryEncoding && sameNullableUri(a.referrer, b.referrer) &&
                a.redirects.size == b.redirects.size && a.redirects.indices.all { sameUri(a.redirects[it], b.redirects[it]) }

        private fun queriesOverlap(a: SourcePolicyUri, b: SourcePolicyUri): Boolean {
            // Conditional cursor fields make intersection conservative; never mistake an alias for disjointness.
            if (a.query.any { it.presence == SourcePolicyPresence.WHEN_PRESENT } || b.query.any { it.presence == SourcePolicyPresence.WHEN_PRESENT }) return true
            return a.query.size == b.query.size && a.query.indices.all {
                a.query[it].name == b.query[it].name && valuesOverlap(a.query[it].value, b.query[it].value)
            }
        }

        private fun sameCompleteRead(a: SourcePolicyRequest, b: SourcePolicyRequest): Boolean =
            a.method == NetworkMethod.GET && b.method == NetworkMethod.GET && a.body == null && b.body == null &&
                a.headers.isEmpty() && b.headers.isEmpty() && a.decode == b.decode && a.accept == b.accept && samePublicView(a, b) && sameUri(a.destination, b.destination) &&
                sameNullableUri(a.referrer, b.referrer) && a.redirects.size == b.redirects.size &&
                a.redirects.indices.all { sameUri(a.redirects[it], b.redirects[it]) }

        private fun samePublicView(a: SourcePolicyRequest, b: SourcePolicyRequest): Boolean =
            a.publicResponseView?.version == b.publicResponseView?.version && a.publicResponseView?.profile == b.publicResponseView?.profile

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
            is SourcePolicyValue.Secret -> b is SourcePolicyValue.Secret && a.slot == b.slot
            is SourcePolicyValue.FilterValue -> b is SourcePolicyValue.FilterValue && a.id == b.id && a.defaultValue == b.defaultValue
            is SourcePolicyValue.Template -> b is SourcePolicyValue.Template && a.parts.size == b.parts.size &&
                a.parts.indices.all { sameValue(a.parts[it], b.parts[it]) }
        }

        private fun overlaps(a: SourcePolicyUri, b: SourcePolicyUri): Boolean = a.origin.canonical == b.origin.canonical &&
            a.path.size == b.path.size && a.path.indices.all { valuesOverlap(a.path[it], b.path[it]) }

        private fun valuesOverlap(left: SourcePolicyValue, right: SourcePolicyValue): Boolean = when {
            left is SourcePolicyValue.Template || right is SourcePolicyValue.Template ->
                fixedEdgesOverlap(left, right, fromEnd = false) && fixedEdgesOverlap(left, right, fromEnd = true)
            left is SourcePolicyValue.Literal && right is SourcePolicyValue.Literal -> left.value == right.value
            left is SourcePolicyValue.Binding && right is SourcePolicyValue.Literal -> accepts(left, right.value)
            right is SourcePolicyValue.Binding && left is SourcePolicyValue.Literal -> accepts(right, left.value)
            left is SourcePolicyValue.Binding && right is SourcePolicyValue.Binding ->
                !(left.type == SourcePolicyBindingType.ACTION && right.type == SourcePolicyBindingType.POSITIVE_INTEGER ||
                    right.type == SourcePolicyBindingType.ACTION && left.type == SourcePolicyBindingType.POSITIVE_INTEGER)
            left is SourcePolicyValue.FilterValue || right is SourcePolicyValue.FilterValue -> true
            else -> false
        }

        private fun edgeLiteral(value: SourcePolicyValue, index: Int): String? = when (value) {
            is SourcePolicyValue.Template -> (value.parts.getOrNull(index) as? SourcePolicyValue.Literal)?.value
            is SourcePolicyValue.Literal -> if (index == 0) value.value else null
            else -> null
        }

        private fun fixedEdgesOverlap(left: SourcePolicyValue, right: SourcePolicyValue, fromEnd: Boolean): Boolean {
            // Only incompatible fixed edges prove disjointness; variable interiors remain conservative.
            var leftPart = if (fromEnd && left is SourcePolicyValue.Template) left.parts.lastIndex else 0
            var rightPart = if (fromEnd && right is SourcePolicyValue.Template) right.parts.lastIndex else 0
            var leftOffset = 0
            var rightOffset = 0
            val step = if (fromEnd) -1 else 1
            while (true) {
                val a = edgeLiteral(left, leftPart)
                val b = edgeLiteral(right, rightPart)
                if (a == null || b == null) return !(a == null && left is SourcePolicyValue.Literal && b != null ||
                    b == null && right is SourcePolicyValue.Literal && a != null)
                val aIndex = if (fromEnd) a.lastIndex - leftOffset else leftOffset
                val bIndex = if (fromEnd) b.lastIndex - rightOffset else rightOffset
                if (a[aIndex] != b[bIndex]) return false
                if (++leftOffset == a.length) { leftOffset = 0; leftPart += step }
                if (++rightOffset == b.length) { rightOffset = 0; rightPart += step }
            }
        }

        private fun accepts(binding: SourcePolicyValue.Binding, literal: String): Boolean = when (binding.type) {
            SourcePolicyBindingType.POSITIVE_INTEGER -> positiveIntegerPattern.matches(literal) && (literal.toLongOrNull() ?: 0L) in 1L..1_000_000_000L
            SourcePolicyBindingType.ACTION -> literal in setOf("add", "remove")
            else -> true
        }
    }

    private fun normalizeHeaders(element: JsonElement): JsonElement = when (element) {
        is JsonObject -> JsonObject(element.mapValues { (key, value) ->
            if (key == "headers") JsonArray((value as JsonArray).map { header ->
                val obj = header as JsonObject
                JsonObject(obj + ("name" to JsonPrimitive(obj.string("name").lowercase(Locale.ROOT))))
            }) else normalizeHeaders(value)
        })
        is JsonArray -> JsonArray(element.map(::normalizeHeaders))
        else -> element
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
