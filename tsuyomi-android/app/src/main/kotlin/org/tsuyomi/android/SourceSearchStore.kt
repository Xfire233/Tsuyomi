/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.android

import android.content.Context
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import org.tsuyomi.core.files.*
import org.tsuyomi.feature.search.SearchDraft
import org.tsuyomi.feature.search.SearchHistoryEntry
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceSearchKind

/** Only validated summaries and safe intent drafts persist; continuation/recovery is memory-only. */
internal class SourceSearchStore(context: Context) {
    private val context = context.applicationContext
    private val results by lazy { openSearchStorage { QuotaFileStore(StorageRoots.from(this.context), StorageRoot.CACHE,
        "normalized-aggregate-search", StorageQuota(4L * 1024 * 1024, 64)) } }
    private val history by lazy { openSearchStorage { QuotaFileStore(StorageRoots.from(this.context), StorageRoot.NO_BACKUP,
        "aggregate-search-history", StorageQuota(1024L * 1024, 1)) } }

    fun read(key: String): List<SourceBookSummary>? = searchStorageOrNull {
        results.read("$key.json")?.let { bytes -> decodeStoredValue {
            require(bytes.size <= MaxBytes)
            Json.parseToJsonElement(bytes.decodeToString()).jsonArray.map { SourceValueCodec.decodeSummary(it.jsonObject) }
                .also { require(it.size <= MaxItems && it.map { book -> book.identity }.distinct().size == it.size) }
        } }
    }

    suspend fun write(
        key: String,
        items: List<SourceBookSummary>,
        preflight: suspend () -> Unit = {},
        commit: suspend (() -> Unit) -> Unit = { it() },
    ): String? = withContext(Dispatchers.IO) {
        require(items.size <= MaxItems)
        val bytes = encodeItems(items)
        require(bytes.size <= MaxBytes)
        searchStorageOrNull {
            val digest = contentDigest(bytes)
            resultsLock.withLock { results.writeWithReservedQuota("$key.json", bytes, preflight, commit) }
            digest
        }
    }

    private fun loadHistory(): List<SearchHistoryEntry>? = searchStorageOrNull {
        val bytes = history.read("drafts.json") ?: return@searchStorageOrNull emptyList()
        decodeStoredValue {
            Json.parseToJsonElement(bytes.decodeToString()).jsonArray.take(20).mapNotNull { entry ->
                val value = entry.jsonObject
                decodeDraft(value.getValue("draft").jsonObject)?.takeIf { it.query.isNotBlank() }?.let { draft ->
                    SearchHistoryEntry(value.getValue("id").jsonPrimitive.content, draft.query, draft)
                }
            }
        }
    }

    suspend fun readHistory(): List<SearchHistoryEntry>? = historyLock.withLock {
        withContext(Dispatchers.IO) { loadHistory() }
    }

    suspend fun updateHistory(update: (List<SearchHistoryEntry>) -> List<SearchHistoryEntry>): List<SearchHistoryEntry>? =
        historyLock.withLock {
            withContext(Dispatchers.IO) {
                // Read the latest committed history, not a potentially stale route's projection.
                val previous = loadHistory() ?: return@withContext null
                val entries = update(previous)
                if (entries == previous) return@withContext previous
                val bytes = JsonArray(entries.take(20).map { entry -> buildJsonObject {
                    put("id", entry.id)
                    put("draft", encodeDraft(entry.draft))
                } }).toString().encodeToByteArray()
                searchStorageOrNull { history.write("drafts.json", bytes); entries }
            }
        }

    companion object {
        private val historyLock = Mutex()
        // Search owns all writers to the normalized aggregate-results namespace.
        private val resultsLock = Mutex()
        fun contentDigest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
        const val MaxItems = 2000
        const val MaxBytes = 4 * 1024 * 1024
        fun encodeItems(items: List<SourceBookSummary>): ByteArray =
            JsonArray(items.map(SourceValueCodec::encodeSummary)).toString().encodeToByteArray()

        fun itemBytes(item: SourceBookSummary): Int {
            val text = SourceValueCodec.encodeSummary(item).toString()
            var size = 0
            var index = 0
            while (index < text.length) {
                val character = text[index++]
                size += when {
                    character.code < 0x80 -> 1
                    character.code < 0x800 -> 2
                    Character.isHighSurrogate(character) && index < text.length && Character.isLowSurrogate(text[index]) -> { index++; 4 }
                    Character.isSurrogate(character) -> 1
                    else -> 3
                }
            }
            return size
        }

        fun cacheKey(draft: SearchDraft, source: UpdateSource): String = digest(buildString {
            append(encodeDraft(draft.copy(selectedSourceIds = setOf(source.lease.sourceId),
                sourceFilters = draft.sourceFilters.filterKeys { it == source.lease.sourceId })))
            append('\u0000'); append(source.lease.packageSha256)
            append('\u0000'); append(source.lease.sourceGeneration)
            append('\u0000'); append(source.lease.credentialRevision)
            source.lease.resultCacheScope?.let { append("\u0000owner-era\u0000"); append(it) }
        })

        fun digest(value: String): String = MessageDigest.getInstance("SHA-256")
            .digest(value.encodeToByteArray()).joinToString("") { "%02x".format(it.toInt() and 0xff) }

        fun safeDraft(draft: SearchDraft): SearchDraft? {
            if (draft.query.codePointCount(0, draft.query.length) !in 0..512 || draft.query.any(Char::isISOControl)) return null
            if (draft.selectedSourceIds?.size?.let { it > 16 } == true || draft.commonFilters.size > 16 || draft.sourceFilters.size > 16) return null
            if (runCatching { (draft.selectedSourceIds.orEmpty() + draft.sourceFilters.keys).forEach { org.tsuyomi.shared.sourcecontract.SourceId(it) } }.isFailure) return null
            if (draft.authorReference != null && draft.kind != SourceSearchKind.AUTHOR) return null
            val ascii = Regex("[A-Za-z0-9._-]{1,64}")
            if (draft.commonFilters.any { !ascii.matches(it.key) || !ascii.matches(it.value) } ||
                draft.sourceFilters.any { (_, values) -> values.size > 16 || values.any { !ascii.matches(it.key) || !ascii.matches(it.value) } }) return null
            // Never put credential-bearing links into SavedState/history, even as keyword text.
            if (draft.query.contains("://")) {
                val uri = runCatching { URI(draft.query) }.getOrNull() ?: return null
                if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null || uri.fragment != null) return null
                if (uri.rawQuery != null && !Regex("(?:mod=viewthread&)?tid=[0-9]+(?:&mod=viewthread)?").matches(uri.rawQuery)) return null
            }
            val authorReference = draft.authorReference
            return draft.copy(authorBindingInvalid = draft.authorBindingInvalid ||
                (authorReference?.id != null && draft.query != authorReference.name))
        }

        fun encodeDraft(draft: SearchDraft): JsonObject = buildJsonObject {
            put("query", draft.query); put("kind", draft.kind.wireValue)
            put("sources", draft.selectedSourceIds?.let { JsonArray(it.sorted().map(::JsonPrimitive)) } ?: JsonNull)
            put("common", stringMap(draft.commonFilters))
            put("source", JsonObject(draft.sourceFilters.toSortedMap().mapValues { stringMap(it.value) }))
            put("authorInvalid", draft.authorBindingInvalid)
            draft.authorReference?.let { author -> put("author", buildJsonObject {
                put("sourceId", author.sourceId); put("id", author.id?.let(::JsonPrimitive) ?: JsonNull); put("name", author.name)
            }) }
        }

        fun decodeDraft(value: JsonObject): SearchDraft? = runCatching {
            val author = value["author"]?.jsonObject?.let {
                SourceAuthorReference(it.getValue("sourceId").jsonPrimitive.content,
                    it["id"]?.takeUnless { id -> id is JsonNull }?.jsonPrimitive?.content, it.getValue("name").jsonPrimitive.content)
            }
            safeDraft(SearchDraft(
                query = value.getValue("query").jsonPrimitive.content,
                kind = SourceSearchKind.entries.single { it.wireValue == value.getValue("kind").jsonPrimitive.content },
                selectedSourceIds = value["sources"]?.takeUnless { it is JsonNull }?.jsonArray?.mapTo(linkedSetOf()) { it.jsonPrimitive.content },
                commonFilters = value.getValue("common").jsonObject.mapValues { it.value.jsonPrimitive.content },
                sourceFilters = value.getValue("source").jsonObject.mapValues { (_, map) -> map.jsonObject.mapValues { it.value.jsonPrimitive.content } },
                authorReference = author,
                authorBindingInvalid = value["authorInvalid"]?.jsonPrimitive?.booleanOrNull ?: false,
            ))
        }.getOrNull()

        private fun stringMap(values: Map<String, String>) = JsonObject(values.toSortedMap().mapValues { JsonPrimitive(it.value) })
    }
}

/** Only construction with fixed roots/names/quotas may translate its setup preconditions. */
internal inline fun <T> openSearchStorage(open: () -> T): T = try {
    open()
} catch (failure: IllegalArgumentException) {
    throw IOException("Search storage setup failed", failure)
}

internal inline fun <T> searchStorageOrNull(operation: () -> T): T? = try {
    operation()
} catch (_: StorageException) {
    null
} catch (_: IOException) {
    null
} catch (_: SecurityException) {
    null
}

internal inline fun <T> decodeStoredValue(decode: () -> T): T? = try {
    decode()
} catch (_: IllegalArgumentException) {
    null
} catch (_: NoSuchElementException) {
    null
}
