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
    val modeNote: String? = null,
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
    val cacheSaveFailed: Boolean = false,
)

@Immutable
data class SearchHistoryEntry(val id: String, val label: String, val draft: SearchDraft)

enum class SearchHistoryIssue { READ, SAVE, DELETE, CLEAR }

enum class SearchPhase {
    IDLE, WORKING, PARTIAL, COMPLETE, EMPTY, FAILED, ZERO_ELIGIBLE,
    CANCELLED, OFFLINE, EXPIRED, CAPPED,
}

enum class SearchLoadedSort { ARRIVAL, TITLE, AUTHOR, SOURCE }

enum class SearchFeedbackTarget { SUBMIT, QUERY, SCOPE_AND_CONDITIONS }

enum class SearchSubmitReason(val message: String, val target: SearchFeedbackTarget) {
    EMPTY_QUERY("请输入查询内容", SearchFeedbackTarget.SUBMIT),
    DISCOVERING("正在读取来源信息", SearchFeedbackTarget.SUBMIT),
    IN_FLIGHT("相同查询正在执行", SearchFeedbackTarget.SUBMIT),
    ALREADY_SEARCHED("当前条件已搜索；请修改条件或使用恢复操作", SearchFeedbackTarget.SUBMIT),
    INVALID_TEXT("查询内容过长或包含无效字符", SearchFeedbackTarget.QUERY),
    INVALID_URL("请使用不含凭据的来源规范书籍链接", SearchFeedbackTarget.QUERY),
    INVALID_AUTHOR_BINDING("需要选择作者查询方式", SearchFeedbackTarget.SCOPE_AND_CONDITIONS),
    SINGLE_SOURCE_REQUIRED("请选择一个来源以查找编号或链接", SearchFeedbackTarget.SCOPE_AND_CONDITIONS),
    NO_ELIGIBLE_SOURCE("没有适用来源，请调整来源或条件", SearchFeedbackTarget.SCOPE_AND_CONDITIONS),
}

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
    val submitDisabledReason: SearchSubmitReason? = null,
    val draftChanged: Boolean = false,
    val canLoadMore: Boolean = false,
    val loadingMore: Boolean = false,
    val canResearch: Boolean = false,
    val statusMessage: String? = null,
    val historyIssue: SearchHistoryIssue? = null,
    val resultSetId: String? = null,
    val sourcesLoading: Boolean = false,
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
