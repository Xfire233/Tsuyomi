/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.search

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.ui.components.TsuyomiOverflowAction
import org.tsuyomi.core.ui.components.TsuyomiTopBar
import org.tsuyomi.core.ui.components.TsuyomiTopBarAction
import org.tsuyomi.core.ui.icons.TsuyomiIcons

@Composable
fun SearchTopBar(
    layout: SearchLayout,
    loadedCount: Int,
    sort: SearchLoadedSort,
    onCycleLayout: () -> Unit,
    onSelectSort: (SearchLoadedSort) -> Unit,
    onNavigateUp: () -> Unit,
) {
    BoxWithConstraints {
        val hasLoadedResults = loadedCount > 0
        // Putting both actions behind one trigger gives the title and count another 48dp.
        val foldActions = hasLoadedResults && maxWidth < 360.dp
        val layoutLabel = stringResource(when (layout) {
            SearchLayout.LIST -> R.string.search_layout_list
            SearchLayout.COMPACT -> R.string.search_layout_compact
            SearchLayout.GRID -> R.string.search_layout_grid
        })
        val sortTitle = stringResource(R.string.search_loaded_sort)
        val sortOptions = if (hasLoadedResults) SearchLoadedSort.entries.map { option ->
            TsuyomiOverflowAction(
                label = stringResource(option.labelResource()),
                selected = option == sort,
                section = sortTitle.takeIf { foldActions && option == SearchLoadedSort.ARRIVAL },
                onClick = { if (option != sort) onSelectSort(option) },
            )
        } else emptyList()
        // Dismiss the old popup when its anchor is replaced by the narrow/wide variant.
        key(foldActions) {
            TsuyomiTopBar(
                title = stringResource(R.string.search_topbar_title),
                subtitle = if (hasLoadedResults) stringResource(R.string.search_loaded_count, loadedCount) else null,
                onNavigateUp = onNavigateUp,
                maxVisibleActions = if (foldActions) 0 else null,
                overflow = if (foldActions) sortOptions else emptyList(),
                actions = buildList {
                    add(TsuyomiTopBarAction(
                        icon = when (layout) {
                            SearchLayout.LIST -> TsuyomiIcons.List
                            SearchLayout.COMPACT -> TsuyomiIcons.Compact
                            SearchLayout.GRID -> TsuyomiIcons.Grid
                        },
                        label = layoutLabel,
                        onClick = onCycleLayout,
                        menuTitle = if (foldActions) stringResource(R.string.search_cycle_layout) else null,
                        stateDescription = layoutLabel.takeIf { foldActions },
                    ))
                    if (hasLoadedResults && !foldActions) {
                        add(TsuyomiTopBarAction(
                            icon = TsuyomiIcons.Filter,
                            label = sortTitle,
                            onClick = {}, // Menu actions use the shared trigger, not this callback.
                            menuTitle = sortTitle,
                            stateDescription = stringResource(sort.labelResource()),
                            menu = sortOptions,
                        ))
                    }
                },
            )
        }
    }
}

private fun SearchLoadedSort.labelResource(): Int = when (this) {
    SearchLoadedSort.ARRIVAL -> R.string.search_sort_arrival
    SearchLoadedSort.TITLE -> R.string.search_sort_title
    SearchLoadedSort.AUTHOR -> R.string.search_sort_author
    SearchLoadedSort.SOURCE -> R.string.search_sort_source
}
