/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.search

import androidx.compose.runtime.Immutable
import org.tsuyomi.shared.sourcecontract.SourceAuthorReference
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceSearchDescriptor
import org.tsuyomi.shared.sourcecontract.SourceSearchKind

@Immutable
data class SearchDraft(
    val query: String = "",
    val kind: SourceSearchKind = SourceSearchKind.KEYWORD,
    // null is default-all; an empty set is an explicit empty selection.
    val selectedSourceIds: Set<String>? = null,
    val commonFilters: Map<String, String> = emptyMap(),
    val sourceFilters: Map<String, Map<String, String>> = emptyMap(),
    val authorReference: SourceAuthorReference? = null,
    val authorBindingInvalid: Boolean = false,
)

@Immutable
data class SearchSourceOption(
    val sourceId: String,
    val name: String,
    val descriptor: SourceSearchDescriptor? = null,
    val unavailableReason: String? = null,
    val exclusionReason: String? = null,
)

@Immutable
data class SearchSourceStatus(
    val sourceId: String,
    val name: String,
    val itemCount: Int = 0,
    val message: String? = null,
    val retryAvailable: Boolean = false,
    val verificationAvailable: Boolean = false,
    val offlineAvailable: Boolean = false,
    val actionPending: Boolean = false,
    // Host-mapped current attempt failure, absent while pending, recovered or retired.
    val failureReason: String? = null,
)

@Immutable
data class SearchHistoryEntry(val id: String, val label: String, val draft: SearchDraft)

enum class SearchPhase {
    IDLE, WORKING, PARTIAL, COMPLETE, EMPTY, FAILED, ZERO_ELIGIBLE,
    CANCELLED, OFFLINE, EXPIRED, CAPPED,
}

enum class SearchLoadedSort { ARRIVAL, TITLE, AUTHOR, SOURCE }

@Immutable
data class SearchUiState(
    val draft: SearchDraft = SearchDraft(),
    val sources: List<SearchSourceOption> = emptyList(),
    val items: List<SourceBookSummary> = emptyList(),
    val history: List<SearchHistoryEntry> = emptyList(),
    val statuses: List<SearchSourceStatus> = emptyList(),
    val phase: SearchPhase = SearchPhase.IDLE,
    val layout: SearchLayout = SearchLayout.LIST,
    val sort: SearchLoadedSort = SearchLoadedSort.ARRIVAL,
    val submitEnabled: Boolean = false,
    val submitDisabledReason: String? = null,
    val draftChanged: Boolean = false,
    val canLoadMore: Boolean = false,
    val loadingMore: Boolean = false,
    val canResearch: Boolean = false,
    val statusMessage: String? = null,
)

/** Every semantic action reaches the single host owner; opening a form never starts transport. */
sealed interface SearchAction {
    data class EditQuery(val value: String) : SearchAction
    data class SelectKind(val kind: SourceSearchKind) : SearchAction
    data class ToggleSource(val sourceId: String) : SearchAction
    data class SetCommonFilter(val id: String, val value: String) : SearchAction
    data class SetSourceFilter(val sourceId: String, val id: String, val value: String) : SearchAction
    data object AuthorNameMode : SearchAction
    data class RemoveCommonFilter(val id: String) : SearchAction
    data class RemoveSourceFilter(val sourceId: String, val id: String) : SearchAction
    data object Submit : SearchAction
    data object Cancel : SearchAction
    data class Retry(val sourceId: String) : SearchAction
    data class Verify(val sourceId: String) : SearchAction
    data class UseOffline(val sourceId: String) : SearchAction
    data object Research : SearchAction
    data object LoadMore : SearchAction
    data class RestoreHistory(val id: String) : SearchAction
    data class DeleteHistory(val id: String) : SearchAction
    data object ClearHistory : SearchAction
    data class SetLayout(val layout: SearchLayout) : SearchAction
    data class SetSort(val sort: SearchLoadedSort) : SearchAction
    data class OpenBook(val book: SourceBookSummary) : SearchAction
}
