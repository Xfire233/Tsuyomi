/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.library

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.components.rememberTsuyomiMeasuredPagerState
import org.tsuyomi.core.ui.components.TsuyomiMenuItem
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import org.tsuyomi.core.ui.components.StateView
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiStateKind
import org.tsuyomi.core.ui.components.TsuyomiTopBar
import org.tsuyomi.core.ui.components.TsuyomiTopBarAction
import org.tsuyomi.core.ui.components.TsuyomiOverflowAction
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.core.ui.components.TsuyomiSelectableRow
import org.tsuyomi.core.ui.icons.TsuyomiIcons
import org.tsuyomi.feature.library.LibraryLayout
import org.tsuyomi.feature.library.RemoteMirrorBookSurface
import org.tsuyomi.shared.model.BookIdentity
import org.tsuyomi.shared.sourcecontract.RemoteTarget
import org.tsuyomi.shared.sourcecontract.SourceBookSummary


fun remoteLibrarySelectionId(book: SourceBookSummary): String =
    "${book.identity.sourceId.length}:${book.identity.sourceId}${book.identity.remoteBookId}"

enum class RemoteLibraryViewState {
    IDLE,
    LOADING,
    CONTENT,
    EMPTY,
    ERROR,
    LOGIN_REQUIRED,
    VERIFICATION_REQUIRED,
    CANCELLED,
    COPIED,
}

@Composable
fun RemoteLibraryScreen(
    sourceId: String,
    sourceName: String,
    books: List<SourceBookSummary>,
    selectedIds: Set<String>,
    state: RemoteLibraryViewState,
    message: String?,
    onNavigateUp: () -> Unit,
    onRefresh: (() -> Unit)?,
    onToggleSelection: (SourceBookSummary) -> Unit,
    onClearSelection: () -> Unit,
    onRequestCopy: (() -> Unit)?,
    onOpenVerification: () -> Unit,
    onOpenBook: (SourceBookSummary) -> Unit,
    modifier: Modifier = Modifier,
    coverState: @Composable (SourceBookSummary) -> org.tsuyomi.core.media.api.CoverUiState = { book ->
        org.tsuyomi.core.media.api.CoverUiState.Fallback(
            org.tsuyomi.core.media.api.FallbackSpec(book.title, book.identity.sourceId),
        )
    },
    onCoverVisibility: (SourceBookSummary, Boolean) -> Unit = { _, _ -> },
    targets: List<RemoteTarget> = emptyList(),
    selectedTargetId: String? = null,
    onSelectTarget: (String?) -> Unit = {},
    onOpenTarget: (String) -> Unit = {},
    groupingEnabled: Boolean = false,
    onGroupingEnabledChange: (Boolean) -> Unit = {},
    refreshFailure: Boolean = false,
    unresolvedBookOperations: Map<String, String> = emptyMap(),
    removeConfirmationBook: SourceBookSummary? = null,
    onDismissRemoveConfirmation: () -> Unit = {},
    onConfirmRemove: (SourceBookSummary) -> Unit = {},
    moveTargetSelectionBook: SourceBookSummary? = null,
    onDismissMoveSelection: () -> Unit = {},
    onConfirmMove: (SourceBookSummary, targetId: String, targetName: String) -> Unit = { _, _, _ -> },
    onRequestRemoveBook: (SourceBookSummary) -> Unit = {},
    onRequestMoveBook: (SourceBookSummary) -> Unit = {},
    websiteRemovalAvailable: Boolean = true,
    metadataChangedBooks: Set<BookIdentity> = emptySet(),
    /** Optional source-scoped chapter update scan entry for this mirror folder. */
    onCheckUpdates: (() -> Unit)? = null,
    /** Optional current displayable sort order inside the unified mirror surface. */
    initialSortMode: LibrarySortMode = LibrarySortMode.CUSTOM,
    /** Host-owned contextual recovery, including refresh failures with retained books. */
    failureRecovery: (@Composable () -> Unit)? = null,
) {

    val contentStateHolder = rememberSaveableStateHolder()
    val selectedCount = selectedIds.size
    var layout by remember { mutableStateOf(LibraryLayout.GRID) }
    var sortMode by rememberSaveable(sourceId, selectedTargetId) { mutableStateOf(initialSortMode) }
    val sortedBooks = remember(books, sortMode) {
        when (sortMode) {
            LibrarySortMode.TITLE -> books.sortedBy { it.title.lowercase() }
            else -> books
        }
    }
    val surfacePagerState = key(sourceId, selectedTargetId, layout, sortMode) { rememberTsuyomiMeasuredPagerState() }
    val selectedBook = sortedBooks.firstOrNull { remoteLibrarySelectionId(it) in selectedIds }
    val allVisibleSelected = sortedBooks.isNotEmpty() && sortedBooks.all { remoteLibrarySelectionId(it) in selectedIds }
    val unfavoriteLabel = stringResource(R.string.remote_library_unfavorite_site, sourceName.ifBlank { sourceId })
    val eInkProfile = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val overflowActions = if (selectedCount == 0) {
        buildList {
            if (targets.size > 1 || groupingEnabled) {
                add(
                    TsuyomiOverflowAction(
                        label = if (groupingEnabled) "停用网站分组" else "启用网站分组",
                        onClick = { onGroupingEnabledChange(!groupingEnabled) },
                    ),
                )
            }
            if (onCheckUpdates != null) {
                add(
                    TsuyomiOverflowAction(
                        label = stringResource(R.string.remote_library_check_updates),
                        onClick = onCheckUpdates,
                    ),
                )
            }
            if (sortedBooks.isNotEmpty()) {
                add(
                    TsuyomiOverflowAction(
                        label = if (sortMode == LibrarySortMode.TITLE) "按网站顺序排序" else "按书名排序",
                        onClick = {
                            sortMode = if (sortMode == LibrarySortMode.TITLE) LibrarySortMode.CUSTOM else LibrarySortMode.TITLE
                        },
                    ),
                )
            }
            if (sortedBooks.isNotEmpty() && onRequestCopy != null) {
                add(
                    TsuyomiOverflowAction(
                        label = stringResource(R.string.remote_library_copy_all),
                        onClick = onRequestCopy,
                    ),
                )
            }
        }
    } else {
        emptyList()
    }
    val selectionActions = if (selectedCount == 0) {
        emptyList()
    } else {
        buildList {
            add(
                TsuyomiTopBarAction(
                    icon = if (allVisibleSelected) TsuyomiIcons.DeselectAll else TsuyomiIcons.SelectAll,
                    label = if (allVisibleSelected) "取消全选" else "全选",
                    onClick = {
                        if (allVisibleSelected) onClearSelection()
                        else sortedBooks.filterNot { remoteLibrarySelectionId(it) in selectedIds }.forEach(onToggleSelection)
                    },
                ),
            )
            if (onRequestCopy != null) add(TsuyomiTopBarAction(TsuyomiIcons.Copy, stringResource(R.string.remote_library_copy_selected), onRequestCopy))
            if (selectedCount == 1 && selectedBook != null) {
                if (groupingEnabled) {
                    add(TsuyomiTopBarAction(TsuyomiIcons.MoveToFolder, "移至网站分组", onClick = { onRequestMoveBook(selectedBook) }))
                }
                if (websiteRemovalAvailable) add(TsuyomiTopBarAction(TsuyomiIcons.Delete, unfavoriteLabel, onClick = { onRequestRemoveBook(selectedBook) }))
            }
        }
    }
    Scaffold(
        modifier = modifier.fillMaxSize(),
        topBar = {
            TsuyomiTopBar(
                title = if (selectedCount != 0) {
                    stringResource(R.string.remote_library_selected_title, selectedCount)
                } else if (!groupingEnabled && selectedTargetId == null) {
                    "网站收藏"
                } else {
                    targets.firstOrNull { it.targetId == selectedTargetId }?.displayName ?: sourceName
                },
                subtitle = if (selectedCount != 0) {
                    when {
                        websiteRemovalAvailable -> "批量复制；网站移动/移除仅限单本"
                        onRequestCopy != null -> "复制到本地书架"
                        else -> null
                    }
                } else if (!groupingEnabled && selectedTargetId == null && sourceName.isNotBlank()) {
                    "$sourceName · ${books.size} 本"
                } else {
                    stringResource(R.string.remote_library_subtitle, books.size)
                },
                onNavigateUp = if (selectedCount == 0) onNavigateUp else onClearSelection,
                navigationIcon = if (selectedCount == 0) TsuyomiIcons.Back else TsuyomiIcons.Close,
                navigationContentDescription = if (selectedCount == 0) null else "退出选择",
                actions = if (selectedCount != 0) {
                    selectionActions
                } else {
                    listOfNotNull(
                        onRefresh?.let { TsuyomiTopBarAction(TsuyomiIcons.Refresh, stringResource(R.string.remote_library_refresh), it) },
                        TsuyomiTopBarAction(
                            icon = when (layout) {
                                LibraryLayout.GRID -> TsuyomiIcons.Grid
                                LibraryLayout.LIST -> TsuyomiIcons.List
                                LibraryLayout.COMPACT -> TsuyomiIcons.Compact
                            },
                            label = "切换布局",
                            onClick = { layout = layout.next() },
                        ),
                    )
                },
                overflow = overflowActions,
            )
        },
    ) { padding ->
        val mirrorContent = @Composable {
            contentStateHolder.SaveableStateProvider("mirror-content:$sourceId:$selectedTargetId:$layout:${LocalDisplayEnvironment.current.effectiveProfile.name}") {
            when (state) {
                RemoteLibraryViewState.LOADING -> StateView(
                    kind = TsuyomiStateKind.LOADING,
                    title = stringResource(R.string.remote_library_loading),
                    modifier = Modifier.fillMaxSize(),
                )
                RemoteLibraryViewState.IDLE -> StateView(
                    kind = TsuyomiStateKind.EMPTY,
                    title = stringResource(R.string.remote_library_idle_title),
                    message = onRefresh?.let { stringResource(R.string.remote_library_idle_message) },
                    actionLabel = onRefresh?.let { stringResource(R.string.remote_library_refresh) },
                    onAction = onRefresh,
                    modifier = Modifier.fillMaxSize(),
                )
                RemoteLibraryViewState.EMPTY -> StateView(
                    kind = TsuyomiStateKind.EMPTY,
                    title = stringResource(R.string.remote_library_empty_title),
                    actionLabel = onRefresh?.let { stringResource(R.string.remote_library_refresh) },
                    onAction = onRefresh,
                    modifier = Modifier.fillMaxSize(),
                )
                RemoteLibraryViewState.LOGIN_REQUIRED,
                RemoteLibraryViewState.VERIFICATION_REQUIRED,
                -> StateView(
                    kind = TsuyomiStateKind.EMPTY,
                    title = stringResource(if (state == RemoteLibraryViewState.LOGIN_REQUIRED) R.string.remote_library_login_title else R.string.remote_library_verification_title),
                    message = stringResource(if (state == RemoteLibraryViewState.LOGIN_REQUIRED) R.string.remote_library_login_message else R.string.remote_library_verification_message),
                    actionLabel = stringResource(R.string.remote_library_open_verification),
                    onAction = onOpenVerification,
                    modifier = Modifier.fillMaxSize(),
                )
                RemoteLibraryViewState.ERROR,
                RemoteLibraryViewState.CANCELLED,
                -> StateView(
                    kind = TsuyomiStateKind.ERROR,
                    title = stringResource(R.string.remote_library_error_title),
                    message = message ?: stringResource(R.string.remote_library_error_message),
                    actionLabel = onRefresh?.let { stringResource(R.string.remote_library_retry) },
                    onAction = onRefresh,
                    modifier = Modifier.fillMaxSize(),
                )
                RemoteLibraryViewState.CONTENT,
                RemoteLibraryViewState.COPIED,
                -> RemoteMirrorBookSurface(
                    sourceId = sourceId,
                    sourceName = sourceName,
                    books = sortedBooks,
                    targets = if (groupingEnabled) targets else emptyList(),
                    selectedTargetId = selectedTargetId.takeIf { groupingEnabled },
                    groupingEnabled = groupingEnabled,
                    selectedBookIds = sortedBooks.filter { remoteLibrarySelectionId(it) in selectedIds }.mapTo(linkedSetOf()) { it.identity },
                    unresolvedBookOperations = unresolvedBookOperations,
                    layout = layout,
                    onOpenTarget = { onOpenTarget(it.targetId) },
                    onOpenBook = onOpenBook,
                    onLongPressBook = onToggleSelection,
                    onToggleBookSelection = onToggleSelection,
                    onCopyToLocal = onRequestCopy?.let { copy -> { book ->
                        if (remoteLibrarySelectionId(book) !in selectedIds) onToggleSelection(book)
                        copy()
                    } },
                    onMoveToTarget = { book, target ->
                        if (!eInkProfile) {
                            onConfirmMove(book, target.targetId, target.displayName)
                        } else {
                            onSelectTarget(target.targetId)
                            onRequestMoveBook(book)
                        }
                    },
                    onRemoveFromWebsite = onRequestRemoveBook,
                    websiteRemovalAvailable = websiteRemovalAvailable,
                    metadataChangedBooks = metadataChangedBooks,
                    coverState = coverState,
                    onCoverVisibility = onCoverVisibility,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
        }
        val retryRefresh = onRefresh.takeIf { refreshFailure }
        if (LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK) {
            val showMessage = message != null && state != RemoteLibraryViewState.ERROR
            TsuyomiMeasuredPager(itemCount = 1 + (if (showMessage) 1 else 0) + (if (failureRecovery != null) 1 else 0), itemKey = { "mirror-surface:$it" },
                modifier = Modifier.fillMaxSize().padding(padding).testTag("remote-library-surface"),
                state = surfacePagerState,
                itemContent = { index ->
                    if (showMessage && index == 0) {
                        TsuyomiMeasuredPager(itemCount = if (retryRefresh != null) 2 else 1, itemKey = { "mirror-status:$it" }, fillViewport = false,
                            itemContent = { statusIndex ->
                                if (statusIndex == 0) TsuyomiMeasuredTextPager(message.orEmpty(), fillViewport = false, alwaysShowPageControls = false)
                                else if (retryRefresh != null) TsuyomiButton(stringResource(R.string.remote_library_retry), retryRefresh)
                            })
                    } else if (failureRecovery != null && index == (if (showMessage) 1 else 0)) {
                        failureRecovery()
                    } else mirrorContent()
                })
        } else {
            Column(Modifier.fillMaxSize().padding(padding).testTag("remote-library-surface")) {
                if (message != null && state != RemoteLibraryViewState.ERROR) {
                    Row(Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }.padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(message, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        if (retryRefresh != null) TsuyomiButton(stringResource(R.string.remote_library_retry), retryRefresh, style = TsuyomiButtonStyle.TEXT)
                    }
                }
                failureRecovery?.invoke()
                mirrorContent()
            }
        }
    }


    if (removeConfirmationBook != null) {
        val siteLabel = sourceName.ifBlank { sourceId }
        TsuyomiDialog(
            onDismissRequest = onDismissRemoveConfirmation,
            title = unfavoriteLabel,
            text = stringResource(R.string.remote_library_unfavorite_confirm_message, siteLabel, removeConfirmationBook.title),
            confirmLabel = unfavoriteLabel,
            onConfirm = { onConfirmRemove(removeConfirmationBook) },
            dismissLabel = "取消",
            destructive = true,
        )
    }

    if (groupingEnabled && moveTargetSelectionBook != null) {
        var pickedTargetId by rememberSaveable(
            moveTargetSelectionBook.identity.sourceId,
            moveTargetSelectionBook.identity.remoteBookId,
        ) {
            mutableStateOf(selectedTargetId ?: targets.firstOrNull()?.targetId.orEmpty())
        }
        TsuyomiDialog(
            onDismissRequest = onDismissMoveSelection,
            title = "移至网站分组",
            body = {
                if (eInkProfile) {
                    key(moveTargetSelectionBook.identity.sourceId, moveTargetSelectionBook.identity.remoteBookId) {
                        TsuyomiMeasuredPager(itemCount = targets.size, itemKey = { "target:${targets[it].targetId}" },
                            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("remote-move-target-pager"),
                            fillViewport = false,
                            state = rememberTsuyomiMeasuredPagerState(pickedTargetId.takeIf { it.isNotEmpty() }?.let { "target:$it" }),
                            itemContent = { index ->
                                val target = targets[index]
                                TsuyomiMenuItem(target.displayName, { pickedTargetId = target.targetId }, selected = pickedTargetId == target.targetId,
                                    modifier = Modifier.testTag("remote-move-target-${target.targetId}"))
                            })
                    }
                } else {
                    targets.forEach { target ->
                        TsuyomiSelectableRow(
                            selected = target.targetId == selectedTargetId,
                            onClick = { onConfirmMove(moveTargetSelectionBook, target.targetId, target.displayName) },
                            onLongClick = null,
                            modifier = Modifier.padding(vertical = 4.dp).testTag("remote-move-target-${target.targetId}"),
                        ) {
                            Text(target.displayName, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmLabel = if (eInkProfile) "确认移动" else null,
            onConfirm = if (eInkProfile) ({
                targets.firstOrNull { it.targetId == pickedTargetId }?.let {
                    onConfirmMove(moveTargetSelectionBook, it.targetId, it.displayName)
                }
            }) else null,
            confirmEnabled = eInkProfile && pickedTargetId.isNotEmpty(),
            dismissLabel = "取消",
        )
    }

}

