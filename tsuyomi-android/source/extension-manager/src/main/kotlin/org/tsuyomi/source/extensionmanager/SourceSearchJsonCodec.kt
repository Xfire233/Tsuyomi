/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.source.extensionmanager

import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.HttpsOrigin
import org.tsuyomi.shared.sourcecontract.MediaPurpose
import org.tsuyomi.shared.sourcecontract.ReaderResourceRef
import org.tsuyomi.shared.sourcecontract.NetworkCacheMode
import org.tsuyomi.shared.sourcecontract.NetworkMethod
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceNetworkRequest
import org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor
import org.tsuyomi.shared.sourcecontract.SourceSearchFilter
import org.tsuyomi.shared.sourcecontract.SourceSearchFilterOption
import org.tsuyomi.shared.sourcecontract.SourceSearchFilterScope
import org.tsuyomi.shared.sourcecontract.SourceSearchKind
import org.tsuyomi.shared.sourcecontract.SourceSearchPage
import org.tsuyomi.shared.sourcecontract.SourceSearchRequest

/** A live SDK handle, never serialized. Equality is identity and all payloads are redacted. */
class PausedSourceSearch internal constructor(
    val request: SourceSearchRequest,
    val networkRequest: SourceNetworkRequest,
    val step: Int,
    val handleId: String,
    private val verificationRequired: Boolean,
    internal val retryBudget: SourceReadRetryBudget? = null,
    internal val automaticReadRecovery: Boolean = false,
) {
    val automaticResumeAllowed: Boolean get() = networkRequest.method == NetworkMethod.GET
    val foregroundPageEligible: Boolean get() = verificationRequired && automaticResumeAllowed

    override fun toString(): String = "PausedSourceSearch(sourceId=${request.sourceId}, step=$step)"
}

/** Normalized in-memory result; claiming it succeeds once against the same still-live handle. */
class PreparedPausedSearchPage internal constructor(val page: SourceSearchPage, private val claimHandle: () -> Boolean) {
    fun claim(): Boolean = claimHandle()
}

internal object SourceSearchJsonCodec {
    private val json = Json { ignoreUnknownKeys = false; isLenient = false }

    fun decode(text: String): JsonObject {
        require(text.encodeToByteArray().size <= 256 * 1024) { "Search JSON exceeds byte limit" }
        StrictJson.validate(text, maxDepth = 16)
        return json.parseToJsonElement(text).jsonObject
    }

    fun descriptor(root: JsonObject, expectedSourceId: String, version: Int = 1): SourceSearchDescriptor {
        val fields = setOf("schemaVersion", "sourceId", "queryKinds", "filters", "authorRequiresId", "directoryAvailable")
        root.shape(if (version == 2) fields + "automaticReadRecovery" else fields, emptySet())
        require(root.integer("schemaVersion") == version)
        return SourceSearchDescriptor(
            schemaVersion = root.integer("schemaVersion"),
            sourceId = root.string("sourceId").also { require(it == expectedSourceId) { "Descriptor source mismatch" } },
            queryKinds = root.array("queryKinds").map { element ->
                SourceSearchKind.entries.single { it.wireValue == element.literal() }
            },
            filters = root.array("filters").map { element ->
                val filter = element.jsonObject
                filter.exact("id", "label", "scope", "options", "defaultValue")
                SourceSearchFilter(
                    id = filter.string("id"), label = filter.string("label"),
                    scope = SourceSearchFilterScope.entries.single { it.wireValue == filter.string("scope") },
                    options = filter.array("options").map { option ->
                        option.jsonObject.also { it.exact("value", "label") }.let {
                            SourceSearchFilterOption(it.string("value"), it.string("label"))
                        }
                    },
                    defaultValue = filter.string("defaultValue"),
                )
            },
            authorRequiresId = root.boolean("authorRequiresId"),
            directoryAvailable = root.boolean("directoryAvailable"),
            automaticReadRecovery = version == 2 && root.boolean("automaticReadRecovery"),
        )
    }

    fun request(request: SourceSearchRequest, version: Int = request.schemaVersion): JsonObject = JsonObject(linkedMapOf(
        "schemaVersion" to JsonPrimitive(version),
        "sourceId" to JsonPrimitive(request.sourceId), "requestId" to JsonPrimitive(request.requestId),
        "kind" to JsonPrimitive(request.kind.wireValue), "value" to JsonPrimitive(request.value),
        "authorId" to (request.authorId?.let(::JsonPrimitive) ?: JsonNull),
        "filters" to JsonObject(request.filters.mapValues { JsonPrimitive(it.value) }),
        "cursor" to (request.cursor?.let(::JsonPrimitive) ?: JsonNull),
    ))

    fun terminalPage(root: JsonObject, request: SourceSearchRequest, origins: Set<HttpsOrigin>, descriptor: SourceSearchDescriptor): SourceSearchPage {
        root.exact("kind", "page")
        require(root.string("kind") == "page") { "Search step is not a terminal result" }
        return page(root.getValue("page").jsonObject, request, origins, descriptor.schemaVersion).also {
            require(!descriptor.authorRequiresId || it.items.all { item ->
                item.authorReference?.let { reference -> reference.id != null } != false
            }) { "Missing source author ID" }
        }
    }

    fun page(root: JsonObject, request: SourceSearchRequest, origins: Set<HttpsOrigin>, version: Int = 1): SourceSearchPage {
        root.exact("schemaVersion", "sourceId", "requestId", "items", "nextCursor")
        require(root.integer("schemaVersion") == version)
        require(root.string("sourceId") == request.sourceId && root.string("requestId") == request.requestId) {
            "Search page attempt mismatch"
        }
        return SourceSearchPage(
            sourceId = root.string("sourceId"), requestId = root.string("requestId"),
            schemaVersion = root.integer("schemaVersion"),
            items = root.array("items").also { require(it.size <= 100) }.map { element ->
                summary(element.jsonObject, origins, version)
            },
            nextCursor = root.nullableString("nextCursor"),
        )
    }

    fun summary(root: JsonObject, origins: Set<HttpsOrigin>, version: Int = 1): SourceBookSummary {
        root.shape(setOf("sourceId", "remoteBookId", "title", "author", if (version == 2) "cover" else "coverUrl", "canonicalUrl"),
            setOf("remoteTargetId", "authorReference"))
        val cover = if (version == 2) root.getValue("cover").takeUnless { it == JsonNull }?.jsonObject?.let { media(it, origins) }
            else root.nullableString("coverUrl")?.also { admitUrl(it, origins) }?.let {
                ReaderResourceRef.RemoteHttps(it, MediaPurpose.SOURCE_AUTHENTICATED)
            }
        return SourceBookSummary(
            identity = BookIdentity.Remote(root.string("sourceId"), root.string("remoteBookId")),
            title = root.string("title"), author = root.nullableString("author"),
            coverUrl = cover?.url,
            canonicalUrl = root.string("canonicalUrl").also { admitUrl(it, origins) },
            remoteTargetId = root.optionalString("remoteTargetId"),
            authorReference = authorReference(root["authorReference"]),
            coverPurpose = cover?.purpose ?: if (version == 2) MediaPurpose.PUBLIC else MediaPurpose.SOURCE_AUTHENTICATED,
        )
    }

    fun media(root: JsonObject, origins: Set<HttpsOrigin>): ReaderResourceRef.RemoteHttps {
        root.shape(setOf("url"), setOf("purpose"))
        val purpose = root["purpose"]?.let { MediaPurpose.fromWire(root.string("purpose")) } ?: MediaPurpose.PUBLIC
        val media = ReaderResourceRef.RemoteHttps(root.string("url"), purpose)
        if (purpose == MediaPurpose.SOURCE_AUTHENTICATED) admitUrl(media.url, origins)
        return media
    }

    fun admitRead(root: JsonObject, origins: Set<HttpsOrigin>): SourceNetworkRequest {
        root.exact("request", "semantics", "automaticReadRecovery")
        require(root.string("semantics") == "read-only")
        root.boolean("automaticReadRecovery")
        return admitReadRequest(root.getValue("request").jsonObject, origins)
    }

    fun admitNativeRead(root: JsonObject, origins: Set<HttpsOrigin>): SourceNetworkRequest {
        require("headers" in root) { "Unexpected search fields" }
        return admitReadRequest(root, origins)
    }

    private fun admitReadRequest(root: JsonObject, origins: Set<HttpsOrigin>): SourceNetworkRequest {
        root.shape(setOf("url", "method", "decode", "cache"),
            setOf("headers", "query", "queryEncoding", "form", "utf8Body", "semanticCacheKey", "referrerUrl"))
        val built = parseRequest(root)
        require(built.method == NetworkMethod.GET || built.method == NetworkMethod.POST)
        require(built.method != NetworkMethod.GET || built.form == null && built.utf8Body == null)
        admitUrl(built.url, origins)
        built.referrerUrl?.let { admitUrl(it, origins) }
        return built.copy(cache = NetworkCacheMode.NETWORK_ONLY, semanticCacheKey = null)
    }

    fun authorReference(element: JsonElement?): SourceAuthorReference? {
        if (element == null || element == JsonNull) return null
        return element.jsonObject.also { it.exact("sourceId", "id", "name") }.let {
            SourceAuthorReference(it.string("sourceId"), it.nullableString("id"), it.string("name"))
        }
    }

    fun admitGet(root: JsonObject, origins: Set<HttpsOrigin>): SourceNetworkRequest {
        root.shape(setOf("url", "method", "decode", "cache"), setOf("headers", "form", "utf8Body",
            "semanticCacheKey", "referrerUrl", "query", "queryEncoding"))
        root.string("url")
        root.string("method")
        root.string("decode")
        root.string("cache")
        root["headers"]?.jsonObject?.values?.forEach { it.literal() }
        root["query"]?.takeUnless { it == JsonNull }?.jsonArray?.forEach {
            it.jsonObject.also { parameter -> parameter.exact("name", "value") }.values.forEach { value -> value.literal() }
        }
        root.optionalString("semanticCacheKey")
        root.optionalString("referrerUrl")
        root.optionalString("queryEncoding")
        val built = parseRequest(root)
        require(built.method == NetworkMethod.GET && built.form == null && built.utf8Body == null) { "Search must be GET" }
        admitUrl(built.url, origins)
        built.referrerUrl?.let { admitUrl(it, origins) }
        // Never honor source-provided cache/semantic keys: tokens and raw responses are memory-only.
        return built.copy(cache = NetworkCacheMode.NETWORK_ONLY, semanticCacheKey = null)
    }

    class OriginNotGranted : IllegalArgumentException("Search URL origin not granted")

    fun admitUrl(value: String, origins: Set<HttpsOrigin>) {
        require(value.length in 1..4096) { "Invalid search URL length" }
        val uri = URI(value)
        require(uri.scheme.equals("https", true) && uri.userInfo == null && uri.rawFragment == null && !uri.host.isNullOrBlank()) {
            "Unsafe search URL"
        }
        val origin = HttpsOrigin("https://${uri.host}${if (uri.port == -1) "" else ":${uri.port}"}")
        if (origins.none { it.canonical == origin.canonical }) throw OriginNotGranted()
    }

    fun JsonObject.exact(vararg keys: String) = shape(keys.toSet(), emptySet())
    fun JsonObject.shape(required: Set<String>, optional: Set<String>) {
        require(keys.containsAll(required) && keys.all { it in required || it in optional }) { "Unexpected search fields" }
    }
    fun JsonObject.string(key: String): String = requireNotNull(this[key]).literal()
    fun JsonObject.nullableString(key: String): String? = requireNotNull(this[key]).let { if (it == JsonNull) null else it.literal() }
    fun JsonObject.optionalString(key: String): String? = this[key]?.let { if (it == JsonNull) null else it.literal() }
    fun JsonObject.array(key: String) = requireNotNull(this[key]).jsonArray
    fun JsonObject.integer(key: String): Int = requireNotNull((this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull)
    fun JsonObject.boolean(key: String): Boolean = requireNotNull((this[key] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull)
    private fun JsonElement.literal(): String {
        require(this is JsonPrimitive && isString) { "Expected search string" }
        return content
    }
}
