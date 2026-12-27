/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.search

import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.error as semanticError
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerItemVisible
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerMaxContentHeight
import org.tsuyomi.core.ui.components.TsuyomiSelectableRow
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiCheckboxRow
import org.tsuyomi.core.ui.components.TsuyomiIconButton
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager
import org.tsuyomi.core.ui.components.TsuyomiModalSheet
import org.tsuyomi.core.ui.components.TsuyomiRadioRow
import org.tsuyomi.core.ui.components.TsuyomiTextField
import org.tsuyomi.core.ui.components.coverCardHeight
import org.tsuyomi.core.ui.components.rememberTsuyomiMeasuredPagerState
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.shared.sourcecontract.SourceBookSummary
import org.tsuyomi.shared.sourcecontract.SourceSearchFilter
import org.tsuyomi.shared.sourcecontract.SourceSearchFilterScope
import org.tsuyomi.shared.sourcecontract.SourceSearchKind

enum class SearchLayout {
    LIST, COMPACT, GRID;
    fun next(): SearchLayout = entries[(ordinal + 1) % entries.size]
}

private enum class SearchSheet(val title: Int) {
    SOURCES(R.string.search_sources),
    CONDITIONS(R.string.search_conditions),
    HISTORY(R.string.search_history),
    STATUS(R.string.search_status_details),
}

internal class SearchControl(val key: String, val content: @Composable () -> Unit)

private const val QUERY_COUNT_THRESHOLD = 400
private const val RECENT_HISTORY_LIMIT = 3

/** Form edits, transport, recovery and navigation all use the same typed host sink. */
@Composable
fun SearchScreen(
    state: SearchUiState,
    onAction: (SearchAction) -> Unit,
    modifier: Modifier = Modifier,
    coverState: @Composable (SourceBookSummary) -> CoverUiState = { book ->
        CoverUiState.Fallback(FallbackSpec(book.title, book.identity.sourceId))
    },
    onCoverVisibility: (SourceBookSummary, Boolean) -> Unit = { _, _ -> },
) {
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val queryFocus = remember { FocusRequester() }
    var queryFocused by remember { mutableStateOf(false) }
    var queryFocusPending by remember { mutableStateOf(false) }
    var selectionStart by rememberSaveable { mutableIntStateOf(state.draft.query.length) }
    var selectionEnd by rememberSaveable { mutableIntStateOf(state.draft.query.length) }
    var composition by remember { mutableStateOf<TextRange?>(null) }
    var lastTextEdit by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(state.draft.query) {
        if (state.draft.query != lastTextEdit) {
            selectionStart = state.draft.query.length
            selectionEnd = state.draft.query.length
            composition = null
        }
    }
    val queryValue = TextFieldValue(
        state.draft.query,
        TextRange(selectionStart.coerceIn(0, state.draft.query.length), selectionEnd.coerceIn(0, state.draft.query.length)),
        composition?.takeIf { it.start >= 0 && it.end <= state.draft.query.length },
    )
    val editQuery: (TextFieldValue) -> Unit = { value ->
        selectionStart = value.selection.start
        selectionEnd = value.selection.end
        composition = value.composition
        if (value.text != state.draft.query) {
            lastTextEdit = value.text
            onAction(SearchAction.EditQuery(value.text))
        }
    }
    val triggerFocus = remember { SearchSheet.entries.associateWith { FocusRequester() } }
    var sheet by rememberSaveable { mutableStateOf<SearchSheet?>(null) }
    var returnFocus by rememberSaveable { mutableStateOf<SearchSheet?>(null) }
    var expandedSources by rememberSaveable { mutableStateOf(emptyList<String>()) }
    val sectionFocus = remember { mutableMapOf<String, FocusRequester>() }
    var sheetProfile by rememberSaveable { mutableStateOf(eInk) }
    LaunchedEffect(eInk) {
        if (sheetProfile != eInk) {
            sheet?.let { returnFocus = it; sheet = null }
            sheetProfile = eInk
        }
    }
    // The saved viewport is an exact result identity, not an index into a possibly shortened list.
    val listState = remember(state.resultSetId) { LazyListState() }
    val pagerState = key(state.resultSetId) { rememberTsuyomiMeasuredPagerState() }
    val resultSetId by rememberUpdatedState(state.resultSetId)
    val standardViewportKey = { listState.layoutInfo.visibleItemsInfo.firstOrNull()?.key as? String }
    val eInkViewportKey = { pagerState.currentAnchorKey }
    val viewportKey = if (eInk) eInkViewportKey else standardViewportKey
    val standardAlias = rememberSaveable(stateSaver = searchRowAliasSaver(
        standardViewportKey, { resultSetId }, { listState.firstVisibleItemScrollOffset },
    )) { mutableStateOf<SearchRowAlias?>(null) }
    val eInkAlias = rememberSaveable(stateSaver = searchRowAliasSaver(eInkViewportKey, { resultSetId })) {
        mutableStateOf<SearchRowAlias?>(null)
    }
    var reflowAlias by (if (eInk) eInkAlias else standardAlias)
    val cancelResultRestore = {
        reflowAlias?.takeIf { it.restoreViewport }?.let { reflowAlias = it.copy(restoreViewport = false) }
    }
    val restoringResult = reflowAlias?.let { it.restoreViewport && it.resultSetId == state.resultSetId } == true
    var queryHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val selected = remember(state.sources, state.draft.selectedSourceIds) { selectedSources(state) }
    val recentHistory = remember(state.phase, state.history) {
        if (state.phase == SearchPhase.IDLE) state.history.take(RECENT_HISTORY_LIMIT) else emptyList()
    }
    val recentHistoryFocus = remember { FocusRequester() }
    var recentDeletion by remember(state.phase) { mutableStateOf<HistoryDeletion?>(null) }
    val sourceNames = remember(state.sources, state.statuses) {
        buildMap {
            state.sources.forEach { put(it.sourceId, it.name) }
            state.statuses.forEach { putIfAbsent(it.sourceId, it.name) }
        }
    }
    val exclusions = remember(selected) {
        selected.mapNotNull { source ->
            (source.unavailableReason ?: source.exclusionReason)?.let { "${source.name}：$it" }
        }.joinToString("\n")
    }
    val openSheet: (SearchSheet) -> Unit = {
        queryFocusPending = false
        recentDeletion = null
        cancelResultRestore()
        sheet = it
        returnFocus = it
    }
    val closeSheet: () -> Unit = { sheet = null }

    BoxWithConstraints(modifier.fillMaxSize()
        .onPreviewKeyEvent {
            if (sheet == null && it.type == KeyEventType.KeyDown) {
                returnFocus = null
                queryFocusPending = false
                recentDeletion = null
                cancelResultRestore()
            }
            false
        }
        .pointerInput(eInk, sheet, returnFocus, queryFocusPending, recentDeletion, restoringResult) {
            if (sheet == null && (returnFocus != null || queryFocusPending || recentDeletion != null || restoringResult)) {
                awaitPointerEventScope {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    returnFocus = null
                    queryFocusPending = false
                    recentDeletion = null
                    cancelResultRestore()
                }
            }
        }) {
        val columns = if (state.layout == SearchLayout.GRID) searchGridColumns(maxWidth, density.fontScale) else 1
        val usefulRowHeight = when (state.layout) {
            SearchLayout.GRID -> coverCardHeight(searchGridCellWidth(maxWidth, columns)) + TsuyomiSpacing.Md
            SearchLayout.LIST -> searchListCoverHeight() + TsuyomiSpacing.Sm * 2 + 1.dp
            SearchLayout.COMPACT -> with(density) {
                val typography = MaterialTheme.typography
                (typography.titleSmall.lineHeight.toDp() * 2 + typography.bodySmall.lineHeight.toDp() +
                    TsuyomiSpacing.Sm * 2).coerceAtLeast(48.dp) + 1.dp
            }
        }
        val usefulHeight = with(density) { usefulRowHeight.roundToPx() }
        var measuredBodyBudget by remember(eInk, maxWidth, maxHeight, density.fontScale) { mutableStateOf<Int?>(null) }
        // Keep the whole E-ink form pageable until the measured footer proves room for a pinned query.
        val inlineQuery = if (eInk && measuredBodyBudget == null) {
            true
        } else {
            (measuredBodyBudget ?: with(density) { maxHeight.roundToPx() }) < queryHeight + usefulHeight
        }
        val queryLayoutSettled = !eInk || measuredBodyBudget != null
        val restoreBodyFocus = sheet == null && queryLayoutSettled
        val recentFocusKey = if (restoreBodyFocus) recentDeletion?.target(state.history, recentHistory, "history") else null
        val statusVisible = state.phase != SearchPhase.IDLE || state.statuses.isNotEmpty()
        val restoreModalFocusToQuery = returnFocus == SearchSheet.STATUS && !statusVisible
        var settledInlineQuery by remember { mutableStateOf(inlineQuery) }
        var settledQueryEInk by remember { mutableStateOf(eInk) }
        val queryPlacementChanged = settledInlineQuery != inlineQuery
        val queryContainerChanged = inlineQuery && settledQueryEInk != eInk
        val preserveQueryFocus = queryFocused && (queryPlacementChanged || queryContainerChanged) && returnFocus == null
        LaunchedEffect(eInk, inlineQuery, queryLayoutSettled, sheet) {
            if (sheet == null && preserveQueryFocus) queryFocusPending = true
            // Bootstrap is not a settled relocation and must not replace a retained result anchor.
            if (queryLayoutSettled) {
                if (sheet == null && queryPlacementChanged && queryFocusPending && inlineQuery) {
                    if (eInk) pagerState.moveToAnchor("query") else listState.scrollToItem(0)
                }
                settledInlineQuery = inlineQuery
                settledQueryEInk = eInk
            }
        }
        val restoreQueryFocus = restoreBodyFocus && returnFocus == null && queryFocusPending
        val controls = mutableListOf<SearchControl>()
        if (inlineQuery) controls += SearchControl("query") {
            SearchQuery(state, onAction, queryValue, editQuery, queryFocus, { queryFocused = it }, Modifier.onSizeChanged { queryHeight = it.height },
                restoreFocus = restoreQueryFocus || (restoreBodyFocus && restoreModalFocusToQuery),
                onFocusRestored = { queryFocusPending = false; if (restoreModalFocusToQuery) returnFocus = null })
        }
        val codePointCount = remember(state.draft.query) { state.draft.query.codePointCount(0, state.draft.query.length) }
        if (codePointCount >= QUERY_COUNT_THRESHOLD) controls += SearchControl("query-count") {
            SearchText(stringResource(R.string.search_query_count, codePointCount))
        }
        val reason = state.submitDisabledReason
        if (reason?.target == SearchFeedbackTarget.QUERY) {
            controls += SearchControl("input-error") { SearchText(reason.message, error = true) }
        }
        // Keep secondary controls in the same viewport as results. Each can page independently
        // when large type or a narrow window rules out a compact toolbar.
        val compactForm = maxWidth >= 320.dp && density.fontScale <= 1.2f
        val defaultScope = state.draft.selectedSourceIds == null
        val scopeLabel = when {
            state.draft.selectedSourceIds != null -> stringResource(R.string.search_sources_count, state.draft.selectedSourceIds.size)
            state.sourcesLoading -> stringResource(R.string.search_sources)
            else -> stringResource(R.string.search_sources_default, selected.size)
        }
        val conditionLabel = stringResource(R.string.search_conditions)
        val historyLabel = stringResource(R.string.search_history)
        val formTrigger: @Composable (SearchSheet, String, Modifier) -> Unit = { target, label, triggerModifier ->
            SearchLabelAction(
                label, { openSheet(target) },
                modifier = triggerModifier.searchFocus(
                    triggerFocus.getValue(target),
                    restoreFocus = restoreBodyFocus && (returnFocus == target ||
                        (target == SearchSheet.HISTORY && recentFocusKey == "history")),
                    onRestored = { returnFocus = null; recentDeletion = null },
                ),
                trailingIcon = TsuyomiIcons.Next,
            )
        }
        if (compactForm) {
            controls += SearchControl("form") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Xs)) {
                    formTrigger(SearchSheet.SOURCES, scopeLabel, Modifier.weight(if (defaultScope) 1.5f else 1f))
                    formTrigger(SearchSheet.CONDITIONS, conditionLabel, Modifier.weight(0.8f))
                    formTrigger(SearchSheet.HISTORY, historyLabel, Modifier.weight(1f))
                }
            }
        } else {
            controls += SearchControl("sources") { formTrigger(SearchSheet.SOURCES, scopeLabel, Modifier) }
            controls += SearchControl("conditions") { formTrigger(SearchSheet.CONDITIONS, conditionLabel, Modifier) }
            controls += SearchControl("history") { formTrigger(SearchSheet.HISTORY, historyLabel, Modifier) }
        }
        val conditionsSummary = conditionsSummary(state.draft, selected)
        if (conditionsSummary.isNotEmpty()) controls += SearchControl("conditions-summary") {
            SearchText(stringResource(R.string.search_conditions_summary, conditionLabel, conditionsSummary))
        }
        if (reason?.target == SearchFeedbackTarget.SCOPE_AND_CONDITIONS) {
            controls += SearchControl("scope-error") { SearchText(reason.message, error = true) }
        }
        if (exclusions.isNotEmpty()) controls += SearchControl("exclusions") {
            SearchText(exclusions, error = true)
        }
        if (state.draftChanged) controls += SearchControl("draft-changed") {
            SearchText(stringResource(R.string.search_draft_changed))
        }
        if (state.phase == SearchPhase.IDLE && sheet != SearchSheet.HISTORY) state.historyIssue?.let { issue ->
            controls += SearchControl("history-issue") { SearchHistoryNotice(issue) }
        }
        addHistoryControls(
            controls, recentHistory, recentFocusKey, recentHistoryFocus,
            onFocusRestored = { recentDeletion = null },
            onRestore = { onAction(SearchAction.RestoreHistory(it)) },
            onDelete = { id, index ->
                recentDeletion = HistoryDeletion(id, index)
                onAction(SearchAction.DeleteHistory(id))
            },
        )
        val statusModifier = Modifier.composed {
            Modifier.searchFocus(triggerFocus.getValue(SearchSheet.STATUS),
                restoreFocus = restoreBodyFocus && returnFocus == SearchSheet.STATUS, onRestored = { returnFocus = null })
        }
        val onOpenStatus = { openSheet(SearchSheet.STATUS) }
        // Once books are actionable, keep the entire changing status group out of their
        // scroll geometry. Empty states and the measured E-ink pager still own their controls.
        val resultStatus = if (!eInk && state.items.isNotEmpty() && statusVisible) mutableListOf<SearchControl>() else null
        addSearchStatusControls(resultStatus ?: controls, state, onAction, statusModifier, onOpenStatus, eInk, compactForm)
        val resultRows = (state.items.size + columns - 1) / columns
        val footer = mutableListOf<SearchControl>()
        if (state.canLoadMore) footer += SearchControl("load-more") {
            TsuyomiButton(stringResource(R.string.search_load_more), { onAction(SearchAction.LoadMore) },
                enabled = !state.loadingMore && state.phase != SearchPhase.CAPPED, style = TsuyomiButtonStyle.SECONDARY)
        }
        if (state.canResearch) footer += SearchControl("research") {
            TsuyomiButton(stringResource(R.string.search_research), { onAction(SearchAction.Research) }, style = TsuyomiButtonStyle.SECONDARY)
        }
        val count = controls.size + resultRows + footer.size
        // Relocate first; only the settled, placed control can acknowledge focus restoration.
        val focusKey = when (returnFocus) {
            SearchSheet.SOURCES -> if (compactForm) "form" else "sources"
            SearchSheet.CONDITIONS -> if (compactForm) "form" else "conditions"
            SearchSheet.HISTORY -> if (compactForm) "form" else "history"
            SearchSheet.STATUS -> if (statusVisible) "status" else if (inlineQuery) "query" else null
            null -> if (compactForm && recentFocusKey == "history") "form" else recentFocusKey
        }
        val focusIndex = controls.indexOfFirst { it.key == focusKey }
        LaunchedEffect(restoreBodyFocus, eInk, returnFocus, focusKey, focusIndex) {
            if (restoreBodyFocus && focusIndex >= 0 && focusKey != null) {
                if (eInk) pagerState.moveToAnchor(focusKey) else listState.scrollToItem(focusIndex)
            }
        }
        val lastStandardColumns = remember { mutableIntStateOf(0) }
        val lastEInkColumns = remember { mutableIntStateOf(0) }
        var previousColumns by (if (eInk) lastEInkColumns else lastStandardColumns)
        var previousEInk by remember { mutableStateOf(eInk) }
        val regrouped = previousColumns != 0 && previousColumns != columns
        val departingAlias = if (eInk) standardAlias else eInkAlias
        val departingAnchor = if (eInk != previousEInk) Snapshot.withoutReadObservation {
            val previousViewportKey = if (eInk) standardViewportKey else eInkViewportKey
            departingAlias.value?.takeIf { !it.restoreViewport && it.resultSetId == state.resultSetId && previousViewportKey() == it.key }
        } else null
        val rowAlias = when {
            regrouped && !restoringResult -> {
                // Read the old viewport only when regrouping, not on each scroll/page change.
                Snapshot.withoutReadObservation { viewportKey() }
                    ?.takeIf { ':' in it }?.let { SearchRowAlias(it, state.resultSetId) }
            }
            else -> reflowAlias?.takeIf { it.resultSetId == state.resultSetId }
        }
        val anchorBookKey = rowAlias?.key
        val anchorRow = if (anchorBookKey != null) remember(state.items, anchorBookKey, columns) {
            val sourceId = anchorBookKey.substringBefore(':')
            val remoteId = anchorBookKey.substringAfter(':')
            state.items.indexOfFirst { it.identity.sourceId == sourceId && it.identity.remoteBookId == remoteId }
                .takeIf { it >= 0 }?.div(columns)
        } else null
        val itemKey: (Int) -> String = { index ->
            when {
                index < controls.size -> controls[index].key
                index < controls.size + resultRows -> {
                    val row = index - controls.size
                    // Let the measured pager resolve the existing identity in its new containing row.
                    if (row == anchorRow && anchorBookKey != null) anchorBookKey else bookKey(state.items[row * columns])
                }
                else -> footer[index - controls.size - resultRows].key
            }
        }
        val itemContent: @Composable (Int) -> Unit = { index ->
            val measuredHeight = LocalTsuyomiPagerMaxContentHeight.current
            if (eInk && measuredHeight != null && LocalTsuyomiPagerItemVisible.current) {
                LaunchedEffect(measuredHeight, inlineQuery, queryHeight) {
                    // The core pager owns footer/insets; normalize out only our pinned query.
                    measuredBodyBudget = with(density) { measuredHeight.roundToPx() } + if (inlineQuery) 0 else queryHeight
                }
            }
            when {
                index < controls.size -> Column(Modifier.fillMaxWidth().padding(horizontal = TsuyomiSpacing.Md)) { controls[index].content() }
                index < controls.size + resultRows -> {
                    val start = (index - controls.size) * columns
                    SearchResultRow(state.items, start, columns, state.layout, sourceNames,
                        { onAction(SearchAction.OpenBook(it)) }, coverState, onCoverVisibility)
                }
                else -> Column(Modifier.fillMaxWidth().padding(TsuyomiSpacing.Md)) { footer[index - controls.size - resultRows].content() }
            }
        }
        val bodyHeight = maxHeight - with(density) { if (inlineQuery) 0.dp else queryHeight.toDp() }
        Column(Modifier.fillMaxSize()) {
            if (!inlineQuery) SearchQuery(state, onAction, queryValue, editQuery, queryFocus, { queryFocused = it }, Modifier.onSizeChanged { queryHeight = it.height },
                restoreFocus = restoreQueryFocus || (restoreBodyFocus && restoreModalFocusToQuery),
                onFocusRestored = { queryFocusPending = false; if (restoreModalFocusToQuery) returnFocus = null })
            if (eInk) {
                TsuyomiMeasuredPager(
                    itemCount = count, itemKey = itemKey, itemContent = itemContent,
                    state = pagerState, modifier = Modifier.weight(1f).fillMaxWidth().testTag("search-eink-results-viewport"),
                )
            } else {
                LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth().testTag("search-results-scroll")) {
                    items(count = count, key = itemKey) { itemContent(it) }
                }
                if (resultStatus != null) {
                    val scroll = rememberScrollState()
                    val failures = remember(state.statuses) { state.statuses.filter { it.failureReason != null } }
                    LaunchedEffect(failures, returnFocus) {
                        if (failures.isNotEmpty() || returnFocus == SearchSheet.STATUS) scroll.scrollTo(0)
                    }
                    // Budget one readable book row for summary and feedback, never more
                    // than half the available body. Long reasons and actions scroll in full.
                    val statusHeight = (searchListCoverHeight() + TsuyomiSpacing.Sm * 2)
                        .coerceAtMost((bodyHeight / 2).coerceAtLeast(0.dp))
                    Column(Modifier.fillMaxWidth().height(statusHeight).verticalScroll(scroll)
                        .padding(horizontal = TsuyomiSpacing.Md)) {
                        resultStatus.forEach { control -> key(control.key) { control.content() } }
                    }
                }
            }
        }
        SideEffect {
            val restoreReady = rowAlias?.restoreViewport == true && anchorRow != null && queryLayoutSettled
            val mayPosition = sheet == null && returnFocus == null && focusKey == null &&
                !queryFocusPending && !preserveQueryFocus
            if (mayPosition && anchorRow != null && rowAlias != null) {
                val targetIndex = controls.size + anchorRow
                if (restoreReady && !queryFocused) {
                    // Saved results or another profile may have changed the old viewport's row index.
                    if (eInk && viewportKey() != rowAlias.key) pagerState.moveToAnchor(rowAlias.key)
                    if (!eInk && (viewportKey() != rowAlias.key || listState.firstVisibleItemIndex != targetIndex ||
                        listState.firstVisibleItemScrollOffset != rowAlias.scrollOffset)) {
                        listState.requestScrollToItem(targetIndex, rowAlias.scrollOffset)
                    }
                } else if (!eInk && regrouped && !rowAlias.restoreViewport) {
                    // The new row may be outside the lazy list's key lookup range.
                    listState.requestScrollToItem(targetIndex)
                }
            }
            if (departingAnchor != null) departingAlias.value = departingAnchor.copy(restoreViewport = true)
            previousColumns = columns
            previousEInk = eInk
            reflowAlias = when {
                // The host first publishes an idle empty projection, then restores admitted results.
                anchorRow == null && (state.items.isNotEmpty() || state.phase != SearchPhase.IDLE) -> null
                restoreReady -> rowAlias?.copy(restoreViewport = false)
                else -> rowAlias
            }
        }
    }
    sheet?.let { current ->
        var deletion by remember(current) { mutableStateOf<HistoryDeletion?>(null) }
        val historyFocus = remember { FocusRequester() }
        val historyFocusKey = deletion?.target(state.history, state.history, "done")
        val entries = searchSheetControls(current, state, { action ->
            if (action is SearchAction.Verify) closeSheet()
            when (action) {
                is SearchAction.DeleteHistory -> deletion = HistoryDeletion(action.id, state.history.indexOfFirst { it.id == action.id })
                SearchAction.ClearHistory -> deletion = HistoryDeletion(null, 0)
                else -> Unit
            }
            onAction(action)
        }, expandedSources,
            onToggleSection = { id ->
                expandedSources = if (id in expandedSources) expandedSources - id else expandedSources + id
                sectionFocus[id]?.requestFocus()
            }, onRestore = { id -> onAction(SearchAction.RestoreHistory(id)); closeSheet() },
            sectionFocus = { id -> sectionFocus.getOrPut(id) { FocusRequester() } },
            historyFocusKey = historyFocusKey,
            historyFocus = historyFocus,
            onHistoryFocusRestored = { deletion = null },
        )
        TsuyomiModalSheet(onDismissRequest = closeSheet) {
            val doneFocus = remember { FocusRequester() }
            val windowFocused = LocalWindowInfo.current.isWindowFocused
            val sheetList = rememberLazyListState()
            val sheetPager = rememberTsuyomiMeasuredPagerState()
            val focusIndex = entries.indexOfFirst { it.key == historyFocusKey }
            LaunchedEffect(current, eInk, windowFocused) { if (windowFocused) doneFocus.requestFocus() }
            LaunchedEffect(eInk, historyFocusKey, focusIndex) {
                if (historyFocusKey != null && focusIndex >= 0) {
                    if (eInk) sheetPager.moveToAnchor(historyFocusKey) else sheetList.scrollToItem(focusIndex)
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = TsuyomiSpacing.Md),
                horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(current.title), Modifier.weight(1f).semantics { heading() },
                    style = MaterialTheme.typography.titleLarge)
                TsuyomiButton(stringResource(R.string.search_done), closeSheet,
                    Modifier.searchFocus(doneFocus, historyFocusKey == "done", onRestored = { deletion = null }),
                    style = TsuyomiButtonStyle.TEXT)
            }
            if (eInk) {
                TsuyomiMeasuredPager(
                    itemCount = entries.size, itemKey = { entries[it].key },
                    state = sheetPager,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = TsuyomiSpacing.Md).testTag("search-sheet-pager"),
                    itemContent = { entries[it].content() },
                )
            } else {
                LazyColumn(state = sheetList,
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).padding(horizontal = TsuyomiSpacing.Md).testTag("search-sheet-scroll")) {
                    items(entries.size, key = { entries[it].key }) { entries[it].content() }
                }
            }
        }
    }
}

@Composable
private fun SearchQuery(
    state: SearchUiState, onAction: (SearchAction) -> Unit,
    value: TextFieldValue, onValueChange: (TextFieldValue) -> Unit,
    focus: FocusRequester, onFocused: (Boolean) -> Unit, modifier: Modifier,
    restoreFocus: Boolean = false, onFocusRestored: () -> Unit = {},
) {
    val visible = LocalTsuyomiPagerItemVisible.current
    TsuyomiTextField(
        value = value, onValueChange = onValueChange,
        label = stringResource(R.string.search_query_label),
        modifier = modifier.fillMaxWidth().padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm)
            .searchFocus(focus, restoreFocus, onFocusRestored).onFocusChanged { if (visible) onFocused(it.hasFocus) }.testTag("search-query"),
        isError = state.submitDisabledReason?.target == SearchFeedbackTarget.QUERY,
        trailingIcon = {
            TsuyomiIconButton(TsuyomiIcons.Search, stringResource(R.string.search_submit_description),
                { onAction(SearchAction.Submit) }, enabled = state.submitEnabled,
                modifier = Modifier.semantics { state.submitDisabledReason?.let { stateDescription = it.message } })
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { if (state.submitEnabled) onAction(SearchAction.Submit) }),
    )
}

private fun selectedSources(state: SearchUiState): List<SearchSourceOption> = state.sources.filter {
    state.draft.selectedSourceIds?.contains(it.sourceId) ?: (it.descriptor != null && it.unavailableReason == null)
}

@Composable
private fun Modifier.searchFocus(
    requester: FocusRequester,
    restoreFocus: Boolean = false,
    onRestored: () -> Unit = {},
): Modifier {
    if (!LocalTsuyomiPagerItemVisible.current) return this
    val attached = focusRequester(requester)
    if (!restoreFocus) return attached
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    var placed by remember(requester) { mutableStateOf(false) }
    var focused by remember(requester) { mutableStateOf(false) }
    LaunchedEffect(requester, placed, focused, windowFocused) {
        if (placed && windowFocused) {
            if (focused) onRestored() else requester.requestFocus()
        }
    }
    return attached.onGloballyPositioned { placed = true }.onFocusChanged { focused = it.isFocused }
}

@Composable
private fun searchSheetControls(
    sheet: SearchSheet, state: SearchUiState, onAction: (SearchAction) -> Unit,
    expandedSources: List<String>, onToggleSection: (String) -> Unit, onRestore: (String) -> Unit,
    sectionFocus: (String) -> FocusRequester,
    historyFocusKey: String?, historyFocus: FocusRequester, onHistoryFocusRestored: () -> Unit,
): List<SearchControl> {
    val controls = mutableListOf<SearchControl>()
    fun text(key: String, content: String, error: Boolean = false) {
        controls += SearchControl(key) { SearchText(content, error = error) }
    }
    if (state.sourcesLoading && (sheet == SearchSheet.SOURCES || sheet == SearchSheet.CONDITIONS)) {
        text("discovery", SearchSubmitReason.DISCOVERING.message)
        return controls
    }
    when (sheet) {
        SearchSheet.SOURCES -> {
            if (state.sources.isEmpty()) text("empty", stringResource(R.string.search_no_sources))
            state.sources.forEach { source ->
                val selected = state.draft.selectedSourceIds?.contains(source.sourceId)
                    ?: (source.descriptor != null && source.unavailableReason == null)
                val reason = source.unavailableReason ?: source.exclusionReason
                val label = listOfNotNull(source.name, reason ?: source.modeNote).joinToString("\n")
                controls += SearchControl(source.sourceId) {
                    TsuyomiCheckboxRow(
                        label = label, checked = selected,
                        modifier = Modifier.semantics { contentDescription = label },
                        enabled = source.descriptor != null && source.unavailableReason == null,
                        onCheckedChange = { onAction(SearchAction.ToggleSource(source.sourceId)) },
                    )
                }
            }
        }
        SearchSheet.CONDITIONS -> {
            text("kind-label", stringResource(R.string.search_kind))
            val selected = selectedSources(state)
            val kinds = selected.flatMapTo(linkedSetOf()) { option ->
                val supported = option.descriptor?.queryKinds.orEmpty()
                if (SourceSearchKind.KEYWORD in supported) supported + SourceSearchKind.AUTHOR else supported
            }
            (kinds + state.draft.kind).sortedBy { it.ordinal }.forEach { kind ->
                val label = stringResource(kindLabel(kind))
                controls += SearchControl("kind-${kind.wireValue}") {
                    TsuyomiRadioRow(label, state.draft.kind == kind, { onAction(SearchAction.SelectKind(kind)) })
                }
            }
            if (state.draft.kind !in kinds) text("kind-error", stringResource(R.string.search_kind_unsupported), true)
            state.draft.authorReference?.let { author ->
                val name = state.sources.firstOrNull { it.sourceId == author.sourceId }?.name ?: author.sourceId
                val authorId = author.id
                text("author-binding", if (authorId == null) stringResource(R.string.search_author_binding, name, author.name)
                    else stringResource(R.string.search_author_binding_id, name, author.name, authorId))
            }
            if (state.draft.authorBindingInvalid) text("author-error", stringResource(R.string.search_author_choose_mode), true)
            if (state.draft.authorReference != null || state.draft.authorBindingInvalid) {
                controls += SearchControl("author-name") {
                    TsuyomiButton(stringResource(R.string.search_author_name_mode), { onAction(SearchAction.AuthorNameMode) }, style = TsuyomiButtonStyle.SECONDARY)
                }
            }
            val common = selected.flatMap { it.descriptor?.filters.orEmpty() }
                .filter { it.scope == SourceSearchFilterScope.COMMON }.distinctBy { it.id }
            common.forEach { filter ->
                addFilterControls(controls, "common", filter, state.draft.commonFilters[filter.id] ?: filter.defaultValue) {
                    onAction(SearchAction.SetCommonFilter(filter.id, it))
                }
            }
            if (common.none { it.id == "period" } && state.draft.commonFilters["period"].let { it != null && it != "all" }) {
                text("stale-period", stringResource(R.string.search_period_unavailable), true)
                controls += SearchControl("clear-period") {
                    TsuyomiRadioRow(stringResource(R.string.search_period_all), false, { onAction(SearchAction.SetCommonFilter("period", "all")) })
                }
            }
            state.draft.commonFilters.filterKeys { id -> id != "period" && common.none { it.id == id } }.forEach { (id, value) ->
                text("stale-common-$id", stringResource(R.string.search_stale_option, id, value), true)
                controls += SearchControl("remove-common-$id") {
                    TsuyomiButton(stringResource(R.string.search_remove_condition, id),
                        { onAction(SearchAction.RemoveCommonFilter(id)) }, style = TsuyomiButtonStyle.TEXT)
                }
            }
            selected.forEach { source ->
                val filters = source.descriptor?.filters.orEmpty().filter { it.scope == SourceSearchFilterScope.SOURCE }
                val saved = state.draft.sourceFilters[source.sourceId].orEmpty()
                if (filters.isNotEmpty() || saved.isNotEmpty()) {
                    controls += SearchControl("section-${source.sourceId}") {
                        SearchLabelAction(source.name, { onToggleSection(source.sourceId) },
                            modifier = Modifier.searchFocus(sectionFocus(source.sourceId)), expanded = source.sourceId in expandedSources)
                    }
                    if (source.sourceId in expandedSources) {
                        filters.forEach { filter ->
                            addFilterControls(controls, source.sourceId, filter, saved[filter.id] ?: filter.defaultValue) {
                                onAction(SearchAction.SetSourceFilter(source.sourceId, filter.id, it))
                            }
                        }
                        saved.filterKeys { key -> filters.none { it.id == key } }.forEach { (id, value) ->
                            text("stale-${source.sourceId}-$id", stringResource(R.string.search_stale_option, id, value), true)
                            controls += SearchControl("remove-${source.sourceId}-$id") {
                                TsuyomiButton(stringResource(R.string.search_remove_condition, id),
                                    { onAction(SearchAction.RemoveSourceFilter(source.sourceId, id)) }, style = TsuyomiButtonStyle.TEXT)
                            }
                        }
                    }
                }
            }
        }
        SearchSheet.HISTORY -> {
            state.historyIssue?.let { issue -> controls += SearchControl("history-issue") { SearchHistoryNotice(issue) } }
            if (state.history.isEmpty() && state.historyIssue != SearchHistoryIssue.READ) text("empty", stringResource(R.string.search_history_empty))
            addHistoryControls(controls, state.history, historyFocusKey, historyFocus, onHistoryFocusRestored,
                onRestore, onDelete = { id, _ -> onAction(SearchAction.DeleteHistory(id)) })
            if (state.history.isNotEmpty()) controls += SearchControl("clear") {
                TsuyomiButton(stringResource(R.string.search_history_clear), { onAction(SearchAction.ClearHistory) }, style = TsuyomiButtonStyle.SECONDARY)
            }
        }
        SearchSheet.STATUS -> {
            val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
            state.statuses.forEach { status ->
                text("status-${status.sourceId}", stringResource(R.string.search_source_status, status.name, status.itemCount))
                status.message?.let { text("reason-${status.sourceId}", it, status.retryAvailable || status.verificationAvailable) }
                if (status.cacheSaveFailed) controls += SearchControl("local-cache-${status.sourceId}") {
                    SearchText(stringResource(R.string.search_cache_save_failed), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                addSearchRecoveryActions(
                    controls = controls,
                    keyPrefix = status.sourceId,
                    eInk = eInk,
                    enabled = !status.actionPending,
                    retryText = if (status.retryAvailable) ({ stringResource(R.string.search_retry_action) }) else null,
                    onRetry = { onAction(SearchAction.Retry(status.sourceId)) },
                    verifyText = if (status.verificationAvailable) ({ stringResource(R.string.search_open_verification) }) else null,
                    onVerify = { onAction(SearchAction.Verify(status.sourceId)) },
                    offlineText = if (status.offlineAvailable) ({ stringResource(R.string.search_offline_action) }) else null,
                    onOffline = { onAction(SearchAction.UseOffline(status.sourceId)) },
                )
            }
            if (state.statuses.isEmpty()) text("summary", state.statusMessage ?: stringResource(phaseLabel(state.phase)))
        }
    }

    return controls
}

@Composable
private fun SearchHistoryNotice(issue: SearchHistoryIssue) {
    val message = when (issue) {
        SearchHistoryIssue.READ -> R.string.search_history_read_failed
        SearchHistoryIssue.SAVE -> R.string.search_history_save_failed
        SearchHistoryIssue.DELETE -> R.string.search_history_delete_failed
        SearchHistoryIssue.CLEAR -> R.string.search_history_clear_failed
    }
    SearchText(stringResource(message), Modifier.semantics { liveRegion = LiveRegionMode.Polite })
}

private data class SearchRowAlias(
    val key: String,
    val resultSetId: String?,
    val restoreViewport: Boolean = false,
    val scrollOffset: Int = 0,
)

private fun searchRowAliasSaver(
    viewportKey: () -> String?,
    resultSetId: () -> String?,
    scrollOffset: () -> Int = { 0 },
) = listSaver<SearchRowAlias?, Any>(
    save = { alias ->
        val id = resultSetId()
        val retained = alias?.takeIf { it.resultSetId == id && it.restoreViewport }
        val key = retained?.key ?: viewportKey()?.takeIf { ':' in it }
        if (key == null) emptyList() else listOf(key, id.orEmpty(), retained?.scrollOffset ?: scrollOffset())
    },
    restore = { if (it.size == 3) SearchRowAlias(it[0] as String, (it[1] as String).ifEmpty { null }, true, it[2] as Int) else null },
)

private data class HistoryDeletion(val id: String?, val index: Int) {
    fun target(history: List<SearchHistoryEntry>, visible: List<SearchHistoryEntry>, fallback: String): String? {
        // The host publishes history only after its local write finishes.
        val committed = if (id == null) history.isEmpty() else history.none { it.id == id }
        if (!committed) return null
        return (visible.getOrNull(index) ?: visible.lastOrNull())?.let { historyKey(it.id) } ?: fallback
    }
}

private fun historyKey(id: String): String = "history-$id"

private fun addHistoryControls(
    controls: MutableList<SearchControl>,
    entries: List<SearchHistoryEntry>,
    focusKey: String?,
    focus: FocusRequester,
    onFocusRestored: () -> Unit,
    onRestore: (String) -> Unit,
    onDelete: (String, Int) -> Unit,
) {
    entries.forEachIndexed { index, entry ->
        val key = historyKey(entry.id)
        controls += SearchControl(key) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val restore = Modifier.weight(1f)
                SearchLabelAction(
                    label = entry.label,
                    onClick = { onRestore(entry.id) },
                    modifier = if (focusKey == key) restore.searchFocus(focus, true, onFocusRestored) else restore,
                )
                TsuyomiIconButton(
                    TsuyomiIcons.Delete, stringResource(R.string.search_history_delete, entry.label),
                    onClick = { onDelete(entry.id, index) },
                )
            }
        }
    }
}

@Composable
private fun conditionsSummary(draft: SearchDraft, selected: List<SearchSourceOption>): String {
    val kind = if (draft.kind == SourceSearchKind.KEYWORD) null else stringResource(kindLabel(draft.kind))
    val binding = draft.authorReference?.takeUnless { draft.authorBindingInvalid }?.let { author ->
        val name = selected.firstOrNull { it.sourceId == author.sourceId }?.name ?: author.sourceId
        stringResource(if (author.id == null) R.string.search_author_binding else R.string.search_poster_binding, name, author.name)
    }
    return remember(kind, binding, selected, draft.commonFilters, draft.sourceFilters) {
        buildList {
            kind?.let { add(it) }
            binding?.let { add(it) }
            if (draft.commonFilters.isNotEmpty()) {
                val filters = selected.flatMap { it.descriptor?.filters.orEmpty() }
                    .filter { it.scope == SourceSearchFilterScope.COMMON }.distinctBy { it.id }
                draft.commonFilters.forEach { (id, value) ->
                    if (id != "period" || value != "all") {
                        activeFilterLabel(filters, id, value)?.let { add(it) }
                    }
                }
            }
            selected.forEach { source ->
                val saved = draft.sourceFilters[source.sourceId].orEmpty()
                if (saved.isNotEmpty()) {
                    val filters = source.descriptor?.filters.orEmpty().filter { it.scope == SourceSearchFilterScope.SOURCE }
                    val active = saved.mapNotNull { (id, value) -> activeFilterLabel(filters, id, value) }
                    if (active.isNotEmpty()) add("${source.name}：${active.joinToString("、")}")
                }
            }
        }.joinToString(" · ")
    }
}

private fun activeFilterLabel(filters: List<SourceSearchFilter>, id: String, value: String): String? {
    val filter = filters.firstOrNull { it.id == id } ?: return id
    if (filter.defaultValue == value) return null
    return filter.options.firstOrNull { it.value == value }?.label ?: filter.label
}

private fun addFilterControls(
    controls: MutableList<SearchControl>, scope: String, filter: SourceSearchFilter,
    value: String, onSelect: (String) -> Unit,
) {
    controls += SearchControl("$scope-${filter.id}") { SearchText(filter.label) }
    if (filter.options.none { it.value == value }) controls += SearchControl("$scope-${filter.id}-invalid") {
        SearchText(stringResource(R.string.search_stale_option, filter.label, value), error = true)
    }
    filter.options.forEach { option ->
        controls += SearchControl("$scope-${filter.id}-${option.value}") {
            TsuyomiRadioRow(option.label, option.value == value, { onSelect(option.value) })
        }
    }
}

/** Reuses the core button-role row when an untrusted-length label needs measured text paging. */
@Composable
internal fun SearchLabelAction(
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    expanded: Boolean? = null,
    trailingIcon: ImageVector? = null,
) {
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val maxHeight = if (eInk) LocalTsuyomiPagerMaxContentHeight.current else null
    val disclosure = expanded?.let { stringResource(if (it) R.string.search_section_expanded else R.string.search_section_collapsed) }
    TsuyomiSelectableRow(
        selected = false, onClick = onClick, onLongClick = null,
        modifier = modifier.heightIn(min = 48.dp)
            .then(if (maxHeight == null) Modifier else Modifier.heightIn(max = maxHeight))
            .semantics(mergeDescendants = true) {
                if (eInk) contentDescription = label
                disclosure?.let { stateDescription = it }
            },
        contentModifier = Modifier.padding(horizontal = TsuyomiSpacing.Sm, vertical = TsuyomiSpacing.Sm),
    ) {
        if (eInk) {
            TsuyomiMeasuredTextPager(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                fillViewport = false, alwaysShowPageControls = false)
        } else Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        val icon = trailingIcon ?: if (expanded != null) TsuyomiIcons.Next else null
        if (icon != null) {
            val direction = if (LocalLayoutDirection.current == LayoutDirection.Ltr) 1f else -1f
            val rotation = when (expanded) {
                true -> -90f * direction
                false -> 90f * direction
                null -> 0f
            }
            Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp).rotate(rotation))
        }
    }
}

@Composable
internal fun SearchText(text: String, modifier: Modifier = Modifier, error: Boolean = false) {
    val color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    val semantics = modifier.semantics { if (error) semanticError(text) }
    if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
        TsuyomiMeasuredTextPager(text, modifier = semantics, style = MaterialTheme.typography.bodyMedium, color = color,
            fillViewport = false, alwaysShowPageControls = false)
    } else Text(text, semantics.padding(vertical = TsuyomiSpacing.Sm), color = color)
}

internal fun phaseLabel(phase: SearchPhase): Int = when (phase) {
    SearchPhase.IDLE -> R.string.search_idle_title
    SearchPhase.WORKING -> R.string.search_loading_title
    SearchPhase.EMPTY -> R.string.search_empty_message
    SearchPhase.FAILED -> R.string.search_failure_title
    SearchPhase.ZERO_ELIGIBLE -> R.string.search_zero_eligible
    SearchPhase.CANCELLED -> R.string.search_cancelled
    SearchPhase.OFFLINE -> R.string.search_offline_results
    SearchPhase.EXPIRED -> R.string.search_expired
    SearchPhase.CAPPED -> R.string.search_capped
    SearchPhase.PARTIAL -> R.string.search_partial
    SearchPhase.COMPLETE -> R.string.search_complete
}

private fun kindLabel(kind: SourceSearchKind): Int = when (kind) {
    SourceSearchKind.KEYWORD -> R.string.search_kind_keyword
    SourceSearchKind.TITLE -> R.string.search_kind_title
    SourceSearchKind.FULL_TEXT -> R.string.search_kind_full_text
    SourceSearchKind.TAG -> R.string.search_kind_tag
    SourceSearchKind.AUTHOR -> R.string.search_kind_author
    SourceSearchKind.BOOK_ID -> R.string.search_kind_book_id
    SourceSearchKind.BOOK_URL -> R.string.search_kind_book_url
}

