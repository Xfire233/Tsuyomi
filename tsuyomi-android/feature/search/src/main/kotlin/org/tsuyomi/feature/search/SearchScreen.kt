/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.search

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error as semanticError
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.ui.components.CoverImage
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerItemVisible
import org.tsuyomi.core.ui.components.LocalTsuyomiPagerMaxContentHeight
import org.tsuyomi.core.ui.components.TsuyomiSelectableRow
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiCheckboxRow
import org.tsuyomi.core.ui.components.TsuyomiCoverGridCard
import org.tsuyomi.core.ui.components.TsuyomiIconButton
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager
import org.tsuyomi.core.ui.components.TsuyomiModalSheet
import org.tsuyomi.core.ui.components.TsuyomiRadioRow
import org.tsuyomi.core.ui.components.TsuyomiTextField
import org.tsuyomi.core.ui.components.TsuyomiTopBar
import org.tsuyomi.core.ui.components.TsuyomiTopBarAction
import org.tsuyomi.core.ui.components.currentCoverCardLayout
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

@Composable
fun SearchTopBar(layout: SearchLayout, onCycleLayout: () -> Unit, onNavigateUp: () -> Unit) {
    val icon = when (layout) {
        SearchLayout.LIST -> TsuyomiIcons.List
        SearchLayout.COMPACT -> TsuyomiIcons.Compact
        SearchLayout.GRID -> TsuyomiIcons.Grid
    }
    TsuyomiTopBar(
        title = stringResource(R.string.search_topbar_title),
        onNavigateUp = onNavigateUp,
        actions = listOf(TsuyomiTopBarAction(icon, stringResource(when (layout) {
            SearchLayout.LIST -> R.string.search_layout_list
            SearchLayout.COMPACT -> R.string.search_layout_compact
            SearchLayout.GRID -> R.string.search_layout_grid
        }), onCycleLayout)),
    )
}

private enum class SearchSheet { SOURCES, CONDITIONS, HISTORY, STATUS, PRESENTATION }
private class SearchControl(val key: String, val content: @Composable () -> Unit)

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
    val listState = rememberLazyListState()
    val pagerState = rememberTsuyomiMeasuredPagerState()
    var queryHeight by remember { mutableIntStateOf(0) }
    val density = LocalDensity.current
    val usefulRowHeight = with(density) {
        (MaterialTheme.typography.titleMedium.lineHeight.toDp() * 2 +
            MaterialTheme.typography.bodySmall.lineHeight.toDp() +
            MaterialTheme.typography.labelMedium.lineHeight.toDp()).coerceAtLeast(96.dp)
            .plus(TsuyomiSpacing.Sm * 2).roundToPx()
    }
    val selected = remember(state.sources, state.draft.selectedSourceIds) { selectedSources(state) }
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
    val openSheet: (SearchSheet) -> Unit = { queryFocusPending = false; sheet = it; returnFocus = it }
    val closeSheet: () -> Unit = { sheet = null }

    BoxWithConstraints(modifier.fillMaxSize()
        .onPreviewKeyEvent {
            if (sheet == null && it.type == KeyEventType.KeyDown) {
                returnFocus = null
                queryFocusPending = false
            }
            false
        }
        .pointerInput(sheet, returnFocus, queryFocusPending) {
            if (sheet == null && (returnFocus != null || queryFocusPending)) {
                awaitPointerEventScope {
                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                    returnFocus = null
                    queryFocusPending = false
                }
            }
        }) {
        val usefulHeight = if (state.layout == SearchLayout.GRID) {
            with(density) {
                (coverCardHeight(((maxWidth - TsuyomiSpacing.Md * 4) / 3).coerceAtLeast(1.dp)) + TsuyomiSpacing.Md * 2).roundToPx()
            }
        } else usefulRowHeight
        var measuredBodyBudget by remember(eInk, maxWidth, maxHeight, density.fontScale) { mutableStateOf<Int?>(null) }
        // Keep the whole E-ink form pageable until the measured footer proves room for a pinned query.
        val inlineQuery = if (eInk && measuredBodyBudget == null) {
            true
        } else {
            (measuredBodyBudget ?: with(density) { maxHeight.roundToPx() }) < queryHeight + usefulHeight
        }
        val queryLayoutSettled = !eInk || measuredBodyBudget != null
        val restoreModalFocus = sheet == null && queryLayoutSettled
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
        val restoreQueryFocus = restoreModalFocus && returnFocus == null && queryFocusPending
        val controls = mutableListOf<SearchControl>()
        if (inlineQuery) controls += SearchControl("query") {
            SearchQuery(state, onAction, queryValue, editQuery, queryFocus, { queryFocused = it }, Modifier.onSizeChanged { queryHeight = it.height },
                restoreFocus = restoreQueryFocus || (restoreModalFocus && restoreModalFocusToQuery),
                onFocusRestored = { queryFocusPending = false; if (restoreModalFocusToQuery) returnFocus = null })
        }
        controls += SearchControl("query-count") {
            SearchText(stringResource(R.string.search_query_count, state.draft.query.codePointCount(0, state.draft.query.length)))
        }
        state.submitDisabledReason?.let { reason ->
            controls += SearchControl("input-error") { SearchText(reason, error = true) }
        }
        controls += SearchControl("scope") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm)) {
                TsuyomiButton(
                    text = stringResource(if (state.draft.selectedSourceIds == null) R.string.search_sources_default else R.string.search_sources_count, selected.size),
                    onClick = { openSheet(SearchSheet.SOURCES) },
                    modifier = Modifier.weight(1f).searchFocus(triggerFocus.getValue(SearchSheet.SOURCES),
                        restoreFocus = restoreModalFocus && returnFocus == SearchSheet.SOURCES, onRestored = { returnFocus = null }),
                    style = TsuyomiButtonStyle.SECONDARY,
                )
                TsuyomiButton(
                    text = stringResource(R.string.search_conditions),
                    onClick = { openSheet(SearchSheet.CONDITIONS) },
                    modifier = Modifier.weight(1f).searchFocus(triggerFocus.getValue(SearchSheet.CONDITIONS),
                        restoreFocus = restoreModalFocus && returnFocus == SearchSheet.CONDITIONS, onRestored = { returnFocus = null }),
                    style = TsuyomiButtonStyle.SECONDARY,
                )
            }
        }
        if (exclusions.isNotEmpty()) controls += SearchControl("exclusions") {
            SearchText(exclusions, error = true)
        }
        if (state.draftChanged) controls += SearchControl("draft-changed") {
            SearchText(stringResource(R.string.search_draft_changed))
        }
        controls += SearchControl("history") {
            TsuyomiButton(stringResource(R.string.search_history), { openSheet(SearchSheet.HISTORY) },
                Modifier.searchFocus(triggerFocus.getValue(SearchSheet.HISTORY),
                    restoreFocus = restoreModalFocus && returnFocus == SearchSheet.HISTORY, onRestored = { returnFocus = null }), style = TsuyomiButtonStyle.TEXT)
        }
        if (statusVisible) {
            controls += SearchControl("status") {
                SearchLabelAction(
                    label = state.statusMessage ?: stringResource(phaseLabel(state.phase)),
                    onClick = { openSheet(SearchSheet.STATUS) },
                    modifier = Modifier.searchFocus(triggerFocus.getValue(SearchSheet.STATUS),
                        restoreFocus = restoreModalFocus && returnFocus == SearchSheet.STATUS, onRestored = { returnFocus = null })
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
                val failures = state.statuses.mapNotNull { status ->
                    status.failureReason?.let { stringResource(R.string.search_source_failure, status.name, it) }
                }.joinToString("\n")
                if (failures.isNotEmpty()) SearchText(failures, error = true,
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite })
            }
        }
        state.statuses.forEach { status ->
            if (!status.retryAvailable && !status.verificationAvailable) return@forEach
            controls += SearchControl("recovery-${status.sourceId}") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm),
                    verticalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Sm),
                ) {
                    if (status.retryAvailable) TsuyomiButton(
                        text = stringResource(R.string.search_retry_source_action, status.name),
                        onClick = { onAction(SearchAction.Retry(status.sourceId)) },
                        enabled = !status.actionPending,
                        style = TsuyomiButtonStyle.SECONDARY,
                    )
                    if (status.verificationAvailable) TsuyomiButton(
                        text = stringResource(R.string.search_verify_source_action, status.name),
                        onClick = { onAction(SearchAction.Verify(status.sourceId)) },
                        enabled = !status.actionPending,
                        style = TsuyomiButtonStyle.SECONDARY,
                    )
                }
            }
        }
        if (state.phase == SearchPhase.WORKING || state.loadingMore || state.statuses.any { it.actionPending }) {
            controls += SearchControl("cancel") {
                TsuyomiButton(stringResource(R.string.search_cancel), { onAction(SearchAction.Cancel) }, style = TsuyomiButtonStyle.SECONDARY)
            }
        }
        controls += SearchControl("presentation") {
            TsuyomiButton(
                stringResource(if (state.items.isEmpty()) R.string.search_layout_options else R.string.search_loaded_presentation),
                { openSheet(SearchSheet.PRESENTATION) },
                Modifier.searchFocus(triggerFocus.getValue(SearchSheet.PRESENTATION),
                    restoreFocus = restoreModalFocus && returnFocus == SearchSheet.PRESENTATION, onRestored = { returnFocus = null }), style = TsuyomiButtonStyle.TEXT,
            )
        }
        if (state.items.isEmpty() && state.phase == SearchPhase.IDLE) controls += SearchControl("empty-state") {
            SearchText(stringResource(phaseLabel(state.phase)))
        }
        val columns = if (state.layout == SearchLayout.GRID) 3 else 1
        val resultRows = (state.items.size + columns - 1) / columns
        val footer = mutableListOf<SearchControl>()
        if (state.canLoadMore) footer += SearchControl("load-more") {
            TsuyomiButton(stringResource(R.string.search_load_more), { onAction(SearchAction.LoadMore) },
                enabled = !state.loadingMore && state.phase != SearchPhase.CAPPED, style = TsuyomiButtonStyle.SECONDARY)
        }
        if (state.canResearch) footer += SearchControl("research") {
            TsuyomiButton(stringResource(R.string.search_research), { onAction(SearchAction.Research) }, style = TsuyomiButtonStyle.SECONDARY)
        }
        if (state.phase == SearchPhase.CAPPED) footer += SearchControl("cap") {
            SearchText(state.statusMessage ?: stringResource(R.string.search_capped))
        }
        val count = controls.size + resultRows + footer.size
        // Relocate first; only the settled, placed control can acknowledge focus restoration.
        val returnFocusKey = when (returnFocus) {
            SearchSheet.SOURCES, SearchSheet.CONDITIONS -> "scope"
            SearchSheet.HISTORY -> "history"
            SearchSheet.STATUS -> "status"
            SearchSheet.PRESENTATION -> "presentation"
            null -> null
        }
        val returnFocusIndex = controls.indexOfFirst { it.key == returnFocusKey }
        LaunchedEffect(sheet, eInk, inlineQuery, returnFocus, returnFocusIndex) {
            if (sheet == null && returnFocus != null) {
                if (returnFocusIndex >= 0 && returnFocusKey != null) {
                    if (eInk) pagerState.moveToAnchor(returnFocusKey) else listState.scrollToItem(returnFocusIndex)
                } else if (inlineQuery) {
                    if (eInk) pagerState.moveToAnchor("query") else listState.scrollToItem(0)
                }
            }
        }
        val itemKey: (Int) -> String = { index ->
            when {
                index < controls.size -> controls[index].key
                index < controls.size + resultRows -> bookKey(state.items[(index - controls.size) * columns])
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
        Column(Modifier.fillMaxSize()) {
            if (!inlineQuery) SearchQuery(state, onAction, queryValue, editQuery, queryFocus, { queryFocused = it }, Modifier.onSizeChanged { queryHeight = it.height },
                restoreFocus = restoreQueryFocus || (restoreModalFocus && restoreModalFocusToQuery),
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
            }
        }
    }
    sheet?.let { current ->
        val entries = searchSheetControls(current, state, { action ->
            if (action is SearchAction.Verify) closeSheet()
            onAction(action)
        }, expandedSources,
            onToggleSection = { id ->
                expandedSources = if (id in expandedSources) expandedSources - id else expandedSources + id
                sectionFocus[id]?.requestFocus()
            }, onRestore = { id -> onAction(SearchAction.RestoreHistory(id)); closeSheet() },
            sectionFocus = { id -> sectionFocus.getOrPut(id) { FocusRequester() } })
        TsuyomiModalSheet(onDismissRequest = closeSheet) {
            val doneFocus = remember { FocusRequester() }
            LaunchedEffect(current, eInk) { doneFocus.requestFocus() }
            TsuyomiButton(stringResource(R.string.search_done), closeSheet,
                Modifier.focusRequester(doneFocus).padding(horizontal = TsuyomiSpacing.Md), style = TsuyomiButtonStyle.TEXT)
            if (eInk) {
                TsuyomiMeasuredPager(
                    itemCount = entries.size, itemKey = { entries[it].key },
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = TsuyomiSpacing.Md).testTag("search-sheet-pager"),
                    itemContent = { entries[it].content() },
                )
            } else {
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).padding(horizontal = TsuyomiSpacing.Md).testTag("search-sheet-scroll")) {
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
        isError = !state.submitEnabled && !state.submitDisabledReason.isNullOrBlank(),
        trailingIcon = {
            TsuyomiIconButton(TsuyomiIcons.Search, stringResource(R.string.search_submit_description),
                { onAction(SearchAction.Submit) }, enabled = state.submitEnabled,
                modifier = Modifier.semantics { state.submitDisabledReason?.let { stateDescription = it } })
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
    var placed by remember(requester) { mutableStateOf(false) }
    var focused by remember(requester) { mutableStateOf(false) }
    LaunchedEffect(requester, placed, focused) {
        if (placed) {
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
): List<SearchControl> {
    val controls = mutableListOf<SearchControl>()
    fun text(key: String, content: String, error: Boolean = false) {
        controls += SearchControl(key) { SearchText(content, error = error) }
    }
    when (sheet) {
        SearchSheet.SOURCES -> {
            text("title", stringResource(R.string.search_sources))
            if (state.sources.isEmpty()) text("empty", stringResource(R.string.search_no_sources))
            state.sources.forEach { source ->
                val selected = state.draft.selectedSourceIds?.contains(source.sourceId)
                    ?: (source.descriptor != null && source.unavailableReason == null)
                val reason = source.unavailableReason ?: source.exclusionReason
                val label = listOfNotNull(source.name, reason).joinToString("\n")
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
            text("title", stringResource(R.string.search_conditions))
            text("kind-label", stringResource(R.string.search_kind))
            val selected = selectedSources(state)
            val kinds = selected.flatMap { it.descriptor?.queryKinds.orEmpty() }.toSet()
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
            text("title", stringResource(R.string.search_history))
            if (state.history.isEmpty()) text("empty", stringResource(R.string.search_history_empty))
            state.history.forEach { entry ->
                controls += SearchControl("history-${entry.id}") {
                    SearchLabelAction(entry.label, { onRestore(entry.id) })
                }
                controls += SearchControl("delete-${entry.id}") {
                    SearchLabelAction(stringResource(R.string.search_history_delete, entry.label),
                        { onAction(SearchAction.DeleteHistory(entry.id)) })
                }
            }
            if (state.history.isNotEmpty()) controls += SearchControl("clear") {
                TsuyomiButton(stringResource(R.string.search_history_clear), { onAction(SearchAction.ClearHistory) }, style = TsuyomiButtonStyle.SECONDARY)
            }
        }
        SearchSheet.STATUS -> {
            text("title", stringResource(R.string.search_status_details))
            state.statuses.forEach { status ->
                text("status-${status.sourceId}", stringResource(R.string.search_source_status, status.name, status.itemCount))
                status.message?.let { text("reason-${status.sourceId}", it, status.retryAvailable || status.verificationAvailable) }
                if (status.retryAvailable) controls += SearchControl("retry-${status.sourceId}") {
                    TsuyomiButton(stringResource(R.string.search_retry_action), { onAction(SearchAction.Retry(status.sourceId)) },
                        enabled = !status.actionPending, style = TsuyomiButtonStyle.SECONDARY)
                }
                if (status.verificationAvailable) controls += SearchControl("verify-${status.sourceId}") {
                    TsuyomiButton(stringResource(R.string.search_open_verification), { onAction(SearchAction.Verify(status.sourceId)) },
                        enabled = !status.actionPending, style = TsuyomiButtonStyle.SECONDARY)
                }
                if (status.offlineAvailable) controls += SearchControl("offline-${status.sourceId}") {
                    TsuyomiButton(stringResource(R.string.search_offline_action), { onAction(SearchAction.UseOffline(status.sourceId)) },
                        enabled = !status.actionPending, style = TsuyomiButtonStyle.SECONDARY)
                }
            }
            if (state.statuses.isEmpty()) text("summary", state.statusMessage ?: stringResource(phaseLabel(state.phase)))
        }
        SearchSheet.PRESENTATION -> {
            text("layout", stringResource(R.string.search_layout_options))
            SearchLayout.entries.forEach { layout ->
                val label = stringResource(when (layout) {
                    SearchLayout.LIST -> R.string.search_list
                    SearchLayout.COMPACT -> R.string.search_compact
                    SearchLayout.GRID -> R.string.search_grid
                })
                controls += SearchControl("layout-$layout") {
                    TsuyomiRadioRow(label, state.layout == layout, { onAction(SearchAction.SetLayout(layout)) })
                }
            }
            if (state.items.isNotEmpty()) {
                text("sort", stringResource(R.string.search_loaded_sort))
                SearchLoadedSort.entries.forEach { sort ->
                    val label = stringResource(when (sort) {
                        SearchLoadedSort.ARRIVAL -> R.string.search_sort_arrival
                        SearchLoadedSort.TITLE -> R.string.search_sort_title
                        SearchLoadedSort.AUTHOR -> R.string.search_sort_author
                        SearchLoadedSort.SOURCE -> R.string.search_sort_source
                    })
                    controls += SearchControl("sort-$sort") {
                        TsuyomiRadioRow(label, state.sort == sort, { onAction(SearchAction.SetSort(sort)) })
                    }
                }
            }
        }
    }

    return controls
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
private fun SearchLabelAction(label: String, onClick: () -> Unit, modifier: Modifier = Modifier, expanded: Boolean? = null) {
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val maxHeight = if (eInk) LocalTsuyomiPagerMaxContentHeight.current else null
    val disclosure = expanded?.let { stringResource(if (it) R.string.search_section_expanded else R.string.search_section_collapsed) }
    TsuyomiSelectableRow(
        selected = false, onClick = onClick, onLongClick = null,
        modifier = modifier.heightIn(min = 48.dp)
            .then(if (maxHeight == null) Modifier else Modifier.heightIn(max = maxHeight))
            .semantics(mergeDescendants = true) {
                contentDescription = label
                disclosure?.let { stateDescription = it }
            },
        contentModifier = Modifier.padding(horizontal = TsuyomiSpacing.Sm, vertical = TsuyomiSpacing.Sm),
    ) {
        if (eInk) {
            TsuyomiMeasuredTextPager(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium,
                fillViewport = false, alwaysShowPageControls = false)
        } else Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
    }
}

@Composable
private fun SearchText(text: String, modifier: Modifier = Modifier, error: Boolean = false) {
    val color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    val semantics = modifier.semantics { if (error) semanticError(text) }
    if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
        TsuyomiMeasuredTextPager(text, modifier = semantics, style = MaterialTheme.typography.bodyMedium, color = color,
            fillViewport = false, alwaysShowPageControls = false)
    } else Text(text, semantics.padding(vertical = TsuyomiSpacing.Sm), color = color)
}

private fun phaseLabel(phase: SearchPhase): Int = when (phase) {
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

@Composable
private fun SearchResultRow(
    books: List<SourceBookSummary>, start: Int, columns: Int, layout: SearchLayout,
    sourceNames: Map<String, String>,
    onSelectBook: (SourceBookSummary) -> Unit, coverState: @Composable (SourceBookSummary) -> CoverUiState,
    onCoverVisibility: (SourceBookSummary, Boolean) -> Unit,
) {
    if (layout == SearchLayout.GRID) {
        Row(Modifier.fillMaxWidth().padding(horizontal = TsuyomiSpacing.Md)
            .padding(top = if (start == 0) TsuyomiSpacing.Md else TsuyomiSpacing.Sm, bottom = TsuyomiSpacing.Sm),
            horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Md)) {
            repeat(columns) { offset ->
                Column(Modifier.weight(1f)) {
                    books.getOrNull(start + offset)?.let { book ->
                        val sourceLabel = sourceNames[book.identity.sourceId] ?: book.identity.sourceId
                        SearchCoverVisibility(book, onCoverVisibility)
                        TsuyomiCoverGridCard(
                            title = book.title, supportingText = book.author ?: sourceLabel,
                            onClick = { onSelectBook(book) }, cover = { CoverImage(coverState(book), Modifier.fillMaxSize()) },
                            modifier = Modifier.testTag("search-grid-${bookKey(book)}"), titleInsideCover = true,
                        )
                    }
                }
            }
        }
    } else {
        val book = books[start]
        val sourceLabel = sourceNames[book.identity.sourceId] ?: book.identity.sourceId
        if (layout == SearchLayout.LIST) {
            SearchCoverVisibility(book, onCoverVisibility)
            SearchListRow(book, sourceLabel, onSelectBook, coverState(book))
        } else SearchCompactRow(book, sourceLabel, onSelectBook)
        HorizontalDivider()
    }
}

@Composable
private fun SearchCoverVisibility(book: SourceBookSummary, onCoverVisibility: (SourceBookSummary, Boolean) -> Unit) {
    val visible = LocalTsuyomiPagerItemVisible.current
    DisposableEffect(book.identity, book.coverUrl, book.canonicalUrl, book.coverPurpose, visible) {
        if (visible) onCoverVisibility(book, true)
        onDispose { if (visible) onCoverVisibility(book, false) }
    }
}

private fun bookKey(book: SourceBookSummary): String = "${book.identity.sourceId}:${book.identity.remoteBookId}"

@Composable
private fun SearchListRow(book: SourceBookSummary, sourceLabel: String, onSelectBook: (SourceBookSummary) -> Unit, coverState: CoverUiState) {
    val typography = MaterialTheme.typography
    val rowHeight = with(LocalDensity.current) {
        (typography.titleMedium.lineHeight.toDp() * 2 +
            (if (book.author == null) 0.dp else typography.bodySmall.lineHeight.toDp()) +
            typography.labelMedium.lineHeight.toDp()).coerceAtLeast(96.dp)
    }
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { onSelectBook(book) }
        .padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm), verticalAlignment = Alignment.CenterVertically) {
        CoverImage(coverState, Modifier.height(rowHeight).aspectRatio(currentCoverCardLayout().leadingArtworkAspectRatio)
            .testTag("search-list-cover-${bookKey(book)}"))
        Column(Modifier.weight(1f).height(rowHeight).padding(start = TsuyomiSpacing.Md), verticalArrangement = Arrangement.SpaceBetween) {
            Text(book.title, style = typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            book.author?.let { Text(stringResource(R.string.search_author, it), style = typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
            Text(stringResource(R.string.search_source_label, sourceLabel), style = typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun SearchCompactRow(book: SourceBookSummary, sourceLabel: String, onSelectBook: (SourceBookSummary) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable(role = Role.Button) { onSelectBook(book) }
        .padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(book.title, style = MaterialTheme.typography.titleSmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text(listOfNotNull(book.author, sourceLabel).joinToString(" · "), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
