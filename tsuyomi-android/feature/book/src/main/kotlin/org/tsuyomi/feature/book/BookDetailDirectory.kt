/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.book

import android.content.res.Resources
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.theme.accentContainer
import org.tsuyomi.core.ui.theme.accentRowHighlight
import org.tsuyomi.core.ui.theme.onAccentRowHighlight
import org.tsuyomi.core.ui.theme.activeAccent
import org.tsuyomi.core.ui.theme.instantMotion
import org.tsuyomi.core.ui.theme.onAccentContainer
import org.tsuyomi.core.ui.theme.rememberSystemReducedMotion
import org.tsuyomi.core.ui.theme.tsuyomiAnimateFloatAsState
import org.tsuyomi.core.ui.components.TsuyomiToggleChip
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.components.rememberTsuyomiMeasuredPagerState
import org.tsuyomi.core.ui.components.TsuyomiIconButton
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiCheckboxRow
import org.tsuyomi.core.ui.components.TsuyomiRadioRow
import org.tsuyomi.core.ui.components.TsuyomiTriStateCheckboxRow
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.shared.sourcecontract.ReaderNavigationTarget
import org.tsuyomi.shared.sourcecontract.SourceDirectoryUnit

@Composable
internal fun DetailVolumeHeader(
    title: String,
    chapterCount: Int,
    expanded: Boolean,
    onToggle: () -> Unit,
    unit: SourceDirectoryUnit = SourceDirectoryUnit.CHAPTER,
) {
    val environment = LocalDisplayEnvironment.current
    val instant = environment.instantMotion || rememberSystemReducedMotion()
    val chevronAngle = tsuyomiAnimateFloatAsState(if (expanded) 0f else -90f, instant, "volumeChevron")
    val state = stringResource(if (expanded) R.string.book_volume_expanded else R.string.book_volume_collapsed)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(role = Role.Button, onClick = onToggle)
            .heightIn(min = 48.dp)
            .padding(start = TsuyomiSpacing.Md, end = TsuyomiSpacing.Xs)
            .semantics { stateDescription = state },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            title,
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            stringResource(if (unit == SourceDirectoryUnit.PAGE) R.string.book_page_count else R.string.book_chapter_count, chapterCount),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Icon(
            imageVector = TsuyomiIcons.Disclosure,
            contentDescription = null,
            modifier = Modifier.size(48.dp).padding(12.dp).rotate(chevronAngle),
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun DetailDirectoryHeader(
    totalChapters: Int,
    unreadOnly: Boolean,
    unreadFilterAvailable: Boolean,
    descending: Boolean,
    onToggleUnreadOnly: () -> Unit,
    onToggleOrder: () -> Unit,
    unit: SourceDirectoryUnit = SourceDirectoryUnit.CHAPTER,
) {
    val filterStateDescription = stringResource(
        when {
            unreadOnly -> R.string.book_unread_filter_active
            unit == SourceDirectoryUnit.PAGE -> R.string.book_unread_filter_all_pages
            else -> R.string.book_unread_filter_all
        },
    )
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .padding(start = TsuyomiSpacing.Md, end = TsuyomiSpacing.Xs),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Xs),
    ) {
        Row(
            modifier = Modifier.heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                TsuyomiIcons.List,
                contentDescription = null,
                modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                stringResource(R.string.book_full_directory),
                modifier = Modifier.padding(start = TsuyomiSpacing.Sm).semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
            )
            Text(
                stringResource(if (unit == SourceDirectoryUnit.PAGE) R.string.book_page_count else R.string.book_chapter_count, totalChapters),
                modifier = Modifier.padding(start = TsuyomiSpacing.Sm),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TsuyomiToggleChip(
                text = stringResource(R.string.book_unread_only),
                selected = unreadOnly,
                stateDescription = filterStateDescription,
                onClick = onToggleUnreadOnly,
                enabled = unreadFilterAvailable,
                compact = true,
                leadingIcon = if (unreadOnly) TsuyomiIcons.Selected else TsuyomiIcons.Filter,
                modifier = Modifier.testTag("detail-unread-filter"),
            )
            TsuyomiIconButton(
                imageVector = if (descending) TsuyomiIcons.ToBottom else TsuyomiIcons.ToTop,
                contentDescription = stringResource(
                    if (descending) R.string.book_order_descending else R.string.book_order_ascending,
                ),
                onClick = onToggleOrder,
                enabled = totalChapters > 0,
                modifier = Modifier.size(48.dp),
            )
        }
    }
}

@Composable
fun unavailableChaptersNotice(ranges: List<IntRange>): String {
    val first = LocalResources.current.chapterRangeLabel(ranges.first())
    return if (ranges.size > 1) {
        stringResource(R.string.book_unavailable_chapter_ranges_notice, first, ranges.size)
    } else {
        stringResource(R.string.book_unavailable_chapters_notice, first)
    }
}

@Composable
internal fun DetailUnavailableChapters(directory: BookDirectory) {
    val ranges = directory.unavailableChapterRanges
    if (ranges.isEmpty()) return
    var detailsOpen by rememberSaveable(directory.identity.storageKey) { mutableStateOf(false) }
    val detailsFocus = remember { FocusRequester() }
    TsuyomiButton(
        text = stringResource(R.string.book_unavailable_chapters_details),
        onClick = { detailsOpen = true },
        style = TsuyomiButtonStyle.TEXT,
        modifier = Modifier.padding(horizontal = TsuyomiSpacing.Md).focusRequester(detailsFocus),
    )
    if (detailsOpen) {
        val resources = LocalResources.current
        val advice = stringResource(R.string.book_unavailable_chapters_advice)
        val details = remember(resources, ranges, advice) {
            ranges.joinToString(separator = "\n", postfix = "\n\n$advice") { resources.chapterRangeLabel(it) }
        }
        TsuyomiDialog(
            onDismissRequest = { detailsOpen = false },
            title = stringResource(R.string.book_unavailable_chapters_title),
            text = details,
            restoreFocusTo = detailsFocus,
        )
    }
}

private fun Resources.chapterRangeLabel(range: IntRange): String = if (range.first == range.last) {
    getString(R.string.book_unavailable_chapter_number, range.first)
} else {
    getString(R.string.book_unavailable_chapter_range, range.first, range.last)
}

@Composable
internal fun DetailModuleHeader(icon: ImageVector, title: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(
            title,
            modifier = Modifier.padding(start = TsuyomiSpacing.Sm).semantics { heading() },
            style = MaterialTheme.typography.titleMedium,
        )
    }
}

@Immutable
internal data class DetailChapterStatusLabels(
    val updated: String,
    val read: String,
    val unread: String,
    val downloaded: String,
    val current: String,
    val currentBadge: String,
)

@Composable
internal fun rememberDetailChapterStatusLabels(): DetailChapterStatusLabels {
    val updated = stringResource(R.string.book_chapter_updated)
    val read = stringResource(R.string.book_chapter_read)
    val unread = stringResource(R.string.book_chapter_unread)
    val downloaded = stringResource(R.string.book_chapter_downloaded)
    val current = stringResource(R.string.book_chapter_current)
    val currentBadge = stringResource(R.string.book_current_badge)
    return remember(updated, read, unread, downloaded, current, currentBadge) {
        DetailChapterStatusLabels(updated, read, unread, downloaded, current, currentBadge)
    }
}

@Immutable
internal data class DetailChapterTextStyles(
    val current: TextStyle,
    val read: TextStyle,
    val unread: TextStyle,
)

@Composable
internal fun rememberDetailChapterTextStyles(): DetailChapterTextStyles {
    val base = MaterialTheme.typography.bodyMedium
    return remember(base) {
        DetailChapterTextStyles(
            current = base.copy(fontWeight = FontWeight.Bold),
            read = base.copy(fontWeight = FontWeight.Normal),
            unread = base.copy(fontWeight = FontWeight.Medium),
        )
    }
}

@Composable
internal fun DetailChapterRow(
    item: DetailChapterItem,
    onSelectChapter: (ReaderNavigationTarget) -> Unit,
    downloaded: Boolean,
    statusLabels: DetailChapterStatusLabels = rememberDetailChapterStatusLabels(),
    textStyles: DetailChapterTextStyles = rememberDetailChapterTextStyles(),
) {
    val status = buildString {
        fun appendLabel(label: String) {
            if (isNotEmpty()) append('，')
            append(label)
        }
        if (item.updated) appendLabel(statusLabels.updated)
        item.read?.let { appendLabel(if (it) statusLabels.read else statusLabels.unread) }
        if (downloaded) appendLabel(statusLabels.downloaded)
        if (item.current) appendLabel(statusLabels.current)
    }
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .then(
                if (!item.current) Modifier
                else Modifier.background(if (eInk) MaterialTheme.colorScheme.surfaceVariant else MaterialTheme.colorScheme.accentRowHighlight),
            )
            .clickable(role = Role.Button) { onSelectChapter(item.chapter) }
            .testTag("detail-chapter-${item.chapter.contentId}")
            .semantics(mergeDescendants = true) {
                if (status.isNotEmpty()) stateDescription = status
            }
            .heightIn(min = 56.dp)
            .padding(horizontal = TsuyomiSpacing.Md, vertical = TsuyomiSpacing.Sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        DetailChapterMarker(item)
        Spacer(Modifier.size(TsuyomiSpacing.Sm))
        Text(
            item.chapter.title,
            modifier = Modifier.weight(1f),
            style = when {
                item.current -> textStyles.current
                item.read == true -> textStyles.read
                else -> textStyles.unread
            },
            color = when {
                item.current && !eInk -> MaterialTheme.colorScheme.onAccentRowHighlight
                item.read == true -> MaterialTheme.colorScheme.outline
                else -> MaterialTheme.colorScheme.onSurface
            },
        )
        if (downloaded) {
            Icon(
                TsuyomiIcons.Downloaded,
                contentDescription = statusLabels.downloaded,
                modifier = Modifier.size(20.dp),
            )
        }
        if (item.current) {
            Surface(
                modifier = Modifier.padding(start = TsuyomiSpacing.Xs),
                shape = MaterialTheme.shapes.small,
                color = if (eInk) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.accentContainer,
                contentColor = if (eInk) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onAccentRowHighlight,
            ) {
                Text(
                    statusLabels.currentBadge,
                    modifier = Modifier.padding(horizontal = TsuyomiSpacing.Sm, vertical = 2.dp),
                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Medium),
                )
            }
        }
    }
}

@Composable
internal fun DetailChapterMarker(item: DetailChapterItem) {
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
        when {
            item.current && !eInk -> Box(
                Modifier
                    .size(width = 3.dp, height = 20.dp)
                    .background(MaterialTheme.colorScheme.activeAccent, androidx.compose.foundation.shape.RoundedCornerShape(99.dp)),
            )
            item.updated -> Box(Modifier.size(8.dp).background(if (eInk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.activeAccent, CircleShape))
            item.read == false -> Box(Modifier.size(6.dp).background(if (eInk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f), CircleShape))
            item.read == true -> Unit
            else -> Box(Modifier.size(6.dp).border(1.dp, MaterialTheme.colorScheme.outlineVariant, CircleShape))
        }
    }
}

private enum class CacheControl { MODE, SELECT_ALL, START, CLOSE, PROGRESS, CANCEL }
private val selectionControls = listOf(CacheControl.MODE, CacheControl.SELECT_ALL, CacheControl.START, CacheControl.CLOSE)
private val workingControls = listOf(CacheControl.PROGRESS, CacheControl.CANCEL)

@Composable
internal fun DetailCacheSelectionToolbar(
    cacheState: DetailCacheState,
    selectableChapterIds: Set<String>,
    onCacheAction: (DetailCacheAction) -> Unit,
    focusRequester: FocusRequester,
    hasReadableChapters: Boolean,
) {
    val redownload = cacheState.mode == DetailCacheMode.REDOWNLOAD
    val selectedInScope = selectableChapterIds.count { it in cacheState.selectedChapterIds }
    val selectedCount = if (hasReadableChapters) cacheState.selectedChapterIds.size else 0
    val selectionState = when {
        selectedInScope == 0 -> ToggleableState.Off
        selectedInScope == selectableChapterIds.size -> ToggleableState.On
        else -> ToggleableState.Indeterminate
    }
    val selectAllLabel = stringResource(
        if (selectionState == ToggleableState.On) R.string.book_cache_deselect_all else R.string.book_cache_select_all,
    )
    val controls = if (cacheState.working) workingControls else selectionControls
    val control: @Composable (Int) -> Unit = { index ->
        when (controls[index]) {
            CacheControl.PROGRESS -> Text(
                text = stringResource(if (redownload) R.string.book_redownload_working else R.string.book_cache_working, cacheState.remaining),
                modifier = Modifier.heightIn(min = 48.dp),
                style = MaterialTheme.typography.labelLarge,
            )
            CacheControl.CANCEL -> TsuyomiButton(
                text = stringResource(R.string.book_cache_cancel),
                onClick = { onCacheAction(DetailCacheAction.Cancel) },
                style = TsuyomiButtonStyle.SECONDARY,
                modifier = Modifier.focusRequester(focusRequester).testTag("detail-cache-cancel"),
            )
            CacheControl.MODE -> Row(Modifier.fillMaxWidth().selectableGroup()) {
                for (mode in DetailCacheMode.entries) {
                    val missing = mode == DetailCacheMode.MISSING
                    TsuyomiRadioRow(
                        label = stringResource(if (missing) R.string.book_cache_missing else R.string.book_redownload),
                        selected = mode == cacheState.mode,
                        onClick = { onCacheAction(DetailCacheAction.SetMode(mode)) },
                        modifier = Modifier.weight(1f).then(
                            if (selectableChapterIds.isEmpty() && mode != cacheState.mode) Modifier.focusRequester(focusRequester)
                            else Modifier,
                        ),
                    )
                }
            }
            CacheControl.SELECT_ALL -> TsuyomiTriStateCheckboxRow(
                state = selectionState,
                label = selectAllLabel,
                enabled = selectableChapterIds.isNotEmpty(),
                onClick = { onCacheAction(DetailCacheAction.ToggleAll(selectableChapterIds)) },
                modifier = Modifier
                    .then(if (selectableChapterIds.isNotEmpty()) Modifier.focusRequester(focusRequester) else Modifier)
                    .focusProperties { canFocus = true }
                    .testTag("detail-cache-toggle-all"),
            )
            CacheControl.START -> TsuyomiButton(
                text = stringResource(if (redownload) R.string.book_redownload_selected else R.string.book_cache_start_selected, selectedCount),
                onClick = { onCacheAction(DetailCacheAction.Start) },
                modifier = Modifier.testTag("detail-cache-start"),
                enabled = selectedCount > 0,
            )
            CacheControl.CLOSE -> TsuyomiIconButton(
                imageVector = TsuyomiIcons.Close,
                contentDescription = stringResource(R.string.book_cache_close_selection),
                onClick = { onCacheAction(DetailCacheAction.Close) },
                modifier = Modifier.testTag("detail-cache-close"),
            )
        }
    }
    val modifier = Modifier.fillMaxWidth().padding(horizontal = TsuyomiSpacing.Xs)
    if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
        // Delegate page navigation to Detail; never require all wrapped control rows to fit together.
        val pager = androidx.compose.runtime.key(cacheState.working) { rememberTsuyomiMeasuredPagerState() }
        TsuyomiMeasuredPager(
            itemCount = controls.size, itemKey = { controls[it].name }, itemContent = control,
            state = pager, modifier = modifier, fillViewport = false, wrapItems = true,
            horizontalSpacing = TsuyomiSpacing.Xs, verticalSpacing = TsuyomiSpacing.Xs,
            verticalAlignment = Alignment.CenterVertically,
        )
    } else {
        FlowRow(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Xs),
            verticalArrangement = Arrangement.spacedBy(TsuyomiSpacing.Xs),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            for (index in controls.indices) control(index)
        }
    }
}


@Composable
internal fun DetailCacheChapterRow(
    item: DetailChapterItem,
    cacheState: DetailCacheState,
    onCacheAction: (DetailCacheAction) -> Unit,
) {
    val id = item.chapter.contentId
    val downloaded = id in cacheState.cachedChapterIds
    val labels = rememberDetailChapterStatusLabels()
    val status = listOfNotNull(
        labels.updated.takeIf { item.updated },
        item.read?.let { if (it) labels.read else labels.unread },
        labels.downloaded.takeIf { downloaded },
        labels.current.takeIf { item.current },
    ).joinToString("，")
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        TsuyomiCheckboxRow(
            label = item.chapter.title,
            checked = item.chapter.contentId in cacheState.selectedChapterIds,
            onCheckedChange = { onCacheAction(DetailCacheAction.Toggle(item.chapter.contentId)) },
            modifier = Modifier
                .padding(end = 48.dp)
                .testTag("detail-cache-chapter-$id")
                .semantics { if (status.isNotEmpty()) stateDescription = status },
            enabled = !cacheState.working && cacheState.eligible(id),
        )
        when (cacheState.chapters[id]) {
            DetailChapterCachePhase.QUEUED -> DetailCacheStatusIcon(
                imageVector = TsuyomiIcons.Cache,
                contentDescription = stringResource(R.string.book_cache_queued),
            )
            DetailChapterCachePhase.CACHING -> DetailCacheStatusIcon(
                imageVector = TsuyomiIcons.Cache,
                contentDescription = stringResource(R.string.book_cache_caching),
            )
            DetailChapterCachePhase.CACHED, null -> if (downloaded) DetailCacheStatusIcon(
                imageVector = TsuyomiIcons.Downloaded,
                contentDescription = stringResource(R.string.book_chapter_downloaded),
            )
            DetailChapterCachePhase.FAILED -> DetailCacheStatusIcon(
                imageVector = TsuyomiIcons.Close,
                contentDescription = stringResource(R.string.book_cache_failed),
                tint = MaterialTheme.colorScheme.error,
            )
            DetailChapterCachePhase.CANCELLED -> DetailCacheStatusIcon(
                imageVector = TsuyomiIcons.Close,
                contentDescription = stringResource(R.string.book_cache_cancelled),
            )
        }
    }
}

@Composable
private fun DetailCacheStatusIcon(
    imageVector: ImageVector,
    contentDescription: String,
    tint: androidx.compose.ui.graphics.Color = MaterialTheme.colorScheme.onSurfaceVariant,
) {
    Icon(
        imageVector = imageVector,
        contentDescription = contentDescription,
        modifier = Modifier
            .padding(end = TsuyomiSpacing.Md)
            .size(20.dp),
        tint = tint,
    )
}
