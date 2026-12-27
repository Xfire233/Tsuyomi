/*
 * SPDX-FileCopyrightText: 2026 Tsuyomi Contributors
 * SPDX-License-Identifier: Apache-2.0
 */
package org.tsuyomi.feature.library

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import org.tsuyomi.core.display.DisplayProfile
import org.tsuyomi.core.display.LocalDisplayEnvironment
import org.tsuyomi.core.ui.components.TsuyomiMeasuredPager
import org.tsuyomi.core.ui.components.rememberTsuyomiMeasuredPagerState
import org.tsuyomi.core.ui.components.TsuyomiMenuItem
import org.tsuyomi.core.ui.components.TsuyomiMeasuredTextPager
import org.tsuyomi.core.ui.theme.TsuyomiSpacing
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import org.tsuyomi.core.ui.components.TsuyomiCheckboxRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import org.tsuyomi.core.media.api.CoverUiState
import org.tsuyomi.core.media.api.FallbackSpec
import org.tsuyomi.core.ui.components.StateView
import org.tsuyomi.core.ui.components.TsuyomiButton
import org.tsuyomi.core.ui.components.TsuyomiButtonStyle
import org.tsuyomi.core.ui.components.TsuyomiDialog
import org.tsuyomi.core.ui.components.TsuyomiStateKind
import org.tsuyomi.core.ui.components.TsuyomiTextField
import org.tsuyomi.shared.librarydomain.CollectionKind
import org.tsuyomi.shared.librarydomain.LibraryCollection
import org.tsuyomi.shared.librarydomain.LibraryEntry
import org.tsuyomi.shared.model.BookIdentity

enum class SystemLibraryFilter {
    ALL,
    CONTINUE,
    READ_LATER,
    UNREAD,
    DORMANT;

    companion object {
        val primaryTabs = listOf(ALL, CONTINUE, READ_LATER)
    }
}

enum class LibraryUpdateFilter { ALL, UPDATES_ONLY }

enum class LibraryLayout {
    GRID,
    LIST,
    COMPACT;

    fun next(): LibraryLayout = entries[(ordinal + 1) % entries.size]
}

enum class LibrarySortMode(val label: String) {
    SMART("智能"),
    CUSTOM("自定义"),
    TITLE("书名"),
    ADDED("加入时间"),
    RECENT("最近阅读"),
}

data class LibraryMirrorShortcut(
    val sourceId: String,
    val targetId: String?,
    val label: String,
    val count: Int?,
    val frozen: Boolean,
    val dropUnavailableReason: String? = null,
    val icon: ImageVector? = null,
)

enum class LocalRemoveScope {
    ROOT_SHELF,
    MANUAL_COLLECTION,
    READ_LATER,
}

data class BatchUnfavoriteEligibility(
    val sourceId: String,
    val sourceName: String,
    val accountLabel: String?,
    val count: Int,
)

data class BatchUnfavoriteReport(
    val sourceId: String,
    val sourceName: String,
    val durableOwner: String,
    val ownerGeneration: String,
    val localProcessed: List<String>,
    val remoteConfirmed: List<String>,
    val remoteUnresolved: List<String>,
    val notAttempted: List<String>,
    val stopReason: String? = null,
)

data class LibraryUiState(
    val entries: List<LibraryEntry> = emptyList(),
    val loading: Boolean = true,
    val failure: String? = null,
    val refreshing: Boolean = false,
    val refreshFailure: String? = null,
    val rootNodePlacements: List<LibraryRootNodePlacement> = emptyList(),
    val collectionCounts: Map<String, Int> = emptyMap(),
    val filter: SystemLibraryFilter = SystemLibraryFilter.ALL,
    val updateFilter: LibraryUpdateFilter = LibraryUpdateFilter.ALL,
    val isRootProjection: Boolean = true,
    val updates: Map<BookIdentity, org.tsuyomi.shared.librarydomain.UnresolvedUpdate> = emptyMap(),
    val updateSession: org.tsuyomi.shared.librarydomain.UpdateSessionSummary? = null,
    val updateOnlyEntries: List<LibraryEntry> = emptyList(),
    val layout: LibraryLayout = LibraryLayout.GRID,
    val sortMode: LibrarySortMode = LibrarySortMode.SMART,
    val sortDescending: Boolean = false,
    val firstVisibleIndex: Int = 0,
    val firstVisibleOffset: Int = 0,
    val selectionKind: LibrarySelectionKind? = null,
    val selectedBookIds: Set<BookIdentity> = emptySet(),
    val selectedCollectionIds: Set<String> = emptySet(),
    val selectionDialog: LibrarySelectionDialog? = null,
    val mirrorShortcuts: List<LibraryMirrorShortcut> = emptyList(),
    val websiteGroupingSourceIds: Set<String> = emptySet(),
)

fun LibraryUiState.projectedEntries(): List<LibraryEntry> {
    val candidates = if (isRootProjection && updateFilter == LibraryUpdateFilter.UPDATES_ONLY) {
        entries + updateOnlyEntries
    } else {
        entries
    }
    val filtered = candidates.filter { entry ->
        filter.accepts(entry) && (!isRootProjection || updateFilter == LibraryUpdateFilter.ALL || entry.book.identity in updates)
    }
    return when (sortMode) {
        LibrarySortMode.SMART -> if (isRootProjection) smartOrder(filtered, updates) else filtered
        LibrarySortMode.CUSTOM -> when (filter) {
            SystemLibraryFilter.CONTINUE -> filtered.sortedByDescending(LibraryEntry::readerActivityAt)
            SystemLibraryFilter.UNREAD -> filtered.sortedByDescending { it.book.metadataUpdatedAt }
            SystemLibraryFilter.ALL,
            SystemLibraryFilter.READ_LATER,
            SystemLibraryFilter.DORMANT,
            -> filtered
        }
        LibrarySortMode.TITLE -> filtered.sortedBy { it.book.title }.let { if (sortDescending) it.asReversed() else it }
        LibrarySortMode.ADDED -> filtered.sortedBy { it.libraryAddedAt }.let { if (sortDescending) it.asReversed() else it }
        LibrarySortMode.RECENT -> {
            val withHistory = filtered.filter { it.readerActivityAt() != null }.sortedBy(LibraryEntry::readerActivityAt)
            val orderedHistory = if (sortDescending) withHistory.asReversed() else withHistory
            orderedHistory + filtered.filter { it.readerActivityAt() == null }
        }
    }
}

private fun smartOrder(
    entries: List<LibraryEntry>,
    updates: Map<BookIdentity, org.tsuyomi.shared.librarydomain.UnresolvedUpdate>,
): List<LibraryEntry> {
    val updated = entries.filter { it.book.identity in updates }
    if (updated.isEmpty()) return entries
    val lastRead = updated.filter { it.progress != null }.maxByOrNull { requireNotNull(it.progress).updatedAt }
    val remainingUpdates = updated.filterNot { it === lastRead }.sortedWith(
        compareByDescending<LibraryEntry> { entry ->
            val update = requireNotNull(updates[entry.book.identity])
            update.lastUpdatedDate?.let { raw ->
                runCatching { java.time.LocalDate.parse(raw).toEpochDay() * 86_400_000L }.getOrNull()
            } ?: update.detectedAt
        }.thenByDescending { entry -> requireNotNull(updates[entry.book.identity]).detectedAt },
    )
    return listOfNotNull(lastRead) + remainingUpdates + entries.filterNot { it.book.identity in updates }
}

private fun SystemLibraryFilter.accepts(entry: LibraryEntry): Boolean = when (this) {
    SystemLibraryFilter.ALL -> true
    SystemLibraryFilter.CONTINUE -> entry.readerVisitedAt != null
    SystemLibraryFilter.READ_LATER -> entry.readLater
    SystemLibraryFilter.UNREAD -> false
    SystemLibraryFilter.DORMANT -> entry.book.identity is BookIdentity.Remote && !entry.sourceAvailable
}

private fun LibraryEntry.readerActivityAt() = readerVisitedAt ?: progress?.updatedAt


@Composable
fun LibraryScreen(
    state: LibraryUiState,
    collections: List<LibraryCollection>,
    showNavigationNodes: Boolean,
    modifier: Modifier = Modifier,
    currentCollectionId: String? = null,
    primaryTabStates: Map<SystemLibraryFilter, LibraryUiState> = emptyMap(),
    topBar: (@Composable (SystemLibraryFilter) -> Unit)? = null,
    onSelectTab: suspend (SystemLibraryFilter) -> Unit = {},
    onOpenCollection: (LibraryCollection) -> Unit,
    onOpenBook: (LibraryEntry) -> Unit,
    onOpenMirror: (LibraryMirrorShortcut) -> Unit = {},
    onOpenUpdateSettings: () -> Unit = {},
    onCancelUpdateScan: () -> Unit = {},
    onRefreshUpdates: () -> Unit = {},
    onEditFilter: () -> Unit = {},
    onClearFilter: () -> Unit = {},
    onRetry: () -> Unit,
    onImportLocalBooks: (() -> Unit)? = null,
    onLongPressBook: (BookIdentity) -> Unit = {},
    onToggleBookSelection: (BookIdentity) -> Unit = {},
    onLongPressCollection: (String) -> Unit = {},
    onToggleCollectionSelection: (String) -> Unit = {},
    onDropBooks: (LibraryDragPayload, LibraryDropDestination) -> Unit = { _, _ -> },
    onDropRejected: ((String) -> Unit)? = null,
    onDismissRefreshFailure: ((String) -> Unit)? = null,
    reorderEnabled: Boolean = false,
    onDismissSelectionDialog: () -> Unit = {},
    onCreateCollectionFromSelection: (String) -> Unit = {},
    onAddSelectionToCollection: (String) -> Unit = {},
    deletionFolderCount: Int? = null,
    deletionMembershipCount: Int = 0,
    deletionMessage: String? = null,
    deletionConfirmEnabled: Boolean = true,
    deletionSubtree: Boolean = false,
    onDeletionPolicyChange: (Boolean) -> Unit = {},
    onRemoveSelection: () -> Unit = {},
    onRemoveSelectionWithRemote: ((Boolean) -> Unit)? = null,
    batchUnfavoriteEligibility: BatchUnfavoriteEligibility? = null,
    batchUnfavoriteReport: BatchUnfavoriteReport? = null,
    onDismissBatchUnfavoriteReport: () -> Unit = {},
    batchUnfavoriteInFlight: Boolean = false,
    onViewportChanged: (LibraryViewport) -> Unit = {},
    onViewportSettled: suspend (Int, Int) -> Unit = { _, _ -> },
    coverState: @Composable (LibraryEntry) -> CoverUiState = { entry ->
        val sourceLabel = (entry.book.identity as? BookIdentity.Remote)?.sourceId
        CoverUiState.Fallback(FallbackSpec(entry.book.title, sourceLabel))
    },
    onCoverVisibility: (LibraryEntry, Boolean) -> Unit = { _, _ -> },
    onIgnoreUpdate: suspend (org.tsuyomi.shared.librarydomain.UnresolvedUpdate) -> org.tsuyomi.shared.librarydomain.UpdateUndo? = { null },
    onUndoUpdate: suspend (org.tsuyomi.shared.librarydomain.UpdateUndo) -> Unit = {},
) {
    val selectedTab = state.filter.takeIf { it in SystemLibraryFilter.primaryTabs } ?: SystemLibraryFilter.ALL
    val pagerTabSource = remember { mutableStateOf<State<SystemLibraryFilter>?>(null) }
    val body: @Composable (Modifier) -> Unit = { contentModifier ->
        when {
            state.loading && !showNavigationNodes -> StateView(
                TsuyomiStateKind.LOADING,
                stringResource(R.string.library_loading),
                modifier = contentModifier,
            )
            state.failure != null -> StateView(
                TsuyomiStateKind.ERROR,
                stringResource(R.string.library_load_failed),
                message = state.failure,
                actionLabel = stringResource(R.string.library_retry),
                onAction = onRetry,
                modifier = contentModifier,
            )
            else -> LibraryPresentation(
                state = state,
                onDisplayedTabSourceChanged = { pagerTabSource.value = it },
                primaryTabStates = primaryTabStates,
            collections = collections,
            currentCollectionId = currentCollectionId,
            showNavigationNodes = showNavigationNodes,
            onOpenCollection = onOpenCollection,
            onSelectTab = onSelectTab,
            onOpenBook = { entry ->
                if (state.selectionKind == LibrarySelectionKind.BOOK && entry.localMembership) {
                    onToggleBookSelection(entry.book.identity)
                } else {
                    onOpenBook(entry)
                }
            },
            onOpenMirror = onOpenMirror,
            onOpenUpdateSettings = onOpenUpdateSettings,
            onCancelUpdateScan = onCancelUpdateScan,
            onRefreshUpdates = onRefreshUpdates,
            onEditFilter = onEditFilter,
            onClearFilter = onClearFilter,
            onRetry = onRetry,
            onImportLocalBooks = onImportLocalBooks,
            onLongPressBook = onLongPressBook,
            onToggleBookSelection = onToggleBookSelection,
            onLongPressCollection = onLongPressCollection,
            onUndoUpdate = onUndoUpdate,
            onToggleCollectionSelection = onToggleCollectionSelection,
            onDropBooks = onDropBooks,
            onDropRejected = onDropRejected,
            onDismissRefreshFailure = onDismissRefreshFailure,
            reorderEnabled = reorderEnabled,
            onIgnoreUpdate = onIgnoreUpdate,
            onViewportChanged = onViewportChanged,
            onViewportSettled = onViewportSettled,
            coverState = coverState,
            onCoverVisibility = onCoverVisibility,
                modifier = contentModifier,
            )
        }
    }
    if (topBar == null) {
        body(modifier)
    } else {
        Column(modifier) {
            LibraryTopBarSlot(
                topBar = topBar,
                selectedTab = selectedTab,
                pagerTabSource = pagerTabSource.takeIf { state.failure == null && showNavigationNodes },
            )
            body(Modifier.weight(1f).fillMaxWidth())
        }
    }
    LibrarySelectionDialogs(
        state = state,
        collections = collections,
        onDismiss = onDismissSelectionDialog,
        onCreateCollection = onCreateCollectionFromSelection,
        deletionFolderCount = deletionFolderCount,
        deletionMembershipCount = deletionMembershipCount,
        deletionMessage = deletionMessage,
        deletionConfirmEnabled = deletionConfirmEnabled,
        deletionSubtree = deletionSubtree,
        onDeletionPolicyChange = onDeletionPolicyChange,
        currentCollectionId = currentCollectionId,
        onAddToCollection = onAddSelectionToCollection,
        onRemove = { alsoRemote ->
            if (onRemoveSelectionWithRemote != null) onRemoveSelectionWithRemote(alsoRemote)
            else onRemoveSelection()
        },
        batchUnfavoriteEligibility = batchUnfavoriteEligibility,
        batchUnfavoriteInFlight = batchUnfavoriteInFlight,
    )
    if (batchUnfavoriteReport != null) {
        BatchUnfavoriteReportDialog(
            report = batchUnfavoriteReport,
            onDismiss = onDismissBatchUnfavoriteReport,
        )
    }
}

@Composable
private fun LibraryTopBarSlot(
    topBar: @Composable (SystemLibraryFilter) -> Unit,
    selectedTab: SystemLibraryFilter,
    pagerTabSource: State<State<SystemLibraryFilter>?>?,
) {
    // Pager attachment changes the header's source, not the page content.
    topBar(pagerTabSource?.value?.value ?: selectedTab)
}

@Composable
private fun LibrarySelectionDialogs(
    state: LibraryUiState,
    collections: List<LibraryCollection>,
    onDismiss: () -> Unit,
    onCreateCollection: (String) -> Unit,
    deletionFolderCount: Int?,
    deletionMembershipCount: Int,
    deletionMessage: String?,
    deletionConfirmEnabled: Boolean,
    deletionSubtree: Boolean,
    onDeletionPolicyChange: (Boolean) -> Unit,
    currentCollectionId: String?,
    onAddToCollection: (String) -> Unit,
    onRemove: (Boolean) -> Unit,
    batchUnfavoriteEligibility: BatchUnfavoriteEligibility?,
    batchUnfavoriteInFlight: Boolean = false,
) {
    when (state.selectionDialog) {
        LibrarySelectionDialog.CREATE_COLLECTION -> {
            var name by rememberSaveable { mutableStateOf("") }
            TsuyomiDialog(
                onDismissRequest = onDismiss,
                title = "用所选书籍新建收藏夹",
                body = {
                    TsuyomiTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = "收藏夹名称",
                        singleLine = true,
                    )
                },
                confirmLabel = "创建",
                onConfirm = { onCreateCollection(name.trim()) },
                confirmEnabled = name.isNotBlank(),
                dismissLabel = "取消",
            )
        }
        LibrarySelectionDialog.ADD_TO_COLLECTION -> {
            val manualCollections = collections.filter {
                it.kind == CollectionKind.MANUAL && it.collectionId !in state.selectedCollectionIds
            }
            val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
            TsuyomiDialog(
                onDismissRequest = onDismiss,
                title = if (state.selectionKind == LibrarySelectionKind.BOOK) "加入收藏夹" else "移入收藏夹",
                body = {
                    if (!eInk) {
                        if (manualCollections.isEmpty()) {
                            Text("没有可用的目标收藏夹。")
                        } else {
                            manualCollections.forEach { collection ->
                                TsuyomiButton(
                                    text = collection.title,
                                    onClick = { onAddToCollection(collection.collectionId) },
                                    modifier = Modifier.fillMaxWidth(),
                                    style = TsuyomiButtonStyle.TEXT,
                                )
                            }
                        }
                    } else {
                        TsuyomiMeasuredPager(itemCount = maxOf(1, manualCollections.size),
                            itemKey = { if (manualCollections.isEmpty()) "empty" else "collection:${manualCollections[it].collectionId}" },
                            modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("library-add-to-collection-pager"),
                            fillViewport = false,
                            itemContent = { index ->
                                if (manualCollections.isEmpty()) TsuyomiMeasuredTextPager("没有可用的目标收藏夹。", fillViewport = false, alwaysShowPageControls = false)
                                else {
                                    val collection = manualCollections[index]
                                    TsuyomiMenuItem(collection.title, { onAddToCollection(collection.collectionId) }, modifier = Modifier.testTag("library-add-collection-${collection.collectionId}"))
                                }
                            })
                    }
                },
                dismissLabel = "取消",
            )
        }
        LibrarySelectionDialog.CONFIRM_REMOVE -> {
            val selectingCollections = deletionFolderCount != null || state.selectionKind == LibrarySelectionKind.COLLECTION
            val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
            val currentCollection = currentCollectionId?.let { id -> collections.firstOrNull { it.collectionId == id } }
            val removeScope = when {
                currentCollection?.kind == CollectionKind.MANUAL -> LocalRemoveScope.MANUAL_COLLECTION
                state.filter == SystemLibraryFilter.READ_LATER -> LocalRemoveScope.READ_LATER
                else -> LocalRemoveScope.ROOT_SHELF
            }
            val bookCount = state.selectedBookIds.size
            val eligibility = batchUnfavoriteEligibility?.takeIf { !selectingCollections && it.count == bookCount && it.count > 0 }
            var alsoUnfavoriteRemote by rememberSaveable(
                eligibility?.sourceId,
                eligibility?.accountLabel,
                eligibility?.count,
                removeScope,
            ) { mutableStateOf(false) }
            val deletionTitle = when {
                selectingCollections -> stringResource(
                    if (deletionSubtree) R.string.collection_delete_subtree_title else R.string.collection_delete_reparent_title,
                )
                removeScope == LocalRemoveScope.MANUAL_COLLECTION -> stringResource(R.string.library_remove_manual_title)
                removeScope == LocalRemoveScope.READ_LATER -> stringResource(R.string.library_remove_read_later_title)
                else -> stringResource(R.string.library_remove_root_title)
            }
            val deletionCopy = when {
                selectingCollections -> if (deletionFolderCount == null) stringResource(R.string.collection_delete_loading)
                else stringResource(R.string.collection_delete_preview, deletionFolderCount, deletionMembershipCount) + "\n" +
                    stringResource(if (deletionSubtree) R.string.collection_delete_subtree_consequence
                        else R.string.collection_delete_reparent_consequence)
                removeScope == LocalRemoveScope.MANUAL_COLLECTION -> stringResource(
                    R.string.library_remove_manual_message,
                    currentCollection?.title.orEmpty(),
                    bookCount,
                )
                removeScope == LocalRemoveScope.READ_LATER -> stringResource(R.string.library_remove_read_later_message, bookCount)
                else -> stringResource(R.string.library_remove_root_message, bookCount)
            }
            val disclosureText = eligibility?.let { info ->
                val account = info.accountLabel?.takeIf(String::isNotBlank)
                if (account != null) {
                    stringResource(R.string.library_batch_unfavorite_disclosure_with_account, info.sourceName, account, info.count)
                } else {
                    stringResource(R.string.library_batch_unfavorite_disclosure, info.sourceName, info.count)
                }
            }
            TsuyomiDialog(
                onDismissRequest = onDismiss,
                title = deletionTitle,
                text = if ((selectingCollections || eligibility != null) && eInk) null else deletionCopy,
                body = {
                    if (selectingCollections) {
                        if (eInk) {
                            TsuyomiMeasuredPager(itemCount = 4, itemKey = { "delete:$it" }, modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("library-collection-delete-pager"), fillViewport = false,
                                itemContent = { index -> when (index) {
                                    0 -> TsuyomiMeasuredTextPager(deletionCopy, fillViewport = false, alwaysShowPageControls = false)
                                    1 -> deletionMessage?.let { TsuyomiMeasuredTextPager(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, fillViewport = false, alwaysShowPageControls = false) }
                                    2 -> TsuyomiMenuItem(stringResource(R.string.collection_delete_reparent), { onDeletionPolicyChange(false) }, selected = !deletionSubtree,
                                        enabled = deletionConfirmEnabled || deletionMessage != null, modifier = Modifier.testTag("library-delete-policy-reparent"))
                                    else -> TsuyomiMenuItem(stringResource(R.string.collection_delete_subtree), { onDeletionPolicyChange(true) }, selected = deletionSubtree,
                                        enabled = deletionConfirmEnabled || deletionMessage != null, modifier = Modifier.testTag("library-delete-policy-subtree"))
                                } })
                        } else {
                            deletionMessage?.let { Text(it, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                            TsuyomiButton(
                                text = stringResource(R.string.collection_delete_reparent),
                                onClick = { onDeletionPolicyChange(false) },
                                modifier = Modifier.fillMaxWidth(),
                                enabled = deletionConfirmEnabled || deletionMessage != null,
                                style = if (deletionSubtree) TsuyomiButtonStyle.SECONDARY else TsuyomiButtonStyle.PRIMARY,
                            )
                            TsuyomiButton(
                                text = stringResource(R.string.collection_delete_subtree),
                                onClick = { onDeletionPolicyChange(true) },
                                modifier = Modifier.fillMaxWidth(),
                                style = if (deletionSubtree) TsuyomiButtonStyle.PRIMARY else TsuyomiButtonStyle.SECONDARY,
                                enabled = deletionConfirmEnabled || deletionMessage != null,
                            )
                        }
                    } else if (eligibility != null && disclosureText != null) {
                        val checkboxRow: @Composable () -> Unit = {
                            val optionLabel = stringResource(R.string.library_batch_unfavorite_option)
                            TsuyomiCheckboxRow(
                                label = optionLabel,
                                checked = alsoUnfavoriteRemote,
                                onCheckedChange = { alsoUnfavoriteRemote = it },
                                modifier = Modifier.fillMaxWidth().testTag("library-batch-unfavorite-checkbox"),
                                labelContent = {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        Text(optionLabel, style = MaterialTheme.typography.bodyLarge)
                                        Text(
                                            disclosureText,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                },
                            )
                        }
                        if (eInk) {
                            TsuyomiMeasuredPager(
                                itemCount = 2,
                                itemKey = { "remove-remote:$it" },
                                modifier = Modifier.fillMaxWidth().weight(1f, fill = false).testTag("library-batch-unfavorite-pager"),
                                fillViewport = false,
                                itemContent = { index ->
                                    if (index == 0) TsuyomiMeasuredTextPager(deletionCopy, fillViewport = false, alwaysShowPageControls = false)
                                    else checkboxRow()
                                },
                            )
                        } else {
                            checkboxRow()
                        }
                    }
                },
                confirmLabel = if (selectingCollections) stringResource(
                    if (deletionSubtree) R.string.collection_delete_subtree_confirm
                    else R.string.collection_delete_reparent_confirm,
                ) else "移除",
                onConfirm = { onRemove(eligibility != null && alsoUnfavoriteRemote) },
                confirmEnabled = if (selectingCollections) (deletionFolderCount != null && deletionConfirmEnabled) else !batchUnfavoriteInFlight,
                dismissLabel = stringResource(R.string.collection_delete_cancel),
                destructive = selectingCollections || (eligibility != null && alsoUnfavoriteRemote),
            )
        }
        null -> Unit
    }
}

@Composable
private fun BatchUnfavoriteReportDialog(
    report: BatchUnfavoriteReport,
    onDismiss: () -> Unit,
) {
    val eInk = LocalDisplayEnvironment.current.effectiveProfile == DisplayProfile.EINK
    val sections = buildList {
        report.stopReason?.takeIf(String::isNotBlank)?.let { add(it) }
        add(formatBatchCategory(stringResource(R.string.library_batch_unfavorite_local_done, report.localProcessed.size), report.localProcessed))
        add(formatBatchCategory(stringResource(R.string.library_batch_unfavorite_remote_confirmed, report.remoteConfirmed.size), report.remoteConfirmed))
        add(formatBatchCategory(stringResource(R.string.library_batch_unfavorite_remote_unresolved, report.remoteUnresolved.size), report.remoteUnresolved))
        add(formatBatchCategory(stringResource(R.string.library_batch_unfavorite_not_attempted, report.notAttempted.size), report.notAttempted))
    }
    val combined = sections.joinToString("\n\n")
    TsuyomiDialog(
        onDismissRequest = onDismiss,
        title = "${stringResource(R.string.library_batch_unfavorite_report_title)} · ${report.sourceName}",
        text = if (eInk) null else combined,
        body = if (eInk) ({
            TsuyomiMeasuredTextPager(
                text = combined,
                modifier = Modifier.fillMaxWidth().testTag("library-batch-unfavorite-report-pager"),
                fillViewport = false,
                alwaysShowPageControls = false,
            )
        }) else null,
        dismissLabel = stringResource(R.string.library_batch_unfavorite_close),
    )
}

private fun formatBatchCategory(heading: String, titles: List<String>): String =
    if (titles.isEmpty()) "$heading：无"
    else heading + "\n" + titles.joinToString("\n") { "• $it" }




internal fun SystemLibraryFilter.label(): Int = when (this) {
    SystemLibraryFilter.ALL -> R.string.library_filter_all
    SystemLibraryFilter.CONTINUE -> R.string.library_filter_continue
    SystemLibraryFilter.READ_LATER -> R.string.library_filter_read_later
    SystemLibraryFilter.UNREAD -> R.string.library_filter_unread
    SystemLibraryFilter.DORMANT -> R.string.library_filter_dormant
}



