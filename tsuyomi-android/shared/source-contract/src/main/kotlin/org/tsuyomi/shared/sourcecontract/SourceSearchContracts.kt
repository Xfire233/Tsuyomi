/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.shared.sourcecontract

private val SEARCH_TOKEN = Regex("^[A-Za-z0-9._-]{1,64}$")
private val SEARCH_OPAQUE_ID = Regex("^[A-Za-z0-9._:-]{1,128}$")
private val COMMON_PERIOD_VALUES = setOf("all", "day", "week", "month", "year")

enum class SourceSearchKind(val wireValue: String) {
    KEYWORD("keyword"), TITLE("title"), FULL_TEXT("fullText"), TAG("tag"),
    AUTHOR("author"), BOOK_ID("bookId"), BOOK_URL("bookUrl"),
}

enum class SourceSearchFilterScope(val wireValue: String) { COMMON("common"), SOURCE("source") }

data class SourceSearchFilterOption(val value: String, val label: String) {
    init {
        require(SEARCH_TOKEN.matches(value)) { "Invalid search option" }
        require(label.codePointCount(0, label.length) in 1..128) { "Invalid search option label" }
    }
}

data class SourceSearchFilter(
    val id: String,
    val label: String,
    val scope: SourceSearchFilterScope,
    val options: List<SourceSearchFilterOption>,
    val defaultValue: String,
) {
    init {
        require(SEARCH_TOKEN.matches(id)) { "Invalid search filter ID" }
        require(label.codePointCount(0, label.length) in 1..128) { "Invalid search filter label" }
        require(options.size in 1..32 && options.map { it.value }.distinct().size == options.size) {
            "Invalid search filter options"
        }
        require(options.any { it.value == defaultValue }) { "Invalid search filter default" }
        if (scope == SourceSearchFilterScope.COMMON) {
            require(id == "period" && options.map { it.value }.toSet() == COMMON_PERIOD_VALUES && defaultValue == "all") {
                "Unknown common search semantics"
            }
        }
    }
}

data class SourceSearchDescriptor(
    val schemaVersion: Int = 1,
    val sourceId: String,
    val queryKinds: List<SourceSearchKind>,
    val filters: List<SourceSearchFilter>,
    val authorRequiresId: Boolean,
    val directoryAvailable: Boolean,
    val automaticReadRecovery: Boolean = false,
) {
    init {
        require(schemaVersion in 1..2 && (schemaVersion == 2 || !automaticReadRecovery)) { "Unsupported search schema" }
        SourceId(sourceId)
        require(queryKinds.isNotEmpty() && queryKinds.distinct().size == queryKinds.size) { "Invalid query kinds" }
        require(filters.size <= 16 && filters.map { it.id }.distinct().size == filters.size) { "Invalid search filters" }
        require(!authorRequiresId || SourceSearchKind.AUTHOR in queryKinds) { "Author ID requires author capability" }
    }

    fun validate(request: SourceSearchRequest) {
        require(request.sourceId == sourceId && request.kind in queryKinds) { "Search kind/source not supported" }
        request.filters.forEach { (id, value) ->
            require(filters.singleOrNull { it.id == id }?.options?.any { it.value == value } == true) {
                "Unknown search filter selection"
            }
        }
        require(!authorRequiresId || request.kind != SourceSearchKind.AUTHOR || request.authorId != null) {
            "Author ID required"
        }
    }
}

data class SourceSearchRequest(
    val sourceId: String,
    val requestId: String,
    val kind: SourceSearchKind,
    val value: String,
    val authorId: String? = null,
    val filters: Map<String, String> = emptyMap(),
    val cursor: String? = null,
    val schemaVersion: Int = 1,
) {
    init {
        require(schemaVersion in 1..2) { "Unsupported search schema" }
        SourceId(sourceId)
        require(SEARCH_OPAQUE_ID.matches(requestId)) { "Invalid search request ID" }
        require(value.isNotBlank() && value.codePointCount(0, value.length) in 1..512) { "Invalid search query" }
        require(authorId == null || kind == SourceSearchKind.AUTHOR && SEARCH_OPAQUE_ID.matches(authorId)) {
            "Invalid author binding"
        }
        require(filters.size <= 16 && filters.all { (id, option) -> SEARCH_TOKEN.matches(id) && SEARCH_TOKEN.matches(option) }) {
            "Invalid search selection"
        }
        requireSearchCursor(cursor)
    }

    override fun toString(): String = "SourceSearchRequest(sourceId=$sourceId, requestId=$requestId, kind=$kind)"
}

data class SourceSearchPage(
    val sourceId: String,
    val requestId: String,
    val items: List<SourceBookSummary>,
    val nextCursor: String? = null,
    val schemaVersion: Int = 1,
) {
    init {
        require(schemaVersion in 1..2) { "Unsupported search schema" }
        SourceId(sourceId)
        require(SEARCH_OPAQUE_ID.matches(requestId)) { "Invalid search request ID" }
        require(items.size <= 100 && items.all { it.identity.sourceId == sourceId }) { "Invalid search page identities" }
        require(items.map { it.identity }.distinct().size == items.size) { "Duplicate search page identities" }
        requireSearchCursor(nextCursor)
    }

    override fun toString(): String = "SourceSearchPage(sourceId=$sourceId, requestId=$requestId, itemCount=${items.size})"
}

data class SourceAuthorReference(val sourceId: String, val id: String?, val name: String) {
    init {
        SourceId(sourceId)
        require(id == null || SEARCH_OPAQUE_ID.matches(id)) { "Invalid author ID" }
        require(name.isNotBlank() && name.codePointCount(0, name.length) in 1..256) { "Invalid author name" }
    }
}

private fun requireSearchCursor(cursor: String?) {
    require(cursor == null || cursor.isNotBlank() && cursor.encodeToByteArray().size in 1..1024) { "Invalid search cursor" }
}
